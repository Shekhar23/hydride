package dev.hydride.sample

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.hydride.Attempt
import dev.hydride.ExecutionLocation
import dev.hydride.Hydride
import dev.hydride.HydrideException
import dev.hydride.HydrideResult
import dev.hydride.LlmProvider
import dev.hydride.PiiPolicy
import dev.hydride.RequestOptions
import dev.hydride.RoutingPolicy
import dev.hydride.anthropic.ClaudeEffort
import dev.hydride.anthropic.ClaudeProvider
import dev.hydride.cache.FileResponseCache
import dev.hydride.generateStructured
import dev.hydride.nano.GeminiNanoProvider
import dev.hydride.nano.NanoDownload
import dev.hydride.nano.NanoStatus
import dev.hydride.openai.OpenAiProvider
import dev.hydride.pii.PiiDetectors
import dev.hydride.pii.PiiMasker
import dev.hydride.structured.LlmDescription
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

private const val SAMPLE_PROMPT =
    "Hi, this is Priya Sharma. I was charged twice for my annual plan on card 4111 1111 1111 1111. " +
        "Please refund one of the charges. You can reach me at priya.sharma@example.com or +91 98765 43210."

@Serializable
enum class TicketCategory { BILLING, TECHNICAL, ACCOUNT, OTHER }

@Serializable
enum class Urgency { LOW, MEDIUM, HIGH }

@Serializable
data class SupportTicket(
    val customerName: String,
    val email: String?,
    val phone: String?,
    val category: TicketCategory,
    val urgency: Urgency,
    @LlmDescription("One sentence describing the customer's problem")
    val summary: String,
)

data class RunOutcome(
    val output: String,
    val providerId: String,
    val location: ExecutionLocation,
    val model: String?,
    val latencyMs: Long,
    val fromCache: Boolean,
    val piiRedactions: Int,
    val attempts: List<Attempt>,
)

data class UiState(
    val prompt: String = SAMPLE_PROMPT,
    val routing: RoutingPolicy = RoutingPolicy.PREFER_ON_DEVICE,
    val piiPolicy: PiiPolicy = PiiPolicy.MASK,
    val useCache: Boolean = true,
    val nanoStatus: NanoStatus? = null,
    val downloadProgress: String? = null,
    val cloudProviders: List<String> = emptyList(),
    val running: Boolean = false,
    val outcome: RunOutcome? = null,
    val error: String? = null,
    val failedAttempts: List<Attempt> = emptyList(),
)

class HydrideViewModel(application: Application) : AndroidViewModel(application) {

    private val nano = GeminiNanoProvider()
    private val cloudProviders: List<LlmProvider> = buildList {
        if (BuildConfig.ANTHROPIC_API_KEY.isNotBlank()) {
            add(ClaudeProvider(apiKey = BuildConfig.ANTHROPIC_API_KEY, effort = ClaudeEffort.LOW))
        }
        if (BuildConfig.OPENAI_API_KEY.isNotBlank() && BuildConfig.OPENAI_MODEL.isNotBlank()) {
            add(OpenAiProvider(apiKey = BuildConfig.OPENAI_API_KEY, model = BuildConfig.OPENAI_MODEL))
        }
    }
    private val cache = FileResponseCache(File(application.cacheDir, "hydride"))
    private val prettyJson = Json { prettyPrint = true }

    private val _state = MutableStateFlow(UiState(cloudProviders = cloudProviders.map { it.id }))
    val state: StateFlow<UiState> = _state.asStateFlow()

    init {
        refreshNanoStatus()
    }

    fun onPromptChange(value: String) = _state.update { it.copy(prompt = value) }
    fun onRoutingChange(value: RoutingPolicy) = _state.update { it.copy(routing = value) }
    fun onPiiPolicyChange(value: PiiPolicy) = _state.update { it.copy(piiPolicy = value) }
    fun onUseCacheChange(value: Boolean) = _state.update { it.copy(useCache = value) }

    fun refreshNanoStatus() {
        viewModelScope.launch { _state.update { it.copy(nanoStatus = nano.status()) } }
    }

    fun downloadNano() {
        viewModelScope.launch {
            nano.download().collect { event ->
                val progress = when (event) {
                    is NanoDownload.Started -> "Starting (${event.totalBytes / 1_000_000} MB)"
                    is NanoDownload.Progress -> "${event.downloadedBytes / 1_000_000} MB downloaded"
                    NanoDownload.Completed -> null
                    is NanoDownload.Failed -> "Download failed: ${event.error.message}"
                }
                _state.update { it.copy(downloadProgress = progress) }
            }
            refreshNanoStatus()
        }
    }

    fun generateText() = run { hydride, prompt, options ->
        hydride.generate(prompt, options).toOutcome { it }
    }

    fun extractTicket() = run { hydride, prompt, options ->
        hydride.generateStructured<SupportTicket>(prompt, options)
            .toOutcome { prettyJson.encodeToString(SupportTicket.serializer(), it) }
    }

    private fun run(block: suspend (Hydride, String, RequestOptions) -> RunOutcome) {
        val current = _state.value
        _state.update { it.copy(running = true, error = null, outcome = null, failedAttempts = emptyList()) }
        viewModelScope.launch {
            val hydride = Hydride {
                provider(nano)
                cloudProviders.forEach(::provider)
                piiPolicy = current.piiPolicy
                piiMasker = PiiMasker(PiiDetectors.DEFAULT_WITH_INDIA)
                cache = this@HydrideViewModel.cache
            }
            val options = RequestOptions(routing = current.routing, useCache = current.useCache)
            try {
                val outcome = block(hydride, current.prompt, options)
                _state.update { it.copy(running = false, outcome = outcome) }
            } catch (e: HydrideException) {
                _state.update { it.copy(running = false, error = e.message, failedAttempts = e.attempts) }
            }
        }
    }

    private fun <T> HydrideResult<T>.toOutcome(render: (T) -> String) = RunOutcome(
        output = render(value),
        providerId = providerId,
        location = location,
        model = model,
        latencyMs = latencyMs,
        fromCache = fromCache,
        piiRedactions = piiRedactions,
        attempts = attempts,
    )

    override fun onCleared() {
        nano.close()
    }
}
