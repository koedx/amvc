package app.softfog.amvc.engine.amv

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Everything the AMV header depends on, with the derived sizes FFmpeg's muxer uses
 * (libavformat/amvenc.c, amv_init). Video time base is [fpsDen] / [fpsNum] seconds per frame.
 */
data class AmvParams(
    val width: Int,
    val height: Int,
    val fpsNum: Int,
    val fpsDen: Int = 1,
    val sampleRate: Int = AMV_AUDIO_RATE,
) {
    /** av_rescale(AV_TIME_BASE, tb.num, tb.den). */
    val usPerFrame: Int = rescale(1_000_000, fpsDen.toLong(), fpsNum.toLong()).toInt()

    /** Audio samples per block, one block per video frame. */
    val samplesPerBlock: Int = rescale(sampleRate.toLong(), usPerFrame.toLong(), 1_000_000).toInt()

    /** Bytes per audio block: 8-byte header plus 4 bits per sample, rounded up to a byte. */
    val blockBytes: Int = 8 + (samplesPerBlock + 1) / 2

    init {
        require(width > 0 && height > 0) { "frame size ${width}x$height" }
        require(fpsNum > 0 && fpsDen > 0) { "frame rate $fpsNum/$fpsDen" }
        require(usPerFrame >= MIN_US_PER_FRAME) { "frame rate above 63 fps: $fpsNum/$fpsDen" }
        require(samplesPerBlock > 0 && sampleRate % samplesPerBlock == 0) {
            "$sampleRate Hz is not a multiple of $samplesPerBlock samples per block ($fpsNum/$fpsDen fps)"
        }
    }

    /** The 316-byte header FFmpeg writes, duration still 0. */
    fun header(): ByteArray {
        val b = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        fun tag(t: String) = b.put(t.toByteArray(Charsets.US_ASCII))
        tag("RIFF"); b.putInt(0); tag("AMV ")
        tag("LIST"); b.putInt(0); tag("hdrl")
        tag("amvh"); b.putInt(56)
        val amvh = b.position()
        b.putInt(amvh + 0, usPerFrame)
        b.putInt(amvh + 32, width)
        b.putInt(amvh + 36, height)
        b.putInt(amvh + 40, fpsNum) // time base denominator
        b.putInt(amvh + 44, fpsDen) // time base numerator
        b.position(amvh + 56)
        // Video stream list: strh and strf all zeros.
        tag("LIST"); b.putInt(0); tag("strl")
        tag("strh"); b.putInt(56); b.position(b.position() + 56)
        tag("strf"); b.putInt(36); b.position(b.position() + 36)
        // Audio stream list: zero strh, then FFmpeg's (deliberately incorrect) WAVEFORMATEX + 2.
        tag("LIST"); b.putInt(0); tag("strl")
        tag("strh"); b.putInt(48); b.position(b.position() + 48)
        tag("strf"); b.putInt(20)
        b.putShort(1).putShort(CHANNELS.toShort()).putInt(sampleRate).putInt(sampleRate * CHANNELS * 2)
            .putShort(2).putShort(16).putShort(0).putShort(0)
        tag("LIST"); b.putInt(0); tag("movi")
        check(b.position() == HEADER_SIZE)
        return b.array()
    }

    companion object {
        const val HEADER_SIZE = 316

        /** Byte offset of the duration field (seconds, minutes, 16-bit hours) in the header. */
        const val DURATION_OFFSET = 84

        const val CHANNELS = 1
        private const val MIN_US_PER_FRAME = 15873

        /** av_rescale(a, b, c): a * b / c rounded to nearest, halves away from zero (inputs >= 0). */
        fun rescale(a: Long, b: Long, c: Long): Long = (a * b + c / 2) / c

        /** The duration field's 4 bytes for [microseconds]: seconds, minutes, hours (16-bit LE). */
        fun durationField(microseconds: Long): ByteArray {
            var ss = microseconds / 1_000_000
            var mm = ss / 60
            val hh = mm / 60
            ss %= 60
            mm %= 60
            return byteArrayOf(ss.toByte(), mm.toByte(), (hh and 0xff).toByte(), ((hh shr 8) and 0xff).toByte())
        }
    }
}
