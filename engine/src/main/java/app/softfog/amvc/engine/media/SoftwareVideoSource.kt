package app.softfog.amvc.engine.media

import android.content.Context
import android.net.Uri
import app.softfog.amvc.engine.amv.AmvVideoEncoder
import app.softfog.amvc.engine.geom.ColorMatrix
import app.softfog.amvc.engine.geom.ColorTransfer
import app.softfog.amvc.engine.geom.ScalePlan
import app.softfog.amvc.engine.jni.AmvcNative
import app.softfog.amvc.engine.scale.NativeScaler

/**
 * Software video decoding: FFmpeg demuxes and decodes in native code; pictures stay in native
 * memory and feed the downscale directly (decode.h, software mode).
 */
class SoftwareVideoSource(
    context: Context,
    uri: Uri,
    private val stream: ProbedStream,
    threads: Int = 0,
    private val useNeon: Boolean = true,
) : VideoSource {
    private var handle: Long = context.contentResolver.openFileDescriptor(uri, "r")!!.use {
        AmvcNative.vrOpen(it.fd, stream.index, MODE_SOFTWARE, threads)
    }
    private val info = LongArray(16)
    private val strides = IntArray(3)

    /** Threads FFmpeg decodes with. */
    val threads: Int = AmvcNative.vrThreads(handle)

    override val label: String get() = "FFmpeg ${stream.codec}, $threads threads (software)"
    override val isHardware: Boolean get() = false

    override fun next(): VideoPicture? {
        check(handle != 0L) { "closed" }
        if (!AmvcNative.vrNextFrame(handle, info)) return null
        val subsampling = info[10].toInt()
        if (subsampling < 0) throw UnsupportedSourceException("RGB and palette video is not converted")
        val format = PictureFormat(
            width = info[2].toInt(),
            height = info[3].toInt(),
            sar = info[4].toInt() to info[5].toInt(),
            bits = info[6].toInt(),
            shift = info[8].toInt(),
            fullRange = when (info[11].toInt()) { 1 -> true; 0 -> false; else -> null },
            matrix = when (info[12].toInt()) { 0 -> ColorMatrix.BT601; 1 -> ColorMatrix.BT709; 2 -> ColorMatrix.BT2020; else -> null },
            transfer = when (info[13].toInt()) { 0 -> ColorTransfer.SDR; 1 -> ColorTransfer.PQ; 2 -> ColorTransfer.HLG; else -> null },
            peakNits = info[15].toDouble().takeIf { it > 0 },
        )
        val flags = info[14].toInt()
        return VideoPicture(
            ptsUs = info[0],
            durationUs = info[1],
            format = format,
            interlaced = flags and FLAG_INTERLACED != 0,
            topFieldFirst = flags and FLAG_TOP_FIRST != 0,
            corrupt = flags and FLAG_CORRUPT != 0,
        )
    }

    override fun scale(plan: ScalePlan, field: Int, encoder: AmvVideoEncoder) {
        for (i in 0..2) strides[i] = encoder.strides[i]
        AmvcNative.vrScale(handle, NativeScaler.nativeInts(plan), NativeScaler.nativeDoubles(plan), useNeon, field,
            encoder.planes[0], encoder.planes[1], encoder.planes[2], strides)
    }

    override fun seek(us: Long) = AmvcNative.vrSeek(handle, us)

    override val decodeErrors: Long get() = if (handle != 0L) AmvcNative.vrErrors(handle) else 0

    override fun close() {
        if (handle != 0L) AmvcNative.vrClose(handle)
        handle = 0L
    }

    internal companion object {
        const val MODE_PACKETS = 0
        const val MODE_SOFTWARE = 1
        const val FLAG_INTERLACED = 1
        const val FLAG_TOP_FIRST = 2
        const val FLAG_CORRUPT = 4
        const val FLAG_KEY = 8
    }
}
