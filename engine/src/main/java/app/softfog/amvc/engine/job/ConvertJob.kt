package app.softfog.amvc.engine.job

import app.softfog.amvc.engine.amv.AmvMuxer
import app.softfog.amvc.engine.amv.AmvParams
import app.softfog.amvc.engine.geom.FrameDecimator
import app.softfog.amvc.engine.storage.RandomAccessIo
import java.nio.ByteBuffer

/**
 * Converts one source into one AMV `.part` file, from the start or from a checkpoint
 * (spec/04-engine.md, Job; spec/05-resume-state.md). One thread; no Android service code, so
 * JVM tests run it with fakes.
 *
 * Per picture: corrupt pictures are dropped (the frame-rate conversion repeats the previous
 * frame) and the first clean picture is the timeline's origin (a recording cut mid-stream
 * starts there); every emitted picture first writes its repeats, then its own frame, each
 * followed by exactly one audio block. Every [JobSettings.checkpointSeconds] of output, after a
 * complete pair: the muxer forces the data to disk, then the checkpoint is stored, then free
 * space is checked. Stop requests are honoured at the next pair boundary, through a checkpoint.
 */
class ConvertJob(
    private val params: AmvParams,
    private val settings: JobSettings,
    private val inputs: JobInputs,
    private val io: RandomAccessIo,
    private val store: CheckpointStore,
    private val control: JobControl,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val onProgress: (JobProgress) -> Unit = {},
) {
    private val spb = params.samplesPerBlock
    private val fps = params.fpsNum.toDouble() / params.fpsDen
    private val checkpointFrames = maxOf(1L, Math.round(settings.checkpointSeconds * fps))
    private val totalFrames = Math.round(settings.durationUs * fps / 1e6)
    /** Audio after the video ends is written up to the probed duration plus 1 s. */
    private val audioCap = (settings.durationUs + 1_000_000L) * params.sampleRate / 1_000_000L

    private lateinit var muxer: AmvMuxer
    private val decimator = FrameDecimator(params.fpsNum, params.fpsDen)
    private var video: VideoInput? = null
    private var audio: AudioInput? = null
    private var audioEncoder: AudioBlockEncoder? = null
    private var originUs = Long.MIN_VALUE
    private var audioSamples = 0L
    private var videoEnded = false
    private var audioEnded = false
    private var counters = JobCounters()
    private var lastCheckpointFrames = 0L
    private var lastProgressMs = Long.MIN_VALUE
    private var catchUp: CatchUp? = null

    /** Video decode errors already counted (damage or leading) by previous video inputs. */
    private var videoErrorsSeen = 0L
    private var audioErrorsSeen = 0L
    /** Damage counting starts at the first clean picture after the start or a resume. */
    private var counting = false

    private val samples = ShortArray(spb)
    private lateinit var videoPacket: ByteBuffer
    private lateinit var audioPacket: ByteBuffer

    /** Runs until the file is finished, a stop is requested, or the item is set aside. */
    fun run(resumeFrom: JobCheckpoint? = null): JobOutcome {
        try {
            return convert(resumeFrom)
        } finally {
            video?.close()
            audio?.close()
            audioEncoder?.close()
        }
    }

    private fun convert(cp: JobCheckpoint?): JobOutcome {
        muxer = if (cp == null) AmvMuxer.create(io, params) else AmvMuxer.resume(io, params, cp.muxer)
        control.reserve(muxer.position, maxOf(0L, totalFrames - (cp?.muxer?.videoFrames ?: 0L)) * settings.estimatedBytesPerFrame)
        val enc = inputs.openAudioEncoder(spb).also { audioEncoder = it }
        audioPacket = ByteBuffer.allocateDirect(enc.blockBytes)

        var decoder = settings.hardwareDecoder
        if (cp != null) {
            counters = cp.counters
            baseDropped = cp.counters.droppedPictures
            originUs = cp.originUs
            audioSamples = cp.audioSamples
            videoEnded = cp.videoEnded
            audioEnded = cp.audioEnded
            decoder = cp.hardwareDecoder
            lastCheckpointFrames = cp.muxer.videoFrames
            cp.decimator?.let(decimator::restore)
        }
        lastDecoder = decoder
        if (!videoEnded) {
            val v = inputs.openVideo(decoder).also { video = it }
            videoPacket = ByteBuffer.allocateDirect(v.maxPacketSize)
            cp?.decimator?.let { v.seek(it.lastPtsUs) }
        }
        if (originUs != Long.MIN_VALUE) openAudio()

        if (!videoEnded) {
            val v = video!!
            if (cp?.decimator != null) {
                catchUp = CatchUp(0, cp.decimator.lastPtsUs)
                progress(force = true)
            }
            var firstUs = Long.MIN_VALUE
            while (true) {
                stopIfRequested()?.let { return it }
                val pic = v.next()
                if (pic == null) { videoEnded = true; break }
                val resumed = cp?.decimator
                if (resumed != null && !counting && pic.ptsUs <= resumed.lastPtsUs) {   // decoded again
                    if (firstUs == Long.MIN_VALUE) firstUs = pic.ptsUs
                    catchUp = CatchUp(pic.ptsUs - firstUs, resumed.lastPtsUs - firstUs)
                    progress(force = false)
                    continue
                }
                catchUp = null
                if (pic.corrupt) {
                    if (!counting) continue        // before the first clean picture
                    counters = counters.copy(corruptPictures = counters.corruptPictures + 1)
                    damage()?.let { return it }
                    continue
                }
                if (!counting) startCounting()
                damage()?.let { return it }
                if (originUs == Long.MIN_VALUE) { originUs = pic.ptsUs; openAudio() }
                val d = decimator.accept(pic.ptsUs)
                if (!d.emit) continue
                repeat(d.repeatPrevious) { muxer.repeatVideo(); writeAudioBlock() }
                v.encode(videoPacket)
                muxer.writeVideo(videoPacket)
                writeAudioBlock()
                counters = counters.copy(
                    repeatedFrames = counters.repeatedFrames + d.repeatPrevious,
                    discontinuities = counters.discontinuities + if (d.discontinuity) 1 else 0,
                )
                afterPair()?.let { return it }
            }
            countErrors()
            damage()?.let { return it }
            if (originUs == Long.MIN_VALUE) {
                return JobOutcome.SetAside("no picture could be decoded", snapshot())
            }
            lastDecoder = v.hardwareDecoder
            v.close()
            video = null
        }

        // The video has ended: the rest of the audio, each block after a repeated frame.
        val a = audio
        while (a != null && !audioEnded && audioSamples < audioCap) {
            stopIfRequested()?.let { return it }
            val n = readBlock(a)
            if (n == 0) { audioEnded = true; break }
            encodeAndWrite(n)
            afterPair()?.let { return it }
        }
        countErrors()
        damage()?.let { return it }

        val result = muxer.finish()
        io.truncate(result.bytes)   // releases any reservation past the end
        val warnings = counters.damageErrors > 0 || result.durationMicros < settings.durationUs - 1_000_000L
        progress(force = true)
        return JobOutcome.Finished(result, warnings, snapshot(), result.durationMicros, settings.durationUs)
    }

    private fun openAudio() {
        val a = inputs.openAudio(originUs) ?: run { audioEnded = true; return }
        audio = a
        if (audioSamples > 0) a.seekToSample(audioSamples)
    }

    /** One audio block for the frame just written: source samples, or silence once they ended. */
    private fun writeAudioBlock() {
        val a = audio
        if (a == null || audioEnded) {
            muxer.writeSilentAudio()
            return
        }
        val n = readBlock(a)
        if (n == 0) {
            audioEnded = true
            muxer.writeSilentAudio()
        } else {
            encodeAndWrite(n)
        }
    }

    /** Fills [samples] with up to one block; fewer only at the end of the audio. */
    private fun readBlock(a: AudioInput): Int {
        var n = 0
        while (n < spb) {
            val k = a.read(chunk, spb - n)
            if (k == 0) break
            System.arraycopy(chunk, 0, samples, n, k)
            n += k
        }
        return n
    }

    private val chunk = ShortArray(spb)

    private fun encodeAndWrite(n: Int) {
        audioEncoder!!.encode(samples, n, audioPacket)
        muxer.writeAudio(audioPacket, n)
        audioSamples += n
        if (n < spb) audioEnded = true   // the encoder takes no block after a short one
    }

    /** After a complete pair: checkpoint every interval (then the free-space check), progress. */
    private fun afterPair(): JobOutcome? {
        val frames = muxer.videoFramesWritten
        if (frames - lastCheckpointFrames >= checkpointFrames) {
            checkpoint()
            if (control.freeBytes() < settings.minFreeBytes) {
                return JobOutcome.Stopped(StopReason.STORAGE_FULL, lastCheckpoint!!)
            }
        }
        progress(force = false)
        return null
    }

    private var lastCheckpoint: JobCheckpoint? = null

    private fun checkpoint(): JobCheckpoint {
        countErrors()
        val m = muxer.checkpoint()   // forced to disk first
        val cp = JobCheckpoint(
            muxer = m,
            originUs = originUs,
            decimator = decimator.state,
            audioSamples = audioSamples,
            videoEnded = videoEnded,
            audioEnded = audioEnded,
            hardwareDecoder = video?.hardwareDecoder ?: lastDecoder,
            counters = snapshot(),
        )
        store.save(cp)              // only then the row
        lastCheckpointFrames = m.videoFrames
        lastCheckpoint = cp
        lastDecoder = cp.hardwareDecoder
        return cp
    }

    private var lastDecoder: String? = settings.hardwareDecoder
    /** Pictures dropped by earlier runs (the decimator counts this run's). */
    private var baseDropped = 0L

    private fun snapshot() = counters.copy(droppedPictures = baseDropped + decimator.dropped)

    private fun stopIfRequested(): JobOutcome? {
        val reason = control.stopRequested() ?: return null
        return JobOutcome.Stopped(reason, checkpoint())
    }

    private fun startCounting() {
        // Errors so far came before the first clean picture (or were decoded again on resume).
        val v = video?.decodeErrors ?: 0L
        counters = counters.copy(leadingErrors = counters.leadingErrors + (v - videoErrorsSeen))
        videoErrorsSeen = v
        counting = true
    }

    /** Moves new decode errors into the counters (damage once counting has started). */
    private fun countErrors() {
        val v = video?.decodeErrors ?: videoErrorsSeen
        val a = audio?.decodeErrors ?: audioErrorsSeen
        val newVideo = v - videoErrorsSeen
        val newAudio = a - audioErrorsSeen
        videoErrorsSeen = v
        audioErrorsSeen = a
        counters = if (counting) {
            counters.copy(damageErrors = counters.damageErrors + newVideo + newAudio)
        } else {
            counters.copy(leadingErrors = counters.leadingErrors + newVideo + newAudio)
        }
    }

    /** Under Set aside, the first damage error stops the item. */
    private fun damage(): JobOutcome? {
        if (settings.damagePolicy != DamagePolicy.SET_ASIDE) return null
        countErrors()
        if (counters.damageErrors == 0L && counters.corruptPictures == 0L) return null
        return JobOutcome.SetAside(
            "damaged source: ${counters.damageErrors} decode errors, ${counters.corruptPictures} corrupt pictures",
            snapshot(),
        )
    }

    private fun progress(force: Boolean) {
        val now = clock()
        if (!force && lastProgressMs != Long.MIN_VALUE && now - lastProgressMs < settings.progressIntervalMs) return
        lastProgressMs = now
        val frames = muxer.videoFramesWritten
        val bytes = muxer.position
        val projected = if (frames > 0) bytes * maxOf(frames, totalFrames) / frames else totalFrames * settings.estimatedBytesPerFrame
        onProgress(JobProgress(frames, totalFrames, bytes, projected, video?.hardwareDecoder ?: lastDecoder, snapshot(), catchUp))
    }
}
