package app.softfog.amvc.engine.media

import app.softfog.amvc.engine.amv.AmvVideoEncoder
import app.softfog.amvc.engine.geom.ColorMatrix
import app.softfog.amvc.engine.geom.ColorTransfer
import app.softfog.amvc.engine.geom.ScalePlan
import app.softfog.amvc.engine.geom.SourcePicture

/**
 * How a decoded picture is stored and coloured, as far as the decoder says. Null fields fall
 * back to the probe (VideoFrontEnd.sourcePicture).
 */
data class PictureFormat(
    val width: Int,
    val height: Int,
    /** From the decoder (software); null: the probe's. */
    val sar: Pair<Int, Int>? = null,
    val bits: Int = 8,
    /** Right shift of 2-byte samples (P010: 6, LSB-aligned: 0). */
    val shift: Int = 0,
    val fullRange: Boolean? = null,
    val matrix: ColorMatrix? = null,
    val transfer: ColorTransfer? = null,
    /** HDR peak from the picture's own metadata (nits). */
    val peakNits: Double? = null,
)

/** One decoded picture (a whole frame; fields are split by VideoFrontEnd). */
data class VideoPicture(
    val ptsUs: Long,
    /** 0 when the decoder does not say. */
    val durationUs: Long,
    val format: PictureFormat,
    /** Null: the decoder does not say (hardware); the probe's field order applies. */
    val interlaced: Boolean?,
    val topFieldFirst: Boolean,
    val corrupt: Boolean = false,
)

/**
 * One video back end (spec/04-engine.md, Decode front ends): hardware (MediaCodec fed from
 * FFmpeg's packets) or software (FFmpeg). Both give pictures with timestamps and scale the
 * current one straight into the AMV encoder's input picture. Not thread-safe.
 */
interface VideoSource : AutoCloseable {
    /** For logs and reports, e.g. "OMX.MTK.VIDEO.DECODER.AVC (hardware)". */
    val label: String
    val isHardware: Boolean

    /** Decodes the next picture; the previous one is released. Null at the end. */
    fun next(): VideoPicture?

    /** Scales the current picture with [plan] into [encoder]'s planes. [field]: -1 whole, 0 top, 1 bottom. */
    fun scale(plan: ScalePlan, field: Int, encoder: AmvVideoEncoder)

    /** Continues from the key frame at or before [us]; the caller drops earlier pictures. */
    fun seek(us: Long)

    /** Decode errors so far (damaged packets or pictures, demux errors). */
    val decodeErrors: Long
}

/** A hardware decoder failed, stalled or refused the stream; software takes over. */
class HardwareDecoderException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The source cannot be converted (RGB or palette video, Dolby Vision profile 5). */
class UnsupportedSourceException(message: String) : Exception(message)

/** Builds the downscale's view of a picture from the decoder's format and the probe. */
fun sourcePictureOf(format: PictureFormat, stream: ProbedStream): SourcePicture {
    val (sarNum, sarDen) = format.sar ?: stream.sar
    return SourcePicture(
        width = format.width,
        height = format.height,
        sarNum = sarNum,
        sarDen = sarDen,
        rotation = stream.rotation,
        bits = format.bits,
        shift = format.shift,
        fullRange = format.fullRange ?: stream.fullRange ?: false,
        matrix = format.matrix ?: stream.matrix ?: SourcePicture.defaultMatrix(format.height),
        transfer = format.transfer ?: stream.transfer,
        peakNits = stream.hdrPeakNits ?: format.peakNits ?: 1000.0,
    )
}
