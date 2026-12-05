package dev.hydride

import kotlinx.serialization.json.JsonObject

/** Where a provider runs inference. Cloud providers only ever see PII-masked input. */
public enum class ExecutionLocation { ON_DEVICE, CLOUD }

/**
 * A single text-generation request as seen by a provider.
 *
 * [responseSchema] is a JSON Schema the output must satisfy. Providers that report
 * [LlmProvider.supportsNativeStructuredOutput] enforce it server-side; for the rest,
 * Hydride folds the schema into the prompt and validates the reply itself.
 */
public data class GenerationRequest(
    val prompt: String,
    val systemInstruction: String? = null,
    val maxOutputTokens: Int? = null,
    /** Honoured by on-device models only; current cloud models reject sampling overrides. */
    val temperature: Float? = null,
    val responseSchema: JsonObject? = null,
)

public data class ProviderResponse(
    val text: String,
    /** Model identifier reported by the provider, if known. */
    val model: String? = null,
)

public sealed interface ProviderAvailability {
    public data object Available : ProviderAvailability

    /** The provider can't serve requests right now; Hydride moves on to the next one. */
    public data class Unavailable(val reason: String) : ProviderAvailability
}

/**
 * A backend Hydride can route to. Implementations exist for Gemini Nano
 * (`hydride-gemini-nano`), Claude (`hydride-anthropic`) and OpenAI (`hydride-openai`).
 */
public interface LlmProvider {
    /** Stable, human-readable id such as `gemini-nano` or `claude`. */
    public val id: String
    public val location: ExecutionLocation
    public val supportsNativeStructuredOutput: Boolean

    /** Cheap readiness check, called before every routed attempt. */
    public suspend fun availability(): ProviderAvailability

    /** Throws on failure; Hydride records the error and falls back to the next provider. */
    public suspend fun generate(request: GenerationRequest): ProviderResponse
}

/** Thrown by providers for errors they can describe, such as HTTP failures or refusals. */
public open class ProviderException(message: String, cause: Throwable? = null) : Exception(message, cause)
