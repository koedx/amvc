package app.softfog.amvc.bench

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.softfog.amvc.AppInfo
import app.softfog.amvc.engine.bench.BenchMode
import app.softfog.amvc.engine.bench.BenchResult
import app.softfog.amvc.engine.geom.OutputProfile
import app.softfog.amvc.engine.jni.NativeBuildInfo

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BenchScreen(vm: BenchViewModel = viewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // Both pickers open where they were last used (D-059); the system picker treats it as a hint.
    val picker = rememberLauncherForActivityResult(OpenDocumentFrom { vm.videoPickerStart }) { uri ->
        if (uri != null) vm.pickSource(uri)
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) vm.checkStorage(uri)
    }
    KeepScreenOn(state.running)
    // Proves libamvc.so loads and runs on this device's CPU; shows the failure otherwise.
    val native = remember { NativeBuildInfo.load() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Decode benchmark")
                        Text(AppInfo.HUD, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        native.fold(
                            onSuccess = {
                                Text(it.summary, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            },
                            onFailure = {
                                Text(
                                    "Native library failed: ${it.message ?: it::class.simpleName}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            },
                        )
                    }
                },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 720.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                SourceCard(state, onPick = { picker.launch(arrayOf("video/*")) })
                if (state.source != null) SettingsCard(state, vm)
                RunCard(state, onRun = vm::run, onStop = vm::stop)
                StorageCard(state, onPick = { folderPicker.launch(vm.folderPickerStart) })
                if (state.reports.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Results", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        TextButton(onClick = { copy(context, state.reports.joinToString("\n\n")) }) { Text("Copy all") }
                        TextButton(onClick = vm::clearReports, enabled = !state.running) { Text("Clear") }
                    }
                    state.reports.forEach { ReportCard(it) }
                }
            }
        }
    }
}

@Composable
private fun SourceCard(state: BenchUiState, onPick: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Source", style = MaterialTheme.typography.titleMedium)
            val src = state.source
            when {
                state.probing -> Text("Reading file…")
                src != null -> {
                    Text(src.displayName, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        "${src.format} · ${BenchResult.formatDuration(src.durationUs)}" +
                            (src.sizeBytes?.let { " · %.1f MB".format(it / 1_048_576.0) } ?: "") +
                            " · ${src.audio.size} audio track" + (if (src.audio.size == 1) "" else "s"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    src.video?.let {
                        Text(it.summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                else -> Text("Pick a video to measure decode and downscale speed on this device.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            FilledTonalButton(onClick = onPick, enabled = !state.running) {
                Text(if (src == null) "Choose video" else "Choose another")
            }
        }
    }
}

@Composable
private fun SettingsCard(state: BenchUiState, vm: BenchViewModel) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Settings", style = MaterialTheme.typography.titleMedium)

            Label("Pipeline")
            Dropdown(BenchMode.entries, state.mode, { it.label }, vm::selectMode, !state.running)
            Hint(
                when (state.mode) {
                    BenchMode.GPU -> "Android's extractor; the decoder draws onto the GPU, which shrinks the picture. For comparison only."
                    BenchMode.CPU_COPY -> "Android's extractor; every full frame is copied into memory, as ffmpeg does. For comparison only."
                    BenchMode.NATIVE -> "The converter's path: FFmpeg reads the file, the chosen decoder decodes, the native downscale reads the frames in place."
                    BenchMode.NATIVE_ENCODE -> "As Native, then the AMV encoder: the whole video path except writing the file."
                    BenchMode.AUDIO -> "The converter's audio: decode, downmix to mono, resample to 22050 Hz, limiter."
                },
            )

            if (state.mode == BenchMode.AUDIO) {
                Label("Audio track")
                if (state.audioStreams.isEmpty()) Hint("No audio track.")
                else {
                    val selected = state.audioStreams.firstOrNull { it.index == state.audioIndex } ?: state.audioStreams[0]
                    Dropdown(state.audioStreams, selected, { "s${it.index} · ${it.summary}" }, { vm.selectAudio(it.index) }, !state.running)
                    state.audioChoice?.let { Hint("Rule: s${it.stream?.index} (${it.reason})") }
                }
            } else {
                Label("Decoder")
                state.selectedDecoder?.let { sel ->
                    Dropdown(state.decoders, sel, { it.label }, { vm.selectDecoder(state.decoders.indexOf(it)) }, !state.running)
                }
                state.rule?.let { Hint("Decoder rule: ${it.reason}") }
            }

            if (state.mode != BenchMode.AUDIO) {
                Label("Output size")
                Segmented(OutputProfile.ALL, state.profile, { it.label }, vm::selectProfile, !state.running && state.mode != BenchMode.CPU_COPY)
            }

            Label("Time limit")
            Segmented(TIME_LIMITS, state.timeLimitMs, { it?.let { ms -> "${ms / 1000} s" } ?: "Whole file" }, vm::selectTimeLimit, !state.running)
        }
    }
}

@Composable
private fun <T> Dropdown(options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit, enabled: Boolean) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
            Text(label(selected), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { o ->
                DropdownMenuItem(text = { Text(label(o)) }, onClick = { onSelect(o); open = false })
            }
        }
    }
}

@Composable
private fun Hint(text: String) =
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun RunCard(state: BenchUiState, onRun: () -> Unit, onStop: () -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val p = state.progress
            if (state.running) {
                if (p == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else LinearProgressIndicator(progress = { p.fraction }, modifier = Modifier.fillMaxWidth())
                Text(
                    if (p == null) "Starting decoder…"
                    else "%.0f%% · %.1f s · decoded %d (%.1f fps) · output %d (%.1f fps)".format(
                        p.fraction * 100, p.elapsedMs / 1000.0, p.framesDecoded, p.decodeFps, p.framesOutput, p.outputFps),
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedButton(onClick = onStop) { Text("Stop") }
            } else {
                Button(onClick = onRun, enabled = state.canRun) { Text("Run benchmark") }
                if (state.source != null) state.blocker?.let { Hint(it) }
                Hint("For valid timings: other apps closed, screen on, tablet cool.")
            }
        }
    }
}

@Composable
private fun StorageCard(state: BenchUiState, onPick: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Storage check", style = MaterialTheme.typography.titleMedium)
            Text(
                "Reserves 64 MiB in a folder without growing the file, truncates as resume and finish do, " +
                    "and reports whether the space is taken and given back. Needs about 130 MiB free; " +
                    "the temporary file is deleted.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (state.storageChecking) LinearProgressIndicator(Modifier.fillMaxWidth())
            FilledTonalButton(onClick = onPick, enabled = !state.storageChecking && !state.running) {
                Text("Check a folder…")
            }
        }
    }
}

@Composable
private fun ReportCard(text: String) {
    Card(Modifier.fillMaxWidth()) {
        SelectionContainer {
            Text(
                text,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.horizontalScroll(rememberScrollState()).padding(16.dp),
            )
        }
    }
}

@Composable
private fun Label(text: String) =
    Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun <T> Segmented(options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit, enabled: Boolean) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        options.forEachIndexed { i, option ->
            SegmentedButton(
                selected = option == selected,
                onClick = { onSelect(option) },
                shape = SegmentedButtonDefaults.itemShape(i, options.size),
                enabled = enabled,
            ) { Text(label(option), maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    }
}

@Composable
private fun KeepScreenOn(on: Boolean) {
    val activity = LocalActivity.current ?: return
    DisposableEffect(on) {
        if (on) activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
}

/**
 * The system file picker opened at [start] (DocumentsContract.EXTRA_INITIAL_URI, API 26+): a
 * folder's document URI, or a file's, whose folder the picker then shows.
 */
private class OpenDocumentFrom(private val start: () -> Uri?) : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).apply {
            start()?.let { putExtra(DocumentsContract.EXTRA_INITIAL_URI, it) }
        }
}

private fun copy(context: Context, text: String) {
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("amvc benchmark", text))
}
