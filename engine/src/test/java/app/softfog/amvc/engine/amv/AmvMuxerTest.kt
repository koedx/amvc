package app.softfog.amvc.engine.amv

import app.softfog.amvc.engine.amv.AmvTestFiles.audio
import app.softfog.amvc.engine.amv.AmvTestFiles.rw
import app.softfog.amvc.engine.amv.AmvTestFiles.video
import app.softfog.amvc.engine.amv.AmvTestFiles.videoSize
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer

// Muxer behaviour on synthetic packets; byte-identity with FFmpeg is AmvMuxerFfmpegTest.
class AmvMuxerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val params = AmvParams(160, 128, 25)

    /** Writes [pairs] video+audio pairs in one go and finishes. */
    private fun straight(file: File, pairs: Int): AmvResult = rw(file) { ch ->
        val m = AmvMuxer.create(ch, params)
        repeat(pairs) { m.writeVideo(video(it, videoSize(it))); m.writeAudio(audio(params, it)) }
        m.finish()
    }

    @Test
    fun pairsRoundTripThroughTheReader() {
        val f = tmp.newFile()
        val r = straight(f, 30)
        assertEquals(30, r.videoFrames)
        assertEquals(0, r.paddedAudio + r.repeatedVideo)
        assertEquals(1_200_000, r.durationMicros)
        rw(f) { ch ->
            val reader = AmvReader(ch)
            assertEquals(160, reader.header.width)
            assertEquals(1, reader.header.durationSeconds)
            val chunks = reader.chunks().toList()
            assertEquals(60, chunks.size)
            chunks.forEachIndexed { i, c ->
                assertEquals(i % 2, c.stream)
                val expected = if (c.stream == 0) video(i / 2, videoSize(i / 2)) else audio(params, i / 2)
                assertArrayEquals(expected.array(), reader.data(c))
            }
            val scan = reader.scan()
            assertTrue(scan.hasTrailer)
            assertEquals(30, scan.pairs)
            assertEquals(chunks.last().end, scan.endOfLastPair)
            assertEquals(f.length(), scan.stoppedAt)
        }
    }

    @Test
    fun trailerIsPaddedToAnEvenOffset() {
        for (pairs in 1..4) {
            val f = tmp.newFile()
            straight(f, pairs)
            val bytes = f.readBytes()
            assertEquals("AMV_END_", String(bytes, bytes.size - 8, 8))
            val endOfChunks = AmvParams.HEADER_SIZE + (0 until pairs).sumOf { 16 + videoSize(it) + params.blockBytes }
            assertEquals(endOfChunks + (endOfChunks and 1) + 8, bytes.size)
        }
    }

    @Test
    fun keepsStrictAlternationLikeFfmpeg() {
        val f = tmp.newFile()
        val r = rw(f) { ch ->
            AmvMuxer.create(ch, params).run {
                writeAudio(audio(params, 0))       // first packet audio: allowed, as in FFmpeg
                writeAudio(audio(params, 1))       // A A: empty video chunk (no frame yet)
                writeVideo(video(0, 501))
                writeVideo(video(1, 502))          // V V: silent block in between
                writeAudio(audio(params, 2))
                writeAudio(audio(params, 3))       // A A: frame 1 repeated
                writeVideo(video(2, 503))          // ends on video: silent block at finish
                finish()
            }
        }
        assertEquals(2, r.paddedAudio)
        assertEquals(2, r.repeatedVideo)
        assertEquals(5, r.videoFrames)
        assertEquals(4L * params.samplesPerBlock, r.audioSamples)
        rw(f) { ch ->
            val reader = AmvReader(ch)
            val chunks = reader.chunks().toList()
            assertEquals(listOf(1, 0, 1, 0, 1, 0, 1, 0, 1, 0, 1), chunks.map { it.stream })
            assertEquals(0, chunks[1].size)
            assertArrayEquals(video(1, 502).array(), reader.data(chunks[7]))
            val silent = reader.data(chunks[4])
            assertEquals(params.samplesPerBlock, ByteBuffer.wrap(silent).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(4))
            assertTrue(silent.withIndex().all { (i, b) -> i in 4..7 || b == 0.toByte() })
            assertTrue(reader.scan().hasTrailer)
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsAudioBlocksOfTheWrongSize() {
        rw(tmp.newFile()) { AmvMuxer.create(it, params).writeAudio(ByteBuffer.allocate(params.blockBytes - 1)) }
    }

    @Test(expected = IllegalStateException::class)
    fun checkpointNeedsACompletePair() {
        rw(tmp.newFile()) { AmvMuxer.create(it, params).run { writeVideo(video(0, 10)); checkpoint() } }
    }

    @Test
    fun largePacketsBypassTheBuffer() {
        val f = tmp.newFile()
        rw(f) { ch ->
            AmvMuxer.create(ch, params).run {
                writeVideo(video(0, 200_000)); writeAudio(audio(params, 0))
                writeVideo(video(1, 70_000)); writeAudio(audio(params, 1))
                finish()
            }
        }
        rw(f) { ch ->
            val reader = AmvReader(ch)
            val chunks = reader.chunks().toList()
            assertArrayEquals(video(0, 200_000).array(), reader.data(chunks[0]))
            assertArrayEquals(video(1, 70_000).array(), reader.data(chunks[2]))
        }
    }

    @Test
    fun resumeAfterACrashGivesTheSameFile() {
        val reference = tmp.newFile().also { straight(it, 40) }.readBytes()
        for (stopAt in listOf(0, 1, 17, 39, 40)) {
            val f = tmp.newFile()
            val cp = rw(f) { ch ->
                val m = AmvMuxer.create(ch, params)
                repeat(stopAt) { m.writeVideo(video(it, videoSize(it))); m.writeAudio(audio(params, it)) }
                val cp = m.checkpoint()
                // Written after the checkpoint, then lost: two pairs reach the disk (their
                // checkpoint row never does), then a torn chunk.
                repeat(2) { m.writeVideo(video(99, 1000)); m.writeAudio(audio(params, 99)) }
                m.checkpoint()
                ch.write(ByteBuffer.wrap("00dc".toByteArray() + ByteArray(5)), ch.size())
                cp
            }
            rw(f) { ch ->
                val m = AmvMuxer.resume(ch, params, cp)
                (stopAt until 40).forEach { m.writeVideo(video(it, videoSize(it))); m.writeAudio(audio(params, it)) }
                m.finish()
            }
            assertArrayEquals("resume after $stopAt pairs", reference, f.readBytes())
        }
    }

    @Test
    fun resumeKeepsTheLastFrameForRepeats() {
        val reference = tmp.newFile().also { f ->
            rw(f) { ch ->
                AmvMuxer.create(ch, params).run {
                    writeVideo(video(0, 777)); writeAudio(audio(params, 0)); writeAudio(audio(params, 1)); finish()
                }
            }
        }.readBytes()
        val f = tmp.newFile()
        val cp = rw(f) { ch -> AmvMuxer.create(ch, params).run { writeVideo(video(0, 777)); writeAudio(audio(params, 0)); checkpoint() } }
        rw(f) { ch -> AmvMuxer.resume(ch, params, cp).run { writeAudio(audio(params, 1)); finish() } }
        assertArrayEquals(reference, f.readBytes())
    }

    @Test
    fun resumeRefusesWhatItCannotContinue() {
        val f = tmp.newFile()
        val cp = rw(f) { ch ->
            AmvMuxer.create(ch, params).run { repeat(5) { writeVideo(video(it, 600)); writeAudio(audio(params, it)) }; checkpoint() }
        }
        fun refused(what: String, block: () -> Unit) {
            try { block(); fail("$what: resume accepted") } catch (_: AmvResumeException) { }
        }
        refused("other profile") { rw(f) { AmvMuxer.resume(it, AmvParams(160, 128, 30), cp) } }
        refused("checkpoint past the end") { rw(f) { AmvMuxer.resume(it, params, cp.copy(byteOffset = f.length() + 1)) } }
        refused("no video chunk there") { rw(f) { AmvMuxer.resume(it, params, cp.copy(lastVideoOffset = cp.lastVideoOffset + 2)) } }
        val finished = tmp.newFile().also { straight(it, 50) }
        refused("finished file") { rw(finished) { AmvMuxer.resume(it, params, cp) } }
        assertFalse(f.length() < cp.byteOffset)
    }

    @Test
    fun readerStopsAtACutOffChunk() {
        val f = tmp.newFile()
        straight(f, 10)
        val bytes = f.readBytes()
        val cut = tmp.newFile().apply { writeBytes(bytes.copyOf(bytes.size - 8 - 200)) } // trailer and part of the last audio
        rw(cut) { ch ->
            val scan = AmvReader(ch).scan()
            assertFalse(scan.hasTrailer)
            assertEquals(10, scan.videoChunks)
            assertEquals(9, scan.audioChunks)
            assertEquals(9, scan.pairs)
            assertTrue(scan.lastVideoOffset < scan.endOfLastPair)
        }
    }
}
