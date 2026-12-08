package app.softfog.amvc.engine.geom

/**
 * Frame-rate conversion (spec/04-engine.md, Pipeline step 3): maps source pictures with
 * arbitrary timestamps onto the fixed output rate, one picture at a time, from its timestamp
 * alone, so pictures that will be dropped are never scaled or encoded.
 *
 * Each picture is assigned the output slot nearest its timestamp (slot k is k frame durations
 * after the origin, the first picture). Against the next free slot:
 * - the slot is taken (the picture is early): dropped;
 * - it is the next free slot: emitted;
 * - slots were skipped (a gap of up to 30 s): emitted after repeating the previous output
 *   frame into the skipped slots, so real time is kept (AMV repeats are the same JPEG again);
 * - it is more than 30 s away in either direction: a discontinuity (a timestamp reset,
 *   wraparound or damage). Nothing is filled; the timeline re-anchors so this picture takes the
 *   next free slot. The audio reader applies the same 30 s rule to the same timestamps, so both
 *   streams keep their sync (D-068).
 *
 * [state] and [restore] carry the position across a checkpoint and resume (spec/05-resume-state.md).
 */
class FrameDecimator(private val fpsNum: Int, private val fpsDen: Int = 1) {

    data class Decision(
        /** Whether this picture becomes an output frame. */
        val emit: Boolean,
        /** How many copies of the previous output frame to write before this one. */
        val repeatPrevious: Int,
        /** Output slot of this picture, or -1 when dropped. */
        val slot: Long,
        /** The picture followed a timestamp jump of more than 30 s (not filled). */
        val discontinuity: Boolean = false,
    )

    /** What a checkpoint stores to continue the same timeline after a resume. */
    data class State(
        /** Timestamp of the first picture (slot 0), µs; the audio reader's origin too. */
        val originUs: Long,
        /** Slots added (or removed) by discontinuities so far. */
        val shiftSlots: Long,
        /** Last filled slot (output frames written - 1). */
        val lastSlot: Long,
        /** Timestamp of the last emitted picture, µs. */
        val lastPtsUs: Long,
    )

    private var originUs = Long.MIN_VALUE
    private var shift = 0L
    private var lastSlot = -1L
    private var lastPts = Long.MIN_VALUE
    /** After [restore]: pictures up to the last emitted one are decoded again and dropped. */
    private var resumeAfterPts = Long.MIN_VALUE
    private val maxGapSlots: Long = Math.floorDiv(MAX_GAP_US * fpsNum, fpsDen * 1_000_000L)

    /** Output frames committed so far (repeats included). */
    val outputFrames: Long get() = lastSlot + 1

    /** Pictures dropped (slot already taken), repeats written and discontinuities followed. */
    var dropped = 0L; private set
    var repeated = 0L; private set
    var discontinuities = 0L; private set

    val state: State? get() = if (originUs == Long.MIN_VALUE) null else State(originUs, shift, lastSlot, lastPts)

    /**
     * Continues a timeline from [state] (resume). The source is then decoded again from a key
     * frame at or before the last emitted picture: every picture up to and including that one is
     * dropped, compared by timestamp before any slot arithmetic, so pictures from before a
     * discontinuity cannot look like another jump.
     */
    fun restore(state: State) {
        originUs = state.originUs
        shift = state.shiftSlots
        lastSlot = state.lastSlot
        lastPts = state.lastPtsUs
        resumeAfterPts = state.lastPtsUs
    }

    /** The output slot nearest [ptsUs] on the current timeline (discontinuities applied). */
    fun slotOf(ptsUs: Long): Long {
        val relative = ptsUs - originUs
        // Nearest slot: round(relative * fps / 1e6), with fps = fpsNum / fpsDen.
        return Math.floorDiv(relative * fpsNum + fpsDen * 500_000L, fpsDen * 1_000_000L) + shift
    }

    fun accept(ptsUs: Long): Decision {
        if (resumeAfterPts != Long.MIN_VALUE) {
            if (ptsUs <= resumeAfterPts) return Decision(false, 0, -1)
            resumeAfterPts = Long.MIN_VALUE
        }
        if (originUs == Long.MIN_VALUE) originUs = ptsUs
        var slot = slotOf(ptsUs)
        val next = lastSlot + 1
        val diff = slot - next
        var discontinuity = false
        if (lastSlot >= 0 && (diff > maxGapSlots || -diff > maxGapSlots)) {
            shift += next - slot
            slot = next
            discontinuity = true
            discontinuities++
        }
        if (slot < next) {
            dropped++
            return Decision(false, 0, -1)
        }
        val repeats = if (lastSlot < 0) 0L else slot - next
        repeated += repeats
        lastSlot = if (lastSlot < 0) 0 else slot
        lastPts = ptsUs
        return Decision(true, repeats.toInt(), lastSlot, discontinuity)
    }

    companion object {
        /** Gaps up to this long are filled; longer jumps are discontinuities (the audio reader's 30 s). */
        const val MAX_GAP_US = 30_000_000L
    }
}
