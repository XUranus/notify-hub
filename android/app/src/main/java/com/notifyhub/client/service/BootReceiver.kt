package com.notifyhub.client.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.notifyhub.client.data.AppLogger
import com.notifyhub.client.data.ConfigStore

class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BootReceiver"
        private const val CHANNEL_ID = "notifyhub_keepalive"
    }

    override fun onReceive(context: Context, intent: Intent) {
        AppLogger.d(TAG, "Received intent: ${intent.action}")
        // BOOT_COMPLETED and LOCKED_BOOT_COMPLETED are both accepted: a direct-boot-aware app can
        // start earlier, but the plain one is what the manifest declares.
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED
        ) {
            return
        }

        AppLogger.d(TAG, "Boot completed, checking if polling should start")
        val keepAliveEnabled = ConfigStore.isKeepAliveEnabled(context)
        val bootEnabled = ConfigStore.isKeepAliveBootEnabled(context)
        val configured = ConfigStore.isConfigured(context)
        AppLogger.d(TAG, "keepAlive=$keepAliveEnabled, boot=$bootEnabled, configured=$configured")

        if (!(keepAliveEnabled && bootEnabled && configured)) return

        // BOOT_COMPLETED is one of the platform's own exemptions for starting a foreground
        // service from the background, so this path works on Android 12+ where an ordinary
        // background start would be refused. A failure is reported rather than swallowed, since
        // a silent failure here means no notifications until the user opens the app.
        val serviceIntent = Intent(context, PollService::class.java).apply {
            action = PollService.ACTION_START
        }
        try {
            context.startForegroundService(serviceIntent)
            AppLogger.i(TAG, "PollService started on boot")
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed to start PollService on boot", e)
            // Tell the user rather than leaving them to notice the silence.
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    nm.createNotificationChannel(
                        android.app.NotificationChannel(
                            CHANNEL_ID,
                            com.notifyhub.client.data.I18n["keepalive_channel"],
                            android.app.NotificationManager.IMPORTANCE_LOW
                        ).apply { setShowBadge(false) }
                    )
                }
                val openIntent = android.app.PendingIntent.getActivity(
                    context,
                    1003,
                    Intent(context, com.notifyhub.client.MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    },
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
                )
                nm.notify(
                    1003,
                    androidx.core.app.NotificationCompat.Builder(context, CHANNEL_ID)
                        .setSmallIcon(com.notifyhub.client.R.drawable.ic_notification)
                        .setContentTitle(com.notifyhub.client.data.I18n["keepalive_title"])
                        .setContentText(com.notifyhub.client.data.I18n["keepalive_body"])
                        .setContentIntent(openIntent)
                        .setAutoCancel(true)
                        .setPriority(androidx.core.app.NotificationCompat.PRIORITY_LOW)
                        .build()
                )
            } catch (notifyError: Exception) {
                AppLogger.e(TAG, "Could not notify about the failed boot start", notifyError)
            }
        }
    }
}
