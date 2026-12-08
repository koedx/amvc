package app.softfog.amvc.engine.job

import android.content.Context
import android.net.Uri
import app.softfog.amvc.engine.amv.AmvAudioEncoder
import app.softfog.amvc.engine.amv.AmvVideoEncoder
import app.softfog.amvc.engine.geom.OutputProfile
import app.softfog.amvc.engine.media.AudioReader
import app.softfog.amvc.engine.media.ProbedStream
import app.softfog.amvc.engine.media.SourceInfo
import app.softfog.amvc.engine.media.VideoFrontEnd
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The job's inputs on the device: the decode front ends and FFmpeg's AMV encoders. */
class DeviceInputs(
    private val context: Context,
    private val uri: Uri,
    private val source: SourceInfo,
    private val video: ProbedStream,
    /** Null: no audio track (silent blocks). */
    private val audio: ProbedStream?,
    private val profile: OutputProfile,
) : JobInputs {
    override fun openVideo(hardwareDecoder: String?): VideoInput =
        FrontEndInput(VideoFrontEnd(context, uri, source, video, profile, hardwareDecoder), profile, hardwareDecoder)

    override fun openAudio(originUs: Long): AudioInput? =
        audio?.let { ReaderInput(AudioReader(context, uri, it, originUs)) }

    override fun openAudioEncoder(samplesPerBlock: Int): AudioBlockEncoder = NativeAudioEncoder(samplesPerBlock)
}

private class FrontEndInput(
    private val front: VideoFrontEnd,
    profile: OutputProfile,
    private val opened: String?,
) : VideoInput {
    private val encoder = AmvVideoEncoder(profile.frameWidth, profile.frameHeight, profile.fps.toInt())

    override fun next(): JobPicture? = front.next()?.let { JobPicture(it.ptsUs, it.corrupt) }

    override fun encode(out: ByteBuffer): Int {
        front.scaleInto(encoder)
        return encoder.encode(out)
    }

    override fun seek(us: Long) = front.seek(us)
    override val maxPacketSize: Int get() = encoder.maxPacketSize
    override val decodeErrors: Long get() = front.decodeErrors
    override val hardwareDecoder: String? get() = if (front.isHardware) opened else null

    override fun close() {
        try { front.close() } finally { encoder.close() }
    }
}

private class ReaderInput(private val reader: AudioReader) : AudioInput {
    private val buf: ByteBuffer = ByteBuffer.allocateDirect(4096 * 2).order(ByteOrder.nativeOrder())

    override fun read(dst: ShortArray, max: Int): Int {
        val n = reader.read(buf, minOf(max, minOf(dst.size, 4096)))
        buf.asShortBuffer().get(dst, 0, n)
        return n
    }

    override fun seekToSample(sample: Long) = reader.seekToSample(sample)
    override val decodeErrors: Long get() = reader.stats.decodeErrors
    override fun close() = reader.close()
}

private class NativeAudioEncoder(samplesPerBlock: Int) : AudioBlockEncoder {
    private val encoder = AmvAudioEncoder(samplesPerBlock)
    override val blockBytes: Int get() = encoder.blockBytes

    override fun encode(samples: ShortArray, count: Int, out: ByteBuffer): Int {
        encoder.input.clear()
        encoder.input.put(samples, 0, count)
        return encoder.encode(count, out)
    }

    override fun close() = encoder.close()
}
