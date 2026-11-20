package io.github.koedx.amvc.engine.bench

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import io.github.koedx.amvc.engine.geom.FrameDecimator
import io.github.koedx.amvc.engine.geom.Geometry
import io.github.koedx.amvc.engine.geom.OutputProfile
import io.github.koedx.amvc.engine.gl.DownscaleRenderer
import io.github.koedx.amvc.engine.gl.EglCore
import io.github.koedx.amvc.engine.media.MediaProbe
import io.github.koedx.amvc.engine.media.VideoTrackInfo
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class BenchMode(val label: String) {
    /** Decode to a GPU surface, downscale on the GPU, read back only the small frame. The planned fast path. */
    GPU("GPU path"),

    /** Decode into CPU memory and copy every full frame, as ffmpeg's MediaCodec decoder does. */
    CPU_COPY("CPU copy"),
}

data class BenchConfig(
    val uri: Uri,
    val track: VideoTrackInfo,
    val decoderName: String,
    val decoderIsHardware: Boolean,
    val mode: BenchMode,
    val profile: OutputProfile,
    /** Wall-clock limit; null runs the whole file. */
    val timeLimitMs: Long?,
)

data class BenchProgress(
    val framesDecoded: Long,
    val framesOutput: Long,
    val elapsedMs: Long,
    val positionUs: Long,
    val durationUs: Long,
    val timeLimitMs: Long?,
) {
    val decodeFps: Double get() = perSecond(framesDecoded)
    val outputFps: Double get() = perSecond(framesOutput)

    /** Progress toward whichever ends first: the time limit or the end of the file. */
    val fraction: Float
        get() {
            val byTime = timeLimitMs?.let { elapsedMs.toFloat() / it } ?: 0f
            val byPosition = if (durationUs > 0) positionUs.toFloat() / durationUs else 0f
            return maxOf(byTime, byPosition).coerceIn(0f, 1f)
        }

    private fun perSecond(n: Long) = if (elapsedMs > 0) n * 1000.0 / elapsedMs else 0.0
}

data class BenchResult(
    val config: BenchConfig,
    val endedBy: String,
    val error: String?,
    val setupMs: Long,
    val elapsedMs: Long,
    val cpuMs: Long,
    val framesDecoded: Long,
    val framesRendered: Long,
    val framesOutput: Long,
    val mediaStartUs: Long,
    val mediaEndUs: Long,
    val taps: Int,
    val placementText: String,
    val thermalStart: Int,
    val thermalEnd: Int,
) {
    fun report(appVersion: String, revisionDate: String): String = buildString {
        val t = config.track
        val secs = elapsedMs / 1000.0
        val mediaSecs = (mediaEndUs - mediaStartUs).coerceAtLeast(0) / 1_000_000.0
        fun fps(n: Long) = if (elapsedMs > 0) "%.1f".format(n * 1000.0 / elapsedMs) else "-"
        appendLine("amvc decode benchmark · $appVersion · $revisionDate")
        appendLine("device   ${deviceLine()}")
        appendLine("source   ${t.displayName}")
        appendLine("         ${t.codecLabel} ${t.width}x${t.height}" +
            (if (t.rotationDegrees != 0) " rot ${t.rotationDegrees}" else "") +
            (t.frameRate?.let { " · %.3f fps".format(it) } ?: "") +
            " · ${formatDuration(t.durationUs)}" +
            (t.bitrate?.let { " · ${it / 1000} kb/s" } ?: "") +
            (if (t.isHdr) " · HDR" else ""))
        appendLine("decoder  ${config.decoderName} (${if (config.decoderIsHardware) "hardware" else "software"})")
        appendLine("mode     ${config.mode.label} → ${config.profile.label} @ ${config.profile.fps.toInt()} fps")
        if (config.mode == BenchMode.GPU) appendLine("         $placementText · taps ${taps}x$taps")
        appendLine("ended    $endedBy" + (error?.let { ": $it" } ?: ""))
        appendLine("time     %.1f s wall (setup %d ms) · media %.1f s (%s → %s)".format(
            secs, setupMs, mediaSecs, formatDuration(mediaStartUs), formatDuration(mediaEndUs)))
        appendLine("decoded  $framesDecoded frames · ${fps(framesDecoded)} fps")
        appendLine("rendered $framesRendered frames · ${fps(framesRendered)} fps")
        appendLine("output   $framesOutput frames · ${fps(framesOutput)} fps · %.2fx realtime".format(
            if (secs > 0) mediaSecs / secs else 0.0))
        appendLine("cpu      %.2f cores busy on average".format(if (elapsedMs > 0) cpuMs.toDouble() / elapsedMs else 0.0))
        append("thermal  ${thermalName(thermalStart)} → ${thermalName(thermalEnd)}")
    }

    private fun deviceLine(): String {
        val soc = if (Build.VERSION.SDK_INT >= 31) " · ${Build.SOC_MODEL}" else " · ${Build.HARDWARE}"
        return "${Build.MANUFACTURER} ${Build.MODEL}$soc · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · " +
            "${Build.SUPPORTED_ABIS.firstOrNull()} · ${Runtime.getRuntime().availableProcessors()} cores"
    }

    companion object {
        fun formatDuration(us: Long): String {
            val s = us / 1_000_000
            return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
        }

        fun thermalName(status: Int): String = when (status) {
            PowerManager.THERMAL_STATUS_NONE -> "none"
            PowerManager.THERMAL_STATUS_LIGHT -> "light"
            PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
            PowerManager.THERMAL_STATUS_SEVERE -> "severe"
            PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
            else -> "unknown"
        }
    }
}

/**
 * Measures how fast a source can be decoded and reduced to the AMV frame size on this device.
 * It does not encode: the AMV encoder's own speed is measured separately (tools/bench/baseline.fish).
 */
class DecodeBench(private val context: Context) {

    private val stopRequested = AtomicBoolean(false)

    /** Ends the current run at the next frame; the partial result is still returned. */
    fun requestStop() = stopRequested.set(true)

    suspend fun run(config: BenchConfig, onProgress: (BenchProgress) -> Unit): BenchResult {
        stopRequested.set(false)
        // GL contexts are bound to one thread, so the whole run lives on a dedicated thread.
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "amvc-bench").apply { priority = Thread.MAX_PRIORITY } }
        try {
            return withContext(executor.asCoroutineDispatcher()) { runBlocking(config, onProgress) }
        } finally {
            executor.shutdown()
        }
    }

    private fun runBlocking(config: BenchConfig, onProgress: (BenchProgress) -> Unit): BenchResult {
        val track = config.track
        val gpu = config.mode == BenchMode.GPU
        val placement = Geometry.place(config.profile, track.displayWidth, track.displayHeight)
        val taps = Geometry.tapsPerAxis(track.displayWidth, track.displayHeight, placement)
        val placementText = "picture ${placement.destWidth}x${placement.destHeight} at ${placement.destX},${placement.destY}" +
            if (placement.cropLeft > 0) " · sides trimmed %.0f%%".format(placement.cropLeft * 200) else ""
        val power = context.getSystemService(PowerManager::class.java)
        val thermalStart = power.currentThermalStatus

        var egl: EglCore? = null
        var renderer: DownscaleRenderer? = null
        var surfaceTexture: SurfaceTexture? = null
        var surface: Surface? = null
        var callbackThread: HandlerThread? = null
        var codec: MediaCodec? = null
        val extractor = MediaProbe.openExtractor(context, config.uri)

        var endedBy = "end of file"
        var error: String? = null
        var decoded = 0L
        var rendered = 0L
        var firstPts = -1L
        var lastPts = 0L
        val decimator = FrameDecimator(config.profile.fpsNum, config.profile.fpsDen)
        val setupStart = SystemClock.elapsedRealtime()
        var loopStart = setupStart
        var cpuStart = Process.getElapsedCpuTime()

        try {
            extractor.selectTrack(track.trackIndex)
            val format = extractor.getTrackFormat(track.trackIndex)
            val signal = FrameSignal()
            if (gpu) {
                egl = EglCore()
                renderer = DownscaleRenderer(config.profile, placement, taps)
                callbackThread = HandlerThread("amvc-frames").apply { start() }
                surfaceTexture = SurfaceTexture(renderer.oesTexture).apply {
                    setOnFrameAvailableListener({ signal.signal() }, Handler(callbackThread.looper))
                }
                surface = Surface(surfaceTexture)
            } else {
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            }

            codec = MediaCodec.createByCodecName(config.decoderName).apply {
                configure(format, surface, null, 0)
                start()
            }

            val info = MediaCodec.BufferInfo()
            val texMatrix = FloatArray(16)
            var scratch = ByteBuffer.allocateDirect(1)
            var inputDone = false
            var lastProgress = 0L
            loopStart = SystemClock.elapsedRealtime()
            cpuStart = Process.getElapsedCpuTime()

            while (true) {
                val now = SystemClock.elapsedRealtime()
                if (stopRequested.get()) { endedBy = "stopped"; break }
                if (config.timeLimitMs != null && now - loopStart >= config.timeLimitMs) { endedBy = "time limit"; break }

                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIndex >= 0) {
                        val buf = codec.getInputBuffer(inIndex)!!
                        val n = extractor.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outIndex >= 0) {
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    if (info.size != 0) {
                        decoded++
                        if (firstPts < 0) firstPts = info.presentationTimeUs
                        lastPts = info.presentationTimeUs
                        val decision = decimator.accept(info.presentationTimeUs)
                        if (gpu) {
                            // Frames that will be dropped are released without rendering: no GPU work at all.
                            codec.releaseOutputBuffer(outIndex, decision.emit)
                            if (decision.emit) {
                                signal.await(FRAME_TIMEOUT_MS)
                                surfaceTexture!!.updateTexImage()
                                surfaceTexture.getTransformMatrix(texMatrix)
                                renderer!!.draw(texMatrix)
                                renderer.readBack()
                                rendered++
                            }
                        } else {
                            scratch = copyFrame(codec, outIndex, info, scratch)
                            codec.releaseOutputBuffer(outIndex, false)
                            if (decision.emit) rendered++
                        }
                    } else {
                        codec.releaseOutputBuffer(outIndex, false)
                    }
                    if (eos) { endedBy = "end of file"; break }
                }

                if (now - lastProgress >= PROGRESS_INTERVAL_MS) {
                    lastProgress = now
                    onProgress(BenchProgress(decoded, decimator.outputFrames, now - loopStart,
                        if (firstPts >= 0) lastPts - firstPts else 0, track.durationUs, config.timeLimitMs))
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "benchmark failed", e)
            endedBy = "error"
            error = e.message ?: e.javaClass.simpleName
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
            runCatching { surface?.release() }
            runCatching { surfaceTexture?.release() }
            runCatching { renderer?.release() }
            runCatching { egl?.release() }
            callbackThread?.quitSafely()
        }

        val elapsed = SystemClock.elapsedRealtime() - loopStart
        val result = BenchResult(
            config = config,
            endedBy = endedBy,
            error = error,
            setupMs = loopStart - setupStart,
            elapsedMs = elapsed,
            cpuMs = Process.getElapsedCpuTime() - cpuStart,
            framesDecoded = decoded,
            framesRendered = rendered,
            framesOutput = decimator.outputFrames,
            mediaStartUs = if (firstPts >= 0) firstPts else 0,
            mediaEndUs = if (firstPts >= 0) lastPts else 0,
            taps = taps,
            placementText = placementText,
            thermalStart = thermalStart,
            thermalEnd = power.currentThermalStatus,
        )
        Log.i(TAG, result.report("-", "-"))
        return result
    }

    /** Copies every plane of a decoded frame, like ffmpeg does before scaling it in software. */
    private fun copyFrame(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo, scratch: ByteBuffer): ByteBuffer {
        var out = scratch
        val image = runCatching { codec.getOutputImage(index) }.getOrNull()
        if (image != null) {
            image.use {
                for (plane in it.planes) {
                    val src = plane.buffer
                    if (out.capacity() < src.remaining()) out = ByteBuffer.allocateDirect(src.remaining())
                    out.clear()
                    out.put(src)
                }
            }
        } else {
            val src = codec.getOutputBuffer(index) ?: return out
            src.position(info.offset)
            src.limit(info.offset + info.size)
            if (out.capacity() < src.remaining()) out = ByteBuffer.allocateDirect(src.remaining())
            out.clear()
            out.put(src)
        }
        return out
    }

    /** Hand-off between the SurfaceTexture callback thread and the benchmark thread. */
    private class FrameSignal {
        private val lock = Object()
        private var available = false

        fun signal() = synchronized(lock) {
            available = true
            lock.notifyAll()
        }

        fun await(timeoutMs: Long) = synchronized(lock) {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (!available) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                check(remaining > 0) { "decoder frame did not arrive within $timeoutMs ms" }
                lock.wait(remaining)
            }
            available = false
        }
    }

    private companion object {
        const val TAG = "amvc-bench"
        const val TIMEOUT_US = 10_000L
        const val FRAME_TIMEOUT_MS = 2_500L
        const val PROGRESS_INTERVAL_MS = 250L
    }
}
