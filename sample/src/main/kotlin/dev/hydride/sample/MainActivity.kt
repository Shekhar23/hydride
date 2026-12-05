package dev.hydride.sample

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.hydride.Attempt
import dev.hydride.AttemptOutcome
import dev.hydride.ExecutionLocation
import dev.hydride.PiiPolicy
import dev.hydride.RoutingPolicy
import dev.hydride.nano.NanoStatus

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                HydrideScreen()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HydrideScreen(viewModel: HydrideViewModel = viewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    Scaffold(topBar = { TopAppBar(title = { Text("Hydride") }) }) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ProvidersCard(state, onDownload = viewModel::downloadNano, onRefresh = viewModel::refreshNanoStatus)

            OutlinedTextField(
                value = state.prompt,
                onValueChange = viewModel::onPromptChange,
                label = { Text("Prompt") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 4,
            )

            Labeled("Routing") {
                ChoiceRow(
                    options = RoutingPolicy.entries,
                    selected = state.routing,
                    label = {
                        when (it) {
                            RoutingPolicy.PREFER_ON_DEVICE -> "Hybrid"
                            RoutingPolicy.ON_DEVICE_ONLY -> "Device only"
                            RoutingPolicy.CLOUD_ONLY -> "Cloud only"
                        }
                    },
                    onSelect = viewModel::onRoutingChange,
                )
            }
            Labeled("PII before cloud calls") {
                ChoiceRow(
                    options = PiiPolicy.entries,
                    selected = state.piiPolicy,
                    label = { it.name.lowercase().replaceFirstChar(Char::uppercase) },
                    onSelect = viewModel::onPiiPolicyChange,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Use response cache", modifier = Modifier.weight(1f))
                Switch(checked = state.useCache, onCheckedChange = viewModel::onUseCacheChange)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = viewModel::generateText, enabled = !state.running, modifier = Modifier.weight(1f)) {
                    Text("Generate")
                }
                OutlinedButton(onClick = viewModel::extractTicket, enabled = !state.running, modifier = Modifier.weight(1f)) {
                    Text("Extract ticket")
                }
            }

            if (state.running) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(12.dp))
                    Text("Routing…")
                }
            }
            state.outcome?.let { ResultCard(it) }
            state.error?.let { ErrorCard(it, state.failedAttempts) }
        }
    }
}

@Composable
private fun ProvidersCard(state: UiState, onDownload: () -> Unit, onRefresh: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Providers", style = MaterialTheme.typography.titleMedium)
            val nano = when (val status = state.nanoStatus) {
                null -> "checking…"
                NanoStatus.Available -> "ready"
                NanoStatus.Downloadable -> "supported, not downloaded"
                NanoStatus.Downloading -> "downloading"
                NanoStatus.Unsupported -> "not supported on this device"
                is NanoStatus.Error -> status.message
            }
            Text("On-device · Gemini Nano: $nano")
            state.downloadProgress?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            if (state.nanoStatus == NanoStatus.Downloadable) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onDownload) { Text("Download model") }
                    OutlinedButton(onClick = onRefresh) { Text("Refresh") }
                }
            }
            Text(
                "Cloud fallback: " + state.cloudProviders.ifEmpty { listOf("none, add keys to local.properties") }.joinToString(),
            )
        }
    }
}

@Composable
private fun ResultCard(outcome: RunOutcome) {
    val onDevice = outcome.location == ExecutionLocation.ON_DEVICE
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (onDevice) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer,
        ),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AssistChip(onClick = {}, label = { Text(if (onDevice) "On-device" else "Cloud") })
                AssistChip(onClick = {}, label = { Text("${outcome.latencyMs} ms") })
                if (outcome.fromCache) AssistChip(onClick = {}, label = { Text("Cached") })
            }
            Text(
                "${outcome.providerId}${outcome.model?.let { " · $it" } ?: ""}" +
                    if (outcome.piiRedactions > 0) " · ${outcome.piiRedactions} PII values masked" else "",
                style = MaterialTheme.typography.labelLarge,
            )
            HorizontalDivider()
            SelectionContainer { Text(outcome.output, fontFamily = FontFamily.Monospace.takeIf { outcome.output.startsWith("{") }) }
            outcome.attempts.lastOrNull { it.sentPrompt != null }?.let { attempt ->
                HorizontalDivider()
                Text("What left the device", fontWeight = FontWeight.SemiBold)
                Text(attempt.sentPrompt!!, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
            if (outcome.attempts.size > 1) {
                HorizontalDivider()
                Attempts(outcome.attempts)
            }
        }
    }
}

@Composable
private fun ErrorCard(message: String, attempts: List<Attempt>) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("No provider could answer", fontWeight = FontWeight.SemiBold)
            Text(message, style = MaterialTheme.typography.bodySmall)
            if (attempts.isNotEmpty()) Attempts(attempts)
        }
    }
}

@Composable
private fun Attempts(attempts: List<Attempt>) {
    Text("Route taken", fontWeight = FontWeight.SemiBold)
    attempts.forEachIndexed { index, attempt ->
        val outcome = when (val o = attempt.outcome) {
            AttemptOutcome.Succeeded -> "answered"
            is AttemptOutcome.Skipped -> "skipped: ${o.reason}"
            is AttemptOutcome.Failed -> "failed: ${o.error.message}"
        }
        Text("${index + 1}. ${attempt.providerId} (${attempt.durationMs} ms) $outcome", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Labeled(label: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge)
        content()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T> ChoiceRow(options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        options.forEachIndexed { index, option ->
            SegmentedButton(
                selected = option == selected,
                onClick = { onSelect(option) },
                shape = SegmentedButtonDefaults.itemShape(index, options.size),
            ) { Text(label(option)) }
        }
    }
}
