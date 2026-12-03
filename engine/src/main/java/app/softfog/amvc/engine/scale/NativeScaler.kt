package app.softfog.amvc.engine.scale

import android.media.Image
import app.softfog.amvc.engine.amv.AmvVideoEncoder
import app.softfog.amvc.engine.geom.ColorTransfer
import app.softfog.amvc.engine.geom.ScalePlan
import app.softfog.amvc.engine.jni.AmvcNative
import java.nio.ByteBuffer

/**
 * The native downscale (engine/src/main/cpp/scale.h) for one job: reduces decoded pictures
 * straight into the AMV encoder's input picture, borders and conversions included.
 *
 * The chroma layout (planar, NV12 or NV21) is read from the first picture; the native tables
 * are rebuilt if a later picture differs. Not thread-safe; [close] when done.
 */
class NativeScaler(val plan: ScalePlan, private val useNeon: Boolean = true) : AutoCloseable {
    private var handle = 0L
    private var layout = -1
    private val outStrides = IntArray(3)

    /** The pass this build runs: NEON where the CPU has it, scalar C otherwise. */
    val pass: String get() = if (useNeon && AmvcNative.scalerHasNeon()) "NEON" else "scalar C"

    /**
     * Scales a decoder [image] (YUV_420_888, or P010 when the plan's source has 2-byte samples)
     * into [encoder]'s planes. [field]: -1 progressive, 0 top, 1 bottom.
     */
    fun scale(image: Image, field: Int, encoder: AmvVideoEncoder) {
        val planes = image.planes
        require(planes.size == 3) { "expected 3 planes, got ${planes.size}" }
        val bytes = if (plan.source.bits > 8) 2 else 1
        val chromaStep = planes[1].pixelStride
        val chroma = when (chromaStep) {
            bytes -> PLANAR
            2 * bytes -> when (AmvcNative.bufferDistance(planes[1].buffer, planes[2].buffer)) {
                bytes.toLong() -> NV12
                -bytes.toLong() -> NV21
                else -> throw IllegalArgumentException("chroma planes with pixel stride $chromaStep are not interleaved")
            }
            else -> throw IllegalArgumentException("unsupported chroma pixel stride $chromaStep")
        }
        require(planes[0].pixelStride == bytes) { "unsupported luma pixel stride ${planes[0].pixelStride}" }
        require(planes[1].rowStride == planes[2].rowStride) { "U and V row strides differ" }
        open(chroma)
        val crop = image.cropRect
        for (i in 0..2) outStrides[i] = encoder.strides[i]
        AmvcNative.scalerScale(
            handle, planes[0].buffer, planes[0].rowStride, planes[1].buffer, planes[2].buffer, planes[1].rowStride,
            crop.left and 1.inv(), crop.top and 1.inv(), field,
            encoder.planes[0], encoder.planes[1], encoder.planes[2], outStrides,
        )
    }

    /** Scales raw planes (tests, software decoding): see scale.h for the layout rules. */
    fun scale(
        y: ByteBuffer, yStride: Int, u: ByteBuffer, v: ByteBuffer, cStride: Int, chroma: Int, field: Int,
        encoder: AmvVideoEncoder,
    ) {
        open(chroma)
        for (i in 0..2) outStrides[i] = encoder.strides[i]
        AmvcNative.scalerScale(handle, y, yStride, u, v, cStride, 0, 0, field,
            encoder.planes[0], encoder.planes[1], encoder.planes[2], outStrides)
    }

    private fun open(chroma: Int) {
        if (handle != 0L && chroma == layout) return
        close()
        handle = AmvcNative.scalerOpen(nativeInts(plan, chroma), nativeDoubles(plan), useNeon)
        layout = chroma
    }

    override fun close() {
        if (handle != 0L) AmvcNative.scalerClose(handle)
        handle = 0L
        layout = -1
    }

    companion object {
        const val PLANAR = 0
        const val NV12 = 1
        const val NV21 = 2

        /** The plan as scale.h's configuration, integer part (layout entries for 4:2:0). */
        fun nativeInts(plan: ScalePlan, chroma: Int = PLANAR): IntArray {
            val s = plan.source
            val p = plan.placement
            return intArrayOf(
                s.width, s.height, s.bits, if (s.bits > 8) 2 else 1, s.shift, chroma, s.rotation,
                p.destX, p.destY, p.destWidth, p.destHeight, plan.outWidth, plan.outHeight,
                if (s.fullRange) 1 else 0, s.matrix.native, s.transfer.native,
            )
        }

        /** The plan as scale.h's configuration, fractional part. */
        fun nativeDoubles(plan: ScalePlan): DoubleArray {
            val s = plan.source
            return doubleArrayOf(plan.srcX, plan.srcY, plan.srcWidth, plan.srcHeight,
                if (s.transfer == ColorTransfer.SDR) 0.0 else s.peakNits)
        }
    }
}
