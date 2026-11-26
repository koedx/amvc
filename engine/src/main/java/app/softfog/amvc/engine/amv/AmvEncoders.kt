package app.softfog.amvc.engine.amv

import app.softfog.amvc.engine.jni.AmvcNative
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer

/** AMV audio sample rate (spec/02-amv-format.md). */
const val AMV_AUDIO_RATE = 22050

/**
 * FFmpeg's AMV video encoder through libamvc.so. One instance per thread.
 *
 * The encoder owns one upright, full-range YUV 4:2:0 input picture: fill [planes] (each row
 * starts at a multiple of its [strides] entry), then call [encode]. The encoder copies the
 * picture, so the planes can be refilled right away. The planes become invalid after [close].
 */
class AmvVideoEncoder(val width: Int, val height: Int, val fps: Int) : AutoCloseable {
    private var handle: Long = AmvcNative.videoOpen(width, height, fps)

    /** Y, U and V planes over native memory; U and V are half width and half height. */
    val planes: List<ByteBuffer> = List(3) { p ->
        AmvcNative.videoPlane(handle, p, if (p == 0) height else height / 2)
    }

    /** Bytes from one row to the next in each plane (at least the plane's width). */
    val strides: IntArray = IntArray(3) { AmvcNative.videoStride(handle, it) }

    /** An output buffer of this capacity holds any packet. */
    val maxPacketSize: Int = AmvcNative.videoMaxPacket(handle)

    /** Encodes the current picture into the direct buffer [out]: position 0, limit = packet size. */
    fun encode(out: ByteBuffer): Int {
        check(handle != 0L) { "encoder closed" }
        val size = AmvcNative.videoEncode(handle, out)
        out.clear().limit(size)
        return size
    }

    override fun close() {
        if (handle != 0L) AmvcNative.videoClose(handle)
        handle = 0L
    }
}

/**
 * FFmpeg's AMV IMA ADPCM audio encoder through libamvc.so: mono 16-bit PCM at 22050 Hz,
 * one block per video frame. One instance per thread.
 *
 * Put up to [samplesPerBlock] samples into [input] and call [encode]. Every block must be full
 * except the last, which is padded with silence; after a short block no more input is accepted.
 */
class AmvAudioEncoder(val samplesPerBlock: Int) : AutoCloseable {
    private var handle: Long = AmvcNative.audioOpen(samplesPerBlock)

    private val pcm: ByteBuffer = ByteBuffer.allocateDirect(samplesPerBlock * 2).order(ByteOrder.nativeOrder())

    /** The samples of the next block, written from index 0. */
    val input: ShortBuffer = pcm.asShortBuffer()

    /** Size of every encoded block: 8-byte header plus 4 bits per sample (rounded up). */
    val blockBytes: Int = AmvcNative.audioBlockBytes(handle)

    /** Encodes the first [count] samples of [input] into the direct buffer [out]. */
    fun encode(count: Int, out: ByteBuffer): Int {
        check(handle != 0L) { "encoder closed" }
        require(count in 1..samplesPerBlock) { "count $count outside 1..$samplesPerBlock" }
        val size = AmvcNative.audioEncode(handle, pcm, count, out)
        out.clear().limit(size)
        return size
    }

    override fun close() {
        if (handle != 0L) AmvcNative.audioClose(handle)
        handle = 0L
    }

    companion object {
        /** Samples per block at [fps]: 22050 / fps, which must divide evenly. */
        fun samplesPerBlock(fps: Int): Int {
            require(fps in 1..63 && AMV_AUDIO_RATE % fps == 0) { "22050 is not divisible by $fps fps" }
            return AMV_AUDIO_RATE / fps
        }
    }
}
