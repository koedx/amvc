package app.softfog.amvc.engine.bench

import app.softfog.amvc.engine.amv.AmvParams
import app.softfog.amvc.engine.amv.AmvReader
import app.softfog.amvc.engine.job.CheckpointStore
import app.softfog.amvc.engine.job.ConvertJob
import app.softfog.amvc.engine.job.JobCheckpoint
import app.softfog.amvc.engine.job.JobControl
import app.softfog.amvc.engine.job.JobInputs
import app.softfog.amvc.engine.job.JobOutcome
import app.softfog.amvc.engine.job.JobProgress
import app.softfog.amvc.engine.job.JobSettings
import app.softfog.amvc.engine.job.StopReason
import app.softfog.amvc.engine.storage.RandomAccessIo

/** A planned interruption of a conversion, once [fraction] of the expected frames is written. */
data class Interruption(val kind: Kind, val fraction: Double) {
    enum class Kind(val key: String) {
        /**
         * The job is dropped where it stands, as when its process dies: nothing buffered is
         * written and no checkpoint is made, so the file runs past the last checkpoint.
         */
        CRASH("crash"),

        /** The app's Pause: a checkpoint first, then the decoders are released. */
        PAUSE("pause"),
    }

    override fun toString() = "${kind.key}@$fraction"

    companion object {
        /** Parses "crash@0.3"; null when it is not of that form or the fraction is not inside 0 to 1. */
        fun parse(s: String): Interruption? {
            val kind = Kind.entries.firstOrNull { it.key == s.substringBefore('@') } ?: return null
            val f = s.substringAfter('@', "").toDoubleOrNull() ?: return null
            return if (f > 0.0 && f < 1.0) Interruption(kind, f) else null
        }
    }
}

/**
 * Runs [ConvertJob] to the end through planned interruptions, for the `convert` bench mode
 * (spec/07-ui.md, Bench plans). After each one everything is opened again and the job resumes
 * from the last stored checkpoint, or starts over when there is none yet, as the conversion
 * worker does. No Android code, so JVM tests run it with fakes.
 */
class ConvertTrial(
    private val params: AmvParams,
    private val settings: JobSettings,
    private val inputs: JobInputs,
    interruptions: List<Interruption>,
    /** Opens the output for one attempt and closes it afterwards. The control's stop ends the trial. */
    private val withOutput: ((RandomAccessIo, JobControl) -> JobOutcome) -> JobOutcome,
    private val nanos: () -> Long = System::nanoTime,
    private val onProgress: (JobProgress) -> Unit = {},
) {
    private class SimulatedCrash : RuntimeException("simulated crash")

    /** One interruption as it happened: the frames written, and the checkpoint resumed from (0: started over). */
    data class Stop(val kind: Interruption.Kind, val atFrame: Long, val resumedFrom: Long)

    class Result(
        val outcome: JobOutcome,
        val stops: List<Stop>,
        val checkpoints: Int,
        /** Times data was forced to disk (checkpoints and the finish), and what that took. */
        val forces: Int,
        val forceNanos: Long,
        val slowestForceNanos: Long,
    )

    private val totalFrames = Math.round(settings.durationUs * params.fpsNum.toDouble() / params.fpsDen / 1e6)
    private val pending = ArrayDeque(interruptions.sortedBy { it.fraction })
    private var forces = 0
    private var forceNanos = 0L
    private var slowestForce = 0L

    fun run(): Result {
        val stops = mutableListOf<Stop>()
        var checkpoints = 0
        var checkpoint: JobCheckpoint? = null
        while (true) {
            val next = pending.firstOrNull()
            val stopAt = next?.let { maxOf(1L, Math.round(it.fraction * totalFrames)) }
            var frames = checkpoint?.muxer?.videoFrames ?: 0L
            var interrupted = false
            val outcome = try {
                withOutput { io, base ->
                    val control = object : JobControl by base {
                        override fun stopRequested(): StopReason? {
                            base.stopRequested()?.let { return it }
                            if (next == null || frames < stopAt!!) return null
                            interrupted = true
                            if (next.kind == Interruption.Kind.CRASH) throw SimulatedCrash()
                            return StopReason.PAUSE
                        }
                    }
                    ConvertJob(params, settings.copy(progressIntervalMs = 0), inputs, Timed(io),
                        CheckpointStore { checkpoint = it; checkpoints++ }, control) { p ->
                        frames = p.outputFrames
                        onProgress(p)
                    }.run(checkpoint)
                }
            } catch (_: SimulatedCrash) {
                null
            }
            if (!interrupted) return Result(outcome!!, stops, checkpoints, forces, forceNanos, slowestForce)
            pending.removeFirst()
            stops += Stop(next!!.kind, frames, checkpoint?.muxer?.videoFrames ?: 0L)
        }
    }

    private inner class Timed(private val io: RandomAccessIo) : RandomAccessIo by io {
        override fun force() {
            val t = nanos()
            io.force()
            val took = nanos() - t
            forces++
            forceNanos += took
            slowestForce = maxOf(slowestForce, took)
        }
    }
}

/** Reads finished AMV files back: is one complete, and do two hold the same thing. */
object AmvVerify {
    /** What is wrong with a finished file that should hold [frames] frames, or null. */
    fun problem(io: RandomAccessIo, params: AmvParams, frames: Long, durationUs: Long): String? {
        val reader = try {
            AmvReader(io)
        } catch (e: IllegalArgumentException) {
            return e.message
        }
        val h = reader.header
        val s = reader.scan()
        return when {
            h.width != params.width || h.height != params.height -> "header says ${h.width}x${h.height}"
            !s.hasTrailer -> "no trailer: the chunks stop at byte ${s.stoppedAt} of ${io.size()}"
            s.videoChunks != frames -> "${s.videoChunks} video chunks, $frames frames written"
            s.audioChunks != s.videoChunks || s.pairs != s.videoChunks ->
                "${s.videoChunks} video and ${s.audioChunks} audio chunks in ${s.pairs} pairs"
            h.durationSeconds != durationUs / 1_000_000 -> "header says ${h.durationSeconds} s of ${durationUs / 1_000_000} s"
            else -> null
        }
    }

    class Comparison(
        val videoA: Long,
        val videoB: Long,
        val videoDiffering: Long,
        /** The first frame that differs, or -1. */
        val firstVideoDiffering: Long,
        val audioA: Long,
        val audioB: Long,
        val audioDiffering: Long,
        /** Audio blocks whose size differs: a real fault, unlike differing contents (below). */
        val audioSizeDiffering: Long,
    ) {
        /**
         * Same frames, same number and size of audio blocks. The contents of some audio blocks
         * may differ: the ADPCM encoder starts afresh at each resume (spec/04-engine.md, Job).
         */
        val equivalent: Boolean
            get() = videoA == videoB && videoDiffering == 0L && audioA == audioB && audioSizeDiffering == 0L
    }

    fun compare(a: RandomAccessIo, b: RandomAccessIo): Comparison {
        val ra = AmvReader(a)
        val rb = AmvReader(b)
        val counts = Array(2) { LongArray(2) }   // [file][stream]
        val differing = LongArray(2)
        var firstVideo = -1L
        var audioSize = 0L
        fun stream(n: Int) {
            val ia = ra.chunks().filter { it.stream == n }.iterator()
            val ib = rb.chunks().filter { it.stream == n }.iterator()
            while (ia.hasNext() && ib.hasNext()) {
                val ca = ia.next()
                val cb = ib.next()
                val at = counts[0][n]
                counts[0][n]++
                counts[1][n]++
                if (n == 1 && ca.size != cb.size) audioSize++
                if (ca.size != cb.size || !ra.data(ca).contentEquals(rb.data(cb))) {
                    if (n == 0 && firstVideo < 0) firstVideo = at
                    differing[n]++
                }
            }
            while (ia.hasNext()) { ia.next(); counts[0][n]++ }
            while (ib.hasNext()) { ib.next(); counts[1][n]++ }
        }
        stream(0)
        stream(1)
        return Comparison(counts[0][0], counts[1][0], differing[0], firstVideo, counts[0][1], counts[1][1], differing[1], audioSize)
    }
}
