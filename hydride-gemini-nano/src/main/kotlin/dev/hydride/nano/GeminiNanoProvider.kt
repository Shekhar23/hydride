package dev.hydride.nano

import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.prompt.GenerateContentRequest
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.SystemInstruction
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import dev.hydride.ExecutionLocation
import dev.hydride.GenerationRequest
import dev.hydride.LlmProvider
import dev.hydride.ProviderAvailability
import dev.hydride.ProviderException
import dev.hydride.ProviderResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** Device-level state of Gemini Nano, independent of any request. */
public sealed interface NanoStatus {
    public data object Available : NanoStatus

    /** Supported, but the model isn't on the device yet. Call [GeminiNanoProvider.download]. */
    public data object Downloadable : NanoStatus
    public data object Downloading : NanoStatus

    /** The device or OS build has no AICore support for Gemini Nano. */
    public data object Unsupported : NanoStatus
    public data class Error(val message: String) : NanoStatus
}

public sealed interface NanoDownload {
    public data class Started(val totalBytes: Long) : NanoDownload
    public data class Progress(val downloadedBytes: Long) : NanoDownload
    public data object Completed : NanoDownload
    public data class Failed(val error: Throwable) : NanoDownload
}

/**
 * On-device provider backed by Gemini Nano through the ML Kit GenAI Prompt API (AICore).
 *
 * Nothing sent to this provider leaves the device, so Hydride does not mask PII for it.
 * Structured output is achieved by prompting plus validation in Hydride; when Nano produces
 * invalid JSON, Hydride falls back to the next provider.
 */
public class GeminiNanoProvider(
    private val model: GenerativeModel = Generation.getClient(),
) : LlmProvider, AutoCloseable {

    override val id: String = "gemini-nano"
    override val location: ExecutionLocation = ExecutionLocation.ON_DEVICE
    override val supportsNativeStructuredOutput: Boolean = false

    private var systemPromptSupported: Boolean? = null

    public suspend fun status(): NanoStatus = try {
        when (model.checkStatus()) {
            FeatureStatus.AVAILABLE -> NanoStatus.Available
            FeatureStatus.DOWNLOADABLE -> NanoStatus.Downloadable
            FeatureStatus.DOWNLOADING -> NanoStatus.Downloading
            else -> NanoStatus.Unsupported
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: GenAiException) {
        NanoStatus.Error("AICore error ${e.errorCode}: ${e.message}")
    }

    /** Downloads the model when [status] is [NanoStatus.Downloadable]. Collect to drive the download. */
    public fun download(): Flow<NanoDownload> = model.download().map { status ->
        when (status) {
            is DownloadStatus.DownloadStarted -> NanoDownload.Started(status.bytesToDownload)
            is DownloadStatus.DownloadProgress -> NanoDownload.Progress(status.totalBytesDownloaded)
            is DownloadStatus.DownloadFailed -> NanoDownload.Failed(status.e)
            else -> NanoDownload.Completed
        }
    }

    /** Loads the model into memory ahead of the first request to cut first-token latency. */
    public suspend fun warmup() {
        model.warmup()
    }

    override suspend fun availability(): ProviderAvailability = when (val status = status()) {
        NanoStatus.Available -> ProviderAvailability.Available
        NanoStatus.Downloadable -> ProviderAvailability.Unavailable("Gemini Nano is not downloaded yet")
        NanoStatus.Downloading -> ProviderAvailability.Unavailable("Gemini Nano is still downloading")
        NanoStatus.Unsupported -> ProviderAvailability.Unavailable("Gemini Nano is not supported on this device")
        is NanoStatus.Error -> ProviderAvailability.Unavailable(status.message)
    }

    override suspend fun generate(request: GenerationRequest): ProviderResponse {
        val response = try {
            model.generateContent(buildRequest(request))
        } catch (e: GenAiException) {
            throw ProviderException("Gemini Nano failed with AICore error ${e.errorCode}: ${e.message}", e)
        }
        val text = response.candidates.firstOrNull()?.text
        if (text.isNullOrBlank()) throw ProviderException("Gemini Nano returned no text")
        return ProviderResponse(text, model = "gemini-nano")
    }

    private suspend fun buildRequest(request: GenerationRequest): GenerateContentRequest {
        val system = request.systemInstruction
        val nativeSystem = system != null && supportsSystemPrompt()
        // Older Nano builds have no system role; fold the instruction into the prompt instead.
        val prompt = TextPart(if (system != null && !nativeSystem) "$system\n\n${request.prompt}" else request.prompt)
        val configure: GenerateContentRequest.Builder.() -> Unit = {
            request.temperature?.let { temperature = it }
            request.maxOutputTokens?.let { maxOutputTokens = it }
        }
        return if (nativeSystem) {
            generateContentRequest(SystemInstruction(system!!), prompt, configure)
        } else {
            generateContentRequest(prompt, configure)
        }
    }

    private suspend fun supportsSystemPrompt(): Boolean =
        systemPromptSupported ?: runCatching { model.isSystemPromptAvailable() }.getOrDefault(false)
            .also { systemPromptSupported = it }

    override fun close() {
        model.close()
    }
}
