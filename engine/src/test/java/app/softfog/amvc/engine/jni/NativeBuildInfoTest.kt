package app.softfog.amvc.engine.jni

import org.junit.Assert.assertEquals
import org.junit.Test

class NativeBuildInfoTest {
    @Test
    fun parsesTheLayoutWrittenByAmvcJni() {
        val raw = "9.1\n1.5.5\nLGPL version 2.1 or later\n50\n2\n27\n393316\n--disable-everything --enable-libdav1d"
        val info = NativeBuildInfo.parse(raw)
        assertEquals("9.1", info.ffmpegVersion)
        assertEquals("1.5.5", info.dav1dVersion)
        assertEquals(50, info.decoders)
        assertEquals(2, info.encoders)
        assertEquals(27, info.demuxers)
        assertEquals("--disable-everything --enable-libdav1d", info.configuration)
        assertEquals("FFmpeg 9.1 · dav1d 1.5.5 · 50 decoders", info.summary)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsATruncatedString() {
        NativeBuildInfo.parse("9.1\n1.5.5")
    }
}
