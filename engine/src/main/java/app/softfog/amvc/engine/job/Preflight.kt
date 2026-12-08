package app.softfog.amvc.engine.job

import app.softfog.amvc.engine.amv.AmvParams
import app.softfog.amvc.engine.geom.OutputProfile
import app.softfog.amvc.engine.media.AudioTrackChooser
import app.softfog.amvc.engine.media.SourceInfo
import app.softfog.amvc.engine.storage.RandomAccessIo
import java.nio.ByteBuffer
import java.security.MessageDigest

/** Output size estimate against free space (spec/05-resume-state.md, Storage). */
data class StorageEstimate(val outputBytes: Long, val marginBytes: Long, val freeBytes: Long) {
    val neededBytes: Long get() = outputBytes + marginBytes
    val fits: Boolean get() = freeBytes >= neededBytes
    val missingBytes: Long get() = maxOf(0L, neededBytes - freeBytes)
    /** 1 GiB or more is stated before starting. */
    val stateUpFront: Boolean get() = outputBytes >= 1L shl 30

    companion object {
        /** Bytes per output frame assumed until real video is measured (10-size-quality.md: up to 4.4 KB). */
        const val VIDEO_BYTES_PER_FRAME = 4_400L

        fun of(durationUs: Long, profile: OutputProfile, freeBytes: Long, alreadyWritten: Long = 0): StorageEstimate {
            val params = AmvParams(profile.frameWidth, profile.frameHeight, profile.fpsNum, profile.fpsDen)
            val frames = durationUs * profile.fpsNum / (profile.fpsDen * 1_000_000L)
            val perFrame = VIDEO_BYTES_PER_FRAME + params.blockBytes + 16   // two chunk headers
            val total = AmvParams.HEADER_SIZE + frames * perFrame + 16
            val remaining = maxOf(0L, total - alreadyWritten)
            return StorageEstimate(remaining, maxOf(64L shl 20, remaining / 10), freeBytes)
        }
    }
}

/**
 * The single-file preflight (spec/06-batch-naming.md, Preflight review): everything the run will
 * need decided before it starts. [blocker] stops it; [audioNeedsAnswer] and [outputExists] are
 * questions; the rest is shown.
 */
data class PreflightReport(
    val blocker: String?,
    val audio: AudioTrackChooser.Choice,
    val outputExists: Boolean,
    val storage: StorageEstimate,
    val notes: List<String>,
) {
    val audioNeedsAnswer: Boolean get() = audio.needsReview
    val canStart: Boolean get() = blocker == null && storage.fits
}

object Preflight {
    fun check(
        source: SourceInfo,
        profile: OutputProfile,
        preferredLanguage: String,
        outputExists: Boolean,
        freeBytes: Long,
    ): PreflightReport {
        val video = source.video
        val audio = AudioTrackChooser.choose(source.streams, preferredLanguage)
        val blocker = when {
            video == null && source.audio.isNotEmpty() -> "audio-only file: not converted"
            video == null -> "no video stream"
            video.unsupportedReason != null -> video.unsupportedReason
            source.durationUs <= 0 -> "the file states no duration"
            else -> null
        }
        val notes = buildList {
            if (audio.stream == null && blocker == null) add("no audio track: the output's sound is silent")
            audio.stream?.let { add("audio: ${it.summary} (${audio.reason})") }
        }
        return PreflightReport(blocker, audio, outputExists, StorageEstimate.of(source.durationUs, profile, freeBytes), notes)
    }
}

/**
 * Identifies a source between preflight, checkpoints and resume (spec/05-resume-state.md,
 * Resume): size, modified time and SHA-256 of the first and last 64 KiB.
 */
data class SourceFingerprint(val size: Long, val modifiedMs: Long, val headSha256: String, val tailSha256: String) {
    companion object {
        const val BLOCK = 64 * 1024

        fun of(size: Long, modifiedMs: Long, io: RandomAccessIo): SourceFingerprint {
            fun hash(at: Long, n: Int): String {
                val buf = ByteBuffer.allocate(n)
                var pos = at
                while (buf.hasRemaining()) {
                    val k = io.read(buf, pos)
                    if (k < 0) break
                    pos += k
                }
                buf.flip()
                return MessageDigest.getInstance("SHA-256").digest(ByteArray(buf.remaining()).also { buf.get(it) })
                    .joinToString("") { "%02x".format(it) }
            }
            val head = minOf(size, BLOCK.toLong()).toInt()
            val tailAt = maxOf(0L, size - BLOCK)
            return SourceFingerprint(size, modifiedMs, hash(0, head), hash(tailAt, (size - tailAt).toInt()))
        }
    }
}
