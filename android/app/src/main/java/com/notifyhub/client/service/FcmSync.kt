package com.notifyhub.client.service

import android.content.Context
import com.google.firebase.messaging.FirebaseMessaging
import com.notifyhub.client.data.ApiClient
import com.notifyhub.client.data.AppLogger
import com.notifyhub.client.data.ConfigStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Keeps the server's stored FCM token in line with the FCM setting.
 *
 * The server's register upsert treats an omitted fcmToken as "keep whatever is stored" and
 * an explicit empty string as "clear it" — so pushing the preference here is what makes the
 * settings toggle take effect immediately, instead of at the next service restart (and for
 * "off", never, since the old token survived every re-register). Register is an upsert and
 * does not touch the push backlog, so this is safe to run while SSE/WS/Poll are delivering.
 */
object FcmSync {
    private const val TAG = "FcmSync"

    // Same ceiling as the settings dropdown's most patient option; this runs off the UI
    // thread and off the service's connection scope, so a slow fetch stalls nothing else.
    private const val TOKEN_TIMEOUT_MS = 5000L

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /**
     * Register with retries. This is a one-shot POST on a fresh connection: on networks with
     * a transparent HTTP proxy (observed returning intermittent 502s on new connections while
     * established ones stay healthy) a single attempt fails silently, leaving the server's
     * token diverged from the toggle. Retrying on the same client reuses the pooled
     * connection, which is exactly the path that works.
     */
    private suspend fun registerWithRetry(
        api: ApiClient,
        config: com.notifyhub.client.data.ClientConfig,
        fcmToken: String? = null,
        clearFcmToken: Boolean = false,
    ): Boolean {
        repeat(3) { attempt ->
            if (attempt > 0) delay(2000L)
            if (api.register(config.clientUuid, config.clientName, fcmToken, clearFcmToken)) return true
        }
        return false
    }

    /** Fire-and-forget: upload a token when FCM is enabled, clear the stored one when disabled. */
    fun syncNow(context: Context) {
        scope.launch {
            val appContext = context.applicationContext
            val config = ConfigStore.load(appContext)
            if (config.jwtToken.isBlank() || config.serverUrl.isBlank()) {
                AppLogger.w(TAG, "Cannot sync FCM state: not configured")
                return@launch
            }
            val api = ApiClient(config.serverUrl, config.jwtToken)
            if (ConfigStore.isFcmEnabled(appContext)) {
                enable(api, config)
            } else {
                disable(appContext, api, config)
            }
        }
    }

    private suspend fun enable(api: ApiClient, config: com.notifyhub.client.data.ClientConfig) {
        val token = try {
            withTimeoutOrNull(TOKEN_TIMEOUT_MS) { FirebaseMessaging.getInstance().token.await() }
        } catch (e: Exception) {
            AppLogger.w(TAG, "FCM token fetch failed (Firebase may be unconfigured): ${e.message}")
            null
        }
        if (token.isNullOrBlank()) {
            // No token to upload — leave the stored one alone rather than clearing it: the
            // user just asked for FCM, so removing it would be the opposite of the request.
            AppLogger.w(TAG, "No FCM token available, leaving server token unchanged")
            return
        }
        val ok = registerWithRetry(api, config, fcmToken = token)
        AppLogger.i(TAG, if (ok) "FCM token uploaded" else "FCM token upload failed")
    }

    private suspend fun disable(context: Context, api: ApiClient, config: com.notifyhub.client.data.ClientConfig) {
        // Delete the local token too, so FCM stops waking the process at all instead of
        // delivering messages the disabled-guard in MyFirebaseMessagingService discards.
        try {
            withTimeoutOrNull(TOKEN_TIMEOUT_MS) { FirebaseMessaging.getInstance().deleteToken().await() }
        } catch (e: Exception) {
            AppLogger.w(TAG, "FCM local token delete failed (continuing with server clear): ${e.message}")
        }
        val ok = registerWithRetry(api, config, clearFcmToken = true)
        AppLogger.i(TAG, if (ok) "Server FCM token cleared" else "Server FCM token clear failed")
    }
}
