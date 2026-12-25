package app.softfog.amvc.engine.bench

import app.softfog.amvc.engine.geom.OutputProfile
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class BenchPlanTest {

    private fun plan(runs: String, defaults: String = "{}") =
        """{"format":"amvc-bench-plan/1","name":"t","defaults":$defaults,"runs":$runs}"""

    private fun assertFails(text: String, contains: String) {
        try {
            BenchPlan.parse(text)
            fail("expected PlanException containing \"$contains\"")
        } catch (e: PlanException) {
            assertTrue("\"${e.message}\" should contain \"$contains\"", e.message!!.contains(contains))
        }
    }

    @Test fun defaultsThenRunKeys() {
        val p = BenchPlan.parse(plan(
            """[{"clip":"D02_*"},{"id":"x","clip":"D04_*","decoder":"hardware","limit_s":30,"expect":"fallback"}]""",
            """{"mode":"native_encode","limit_s":"whole","stall_s":60}""",
        ))
        assertEquals(2, p.runs.size)
        val a = p.runs[0]
        assertEquals("r01", a.id)
        assertEquals(BenchMode.NATIVE_ENCODE, a.settings.mode)
        assertEquals(DecoderPick.Rule, a.settings.decoder)
        assertNull(a.settings.limitMs)
        assertEquals(60_000L, a.settings.stallMs)
        assertEquals(OutputProfile.NATIVE, a.settings.profile)
        val b = p.runs[1]
        assertEquals("x", b.id)
        assertEquals(DecoderPick.Hardware, b.settings.decoder)
        assertEquals(30_000L, b.settings.limitMs)
        assertEquals(Expectation.FALLBACK, b.expect)
    }

    @Test fun repeatNumbersIds() {
        val p = BenchPlan.parse(plan("""[{"id":"a","clip":"x","repeat":3}]"""))
        assertEquals(listOf("a.1", "a.2", "a.3"), p.runs.map { it.id })
    }

    @Test fun decoderAndAudioPicks() {
        val p = BenchPlan.parse(plan("""[{"clip":"x","decoder":"ffmpeg","audio":2},{"clip":"y","decoder":"c2.mtk","audio":"rule"}]"""))
        assertEquals(DecoderPick.Software, p.runs[0].settings.decoder)
        assertEquals(AudioPick.Stream(2), p.runs[0].settings.audio)
        assertEquals(DecoderPick.Named("c2.mtk"), p.runs[1].settings.decoder)
        assertEquals(AudioPick.Rule, p.runs[1].settings.audio)
    }

    @Test fun rejectsBadPlans() {
        assertFails("not json", "not valid JSON")
        assertFails("""{"format":"x","name":"t","runs":[{"clip":"a"}]}""", "format must be")
        assertFails(plan("[]"), "no runs")
        assertFails(plan("""[{"mode":"native"}]"""), "run 1 has no clip")
        assertFails(plan("""[{"clip":"a","mode":"fast"}]"""), "unknown mode")
        assertFails(plan("""[{"clip":"a","profile":"huge"}]"""), "unknown profile")
        assertFails(plan("""[{"clip":"a","limit_s":0}]"""), "limit_s must be")
        assertFails(plan("""[{"clip":"a","audio":-1}]"""), "audio must be")
        assertFails(plan("""[{"clip":"a","expect":"magic"}]"""), "unknown expect")
        assertFails(plan("""[{"id":"a","clip":"a"},{"id":"a","clip":"b"}]"""), "used twice")
        assertFails(plan("""[{"clip":"a","repeat":11}]"""), "repeat must be")
    }

    private val files = listOf(
        "D02_h264_720p.mkv",
        "D04_h264_hi10p_1080p.mkv",
        "amvc-testclips-edge/E21_audio_truehd_5.1.mkv",
        "amvc-testclips-edge/E22_audio_flac_7.1_96k.mkv",
        "jellyfin/Test Jellyfin 1080p AVC 20M.mp4",
        "jellyfin/Test Jellyfin 4K AVC 40M.mp4",
    )

    @Test fun clipMatching() {
        assertEquals(ClipMatcher.Result.Found("D02_h264_720p.mkv"), ClipMatcher.match("D02_*", files))
        assertEquals(ClipMatcher.Result.Found("amvc-testclips-edge/E21_audio_truehd_5.1.mkv"), ClipMatcher.match("E21_*", files))
        assertEquals(ClipMatcher.Result.Found("jellyfin/Test Jellyfin 4K AVC 40M.mp4"),
            ClipMatcher.match("jellyfin/*4K AVC*", files))
        assertEquals(ClipMatcher.Result.None, ClipMatcher.match("D99_*", files))
        assertEquals(ClipMatcher.Result.None, ClipMatcher.match("*/D02_*", files))   // no subfolder there
        assertTrue(ClipMatcher.match("E2[12]_*", files) is ClipMatcher.Result.Several)
        assertEquals(ClipMatcher.Result.Found("amvc-testclips-edge/E22_audio_flac_7.1_96k.mkv"),
            ClipMatcher.match("E2[!1]_*", files))
        assertTrue(ClipMatcher.match("*.mkv", files) is ClipMatcher.Result.Several)
        // Regex metacharacters in names are literal.
        assertEquals(ClipMatcher.Result.Found("amvc-testclips-edge/E21_audio_truehd_5.1.mkv"),
            ClipMatcher.match("E21_audio_truehd_5.1.mkv", files))
        assertEquals(ClipMatcher.Result.None, ClipMatcher.match("E21_audio_truehd_5x1.mkv", files))
    }

    @Test fun resultsJsonAndSummary() {
        val p = BenchPlan.parse(plan("""[{"id":"f","clip":"D04_*","decoder":"hardware","expect":"fallback"},{"id":"s","clip":"D99_*"}]"""))
        val r = PlanResults("t", "0.0.8 (2026-12-03)", "dev", "2026-12-03T10:00:00Z")
        r.entries += PlanResults.Entry(p.runs[0], "ok", "D04_h264_hi10p_1080p.mkv", null, "2026-12-03T10:00:01Z", 0,
            listOf("decoder  FFmpeg software · 4 threads", "fallback no frame in 5 s", "ended    end of file",
                "output   750 frames · 20.1 fps · 0.80x realtime", "memory   peak 180 MiB resident (90 MiB at start)"))
        r.entries += PlanResults.Entry(p.runs[1], "skipped", null, "no file matches", "2026-12-03T10:01:00Z", 0, emptyList())
        assertEquals(true, r.entries[0].expectMet)
        val json = JSONObject(r.toJson("done", "2026-12-03T10:02:00Z", 2))
        assertEquals("amvc-bench-results/1", json.getString("format"))
        assertEquals(2, json.getInt("runs_done"))
        val summary = json.getJSONArray("summary")
        assertTrue(summary.getString(0).contains("fallback: no frame in 5 s"))
        assertTrue(summary.getString(0).contains("expect fallback: met"))
        assertTrue(summary.getString(1).contains("skipped: no file matches"))
        assertTrue(json.getJSONArray("runs").getJSONObject(1).isNull("file"))
    }

    @Test fun convertRuns() {
        val p = BenchPlan.parse(plan(
            """[{"id":"a","clip":"x"},{"id":"b","clip":"x","interrupt":["crash@0.3","pause@0.5"],"compare":"a","keep":false,"expect":"clean"}]""",
            """{"mode":"convert"}"""))
        assertTrue(p.runs[0].keep && p.runs[0].interrupt.isEmpty())
        assertEquals(listOf("crash@0.3", "pause@0.5"), p.runs[1].interrupt.map { it.toString() })
        assertEquals("a", p.runs[1].compare)
        assertFalse(p.runs[1].keep)

        assertFails(plan("""[{"clip":"x","interrupt":["crash@0.3"]}]"""), "interrupt needs mode convert")
        assertFails(plan("""[{"clip":"x","mode":"convert","interrupt":["crash@1.5"]}]"""), "must be like")
        assertFails(plan("""[{"clip":"x","mode":"convert","limit_s":30}]"""), "whole file")
        assertFails(plan("""[{"id":"b","clip":"x","mode":"convert","compare":"b"}]"""), "not an earlier convert run")
        assertFails(plan("""[{"id":"a","clip":"x"},{"clip":"x","mode":"convert","compare":"a"}]"""), "not an earlier convert run")
    }

    @Test fun convertExpectations() {
        fun met(expect: String, status: String, file: String?, vararg report: String): Boolean? {
            val run = BenchPlan.parse(plan("""[{"clip":"x","mode":"convert","expect":"$expect"}]""")).runs[0]
            return PlanResults.Entry(run, status, file, null, "", 0, report.toList()).expectMet
        }
        assertEquals(true, met("clean", "ok", "x", "ended    done"))
        assertEquals(false, met("clean", "ok", "x", "ended    done with warnings"))
        assertEquals(false, met("clean", "error", "x", "ended    done"))   // finished, but the file check failed
        assertEquals(true, met("warnings", "ok", "x", "ended    done with warnings"))
        assertEquals(true, met("refused", "skipped", "x"))
        assertEquals(false, met("refused", "skipped", null))               // the clip is missing
        assertEquals(false, met("refused", "ok", "x", "ended    done"))
    }

    @Test fun builtInPlansParse() {
        // The plans shipped in the APK must always parse (app/src/main/assets/bench-plans).
        val dir = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "app/src/main/assets/bench-plans") }.firstOrNull { it.isDirectory }
            ?: error("bench-plans folder not found")
        val plans = dir.listFiles { f -> f.name.endsWith(".json") }!!
        assertTrue(plans.isNotEmpty())
        plans.forEach { f ->
            val p = BenchPlan.parse(f.readText())
            assertFalse("${f.name}: no runs", p.runs.isEmpty())
        }
    }
}
