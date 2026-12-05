package dev.hydride.openai

import dev.hydride.ExecutionLocation
import dev.hydride.GenerationRequest
import dev.hydride.LlmProvider
import dev.hydride.ProviderAvailability
import dev.hydride.ProviderException
import dev.hydride.ProviderResponse
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resumeWithException

/**
 * Cloud fallback backed by the OpenAI Chat Completions API (or any compatible endpoint).
 *
 * As with every cloud provider, prefer pointing [baseUrl] at your own proxy over shipping an
 * API key inside the app.
 */
public class OpenAiProvider(
    private val apiKey: String,
    private val model: String,
    private val baseUrl: String = "https://api.openai.com/v1",
    private val maxOutputTokens: Int = 4096,
    private val httpClient: OkHttpClient = OkHttpClient(),
) : LlmProvider {

    override val id: String = "openai"
    override val location: ExecutionLocation = ExecutionLocation.CLOUD
    override val supportsNativeStructuredOutput: Boolean = true

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun availability(): ProviderAvailability =
        if (apiKey.isNotBlank()) ProviderAvailability.Available else ProviderAvailability.Unavailable("no OpenAI API key configured")

    override suspend fun generate(request: GenerationRequest): ProviderResponse {
        val body = buildBody(request).toString().toRequestBody(JSON_MEDIA_TYPE)
        val httpRequest = Request.Builder()
            .url(baseUrl.trimEnd('/') + "/chat/completions")
            .header("Authorization", "Bearer $apiKey")
            .post(body)
            .build()

        val (code, payload) = httpClient.newCall(httpRequest).await().use { it.code to it.body.string() }
        if (code !in 200..299) throw ProviderException("OpenAI request failed (HTTP $code): ${payload.take(500)}")

        val root = json.parseToJsonElement(payload).jsonObject
        val message = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonObject
            ?: throw ProviderException("OpenAI response had no choices")
        message["refusal"]?.jsonPrimitive?.contentOrNull?.let { throw ProviderException("OpenAI declined the request: $it") }
        val text = message["content"]?.jsonPrimitive?.contentOrNull
            ?: throw ProviderException("OpenAI returned no content")
        return ProviderResponse(text, root["model"]?.jsonPrimitive?.contentOrNull)
    }

    internal fun buildBody(request: GenerationRequest): JsonObject = buildJsonObject {
        put("model", model)
        put("max_completion_tokens", request.maxOutputTokens ?: maxOutputTokens)
        putJsonArray("messages") {
            request.systemInstruction?.let { system ->
                addJsonObject {
                    put("role", "system")
                    put("content", system)
                }
            }
            addJsonObject {
                put("role", "user")
                put("content", request.prompt)
            }
        }
        request.responseSchema?.let { schema ->
            putJsonObject("response_format") {
                put("type", "json_schema")
                putJsonObject("json_schema") {
                    put("name", "response")
                    put("strict", true)
                    put("schema", schema)
                }
            }
        }
    }

    private companion object {
        val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }
}

private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(
        object : Callback {
            override fun onResponse(call: Call, response: Response) =
                continuation.resume(response) { _, value, _ -> value.close() }
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)
        },
    )
}
