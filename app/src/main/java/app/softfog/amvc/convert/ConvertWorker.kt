package app.softfog.amvc.convert

import android.app.Notification
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.work.ForegroundInfo
import androidx.work.WorkInfo
import androidx.work.Worker
import androidx.work.WorkerParameters
import app.softfog.amvc.data.AmvcDatabase
import app.softfog.amvc.data.CheckpointColumns
import app.softfog.amvc.data.ItemEntity
import app.softfog.amvc.data.ItemState
import app.softfog.amvc.data.RunEntity
import app.softfog.amvc.engine.amv.AmvParams
import app.softfog.amvc.engine.amv.AmvResumeException
import app.softfog.amvc.engine.geom.OutputProfile
import app.softfog.amvc.engine.job.ConvertJob
import app.softfog.amvc.engine.job.DamagePolicy
import app.softfog.amvc.engine.job.DeviceInputs
import app.softfog.amvc.engine.job.JobControl
import app.softfog.amvc.engine.job.JobOutcome
import app.softfog.amvc.engine.job.JobSettings
import app.softfog.amvc.engine.job.ProgressText
import app.softfog.amvc.engine.job.SourceFingerprint
import app.softfog.amvc.engine.job.StopReason
import app.softfog.amvc.engine.media.SourceProbe
import app.softfog.amvc.engine.storage.FdIo
import app.softfog.amvc.engine.storage.Reservation
import app.softfog.amvc.engine.storage.ReserveResult
import java.time.Instant

/**
 * Runs one item's conversion as a foreground service (spec/05-resume-state.md, Android
 * execution): `dataSync` up to Android 14, `mediaProcessing` from Android 15. Every start,
 * whether new, resumed, after a crash or after a reboot, goes through the same path: check the
 * source's fingerprint, open the `.part` file, run [ConvertJob] from the stored checkpoint.
 */
class ConvertWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    private val dao = AmvcDatabase.get(context).dao()
    private val resolver = context.contentResolver

    // One conversion at a time in this process: a worker that was replaced or cancelled may still
    // be on its way to its checkpoint when the next one starts on the same file.
    override fun doWork(): Result = synchronized(ONE_AT_A_TIME) { if (isStopped) Result.failure() else runItem() }

    private fun runItem(): Result {
        val id = inputData.getLong(KEY_ITEM, -1)
        var item = dao.item(id) ?: return Result.success()
        val job = dao.job(item.jobId) ?: return Result.success()
        if (item.itemState in setOf(ItemState.DONE, ItemState.DONE_WITH_WARNINGS, ItemState.NEEDS_ATTENTION, ItemState.FAILED)) {
            return Result.success()
        }
        ConvertController.ensureChannel(applicationContext)
        item = save(item.copy(state = ItemState.RUNNING.name, reason = null, startedUtc = item.startedUtc ?: now()))
        ConvertController.setRunning(id)
        return try {
            setForegroundAsync(foregroundInfo(item, "Starting")).get()
            convert(item, OutputProfile.ALL.firstOrNull { it.id == job.profileId } ?: OutputProfile.NATIVE,
                DamagePolicy.valueOf(job.damagePolicy), Uri.parse(job.outputTreeUri), job.conflictPolicy)
        } catch (e: AmvResumeException) {
            Log.w(TAG, "cannot resume item $id", e)
            attention(dao.item(id) ?: item, "the partial output cannot be continued (${e.message}): Restart")
            Result.success()
        } catch (e: Exception) {
            val latest = dao.item(id) ?: item
            if (isStopped) {
                // Stopped while starting: not a failure. Where another worker replaced this one,
                // that one sets the state next.
                Log.i(TAG, "item $id stopped while starting: $e")
                val cancelled = ConvertController.stopFor(id) == StopReason.CANCEL
                save(latest.copy(state = (if (cancelled) ItemState.CANCELLED else ItemState.PAUSED).name,
                    reason = if (cancelled) ConvertController.CANCELLED else "paused"))
                return Result.failure()
            }
            // Treated like a crash: the next attempt resumes from the last checkpoint.
            Log.e(TAG, "conversion of item $id failed", e)
            if (runAttemptCount < MAX_ATTEMPTS) {
                save(latest.copy(state = ItemState.INTERRUPTED.name, reason = "${e.javaClass.simpleName}: ${e.message}; retrying"))
                Result.retry()
            } else {
                save(latest.copy(state = ItemState.FAILED.name, reason = "${e.javaClass.simpleName}: ${e.message}"))
                Result.success()
            }
        } finally {
            ConvertController.setRunning(null)
            ConvertController.publish(null)
            ConvertController.clearStop(id)
        }
    }

    private fun convert(start: ItemEntity, profile: OutputProfile, policy: DamagePolicy, tree: Uri, conflict: String): Result {
        var item = start
        val source = Uri.parse(item.sourceUri)

        // The source must be the file the preflight saw (spec/05-resume-state.md, Resume, step 1).
        val (size, modified) = SafFiles.sizeAndModified(resolver, source)
        val fp = resolver.openFileDescriptor(source, "r")!!.use { SourceFingerprint.of(size, modified, FdIo(it.fileDescriptor)) }
        if (fp != SourceFingerprint(item.fpSize, item.fpModifiedMs, item.fpHead, item.fpTail)) {
            attention(item, "the source changed since it was checked: Restart or Skip")
            return Result.success()
        }
        val info = SourceProbe.probe(applicationContext, source)
        val video = info.video ?: run { attention(item, "no video stream"); return Result.success() }
        val audio = item.audioStream?.let { idx -> info.streams.firstOrNull { it.index == idx } }

        if (item.partUri == null) {
            val part = SafFiles.createOutput(resolver, SafFiles.folderDocUri(tree), item.outputName, SafFiles.names(resolver, tree))
            item = save(item.copy(partUri = part.toString(), checkpoint = null))
        }
        val partUri = Uri.parse(item.partUri)
        val params = AmvParams(profile.frameWidth, profile.frameHeight, profile.fpsNum, profile.fpsDen)
        val wallStart = System.nanoTime()
        var fpsSmoothed = 0.0
        var lastFrames = -1L
        var lastMs = 0L
        var lastNotify = 0L

        val outcome = resolver.openFileDescriptor(partUri, "rw")!!.use { pfd ->
            val control = object : JobControl {
                override fun stopRequested(): StopReason? = ConvertController.stopFor(item.id) ?: when {
                    !isStopped -> null
                    // The 6-hour limit exists from Android 15; stop reasons are reported from 12.
                    Build.VERSION.SDK_INT >= 31 && stopReason == WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT -> StopReason.TIME_LIMIT
                    else -> StopReason.PAUSE
                }
                override fun freeBytes(): Long = Reservation.freeBytes(pfd.fileDescriptor)
                override fun reserve(offset: Long, bytes: Long) {
                    val r = Reservation.reserve(pfd.fd, offset, bytes)
                    if (r != ReserveResult.Reserved) Log.i(TAG, "reservation of $bytes bytes: $r")
                }
            }
            val settings = JobSettings(
                durationUs = item.durationUs,
                damagePolicy = policy,
                hardwareDecoder = item.decoder,
            )
            val job = ConvertJob(
                params, settings, DeviceInputs(applicationContext, source, info, video, audio, profile),
                FdIo(pfd.fileDescriptor), { cp -> item = save(item.copy(checkpoint = CheckpointColumns.of(cp))) }, control,
            ) { p ->
                val ms = (System.nanoTime() - wallStart) / 1_000_000
                if (lastFrames >= 0 && ms > lastMs) {
                    val inst = (p.outputFrames - lastFrames) * 1000.0 / (ms - lastMs)
                    fpsSmoothed = if (fpsSmoothed == 0.0) inst else fpsSmoothed * 0.9 + inst * 0.1
                }
                lastFrames = p.outputFrames
                lastMs = ms
                ConvertController.publish(LiveProgress(item.id, p, ms, fpsSmoothed))
                if (ms - lastNotify >= 1000) {
                    lastNotify = ms
                    show(notificationId(item.id)) {
                        ConvertController.notification(applicationContext, item.id, item.sourceName,
                            ProgressText.notification(p, fpsSmoothed), p.outputFrames, p.totalFrames, true)
                    }
                }
            }
            job.run(item.checkpoint?.toCheckpoint())
        }

        val wallMs = (System.nanoTime() - wallStart) / 1_000_000
        when (outcome) {
            is JobOutcome.Stopped -> {
                val (state, why) = when (outcome.reason) {
                    StopReason.PAUSE -> ItemState.PAUSED to "paused"
                    StopReason.CANCEL -> ItemState.CANCELLED to ConvertController.CANCELLED
                    StopReason.STORAGE_FULL -> ItemState.PAUSED to "storage full: free some space, then Resume"
                    StopReason.TIME_LIMIT -> ItemState.PAUSED to "Android's 6-hour limit for background conversions: open amvc and Resume"
                    StopReason.UPDATE -> ItemState.PAUSED to "paused for an update"
                }
                save(item.copy(state = state.name, reason = why))
                notifyEnd(item, why)
            }
            is JobOutcome.SetAside -> {
                DocumentsContract.deleteDocument(resolver, partUri)
                attention(item.copy(partUri = null, checkpoint = null), outcome.reason)
            }
            is JobOutcome.Finished -> {
                val out = finishedFile(tree, partUri, item.outputName, conflict == "OVERWRITE")
                val c = outcome.counters
                val summary = buildString {
                    append(if (outcome.warnings) "done with warnings" else "done")
                    if (outcome.warnings) {
                        append(": ${clock(outcome.convertedUs)} of ${clock(outcome.expectedUs)}, ${c.damageErrors} decode errors")
                    }
                }
                save(item.copy(
                    state = (if (outcome.warnings) ItemState.DONE_WITH_WARNINGS else ItemState.DONE).name,
                    reason = summary, outputUri = out.toString(), partUri = null, finishedUtc = now(),
                ))
                dao.insertRun(RunEntity(
                    itemId = item.id, finishedUtc = now(), codec = video.codec, width = video.width, height = video.height,
                    bits = video.bits, sourceFps = video.fps, durationUs = item.durationUs,
                    decoder = item.checkpoint?.hardwareDecoder ?: item.decoder ?: "software", hardware = item.decoder != null,
                    wallMs = wallMs, outputFrames = outcome.result.videoFrames, outputBytes = outcome.result.bytes,
                    device = "${Build.MANUFACTURER} ${Build.MODEL} (${Build.HARDWARE})",
                ))
                notifyEnd(item, summary)
            }
        }
        return Result.success()
    }

    /** Gives the finished file its final name under the no-clobber rules; returns it. */
    private fun finishedFile(tree: Uri, part: Uri, wanted: String, overwrite: Boolean): Uri {
        val taken = SafFiles.names(resolver, tree)
        val old = if (overwrite && wanted in taken) SafFiles.find(resolver, tree, wanted) else null
        if (!SafFiles.canRename(resolver, part)) {
            // Written under its final name from the start (SafFiles.createOutput). Beside an old
            // file it got a number, which stays: only the old file goes.
            if (old != null && old != part) DocumentsContract.deleteDocument(resolver, old)
            return part
        }
        if (old != null) DocumentsContract.deleteDocument(resolver, old)
        val name = if (old != null) wanted else SafFiles.numbered(wanted, taken)
        return DocumentsContract.renameDocument(resolver, part, name) ?: part
    }

    private fun attention(item: ItemEntity, why: String) {
        save(item.copy(state = ItemState.NEEDS_ATTENTION.name, reason = why))
        notifyEnd(item, "needs attention: $why")
    }

    private fun save(item: ItemEntity): ItemEntity {
        dao.updateItem(item)
        ConvertController.changed()
        return item
    }

    private fun notifyEnd(item: ItemEntity, text: String) = show(notificationId(item.id) + 1) {
        ConvertController.notification(applicationContext, item.id, item.sourceName, text, 0, 0, false)
    }

    /** Shows a notification; whatever goes wrong with it, the job runs on without it. */
    private fun show(id: Int, build: () -> Notification) {
        try {
            NotificationManagerCompat.from(applicationContext).notify(id, build())
        } catch (e: SecurityException) {
            Log.i(TAG, "notifications are not allowed: ${e.message}")
        } catch (e: RuntimeException) {
            Log.w(TAG, "notification failed", e)
        }
    }

    private fun foregroundInfo(item: ItemEntity, text: String): ForegroundInfo {
        val n = ConvertController.notification(applicationContext, item.id, item.sourceName, text, 0, 0, true)
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        return ForegroundInfo(notificationId(item.id), n, type)
    }

    companion object {
        const val KEY_ITEM = "item"
        private const val TAG = "amvc-convert"
        private const val MAX_ATTEMPTS = 3
        private val ONE_AT_A_TIME = Any()

        fun notificationId(itemId: Long) = 10_000 + (itemId % 10_000).toInt() * 2

        fun now(): String = Instant.now().toString()

        fun clock(us: Long): String {
            val s = us / 1_000_000
            return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
        }
    }
}
