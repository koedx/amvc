package app.softfog.amvc.bench

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.Log
import app.softfog.amvc.AppInfo
import app.softfog.amvc.convert.SafFiles
import app.softfog.amvc.engine.bench.AudioPick
import app.softfog.amvc.engine.bench.BenchConfig
import app.softfog.amvc.engine.bench.BenchMode
import app.softfog.amvc.engine.bench.BenchPlan
import app.softfog.amvc.engine.bench.BenchProgress
import app.softfog.amvc.engine.bench.ClipMatcher
import app.softfog.amvc.engine.bench.ConvertBench
import app.softfog.amvc.engine.bench.ConvertConfig
import app.softfog.amvc.engine.bench.DecodeBench
import app.softfog.amvc.engine.bench.DecoderPick
import app.softfog.amvc.engine.bench.PlanResults
import app.softfog.amvc.engine.bench.PlanRun
import app.softfog.amvc.engine.media.AudioTrackChooser
import app.softfog.amvc.engine.media.DeviceDecoders
import app.softfog.amvc.engine.media.MediaProbe
import app.softfog.amvc.engine.media.SourceProbe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.FileOutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** What the plan runner is doing, for the screen. */
data class PlanStatus(
    val runIndex: Int,
    val runTotal: Int,
    val runId: String,
    val clip: String,
    /** Waiting for the device to cool or pausing; null while a run is measuring. */
    val waiting: String?,
)

/**
 * Runs a bench plan (D-061): each run in turn over the clips folder, one at a time, writing the
 * results file after every run. Never asks anything mid-run: a missing clip, an unusable
 * decoder or a failed run is recorded and the plan goes on. A run that stops giving progress is
 * asked to stop; if it still does not return, the plan ends (the decode thread cannot be killed).
 * Convert runs write their files into a new folder beside the clips.
 */
class PlanRunner(
    private val context: Context,
    private val bench: DecodeBench,
) {
    private val stop = AtomicBoolean(false)
    private val convertBench = ConvertBench(context)

    fun requestStop() {
        stop.set(true)
        stopRun()
    }

    private fun stopRun() {
        bench.requestStop()
        convertBench.requestStop()
    }

    class Outcome(val json: String, val resultsUri: Uri?, val writeError: String?)

    suspend fun run(
        scope: CoroutineScope,
        plan: BenchPlan,
        tree: Uri,
        onStatus: (PlanStatus) -> Unit,
        onProgress: (BenchProgress?) -> Unit,
        onResults: (String) -> Unit,
    ): Outcome {
        stop.set(false)
        val resolver = context.contentResolver
        val clips = withContext(Dispatchers.IO) { listClips(tree) }
        val results = PlanResults(plan.name, AppInfo.HUD, deviceLine(), utc())
        var resultsUri: Uri? = null
        var writeError: String? = null
        val folder = SafFiles.folderDocUri(tree)
        // A new name every time: earlier results are never overwritten.
        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).format(Instant.now())
        val outputs = Outputs(folder, "converted-${plan.name}-$stamp")
        withContext(Dispatchers.IO) {
            runCatching {
                resultsUri = DocumentsContract.createDocument(resolver, folder, "application/json", "bench-${plan.name}-$stamp.json")
                    ?: error("the folder refused a new file")
            }.onFailure { writeError = "Results file not created (${it.message}); use Copy." }
        }
        fun save(status: String, finished: String?): String {
            val json = results.toJson(status, finished, plan.runs.size)
            resultsUri?.let { uri ->
                runCatching {
                    resolver.openFileDescriptor(uri, "wt")!!.use { pfd ->
                        FileOutputStream(pfd.fileDescriptor).use { out ->
                            out.write(json.toByteArray())
                            out.flush()
                            out.fd.sync()
                        }
                    }
                }.onFailure { writeError = "Results file not written (${it.message}); use Copy." }
            }
            onResults(json)
            return json
        }

        var finalStatus = "done"
        save("running", null)
        for ((i, run) in plan.runs.withIndex()) {
            if (stop.get()) { finalStatus = "stopped"; break }
            fun status(waiting: String?) = onStatus(PlanStatus(i + 1, plan.runs.size, run.id, run.clip, waiting))
            status(null)
            val match = ClipMatcher.match(run.clip, clips.keys)
            val path = (match as? ClipMatcher.Result.Found)?.path
            if (path == null) {
                val reason = when (match) {
                    is ClipMatcher.Result.Several -> "several files match: ${match.paths.take(5).joinToString()}"
                    else -> "no file matches"
                }
                results.entries += PlanResults.Entry(run, "skipped", null, reason, utc(), 0, emptyList())
                save("running", null)
                continue
            }
            val waited = coolDown(run, ::status)
            if (stop.get()) { finalStatus = "stopped"; break }
            if (run.settings.pauseMs > 0) {
                status("pause ${run.settings.pauseMs / 1000} s")
                sleepUnlessStopped(run.settings.pauseMs)
                if (stop.get()) { finalStatus = "stopped"; break }
            }
            status(null)
            val started = utc()
            val prepared = withContext(Dispatchers.IO) { runCatching { prepare(run, clips.getValue(path)) } }
            val config = prepared.getOrElse { e ->
                results.entries += PlanResults.Entry(run, "error", path, "probe failed: ${e.message}", started, waited, emptyList())
                save("running", null)
                continue
            }
            if (config is Prep.Skip) {
                results.entries += PlanResults.Entry(run, "skipped", path, config.reason, started, waited, emptyList())
                save("running", null)
                continue
            }
            config as Prep.Ready
            val converting = run.settings.mode == BenchMode.CONVERT
            val lastProgress = AtomicLong(SystemClock.elapsedRealtime())
            onProgress(null)
            val job = scope.async {
                runCatching {
                    val progress = { p: BenchProgress ->
                        lastProgress.set(SystemClock.elapsedRealtime())
                        onProgress(p)
                    }
                    if (converting) convert(run, config.config, outputs, progress)
                    else Ran(bench.run(config.config, progress).lines, null)
                }
            }
            var stallStopAt = 0L
            var hung = false
            while (!job.isCompleted) {
                delay(500)
                val now = SystemClock.elapsedRealtime()
                if (stallStopAt == 0L && now - lastProgress.get() > run.settings.stallMs) {
                    Log.w(TAG, "${run.id}: no progress for ${run.settings.stallMs / 1000} s, stopping it")
                    stopRun()
                    stallStopAt = now
                }
                if (stallStopAt != 0L && now - stallStopAt > STOP_GRACE_MS) { hung = true; break }
            }
            onProgress(null)
            if (hung) {
                results.entries += PlanResults.Entry(run, "hung", path,
                    "no progress for ${run.settings.stallMs / 1000} s and no stop within ${STOP_GRACE_MS / 1000} s; plan ended",
                    started, waited, emptyList())
                finalStatus = "aborted"
                break
            }
            val result = job.await()
            result.fold(
                onSuccess = { r ->
                    val lines = r.lines + listOfNotNull(
                        config.decoderNote,
                        if (stallStopAt != 0L) "plan     stopped after ${run.settings.stallMs / 1000} s without progress" else null,
                    )
                    val problem = if (stallStopAt != 0L) "stalled" else r.problem
                    results.entries += PlanResults.Entry(run, if (problem != null) "error" else "ok", path, problem, started, waited, lines)
                },
                onFailure = { e ->
                    results.entries += PlanResults.Entry(run, "error", path, e.message ?: e::class.simpleName, started, waited, emptyList())
                },
            )
            if (stop.get()) { finalStatus = "stopped"; break }
            save("running", null)
        }
        val json = save(finalStatus, utc())
        return Outcome(json, resultsUri, writeError)
    }

    private class Ran(val lines: List<String>, val problem: String?)

    /** The files of a plan's convert runs, in a folder made when the first one starts. */
    private inner class Outputs(private val parent: Uri, private val name: String) {
        private var folder: Uri? = null
        private val taken = mutableSetOf<String>()
        /** Finished files by run id, for later runs to compare with. */
        val byRun = mutableMapOf<String, Uri>()

        fun create(file: String): Uri {
            val resolver = context.contentResolver
            val dir = folder ?: (DocumentsContract.createDocument(resolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, name)
                ?: error("the clips folder refused a new folder")).also { folder = it }
            return SafFiles.createOutput(resolver, dir, file, taken).also { taken += file }
        }
    }

    /** One convert run: its file is kept only when it is finished and the plan keeps it. */
    private suspend fun convert(run: PlanRun, config: BenchConfig, outputs: Outputs, onProgress: (BenchProgress) -> Unit): Ran {
        val resolver = context.contentResolver
        val name = if (run.keep) SafFiles.outputName(config.source.displayName) else "${run.id}.amv"
        val file = withContext(Dispatchers.IO) { outputs.create(name) }
        var kept = false
        try {
            val r = convertBench.run(
                ConvertConfig(config, run.interrupt, file, run.compare?.let(outputs.byRun::get), run.compare), onProgress)
            var lines = r.lines
            if (r.finished && run.keep) {
                kept = true
                val renamed = withContext(Dispatchers.IO) {
                    if (SafFiles.canRename(resolver, file)) DocumentsContract.renameDocument(resolver, file, name) ?: file else null
                }
                outputs.byRun[run.id] = renamed ?: file
                lines = lines + ("file     $name" + if (renamed == null) " (written directly: this folder can't rename files)" else "")
            }
            return Ran(lines, r.problem)
        } finally {
            if (!kept) withContext(NonCancellable + Dispatchers.IO) { runCatching { DocumentsContract.deleteDocument(resolver, file) } }
        }
    }

    private sealed interface Prep {
        class Ready(val config: BenchConfig, val decoderNote: String?) : Prep
        class Skip(val reason: String) : Prep
    }

    /** Probes the clip and turns the run's settings into a bench config, as the bench screen does. */
    private fun prepare(run: PlanRun, uri: Uri): Prep {
        val s = run.settings
        val source = SourceProbe.probe(context, uri)
        if (s.mode == BenchMode.AUDIO) {
            val choice = AudioTrackChooser.choose(source.streams)
            val (audio, reason) = when (val a = s.audio) {
                AudioPick.Rule -> choice.stream to choice.reason
                is AudioPick.Stream -> source.audio.firstOrNull { it.index == a.index } to "picked by the plan"
            }
            audio ?: return Prep.Skip(if (s.audio == AudioPick.Rule) "no audio track" else "no audio stream ${(s.audio as AudioPick.Stream).index}")
            return Prep.Ready(BenchConfig(uri, source, source.video, null, null, null, audio, reason, s.mode, s.profile, s.limitMs), null)
        }
        val video = source.video ?: return Prep.Skip("no video track")
        video.unsupportedReason?.let { return Prep.Skip(it) }
        val options = DeviceDecoders.optionsFor(video)
        val rule = DeviceDecoders.decide(source, video, options)
        val chosen: String? = when (val d = s.decoder) {
            DecoderPick.Rule -> rule.hardware
            DecoderPick.Software -> null
            DecoderPick.Hardware -> options.firstOrNull { it.isHardware }?.name
                ?: return Prep.Skip("no hardware decoder for this stream")
            is DecoderPick.Named -> options.firstOrNull { it.name.contains(d.part, ignoreCase = true) }?.name
                ?: return Prep.Skip("no decoder named like \"${d.part}\" (${options.joinToString { it.name }.ifEmpty { "none" }})")
        }
        val ruleText = rule.reason + if (chosen == rule.hardware) "" else " · overridden by the plan"
        val extractor = if (s.mode == BenchMode.GPU || s.mode == BenchMode.CPU_COPY) {
            if (chosen == null) return Prep.Skip("${s.mode.label} needs a MediaCodec decoder")
            runCatching { MediaProbe.probe(context, uri) }.getOrNull()
                ?: return Prep.Skip("Android's extractor cannot read this file")
        } else null
        val audioChoice = AudioTrackChooser.choose(source.streams)
        val note = "plan     decoder \"${s.decoder.key}\" → ${chosen ?: "FFmpeg software"}"
        return Prep.Ready(BenchConfig(uri, source, video, extractor, chosen, ruleText,
            audioChoice.stream, audioChoice.reason, s.mode, s.profile, s.limitMs), note)
    }

    /** Waits up to the run's limit for thermal status "none"; returns the time waited. */
    private suspend fun coolDown(run: PlanRun, status: (String?) -> Unit): Long {
        val power = context.getSystemService(PowerManager::class.java)
        val start = SystemClock.elapsedRealtime()
        while (!stop.get() && power.currentThermalStatus > PowerManager.THERMAL_STATUS_NONE) {
            val waited = SystemClock.elapsedRealtime() - start
            if (waited >= run.settings.coolWaitMs) break
            status("cooling: thermal ${thermal(power.currentThermalStatus)}, waited ${waited / 1000} of ${run.settings.coolWaitMs / 1000} s")
            delay(1000)
        }
        return SystemClock.elapsedRealtime() - start
    }

    private suspend fun sleepUnlessStopped(ms: Long) {
        val end = SystemClock.elapsedRealtime() + ms
        while (!stop.get() && SystemClock.elapsedRealtime() < end) delay(250)
    }

    /**
     * Files in the clips folder and its subfolders (three levels), by path relative to it.
     * Partial downloads (`.part`) and hidden entries are left out.
     */
    private fun listClips(tree: Uri): Map<String, Uri> {
        val out = linkedMapOf<String, Uri>()
        val resolver = context.contentResolver
        fun walk(docId: String, prefix: String, depth: Int) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            resolver.query(children, arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            ), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val name = c.getString(1) ?: continue
                    if (name.startsWith(".") || name.endsWith(".part")) continue
                    if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (depth < 3) walk(id, "$prefix$name/", depth + 1)
                    } else {
                        out["$prefix$name"] = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                    }
                }
            }
        }
        walk(DocumentsContract.getTreeDocumentId(tree), "", 1)
        return out
    }

    private fun deviceLine(): String =
        "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · " +
            "${Build.SUPPORTED_ABIS.firstOrNull()} · ${Runtime.getRuntime().availableProcessors()} cores"

    private fun thermal(s: Int) = app.softfog.amvc.engine.bench.BenchResult.thermalName(s)

    companion object {
        private const val TAG = "amvc-plan"
        private const val STOP_GRACE_MS = 60_000L

        fun utc(): String = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString()
    }
}
