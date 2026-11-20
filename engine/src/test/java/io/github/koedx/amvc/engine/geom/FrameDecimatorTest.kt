package io.github.koedx.amvc.engine.geom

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
    fun hugeGapIsCapped() {
        val d = FrameDecimator(25)
        d.accept(0)
        val dec = d.accept(3_600_000_000)
        assertEquals(FrameDecimator.MAX_REPEAT.toInt(), dec.repeatPrevious)
    }
}
