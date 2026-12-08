package app.softfog.amvc.engine.geom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameDecimatorTest {

    private fun run(inputFps: Double, seconds: Int, startUs: Long = 0): Pair<Int, Long> {
        val d = FrameDecimator(25)
        var emitted = 0
        val n = (inputFps * seconds).toInt()
        for (i in 0 until n) {
            val pts = startUs + (i * 1_000_000.0 / inputFps).toLong()
            if (d.accept(pts).emit) emitted++
        }
        return emitted to d.outputFrames
    }

    @Test
    fun sameRatePassesEveryFrame() {
        val (emitted, out) = run(25.0, 10)
        assertEquals(250, emitted)
        assertEquals(250L, out)
    }

    @Test
    fun thirtyDropsToTwentyFive() {
        val (emitted, out) = run(30.0, 10)
        assertEquals(250L, out)
        assertEquals(250, emitted)
    }

    @Test
    fun ntscRate() {
        val (_, out) = run(30000.0 / 1001.0, 60)
        assertEquals(1500L, out)
    }

    @Test
    fun sixtyRendersOnlyTwentyFivePerSecond() {
        // The last frame (9.983 s) is nearest the 10.000 s slot, hence 251 slots.
        val (emitted, out) = run(60.0, 10)
        assertEquals(251, emitted)
        assertEquals(251L, out)
    }

    @Test
    fun twentyFourRepeatsOnePerSecond() {
        val d = FrameDecimator(25)
        var repeats = 0
        var emitted = 0
        for (i in 0 until 240) {
            val dec = d.accept((i * 1_000_000.0 / 24.0).toLong())
            if (dec.emit) emitted++
            repeats += dec.repeatPrevious
        }
        assertEquals(240, emitted)
        assertEquals(10, repeats)
        assertEquals(250L, d.outputFrames)
    }

    @Test
    fun nonZeroStartIsNormalised() {
        val (_, out) = run(25.0, 4, startUs = 7_123_456)
        assertEquals(100L, out)
    }

    @Test
    fun duplicateTimestampIsDropped() {
        val d = FrameDecimator(25)
        assertTrue(d.accept(0).emit)
        assertFalse(d.accept(0).emit)
        assertTrue(d.accept(40_000).emit)
    }

    @Test
    fun gapUpToThirtySecondsIsFilled() {
        val d = FrameDecimator(25)
        d.accept(0)
        val dec = d.accept(20_000_000)
        assertTrue(dec.emit)
        assertEquals(499, dec.repeatPrevious)
        assertEquals(500L, dec.slot)
        assertFalse(dec.discontinuity)
        assertEquals(499L, d.repeated)
    }

    @Test
    fun jumpOverThirtySecondsReanchorsWithoutFilling() {
        val d = FrameDecimator(25)
        d.accept(0)
        d.accept(40_000)
        val dec = d.accept(3_600_000_000)
        assertTrue(dec.emit && dec.discontinuity)
        assertEquals(0, dec.repeatPrevious)
        assertEquals(2L, dec.slot)
        // The new timeline continues normally after the jump.
        assertEquals(3L, d.accept(3_600_040_000).slot)
        assertEquals(1L, d.discontinuities)
    }

    @Test
    fun backwardJumpOverThirtySecondsReanchors() {
        val d = FrameDecimator(25)
        for (i in 0 until 2000) d.accept(i * 40_000L)             // 80 s
        val dec = d.accept(0)                                       // timestamps restart
        assertTrue(dec.emit && dec.discontinuity)
        assertEquals(2000L, dec.slot)
        assertEquals(2001L, d.accept(40_000).slot)
    }

    @Test
    fun resumedTimelineMatchesUninterrupted() {
        val pts = (0 until 600).map { (it * 1_000_000.0 / 23.976).toLong() + 5_000_000 } +
            (0 until 300).map { 4_000_000_000L + it * 40_000L }      // a discontinuity on the way
        val whole = FrameDecimator(25)
        val expected = pts.map { whole.accept(it) }
        for (cut in listOf(1, 137, 600, 601, 750)) {
            val first = FrameDecimator(25)
            val got = pts.take(cut).map { first.accept(it) }.toMutableList()
            val resumed = FrameDecimator(25).apply { restore(first.state!!) }
            // A resume decodes again from a key frame before the cut; those pictures are dropped.
            pts.subList(maxOf(0, cut - 12), cut).forEach { assertFalse(resumed.accept(it).emit) }
            got += pts.drop(cut).map { resumed.accept(it) }
            assertEquals("cut at $cut", expected, got)
        }
    }
}
