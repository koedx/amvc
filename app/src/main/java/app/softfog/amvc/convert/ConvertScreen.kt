package app.softfog.amvc.convert

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.softfog.amvc.AppInfo
import app.softfog.amvc.bench.OverflowMenu
import app.softfog.amvc.data.ItemState
import app.softfog.amvc.engine.job.DamagePolicy
import app.softfog.amvc.engine.job.ProgressText
import app.softfog.core.update.ui.UpdateBanner

/** The v0.1 job screen (spec/07-ui.md, Convert tab). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConvertScreen(onAbout: () -> Unit, bottomBar: @Composable () -> Unit = {}, vm: ConvertViewModel = viewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val sourcePicker = rememberLauncherForActivityResult(OpenDocumentAt { vm.sourcePickerStart }) { uri -> if (uri != null) vm.pickSource(uri) }
    val folderPicker = rememberLauncherForActivityResult(OpenTreeAt()) { uri -> if (uri != null) vm.pickOutput(uri) }
    var confirmDiscard by remember { mutableStateOf(false) }

    state.preflight?.let { PreflightSheet(state, vm) }
    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard the partial output?") },
            text = { Text("The converted part is deleted; the source is not touched.") },
            confirmButton = { TextButton(onClick = { confirmDiscard = false; vm.discard() }) { Text("Discard") } },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Keep") } },
        )
    }

    Scaffold(
        bottomBar = bottomBar,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Convert")
                        Text(AppInfo.HUD, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                actions = { OverflowMenu(onAbout) },
            )
        },
    ) { padding ->
    Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 720.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            UpdateBanner(onOpen = onAbout)
            state.item?.let { ItemCard(state, vm, onDiscard = { confirmDiscard = true }) }
            Section("Source") {
                Text(
                    when {
                        state.probing -> "Reading…"
                        state.source != null -> state.source!!.displayName
                        else -> "No file picked"
                    },
                )
                state.source?.video?.let { Text(it.summary, style = MaterialTheme.typography.bodySmall) }
                state.source?.let { Text("Duration ${ConvertWorker.clock(it.durationUs)}", style = MaterialTheme.typography.bodySmall) }
                OutlinedButton(onClick = { sourcePicker.launch(arrayOf("video/*", "application/octet-stream")) }) { Text("Pick a video") }
            }
            Section("Output folder") {
                Text(state.outputLabel ?: "No folder picked")
                OutlinedButton(onClick = { folderPicker.launch(vm.outputPickerStart) }) { Text("Pick a folder") }
            }
            Section("Damaged source") {
                Choice("Convert what is readable", state.damagePolicy == DamagePolicy.CONVERT_READABLE) { vm.setDamagePolicy(DamagePolicy.CONVERT_READABLE) }
                Choice("Set aside", state.damagePolicy == DamagePolicy.SET_ASIDE) { vm.setDamagePolicy(DamagePolicy.SET_ASIDE) }
            }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(onClick = vm::checkBeforeStart, enabled = state.canStart, modifier = Modifier.fillMaxWidth()) {
                Text(if (state.checking) "Checking…" else "Start")
            }
        }
    }
    }
}

@Composable
private fun ItemCard(state: ConvertUiState, vm: ConvertViewModel, onDiscard: () -> Unit) {
    val item = state.item ?: return
    val live = state.live?.takeIf { it.itemId == item.id }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHighest)) {
        Column(Modifier.padding(16.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(item.sourceName, style = MaterialTheme.typography.titleMedium)
            val st = item.itemState
            Text(stateLabel(st) + (item.reason?.let { " · $it" } ?: ""), style = MaterialTheme.typography.bodyMedium)
            if (live != null) {
                val p = live.progress
                val frac = if (p.totalFrames > 0) (p.outputFrames.toFloat() / p.totalFrames).coerceIn(0f, 1f) else 0f
                LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                val fpsSource = item.durationUs.takeIf { it > 0 }?.let { p.totalFrames * 1e6 / it } ?: 25.0
                val remainingS = if (live.fps > 0) ((p.totalFrames - p.outputFrames).coerceAtLeast(0) / live.fps).toLong() else -1
                Text(ProgressText.frames(p), style = MaterialTheme.typography.bodySmall)
                // Video can only be decoded on from a key picture, so a resume first gets back to its place.
                val catchingUp = ProgressText.catchUpLeft(p, live.catchUpLeftMs?.let { ConvertWorker.clock(it * 1000) })
                catchingUp?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                val remaining = if (remainingS >= 0) ConvertWorker.clock(remainingS * 1_000_000) else "estimating…"
                Text("Elapsed ${ConvertWorker.clock(live.elapsedMs * 1000)}" + if (catchingUp == null) " · remaining $remaining" else "",
                    style = MaterialTheme.typography.bodySmall)
                if (catchingUp == null || live.fps > 0) Text(ProgressText.speed(live.fps, fpsSource), style = MaterialTheme.typography.bodySmall)
                Text(ProgressText.size(p), style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (st) {
                    ItemState.RUNNING, ItemState.QUEUED -> {
                        OutlinedButton(onClick = vm::pause) { Text("Pause") }
                        TextButton(onClick = vm::cancel) { Text("Cancel") }
                    }
                    ItemState.PAUSED, ItemState.INTERRUPTED -> {
                        Button(onClick = vm::resume) { Text("Resume") }
                        TextButton(onClick = vm::cancel) { Text("Cancel") }
                    }
                    ItemState.CANCELLED, ItemState.FAILED -> {
                        Button(onClick = vm::resume) { Text("Resume") }
                        TextButton(onClick = onDiscard) { Text("Discard") }
                    }
                    ItemState.NEEDS_ATTENTION -> {
                        Button(onClick = vm::restart) { Text("Restart") }
                        TextButton(onClick = vm::skip) { Text("Skip") }
                    }
                    ItemState.DONE, ItemState.DONE_WITH_WARNINGS -> {
                        TextButton(onClick = vm::dismiss) { Text("Dismiss") }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PreflightSheet(state: ConvertUiState, vm: ConvertViewModel) {
    val report = state.preflight ?: return
    ModalBottomSheet(onDismissRequest = vm::dismissPreflight) {
        Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 24.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Before starting", style = MaterialTheme.typography.titleLarge)
            report.blocker?.let { Text("Cannot convert: $it", color = MaterialTheme.colorScheme.error) }
            if (report.blocker == null) {
                if (report.audioNeedsAnswer) {
                    Text("Audio track", style = MaterialTheme.typography.titleSmall)
                    Text("No track in English; the file's default is suggested.", style = MaterialTheme.typography.bodySmall)
                    state.source?.audio?.forEach { s ->
                        Choice(s.summary + (s.title?.let { " · $it" } ?: ""), state.audioAnswer?.index == s.index) { vm.answerAudio(s) }
                    }
                }
                if (report.outputExists) {
                    Text("The output already exists", style = MaterialTheme.typography.titleSmall)
                    Choice("Keep it; write a numbered copy", state.conflictAnswer == "NUMBER") { vm.answerConflict("NUMBER") }
                    Choice("Overwrite it", state.conflictAnswer == "OVERWRITE") { vm.answerConflict("OVERWRITE") }
                }
                state.decision?.let { Text("Decoder: ${it.reason}", style = MaterialTheme.typography.bodySmall) }
                report.notes.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                val st = report.storage
                Text(
                    "Output about %s; %s".format(size(st.outputBytes),
                        if (state.freeKnown) "%s free (%s needed with margin)".format(size(st.freeBytes), size(st.neededBytes)) else "free space unknown here; checked while converting"),
                    style = if (st.stateUpFront) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall,
                )
                if (!st.fits) Text("Not enough space: %s missing".format(size(st.missingBytes)), color = MaterialTheme.colorScheme.error)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = vm::start, enabled = report.canStart) { Text("Start") }
                TextButton(onClick = vm::dismissPreflight) { Text("Cancel") }
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        content()
    }
}

@Composable
private fun Choice(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, onClick = onClick, role = Role.RadioButton),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label, Modifier.padding(start = 8.dp))
    }
}

private fun stateLabel(s: ItemState) = when (s) {
    ItemState.QUEUED -> "Starting"
    ItemState.RUNNING -> "Converting"
    ItemState.PAUSED -> "Paused"
    ItemState.INTERRUPTED -> "Interrupted"
    ItemState.CANCELLED -> "Cancelled"
    ItemState.DONE -> "Done"
    ItemState.DONE_WITH_WARNINGS -> "Done with warnings"
    ItemState.NEEDS_ATTENTION -> "Needs attention"
    ItemState.FAILED -> "Failed"
}

private fun size(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.2f GiB".format(bytes / 1073741824.0)
    else -> "%.0f MiB".format(bytes / 1048576.0)
}

/** The system file picker opened at [start] (D-059). */
private class OpenDocumentAt(private val start: () -> Uri?) : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).apply { start()?.let { putExtra(DocumentsContract.EXTRA_INITIAL_URI, it) } }
}

/** The folder picker, asking for a grant that can be persisted with write access. */
private class OpenTreeAt : ActivityResultContracts.OpenDocumentTree() {
    override fun createIntent(context: Context, input: Uri?): Intent =
        super.createIntent(context, input).addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
        )
}
