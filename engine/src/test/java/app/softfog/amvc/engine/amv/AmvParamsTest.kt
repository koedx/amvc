package app.softfog.amvc.engine.amv

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class AmvParamsTest {
    @Test
    fun derivedSizesMatchFfmpeg() {
        AmvParams(160, 128, 25).run {
            assertEquals(40_000, usPerFrame)
            assertEquals(882, samplesPerBlock)
            assertEquals(449, blockBytes)
        }
        AmvParams(160, 128, 30).run {
            assertEquals(33_333, usPerFrame)
            assertEquals(735, samplesPerBlock)
            assertEquals(376, blockBytes)
        }
        AmvParams(160, 128, 10).run { assertEquals(2205, samplesPerBlock) }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsAbove63Fps() {
        AmvParams(160, 128, 64)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsRatesWhoseBlocksDoNotDivide22050() {
        AmvParams(160, 128, 24)
    }

    @Test
    fun headerFields() {
        val h = AmvParams(160, 128, 25).header()
        assertEquals(AmvParams.HEADER_SIZE, h.size)
        assertEquals("RIFF", String(h, 0, 4))
        assertEquals("movi", String(h, 312, 4))
        val b = java.nio.ByteBuffer.wrap(h).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(40_000, b.getInt(32))
        assertEquals(160, b.getInt(64))
        assertEquals(128, b.getInt(68))
        assertEquals(25, b.getInt(72))
        assertEquals(1, b.getInt(76))
        assertEquals(0, b.getInt(AmvParams.DURATION_OFFSET))
        assertEquals(22050, b.getInt(288))
        assertEquals(44100, b.getInt(292))
    }

    @Test
    fun durationFieldIsSecondsMinutesHours() {
        assertArrayEquals(byteArrayOf(10, 0, 0, 0), AmvParams.durationField(10_520_000))
        assertArrayEquals(byteArrayOf(1, 1, 0, 0), AmvParams.durationField(61_520_000))
        assertArrayEquals(byteArrayOf(5, 2, 1, 0), AmvParams.durationField(3_725_999_999))
        assertArrayEquals(byteArrayOf(0, 0, 0x2c, 0x01), AmvParams.durationField(300L * 3_600_000_000))
    }
}
