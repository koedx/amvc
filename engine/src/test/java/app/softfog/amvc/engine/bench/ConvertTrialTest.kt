package app.softfog.amvc.engine.bench

import app.softfog.amvc.engine.amv.AmvParams
import app.softfog.amvc.engine.job.FakeInputs
import app.softfog.amvc.engine.job.JobControl
import app.softfog.amvc.engine.job.JobOutcome
import app.softfog.amvc.engine.job.JobPicture
import app.softfog.amvc.engine.job.JobSettings
import app.softfog.amvc.engine.job.StopReason
import app.softfog.amvc.engine.job.clean
import app.softfog.amvc.engine.job.pts
import app.softfog.amvc.engine.storage.ChannelIo
import app.softfog.amvc.engine.storage.RandomAccessIo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

// Planned crashes and pauses, and reading the finished file back (spec/07-ui.md, Bench plans).
class ConvertTrialTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val params = AmvParams(160, 128, 25)
    private val film: List<JobPicture> = clean(pts(24000.0 / 1001, 720))
    private val filmUs = 30_030_000L
    private var opened = 0

    private fun <T> withIo(f: File, block: (RandomAccessIo) -> T): T =
        RandomAccessFile(f, "rw").use { raf -> block(ChannelIo(raf.channel)) }

    private fun trial(f: File, stops: List<Interruption>, stopRequested: () -> StopReason? = { null }) = ConvertTrial(
        params, JobSettings(filmUs), FakeInputs(params, film, 22050L * 30), stops,
        withOutput = { attempt ->
            opened++
            withIo(f) { io ->
                attempt(io, object : JobControl {
                    override fun stopRequested() = stopRequested()
                    override fun freeBytes() = Long.MAX_VALUE
                })
            }
        },
    ).run()

    private fun crash(at: Double) = Interruption(Interruption.Kind.CRASH, at)
    private fun pause(at: Double) = Interruption(Interruption.Kind.PAUSE, at)

    @Test fun interruptedOutputIsIdentical() {
        val whole = tmp.newFile()
        val straight = trial(whole, emptyList())
        assertTrue(straight.outcome is JobOutcome.Finished)
        assertEquals(emptyList<ConvertTrial.Stop>(), straight.stops)
        assertTrue(straight.checkpoints >= 5 && straight.forces > straight.checkpoints)

        val f = tmp.newFile()
        opened = 0
        val r = trial(f, listOf(pause(0.55), crash(0.9), crash(0.3)))   // any order in the plan
        assertEquals(4, opened)
        assertEquals(listOf(Interruption.Kind.CRASH, Interruption.Kind.PAUSE, Interruption.Kind.CRASH), r.stops.map { it.kind })
        val (first, second, third) = r.stops
        // A crash loses what came after the last 5 s checkpoint; a pause loses nothing.
        assertEquals(125L, first.resumedFrom)
        assertTrue(first.atFrame > first.resumedFrom)
        assertEquals(second.atFrame, second.resumedFrom)
        assertTrue(third.atFrame > third.resumedFrom)
        assertArrayEquals(whole.readBytes(), f.readBytes())
    }

    @Test fun crashBeforeTheFirstCheckpointStartsOver() {
        val whole = tmp.newFile()
        trial(whole, emptyList())
        val f = tmp.newFile()
        val r = trial(f, listOf(crash(0.1)))
        assertEquals(0L, r.stops.single().resumedFrom)
        assertArrayEquals(whole.readBytes(), f.readBytes())
    }

    @Test fun aStopFromOutsideEndsTheTrial() {
        var asked = 0
        val r = trial(tmp.newFile(), listOf(crash(0.9))) { if (asked++ > 50) StopReason.CANCEL else null }
        assertEquals(StopReason.CANCEL, (r.outcome as JobOutcome.Stopped).reason)
        assertTrue(r.stops.isEmpty())
    }

    @Test fun verifyFindsWhatIsWrong() {
        val f = tmp.newFile()
        val done = trial(f, emptyList()).outcome as JobOutcome.Finished
        fun problem(file: File, frames: Long = done.result.videoFrames) =
            withIo(file) { AmvVerify.problem(it, params, frames, done.result.durationMicros) }
        assertNull(problem(f))
        assertNotNull(problem(f, done.result.videoFrames + 1))

        val cut = tmp.newFile().apply { writeBytes(f.readBytes().copyOf(f.length().toInt() - 100)) }
        assertTrue(problem(cut)!!.contains("no trailer"))
        assertNotNull(problem(tmp.newFile().apply { writeBytes(ByteArray(500)) }))
        assertNotNull(problem(tmp.newFile()))
    }

    @Test fun compareTellsVideoFromAudio() {
        val f = tmp.newFile()
        trial(f, emptyList())
        val same = withIo(f) { a -> withIo(f) { b -> AmvVerify.compare(a, b) } }
        assertTrue(same.equivalent)
        assertEquals(0L, same.audioDiffering)

        fun altered(stream: Int, index: Int): AmvVerify.Comparison {
            val g = tmp.newFile().apply { writeBytes(f.readBytes()) }
            val at = withIo(g) { io -> app.softfog.amvc.engine.amv.AmvReader(io).chunks().filter { it.stream == stream }.elementAt(index).dataOffset }
            RandomAccessFile(g, "rw").use { it.seek(at + 20); val old = it.read(); it.seek(at + 20); it.write(old xor 1) }
            return withIo(f) { a -> withIo(g) { b -> AmvVerify.compare(a, b) } }
        }
        val video = altered(0, 40)
        assertFalse(video.equivalent)
        assertEquals(40L, video.firstVideoDiffering)
        assertEquals(1L, video.videoDiffering)
        // Audio contents may differ after a resume: reported, not a fault.
        val audio = altered(1, 7)
        assertTrue(audio.equivalent)
        assertEquals(1L, audio.audioDiffering)
    }
}
