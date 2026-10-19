package com.notifyhub.client.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.notifyhub.client.MainActivity
import com.notifyhub.client.data.AppLogger
import com.notifyhub.client.data.ConfigStore
import java.util.concurrent.TimeUnit

/**
 * Periodic worker that checks if PollService is alive and restarts it if needed.
 * Runs every 15 minutes (minimum interval for PeriodicWorkRequest).
 */
class KeepAliveWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        private const val TAG = "KeepAliveWorker"
        private const val WORK_NAME = "notifyhub_keepalive"
        private const val CHANNEL_ID = "notifyhub_keepalive"
        private const val RESTART_REQUEST_ID = 1002

        /**
         * Enqueue the periodic keep-alive work.
         * Uses KEEP policy so a new request replaces any existing one.
         */
        fun enqueue(context: Context) {
            val request = PeriodicWorkRequestBuilder<KeepAliveWorker>(
                15, TimeUnit.MINUTES
            ).build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
            AppLogger.d(TAG, "Keep-alive worker enqueued (15min interval)")
        }

        /**
         * Cancel the periodic keep-alive work.
         */
        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
            AppLogger.d(TAG, "Keep-alive worker cancelled")
        }
    }

    override suspend fun doWork(): Result {
        AppLogger.d(TAG, "Keep-alive check running...")

        // Check if master switch is enabled
        if (!ConfigStore.isKeepAliveEnabled(applicationContext)) {
            AppLogger.d(TAG, "Keep-alive master switch is OFF, skipping")
            return Result.success()
        }

        // Check if service auto-restart is enabled
        if (!ConfigStore.isKeepAliveServiceRestartEnabled(applicationContext)) {
            AppLogger.d(TAG, "Service restart keep-alive is OFF, skipping")
            return Result.success()
        }

        // Check if app is configured
        if (!ConfigStore.isConfigured(applicationContext)) {
            AppLogger.d(TAG, "App not configured, skipping")
            return Result.success()
        }

        // Already alive? Nothing to do, and no exception risk.
        if (PollService.isRunning) {
            AppLogger.d(TAG, "PollService already running, nothing to do")
            return Result.success()
        }

        // Bring the service back.
        //
        // Starting a foreground service from the background is refused from Android 12 onward
        // (ForegroundServiceStartNotAllowedException), so the direct start this used to attempt
        // threw, was caught and logged, and the worker still returned success — leaving WorkManager
        // with no reason to retry and the whole strategy inert on modern Android.
        //
        // A full-screen intent notification is one of the platform's own exemptions for starting a
        // foreground service from the background, so ask the user to tap it. When that is not
        // permitted either, fall back to a direct start and report a genuine failure so WorkManager
        // retries with its own backoff.
        return try {
            postRestartRequest()
            Result.success()
        } catch (e: Exception) {
            AppLogger.w(TAG, "Could not post the restart request (${e.message}); trying a direct start")
            try {
                val intent = Intent(applicationContext, PollService::class.java).apply {
                    action = PollService.ACTION_START
                }
                applicationContext.startForegroundService(intent)
                AppLogger.d(TAG, "Keep-alive: PollService start requested directly")
                Result.success()
            } catch (e2: Exception) {
                // A real failure: let WorkManager retry rather than reporting a success that
                // hides a service which never came back.
                AppLogger.e(TAG, "Keep-alive: could not start PollService", e2)
                Result.retry()
            }
        }
    }

    /**
     * Post a notification whose tap starts the service, which is a permitted route from the
     * background on Android 12+ where a direct start is not.
     */
    private fun postRestartRequest() {
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(nm)

        val openIntent = PendingIntent.getActivity(
            applicationContext,
            RESTART_REQUEST_ID,
            Intent(applicationContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = androidx.core.app.NotificationCompat
            .Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(com.notifyhub.client.R.drawable.ic_notification)
            .setContentTitle(com.notifyhub.client.data.I18n["keepalive_title"])
            .setContentText(com.notifyhub.client.data.I18n["keepalive_body"])
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_LOW)
            .build()

        nm.notify(RESTART_REQUEST_ID, notification)
    }

    private fun ensureChannel(nm: NotificationManager) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    com.notifyhub.client.data.I18n["keepalive_channel"],
                    NotificationManager.IMPORTANCE_LOW
                ).apply { setShowBadge(false) }
            )
        }
    }
}
