package io.github.koedx.amvc.engine.geom

import org.junit.Assert.assertEquals
import org.junit.Test

class GeometryTest {

    @Test
    fun widescreenNativeMatchesOriginalScriptProportions() {
        // Original script at 2x: 16:9 -> 320x180, cropped to 256x180 at x = 64.
        val p = Geometry.place(OutputProfile.DOUBLE, 1920, 1080)
        assertEquals(256, p.destWidth)
        assertEquals(180, p.destHeight)
        assertEquals(64, p.destX)
        assertEquals(38, p.destY)
        assertEquals(0.1, p.cropLeft, 1e-9)
        assertEquals(0.1, p.cropRight, 1e-9)
    }

    @Test
    fun widescreenNative() {
        val p = Geometry.place(OutputProfile.NATIVE, 1920, 1080)
        assertEquals(128, p.destWidth)
        assertEquals(90, p.destHeight)
        assertEquals(32, p.destX)
        assertEquals(19, p.destY)
    }

    @Test
    fun fourByThreeIsNotCropped() {
        val p = Geometry.place(OutputProfile.NATIVE, 640, 480)
        assertEquals(0.0, p.cropLeft, 0.0)
        assertEquals(128, p.destWidth)
        assertEquals(96, p.destHeight)
    }

    @Test
    fun portraitIsPillarboxedInsideWindow() {
        val p = Geometry.place(OutputProfile.NATIVE, 1080, 1920)
        assertEquals(128, p.destHeight)
        assertEquals(72, p.destWidth)
        assertEquals(32 + (128 - 72) / 2, p.destX)
        assertEquals(0, p.destY)
    }

    @Test
    fun squareFillsWindow() {
        val p = Geometry.place(OutputProfile.NATIVE, 500, 500)
        assertEquals(128, p.destWidth)
        assertEquals(128, p.destHeight)
        assertEquals(32, p.destX)
    }

    @Test
    fun tapsCoverFootprint() {
        val p = Geometry.place(OutputProfile.NATIVE, 1920, 1080)
        // 1536 kept px -> 128 = 12x; 12 / 2 = 6 bilinear taps per axis.
        assertEquals(6, Geometry.tapsPerAxis(1920, 1080, p))
        assertEquals(1, Geometry.tapsPerAxis(160, 90, Geometry.place(OutputProfile.NATIVE, 160, 90)))
        assertEquals(8, Geometry.tapsPerAxis(7680, 4320, Geometry.place(OutputProfile.NATIVE, 7680, 4320)))
    }
}
