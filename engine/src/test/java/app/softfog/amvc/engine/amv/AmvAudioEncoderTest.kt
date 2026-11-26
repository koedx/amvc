package app.softfog.amvc.engine.amv

import org.junit.Assert.assertEquals
import org.junit.Test

// The encoders themselves need libamvc.so and are checked against the ffmpeg command line
// by engine/ffmpeg/check-encoders.sh; this covers the pure Kotlin part.
class AmvAudioEncoderTest {
    @Test
    fun samplesPerBlockFollowsTheFrameRate() {
        assertEquals(882, AmvAudioEncoder.samplesPerBlock(25))
        assertEquals(735, AmvAudioEncoder.samplesPerBlock(30))
        assertEquals(2205, AmvAudioEncoder.samplesPerBlock(10))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsRatesThatDoNotDivide22050() {
        AmvAudioEncoder.samplesPerBlock(24)
    }
}
