package app.softfog.amvc.engine.bench

import app.softfog.amvc.engine.geom.OutputProfile
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * A bench plan (D-061): a list of bench runs over clips in one folder, run one after another
 * with one tap. Written as JSON, format `amvc-bench-plan/1`; see `spec/07-ui.md`, Bench plans.
 */
data class BenchPlan(
    val name: String,
    val note: String?,
    val runs: List<PlanRun>,
) {
    companion object {
        const val FORMAT = "amvc-bench-plan/1"

        /** Parses a plan; throws [PlanException] naming the first problem. */
        fun parse(text: String): BenchPlan {
            val root = try {
                JSONObject(text)
            } catch (e: JSONException) {
                throw PlanException("not valid JSON: ${e.message}")
            }
            val format = root.optString("format", "")
            if (format != FORMAT) throw PlanException("format must be \"$FORMAT\" (found \"$format\")")
            val name = root.optString("name", "").ifBlank { throw PlanException("the plan has no name") }
            val defaults = root.optJSONObject("defaults") ?: JSONObject()
            val runs = root.optJSONArray("runs") ?: throw PlanException("the plan has no runs")
            if (runs.length() == 0) throw PlanException("the plan has no runs")
            val base = Settings.DEFAULT.merge(defaults, "defaults")
            val list = mutableListOf<PlanRun>()
            for (i in 0 until runs.length()) {
                val r = runs.optJSONObject(i) ?: throw PlanException("run ${i + 1} is not an object")
                val where = "run ${i + 1}"
                val clip = r.optString("clip", "").ifBlank { throw PlanException("$where has no clip") }
                val settings = base.merge(r, where)
                val id = r.optString("id", "").ifBlank { "r%02d".format(i + 1) }
                val repeat = r.optInt("repeat", 1)
                if (repeat !in 1..10) throw PlanException("$where: repeat must be 1 to 10")
                val convert = settings.mode == BenchMode.CONVERT
                if (convert && settings.limitMs != null) throw PlanException("$where: convert runs the whole file (limit_s \"whole\")")
                val interrupt = r.optJSONArray("interrupt")?.let { a ->
                    if (!convert) throw PlanException("$where: interrupt needs mode convert")
                    List(a.length()) { k ->
                        Interruption.parse(a.optString(k))
                            ?: throw PlanException("$where: interrupt \"${a.optString(k)}\" must be like \"crash@0.3\" or \"pause@0.5\"")
                    }
                } ?: emptyList()
                val compare = r.optString("compare", "").ifBlank { null }?.also { c ->
                    if (!convert) throw PlanException("$where: compare needs mode convert")
                    if (list.none { it.id == c && it.settings.mode == BenchMode.CONVERT }) {
                        throw PlanException("$where: compare \"$c\" is not an earlier convert run")
                    }
                }
                for (n in 1..repeat) {
                    list += PlanRun(
                        id = if (repeat == 1) id else "$id.$n",
                        clip = clip,
                        settings = settings,
                        expect = r.optString("expect", "").ifBlank { null }?.let { e ->
                            Expectation.entries.firstOrNull { it.key == e }
                                ?: throw PlanException("$where: unknown expect \"$e\" (${Expectation.entries.joinToString { it.key }})")
                        },
                        note = r.optString("note", "").ifBlank { null },
                        interrupt = interrupt,
                        compare = compare,
                        keep = r.optBoolean("keep", true),
                    )
                }
            }
            val ids = list.groupBy { it.id }.filterValues { it.size > 1 }.keys
            if (ids.isNotEmpty()) throw PlanException("run ids used twice: ${ids.joinToString()}")
            return BenchPlan(name, root.optString("note", "").ifBlank { null }, list)
        }
    }
}

class PlanException(message: String) : Exception(message)

/** One run of a plan. [clip] is a glob (`*`, `?`, `[...]`): see [ClipMatcher]. */
data class PlanRun(
    val id: String,
    val clip: String,
    val settings: Settings,
    val expect: Expectation?,
    val note: String?,
    /** Convert runs: planned interruptions, each followed by a resume. */
    val interrupt: List<Interruption> = emptyList(),
    /** Convert runs: id of the earlier run whose output this one must match. */
    val compare: String? = null,
    /** Convert runs: keep the output file after the run. */
    val keep: Boolean = true,
)

/** Something a run should show; the results file says whether it did. */
enum class Expectation(val key: String) {
    /** The hardware decoder fails and software takes over ("fallback" line in the report). */
    FALLBACK("fallback"),

    /** No hand-over to software. */
    NO_FALLBACK("no_fallback"),

    /** A conversion finishes without warnings. */
    CLEAN("clean"),

    /** A conversion finishes with warnings (a damaged source). */
    WARNINGS("warnings"),

    /** The source is refused: no video, or it cannot be opened. */
    REFUSED("refused"),
}

/** How the decoder is chosen for a run. */
sealed interface DecoderPick {
    val key: String

    /** The decoder rule, as the job would decide. */
    data object Rule : DecoderPick { override val key = "rule" }

    /** FFmpeg software decoding. */
    data object Software : DecoderPick { override val key = "ffmpeg" }

    /** The first hardware decoder for the stream's type, even one that may not support the file. */
    data object Hardware : DecoderPick { override val key = "hardware" }

    /** The MediaCodec decoder whose name contains [part] (case ignored). */
    data class Named(val part: String) : DecoderPick { override val key = part }

    companion object {
        fun parse(s: String): DecoderPick = when (s) {
            "rule" -> Rule
            "ffmpeg", "software" -> Software
            "hardware" -> Hardware
            else -> Named(s)
        }
    }
}

/** How the audio track is chosen for Audio only runs. */
sealed interface AudioPick {
    data object Rule : AudioPick
    data class Stream(val index: Int) : AudioPick
}

/** Run settings; the plan's defaults, then each run's own keys on top. */
data class Settings(
    val mode: BenchMode,
    val decoder: DecoderPick,
    val audio: AudioPick,
    val profile: OutputProfile,
    /** Time limit; null runs the whole file. */
    val limitMs: Long?,
    /** Stop a run that gives no progress for this long (a hang). */
    val stallMs: Long,
    /** Before each run, wait up to this long for thermal status "none". */
    val coolWaitMs: Long,
    /** Pause before each run, after the cool-down wait. */
    val pauseMs: Long,
) {
    fun merge(o: JSONObject, where: String): Settings {
        fun str(key: String): String? = if (o.has(key) && !o.isNull(key)) o.get(key).toString() else null
        fun seconds(key: String, min: Double, max: Double): Long? = str(key)?.let { v ->
            val s = v.toDoubleOrNull() ?: throw PlanException("$where: $key must be a number of seconds")
            if (s < min || s > max) throw PlanException("$where: $key must be $min to $max seconds")
            (s * 1000).toLong()
        }
        return Settings(
            mode = str("mode")?.let { m ->
                MODES[m] ?: throw PlanException("$where: unknown mode \"$m\" (${MODES.keys.joinToString()})")
            } ?: mode,
            decoder = str("decoder")?.let { d ->
                if (d.isBlank()) throw PlanException("$where: decoder is empty")
                DecoderPick.parse(d)
            } ?: decoder,
            audio = str("audio")?.let { a ->
                if (a == "rule") AudioPick.Rule
                else AudioPick.Stream(a.toIntOrNull()?.takeIf { it >= 0 }
                    ?: throw PlanException("$where: audio must be \"rule\" or a stream index"))
            } ?: audio,
            profile = str("profile")?.let { p ->
                OutputProfile.ALL.firstOrNull { it.id == p }
                    ?: throw PlanException("$where: unknown profile \"$p\" (${OutputProfile.ALL.joinToString { it.id }})")
            } ?: profile,
            limitMs = when {
                !o.has("limit_s") -> limitMs
                o.isNull("limit_s") || o.optString("limit_s") == "whole" -> null
                else -> seconds("limit_s", 1.0, 36000.0)
            },
            stallMs = seconds("stall_s", 10.0, 3600.0) ?: stallMs,
            coolWaitMs = seconds("cool_wait_s", 0.0, 3600.0) ?: coolWaitMs,
            pauseMs = seconds("pause_s", 0.0, 3600.0) ?: pauseMs,
        )
    }

    val modeKey: String get() = MODES.entries.first { it.value == mode }.key

    companion object {
        val MODES = linkedMapOf(
            "native" to BenchMode.NATIVE,
            "native_encode" to BenchMode.NATIVE_ENCODE,
            "audio" to BenchMode.AUDIO,
            "convert" to BenchMode.CONVERT,
            "gpu" to BenchMode.GPU,
            "cpu_copy" to BenchMode.CPU_COPY,
        )

        val DEFAULT = Settings(
            mode = BenchMode.NATIVE,
            decoder = DecoderPick.Rule,
            audio = AudioPick.Rule,
            profile = OutputProfile.NATIVE,
            limitMs = null,
            stallMs = 120_000L,
            coolWaitMs = 180_000L,
            pauseMs = 0L,
        )
    }
}

/**
 * Finds a run's clip among the files of the clips folder, given as paths relative to it
 * ("D02_h264_720p.mkv", "jellyfin/Test Jellyfin 1080p AVC 20M.mp4"). A pattern with a `/`
 * matches the whole relative path; one without matches the file name in any subfolder.
 * `*` and `?` stop at `/`; `[...]` is a character class (`[!...]` negates).
 */
object ClipMatcher {
    sealed interface Result {
        data class Found(val path: String) : Result
        data object None : Result
        data class Several(val paths: List<String>) : Result
    }

    fun match(pattern: String, paths: Collection<String>): Result {
        val re = globToRegex(pattern)
        val hits = paths.filter { p -> re.matches(if ('/' in pattern) p else p.substringAfterLast('/')) }.sorted()
        return when (hits.size) {
            0 -> Result.None
            1 -> Result.Found(hits[0])
            else -> Result.Several(hits)
        }
    }

    fun globToRegex(glob: String): Regex {
        val sb = StringBuilder()
        var i = 0
        while (i < glob.length) {
            val c = glob[i]
            when (c) {
                '*' -> sb.append("[^/]*")
                '?' -> sb.append("[^/]")
                '[' -> {
                    val end = glob.indexOf(']', i + 2)
                    if (end < 0) sb.append("\\[") else {
                        var body = glob.substring(i + 1, end)
                        val neg = body.startsWith("!")
                        if (neg) body = body.substring(1)
                        sb.append('[').append(if (neg) "^" else "").append(body.replace("\\", "\\\\")).append(']')
                        i = end
                    }
                }
                else -> sb.append(Regex.escape(c.toString()))
            }
            i++
        }
        return Regex(sb.toString())
    }
}

/**
 * The results file (`amvc-bench-results/1`), rewritten after every run so a crash keeps what
 * was done. Reports are kept whole, line by line; `summary` has one line per run.
 */
class PlanResults(
    private val planName: String,
    private val app: String,
    private val device: String,
    private val startedUtc: String,
) {
    data class Entry(
        val run: PlanRun,
        /** ok, skipped, error, hung. */
        val status: String,
        val file: String?,
        val reason: String?,
        val startedUtc: String,
        val waitedCoolMs: Long,
        val report: List<String>,
    ) {
        /** Whether the run showed what the plan expected; null when it expected nothing. */
        val expectMet: Boolean?
            get() = run.expect?.let { e ->
                // Refused before running: a file was found, and there is no report.
                if (e == Expectation.REFUSED) return status != "ok" && file != null && report.isEmpty()
                if (status != "ok") return false
                val fellBack = report.any { it.startsWith("fallback ") }
                when (e) {
                    Expectation.FALLBACK -> fellBack
                    Expectation.NO_FALLBACK -> !fellBack
                    Expectation.CLEAN -> "ended    done" in report
                    Expectation.WARNINGS -> "ended    done with warnings" in report
                    Expectation.REFUSED -> false
                }
            }

        fun summary(): String {
            fun field(prefix: String) = report.firstOrNull { it.startsWith(prefix) }?.removePrefix(prefix)?.trim()
            val parts = mutableListOf(run.id, file ?: run.clip, run.settings.modeKey)
            if (status != "ok") parts += "$status: ${reason ?: "-"}"
            if (status == "ok" || run.settings.mode == BenchMode.CONVERT) {
                field("decoder ")?.let { parts += it }
                field("fallback ")?.let { parts += "fallback: $it" }
                field("ended ")?.let { parts += "ended $it" }
                field("output ")?.let { parts += it }
                field("level ")?.let { parts += it }
                field("stops ")?.let { parts += it }
                field("compare ")?.let { parts += it }
                field("memory ")?.let { parts += it }
            }
            expectMet?.let { parts += "expect ${run.expect!!.key}: ${if (it) "met" else "NOT MET"}" }
            return parts.joinToString(" · ")
        }
    }

    val entries = mutableListOf<Entry>()

    fun toJson(status: String, finishedUtc: String?, planTotal: Int): String {
        val root = JSONObject()
        root.put("format", "amvc-bench-results/1")
        root.put("plan", planName)
        root.put("app", app)
        root.put("device", device)
        root.put("started_utc", startedUtc)
        root.put("finished_utc", finishedUtc ?: JSONObject.NULL)
        root.put("status", status)
        root.put("runs_done", entries.size)
        root.put("runs_total", planTotal)
        root.put("summary", JSONArray(entries.map { it.summary() }))
        root.put("runs", JSONArray(entries.map { e ->
            JSONObject().apply {
                put("id", e.run.id)
                put("clip", e.run.clip)
                put("file", e.file ?: JSONObject.NULL)
                put("mode", e.run.settings.modeKey)
                put("decoder", e.run.settings.decoder.key)
                put("profile", e.run.settings.profile.id)
                put("limit_s", e.run.settings.limitMs?.let { it / 1000.0 } ?: JSONObject.NULL)
                put("status", e.status)
                put("reason", e.reason ?: JSONObject.NULL)
                put("started_utc", e.startedUtc)
                put("waited_cool_s", e.waitedCoolMs / 1000)
                e.run.expect?.let { put("expect", it.key); put("expect_met", e.expectMet) }
                e.run.note?.let { put("note", it) }
                if (e.run.interrupt.isNotEmpty()) put("interrupt", JSONArray(e.run.interrupt.map { it.toString() }))
                e.run.compare?.let { put("compare", it) }
                put("report", JSONArray(e.report))
            }
        }))
        return root.toString(1)
    }
}
