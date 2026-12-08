package app.softfog.amvc.engine.amv

import java.nio.ByteBuffer
import java.nio.ByteOrder
import app.softfog.amvc.engine.storage.ChannelIo
import app.softfog.amvc.engine.storage.RandomAccessIo
import java.nio.channels.FileChannel

/** The header fields of an AMV file. */
data class AmvHeader(
    val width: Int,
    val height: Int,
    val usPerFrame: Int,
    /** Video time base denominator and numerator (frames per second = den / num). */
    val timeBaseDen: Int,
    val timeBaseNum: Int,
    val sampleRate: Int,
    val channels: Int,
    /** The patched duration in whole seconds; 0 in an unfinished file (and a finished one under 1 s). */
    val durationSeconds: Long,
)

/** One chunk: stream 0 video, 1 audio; [offset] is where its tag starts, data follows 8 bytes later. */
data class AmvChunk(val stream: Int, val offset: Long, val size: Int) {
    val dataOffset: Long get() = offset + 8
    val end: Long get() = offset + 8 + size
}

/** Result of walking a file's chunks. */
data class AmvScan(
    val videoChunks: Long,
    val audioChunks: Long,
    /** End of the last complete video+audio pair (or the header's end): the safe cut point. */
    val endOfLastPair: Long,
    /** Video chunks up to [endOfLastPair]. */
    val pairs: Long,
    /** Tag offset of the last video chunk before [endOfLastPair], or -1. */
    val lastVideoOffset: Long,
    /** The chunks end in `AMV_END_` (with FFmpeg's pad byte when needed) at the end of the file. */
    val hasTrailer: Boolean,
    /** Where the walk stopped: the trailer, a cut-off chunk, unknown bytes, or the file's end. */
    val stoppedAt: Long,
)

/**
 * Reads AMV files as amvc and FFmpeg write them: fixed 316-byte header, then chunks until
 * `AMV_END_`. Tolerates a cut-off end (partial outputs), stopping at the first incomplete or
 * unknown chunk.
 */
class AmvReader(private val io: RandomAccessIo) {
    constructor(channel: FileChannel) : this(ChannelIo(channel))

    private val fileSize: Long = io.size()

    val header: AmvHeader = readHeader()

    /** Chunks in file order, ending at the trailer or at the first incomplete or unknown chunk. */
    fun chunks(): Sequence<AmvChunk> = sequence {
        var pos = AmvParams.HEADER_SIZE.toLong()
        val head = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        while (pos + 8 <= fileSize) {
            head.clear()
            read(head, pos)
            val stream = when (tag(head)) {
                "00dc" -> 0
                "01wb" -> 1
                else -> break
            }
            val size = head.getInt(4)
            if (size < 0 || pos + 8 + size > fileSize) break
            yield(AmvChunk(stream, pos, size))
            pos += 8 + size
        }
    }

    /** Walks every chunk (see [AmvScan]). */
    fun scan(): AmvScan {
        var video = 0L
        var audio = 0L
        var pairs = 0L
        var endOfPair = AmvParams.HEADER_SIZE.toLong()
        var lastVideo = -1L
        var lastVideoOfPair = -1L
        var pendingVideo = false
        var end = AmvParams.HEADER_SIZE.toLong()
        for (c in chunks()) {
            if (c.stream == 0) {
                video++
                lastVideo = c.offset
                pendingVideo = true
            } else {
                audio++
                if (pendingVideo) {
                    pairs++
                    endOfPair = c.end
                    lastVideoOfPair = lastVideo
                    pendingVideo = false
                }
            }
            end = c.end
        }
        val trailerAt = if (end and 1L == 1L && byteAt(end) == 0) end + 1 else end
        val hasTrailer = trailerAt + 8 == fileSize && bytes(trailerAt, 8).contentEquals(TRAILER)
        return AmvScan(video, audio, endOfPair, pairs, lastVideoOfPair, hasTrailer, if (hasTrailer) fileSize else end)
    }

    /** Reads a chunk's data into a new array. */
    fun data(chunk: AmvChunk): ByteArray = bytes(chunk.dataOffset, chunk.size)

    private fun readHeader(): AmvHeader {
        require(fileSize >= AmvParams.HEADER_SIZE) { "file shorter than the AMV header ($fileSize bytes)" }
        val b = ByteBuffer.wrap(bytes(0, AmvParams.HEADER_SIZE)).order(ByteOrder.LITTLE_ENDIAN)
        fun at(offset: Int, t: String) =
            require(String(b.array(), offset, 4, Charsets.US_ASCII) == t) { "no '$t' at byte $offset: not an AMV file" }
        at(0, "RIFF"); at(8, "AMV "); at(24, "amvh"); at(276, "strf"); at(312, "movi")
        val d = AmvParams.DURATION_OFFSET
        val seconds = (b.get(d).toLong() and 0xff) + 60 * (b.get(d + 1).toLong() and 0xff) +
            3600 * (b.getShort(d + 2).toLong() and 0xffff)
        return AmvHeader(
            width = b.getInt(64), height = b.getInt(68), usPerFrame = b.getInt(32),
            timeBaseDen = b.getInt(72), timeBaseNum = b.getInt(76),
            sampleRate = b.getInt(288), channels = b.getShort(286).toInt(),
            durationSeconds = seconds,
        )
    }

    private fun byteAt(pos: Long): Int = if (pos < fileSize) bytes(pos, 1)[0].toInt() and 0xff else -1

    private fun bytes(pos: Long, n: Int): ByteArray {
        if (pos + n > fileSize) return ByteArray(0)
        val b = ByteBuffer.allocate(n)
        read(b, pos)
        return b.array()
    }

    private fun read(dst: ByteBuffer, at: Long) {
        var pos = at
        while (dst.hasRemaining()) {
            val n = io.read(dst, pos)
            check(n >= 0) { "unexpected end of file at $pos" }
            pos += n
        }
        dst.flip()
    }

    private fun tag(b: ByteBuffer) = String(b.array(), 0, 4, Charsets.US_ASCII)

    companion object {
        private val TRAILER = "AMV_END_".toByteArray(Charsets.US_ASCII)
    }
}
