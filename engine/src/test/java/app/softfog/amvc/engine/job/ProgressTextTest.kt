package app.softfog.amvc.engine.job

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class ProgressTextTest {
    private val saved = Locale.getDefault()

    @org.junit.Before fun english() = Locale.setDefault(Locale.US)
    @org.junit.After fun restore() = Locale.setDefault(saved)

    private fun p(frames: Long, total: Long, hardware: String? = null) =
        JobProgress(frames, total, 1_500_000, 3_000_000, hardware, JobCounters())

    @Test fun lines() {
        // The notification's line threw UnknownFormatConversionException on the tablet (run 54).
        assertEquals("42% · 3.7 fps · software (FFmpeg)", ProgressText.notification(p(158, 375), 3.71))
        assertEquals("50% · 60.0 fps · hardware (OMX.MTK.VIDEO.DECODER.AVC)",
            ProgressText.notification(p(375, 750, "OMX.MTK.VIDEO.DECODER.AVC"), 60.0))
        assertEquals("42% · 158 of 375 frames", ProgressText.frames(p(158, 375)))
        assertEquals("50.0 fps · 2.00× real time", ProgressText.speed(50.0, 25.0))
        assertEquals("1.5 MB of about 3.0 MB · software (FFmpeg)", ProgressText.size(p(1, 2)))
    }

    @Test fun catchingUp() {
        val p = p(158, 375).copy(catchUp = 0.678)
        assertEquals("Catching up 67% · continues at 42%", ProgressText.catchUp(p))
        assertEquals(ProgressText.catchUp(p), ProgressText.notification(p, 3.71))
        assertEquals(null, ProgressText.catchUp(p(158, 375)))
    }

    @Test fun oddNumbers() {
        assertEquals("0% · 0.0 fps · software (FFmpeg)", ProgressText.notification(p(0, 0), 0.0))
        assertEquals("100% · 760 of 750 frames", ProgressText.frames(p(760, 750)))   // longer than probed
        assertEquals("5.0 fps · 0.00× real time", ProgressText.speed(5.0, 0.0))
        // A decoder name is text, never part of the format.
        assertEquals("50% · 1.0 fps · hardware (100%d)", ProgressText.notification(p(1, 2, "100%d"), 1.0))
    }
}
