package app.softfog.amvc.engine.amv

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import app.softfog.amvc.engine.storage.ChannelIo
import app.softfog.amvc.engine.storage.RandomAccessIo
import java.nio.channels.FileChannel

/**
 * Where a muxer can be resumed from. Taken only after a complete video+audio pair (or before
 * any packet), and only after the data up to [byteOffset] has been forced to disk, so a
 * database row holding it never points past what is on disk.
 */
data class AmvCheckpoint(
    /** File length to truncate to on resume. */
    val byteOffset: Long,
    /** Video chunks written, repeated frames included (FFmpeg counts them for the duration). */
    val videoFrames: Long,
    /** Audio samples written in real blocks; inserted silent blocks count 0, as in FFmpeg. */
    val audioSamples: Long,
    /** Offset of the last video chunk's tag, or -1 before the first; reread to repeat it. */
    val lastVideoOffset: Long,
    /** Silent audio blocks inserted so far (video followed video). */
    val paddedAudio: Long,
    /** Video frames repeated so far (audio followed audio). */
    val repeatedVideo: Long,
)

/** What a finished file holds. */
data class AmvResult(
    val bytes: Long,
    val videoFrames: Long,
    val audioSamples: Long,
    val durationMicros: Long,
    val paddedAudio: Long,
    val repeatedVideo: Long,
)

/** A `.part` file that cannot be resumed from the given checkpoint; restart the item. */
class AmvResumeException(message: String) : IOException(message)

/**
 * AMV muxer, byte-identical to FFmpeg's (libavformat/amvenc.c) for the same packets.
 *
 * Writes the header at [create], appends `00dc` (video) and `01wb` (audio) chunks with no
 * padding between them, and at [finish] writes the trailer and patches the duration. Like
 * FFmpeg it keeps the strict video/audio alternation players need: a video after a video gets
 * a silent audio block between them, an audio after an audio gets the last video frame
 * repeated, and a file ending on video gets one silent block. The job is expected to supply
 * pairs; the padding counters report when it did not.
 *
 * Audio blocks must be exactly [AmvParams.blockBytes] long (FFmpeg only warns; players crash).
 * The file must be readable and writable (resume reads the header and last video chunk).
 * Writes are buffered; [checkpoint] and [finish] force them to disk. Not thread-safe.
 */
class AmvMuxer private constructor(
    private val io: RandomAccessIo,
    val params: AmvParams,
    startOffset: Long,
    private var videoFrames: Long,
    private var audioSamples: Long,
    private var lastVideoOffset: Long,
    private var paddedAudio: Long,
    private var repeatedVideo: Long,
    private var lastStream: Int,
    initialLastVideo: ByteArray,
) {
    private val buffer: ByteBuffer = ByteBuffer.allocate(BUFFER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
    private val silentBlock: ByteBuffer = ByteBuffer.allocate(params.blockBytes).order(ByteOrder.LITTLE_ENDIAN)
        .apply { putInt(4, params.samplesPerBlock) }
    /** File offset of the buffer's first byte. */
    private var flushedTo: Long = startOffset
    private var lastVideo: ByteArray = initialLastVideo.copyOf(maxOf(initialLastVideo.size, 4096))
    private var lastVideoSize: Int = initialLastVideo.size
    private var finished = false

    /** Bytes written so far, buffered ones included. */
    val position: Long get() = flushedTo + buffer.position()

    /** Video chunks written so far, repeats included. */
    val videoFramesWritten: Long get() = videoFrames

    /** Appends one video frame (the buffer's remaining bytes; its position is left unchanged). */
    fun writeVideo(packet: ByteBuffer) {
        checkOpen()
        if (lastStream == VIDEO) {
            writeChunk(AUDIO, silentBlock.duplicate())
            paddedAudio++
        }
        val size = packet.remaining()
        if (lastVideo.size < size) lastVideo = ByteArray(maxOf(size, lastVideo.size * 2))
        packet.duplicate().get(lastVideo, 0, size)
        lastVideoSize = size
        lastVideoOffset = position
        writeChunk(VIDEO, packet.duplicate())
        videoFrames++
    }

    /**
     * Appends the last video frame again (frame-rate conversion filling a skipped slot). Same
     * bytes as [writeVideo] with that frame; works after [resume] too, which rereads it.
     */
    fun repeatVideo() {
        writeVideo(ByteBuffer.wrap(lastVideo, 0, lastVideoSize))
    }

    /**
     * Appends a silent audio block (no real samples: the duration ignores it), the same block
     * the muxer inserts itself; for a job whose source audio has ended or does not exist.
     */
    fun writeSilentAudio() {
        checkOpen()
        if (lastStream == AUDIO) {
            lastVideoOffset = position
            writeChunk(VIDEO, ByteBuffer.wrap(lastVideo, 0, lastVideoSize))
            videoFrames++
            repeatedVideo++
        }
        writeChunk(AUDIO, silentBlock.duplicate())
    }

    /**
     * Appends one audio block (the buffer's remaining bytes, exactly [AmvParams.blockBytes]).
     * [samples] is the block's real sample count, used only for the duration (a padded last
     * block may hold fewer).
     */
    fun writeAudio(packet: ByteBuffer, samples: Int = params.samplesPerBlock) {
        checkOpen()
        require(packet.remaining() == params.blockBytes) {
            "audio block of ${packet.remaining()} bytes, expected ${params.blockBytes}"
        }
        require(samples in 0..params.samplesPerBlock) { "samples $samples" }
        if (lastStream == AUDIO) {
            // FFmpeg's padding video packet counts one frame even before any real frame (size 0).
            lastVideoOffset = position
            writeChunk(VIDEO, ByteBuffer.wrap(lastVideo, 0, lastVideoSize))
            videoFrames++
            repeatedVideo++
        }
        writeChunk(AUDIO, packet.duplicate())
        audioSamples += samples
    }

    /**
     * Forces everything written to disk and returns the resume point. Only valid after an
     * audio block (a complete pair) or before the first packet.
     */
    fun checkpoint(): AmvCheckpoint {
        checkOpen()
        check(lastStream != VIDEO) { "checkpoint inside a pair (last chunk was video)" }
        flush()
        io.force()
        return AmvCheckpoint(position, videoFrames, audioSamples, lastVideoOffset, paddedAudio, repeatedVideo)
    }

    /** Writes the trailer and the duration, forces the file to disk. The file stays open. */
    fun finish(): AmvResult {
        checkOpen()
        if (lastStream == VIDEO) {
            writeChunk(AUDIO, silentBlock.duplicate())
            paddedAudio++
        }
        ensure(1 + TRAILER.size)
        if (position and 1L == 1L) buffer.put(0) // end of the movi list: pad to even
        buffer.put(TRAILER)
        flush()
        val micros = maxOf(
            AmvParams.rescale(videoFrames, 1_000_000L * params.fpsDen, params.fpsNum.toLong()),
            AmvParams.rescale(audioSamples, 1_000_000L, params.sampleRate.toLong()),
        )
        writeFully(ByteBuffer.wrap(AmvParams.durationField(micros)), AmvParams.DURATION_OFFSET.toLong())
        io.force()
        finished = true
        return AmvResult(position, videoFrames, audioSamples, micros, paddedAudio, repeatedVideo)
    }

    private fun writeChunk(stream: Int, data: ByteBuffer) {
        val size = data.remaining()
        ensure(8)
        buffer.put(if (stream == VIDEO) TAG_VIDEO else TAG_AUDIO).putInt(size)
        if (size > buffer.capacity()) {
            flush()
            writeFully(data, flushedTo)
            flushedTo += size
        } else {
            ensure(size)
            buffer.put(data)
        }
        lastStream = stream
    }

    private fun ensure(bytes: Int) {
        if (buffer.remaining() < bytes) flush()
    }

    private fun flush() {
        buffer.flip()
        val n = buffer.remaining()
        writeFully(buffer, flushedTo)
        flushedTo += n
        buffer.clear()
    }

    private fun writeFully(src: ByteBuffer, at: Long) {
        var pos = at
        while (src.hasRemaining()) pos += io.write(src, pos)
    }

    private fun checkOpen() = check(!finished) { "muxer finished" }

    companion object {
        private const val VIDEO = 0
        private const val AUDIO = 1
        private const val NONE = -1
        private const val BUFFER_SIZE = 64 * 1024
        private val TAG_VIDEO = "00dc".toByteArray(Charsets.US_ASCII)
        private val TAG_AUDIO = "01wb".toByteArray(Charsets.US_ASCII)
        private val TRAILER = "AMV_END_".toByteArray(Charsets.US_ASCII)

        /** Starts a new file: truncates [io] to 0 and writes the header. */
        fun create(io: RandomAccessIo, params: AmvParams): AmvMuxer {
            io.truncate(0)
            val header = ByteBuffer.wrap(params.header())
            var pos = 0L
            while (header.hasRemaining()) pos += io.write(header, pos)
            return AmvMuxer(io, params, AmvParams.HEADER_SIZE.toLong(), 0, 0, -1, 0, 0, NONE, ByteArray(0))
        }

        /**
         * Reopens a `.part` file at [checkpoint]: checks that its header is the one [params]
         * gives (unfinished: duration 0) and that it reaches the checkpoint, truncates it there
         * and rereads the last video frame. Throws [AmvResumeException] when it cannot.
         */
        fun resume(io: RandomAccessIo, params: AmvParams, checkpoint: AmvCheckpoint): AmvMuxer {
            val header = ByteBuffer.allocate(AmvParams.HEADER_SIZE)
            readFully(io, header, 0)
            if (!header.array().contentEquals(params.header())) {
                throw AmvResumeException("header does not match the profile, or the file is finished")
            }
            val cp = checkpoint
            val size = io.size()
            if (cp.byteOffset < AmvParams.HEADER_SIZE || size < cp.byteOffset) {
                throw AmvResumeException("file is $size bytes, checkpoint at ${cp.byteOffset}")
            }
            io.truncate(cp.byteOffset)
            var lastVideo = ByteArray(0)
            if (cp.lastVideoOffset >= 0) {
                if (cp.lastVideoOffset < AmvParams.HEADER_SIZE || cp.lastVideoOffset + 8 > cp.byteOffset) {
                    throw AmvResumeException("last video chunk offset ${cp.lastVideoOffset} out of range")
                }
                val head = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                readFully(io, head, cp.lastVideoOffset)
                val n = head.getInt(4)
                if (!head.array().copyOf(4).contentEquals(TAG_VIDEO) || n < 0 || cp.lastVideoOffset + 8 + n > cp.byteOffset) {
                    throw AmvResumeException("no video chunk at ${cp.lastVideoOffset}")
                }
                val data = ByteBuffer.allocate(n)
                readFully(io, data, cp.lastVideoOffset + 8)
                lastVideo = data.array()
            }
            val last = if (cp.byteOffset == AmvParams.HEADER_SIZE.toLong()) NONE else AUDIO
            return AmvMuxer(
                io, params, cp.byteOffset, cp.videoFrames, cp.audioSamples, cp.lastVideoOffset,
                cp.paddedAudio, cp.repeatedVideo, last, lastVideo,
            )
        }

        fun create(channel: FileChannel, params: AmvParams): AmvMuxer = create(ChannelIo(channel), params)

        fun resume(channel: FileChannel, params: AmvParams, checkpoint: AmvCheckpoint): AmvMuxer =
            resume(ChannelIo(channel), params, checkpoint)

        private fun readFully(io: RandomAccessIo, dst: ByteBuffer, at: Long) {
            var pos = at
            while (dst.hasRemaining()) {
                val n = io.read(dst, pos)
                if (n < 0) throw AmvResumeException("file ends at $pos")
                pos += n
            }
            dst.flip()
        }
    }
}
