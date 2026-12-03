package app.softfog.amvc.engine.geom

/** Colour matrix of the source's Y'CbCr (H.273 terms). */
enum class ColorMatrix(val native: Int) { BT601(0), BT709(1), BT2020(2) }

/** Transfer curve of the source. PQ and HLG are HDR and get tone-mapped. */
enum class ColorTransfer(val native: Int) { SDR(0), PQ(1), HLG(2) }

/**
 * What the downscale needs to know about a decoded picture.
 *
 * [width] x [height] is the stored (coded, cropped) luma size, odd sizes allowed (software
 * decoders give them; chroma planes round up); [sarNum]:[sarDen] the sample
 * aspect ratio; [rotation] the clockwise display rotation (0, 90, 180, 270). Samples are
 * [bits] wide, stored in 1 byte (8 bits) or 2 bytes shifted right by [shift] (P010: 6).
 */
data class SourcePicture(
    val width: Int,
    val height: Int,
    val sarNum: Int = 1,
    val sarDen: Int = 1,
    val rotation: Int = 0,
    val bits: Int = 8,
    val shift: Int = 0,
    val fullRange: Boolean = false,
    val matrix: ColorMatrix = defaultMatrix(height),
    val transfer: ColorTransfer = ColorTransfer.SDR,
    /** Source peak for tone mapping (HDR10 MaxCLL or mastering peak); 1000 nits when unknown. */
    val peakNits: Double = 1000.0,
) {
    init {
        require(width >= 1 && height >= 1) { "picture ${width}x$height" }
        require(sarNum > 0 && sarDen > 0) { "sample aspect ratio $sarNum:$sarDen" }
        require(rotation in setOf(0, 90, 180, 270)) { "rotation $rotation" }
        require(bits in 8..12 && (bits == 8 || shift + bits <= 16) && shift >= 0) { "bits $bits shift $shift" }
        require(peakNits > 0) { "peak $peakNits nits" }
    }

    /** Display aspect ratio: stored size times the sample aspect ratio, rotation applied. */
    val displayAspect: Double
        get() {
            val a = width.toDouble() * sarNum / (height.toDouble() * sarDen)
            return if (rotation % 180 == 0) a else 1.0 / a
        }

    companion object {
        /** H.273 practice when the stream says nothing: HD (720 lines or more) is BT.709. */
        fun defaultMatrix(height: Int): ColorMatrix = if (height >= 720) ColorMatrix.BT709 else ColorMatrix.BT601
    }
}

/**
 * Everything the native downscale (engine/src/main/cpp/scale.h) needs for one job: the
 * source rectangle in stored luma pixels (frame lines), the destination rectangle in the
 * upright output frame, and the conversions. See spec/03-geometry.md and 04-engine.md.
 */
data class ScalePlan(
    val source: SourcePicture,
    val placement: Placement,
    val srcX: Double,
    val srcY: Double,
    val srcWidth: Double,
    val srcHeight: Double,
    val outWidth: Int,
    val outHeight: Int,
) {
    companion object {
        /**
         * Places [source] in [profile]'s window and maps the display-oriented crop to stored
         * coordinates. Rotation r means the stored picture is turned r degrees clockwise for
         * display: at 90, display left is stored bottom and display top is stored left.
         */
        fun of(profile: OutputProfile, source: SourcePicture): ScalePlan {
            val p = Geometry.place(profile, source.displayAspect)
            // Stored-side crops (left, right, top, bottom) from display-side crops.
            val (l, r, t, b) = when (source.rotation) {
                0 -> listOf(p.cropLeft, p.cropRight, p.cropTop, p.cropBottom)
                90 -> listOf(p.cropTop, p.cropBottom, p.cropRight, p.cropLeft)
                180 -> listOf(p.cropRight, p.cropLeft, p.cropBottom, p.cropTop)
                else -> listOf(p.cropBottom, p.cropTop, p.cropLeft, p.cropRight)
            }
            val w = source.width.toDouble()
            val h = source.height.toDouble()
            return ScalePlan(
                source, p,
                srcX = l * w, srcY = t * h, srcWidth = (1.0 - l - r) * w, srcHeight = (1.0 - t - b) * h,
                outWidth = profile.frameWidth, outHeight = profile.frameHeight,
            )
        }
    }
}
