package app.softfog.amvc.engine.storage

import android.system.ErrnoException
import android.system.Os
import java.io.FileDescriptor
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Positional reads and writes on one open file, as the AMV muxer and reader need them: a
 * `.part` file is written, forced to disk at checkpoints, truncated and reread on resume.
 *
 * On the device [FdIo] works on the output's file descriptor (from the Storage Access
 * Framework, opened "rw"): `FileOutputStream(fd).channel` cannot read and
 * `FileInputStream(fd).channel` cannot write, and resume needs both on one descriptor.
 * Tests use [ChannelIo].
 */
interface RandomAccessIo {
    /** Reads into [dst] at [position]; returns the count, or -1 at the end of the file. */
    fun read(dst: ByteBuffer, position: Long): Int

    /** Writes from [src] at [position]; returns the count. */
    fun write(src: ByteBuffer, position: Long): Int

    fun size(): Long

    /** Sets the size to [size] (a real ftruncate: also releases reserved blocks past it). */
    fun truncate(size: Long)

    /** Forces written data to disk (fdatasync). */
    fun force()
}

/** [RandomAccessIo] over a [FileChannel] (JVM tests, files the app opens itself). */
class ChannelIo(private val channel: FileChannel) : RandomAccessIo {
    override fun read(dst: ByteBuffer, position: Long): Int = channel.read(dst, position)
    override fun write(src: ByteBuffer, position: Long): Int = channel.write(src, position)
    override fun size(): Long = channel.size()
    override fun truncate(size: Long) {
        // FileChannel.truncate never grows a file; nothing here needs it to.
        check(size <= channel.size()) { "ChannelIo cannot grow a file" }
        channel.truncate(size)
    }
    override fun force() = channel.force(false)
}

/** [RandomAccessIo] over a file descriptor with pread/pwrite (android.system.Os). */
class FdIo(private val fd: FileDescriptor) : RandomAccessIo {
    override fun read(dst: ByteBuffer, position: Long): Int = io {
        if (!dst.hasRemaining()) return@io 0
        val n = Os.pread(fd, dst, position)
        if (n == 0) -1 else n
    }

    override fun write(src: ByteBuffer, position: Long): Int = io { Os.pwrite(fd, src, position) }
    override fun size(): Long = io { Os.fstat(fd).st_size }
    override fun truncate(size: Long) = io { Os.ftruncate(fd, size) }
    override fun force() = io { Os.fdatasync(fd) }

    private inline fun <T> io(block: () -> T): T = try {
        block()
    } catch (e: ErrnoException) {
        throw IOException(e.message, e)
    }
}
