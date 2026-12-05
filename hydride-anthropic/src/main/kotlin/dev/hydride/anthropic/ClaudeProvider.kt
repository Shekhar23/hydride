package dev.hydride.anthropic

import com.anthropic.client.AnthropicClientAsync
import com.anthropic.client.okhttp.AnthropicOkHttpClientAsync
import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.models.beta.messages.BetaJsonOutputFormat
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaStopReason
import com.anthropic.models.beta.messages.MessageCreateParams
import dev.hydride.ExecutionLocation
import dev.hydride.GenerationRequest
import dev.hydride.LlmProvider
import dev.hydride.ProviderAvailability
import dev.hydride.ProviderException
import dev.hydride.ProviderResponse
import kotlinx.coroutines.future.await
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

public enum class ClaudeEffort { LOW, MEDIUM, HIGH, XHIGH, MAX }

/**
 * Cloud fallback backed by Claude through the official Anthropic Java SDK.
 *
 * **Don't ship a raw API key in an APK.** Point [baseUrl] at your own proxy that adds the key
 * server-side, and pass whatever short-lived token your proxy expects as [apiKey].
 *
 * @param effort how hard the model thinks; null keeps the model's default. Lower effort means
 *   lower latency, which usually matters more for an interactive mobile fallback.
 * @param refusalFallback opts into the API's server-side fallback, so a request declined by a
 *   safety classifier is retried on another model instead of failing outright.
 */
public class ClaudeProvider(
    apiKey: String,
    private val model: String = DEFAULT_MODEL,
    private val maxOutputTokens: Int = 4096,
    private val effort: ClaudeEffort? = null,
    private val refusalFallback: Boolean = true,
    baseUrl: String? = null,
    client: AnthropicClientAsync? = null,
) : LlmProvider {

    private val hasKey = apiKey.isNotBlank()
    private val client: AnthropicClientAsync = client ?: AnthropicOkHttpClientAsync.builder()
        .apiKey(apiKey)
        .apply { if (baseUrl != null) baseUrl(baseUrl) }
        .build()

    override val id: String = "claude"
    override val location: ExecutionLocation = ExecutionLocation.CLOUD
    override val supportsNativeStructuredOutput: Boolean = true

    override suspend fun availability(): ProviderAvailability =
        if (hasKey) ProviderAvailability.Available else ProviderAvailability.Unavailable("no Anthropic API key configured")

    override suspend fun generate(request: GenerationRequest): ProviderResponse {
        val params = MessageCreateParams.builder()
            .model(model)
            .maxTokens((request.maxOutputTokens ?: maxOutputTokens).toLong())
            .addUserMessage(request.prompt)
            .apply {
                request.systemInstruction?.let { system(it) }
                outputConfig(request.responseSchema, effort)?.let { outputConfig(it) }
                if (refusalFallback) {
                    addBeta(SERVER_SIDE_FALLBACK_BETA)
                    fallbacksDefault()
                }
            }
            .build()

        val message = try {
            client.beta().messages().create(params).await()
        } catch (e: AnthropicServiceException) {
            throw ProviderException("Claude request failed (HTTP ${e.statusCode()}): ${e.message}", e)
        }

        val stopReason = message.stopReason().orElse(null)
        if (stopReason == BetaStopReason.REFUSAL) throw ProviderException("Claude declined the request")

        val text = message.content().mapNotNull { block -> block.text().orElse(null)?.text() }.joinToString("")
        if (text.isBlank()) throw ProviderException("Claude returned no text (stop reason: $stopReason)")
        if (stopReason == BetaStopReason.MAX_TOKENS && request.responseSchema != null) {
            throw ProviderException("Claude hit max_tokens before finishing the JSON reply")
        }
        return ProviderResponse(text, message.model().asString())
    }

    private fun outputConfig(schema: JsonObject?, effort: ClaudeEffort?): BetaOutputConfig? {
        if (schema == null && effort == null) return null
        return BetaOutputConfig.builder().apply {
            effort?.let { effort(BetaOutputConfig.Effort.of(it.name.lowercase())) }
            schema?.let {
                format(
                    BetaJsonOutputFormat.builder()
                        .schema(
                            BetaJsonOutputFormat.Schema.builder()
                                .putAllAdditionalProperties(it.mapValues { (_, v) -> JsonValue.from(v.toPlain()) })
                                .build(),
                        )
                        .build(),
                )
            }
        }.build()
    }

    public companion object {
        public const val DEFAULT_MODEL: String = "claude-opus-5-5"
        private const val SERVER_SIDE_FALLBACK_BETA = "server-side-fallback-2026-07-01"
    }
}

/** kotlinx JSON → plain Kotlin values that the SDK's [JsonValue.from] understands. */
internal fun JsonElement.toPlain(): Any? = when (this) {
    JsonNull -> null
    is JsonObject -> mapValues { (_, v) -> v.toPlain() }
    is JsonArray -> map { it.toPlain() }
    is JsonPrimitive -> when {
        isString -> content
        booleanOrNull != null -> booleanOrNull
        longOrNull != null -> longOrNull
        else -> doubleOrNull ?: content
    }
}
