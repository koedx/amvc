package app.softfog.amvc.engine.geom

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
        assertEquals(18, p.destY) // (128 - 90) / 2 = 19, rounded down to even for 4:2:0 chroma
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
    fun trimIsCappedAtOneFifthOfTheWidth() {
        val p = Geometry.place(OutputProfile.NATIVE, 2.4)
        assertEquals(0.1, p.cropLeft, 1e-9)
        assertEquals(0.1, p.cropRight, 1e-9)
        assertEquals(128, p.destWidth)
        assertEquals(66, p.destHeight) // 128 / (2.4 * 0.8) = 66.7
        assertEquals(0, p.destY % 2)
    }

    @Test
    fun pixelShapeDecidesTheAspect() {
        // DVD 720 x 480: 4:3 at SAR 8:9 (not trimmed), 16:9 at SAR 32:27 (trimmed like 16:9).
        val fourThree = ScalePlan.of(OutputProfile.NATIVE, SourcePicture(720, 480, 8, 9))
        assertEquals(128, fourThree.placement.destWidth)
        assertEquals(96, fourThree.placement.destHeight)
        assertEquals(720.0, fourThree.srcWidth, 1e-9)
        val wide = ScalePlan.of(OutputProfile.NATIVE, SourcePicture(720, 480, 32, 27))
        assertEquals(90, wide.placement.destHeight)
        assertEquals(72.0, wide.srcX, 1e-9)
        assertEquals(576.0, wide.srcWidth, 1e-9)
    }

    @Test
    fun rotationMapsTheTrimToStoredSides() {
        // Stored portrait 1080 x 1920 shown at 90 degrees: a 16:9 landscape picture whose
        // display sides are the stored top and bottom.
        for (rotation in listOf(90, 270)) {
            val plan = ScalePlan.of(OutputProfile.NATIVE, SourcePicture(1080, 1920, rotation = rotation))
            assertEquals(128, plan.placement.destWidth)
            assertEquals(90, plan.placement.destHeight)
            assertEquals(0.0, plan.srcX, 1e-9)
            assertEquals(1080.0, plan.srcWidth, 1e-9)
            assertEquals(192.0, plan.srcY, 1e-9)
            assertEquals(1536.0, plan.srcHeight, 1e-9)
        }
        val upsideDown = ScalePlan.of(OutputProfile.NATIVE, SourcePicture(1920, 1080, rotation = 180))
        assertEquals(192.0, upsideDown.srcX, 1e-9)
        assertEquals(1080.0, upsideDown.srcHeight, 1e-9)
        // A phone video stored landscape, shown portrait: pillarboxed, nothing trimmed.
        val portrait = ScalePlan.of(OutputProfile.NATIVE, SourcePicture(1920, 1080, rotation = 90))
        assertEquals(72, portrait.placement.destWidth)
        assertEquals(1920.0, portrait.srcWidth, 1e-9)
    }

    @Test
    fun hdTakesBt709WhenTheStreamIsSilent() {
        assertEquals(ColorMatrix.BT709, SourcePicture(1280, 720).matrix)
        assertEquals(ColorMatrix.BT601, SourcePicture(720, 576).matrix)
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
