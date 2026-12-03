package app.softfog.amvc.engine.media

import app.softfog.amvc.engine.geom.ColorMatrix
import app.softfog.amvc.engine.geom.ColorTransfer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceProbeTest {
    private val text = """
        format=matroska,webm
        duration_us=30000000
        bitrate=5200000
        size=19500000
        streams=3
        s0.type=video
        s0.codec=h264
        s0.profile=High
        s0.profile_id=100
        s0.level=40
        s0.width=1440
        s0.height=1080
        s0.sar=4:3
        s0.pix_fmt=yuv420p
        s0.bits=8
        s0.chroma=420
        s0.field_order=tt
        s0.fps=30000/1001
        s0.color_range=tv
        s0.color_space=bt709
        s0.color_trc=bt709
        s0.rotation=90
        s0.disposition=default
        s1.type=audio
        s1.codec=ac3
        s1.channels=6
        s1.layout=5.1(side)
        s1.sample_rate=48000
        s1.bitrate=384000
        s1.language=eng
        s1.disposition=default
        s2.type=audio
        s2.codec=aac
        s2.channels=2
        s2.sample_rate=48000
        s2.language=eng
        s2.title=Director's commentary = fun
        s2.disposition=comment
    """.trimIndent()

    @Test fun parsesStreams() {
        val info = SourceProbe.parse(text, "clip.mkv")
        assertEquals("matroska,webm", info.format)
        assertEquals(30_000_000L, info.durationUs)
        assertEquals(19_500_000L, info.sizeBytes)
        val v = info.video!!
        assertEquals("h264", v.codec)
        assertEquals(1440 to 1080, v.width to v.height)
        assertEquals(4 to 3, v.sar)
        assertEquals(90, v.rotation)
        assertTrue(v.interlaced && v.topFieldFirst)
        assertEquals(29.97, v.fps!!, 0.01)
        assertEquals(false, v.fullRange)
        assertEquals(ColorMatrix.BT709, v.matrix)
        assertEquals(ColorTransfer.SDR, v.transfer)
        assertNull(v.unsupportedReason)
        assertEquals(2, info.audio.size)
        assertEquals("Director's commentary = fun", info.audio[1].title)   // '=' inside a value
        // No video bitrate stated: file size and duration minus the stated audio bitrate.
        assertEquals(19_500_000L * 8 / 30 - 384_000, info.videoBitrate)
    }

    @Test fun unsupportedSources() {
        val rgb = SourceProbe.parse("streams=1\ns0.type=video\ns0.codec=h264\ns0.chroma=rgb", "x").video!!
        assertEquals("RGB and palette video is not converted", rgb.unsupportedReason)
        val dv5 = SourceProbe.parse("streams=1\ns0.type=video\ns0.codec=hevc\ns0.chroma=420\ns0.dovi_profile=5", "x").video!!
        assertTrue(dv5.unsupportedReason!!.contains("profile 5"))
        val dv8 = SourceProbe.parse("streams=1\ns0.type=video\ns0.codec=hevc\ns0.chroma=420\ns0.bits=10\ns0.dovi_profile=8\ns0.color_trc=smpte2084", "x").video!!
        assertNull(dv8.unsupportedReason)
        assertEquals(ColorTransfer.PQ, dv8.transfer)
    }

    @Test fun coverArtIsNotTheVideo() {
        val info = SourceProbe.parse("s0.type=video\ns0.codec=mjpeg\ns0.disposition=attached_pic\ns1.type=audio\ns1.codec=mp3", "a.mp3")
        assertNull(info.video)
    }
}
