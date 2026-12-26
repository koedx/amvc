package app.softfog.amvc.engine.media

import android.content.Context
import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import app.softfog.amvc.engine.amv.AmvVideoEncoder
import app.softfog.amvc.engine.geom.ScalePlan
import app.softfog.amvc.engine.jni.AmvcNative
import app.softfog.amvc.engine.scale.NativeScaler
import java.nio.ByteBuffer

/**
 * Hardware video decoding: FFmpeg demuxes (decode.h, packets mode; H.264 and HEVC in Annex B)
 * and a MediaCodec decoder decodes into CPU memory; the native downscale reads its Image planes
 * in place. A decoder that cannot be set up, fails, gives no picture within [firstPictureMs] or
 * stalls for as long throws [HardwareDecoderException] (VideoFrontEnd then switches to software).
 */
class HardwareVideoSource(
    context: Context,
    uri: Uri,
    private val stream: ProbedStream,
    val decoderName: String,
    private val useNeon: Boolean = true,
    private val firstPictureMs: Long = FIRST_PICTURE_MS,
) : VideoSource {
    private var reader: Long = context.contentResolver.openFileDescriptor(uri, "r")!!.use {
        AmvcNative.vrOpen(it.fd, stream.index, SoftwareVideoSource.MODE_PACKETS, 0)
    }
    private val codec: MediaCodec = try {
        createCodec()
    } catch (e: Exception) {
        AmvcNative.vrClose(reader)
        reader = 0L
        throw HardwareDecoderException("$decoderName could not be set up: ${e.message ?: e.javaClass.simpleName}", e)
    }
    private val info = MediaCodec.BufferInfo()
    private val packet = LongArray(3)
    private var inputDone = false
    private var outputDone = false
    private var currentIndex = -1
    private var currentImage: Image? = null
    private var scaler: NativeScaler? = null
    private var firstInputAt = 0L
    private var lastOutputAt = 0L
    private var outputs = 0L
    private var lastPts = Long.MIN_VALUE
    private var lastInputPts = 0L
    private val frameUs: Long = stream.fps?.let { (1_000_000 / it).toLong() } ?: 40_000L

    override val label: String get() = "$decoderName (hardware)"
    override val isHardware: Boolean get() = true

    private fun createCodec(): MediaCodec {
        val mime = DecoderRule.mimeFor(stream.codec) ?: error("no MediaCodec type for ${stream.codec}")
        val format = MediaFormat.createVideoFormat(mime, stream.width, stream.height)
        val extradata = AmvcNative.vrExtradata(reader)
        when (stream.codec) {
            "h264" -> AnnexB.splitH264(extradata)?.let { (sps, pps) ->
                format.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                format.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
            }
            "hevc", "av1" -> if (extradata.isNotEmpty()) format.setByteBuffer("csd-0", ByteBuffer.wrap(extradata))
        }
        val area = stream.width.toLong() * stream.height
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE,
            (if (area <= 1920L * 1088) maxOf(area * 3 / 2, 1L shl 20) else area).toInt())
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
            if (stream.bits > 8 && Build.VERSION.SDK_INT >= 33) MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010
            else MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        val codec = MediaCodec.createByCodecName(decoderName)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
        return codec
    }

    override fun next(): VideoPicture? {
        releaseCurrent()
        if (outputDone) return null
        try {
            while (true) {
                feed()
                val index = codec.dequeueOutputBuffer(info, DEQUEUE_US)
                val now = SystemClock.elapsedRealtime()
                if (index >= 0) {
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    if (eos) outputDone = true
                    val image = if (info.size > 0) codec.getOutputImage(index) else null
                    if (image == null) {
                        codec.releaseOutputBuffer(index, false)
                        if (eos) return null
                        continue
                    }
                    currentIndex = index
                    currentImage = image
                    outputs++
                    lastOutputAt = now
                    var pts = info.presentationTimeUs
                    if (lastPts != Long.MIN_VALUE && pts <= lastPts) pts = lastPts + frameUs
                    lastPts = pts
                    return picture(image, pts)
                }
                // INFO_OUTPUT_FORMAT_CHANGED and INFO_TRY_AGAIN_LATER: keep going within the deadlines.
                if (firstInputAt > 0 && outputs == 0L && now - firstInputAt > firstPictureMs)
                    throw HardwareDecoderException("$decoderName gave no picture within ${firstPictureMs / 1000} s")
                if (outputs > 0 && now - lastOutputAt > firstPictureMs)
                    throw HardwareDecoderException("$decoderName stalled for ${firstPictureMs / 1000} s")
            }
        } catch (e: HardwareDecoderException) {
            throw e
        } catch (e: IllegalStateException) {   // MediaCodec.CodecException included
            throw HardwareDecoderException("$decoderName failed: ${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    /** Queues packets while the decoder has free input buffers. */
    private fun feed() {
        while (!inputDone) {
            val i = codec.dequeueInputBuffer(0)
            if (i < 0) return
            val buf = codec.getInputBuffer(i) ?: throw HardwareDecoderException("$decoderName gave no input buffer")
            when (AmvcNative.vrNextPacket(reader, buf, packet)) {
                0 -> {
                    var pts = packet[1]
                    if (pts == Long.MIN_VALUE) pts = lastInputPts + frameUs
                    lastInputPts = pts
                    codec.queueInputBuffer(i, 0, packet[0].toInt(), pts, 0)
                    if (firstInputAt == 0L) firstInputAt = SystemClock.elapsedRealtime()
                }
                1 -> {
                    codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                }
                else -> throw HardwareDecoderException(
                    "a ${packet[0]}-byte packet does not fit $decoderName's ${buf.capacity()}-byte input buffer")
            }
        }
    }

    private fun picture(image: Image, pts: Long): VideoPicture {
        val crop = image.cropRect
        val p010 = Build.VERSION.SDK_INT >= 33 && image.format == ImageFormat.YCBCR_P010
        return VideoPicture(
            ptsUs = pts,
            durationUs = frameUs,
            format = PictureFormat(
                width = crop.width() and 1.inv(),
                height = crop.height() and 1.inv(),
                bits = if (p010) 10 else 8,
                shift = if (p010) 6 else 0,
            ),
            interlaced = null,
            topFieldFirst = stream.topFieldFirst,
        )
    }

    override fun scale(plan: ScalePlan, field: Int, encoder: AmvVideoEncoder) {
        val image = currentImage ?: error("no current picture")
        val s = scaler?.takeIf { it.plan == plan } ?: run {
            scaler?.close()
            NativeScaler(plan, useNeon).also { scaler = it }
        }
        s.scale(image, field, encoder)
    }

    override fun seek(us: Long) {
        releaseCurrent()
        // A flush right after start loses the codec configuration (MediaCodec's documentation),
        // so a decoder that was fed nothing yet is left alone.
        if (firstInputAt != 0L || inputDone) codec.flush()
        AmvcNative.vrSeek(reader, us)
        inputDone = false
        outputDone = false
        firstInputAt = 0
        outputs = 0
        lastPts = Long.MIN_VALUE
    }

    override val decodeErrors: Long get() = if (reader != 0L) AmvcNative.vrErrors(reader) else 0

    private fun releaseCurrent() {
        currentImage?.close()
        currentImage = null
        if (currentIndex >= 0) runCatching { codec.releaseOutputBuffer(currentIndex, false) }
        currentIndex = -1
    }

    override fun close() {
        releaseCurrent()
        runCatching { codec.stop() }
        runCatching { codec.release() }
        scaler?.close()
        scaler = null
        if (reader != 0L) AmvcNative.vrClose(reader)
        reader = 0L
    }

    companion object {
        /** First-picture deadline (spec/04-engine.md, Decoder rule); also the stall limit. */
        const val FIRST_PICTURE_MS = 5_000L
        private const val DEQUEUE_US = 10_000L
    }
}

/** Annex B helpers for MediaCodec's codec configuration. */
object AnnexB {
    /** NAL units with their start codes, in order. */
    fun units(data: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>()
        var i = 0
        while (i + 2 < data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                starts += if (i > 0 && data[i - 1].toInt() == 0) i - 1 else i
                i += 3
            } else i++
        }
        return starts.mapIndexed { k, s -> data.copyOfRange(s, if (k + 1 < starts.size) starts[k + 1] else data.size) }
    }

    /** H.264 parameter sets split as MediaCodec wants them: SPS (csd-0) and PPS (csd-1), or null. */
    fun splitH264(data: ByteArray): Pair<ByteArray, ByteArray>? {
        val nals = units(data)
        fun type(nal: ByteArray): Int {
            val header = if (nal.size > 3 && nal[2].toInt() == 1) 3 else 4
            return if (nal.size > header) nal[header].toInt() and 0x1f else -1
        }
        val sps = nals.filter { type(it) == 7 }
        val pps = nals.filter { type(it) == 8 }
        if (sps.isEmpty() || pps.isEmpty()) return null
        return sps.reduce { a, b -> a + b } to pps.reduce { a, b -> a + b }
    }
}
