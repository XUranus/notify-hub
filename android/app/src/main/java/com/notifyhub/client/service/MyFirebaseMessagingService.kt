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
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.notifyhub.client.MainActivity
import com.notifyhub.client.R
import com.notifyhub.client.data.AppLogger
import com.notifyhub.client.data.ConfigStore
import com.notifyhub.client.data.MessageStore
import com.notifyhub.client.data.ApiClient
import com.notifyhub.client.data.PushMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Firebase Cloud Messaging service.
 * Receives FCM data messages and displays local notifications directly.
 * This is the primary push delivery channel — the app also relies on
 * SSE/WS/Poll for reliable message delivery and acknowledgment.
 */
class MyFirebaseMessagingService : FirebaseMessagingService() {

    companion object {
        private const val TAG = "FCMService"
        private const val CHANNEL_ID_PUSH = "notifyhub_push"
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /**
     * Called when a new FCM registration token is generated.
     *
     * Delegates to FcmSync: uploads the fresh token when FCM is enabled, and clears the
     * server-side one when disabled — a rotation would otherwise resurrect server pushes
     * for a user who turned FCM off (the old flow uploaded unconditionally).
     */
    override fun onNewToken(token: String) {
        AppLogger.d(TAG, "FCM token refreshed")
        // Upload the token Firebase just issued, rather than re-fetching it: the fetch can still
        // return the previous token and lose the rotation.
        FcmSync.onTokenRefreshed(this, token)
    }

    /**
     * Called when an FCM data message is received.
     * Displays a local notification directly from the data payload.
     */
    override fun onMessageReceived(message: RemoteMessage) {
        AppLogger.d(TAG, "FCM message received from: ${message.from}")

        // No active account must mean no notifications. Checking only the FCM toggle let the
        // account the user had just logged out of keep displaying messages until reconfigured.
        val config = ConfigStore.load(this)
        if (config.jwtToken.isBlank() || config.serverUrl.isBlank()) {
            AppLogger.i(TAG, "No active account, ignoring FCM message")
            return
        }

        if (!ConfigStore.isFcmEnabled(this)) {
            AppLogger.i(TAG, "FCM disabled in settings, ignoring message")
            return
        }

        val data = message.data
        if (data.isEmpty()) {
            AppLogger.w(TAG, "FCM message has no data payload")
            return
        }

        AppLogger.d(TAG, "FCM data keys: ${data.keys}")

        val msgId = data["id"] ?: return
        // The server addresses a specific client registration. A payload for a different uuid
        // belongs to the account this device has since left (or an older registration); showing
        // it would mix one account's messages into another's.
        val payloadUuid = data["clientUuid"]
        if (!payloadUuid.isNullOrBlank() && payloadUuid != config.clientUuid) {
            AppLogger.w(TAG, "Ignoring FCM message for a different client registration")
            return
        }
        val title = data["title"] ?: "NotifyHub"
        val body = data["body"] ?: ""
        val level = data["level"] ?: "info"
        val tags = data["tags"]
        val url = data["url"]
        val attachment = data["attachment"]
        val format = data["format"] ?: "text"
        val topicId = data["topicId"]
        val topicName = data["topicName"]
        val topicDisplayName = data["topicDisplayName"]
        val topicDescription = data["topicDescription"]
        val topicIcon = data["topicIcon"]
        // The server's send time, which is what the list should show. Falls back to now only if an
        // older server omits it, so the message still appears.
        val createdAt = data["createdAt"]
        val priority = data["priority"]?.toIntOrNull() ?: 0

        // Save to local database and always ACK to prevent server retries
        scope.launch {
            try {
                val pushMsg = PushMessage(
                    id = msgId,
                    clientUuid = payloadUuid?.takeIf { it.isNotBlank() } ?: config.clientUuid,
                    title = title,
                    body = body,
                    level = level,
                    delivered = true,
                    priority = priority,
                    tags = tags,
                    url = url,
                    attachment = attachment,
                    format = format,
                    topicId = topicId,
                    topicName = topicName,
                    topicDisplayName = topicDisplayName,
                    topicDescription = topicDescription,
                    topicIcon = topicIcon,
                    // The server's send time. This used to be the device's local wall clock
                    // formatted with a 'T'-separated pattern and no zone, which the store then read
                    // as UTC — shifting every FCM message by the device's offset.
                    createdAt = createdAt ?: java.time.OffsetDateTime.now().toString()
                )
                val newMessages = MessageStore.save(this@MyFirebaseMessagingService, listOf(pushMsg))
                AppLogger.d(TAG, "FCM message saved: $msgId (${newMessages.size} new)")

                // Always ack to prevent server from retrying FCM delivery (L3 fix)
                if (config.jwtToken.isNotBlank() && config.serverUrl.isNotBlank()) {
                    val api = ApiClient(config.serverUrl, config.jwtToken)
                    if (!api.ack(config.clientUuid, listOf(msgId))) {
                        AppLogger.e(TAG, "FCM ack failed", null)
                    }
                }

                // M3: Delegate to PollService's debounce pipeline if running,
                // otherwise show notification directly as fallback. Both only for messages
                // save() considered new: SSE often delivers the same push id milliseconds
                // apart, and enqueueing the raw message double-notifies (the debounce
                // pipeline trusts its callers to pre-filter duplicates).
                if (newMessages.isEmpty()) {
                    AppLogger.d(TAG, "FCM message was a duplicate, nothing to notify")
                } else if (PollService.enqueueMessages(newMessages)) {
                    AppLogger.d(TAG, "PollService is running, enqueued message into debounce pipeline")
                } else {
                    // The service may stop between isRunning and the enqueue; the old code checked
                    // only isRunning and then silently dropped the message when the instance had
                    // already gone, so no notification appeared at all.
                    AppLogger.d(TAG, "PollService not accepting messages, dispatching directly")
                    for (msg in newMessages) {
                        NotificationDispatcher.dispatch(this@MyFirebaseMessagingService, msg)
                    }
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to save FCM message", e)
            }
        }
    }
}
