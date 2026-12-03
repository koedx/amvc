package app.softfog.amvc.engine.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DecoderRuleTest {
    private val tablet = DeviceFacts("mt8168", 29)
    private val other = DeviceFacts("qcom", 34)
    private fun facts(codec: String, w: Int, h: Int, kbps: Long?, bits: Int = 8, chroma420: Boolean = true) =
        StreamFacts(codec, bits, chroma420, w, h, kbps?.times(1000), 25.0)
    private fun tablet(f: StreamFacts, hw: String? = "OMX.MTK") = DecoderRule.decide(f, tablet, hw, false)

    @Test fun measuredChip() {
        assertFalse(tablet(facts("h264", 1280, 720, 5000)).useHardware)                 // 720p and below
        assertFalse(tablet(facts("h264", 640, 360, 700)).useHardware)
        assertTrue(tablet(facts("hevc", 1920, 1080, 3000)).useHardware)                 // HEVC above 720p
        assertTrue(tablet(facts("vp9", 1920, 1080, 3000)).useHardware)
        assertFalse(tablet(facts("hevc", 1920, 1080, 3000, bits = 10)).useHardware)     // 10-bit
        assertFalse(tablet(facts("h264", 1920, 1080, 5000, chroma420 = false)).useHardware)
        assertFalse(tablet(facts("av1", 1920, 1080, 3000)).useHardware)
        assertFalse(tablet(facts("mpeg2video", 1920, 1080, 15000)).useHardware)
        // H.264 above 720p: 0.04 bits per pixel per frame is about 2.07 Mbps at 1080p25.
        assertTrue(tablet(facts("h264", 1920, 1080, 5000)).useHardware)
        assertTrue(tablet(facts("h264", 1920, 1080, 2100)).useHardware)
        assertFalse(tablet(facts("h264", 1920, 1080, 2000)).useHardware)
        assertFalse(tablet(facts("h264", 1920, 1080, 1000)).useHardware)
        assertTrue(tablet(facts("h264", 1920, 1080, null)).useHardware)                 // unknown bitrate
        // The decoder must advertise the stream.
        val none = tablet(facts("hevc", 3840, 2160, 40000), hw = null)
        assertFalse(none.useHardware)
        assertTrue(none.reason.contains("no hardware decoder"))
        assertEquals("OMX.MTK", tablet(facts("hevc", 1920, 1080, 3000)).hardware)
    }

    @Test fun otherDevices() {
        fun d(f: StreamFacts, hw: String? = "c2.qti", p010: Boolean = false, api: Int = 34) =
            DecoderRule.decide(f, DeviceFacts("qcom", api), hw, p010)
        assertTrue(d(facts("h264", 640, 360, 700)).useHardware)          // hardware-first, small too
        assertTrue(d(facts("av1", 1920, 1080, 3000)).useHardware)
        assertTrue(d(facts("vp8", 640, 360, 700)).useHardware)
        assertFalse(d(facts("mpeg4", 640, 352, 900)).useHardware)
        assertFalse(d(facts("hevc", 1920, 1080, 3000, bits = 10)).useHardware)               // no P010
        assertTrue(d(facts("hevc", 1920, 1080, 3000, bits = 10), p010 = true).useHardware)
        assertFalse(d(facts("hevc", 1920, 1080, 3000, bits = 10), p010 = true, api = 32).useHardware)
        assertFalse(d(facts("h264", 1920, 1080, 3000), hw = null).useHardware)
        assertFalse(DecoderRule.decide(facts("h264", 1920, 1080, 3000, chroma420 = false), other, "x", false).useHardware)
    }

    @Test fun capabilityMapping() {
        assertEquals("video/avc", DecoderRule.mimeFor("h264"))
        assertEquals(null, DecoderRule.mimeFor("mpeg2video"))
        assertEquals(1, DecoderRule.profileFor("h264", 578, 8))     // constrained baseline -> Baseline
        assertEquals(8, DecoderRule.profileFor("h264", 100, 8))     // High
        assertEquals(2, DecoderRule.profileFor("hevc", 2, 10))      // Main 10
        assertEquals(0x800, DecoderRule.levelFor("h264", 40))       // level 4
        assertEquals(0x400, DecoderRule.levelFor("hevc", 120))      // level 4, main tier
    }
}
