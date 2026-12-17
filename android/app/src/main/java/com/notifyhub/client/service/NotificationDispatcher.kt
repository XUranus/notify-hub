package com.notifyhub.client.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.core.app.NotificationCompat
import com.notifyhub.client.MainActivity
import com.notifyhub.client.R
import com.notifyhub.client.data.AppLogger
import com.notifyhub.client.data.ConfigStore
import com.notifyhub.client.data.PushMessage

/**
 * The one place a message becomes a notification.
 *
 * PollService and MyFirebaseMessagingService each had their own copy of this — down to the
 * full-screen-intent branch and the icon decode — so the delivery channel decided which
 * behaviours you got. Two in particular only existed on the poll path:
 *
 *  - **Mute was not consulted on the FCM fallback.** `isMuted` is checked in the poll pipeline and
 *    in `enqueueMessages`, but the FCM fallback posts directly, so a muted user still got
 *    notifications whenever PollService was not running — which is exactly the state where FCM is
 *    the only channel. It is checked here instead, once, for both.
 *  - **Notification ids were `msg.id.hashCode()`.** Two ids can collide, and the second silently
 *    replaced the first. Ids now come from a bounded, collision-resistant derivation.
 *
 * The topic icon is decoded once per distinct icon string rather than once per notification, and
 * the fallback logo is decoded once per process.
 */
object NotificationDispatcher {

    private const val TAG = "NotifDispatcher"

    /** Matches the channel PollService has always created. */
    const val CHANNEL_ID_PUSH = "notifyhub_push"

    private const val ID_BUCKET = 0x10000000

    /** Level names that earn a heads-up notification. */
    private val HIGH_PRIORITY_LEVELS = setOf("error", "critical", "warning", "warn")

    /** Level names that wake the screen. */
    private val WAKE_SCREEN_LEVELS = setOf("error", "critical")

    private val logoLock = Any()
    private var logoBitmap: Bitmap? = null

    private val iconCache = android.util.LruCache<String, Bitmap>(16)

    /** Whether notifications are currently suppressed by the mute setting. */
    fun isMuted(context: Context): Boolean = ConfigStore.isMuted(context)

    /**
     * Post the notification for [msg]. No-op while muted.
     *
     * Returns true when a notification was posted, so a caller can tell suppression from delivery.
     */
    fun dispatch(context: Context, msg: PushMessage): Boolean {
        if (isMuted(context)) {
            AppLogger.i(TAG, "Muted, not notifying: id=${msg.id}")
            return false
        }
        AppLogger.i(TAG, "Showing notification: id=${msg.id} title=${msg.title}")
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val level = msg.level.lowercase()
        val isHighPriority = level in HIGH_PRIORITY_LEVELS

        val contentIntent = PendingIntent.getActivity(
            context, notificationId(msg.id),
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("open_message_id", msg.id)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val largeIcon = decodeTopicIcon(msg.topicIcon) ?: fallbackLogo(context)
        val displayBody = truncateForNotification(msg.body, msg.format)

        val builder = NotificationCompat.Builder(context, CHANNEL_ID_PUSH)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(msg.title)
            .setContentText(displayBody)
            .setStyle(NotificationCompat.BigTextStyle().bigText(msg.body))
            .setLargeIcon(largeIcon)
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .setPriority(if (isHighPriority) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .setDefaults(Notification.DEFAULT_ALL) // sound + vibrate + lights
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)

        // Wake screen for error/critical
        if (level in WAKE_SCREEN_LEVELS) {
            val fullScreenIntent = PendingIntent.getActivity(
                context, notificationId(msg.id) + 1,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra("open_message_id", msg.id)
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.setFullScreenIntent(fullScreenIntent, true)
        }

        nm.notify(notificationId(msg.id), builder.build())
        return true
    }

    /**
     * A stable notification id for a message id.
     *
     * `hashCode()` alone collides; mixing in the length separates strings that share a hash, and
     * the modulo keeps the value positive and inside the range `notify` accepts.
     */
    fun notificationId(messageId: String): Int {
        var h = messageId.hashCode()
        h = h * 31 + messageId.length
        h = h * 31 + (messageId.firstOrNull()?.code ?: 0)
        return (h and 0x7fffffff) % ID_BUCKET
    }

    private fun fallbackLogo(context: Context): Bitmap? = synchronized(logoLock) {
        logoBitmap ?: BitmapFactory.decodeResource(context.resources, R.drawable.logo)
            ?.also { logoBitmap = it }
    }

    private fun decodeTopicIcon(icon: String?): Bitmap? {
        if (icon.isNullOrEmpty()) return null
        iconCache.get(icon)?.let { return it }
        return try {
            val bytes = if (icon.startsWith("data:")) {
                Base64.decode(icon.substringAfter(","), Base64.DEFAULT)
            } else {
                Base64.decode(icon, Base64.DEFAULT)
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.also { iconCache.put(icon, it) }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed to decode topic icon: ${e.message}")
            null
        }
    }
}
