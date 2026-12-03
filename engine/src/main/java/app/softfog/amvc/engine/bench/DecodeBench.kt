package app.softfog.amvc.engine.bench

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
import app.softfog.amvc.engine.amv.AMV_AUDIO_RATE
import app.softfog.amvc.engine.amv.AmvVideoEncoder
import app.softfog.amvc.engine.geom.FrameDecimator
import app.softfog.amvc.engine.geom.Geometry
import app.softfog.amvc.engine.geom.OutputProfile
import app.softfog.amvc.engine.gl.DownscaleRenderer
import app.softfog.amvc.engine.gl.EglCore
import app.softfog.amvc.engine.jni.AmvcNative
import app.softfog.amvc.engine.media.AudioReader
import app.softfog.amvc.engine.media.MediaProbe
import app.softfog.amvc.engine.media.ProbedStream
import app.softfog.amvc.engine.media.SourceInfo
import app.softfog.amvc.engine.media.VideoFrontEnd
import app.softfog.amvc.engine.media.VideoTrackInfo
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log10

enum class BenchMode(val label: String) {
    /** Decode to a GPU surface, downscale on the GPU, read back only the small frame (MediaExtractor; not the converter's path). */
    GPU("GPU path"),

    /** Decode into CPU memory and copy every full frame, as ffmpeg's MediaCodec decoder does (MediaExtractor). */
    CPU_COPY("CPU copy"),

    /** The converter's video front end (FFmpeg demux; hardware or software decoding) and the native downscale. */
    NATIVE("Native"),

    /** As NATIVE, then encode each frame with the AMV encoder: the whole video path but the muxer. */
    NATIVE_ENCODE("Native + encode"),

    /** The converter's audio front end alone: decode, downmix, resample to 22050 Hz mono, limiter. */
    AUDIO("Audio only"),
}

data class BenchConfig(
    val uri: Uri,
    val source: SourceInfo,
    val video: ProbedStream?,
    /** MediaExtractor's view of the video, for the GPU and CPU copy modes only. */
    val extractorTrack: VideoTrackInfo?,
    /** MediaCodec decoder name, or null for FFmpeg software decoding. */
    val decoderName: String?,
    /** The decoder rule's decision, for the report. */
    val ruleText: String?,
    val audio: ProbedStream?,
    val audioReason: String?,
    val mode: BenchMode,
    val profile: OutputProfile,
    /** Wall-clock limit; null runs the whole file. */
    val timeLimitMs: Long?,
)

data class BenchProgress(
    /** Frames decoded (video) or output samples (audio). */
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

/** A finished run: the report body (everything below the header line). */
data class BenchResult(val lines: List<String>) {
    fun report(appVersion: String, revisionDate: String): String =
        (listOf("amvc decode benchmark · $appVersion · $revisionDate") + lines).joinToString("\n")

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
 * Measures, on this device, how fast a source goes through the converter's front ends: video
 * decoded (hardware fed from FFmpeg's demuxer, or software) and reduced to the AMV frame size,
 * optionally encoded; or audio alone. Two older MediaExtractor modes (GPU, CPU copy) remain for
 * comparison.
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
            return withContext(executor.asCoroutineDispatcher()) {
                val result = when (config.mode) {
                    BenchMode.GPU, BenchMode.CPU_COPY -> runExtractor(config, onProgress)
                    BenchMode.NATIVE, BenchMode.NATIVE_ENCODE -> runVideo(config, onProgress)
                    BenchMode.AUDIO -> runAudio(config, onProgress)
                }
                Log.i(TAG, result.report("-", "-"))
                result
            }
        } finally {
            executor.shutdown()
        }
    }

    /** Header lines shared by every mode. */
    private fun sourceLines(config: BenchConfig): List<String> {
        val s = config.source
        return listOf(
            "device   ${deviceLine()}",
            "source   ${s.displayName}",
            "         ${s.format} · ${BenchResult.formatDuration(s.durationUs)}" +
                (s.sizeBytes?.let { " · %.1f MB".format(it / 1_048_576.0) } ?: ""),
        ) + listOfNotNull(config.video?.let { "video    s${it.index} ${it.summary}" })
    }

    /** Shared run measurements: wall and CPU time, memory, thermal state. */
    private inner class Meter {
        val power: PowerManager = context.getSystemService(PowerManager::class.java)
        val thermalStart = power.currentThermalStatus
        val peakReset = ProcMemory.resetPeak()
        val rssStartKb = ProcMemory.read().first
        val setupStart = SystemClock.elapsedRealtime()
        var loopStart = setupStart
        var cpuStart = Process.getElapsedCpuTime()

        fun startLoop() {
            loopStart = SystemClock.elapsedRealtime()
            cpuStart = Process.getElapsedCpuTime()
        }

        val elapsed: Long get() = SystemClock.elapsedRealtime() - loopStart

        fun timeUp(limit: Long?): Boolean = limit != null && elapsed >= limit

        fun tail(): List<String> {
            val ms = elapsed
            val cpu = Process.getElapsedCpuTime() - cpuStart
            val (_, hwm) = ProcMemory.read()
            return listOf(
                "cpu      %.2f cores busy on average".format(if (ms > 0) cpu.toDouble() / ms else 0.0),
                "memory   peak %d MiB resident%s (%d MiB at start)".format(
                    hwm / 1024, if (peakReset) "" else " since the app started", rssStartKb / 1024),
                "thermal  ${BenchResult.thermalName(thermalStart)} → ${BenchResult.thermalName(power.currentThermalStatus)}",
            )
        }
    }

    // ---- Converter video front end -------------------------------------------------------------

    private fun runVideo(config: BenchConfig, onProgress: (BenchProgress) -> Unit): BenchResult {
        val video = config.video ?: return BenchResult(sourceLines(config) + "ended    error: no video stream")
        val meter = Meter()
        val encode = config.mode == BenchMode.NATIVE_ENCODE
        var front: VideoFrontEnd? = null
        var encoder: AmvVideoEncoder? = null
        var endedBy = "end of file"
        var error: String? = null
        var scaled = 0L
        var scaleNs = 0L
        var encodeNs = 0L
        var videoBytes = 0L
        var firstPts = -1L
        var lastPts = 0L
        val decimator = FrameDecimator(config.profile.fpsNum, config.profile.fpsDen)
        try {
            front = VideoFrontEnd(context, config.uri, config.source, video, config.profile, config.decoderName)
            encoder = AmvVideoEncoder(config.profile.frameWidth, config.profile.frameHeight, config.profile.fps.toInt())
            val packet = ByteBuffer.allocateDirect(encoder.maxPacketSize)
            meter.startLoop()
            var lastProgress = 0L
            while (true) {
                if (stopRequested.get()) { endedBy = "stopped"; break }
                if (meter.timeUp(config.timeLimitMs)) { endedBy = "time limit"; break }
                val pic = front.next() ?: break
                if (firstPts < 0) firstPts = pic.ptsUs
                lastPts = pic.ptsUs
                if (decimator.accept(pic.ptsUs).emit) {
                    val t0 = System.nanoTime()
                    front.scaleInto(encoder)
                    val t1 = System.nanoTime()
                    scaleNs += t1 - t0
                    scaled++
                    if (encode) {
                        videoBytes += encoder.encode(packet)
                        encodeNs += System.nanoTime() - t1
                    }
                }
                val now = meter.elapsed
                if (now - lastProgress >= PROGRESS_INTERVAL_MS) {
                    lastProgress = now
                    onProgress(BenchProgress(front.framesDecoded, decimator.outputFrames, now,
                        if (firstPts >= 0) lastPts - firstPts else 0, config.source.durationUs, config.timeLimitMs))
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "benchmark failed", e)
            endedBy = "error"
            error = e.message ?: e.javaClass.simpleName
        }
        val elapsed = meter.elapsed
        val f = front
        val plan = f?.plan
        val secs = elapsed / 1000.0
        val mediaSecs = if (firstPts >= 0) (lastPts - firstPts) / 1e6 else 0.0
        fun fps(n: Long) = if (elapsed > 0) "%.1f".format(n * 1000.0 / elapsed) else "-"
        fun ms(ns: Long) = if (scaled > 0) "%.2f".format(ns / 1e6 / scaled) else "-"
        val lines = sourceLines(config).toMutableList()
        lines += "decoder  ${f?.label ?: (config.decoderName ?: "FFmpeg software")}" +
            if (f?.isHardware == true) ", fed from FFmpeg's demuxer" else ""
        config.ruleText?.let { lines += "rule     $it" }
        f?.fallbackReason?.let { lines += "fallback $it" }
        lines += "mode     ${config.mode.label} → ${config.profile.label} @ ${config.profile.fps.toInt()} fps"
        plan?.let {
            val p = it.placement
            lines += "         picture ${p.destWidth}x${p.destHeight} at ${p.destX},${p.destY}" +
                (if (p.cropLeft > 0) " · sides trimmed %.0f%%".format(p.cropLeft * 200) else "") +
                " · from ${it.source.width}x${it.source.height}" +
                (if (it.source.bits > 8) " ${it.source.bits}-bit" else "")
            lines += "stages   scale ${ms(scaleNs)} ms/frame (${if (amvcHasNeon()) "NEON" else "scalar C"})" +
                (if (encode) " · encode ${ms(encodeNs)} ms/frame" else "") +
                (if (encode && scaled > 0) " · video %.2f KB/frame".format(videoBytes / 1024.0 / scaled) else "") +
                " · ${it.source.matrix.name} ${if (it.source.fullRange) "full" else "limited"}" +
                (if (it.source.transfer.name != "SDR") " · ${it.source.transfer.name} tone-mapped from %.0f nits".format(it.source.peakNits) else "")
        }
        if (f != null && f.interlacedFrames > 0) lines += "fields   ${f.interlacedFrames} interlaced frames, each as two fields"
        if (f != null && f.replans > 0) lines += "replans  ${f.replans} (picture size, format or shape changed)"
        lines += "ended    $endedBy" + (error?.let { ": $it" } ?: "")
        lines += "time     %.1f s wall (setup %d ms) · media %.1f s (%s → %s)".format(
            secs, meter.loopStart - meter.setupStart, mediaSecs,
            BenchResult.formatDuration(maxOf(firstPts, 0)), BenchResult.formatDuration(maxOf(lastPts, 0)))
        lines += "decoded  ${f?.framesDecoded ?: 0} frames · ${fps(f?.framesDecoded ?: 0)} fps"
        lines += "scaled   $scaled pictures · ${fps(scaled)} fps"
        lines += "output   ${decimator.outputFrames} frames · ${fps(decimator.outputFrames)} fps · %.2fx realtime".format(
            if (secs > 0) mediaSecs / secs else 0.0)
        lines += "errors   ${f?.decodeErrors ?: 0} decode errors"
        lines += meter.tail()
        runCatching { encoder?.close() }
        runCatching { front?.close() }
        return BenchResult(lines)
    }

    private fun amvcHasNeon(): Boolean = runCatching { AmvcNative.scalerHasNeon() }.getOrDefault(false)

    // ---- Converter audio front end -------------------------------------------------------------

    private fun runAudio(config: BenchConfig, onProgress: (BenchProgress) -> Unit): BenchResult {
        val audio = config.audio ?: return BenchResult(sourceLines(config) + "ended    error: no audio stream")
        val meter = Meter()
        val origin = config.video?.values?.get("start_us")?.toLongOrNull() ?: 0L
        var reader: AudioReader? = null
        var endedBy = "end of file"
        var error: String? = null
        var samples = 0L
        try {
            reader = AudioReader(context, config.uri, audio, origin)
            val buf = ByteBuffer.allocateDirect(8192 * 2).order(ByteOrder.nativeOrder())
            meter.startLoop()
            var lastProgress = 0L
            while (true) {
                if (stopRequested.get()) { endedBy = "stopped"; break }
                if (meter.timeUp(config.timeLimitMs)) { endedBy = "time limit"; break }
                val n = reader.read(buf)
                if (n == 0) break
                samples += n
                val now = meter.elapsed
                if (now - lastProgress >= PROGRESS_INTERVAL_MS) {
                    lastProgress = now
                    val pos = samples * 1_000_000 / AMV_AUDIO_RATE
                    onProgress(BenchProgress(samples, samples, now, pos, config.source.durationUs, config.timeLimitMs))
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "audio benchmark failed", e)
            endedBy = "error"
            error = e.message ?: e.javaClass.simpleName
        }
        val elapsed = meter.elapsed
        val mediaSecs = samples.toDouble() / AMV_AUDIO_RATE
        val lines = sourceLines(config).toMutableList()
        lines += "audio    s${audio.index} ${audio.summary}" + (config.audioReason?.let { " ($it)" } ?: "")
        lines += "mode     ${config.mode.label} → $AMV_AUDIO_RATE Hz mono, 16-bit, limiter at -1 dBFS"
        reader?.let { r ->
            val st = r.stats
            lines += "downmix  ${r.downmix}"
            lines += "ended    $endedBy" + (error?.let { ": $it" } ?: "")
            lines += "time     %.1f s wall (setup %d ms) · media %.1f s from %s".format(
                elapsed / 1000.0, meter.loopStart - meter.setupStart, mediaSecs, BenchResult.formatDuration(origin))
            lines += "output   $samples samples · %.1fx realtime".format(if (elapsed > 0) mediaSecs * 1000 / elapsed else 0.0)
            lines += "level    peak before limiter %s · limiter active on %.3f%% of samples".format(
                if (st.peakIn > 0) "%.1f dBFS".format(20 * log10(st.peakIn)) else "silence",
                if (samples > 0) st.limitedSamples * 100.0 / samples else 0.0)
            lines += "timeline gaps ${st.gaps} · overlaps ${st.overlaps} · jumps over 30 s ${st.discontinuities}"
            lines += "errors   ${st.decodeErrors} decode errors"
        } ?: run { lines += "ended    $endedBy" + (error?.let { ": $it" } ?: "") }
        lines += meter.tail()
        runCatching { reader?.close() }
        return BenchResult(lines)
    }

    // ---- MediaExtractor modes (GPU, CPU copy) ---------------------------------------------------

    private fun runExtractor(config: BenchConfig, onProgress: (BenchProgress) -> Unit): BenchResult {
        val track = config.extractorTrack
            ?: return BenchResult(sourceLines(config) + "ended    error: Android's extractor cannot read this file")
        val decoderName = config.decoderName
            ?: return BenchResult(sourceLines(config) + "ended    error: ${config.mode.label} needs a MediaCodec decoder")
        val gpu = config.mode == BenchMode.GPU
        val meter = Meter()
        val placement = Geometry.place(config.profile, track.displayWidth, track.displayHeight)
        val taps = Geometry.tapsPerAxis(track.displayWidth, track.displayHeight, placement)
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
            codec = MediaCodec.createByCodecName(decoderName).apply {
                configure(format, surface, null, 0)
                start()
            }
            val info = MediaCodec.BufferInfo()
            val texMatrix = FloatArray(16)
            var scratch = ByteBuffer.allocateDirect(1)
            var inputDone = false
            var lastProgress = 0L
            meter.startLoop()
            while (true) {
                if (stopRequested.get()) { endedBy = "stopped"; break }
                if (meter.timeUp(config.timeLimitMs)) { endedBy = "time limit"; break }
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
                    if (eos) break
                }
                val now = meter.elapsed
                if (now - lastProgress >= PROGRESS_INTERVAL_MS) {
                    lastProgress = now
                    onProgress(BenchProgress(decoded, decimator.outputFrames, now,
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
        val elapsed = meter.elapsed
        val secs = elapsed / 1000.0
        val mediaSecs = if (firstPts >= 0) (lastPts - firstPts) / 1e6 else 0.0
        fun fps(n: Long) = if (elapsed > 0) "%.1f".format(n * 1000.0 / elapsed) else "-"
        val lines = sourceLines(config).toMutableList()
        lines += "decoder  $decoderName (MediaExtractor)"
        lines += "mode     ${config.mode.label} → ${config.profile.label} @ ${config.profile.fps.toInt()} fps"
        if (gpu) lines += "         picture ${placement.destWidth}x${placement.destHeight} at ${placement.destX},${placement.destY} · taps ${taps}x$taps"
        lines += "ended    $endedBy" + (error?.let { ": $it" } ?: "")
        lines += "time     %.1f s wall (setup %d ms) · media %.1f s".format(secs, meter.loopStart - meter.setupStart, mediaSecs)
        lines += "decoded  $decoded frames · ${fps(decoded)} fps"
        lines += "rendered $rendered frames · ${fps(rendered)} fps"
        lines += "output   ${decimator.outputFrames} frames · ${fps(decimator.outputFrames)} fps · %.2fx realtime".format(
            if (secs > 0) mediaSecs / secs else 0.0)
        lines += meter.tail()
        return BenchResult(lines)
    }

    private fun deviceLine(): String {
        val soc = if (Build.VERSION.SDK_INT >= 31) " · ${Build.SOC_MODEL}" else " · ${Build.HARDWARE}"
        return "${Build.MANUFACTURER} ${Build.MODEL}$soc · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · " +
            "${Build.SUPPORTED_ABIS.firstOrNull()} · ${Runtime.getRuntime().availableProcessors()} cores"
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
