package app.softfog.amvc.engine.geom

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Output profile: the fixed AMV frame, the part of it the player's panel actually shows
 * (the "visible window"), and the output frame rate. See spec/03-geometry.md.
 */
data class OutputProfile(
    val id: String,
    val label: String,
    val frameWidth: Int,
    val frameHeight: Int,
    val windowX: Int,
    val windowY: Int,
    val windowWidth: Int,
    val windowHeight: Int,
    val fpsNum: Int = 25,
    val fpsDen: Int = 1,
    /** Sources wider than this have their sides trimmed toward it before fitting. */
    val maxSourceAspect: Double = 64.0 / 45.0,
    /** At most this share of the source width is trimmed (0.2: exactly the 16:9 amount). */
    val maxTrimShare: Double = 0.2,
) {
    init {
        require(frameWidth % 16 == 0 && frameHeight % 16 == 0) { "AMV frame sides must be multiples of 16" }
        require(windowX >= 0 && windowY >= 0) { "window offset must be non-negative" }
        require(windowX % 2 == 0 && windowY % 2 == 0 && windowWidth % 2 == 0 && windowHeight % 2 == 0) {
            "window offset and size must be even (4:2:0 chroma)"
        }
        require(windowX + windowWidth <= frameWidth && windowY + windowHeight <= frameHeight) { "window must fit inside the frame" }
        require(fpsNum > 0 && fpsDen > 0 && fpsNum.toDouble() / fpsDen <= 63.0) { "AMV allows at most 63 fps" }
        require(maxTrimShare in 0.0..0.9) { "trim share must be between 0 and 0.9" }
    }

    val fps: Double get() = fpsNum.toDouble() / fpsDen

    companion object {
        /** Ruizu firmware on the Clip Sport: 160 x 128 frame, 128 x 128 panel at x = 32 (UNVERIFIED offset). */
        val NATIVE = OutputProfile("native", "160×128", 160, 128, 32, 0, 128, 128)

        /** Same layout at twice the size. */
        val DOUBLE = OutputProfile("double", "320×256", 320, 256, 64, 0, 256, 256)

        val ALL = listOf(NATIVE, DOUBLE)
    }
}

/**
 * Where a source lands in the output frame.
 *
 * Crop values are fractions of the source's displayed (rotation-applied) size removed from
 * each side. Destination coordinates are in output pixels with a top-left origin.
 */
data class Placement(
    val cropLeft: Double,
    val cropRight: Double,
    val cropTop: Double,
    val cropBottom: Double,
    val destX: Int,
    val destY: Int,
    val destWidth: Int,
    val destHeight: Int,
) {
    /** Fraction of the source width that survives the crop. */
    val keptWidth: Double get() = 1.0 - cropLeft - cropRight

    /** Fraction of the source height that survives the crop. */
    val keptHeight: Double get() = 1.0 - cropTop - cropBottom
}

object Geometry {

    /** Fits a source of the given displayed size (rotation and pixel shape applied); see the Double overload. */
    fun place(profile: OutputProfile, displayWidth: Int, displayHeight: Int): Placement {
        require(displayWidth > 0 && displayHeight > 0) { "source size must be positive" }
        return place(profile, displayWidth.toDouble() / displayHeight)
    }

    /**
     * Fits a source of the given display aspect ratio into the profile's visible window.
     *
     * Rules (spec/03-geometry.md): trim the sides of over-wide sources toward
     * [OutputProfile.maxSourceAspect], removing at most [OutputProfile.maxTrimShare] of the width,
     * then scale to fit the window keeping the aspect ratio, centered; the rest of the frame stays
     * black. Destination sizes and offsets are even so 4:2:0 chroma lines up.
     */
    fun place(profile: OutputProfile, displayAspect: Double): Placement {
        require(displayAspect > 0 && displayAspect.isFinite()) { "aspect ratio must be positive" }
        val sourceAspect = displayAspect

        var cropSide = 0.0
        var aspect = sourceAspect
        if (sourceAspect > profile.maxSourceAspect) {
            val kept = maxOf(profile.maxSourceAspect / sourceAspect, 1.0 - profile.maxTrimShare)
            cropSide = (1.0 - kept) / 2.0
            aspect = sourceAspect * kept
        }

        val windowAspect = profile.windowWidth.toDouble() / profile.windowHeight
        val (w, h) = if (aspect >= windowAspect) {
            profile.windowWidth to evenAtLeastTwo(profile.windowWidth / aspect, profile.windowHeight)
        } else {
            evenAtLeastTwo(profile.windowHeight * aspect, profile.windowWidth) to profile.windowHeight
        }

        val x = profile.windowX + (profile.windowWidth - w) / 4 * 2
        val y = profile.windowY + (profile.windowHeight - h) / 4 * 2
        return Placement(cropSide, cropSide, 0.0, 0.0, x, y, w, h)
    }

    private fun evenAtLeastTwo(value: Double, limit: Int): Int {
        val even = (value / 2.0).roundToInt() * 2
        return even.coerceIn(2, limit - limit % 2)
    }

    /**
     * Number of bilinear taps per axis needed so the downscale averages the whole footprint
     * of each output pixel instead of skipping source pixels (which would alias).
     * Each bilinear tap already averages a 2 x 2 texel block.
     */
    fun tapsPerAxis(sourceWidth: Int, sourceHeight: Int, placement: Placement, maxTaps: Int = 8): Int {
        val ratioX = sourceWidth * placement.keptWidth / placement.destWidth
        val ratioY = sourceHeight * placement.keptHeight / placement.destHeight
        val ratio = max(ratioX, ratioY)
        return kotlin.math.ceil(ratio / 2.0).toInt().coerceIn(1, maxTaps)
    }
}
