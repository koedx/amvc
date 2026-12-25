package app.softfog.amvc.engine.bench

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import java.io.File

/** The process's resident memory (/proc/self/status), with its peak reset at the start of a run. */
internal object ProcMemory {
    /** Resets the peak (VmHWM) to the current size; false where the kernel refuses. */
    fun resetPeak(): Boolean = runCatching { File("/proc/self/clear_refs").writeText("5"); true }.getOrDefault(false)

    /** Resident and peak resident size in KiB. */
    fun read(): Pair<Long, Long> {
        var rss = 0L
        var hwm = 0L
        runCatching {
            File("/proc/self/status").forEachLine { line ->
                if (line.startsWith("VmRSS:")) rss = line.filter(Char::isDigit).toLong()
                if (line.startsWith("VmHWM:")) hwm = line.filter(Char::isDigit).toLong()
            }
        }
        return rss to hwm
    }
}

/**
 * Shared run measurements: wall and CPU time, memory, thermal state. Where the kernel refuses
 * to reset the peak (a release app may not), a thread samples the resident size instead, so
 * every run has its own peak. [close] ends that thread.
 */
internal class RunMeter(context: Context) : AutoCloseable {
    private val power: PowerManager = context.getSystemService(PowerManager::class.java)
    private val thermalStart = power.currentThermalStatus
    private val peakReset = ProcMemory.resetPeak()
    private val rssStartKb = ProcMemory.read().first
    @Volatile private var sampledPeakKb = rssStartKb
    private val sampler: Thread? = if (peakReset) null else Thread {
        try {
            while (true) {
                sampledPeakKb = maxOf(sampledPeakKb, ProcMemory.read().first)
                Thread.sleep(SAMPLE_MS)
            }
        } catch (_: InterruptedException) { /* the run ended */ }
    }.apply { name = "amvc-memory"; isDaemon = true; start() }

    val setupStart = SystemClock.elapsedRealtime()
    var loopStart = setupStart
        private set
    private var cpuStart = Process.getElapsedCpuTime()

    fun startLoop() {
        loopStart = SystemClock.elapsedRealtime()
        cpuStart = Process.getElapsedCpuTime()
    }

    val elapsed: Long get() = SystemClock.elapsedRealtime() - loopStart

    fun timeUp(limit: Long?): Boolean = limit != null && elapsed >= limit

    /** The report's last lines. The memory at the end is what the run left behind when its decoders are closed first. */
    fun tail(): List<String> {
        val ms = elapsed
        val cpu = Process.getElapsedCpuTime() - cpuStart
        val (rss, hwm) = ProcMemory.read()
        val peak = if (peakReset) hwm else maxOf(sampledPeakKb, rss)
        return listOf(
            "cpu      %.2f cores busy on average".format(if (ms > 0) cpu.toDouble() / ms else 0.0),
            "memory   peak %d MiB resident%s (%d MiB at start, %d MiB at end)".format(
                peak / 1024, if (peakReset) "" else ", sampled every $SAMPLE_MS ms", rssStartKb / 1024, rss / 1024),
            "thermal  ${BenchResult.thermalName(thermalStart)} → ${BenchResult.thermalName(power.currentThermalStatus)}",
        )
    }

    override fun close() {
        sampler?.interrupt()
    }

    private companion object {
        const val SAMPLE_MS = 100L
    }
}

/** Header lines shared by every mode's report. */
internal fun sourceLines(config: BenchConfig): List<String> {
    val s = config.source
    return listOf(
        "device   ${deviceLine()}",
        "source   ${s.displayName}",
        "         ${s.format} · ${BenchResult.formatDuration(s.durationUs)}" +
            (s.sizeBytes?.let { " · %.1f MB".format(it / 1_048_576.0) } ?: ""),
    ) + listOfNotNull(config.video?.let { "video    s${it.index} ${it.summary}" })
}

private fun deviceLine(): String {
    val soc = if (Build.VERSION.SDK_INT >= 31) " · ${Build.SOC_MODEL}" else " · ${Build.HARDWARE}"
    return "${Build.MANUFACTURER} ${Build.MODEL}$soc · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · " +
        "${Build.SUPPORTED_ABIS.firstOrNull()} · ${Runtime.getRuntime().availableProcessors()} cores"
}
