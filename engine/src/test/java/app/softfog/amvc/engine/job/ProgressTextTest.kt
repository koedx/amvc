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
        assertEquals(NoteText("42% · 0:58 left", listOf("3.7 fps · software (FFmpeg)")), ProgressText.note(p(158, 375), 3.71, "0:58"))
        assertEquals(NoteText("50% · 0:06 left", listOf("60.0 fps · hardware (OMX.MTK.VIDEO.DECODER.AVC)")),
            ProgressText.note(p(375, 750, "OMX.MTK.VIDEO.DECODER.AVC"), 60.0, "0:06"))
        assertEquals("42% · 158 of 375 frames", ProgressText.frames(p(158, 375)))
        assertEquals("50.0 fps · 2.00× real time", ProgressText.speed(50.0, 25.0))
        assertEquals("1.5 MB of about 3.0 MB · software (FFmpeg)", ProgressText.size(p(1, 2)))
    }

    @Test fun catchingUp() {
        val p = p(158, 375).copy(catchUp = CatchUp(6_780_000, 10_000_000))
        assertEquals(NoteText("Catching up 67% · 0:35 left", listOf("Conversion goes on at 42%", "5.6 fps · software (FFmpeg)")),
            ProgressText.note(p, 5.6, "0:35"))
        assertEquals("Catching up 67%", ProgressText.note(p, 0.0, null).title)
        assertEquals("Catching up 67% · about 0:35 left", ProgressText.catchUpLeft(p, "0:35"))
        assertEquals("Catching up 67% · estimating…", ProgressText.catchUpLeft(p, null))
        assertEquals(null, ProgressText.catchUpLeft(p(158, 375), "0:35"))
    }

    /** D07 on the tablet: 9 s of source to pass, the first picture after 2 s, then 0.15 s of it per second. */
    @Test fun catchUpSpeedAndTimeLeft() {
        val m = CatchUpMeter()
        val total = 9_000_000L
        m.update(0, CatchUp(0, total))
        m.update(2000, CatchUp(40_000, total))
        assertEquals(null, m.leftMs)
        m.update(3000, CatchUp(190_000, total))
        assertEquals("too early to say", null, m.speed)
        m.update(12_000, CatchUp(1_540_000, total))
        assertEquals(0.15, m.speed!!, 1e-9)
        assertEquals(49_733.0, m.leftMs!!.toDouble(), 1.0)
        m.update(61_733, CatchUp(9_000_000, total))
        assertEquals(0L, m.leftMs)
    }

    @Test fun oddNumbers() {
        assertEquals(NoteText("0%", listOf("software (FFmpeg)")), ProgressText.note(p(0, 0), 0.0, null))
        assertEquals("100% · 760 of 750 frames", ProgressText.frames(p(760, 750)))   // longer than probed
        assertEquals("5.0 fps · 0.00× real time", ProgressText.speed(5.0, 0.0))
        // A decoder name is text, never part of the format.
        assertEquals(listOf("1.0 fps · hardware (100%d)"), ProgressText.note(p(1, 2, "100%d"), 1.0, null).details)
    }
}
