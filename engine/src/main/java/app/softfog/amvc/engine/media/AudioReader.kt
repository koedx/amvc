package app.softfog.amvc.engine.media

import android.content.Context
import android.net.Uri
import app.softfog.amvc.engine.jni.AmvcNative
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/** Audio reader counters (decode.h, AmvAudioStats). Sample counts of gaps and overlaps are at the input rate. */
data class AudioStats(
    val decodeErrors: Long,
    val gaps: Long,
    val gapSamples: Long,
    val overlaps: Long,
    val overlapSamples: Long,
    val discontinuities: Long,
    val limitedSamples: Long,
    val outputSamples: Long,
    /** Largest absolute sample before the limiter, 1.0 = full scale. */
    val peakIn: Double,
)

/**
 * One audio stream as 22050 Hz mono 16-bit samples on the video's timeline (spec/04-engine.md,
 * Decode front ends): sample 0 is at [originUs], the first video picture. FFmpeg decodes,
 * libswresample downmixes and resamples, amvc's limiter catches peaks. Not thread-safe.
 */
class AudioReader(context: Context, uri: Uri, val stream: ProbedStream, val originUs: Long) : AutoCloseable {
    private var handle: Long = context.contentResolver.openFileDescriptor(uri, "r")!!.use {
        AmvcNative.arOpen(it.fd, stream.index, originUs)
    }
    private val statsBuf = LongArray(9)

    /** Reads up to [max] samples into [dst] (direct, from position 0); returns the count, 0 at the end. */
    fun read(dst: ByteBuffer, max: Int = dst.capacity() / 2): Int {
        check(handle != 0L) { "closed" }
        require(dst.isDirect && dst.order() == ByteOrder.nativeOrder()) { "dst must be a direct buffer in native order" }
        return AmvcNative.arRead(handle, dst, max)
    }

    /** Continues from [us]; the next sample is output sample round((us - originUs) * 22050 / 1e6). */
    fun seek(us: Long) = AmvcNative.arSeek(handle, us)

    /**
     * Continues so that the next sample read is output sample [sample] (a resume: the muxer's
     * audio sample count). Decoding restarts [prerollSamples] earlier and that output is
     * discarded, so the decoder, resampler and limiter have settled (D-068).
     */
    fun seekToSample(sample: Long, prerollSamples: Long = PREROLL_SAMPLES) =
        AmvcNative.arSeekSample(handle, sample, prerollSamples)

    val stats: AudioStats
        get() {
            AmvcNative.arStats(handle, statsBuf)
            val s = statsBuf
            return AudioStats(s[0], s[1], s[2], s[3], s[4], s[5], s[6], s[7], s[8] / 1e6)
        }

    /** The downmix in use, e.g. "5.1(side) -> mono (BS.775): FL 0.500 ...". */
    val downmix: String get() = AmvcNative.arDownmix(handle)

    override fun close() {
        if (handle != 0L) AmvcNative.arClose(handle)
        handle = 0L
    }

    companion object {
        /** 500 ms: codec overlap (Opus asks for 80 ms) and about 5 of the limiter's 80 ms release constants. */
        const val PREROLL_SAMPLES = 11_025L
    }
}

/**
 * Audio track choice (spec/04-engine.md, Audio track): among tracks in the preferred language,
 * the one flagged default, otherwise the first; a single track whatever its language;
 * commentary and description tracks never automatically. Otherwise the choice goes to the
 * preflight review, with the file's default track (or the first) as the suggested answer.
 */
object AudioTrackChooser {
    data class Choice(val stream: ProbedStream?, val reason: String, val needsReview: Boolean)

    fun choose(streams: List<ProbedStream>, preferredLanguage: String = "eng"): Choice {
        val audio = streams.filter { it.isAudio }
        if (audio.isEmpty()) return Choice(null, "no audio track", false)
        if (audio.size == 1) return Choice(audio[0], "single track", false)
        val usable = audio.filter { it.disposition.none { d -> d in EXCLUDED } }.ifEmpty { audio }
        val want = normalise(preferredLanguage)
        val matching = usable.filter { it.language?.let(::normalise) == want }
        if (matching.isNotEmpty()) {
            val pick = matching.firstOrNull { "default" in it.disposition } ?: matching[0]
            return Choice(pick, "language match ($preferredLanguage)", false)
        }
        val suggested = usable.firstOrNull { "default" in it.disposition } ?: usable[0]
        return Choice(suggested, "no track in $preferredLanguage: review (suggested: default or first)", true)
    }

    private val EXCLUDED = setOf("comment", "visual_impaired", "descriptions")

    // ISO 639-2 bibliographic codes that differ from the terminology codes Java's Locale gives.
    private val BIBLIOGRAPHIC = mapOf(
        "ger" to "deu", "fre" to "fra", "chi" to "zho", "cze" to "ces", "dut" to "nld", "gre" to "ell",
        "per" to "fas", "rum" to "ron", "slo" to "slk", "alb" to "sqi", "arm" to "hye", "baq" to "eus",
        "bur" to "mya", "geo" to "kat", "ice" to "isl", "mac" to "mkd", "mao" to "mri", "may" to "msa",
        "tib" to "bod", "wel" to "cym",
    )

    /** Two- and three-letter codes to one three-letter form. */
    fun normalise(code: String): String {
        val c = code.trim().lowercase(Locale.ROOT)
        BIBLIOGRAPHIC[c]?.let { return it }
        if (c.length == 2) return runCatching { Locale(c).isO3Language }.getOrNull()?.takeIf { it.isNotEmpty() } ?: c
        return c
    }
}
