package io.github.tsutsu3.pi_hole_client.widget.bypass

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.tsutsu3.pi_hole_client.widget.WidgetConstants
import io.github.tsutsu3.pi_hole_client.widget.WidgetUpdateHelper
import io.github.tsutsu3.pi_hole_client.widget.data.DeviceBypassPrefs
import io.github.tsutsu3.pi_hole_client.widget.data.WidgetPrefs
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Puts the devices back on blocking when a per-device disable ends.
 *
 * Pi-hole has no timer for this, so the phone does it: an exact alarm at the
 * end time (also with the screen off), plus a WorkManager job as a backup
 * that survives reboots and retries while Pi-hole can't be reached.
 */
object DeviceRestore {

    private const val WORK_PREFIX = "device_restore_"
    private const val RESTORE_TIMEOUT_MS = 9_000L

    /** Schedules the restore for [expiresAtMs]; nothing to do for 0 (no end). */
    fun schedule(context: Context, serverId: String, expiresAtMs: Long) {
        if (expiresAtMs <= 0L) return
        val delayMs = (expiresAtMs - System.currentTimeMillis()).coerceAtLeast(0L)
        enqueue(context, serverId, delayMs)
        setAlarm(context, serverId, expiresAtMs)
    }

    internal fun setAlarm(context: Context, serverId: String, expiresAtMs: Long) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val intent = alarmIntent(context, serverId)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()) {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, expiresAtMs, intent)
        } else {
            // Without the exact-alarm permission: may come a few minutes late.
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, expiresAtMs, intent)
        }
    }

    /** Cancels a scheduled restore (the devices were put back by hand). */
    fun cancel(context: Context, serverId: String) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_PREFIX + serverId)
        cancelAlarm(context, serverId)
    }

    internal fun cancelAlarm(context: Context, serverId: String) {
        context.getSystemService(AlarmManager::class.java)?.cancel(alarmIntent(context, serverId))
    }

    /** Restores now any disable whose time is up (e.g. the phone was off). */
    fun restoreOverdue(context: Context) {
        val prefs = DeviceBypassPrefs.getInstance(context)
        prefs.activeServerIds()
            .filter { prefs.getActive(it)?.isOverdue() == true }
            .forEach { enqueue(context, it, 0L) }
    }

    private fun enqueue(context: Context, serverId: String, delayMs: Long) {
        val request = OneTimeWorkRequestBuilder<DeviceRestoreWorker>()
            .setInputData(workDataOf(WidgetConstants.EXTRA_SERVER_ID to serverId))
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(WORK_PREFIX + serverId, ExistingWorkPolicy.REPLACE, request)
    }

    private fun alarmIntent(context: Context, serverId: String): PendingIntent {
        val intent = Intent(context, DeviceRestoreReceiver::class.java)
            .putExtra(WidgetConstants.EXTRA_SERVER_ID, serverId)
        return PendingIntent.getBroadcast(
            context,
            serverId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /**
     * Restores [serverId] if its disable is over. Returns the result, or null
     * when there was nothing to do.
     */
    internal fun restoreIfDue(context: Context, serverId: String): BypassResult? {
        val active = DeviceBypassPrefs.getInstance(context).getActive(serverId) ?: return null
        if (!active.isOverdue()) return null
        val bypass = DeviceBypass.forServer(context, serverId) ?: return BypassResult.AUTH
        val result = bypass.restore()
        if (result == BypassResult.AUTH) {
            WidgetPrefs.getInstance(context).invalidateSidIfCurrent(serverId, bypass.usedSid)
        }
        if (result == BypassResult.OK) {
            WidgetUpdateHelper.refreshWidgetsForServer(context, serverId)
        }
        return result
    }

    internal fun runWithTimeout(context: Context, serverId: String, onDone: (BypassResult?) -> Unit) {
        CoroutineScope(Dispatchers.IO).launch {
            val result = withTimeoutOrNull(RESTORE_TIMEOUT_MS) { restoreIfDue(context, serverId) }
            onDone(result)
        }
    }
}

/** Alarm at the end of a per-device disable. */
class DeviceRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val serverId = intent.getStringExtra(WidgetConstants.EXTRA_SERVER_ID) ?: return
        val appContext = context.applicationContext
        val pending = goAsync()
        // The alarm briefly lets the app use the network even in Doze: try now,
        // and leave it to the backup job if it doesn't work.
        DeviceRestore.runWithTimeout(appContext, serverId) { result ->
            if (result != null && result != BypassResult.OK) {
                DeviceRestore.restoreOverdue(appContext)
            }
            pending.finish()
        }
    }
}

/** Backup restore: runs at the end time, after reboots, and retries. */
class DeviceRestoreWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val serverId = inputData.getString(WidgetConstants.EXTRA_SERVER_ID) ?: return Result.failure()
        val result = withContext(Dispatchers.IO) { DeviceRestore.restoreIfDue(applicationContext, serverId) }
        return when (result) {
            null, BypassResult.OK -> Result.success()
            // Try again later; the app also retries when it gets a new session.
            BypassResult.AUTH, BypassResult.UNREACHABLE, BypassResult.FAILED -> Result.retry()
        }
    }
}
