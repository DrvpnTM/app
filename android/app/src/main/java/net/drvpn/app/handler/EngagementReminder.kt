package net.drvpn.app.handler

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.multiprocess.RemoteWorkManager
import net.drvpn.app.AngApplication
import net.drvpn.app.AppConfig
import net.drvpn.app.R
import net.drvpn.app.enums.NotificationChannelType
import net.drvpn.app.helper.NotificationHelper
import net.drvpn.app.ui.main.MainActivity
import net.drvpn.app.util.LogUtil
import java.util.concurrent.TimeUnit

/**
 * Reminds installed users who have not connected for over a week to come back.
 *
 * - [recordConnect] stamps the last successful connection and clears any pending-reminder marker.
 * - [ensureInstallRecorded] remembers when the app was first opened, so a user who installs but
 *   never connects is still reminded a week later.
 * - [schedule] enqueues a daily [ReminderTask] that fires a single notification when the user has
 *   been idle for more than a week, at most once per week.
 *
 * All state lives in MMKV (multi-process), so the worker (which runs in the ":bg" process) sees the
 * same values the UI process writes.
 */
object EngagementReminder {

    private val WEEK_MS = TimeUnit.DAYS.toMillis(7)

    /** Record that the user just reached the connected state. Safe to call from the UI process. */
    fun recordConnect() {
        MmkvManager.encodeSettings(AppConfig.PREF_DRVPN_LAST_CONNECT_AT, System.currentTimeMillis().toString())
        // Reset the throttle so a future idle streak can notify again.
        MmkvManager.encodeSettings(AppConfig.PREF_DRVPN_REMINDER_NOTIFIED_AT, "")
    }

    /** Stamp the install time once, the first time the app runs. */
    fun ensureInstallRecorded() {
        val existing = MmkvManager.decodeSettingsString(AppConfig.PREF_DRVPN_INSTALL_AT)?.toLongOrNull()
        if (existing == null || existing <= 0L) {
            MmkvManager.encodeSettings(AppConfig.PREF_DRVPN_INSTALL_AT, System.currentTimeMillis().toString())
        }
    }

    /** Enqueue the daily inactivity check. KEEP so it survives app restarts without resetting. */
    fun schedule(context: Context = AngApplication.application) {
        val request = PeriodicWorkRequestBuilder<ReminderTask>(1, TimeUnit.DAYS)
            .setConstraints(Constraints.Builder().build())
            .setInitialDelay(1, TimeUnit.DAYS)
            .addTag(AppConfig.INACTIVITY_REMINDER_TASK_NAME)
            .build()

        RemoteWorkManager.getInstance(context).enqueueUniquePeriodicWork(
            AppConfig.INACTIVITY_REMINDER_TASK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }

    private fun showReminder(context: Context) {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val openApp = PendingIntent.getActivity(
            context,
            NotificationChannelType.ENGAGEMENT_REMINDER.notificationId,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            flags
        )

        NotificationHelper.ensureNotificationChannel(
            context = context,
            channelId = NotificationChannelType.ENGAGEMENT_REMINDER.channelId,
            channelNameRes = NotificationChannelType.ENGAGEMENT_REMINDER.channelNameRes,
            importance = NotificationManager.IMPORTANCE_DEFAULT,
        )

        val notification = NotificationCompat.Builder(context, NotificationChannelType.ENGAGEMENT_REMINDER.channelId)
            .setSmallIcon(R.drawable.ic_stat_name)
            .setContentTitle(context.getString(R.string.reminder_inactive_title))
            .setContentText(context.getString(R.string.reminder_inactive_text))
            .setStyle(NotificationCompat.BigTextStyle().bigText(context.getString(R.string.reminder_inactive_text)))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(openApp)
            .build()

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NotificationChannelType.ENGAGEMENT_REMINDER.notificationId, notification)
    }

    class ReminderTask(context: Context, params: WorkerParameters) :
        CoroutineWorker(context, params) {

        @SuppressLint("MissingPermission")
        override suspend fun doWork(): Result {
            if (MmkvManager.decodeSettingsBool(AppConfig.PREF_DRVPN_INACTIVITY_REMINDER, true) != true) {
                return Result.success()
            }

            // Currently connected? PREF_DRVPN_CONNECTED_AT holds a positive timestamp while a session
            // is live and is cleared to "" on disconnect.
            val connectedNow = MmkvManager.decodeSettingsString(AppConfig.PREF_DRVPN_CONNECTED_AT)
                ?.toLongOrNull()?.let { it > 0L } == true
            if (connectedNow) return Result.success()

            val now = System.currentTimeMillis()
            val lastConnect = MmkvManager.decodeSettingsString(AppConfig.PREF_DRVPN_LAST_CONNECT_AT)?.toLongOrNull() ?: 0L
            val installAt = MmkvManager.decodeSettingsString(AppConfig.PREF_DRVPN_INSTALL_AT)?.toLongOrNull() ?: 0L
            // Idle is measured from the last connection, or from install if they never connected.
            val reference = if (lastConnect > 0L) lastConnect else installAt
            if (reference <= 0L) return Result.success()

            if (now - reference < WEEK_MS) return Result.success()

            // Throttle: at most one reminder per week.
            val notifiedAt = MmkvManager.decodeSettingsString(AppConfig.PREF_DRVPN_REMINDER_NOTIFIED_AT)?.toLongOrNull() ?: 0L
            if (notifiedAt > 0L && now - notifiedAt < WEEK_MS) return Result.success()

            LogUtil.i(AppConfig.TAG, "EngagementReminder: idle ${(now - reference) / 86_400_000L}d, notifying")
            showReminder(applicationContext)
            MmkvManager.encodeSettings(AppConfig.PREF_DRVPN_REMINDER_NOTIFIED_AT, now.toString())
            return Result.success()
        }
    }
}
