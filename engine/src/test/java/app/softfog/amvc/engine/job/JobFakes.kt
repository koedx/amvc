package app.softfog.amvc.engine.job

import app.softfog.amvc.engine.amv.AmvParams
import java.nio.ByteBuffer

// Deterministic stand-ins for the decoders and encoders, shared by the job and trial tests.

/**
 * Pictures with a key frame every [gop]. After a seek every other picture before the target is
 * left out, as software does with those no other needs. A corrupt picture counts one decode error,
 * as the readers do.
 */
internal class FakeVideo(val pics: List<JobPicture>, val gop: Int = 12, val crashAt: Int = -1) : VideoInput {
    var i = 0
    var skipBefore = Long.MIN_VALUE
    var current: JobPicture? = null
    var errors = 0L
    var returned = 0
    override fun next(): JobPicture? {
        while (i < pics.size) {
            val p = pics[i++]
            if (p.ptsUs < skipBefore && i % 2 == 0) continue
            if (returned++ == crashAt) throw IllegalStateException("simulated crash")
            if (p.corrupt) errors++
            current = p
            return p
        }
        return null
    }
    override fun encode(out: ByteBuffer): Int {
        val pts = current!!.ptsUs
        val size = 200 + (pts / 1000 % 97).toInt()
        out.clear()
        for (k in 0 until size) out.put(((pts shr (k % 5)) + k).toByte())
        out.flip()
        return size
    }
    override fun seek(us: Long) {
        val target = pics.indexOfLast { it.ptsUs <= us }.coerceAtLeast(0)
        i = target - target % gop
        skipBefore = us
    }
    override val maxPacketSize = 4096
    override val decodeErrors: Long get() = errors
    override var hardwareDecoder: String? = "OMX.fake.avc"
    override fun close() {}
}

internal class FakeAudio(val total: Long) : AudioInput {
    var pos = 0L
    var seeks = mutableListOf<Long>()
    override fun read(dst: ShortArray, max: Int): Int {
        val n = minOf(max.toLong(), total - pos).toInt().coerceAtLeast(0)
        for (k in 0 until n) dst[k] = ((pos + k) * 7 % 20011).toShort()
        pos += n
        return n
    }
    override fun seekToSample(sample: Long) { seeks += sample; pos = sample }
    override val decodeErrors = 0L
    override fun close() {}
}

internal class FakeEncoder(params: AmvParams) : AudioBlockEncoder {
    override val blockBytes = params.blockBytes
    override fun encode(samples: ShortArray, count: Int, out: ByteBuffer): Int {
        out.clear()
        out.putInt(count)
        for (k in 4 until blockBytes) out.put((samples[(k * 3) % count].toInt() xor k).toByte())
        out.flip()
        return blockBytes
    }
    override fun close() {}
}

internal class FakeInputs(
    val params: AmvParams,
    val pics: List<JobPicture>,
    val audioSamples: Long?,
    val crashAt: Int = -1,
) : JobInputs {
    var lastAudio: FakeAudio? = null
    override fun openVideo(hardwareDecoder: String?): VideoInput = FakeVideo(pics, crashAt = crashAt)
    override fun openAudio(originUs: Long): AudioInput? = audioSamples?.let { FakeAudio(it).also { a -> lastAudio = a } }
    override fun openAudioEncoder(samplesPerBlock: Int): AudioBlockEncoder = FakeEncoder(params)
}

internal fun pts(fps: Double, n: Int, start: Long = 0) = (0 until n).map { start + (it * 1_000_000.0 / fps).toLong() }

internal fun clean(p: List<Long>) = p.map { JobPicture(it, false) }
