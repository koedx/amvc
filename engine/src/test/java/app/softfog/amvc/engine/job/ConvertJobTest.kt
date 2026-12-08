package app.softfog.amvc.engine.job

import app.softfog.amvc.engine.amv.AmvParams
import app.softfog.amvc.engine.amv.AmvReader
import app.softfog.amvc.engine.storage.ChannelIo
import app.softfog.amvc.engine.storage.RandomAccessIo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

// The job loop on deterministic fakes: interleave, repeats, checkpoints, stops and resumes,
// crashes, damage and stream ends (spec/04-engine.md, Job).
class ConvertJobTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val params = AmvParams(160, 128, 25)

    // ---- fakes ---------------------------------------------------------------------------------

    /** Pictures with a key frame every [gop]; a corrupt picture counts one decode error, as the readers do. */
    private class FakeVideo(val pics: List<JobPicture>, val gop: Int = 12, val crashAt: Int = -1) : VideoInput {
        var i = 0
        var skipBefore = Long.MIN_VALUE
        var current: JobPicture? = null
        var errors = 0L
        var returned = 0
        override fun next(): JobPicture? {
            while (i < pics.size) {
                val p = pics[i++]
                if (p.ptsUs < skipBefore) continue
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

    private class FakeAudio(val total: Long) : AudioInput {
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

    private inner class FakeEncoder : AudioBlockEncoder {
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

    private inner class Inputs(
        val pics: List<JobPicture>,
        val audioSamples: Long?,
        val crashAt: Int = -1,
    ) : JobInputs {
        var lastAudio: FakeAudio? = null
        override fun openVideo(hardwareDecoder: String?): VideoInput = FakeVideo(pics, crashAt = crashAt)
        override fun openAudio(originUs: Long): AudioInput? = audioSamples?.let { FakeAudio(it).also { a -> lastAudio = a } }
        override fun openAudioEncoder(samplesPerBlock: Int): AudioBlockEncoder = FakeEncoder()
    }

    /** Stops with [reason] at the given calls of stopRequested (counted across one run). */
    private class Control(val stopAt: Set<Int> = emptySet(), var free: Long = Long.MAX_VALUE) : JobControl {
        var calls = 0
        override fun stopRequested(): StopReason? = if (calls++ in stopAt) StopReason.PAUSE else null
        override fun freeBytes(): Long = free
    }

    private fun pts(fps: Double, n: Int, start: Long = 0) = (0 until n).map { start + (it * 1_000_000.0 / fps).toLong() }

    private fun clean(p: List<Long>) = p.map { JobPicture(it, false) }

    private fun <T> withIo(f: File, block: (RandomAccessIo) -> T): T =
        RandomAccessFile(f, "rw").use { raf -> block(ChannelIo(raf.channel)) }

    private fun job(io: RandomAccessIo, inputs: JobInputs, control: JobControl, store: CheckpointStore,
                    durationUs: Long, policy: DamagePolicy = DamagePolicy.CONVERT_READABLE) =
        ConvertJob(params, JobSettings(durationUs, policy, checkpointSeconds = 2), inputs, io, store, control)

    private fun straight(f: File, inputs: Inputs, durationUs: Long): JobOutcome =
        withIo(f) { job(it, inputs, Control(), {}, durationUs).run() }

    // A 23.976 fps source with a 15 s gap (filled) and a jump of an hour (a discontinuity).
    private val mixed: List<JobPicture> = clean(
        pts(24000.0 / 1001, 300) + pts(24000.0 / 1001, 200, start = 27_500_000) +
            pts(24000.0 / 1001, 150, start = 3_700_000_000),
    )
    private val mixedAudio = 22050L * 50

    // ---- tests ---------------------------------------------------------------------------------

    @Test
    fun interleavesPairsAndFillsTheGap() {
        val f = tmp.newFile()
        val out = straight(f, Inputs(mixed, mixedAudio), 40_000_000) as JobOutcome.Finished
        withIo(f) { io ->
            val chunks = AmvReader(io).chunks().toList()
            assertTrue(chunks.zipWithNext().all { (a, b) -> a.stream != b.stream })
        }
        // 12.5 s of 23.976 fps, a filled gap to 27.5 s, 8.3 s, then 6.3 s after the jump.
        assertEquals(1L, out.counters.discontinuities)
        assertTrue(out.counters.repeatedFrames > 300)
        assertEquals(0L, out.result.paddedAudio + out.result.repeatedVideo)
        assertFalse(out.warnings)
    }

    @Test
    fun pausedAndResumedOutputIsIdentical() {
        val whole = tmp.newFile()
        straight(whole, Inputs(mixed, mixedAudio), 40_000_000)
        for (stops in listOf(setOf(0), setOf(1), setOf(37), setOf(250), setOf(612))) {
            val f = tmp.newFile()
            val saved = mutableListOf<JobCheckpoint>()
            var outcome = withIo(f) { job(it, Inputs(mixed, mixedAudio), Control(stops), saved::add, 40_000_000).run() }
            var resumes = 0
            while (outcome is JobOutcome.Stopped) {
                val cp = outcome.checkpoint
                assertEquals(saved.last(), cp)
                // Resumed runs stop again later, past the pictures decoded again from the key frame.
                outcome = withIo(f) { job(it, Inputs(mixed, mixedAudio), Control(stops.map { it + 40 }.toSet()), saved::add, 40_000_000).run(cp) }
                resumes++
            }
            assertTrue(resumes >= 1)
            assertTrue("stops $stops", outcome is JobOutcome.Finished)
            assertArrayEquals("stops $stops", whole.readBytes(), f.readBytes())
        }
    }

    @Test
    fun crashAfterACheckpointResumesFromIt() {
        val whole = tmp.newFile()
        straight(whole, Inputs(mixed, mixedAudio), 40_000_000)
        for (crashAt in listOf(5, 80, 301, 640)) {
            val f = tmp.newFile()
            val saved = mutableListOf<JobCheckpoint>()
            try {
                withIo(f) { job(it, Inputs(mixed, mixedAudio, crashAt), Control(), saved::add, 40_000_000).run() }
                fail("expected a crash")
            } catch (e: IllegalStateException) {
                // The .part file now runs past the last checkpoint (buffered and written pairs).
            }
            val outcome = withIo(f) { job(it, Inputs(mixed, mixedAudio), Control(), saved::add, 40_000_000).run(saved.lastOrNull()) }
            assertTrue(outcome is JobOutcome.Finished)
            assertArrayEquals("crash at $crashAt", whole.readBytes(), f.readBytes())
        }
    }

    @Test
    fun resumedAudioSeeksToTheSampleCount() {
        val f = tmp.newFile()
        val saved = mutableListOf<JobCheckpoint>()
        val stopped = withIo(f) { job(it, Inputs(mixed, mixedAudio), Control(setOf(100)), saved::add, 40_000_000).run() } as JobOutcome.Stopped
        assertEquals(stopped.checkpoint.muxer.videoFrames * params.samplesPerBlock, stopped.checkpoint.audioSamples)
        val inputs = Inputs(mixed, mixedAudio)
        withIo(f) { job(it, inputs, Control(), saved::add, 40_000_000).run(stopped.checkpoint) }
        assertEquals(listOf(stopped.checkpoint.audioSamples), inputs.lastAudio!!.seeks)
    }

    @Test
    fun dataIsForcedBeforeTheCheckpointIsStored() {
        val f = tmp.newFile()
        val events = mutableListOf<String>()
        RandomAccessFile(f, "rw").use { raf ->
            val inner = ChannelIo(raf.channel)
            val io = object : RandomAccessIo by inner {
                override fun write(src: ByteBuffer, position: Long): Int { events += "write"; return inner.write(src, position) }
                override fun force() { events += "force"; inner.force() }
            }
            job(io, Inputs(clean(pts(25.0, 300)), 22050L * 12), Control(), { events += "save" }, 12_000_000).run()
        }
        val saves = events.withIndex().filter { it.value == "save" }.map { it.index }
        assertTrue(saves.size >= 5)
        for (i in saves) assertEquals("force", events.subList(0, i).last { it != "save" })
    }

    @Test
    fun lowStorageStopsAtACheckpoint() {
        val f = tmp.newFile()
        val outcome = withIo(f) { job(it, Inputs(clean(pts(25.0, 300)), 22050L * 12), Control(free = 1000), {}, 12_000_000).run() }
        assertTrue(outcome is JobOutcome.Stopped && outcome.reason == StopReason.STORAGE_FULL)
        assertEquals(50L, (outcome as JobOutcome.Stopped).checkpoint.muxer.videoFrames)
    }

    @Test
    fun leadingCorruptPicturesAreTrimmedAndNotCounted() {
        val p = pts(25.0, 250).mapIndexed { i, t -> JobPicture(t, i < 7) }
        val f = tmp.newFile()
        // The audio reader trims audio before the origin (the first clean picture): 243 blocks.
        val inputs = Inputs(p, 243L * 882)
        val out = withIo(f) { job(it, inputs, Control(), {}, 10_000_000, DamagePolicy.SET_ASIDE).run() } as JobOutcome.Finished
        assertEquals(243L, out.result.videoFrames)
        assertEquals(7L, out.counters.leadingErrors)
        assertEquals(0L, out.counters.damageErrors)
        // The finished file ends 0.28 s short of the probed duration: within the 1 s allowance.
        assertFalse(out.warnings)
    }

    @Test
    fun corruptPictureMidFileIsRepeatedOverOrSetsAside() {
        val p = pts(25.0, 250).mapIndexed { i, t -> JobPicture(t, i == 100) }
        val readable = withIo(tmp.newFile()) { job(it, Inputs(p, 22050L * 10), Control(), {}, 10_000_000).run() } as JobOutcome.Finished
        assertEquals(250L, readable.result.videoFrames)
        assertEquals(1L, readable.counters.repeatedFrames)
        assertEquals(1L, readable.counters.damageErrors)
        assertTrue(readable.warnings)

        val aside = withIo(tmp.newFile()) { job(it, Inputs(p, 22050L * 10), Control(), {}, 10_000_000, DamagePolicy.SET_ASIDE).run() }
        assertTrue(aside is JobOutcome.SetAside)
    }

    @Test
    fun audioShorterThanVideoEndsInSilentBlocks() {
        val f = tmp.newFile()
        val out = withIo(f) { job(it, Inputs(clean(pts(25.0, 250)), 22050L * 6 + 100), Control(), {}, 10_000_000).run() } as JobOutcome.Finished
        assertEquals(250L, out.result.videoFrames)
        assertEquals(22050L * 6 + 100, out.result.audioSamples)
        assertEquals(10_000_000L, out.result.durationMicros)
    }

    @Test
    fun audioLongerThanVideoContinuesWithRepeatedFramesUpToTheDuration() {
        val f = tmp.newFile()
        val out = withIo(f) { job(it, Inputs(clean(pts(25.0, 150)), 22050L * 30), Control(), {}, 10_000_000).run() } as JobOutcome.Finished
        // Audio is written to the probed 10 s plus 1 s.
        assertEquals(11_000_000L, out.result.durationMicros)
        assertEquals(275L, out.result.videoFrames)
        assertEquals(125L, out.result.repeatedVideo)
    }

    @Test
    fun noAudioTrackGivesSilentBlocks() {
        val f = tmp.newFile()
        val out = withIo(f) { job(it, Inputs(clean(pts(25.0, 100)), null), Control(), {}, 4_000_000).run() } as JobOutcome.Finished
        assertEquals(100L, out.result.videoFrames)
        assertEquals(0L, out.result.audioSamples)
        withIo(f) { io -> assertEquals(200, AmvReader(io).chunks().count()) }
    }

    @Test
    fun nothingDecodableIsSetAside() {
        val p = pts(25.0, 50).map { JobPicture(it, true) }
        val out = withIo(tmp.newFile()) { job(it, Inputs(p, 22050L), Control(), {}, 2_000_000).run() }
        assertNotNull((out as JobOutcome.SetAside).reason)
    }
}
