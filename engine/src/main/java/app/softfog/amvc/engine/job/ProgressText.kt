package app.softfog.amvc.engine.job

/**
 * The progress lines of the notification and the Convert card. Plain functions, so the JVM tests
 * run every one of them: a mistake in a format string only shows when the line is made.
 */
object ProgressText {
    /** "software (FFmpeg)" or "hardware (<decoder>)". */
    fun decoder(p: JobProgress): String = p.hardwareDecoder?.let { "hardware ($it)" } ?: "software (FFmpeg)"

    fun percent(p: JobProgress): Long =
        if (p.totalFrames > 0) (p.outputFrames * 100 / p.totalFrames).coerceIn(0, 100) else 0

    /** The notification: "42% · 3.7 fps · software (FFmpeg)". */
    fun notification(p: JobProgress, fps: Double): String =
        catchUp(p) ?: "%d%% · %.1f fps · %s".format(percent(p), fps, decoder(p))

    /** After a resume: "Catching up 42% · continues at 67%"; null once the output continues. */
    fun catchUp(p: JobProgress): String? =
        p.catchUp?.let { "Catching up %d%% · continues at %d%%".format((it.fraction * 100).toLong(), percent(p)) }

    /** The same for the card, which shows the position elsewhere: "Catching up 42% · about 0:35 left". */
    fun catchUpLeft(p: JobProgress, left: String?): String? =
        p.catchUp?.let { "Catching up %d%% · %s".format((it.fraction * 100).toLong(), left?.let { t -> "about $t left" } ?: "estimating…") }

    fun frames(p: JobProgress): String = "%d%% · %d of %d frames".format(percent(p), p.outputFrames, p.totalFrames)

    /** [sourceFps]: output frames per second of media. */
    fun speed(fps: Double, sourceFps: Double): String =
        "%.1f fps · %.2f× real time".format(fps, if (sourceFps > 0) fps / sourceFps else 0.0)

    fun size(p: JobProgress): String =
        "%.1f MB of about %.1f MB · %s".format(p.bytesWritten / 1e6, p.projectedBytes / 1e6, decoder(p))
}
