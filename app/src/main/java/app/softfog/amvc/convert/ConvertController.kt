package app.softfog.amvc.convert

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import app.softfog.amvc.data.AmvcDatabase
import app.softfog.amvc.data.ItemState
import app.softfog.amvc.MainActivity
import app.softfog.amvc.R
import app.softfog.amvc.engine.job.JobProgress
import app.softfog.amvc.engine.job.StopReason
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ConcurrentHashMap

/** What the Convert tab shows of the running item (in-process; the database holds durable state). */
data class LiveProgress(
    val itemId: Long,
    val progress: JobProgress,
    /** Wall time of this run, ms. */
    val elapsedMs: Long,
    /** Output frames per second, smoothed. */
    val fps: Double,
)

/**
 * Starts conversions as unique WorkManager work per item, carries Pause and Cancel requests to the
 * running job (honoured at its next pair, through a checkpoint), and publishes progress.
 */
object ConvertController {
    const val CHANNEL = "convert"
    const val ACTION_PAUSE = "app.softfog.amvc.PAUSE"
    const val ACTION_CANCEL = "app.softfog.amvc.CANCEL"
    const val EXTRA_ITEM = "item"
    const val CANCELLED = "cancelled: Resume or Discard"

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
        dao.updateItem(
            if (reason == StopReason.CANCEL) item.copy(state = ItemState.CANCELLED.name, reason = CANCELLED)
            else item.copy(state = ItemState.PAUSED.name, reason = "paused"),
        )
        changed()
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

    /** The ongoing notification: progress, Pause and Cancel. */
    fun notification(context: Context, itemId: Long, title: String, text: String, done: Long, total: Long, ongoing: Boolean) =
        NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setContentIntent(
                PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE),
            )
            .apply {
                if (ongoing) {
                    setProgress(total.coerceIn(1, Int.MAX_VALUE.toLong()).toInt(), done.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), total <= 0)
                    addAction(0, "Pause", action(context, ACTION_PAUSE, itemId))
                    addAction(0, "Cancel", action(context, ACTION_CANCEL, itemId))
                }
            }
            .build()

    private fun action(context: Context, action: String, itemId: Long): PendingIntent =
        PendingIntent.getBroadcast(
            context, (itemId * 2 + if (action == ACTION_PAUSE) 0 else 1).toInt(),
            Intent(context, ConvertActionReceiver::class.java).setAction(action).putExtra(EXTRA_ITEM, itemId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

}

/** Notification actions: Pause and Cancel stop at the next pair through a checkpoint. */
class ConvertActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getLongExtra(ConvertController.EXTRA_ITEM, -1)
        val reason = when (intent.action) {
            ConvertController.ACTION_PAUSE -> StopReason.PAUSE
            ConvertController.ACTION_CANCEL -> StopReason.CANCEL
            else -> return
        }
        val pending = goAsync()
        Thread {
            try {
                ConvertController.stop(context.applicationContext, id, reason)
            } finally {
                pending.finish()
            }
        }.start()
    }
}
