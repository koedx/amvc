package app.softfog.amvc.engine.job

/**
 * Speed and time left of the catch-up after a resume, whose output stands still, so the output's
 * own speed says nothing. Measured from the first picture on: opening the file and filling the
 * decoder's threads come before it and don't repeat.
 */
class CatchUpMeter {
    private var fromMs = -1L
    private var fromUs = 0L
    private var ms = 0L
    private var now = CatchUp(0, 0)

    fun update(nowMs: Long, p: CatchUp) {
        if (p.doneUs > 0 && fromMs < 0) {
            fromMs = nowMs
            fromUs = p.doneUs
        }
        ms = nowMs
        now = p
    }

    /** Source time passed per second of waiting; null until [MIN_MS] have been measured. */
    val speed: Double?
        get() = if (fromMs < 0 || ms - fromMs < MIN_MS || now.doneUs <= fromUs) null else (now.doneUs - fromUs) / 1000.0 / (ms - fromMs)

    val leftMs: Long?
        get() = speed?.let { ((now.totalUs - now.doneUs).coerceAtLeast(0) / 1000.0 / it).toLong() }

    companion object {
        const val MIN_MS = 1500L
    }
}
