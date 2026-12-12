package com.example.meowmba.core.flow.watch

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.example.meowmba.MainActivity
import com.example.meowmba.R
import com.example.meowmba.core.flow.Urgency
import com.example.meowmba.core.flow.delivery.AndroidFlowNotifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/**
 * When proactive Flow runs without the app open.
 *
 * - [PERIODIC]: hourly, so sources that only answer when asked are still read and a missed
 *   follow-up is caught. WorkManager keeps it across process death and reboot.
 * - [FOLLOW_UP]: one job at the earliest stored follow-up time. Replaced whenever that time moves.
 * - [SOON]: a catch-up shortly after any process start.
 *
 * Unique names mean two runs of the same kind never overlap; a failed run backs off and retries.
 * Android limits apply: Doze can delay a job to its next maintenance window, and a force-stop
 * cancels all of an app's jobs until the user opens it again (after which [SOON] catches up).
 */
object FlowCheckScheduler {
    const val PERIODIC = "flow-watch-periodic"
    const val FOLLOW_UP = "flow-watch-follow-up"
    const val SOON = "flow-watch-soon"
    const val KEY_TRIGGER = "trigger"
    private const val PERIOD_MINUTES = 60L

    fun ensurePeriodic(context: Context) {
        val request = PeriodicWorkRequestBuilder<FlowCheckWorker>(PERIOD_MINUTES, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 2, TimeUnit.MINUTES)
            .setInputData(workDataOf(KEY_TRIGGER to "scheduled"))
            .addTag(PERIODIC).build()
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    fun followUpAt(context: Context, at: Long, now: Long) {
        val request = OneTimeWorkRequestBuilder<FlowCheckWorker>()
            .setInitialDelay((at - now).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .setInputData(workDataOf(KEY_TRIGGER to "follow-up"))
            .addTag(FOLLOW_UP).build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(FOLLOW_UP, ExistingWorkPolicy.REPLACE, request)
    }

    fun cancelFollowUp(context: Context) { WorkManager.getInstance(context.applicationContext).cancelUniqueWork(FOLLOW_UP) }

    fun runSoon(context: Context, trigger: String, delaySeconds: Long = 10) {
        val request = OneTimeWorkRequestBuilder<FlowCheckWorker>()
            .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .setInputData(workDataOf(KEY_TRIGGER to trigger))
            .addTag(SOON).build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(SOON, ExistingWorkPolicy.KEEP, request)
    }
}

/** The real background check. Starts here: `doWork` → [FlowWatchCenter.runCheck]. */
class FlowCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val trigger = inputData.getString(FlowCheckScheduler.KEY_TRIGGER) ?: "scheduled"
        val result = runCatching { FlowWatchCenter.runCheck(applicationContext, trigger) }.getOrElse {
            // Being replaced by a newer follow-up job is normal, not a failure.
            if (it is kotlinx.coroutines.CancellationException) throw it
            android.util.Log.w(FlowWatchCenter.TAG, "check failed: ${it.javaClass.simpleName}")
            return if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()
        }
        // A source that is only temporarily unreadable is worth another try, a bounded number of times.
        return if (result.retry && runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.success()
    }

    private companion object { const val MAX_ATTEMPTS = 4 }
}

/**
 * Posts a saved update as a system notification on Flow's existing channel, so the user's Android
 * settings for Flow interruptions apply to it too. Tapping opens Flow with that entry's details unfolded.
 */
class FlowUpdateNotifier(private val context: Context) {
    private val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun ensureChannel() {
        nm.createNotificationChannel(
            NotificationChannel(AndroidFlowNotifier.CHANNEL_ID, "Meow Flow interruptions", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Things that can't wait, within the limits you set in Meow Flow"
            })
    }

    /** False when Android would not show it (permission off); the entry is in Flow either way. */
    fun post(entry: FlowEntry): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) return false
        ensureChannel()
        val open = PendingIntent.getActivity(context, entry.id.hashCode(),
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                data = android.net.Uri.parse("meow-flow://entry/" + android.net.Uri.encode(entry.id))
                putExtra(AndroidFlowNotifier.EXTRA_OPEN_FLOW, entry.id)
                putExtra(EXTRA_OPEN_ENTRY, entry.id)
            }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val later = PendingIntent.getBroadcast(context, entry.id.hashCode(),
            Intent(context, FlowUpdateActionReceiver::class.java).putExtra(EXTRA_OPEN_ENTRY, entry.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(context, AndroidFlowNotifier.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(entry.title)
            .setContentText(entry.summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(entry.summary))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(if (entry.urgency == Urgency.URGENT) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .setWhen(entry.createdAt).setShowWhen(true)
            .setAutoCancel(true)
            .setContentIntent(open)
            .addAction(0, "Later", later)
            .build()
        return try { nm.notify(TAG, id(entry.id), n); true } catch (_: SecurityException) { false }
    }

    fun cancel(entryId: String) = nm.cancel(TAG, id(entryId))

    private fun id(entryId: String) = entryId.hashCode()

    companion object {
        const val EXTRA_OPEN_ENTRY = "meow_flow_entry"
        const val TAG = "flow-update"
    }
}

/** "Later" on an update notification: snooze that matter for an hour. Works with no UI running. */
class FlowUpdateActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(FlowUpdateNotifier.EXTRA_OPEN_ENTRY) ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val app = context.applicationContext
                FlowWatchCenter.parts(app).store.entry(id)?.let { FlowWatchCenter.later(app, it) }
            } finally { pending.finish() }
        }
    }
}
