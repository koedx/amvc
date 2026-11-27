package app.softfog.amvc.engine.amv

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** Helpers shared by the muxer tests. */
internal object AmvTestFiles {
    /** Opens [file] read-write (created if missing) and runs [block] on its channel. */
    fun <T> rw(file: File, block: (FileChannel) -> T): T =
        RandomAccessFile(file, "rw").use { block(it.channel) }

    /** A recognisable video packet of [size] bytes. */
    fun video(index: Int, size: Int): ByteBuffer =
        ByteBuffer.wrap(ByteArray(size) { (index * 31 + it).toByte() })

    /** A recognisable audio block for [params]. */
    fun audio(params: AmvParams, index: Int): ByteBuffer =
        ByteBuffer.wrap(ByteArray(params.blockBytes) { (index * 7 + it * 3 + 1).toByte() })

    /** Odd and even video sizes, so chunk offsets go odd as with real data. */
    fun videoSize(index: Int): Int = 900 + (index * 37) % 400
}
