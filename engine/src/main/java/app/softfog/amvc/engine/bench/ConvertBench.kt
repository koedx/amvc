package app.softfog.amvc.engine.bench

import android.content.Context
import android.net.Uri
import android.util.Log
import app.softfog.amvc.engine.amv.AmvParams
import app.softfog.amvc.engine.job.DeviceInputs
import app.softfog.amvc.engine.job.JobControl
import app.softfog.amvc.engine.job.JobOutcome
import app.softfog.amvc.engine.job.JobSettings
import app.softfog.amvc.engine.job.StopReason
import app.softfog.amvc.engine.storage.FdIo
import app.softfog.amvc.engine.storage.Reservation
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** One `convert` run. */
class ConvertConfig(
    val bench: BenchConfig,
    val interruptions: List<Interruption>,
    /** The file to write, already created. */
    val output: Uri,
    /** An earlier run's output that this one must match, and that run's id. */
    val compareWith: Uri?,
    val compareId: String?,
)

/** [problem] is null for a complete file that passed every check. */
class ConvertResult(val lines: List<String>, val finished: Boolean, val problem: String?)

/**
 * Converts a source with the real job ([ConvertTrial] around ConvertJob), then reads the file
 * back: complete, and the same as an uninterrupted run's where the plan asks for that. The
 * conversion worker adds the database row per checkpoint and the notification.
 */
class ConvertBench(private val context: Context) {
    private val stopRequested = AtomicBoolean(false)

    /** Ends the current run at the next frame; its output is incomplete. */
    fun requestStop() = stopRequested.set(true)

    suspend fun run(config: ConvertConfig, onProgress: (BenchProgress) -> Unit): ConvertResult {
        stopRequested.set(false)
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "amvc-convert-bench") }
        try {
            return withContext(executor.asCoroutineDispatcher()) { convert(config, onProgress) }
        } finally {
            executor.shutdown()
        }
    }

    private fun convert(config: ConvertConfig, onProgress: (BenchProgress) -> Unit): ConvertResult {
        val b = config.bench
        val profile = b.profile
        val params = AmvParams(profile.frameWidth, profile.frameHeight, profile.fpsNum, profile.fpsDen)
        val usPerFrame = 1e6 * profile.fpsDen / profile.fpsNum
        val resolver = context.contentResolver
        val lines = sourceLines(b).toMutableList()
        var lastDecoder = b.decoderName
        var lastProgress = 0L
        val meter = RunMeter(context)
        try {
            val trial = ConvertTrial(
                params,
                JobSettings(durationUs = b.source.durationUs, hardwareDecoder = b.decoderName),
                DeviceInputs(context, b.uri, b.source, b.video!!, b.audio, profile),
                config.interruptions,
                withOutput = { attempt ->
                    resolver.openFileDescriptor(config.output, "rw")!!.use { pfd ->
                        attempt(FdIo(pfd.fileDescriptor), object : JobControl {
                            override fun stopRequested() = if (stopRequested.get()) StopReason.CANCEL else null
                            override fun freeBytes() = Reservation.freeBytes(pfd.fileDescriptor)
                            override fun reserve(offset: Long, bytes: Long) {
                                Reservation.reserve(pfd.fd, offset, bytes)
                            }
                        })
                    }
                },
            ) { p ->
                lastDecoder = p.hardwareDecoder
                val now = meter.elapsed
                if (now - lastProgress >= PROGRESS_INTERVAL_MS) {
                    lastProgress = now
                    onProgress(BenchProgress(p.outputFrames, p.outputFrames, now, (p.outputFrames * usPerFrame).toLong(),
                        b.source.durationUs, null))
                }
            }
            meter.startLoop()
            val r = trial.run()
            val elapsed = meter.elapsed
            val tail = meter.tail()   // the decoders are closed: the memory at the end is what the job left

            lines += "decoder  ${lastDecoder ?: "FFmpeg software"}"
            b.ruleText?.let { lines += "rule     $it" }
            if (b.decoderName != null && lastDecoder == null) lines += "fallback from ${b.decoderName} to software"
            lines += "audio    " + (b.audio?.let { "s${it.index} ${it.summary}" + (b.audioReason?.let { why -> " ($why)" } ?: "") } ?: "none: silence")
            lines += "mode     ${b.mode.label} → ${profile.label} @ ${profile.fps.toInt()} fps"
            if (config.interruptions.isNotEmpty()) {
                lines += "stops    " + r.stops.joinToString(", ") {
                    "${it.kind.key} at ${it.atFrame} → " + if (it.resumedFrom > 0) "resumed from ${it.resumedFrom}" else "started over"
                }.ifEmpty { "none" }
            }
            val problem: String?
            val outcome = r.outcome
            when (outcome) {
                is JobOutcome.Finished -> {
                    val f = outcome.result
                    val c = outcome.counters
                    val secs = elapsed / 1000.0
                    val bytesPerFrame = f.bytes.toDouble() / maxOf(1L, f.videoFrames)
                    lines += "ended    " + if (outcome.warnings) "done with warnings" else "done"
                    lines += "output   %d frames · %.1f fps · %.2fx realtime".format(
                        f.videoFrames, if (secs > 0) f.videoFrames / secs else 0.0, if (secs > 0) f.durationMicros / 1e6 / secs else 0.0)
                    lines += "time     %.1f s wall · media %.1f s of %.1f s".format(secs, outcome.convertedUs / 1e6, outcome.expectedUs / 1e6)
                    lines += "size     %.2f MB · %.2f KB/frame with sound".format(f.bytes / 1_048_576.0, bytesPerFrame / 1024)
                    lines += "frames   ${c.repeatedFrames} repeated · ${c.droppedPictures} dropped · ${c.discontinuities} jumps · " +
                        "${f.repeatedVideo} added for longer audio · ${f.paddedAudio} silent blocks added"
                    lines += "errors   ${c.damageErrors} decode errors · ${c.corruptPictures} corrupt pictures · ${c.leadingErrors} before the start"
                    lines += "disk     %d checkpoints · %d forced writes, %.0f ms in all (%.2f%% of the time), slowest %.0f ms".format(
                        r.checkpoints, r.forces, r.forceNanos / 1e6, if (elapsed > 0) r.forceNanos / 1e4 / elapsed else 0.0, r.slowestForceNanos / 1e6)
                    problem = check(config, params, outcome, r.stops.size, lines)
                }
                is JobOutcome.Stopped -> {
                    problem = if (outcome.reason == StopReason.STORAGE_FULL) "storage full" else "stopped"
                    lines += "ended    $problem at frame ${outcome.checkpoint.muxer.videoFrames}"
                }
                is JobOutcome.SetAside -> {
                    problem = "set aside: ${outcome.reason}"
                    lines += "ended    $problem"
                }
            }
            lines += tail
            return ConvertResult(lines, outcome is JobOutcome.Finished, problem).also { Log.i(TAG, lines.joinToString("\n")) }
        } finally {
            meter.close()
        }
    }

    /** Reads the output back; adds the check and compare lines and returns the first problem. */
    private fun check(config: ConvertConfig, params: AmvParams, out: JobOutcome.Finished, stops: Int, lines: MutableList<String>): String? {
        val resolver = context.contentResolver
        return resolver.openFileDescriptor(config.output, "r")!!.use { pfd ->
            val io = FdIo(pfd.fileDescriptor)
            val bad = AmvVerify.problem(io, params, out.result.videoFrames, out.result.durationMicros)
            lines += "check    " + (bad ?: "complete file: header, every pair and the trailer")
            var problem = bad?.let { "the file is not right: $it" }
            if (config.interruptions.size != stops) {
                problem = problem ?: "only $stops of ${config.interruptions.size} interruptions happened"
            }
            if (config.compareId != null) {
                val other = config.compareWith
                if (other == null) {
                    lines += "compare  ${config.compareId} left no output"
                    problem = problem ?: "nothing to compare with"
                } else if (bad == null) {
                    val c = resolver.openFileDescriptor(other, "r")!!.use { AmvVerify.compare(FdIo(it.fileDescriptor), io) }
                    lines += "compare  with ${config.compareId}: " +
                        (if (c.videoA != c.videoB) "video ${c.videoA} against ${c.videoB} frames, " else "") +
                        (if (c.videoDiffering == 0L) "video identical" else "${c.videoDiffering} video frames differ from frame ${c.firstVideoDiffering}") +
                        (if (c.audioA != c.audioB) ", audio ${c.audioA} against ${c.audioB} blocks" else "") +
                        ", ${c.audioDiffering} of ${c.audioB} audio blocks differ" +
                        (if (c.audioSizeDiffering > 0) " (${c.audioSizeDiffering} in size)" else "")
                    if (!c.equivalent) problem = problem ?: "the resumed output differs from ${config.compareId}"
                }
            }
            problem
        }
    }

    private companion object {
        const val TAG = "amvc-convert-bench"
        const val PROGRESS_INTERVAL_MS = 250L
    }
}
