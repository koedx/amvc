package app.softfog.amvc.engine.amv

import app.softfog.amvc.engine.amv.AmvTestFiles.rw
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer

/**
 * Byte-identity with FFmpeg's AMV muxer: reference files made by the pinned test-only ffmpeg
 * (engine/ffmpeg/check-encoders.sh with AMVC_MUX_FIXTURES, run by CI before the unit tests)
 * are read chunk by chunk and remuxed. Skipped when the files are not there (local runs).
 */
class AmvMuxerFfmpegTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val fixtures: List<File> by lazy {
        val dir = System.getProperty("amvc.muxFixtures")?.let(::File)
        assumeTrue("AMV reference files not provided (set AMVC_MUX_FIXTURES)", dir != null)
        val files = dir!!.listFiles { f -> f.name.endsWith(".amv") }.orEmpty().sortedBy { it.name }
        assertTrue("expected 6 reference files in $dir, found ${files.size}", files.size >= 6)
        files
    }

    /** Params from a name like 160x128-25-pairs.amv. */
    private fun paramsOf(f: File): AmvParams {
        val (size, fps) = f.name.split('-')
        val (w, h) = size.split('x').map(String::toInt)
        return AmvParams(w, h, fps.toInt())
    }

    private class Packet(val stream: Int, val data: ByteArray)

    private fun packetsOf(f: File): List<Packet> = rw(f) { ch ->
        val reader = AmvReader(ch)
        reader.chunks().map { Packet(it.stream, reader.data(it)) }.toList()
    }

    private fun AmvMuxer.write(p: Packet) {
        if (p.stream == 0) writeVideo(ByteBuffer.wrap(p.data)) else writeAudio(ByteBuffer.wrap(p.data))
    }

    @Test
    fun readerAndHeaderAgreeWithFfmpeg() {
        for (f in fixtures) {
            val params = paramsOf(f)
            rw(f) { ch ->
                val reader = AmvReader(ch)
                val scan = reader.scan()
                assertTrue("${f.name}: trailer", scan.hasTrailer)
                assertEquals("${f.name}: alternation", scan.videoChunks, scan.audioChunks)
                assertEquals("${f.name}: pairs", scan.videoChunks, scan.pairs)
                assertEquals(params.width, reader.header.width)
                assertEquals(params.usPerFrame, reader.header.usPerFrame)
                reader.chunks().filter { it.stream == 1 }.forEach {
                    assertEquals("${f.name}: audio block size", params.blockBytes, it.size)
                }
            }
        }
    }

    @Test
    fun remuxIsByteIdentical() {
        for (f in fixtures) {
            val params = paramsOf(f)
            val out = tmp.newFile()
            val result = rw(out) { ch ->
                val m = AmvMuxer.create(ch, params)
                packetsOf(f).forEach { m.write(it) }
                m.finish()
            }
            assertEquals("${f.name}: no padding needed for FFmpeg's own order", 0, result.paddedAudio + result.repeatedVideo)
            assertArrayEquals("${f.name}: bytes", f.readBytes(), out.readBytes())
        }
    }

    @Test
    fun resumedRemuxIsByteIdentical() {
        for (f in fixtures) {
            val params = paramsOf(f)
            val packets = packetsOf(f)
            // Cut points after audio chunks (complete pairs) at a third and two thirds.
            val cuts = listOf(packets.size / 3, 2 * packets.size / 3).map { it - it % 2 }
            val out = tmp.newFile()
            var cp = rw(out) { ch -> AmvMuxer.create(ch, params).checkpoint() }
            var next = 0
            for (cut in cuts + packets.size) {
                cp = rw(out) { ch ->
                    val m = AmvMuxer.resume(ch, params, cp)
                    while (next < cut) m.write(packets[next++])
                    if (cut == packets.size) {
                        m.finish(); cp
                    } else {
                        val c = m.checkpoint()
                        // A pair that reaches the disk but whose checkpoint row is lost in the "crash".
                        m.write(packets[cut]); m.write(packets[cut + 1]); m.checkpoint()
                        c
                    }
                }
            }
            assertArrayEquals("${f.name}: bytes after two resumes", f.readBytes(), out.readBytes())
        }
    }
}
