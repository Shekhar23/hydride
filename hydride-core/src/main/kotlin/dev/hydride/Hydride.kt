package dev.hydride

import dev.hydride.cache.CacheKeys
import dev.hydride.cache.CachedResponse
import dev.hydride.cache.InMemoryResponseCache
import dev.hydride.cache.ResponseCache
import dev.hydride.pii.PiiMasker
import dev.hydride.pii.PiiVault
import dev.hydride.structured.JsonExtractor
import dev.hydride.structured.JsonSchemaGenerator
import dev.hydride.structured.schemaInstruction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

public enum class RoutingPolicy {
    /** Try on-device providers first, then fall back to cloud providers. */
    PREFER_ON_DEVICE,

    /** Never send anything off the device. */
    ON_DEVICE_ONLY,

    /** Skip on-device providers entirely. */
    CLOUD_ONLY,
}

public enum class PiiPolicy {
    /** Replace detected PII with placeholders before a cloud call and restore it in the reply. */
    MASK,

    /** Refuse to send a request containing detected PII to any cloud provider. */
    BLOCK,

    /** Send text to the cloud unmodified. */
    OFF,
}

public data class RequestOptions(
    val systemInstruction: String? = null,
    val maxOutputTokens: Int? = null,
    val temperature: Float? = null,
    val useCache: Boolean = true,
    /** Overrides [Hydride.Builder.routing] for this request. */
    val routing: RoutingPolicy? = null,
)

public sealed interface AttemptOutcome {
    public data object Succeeded : AttemptOutcome
    public data class Skipped(val reason: String) : AttemptOutcome
    public data class Failed(val error: Throwable) : AttemptOutcome
}

public data class Attempt(
    val providerId: String,
    val location: ExecutionLocation,
    val outcome: AttemptOutcome,
    val durationMs: Long,
    /** Exactly what left the device for this attempt (already masked), or null for on-device attempts. */
    val sentPrompt: String? = null,
)

public data class HydrideResult<T>(
    val value: T,
    /** Raw text of the reply after PII restoration; for structured calls, the JSON that was decoded. */
    val text: String,
    val providerId: String,
    val location: ExecutionLocation,
    val model: String?,
    val fromCache: Boolean,
    val latencyMs: Long,
    /** Number of distinct PII values that were masked before the successful cloud call. */
    val piiRedactions: Int,
    /** Every provider considered, in order, including skipped and failed ones. */
    val attempts: List<Attempt>,
)

public class HydrideException(message: String, public val attempts: List<Attempt>) :
    Exception(message, attempts.lastNotNullOf { (it.outcome as? AttemptOutcome.Failed)?.error })

private inline fun <T, R : Any> List<T>.lastNotNullOf(transform: (T) -> R?): R? =
    asReversed().firstNotNullOfOrNull(transform)

/** The model replied, but not with JSON matching the requested type. */
public class StructuredOutputException(message: String, cause: Throwable? = null) : ProviderException(message, cause)

/**
 * Routes LLM requests across on-device and cloud providers.
 *
 * ```
 * val hydride = Hydride {
 *     provider(GeminiNanoProvider())
 *     provider(ClaudeProvider(apiKey = BuildConfig.ANTHROPIC_API_KEY))
 * }
 * val summary = hydride.generate("Summarise: …").value
 * ```
 */
public class Hydride private constructor(private val config: Builder) {

    private val providers = config.providers.toList()

    public suspend fun generate(prompt: String, options: RequestOptions = RequestOptions()): HydrideResult<String> =
        execute(prompt, options, schema = null) { text -> text }

    /** Generates a value of type [T], enforcing a JSON Schema derived from [serializer]. */
    public suspend fun <T> generate(
        prompt: String,
        serializer: KSerializer<T>,
        options: RequestOptions = RequestOptions(),
    ): HydrideResult<T> {
        val schema = JsonSchemaGenerator.generate(serializer.descriptor)
        return execute(prompt, options, schema) { text ->
            try {
                config.json.decodeFromString(serializer, text)
            } catch (e: IllegalArgumentException) {
                throw StructuredOutputException("Reply did not match ${serializer.descriptor.serialName}: ${e.message}", e)
            }
        }
    }

    private suspend fun <T> execute(
        prompt: String,
        options: RequestOptions,
        schema: JsonObject?,
        decode: (String) -> T,
    ): HydrideResult<T> {
        val started = TimeSource.Monotonic.markNow()
        val routing = options.routing ?: config.routing
        val request = GenerationRequest(
            prompt = prompt,
            systemInstruction = options.systemInstruction,
            maxOutputTokens = options.maxOutputTokens,
            temperature = options.temperature,
            responseSchema = schema,
        )

        val cache = config.cache.takeIf { options.useCache }
        val cacheKey = cache?.let { CacheKeys.of(request) }
        if (cache != null && cacheKey != null) {
            val hit = cache.get(cacheKey)
            if (hit != null && routing.allows(hit.location)) {
                val value = runCatching { decode(hit.text) }.getOrNull()
                if (value != null) {
                    return HydrideResult(
                        value, hit.text, hit.providerId, hit.location, hit.model,
                        fromCache = true, latencyMs = started.elapsedNow().inWholeMilliseconds,
                        piiRedactions = 0, attempts = emptyList(),
                    )
                }
            }
        }

        val attempts = mutableListOf<Attempt>()
        for (provider in ordered(routing)) {
            val attemptStart = TimeSource.Monotonic.markNow()
            fun record(outcome: AttemptOutcome, sent: String? = null) {
                attempts += Attempt(provider.id, provider.location, outcome, attemptStart.elapsedNow().inWholeMilliseconds, sent)
            }

            val availability = try {
                provider.availability()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ProviderAvailability.Unavailable("availability check failed: ${e.message}")
            }
            if (availability is ProviderAvailability.Unavailable) {
                record(AttemptOutcome.Skipped(availability.reason))
                continue
            }

            val prepared = prepare(provider, request)
            if (prepared == null) {
                record(AttemptOutcome.Skipped("request contains PII and piiPolicy is BLOCK"))
                continue
            }

            val timeout = if (provider.location == ExecutionLocation.ON_DEVICE) config.onDeviceTimeout else config.cloudTimeout
            val sent = prepared.request.prompt.takeIf { provider.location == ExecutionLocation.CLOUD }
            try {
                val response = withTimeoutOrNull(timeout) { provider.generate(prepared.request) }
                    ?: throw ProviderException("${provider.id} timed out after $timeout")

                val text = if (schema == null) {
                    prepared.vault.restore(response.text)
                } else {
                    val json = JsonExtractor.extract(response.text)
                        ?: throw StructuredOutputException("No JSON found in reply from ${provider.id}")
                    prepared.vault.restore(json, PiiVault::jsonStringEscape)
                }
                val value = decode(text)

                record(AttemptOutcome.Succeeded, sent)
                if (cache != null && cacheKey != null) {
                    // A failing cache must never turn a good answer into a fallback.
                    runCatching {
                        cache.put(cacheKey, CachedResponse(text, provider.id, provider.location, response.model, System.currentTimeMillis()))
                    }
                }
                return HydrideResult(
                    value, text, provider.id, provider.location, response.model,
                    fromCache = false, latencyMs = started.elapsedNow().inWholeMilliseconds,
                    piiRedactions = prepared.vault.size, attempts = attempts.toList(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                record(AttemptOutcome.Failed(e), sent)
            }
        }

        val summary = if (attempts.isEmpty()) {
            "No providers are configured for routing policy $routing"
        } else {
            "All providers failed: " + attempts.joinToString("; ") { "${it.providerId} → ${it.outcome.describe()}" }
        }
        throw HydrideException(summary, attempts)
    }

    private class Prepared(val request: GenerationRequest, val vault: PiiVault)

    /** Applies PII handling and schema prompting for one provider. Returns null when PII blocks the call. */
    private fun prepare(provider: LlmProvider, request: GenerationRequest): Prepared? {
        val vault = PiiVault()
        var prompt = request.prompt
        var system = request.systemInstruction

        if (provider.location == ExecutionLocation.CLOUD && config.piiPolicy != PiiPolicy.OFF) {
            prompt = config.piiMasker.mask(prompt, vault)
            system = system?.let { config.piiMasker.mask(it, vault) }
            if (vault.size > 0) {
                if (config.piiPolicy == PiiPolicy.BLOCK) return null
                system = listOfNotNull(system, PLACEHOLDER_INSTRUCTION).joinToString("\n\n")
            }
        }

        val schema = request.responseSchema
        val nativeSchema = schema != null && provider.supportsNativeStructuredOutput
        if (schema != null && !nativeSchema) {
            prompt += schemaInstruction(schema.toString())
        }

        return Prepared(
            request.copy(prompt = prompt, systemInstruction = system, responseSchema = schema.takeIf { nativeSchema }),
            vault,
        )
    }

    private fun ordered(routing: RoutingPolicy): List<LlmProvider> = when (routing) {
        RoutingPolicy.PREFER_ON_DEVICE -> providers.sortedBy { it.location != ExecutionLocation.ON_DEVICE }
        RoutingPolicy.ON_DEVICE_ONLY -> providers.filter { it.location == ExecutionLocation.ON_DEVICE }
        RoutingPolicy.CLOUD_ONLY -> providers.filter { it.location == ExecutionLocation.CLOUD }
    }

    private fun RoutingPolicy.allows(location: ExecutionLocation) = when (this) {
        RoutingPolicy.PREFER_ON_DEVICE -> true
        RoutingPolicy.ON_DEVICE_ONLY -> location == ExecutionLocation.ON_DEVICE
        RoutingPolicy.CLOUD_ONLY -> location == ExecutionLocation.CLOUD
    }

    private fun AttemptOutcome.describe() = when (this) {
        AttemptOutcome.Succeeded -> "succeeded"
        is AttemptOutcome.Skipped -> "skipped ($reason)"
        is AttemptOutcome.Failed -> "failed (${error.message ?: error::class.simpleName})"
    }

    public class Builder internal constructor() {
        internal val providers = mutableListOf<LlmProvider>()

        /** Adds a provider. Under [RoutingPolicy.PREFER_ON_DEVICE], on-device providers run first; otherwise insertion order is kept. */
        public fun provider(provider: LlmProvider) {
            providers += provider
        }

        public var routing: RoutingPolicy = RoutingPolicy.PREFER_ON_DEVICE
        public var piiPolicy: PiiPolicy = PiiPolicy.MASK
        public var piiMasker: PiiMasker = PiiMasker()

        /** Set to null to disable caching. */
        public var cache: ResponseCache? = InMemoryResponseCache()
        public var onDeviceTimeout: Duration = 30.seconds
        public var cloudTimeout: Duration = 60.seconds
        public var json: Json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }
    }

    public companion object {
        public operator fun invoke(configure: Builder.() -> Unit): Hydride = Hydride(Builder().apply(configure))

        internal const val PLACEHOLDER_INSTRUCTION: String =
            "Some personal values in this conversation were replaced with placeholders such as <EMAIL_1> or <PHONE_2>. " +
                "Treat each placeholder as the value it stands for and repeat it exactly, angle brackets included, wherever that value belongs in your reply."
    }
}

/** Generates a value of type [T]; see [Hydride.generate]. */
public suspend inline fun <reified T> Hydride.generateStructured(
    prompt: String,
    options: RequestOptions = RequestOptions(),
): HydrideResult<T> = generate(prompt, serializer<T>(), options)
