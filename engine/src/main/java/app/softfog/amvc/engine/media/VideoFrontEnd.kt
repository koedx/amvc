package app.softfog.amvc.engine.media

import android.content.Context
import android.net.Uri
import android.util.Log
import app.softfog.amvc.engine.amv.AmvVideoEncoder
import app.softfog.amvc.engine.geom.OutputProfile
import app.softfog.amvc.engine.geom.ScalePlan
import app.softfog.amvc.engine.geom.SourcePicture

/**
 * The converter's video input for one source (spec/04-engine.md, Decode front ends): opens the
 * chosen back end, falls back to software when the hardware decoder fails (continuing after the
 * last picture it gave), splits interlaced frames into two timed fields, and replans the
 * downscale when the picture's size, pixel format or pixel shape changes. The output frame size
 * never changes. Not thread-safe; [close] when done.
 */
class VideoFrontEnd(
    private val context: Context,
    private val uri: Uri,
    val source: SourceInfo,
    val stream: ProbedStream,
    private val profile: OutputProfile,
    /** MediaCodec decoder name, or null for software. */
    hardwareDecoder: String?,
    private val softwareThreads: Int = 0,
    private val useNeon: Boolean = true,
) : AutoCloseable {

    /** One picture to consider for output: a whole frame (field -1) or one field of a frame. */
    data class Picture(val ptsUs: Long, val field: Int, val corrupt: Boolean)

    private var backend: VideoSource
    private var frame: VideoPicture? = null
    private var pendingSecondField: Picture? = null
    private var current: Picture? = null
    private var lastFramePts = Long.MIN_VALUE
    private var skipUntilPts = Long.MIN_VALUE
    /** The last [seek]'s target: a fallback before reaching it goes there again. */
    private var seekTarget = Long.MIN_VALUE
    private var errorsBefore = 0L

    /** The downscale plan for the current picture. */
    var plan: ScalePlan? = null
        private set
    private var planSource: SourcePicture? = null

    /** Times the plan was rebuilt after the first (size, pixel format or pixel shape changed). */
    var replans = 0
        private set

    /** Why the hardware decoder was given up, or null. */
    var fallbackReason: String? = null
        private set

    /** Frames decoded, and interlaced ones among them. */
    var framesDecoded = 0L
        private set
    var interlacedFrames = 0L
        private set

    init {
        stream.unsupportedReason?.let { throw UnsupportedSourceException(it) }
        backend = if (hardwareDecoder == null) software() else try {
            HardwareVideoSource(context, uri, stream, hardwareDecoder, useNeon)
        } catch (e: HardwareDecoderException) {
            fallbackReason = e.message
            Log.w(TAG, "hardware decoder not usable, software instead", e)
            software()
        }
    }

    private fun software() = SoftwareVideoSource(context, uri, stream, softwareThreads, useNeon)

    /** The back end in use now. */
    val label: String get() = backend.label
    val isHardware: Boolean get() = backend.isHardware

    /** Decode errors over the whole run, back ends included. */
    val decodeErrors: Long get() = errorsBefore + backend.decodeErrors

    /** The next picture (frame or field), or null at the end. */
    fun next(): Picture? {
        pendingSecondField?.let {
            pendingSecondField = null
            current = it
            return it
        }
        while (true) {
            val f = nextFrame() ?: return null.also { current = null }
            if (f.ptsUs <= skipUntilPts) continue   // already given by the hardware decoder
            skipUntilPts = Long.MIN_VALUE
            framesDecoded++
            lastFramePts = f.ptsUs
            frame = f
            replanIfNeeded(f)
            val interlaced = f.interlaced ?: stream.interlaced
            if (!interlaced) {
                return Picture(f.ptsUs, -1, f.corrupt).also { current = it }
            }
            interlacedFrames++
            val top = if (f.interlaced == null) stream.topFieldFirst else f.topFieldFirst
            val first = if (top) 0 else 1
            val dur = if (f.durationUs > 0) f.durationUs else stream.fps?.let { (1_000_000 / it).toLong() } ?: 40_000L
            pendingSecondField = Picture(f.ptsUs + dur / 2, 1 - first, f.corrupt)
            return Picture(f.ptsUs, first, f.corrupt).also { current = it }
        }
    }

    private fun nextFrame(): VideoPicture? = try {
        backend.next()
    } catch (e: HardwareDecoderException) {
        fallBack(e)
        backend.next()
    }

    private fun fallBack(e: HardwareDecoderException) {
        Log.w(TAG, "hardware decoder failed, continuing in software", e)
        fallbackReason = e.message
        errorsBefore += backend.decodeErrors
        backend.close()
        backend = software()
        if (seekTarget != Long.MIN_VALUE && lastFramePts < seekTarget) {
            // It failed after a seek, before reaching the target: go to the same place, or
            // software would decode everything from the start of the file.
            backend.seek(seekTarget)
            skipUntilPts = lastFramePts
        } else if (lastFramePts != Long.MIN_VALUE) {
            backend.seek(lastFramePts)
            skipUntilPts = lastFramePts
        }
    }

    private fun replanIfNeeded(f: VideoPicture) {
        val sp = sourcePictureOf(f.format, stream)
        if (sp == planSource) return
        if (planSource != null) replans++
        planSource = sp
        plan = ScalePlan.of(profile, sp)
    }

    /** Scales the current picture into [encoder]'s input picture. */
    fun scaleInto(encoder: AmvVideoEncoder) {
        val p = current ?: error("no current picture")
        backend.scale(plan ?: error("no plan"), p.field, encoder)
    }

    /**
     * Continues at [us], from the key picture at or before it: the pictures in between come first,
     * and the caller drops them (so it can show how far the decoder has caught up, and stop).
     * Software skips those that no other picture needs.
     */
    fun seek(us: Long) {
        pendingSecondField = null
        current = null
        backend.seek(us)
        seekTarget = us
        skipUntilPts = Long.MIN_VALUE
        lastFramePts = Long.MIN_VALUE
    }

    override fun close() {
        backend.close()
    }

    private companion object {
        const val TAG = "amvc-video"
    }
}
