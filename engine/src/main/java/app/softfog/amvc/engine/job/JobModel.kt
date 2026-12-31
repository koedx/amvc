package app.softfog.amvc.engine.job

import app.softfog.amvc.engine.amv.AmvCheckpoint
import app.softfog.amvc.engine.amv.AmvResult
import app.softfog.amvc.engine.geom.FrameDecimator
import java.nio.ByteBuffer

/** One picture to consider for output: a whole frame (field -1) or one field. */
data class JobPicture(val ptsUs: Long, val corrupt: Boolean)

/** The job's video: decoder, front end and AMV video encoder together. */
interface VideoInput : AutoCloseable {
    /** The next picture, or null at the end. */
    fun next(): JobPicture?

    /** Scales and encodes the current picture into [out] (position 0, limit = size); returns the size. */
    fun encode(out: ByteBuffer): Int

    /**
     * Continues from the key picture at or before [us]. The pictures before [us] may come first
     * (not necessarily all of them); the job drops them.
     */
    fun seek(us: Long)

    /** A buffer that holds any encoded picture. */
    val maxPacketSize: Int

    /** Decode errors so far (counted by the readers). */
    val decodeErrors: Long

    /** The hardware decoder in use, or null for software (stored so a resume reuses it). */
    val hardwareDecoder: String?
}

/** The job's audio: 22050 Hz mono 16-bit samples on the video's timeline. */
interface AudioInput : AutoCloseable {
    /** Reads up to [max] samples into [dst] from index 0; 0 at the end. */
    fun read(dst: ShortArray, max: Int): Int

    /** Continues at output sample [sample] (with pre-roll). */
    fun seekToSample(sample: Long)

    val decodeErrors: Long
}

/** AMV ADPCM: one block per call; only the last block may be short. */
interface AudioBlockEncoder : AutoCloseable {
    /** Encodes [count] samples of [samples] into [out] (position 0, limit = size); returns the size. */
    fun encode(samples: ShortArray, count: Int, out: ByteBuffer): Int

    val blockBytes: Int
}

/** Opens the job's inputs. */
interface JobInputs {
    /** [hardwareDecoder]: a MediaCodec decoder name, or null for software. */
    fun openVideo(hardwareDecoder: String?): VideoInput

    /** Null when the job has no audio track (silent blocks are written). */
    fun openAudio(originUs: Long): AudioInput?

    fun openAudioEncoder(samplesPerBlock: Int): AudioBlockEncoder
}

/** What the job asks of its runner between pictures. */
interface JobControl {
    /** A reason to stop at the next checkpoint, or null to go on. */
    fun stopRequested(): StopReason?

    /** Free bytes on the output's volume. */
    fun freeBytes(): Long

    /** Reserves [bytes] past [offset] of the output (keep-size fallocate where supported). */
    fun reserve(offset: Long, bytes: Long) {}
}

/** Stores checkpoints. Called only after the data they describe is on disk. */
fun interface CheckpointStore {
    fun save(checkpoint: JobCheckpoint)
}

enum class DamagePolicy { CONVERT_READABLE, SET_ASIDE }

data class JobSettings(
    /** Probed duration of the source, µs (progress, the audio tail cap, the warnings rule). */
    val durationUs: Long,
    val damagePolicy: DamagePolicy = DamagePolicy.CONVERT_READABLE,
    /** Output seconds between checkpoints (a profile setting, 5 s by default). */
    val checkpointSeconds: Int = 5,
    /** Below this much free space at a checkpoint the job stops with [StopReason.STORAGE_FULL]. */
    val minFreeBytes: Long = 64L shl 20,
    /** Size estimate per output frame (reservation, early projection): video plus one audio block, with chunk headers. */
    val estimatedBytesPerFrame: Long = 4_400 + 449 + 16,
    /** The decoder the rule (or the user) chose for a new run. */
    val hardwareDecoder: String? = null,
    /** Progress callbacks at most this often. */
    val progressIntervalMs: Long = 250,
)

enum class StopReason { PAUSE, CANCEL, STORAGE_FULL, TIME_LIMIT, UPDATE }

data class JobCounters(
    /** Video and audio decode errors that count as damage (not those before the first clean picture). */
    val damageErrors: Long = 0,
    /** Decode errors not counted as damage: before the first clean picture, or decoded again on resume. */
    val leadingErrors: Long = 0,
    /** Pictures dropped because they were flagged corrupt (after the first clean one). */
    val corruptPictures: Long = 0,
    val repeatedFrames: Long = 0,
    val droppedPictures: Long = 0,
    val discontinuities: Long = 0,
)

/** Everything a resume needs; stored after the muxer forced the data to disk. */
data class JobCheckpoint(
    val muxer: AmvCheckpoint,
    /** Timeline origin (first clean picture), µs; sample 0 of the audio. */
    val originUs: Long,
    /** Frame-rate conversion state; null before the first picture. */
    val decimator: FrameDecimator.State?,
    /** Audio samples consumed from the reader. */
    val audioSamples: Long,
    val videoEnded: Boolean,
    val audioEnded: Boolean,
    val hardwareDecoder: String?,
    val counters: JobCounters,
)

data class JobProgress(
    val outputFrames: Long,
    /** Expected output frames from the probed duration. */
    val totalFrames: Long,
    val bytesWritten: Long,
    /** Projected final size from the bytes per frame so far. */
    val projectedBytes: Long,
    val hardwareDecoder: String?,
    val counters: JobCounters,
    /** After a resume, until the decoder is back where the output stopped. Else null. */
    val catchUp: CatchUp? = null,
)

/** The way from the key picture to the place where the output stopped, in source time. */
data class CatchUp(val doneUs: Long, val totalUs: Long) {
    val fraction: Double get() = if (totalUs > 0) (doneUs.toDouble() / totalUs).coerceIn(0.0, 1.0) else 1.0
}

sealed interface JobOutcome {
    /** The file is complete; [warnings]: damage errors, or the output ends over 1 s short. */
    data class Finished(
        val result: AmvResult,
        val warnings: Boolean,
        val counters: JobCounters,
        /** Output duration against the probed duration, µs. */
        val convertedUs: Long,
        val expectedUs: Long,
    ) : JobOutcome

    /** Stopped at [checkpoint] (already stored); resumable. */
    data class Stopped(val reason: StopReason, val checkpoint: JobCheckpoint) : JobOutcome

    /** The item needs attention; the caller deletes the `.part`. */
    data class SetAside(val reason: String, val counters: JobCounters) : JobOutcome
}
