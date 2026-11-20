package io.github.koedx.amvc.engine.geom

/**
 * Converts a variable or higher input frame rate to the fixed output rate, one input frame
 * at a time, using only the current frame's timestamp (so frames that will be dropped can be
 * skipped before any GPU work).
 *
 * Each input frame is assigned the output slot nearest its timestamp. A frame whose slot is
 * already filled is dropped. A gap of empty slots before a frame is filled by repeating the
 * previous output frame (for AMV that means writing the previous JPEG again, which is cheap).
 */
class FrameDecimator(private val fpsNum: Int, private val fpsDen: Int = 1) {

    data class Decision(
        /** Whether this frame becomes an output frame. */
        val emit: Boolean,
        /** How many copies of the previous output frame to write before this one. */
        val repeatPrevious: Int,
        /** Output slot index of this frame, or -1 when dropped. */
        val slot: Long,
    )

    private var firstPtsUs = Long.MIN_VALUE
    private var lastSlot = -1L

    /** Output frames committed so far (including repeats). */
    val outputFrames: Long get() = lastSlot + 1

    fun accept(ptsUs: Long): Decision {
        if (firstPtsUs == Long.MIN_VALUE) firstPtsUs = ptsUs
        val relative = ptsUs - firstPtsUs
        // Nearest slot: round(relative * fps / 1e6), with fps = fpsNum / fpsDen.
        val slot = Math.floorDiv(relative * fpsNum + fpsDen * 500_000L, fpsDen * 1_000_000L)
        if (slot <= lastSlot) return Decision(false, 0, -1)
        val repeats = if (lastSlot < 0) 0 else (slot - lastSlot - 1).coerceAtMost(MAX_REPEAT).toInt()
        lastSlot = if (lastSlot < 0) 0 else lastSlot + repeats + 1
        return Decision(true, repeats, lastSlot)
    }

    companion object {
        /** Cap on repeats from one timestamp jump, so a corrupt timestamp cannot explode the output. */
        const val MAX_REPEAT = 250L
    }
}
