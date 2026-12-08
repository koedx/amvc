package app.softfog.amvc.engine.job

import app.softfog.amvc.engine.geom.OutputProfile
import app.softfog.amvc.engine.media.ProbedStream
import app.softfog.amvc.engine.media.SourceInfo
import app.softfog.amvc.engine.storage.ChannelIo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile

class PreflightTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val profile = OutputProfile.NATIVE
    private fun video(vararg kv: Pair<String, String>) = ProbedStream(0, mapOf("type" to "video", "codec" to "h264", "chroma" to "420") + kv)
    private fun audio(i: Int, lang: String?, vararg kv: Pair<String, String>) =
        ProbedStream(i, mapOf("type" to "audio", "codec" to "aac") + (lang?.let { mapOf("language" to it) } ?: emptyMap()) + kv)
    private fun source(vararg s: ProbedStream, durationUs: Long = 3_600_000_000) =
        SourceInfo("ep01.mkv", 1L shl 30, "matroska", durationUs, null, s.toList())

    @Test
    fun oneHourNeedsAboutWhatTheSizeModelSays() {
        val r = Preflight.check(source(video(), audio(1, "eng")), profile, "eng", false, 10L shl 30)
        // 90000 frames x (4400 + 449 + 16) bytes: 438 MB, inside the size model's 310-440 MB per hour.
        assertEquals(316L + 90_000L * 4_865 + 16, r.storage.outputBytes)
        assertTrue(r.canStart)
        assertNull(r.blocker)
        assertFalse(r.storage.stateUpFront)
    }

    @Test
    fun notEnoughSpaceSaysHowMuchIsMissing() {
        val r = Preflight.check(source(video(), audio(1, "eng")), profile, "eng", false, 100L shl 20)
        assertFalse(r.canStart)
        assertEquals(r.storage.neededBytes - (100L shl 20), r.storage.missingBytes)
        // 10% of 438 MB is under the 64 MiB floor.
        assertEquals(64L shl 20, r.storage.marginBytes)
    }

    @Test
    fun blockers() {
        assertEquals("audio-only file: not converted", Preflight.check(source(audio(0, "eng")), profile, "eng", false, 1L shl 40).blocker)
        val rgb = Preflight.check(source(video("chroma" to "rgb")), profile, "eng", false, 1L shl 40)
        assertEquals("RGB and palette video is not converted", rgb.blocker)
    }

    @Test
    fun questionsAndNotes() {
        val r = Preflight.check(source(video(), audio(1, "jpn"), audio(2, "fra")), profile, "eng", true, 1L shl 40)
        assertTrue(r.audioNeedsAnswer)
        assertTrue(r.outputExists)
        val silent = Preflight.check(source(video()), profile, "eng", false, 1L shl 40)
        assertTrue(silent.notes.single().startsWith("no audio track"))
    }

    @Test
    fun fingerprintSeesChangesAtEitherEnd() {
        val f = tmp.newFile()
        f.writeBytes(ByteArray(300_000) { (it * 31).toByte() })
        fun fp() = RandomAccessFile(f, "r").use { SourceFingerprint.of(f.length(), 1, ChannelIo(it.channel)) }
        val a = fp()
        assertEquals(a, fp())
        val bytes = f.readBytes().also { it[299_999] = (it[299_999] + 1).toByte() }
        f.writeBytes(bytes)
        assertNotEquals(a.tailSha256, fp().tailSha256)
        assertEquals(a.headSha256, fp().headSha256)
        val small = tmp.newFile().apply { writeBytes(ByteArray(10) { it.toByte() }) }
        val s = RandomAccessFile(small, "r").use { SourceFingerprint.of(10, 1, ChannelIo(it.channel)) }
        assertEquals(s.headSha256, s.tailSha256)
    }
}
