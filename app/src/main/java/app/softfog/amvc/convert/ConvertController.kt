package app.softfog.amvc.convert

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import app.softfog.amvc.MainActivity
import app.softfog.amvc.R
import app.softfog.amvc.data.AmvcDatabase
import app.softfog.amvc.data.ItemEntity
import app.softfog.amvc.data.ItemState
import app.softfog.amvc.engine.job.JobProgress
import app.softfog.amvc.engine.job.NoteText
import app.softfog.amvc.engine.job.StopReason
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What the Convert tab shows of the running item (in-process; the database holds durable state). */
data class LiveProgress(
    val itemId: Long,
    val progress: JobProgress,
    /** Wall time of this run, ms. */
    val elapsedMs: Long,
    /** Output frames per second, smoothed; while catching up, what the way back passes per second. */
    val fps: Double,
    /** While catching up: the estimated time until the output goes on, ms. */
    val catchUpLeftMs: Long? = null,
) {
    /** The estimated time until the end, or until the output goes on; null while it can't be told. */
    val leftMs: Long?
        get() = when {
            progress.catchUp != null -> catchUpLeftMs
            fps > 0 -> ((progress.totalFrames - progress.outputFrames).coerceAtLeast(0) * 1000 / fps).toLong()
            else -> null
        }
}

/**
 * Starts conversions as unique WorkManager work per item, carries Pause and Cancel requests to the
 * running job (honoured at its next pair, through a checkpoint), and publishes progress.
 */
object ConvertController {
    const val CHANNEL = "convert"
    const val ACTION_PAUSE = "app.softfog.amvc.PAUSE"
    const val ACTION_CANCEL = "app.softfog.amvc.CANCEL"
    const val ACTION_RESUME = "app.softfog.amvc.RESUME"
    const val EXTRA_ITEM = "item"
    const val CANCELLED = "cancelled: Resume or Discard"

    private const val TAG = "amvc-convert"
    private val stops = ConcurrentHashMap<Long, StopReason>()
    private val _running = MutableStateFlow<Long?>(null)
    private val _live = MutableStateFlow<LiveProgress?>(null)
    /** Bumped whenever an item's stored state changes, so the screen reloads it. */
    val changes = MutableStateFlow(0L)

    /** The item being converted now, or null. */
    val running: StateFlow<Long?> = _running
    val live: StateFlow<LiveProgress?> = _live

    fun workName(itemId: Long) = "convert-$itemId"

    /**
     * Starts or continues an item now. Work already waiting for the item is replaced: after a
     * failed attempt WorkManager waits 30 s or more, and Resume must not wait with it.
     */
    fun start(context: Context, itemId: Long) {
        if (_running.value == itemId) return
        stops.remove(itemId)
        val request = OneTimeWorkRequestBuilder<ConvertWorker>()
            .setInputData(workDataOf(ConvertWorker.KEY_ITEM to itemId))
            .addTag("convert")
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(workName(itemId), ExistingWorkPolicy.REPLACE, request)
    }

    /** Resume from the tab or a notification; a failed item too: its attempts count from nothing again. Blocking. */
    fun resume(context: Context, itemId: Long) {
        if (_running.value == itemId) return
        val dao = AmvcDatabase.get(context).dao()
        val item = dao.item(itemId)?.takeIf { it.itemState.resumable || it.itemState == ItemState.FAILED } ?: return
        dao.updateItem(item.copy(state = ItemState.QUEUED.name, reason = null))
        changed()
        start(context, itemId)
    }

    fun requestStop(itemId: Long, reason: StopReason) {
        stops[itemId] = reason
    }

    /**
     * Pause or Cancel in any state: a running item stops at its next pair through a checkpoint;
     * one that only waits (queued, between attempts, not restarted yet) is stopped here. Blocking.
     */
    fun stop(context: Context, itemId: Long, reason: StopReason) {
        requestStop(itemId, reason)
        if (_running.value == itemId) return
        WorkManager.getInstance(context).cancelUniqueWork(workName(itemId)).result.get()
        val dao = AmvcDatabase.get(context).dao()
        val item = dao.item(itemId) ?: return
        if (_running.value == itemId || !item.itemState.resumable) return
        val stopped = if (reason == StopReason.CANCEL) item.copy(state = ItemState.CANCELLED.name, reason = CANCELLED)
            else item.copy(state = ItemState.PAUSED.name, reason = "paused")
        dao.updateItem(stopped)
        changed()
        showStopped(context, stopped, reason)
    }

    /**
     * The quiet notification of an item that stopped or finished. After a pause it offers Resume
     * and Cancel, except where Resume can't work from here: during an update, and at Android's
     * time limit, which only opening the app resets.
     */
    fun showStopped(context: Context, item: ItemEntity, reason: StopReason?) {
        val buttons = if (reason == StopReason.PAUSE || reason == StopReason.STORAGE_FULL) Buttons.PAUSED else Buttons.NONE
        show(context, stoppedId(item.id)) { notification(context, item.id, item.sourceName, stoppedText(item, reason), 0, 0, buttons) }
    }

    private fun stoppedText(item: ItemEntity, reason: StopReason?): NoteText = when (item.itemState) {
        ItemState.PAUSED -> when (reason) {
            StopReason.STORAGE_FULL -> NoteText("Paused: storage full", listOf("Free some space, then Resume"))
            StopReason.TIME_LIMIT -> NoteText("Paused by Android", listOf("Its 6-hour limit for background work is reached.", "Open amvc and tap Resume."))
            StopReason.UPDATE -> NoteText("Paused for an update")
            else -> NoteText("Paused")
        }
        ItemState.CANCELLED -> NoteText("Cancelled", listOf("Open amvc to resume or discard it"))
        ItemState.DONE -> NoteText("Done")
        ItemState.DONE_WITH_WARNINGS -> NoteText("Done with warnings", listOfNotNull(item.reason?.removePrefix("done with warnings: ")))
        else -> NoteText("Needs attention", listOfNotNull(item.reason))
    }

    /** Removes the notification of [showStopped]: the item runs again, or is gone. */
    fun clearStopped(context: Context, itemId: Long) = NotificationManagerCompat.from(context).cancel(stoppedId(itemId))

    private fun stoppedId(itemId: Long) = ConvertWorker.notificationId(itemId) + 1

    /** Shows a notification; whatever goes wrong with it, the job runs on without it. */
    internal fun show(context: Context, id: Int, build: () -> Notification) {
        try {
            NotificationManagerCompat.from(context).notify(id, build())
        } catch (e: SecurityException) {
            Log.i(TAG, "notifications are not allowed: ${e.message}")
        } catch (e: RuntimeException) {
            Log.w(TAG, "notification failed", e)
        }
    }

    internal fun stopFor(itemId: Long): StopReason? = stops[itemId]
    internal fun clearStop(itemId: Long) { stops.remove(itemId) }

    internal fun setRunning(itemId: Long?) { _running.value = itemId }
    internal fun publish(p: LiveProgress?) { _live.value = p }
    internal fun changed() { changes.value = changes.value + 1 }

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Conversions", NotificationManager.IMPORTANCE_LOW))
        }
    }

    enum class Buttons { RUNNING, PAUSED, NONE }

    /** One item's notification; the ongoing one ([Buttons.RUNNING]) also has the progress bar. */
    fun notification(context: Context, itemId: Long, name: String, text: NoteText, done: Long, total: Long, buttons: Buttons): Notification =
        NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(text.title)
            .setContentText(name)
            // Without a progress bar Android 10 joins these lines in the collapsed view and cuts them
            // at the edge, so there the name, which may be cut, comes last. With one it shows only the title.
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                (if (buttons == Buttons.RUNNING) listOf(name) + text.details else text.details + name).joinToString("\n")))
            .setOnlyAlertOnce(true)
            .setOngoing(buttons == Buttons.RUNNING)
            .setContentIntent(
                PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE),
            )
            .apply {
                if (buttons == Buttons.RUNNING) {
                    setProgress(total.coerceIn(1, Int.MAX_VALUE.toLong()).toInt(), done.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), total <= 0)
                    addAction(0, "Pause", action(context, ACTION_PAUSE, itemId))
                }
                if (buttons == Buttons.PAUSED) addAction(0, "Resume", action(context, ACTION_RESUME, itemId))
                if (buttons != Buttons.NONE) addAction(0, "Cancel", action(context, ACTION_CANCEL, itemId))
            }
            .build()

    private fun action(context: Context, action: String, itemId: Long): PendingIntent =
        PendingIntent.getBroadcast(
            context, itemId.toInt(),   // intents with different actions are told apart by the action
            Intent(context, ConvertActionReceiver::class.java).setAction(action).putExtra(EXTRA_ITEM, itemId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

}

/** Notification buttons: Pause, Cancel and Resume do what the tab's buttons do. */
class ConvertActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getLongExtra(ConvertController.EXTRA_ITEM, -1)
        val app = context.applicationContext
        val act: () -> Unit = when (intent.action) {
            ConvertController.ACTION_PAUSE -> { { ConvertController.stop(app, id, StopReason.PAUSE) } }
            ConvertController.ACTION_CANCEL -> { { ConvertController.stop(app, id, StopReason.CANCEL) } }
            ConvertController.ACTION_RESUME -> { { ConvertController.resume(app, id) } }
            else -> return
        }
        val pending = goAsync()
        Thread {
            try {
                act()
            } finally {
                pending.finish()
            }
        }.start()
    }
}
