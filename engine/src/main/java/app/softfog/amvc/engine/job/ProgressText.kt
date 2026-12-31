package app.softfog.amvc.engine.job

/**
 * What a conversion's notification says. Android cuts each line at the screen's edge and shows only
 * the title and one line until it is expanded, so the title has what matters most and [details]
 * (expanded only, one line each) nothing that must be seen.
 */
data class NoteText(val title: String, val details: List<String> = emptyList())

/**
 * The progress lines of the notification and the Convert card. Plain functions, so the JVM tests
 * run every one of them: a mistake in a format string only shows when the line is made.
 */
object ProgressText {
    /** "software (FFmpeg)" or "hardware (<decoder>)". */
    fun decoder(p: JobProgress): String = p.hardwareDecoder?.let { "hardware ($it)" } ?: "software (FFmpeg)"

    fun percent(p: JobProgress): Long =
        if (p.totalFrames > 0) (p.outputFrames * 100 / p.totalFrames).coerceIn(0, 100) else 0

    /** "42% · 2:10 left", after a resume "Catching up 42% · 0:35 left"; [left] is null while it can't be told. */
    fun note(p: JobProgress, fps: Double, left: String?): NoteText {
        val speed = if (fps > 0) "%.1f fps · %s".format(fps, decoder(p)) else decoder(p)
        val time = left?.let { " · $it left" }.orEmpty()
        val back = p.catchUp ?: return NoteText("%d%%".format(percent(p)) + time, listOf(speed))
        return NoteText("Catching up %d%%".format((back.fraction * 100).toLong()) + time, listOf("Conversion goes on at %d%%".format(percent(p)), speed))
    }

    /** After a resume, for the card: "Catching up 42% · about 0:35 left"; null once the output continues. */
    fun catchUpLeft(p: JobProgress, left: String?): String? =
        p.catchUp?.let { "Catching up %d%% · %s".format((it.fraction * 100).toLong(), left?.let { t -> "about $t left" } ?: "estimating…") }

    fun frames(p: JobProgress): String = "%d%% · %d of %d frames".format(percent(p), p.outputFrames, p.totalFrames)

    /** [sourceFps]: output frames per second of media. */
    fun speed(fps: Double, sourceFps: Double): String =
        "%.1f fps · %.2f× real time".format(fps, if (sourceFps > 0) fps / sourceFps else 0.0)

    fun size(p: JobProgress): String =
        "%.1f MB of about %.1f MB · %s".format(p.bytesWritten / 1e6, p.projectedBytes / 1e6, decoder(p))
}
