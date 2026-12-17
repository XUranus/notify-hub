package com.notifyhub.client.service

import android.content.Context
import com.google.firebase.messaging.FirebaseMessaging
import com.notifyhub.client.data.ApiClient
import com.notifyhub.client.data.ApiClient.RegisterResult
import com.notifyhub.client.data.AppLogger
import com.notifyhub.client.data.ClientConfig
import com.notifyhub.client.data.ConfigStore
import com.notifyhub.client.data.DeviceId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

    private const val ATTEMPTS = 3
    private const val RETRY_DELAY_MS = 2000L

    /** Rounds for a manual toggle sync, which may need a fresh token from Firebase. */
    private const val SYNC_ATTEMPTS = 2

    // Same ceiling as the settings dropdown's most patient option; this runs off the UI
    // thread and off the service's connection scope, so a slow fetch stalls nothing else.
    private const val TOKEN_TIMEOUT_FALLBACK_MS = 5000L

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /**
     * Serializes every server-side token update.
     *
     * The settings toggle, an onNewToken rotation and PollService's startup registration used
     * to run as independent coroutines. With a quick on/off, the "on" could read the old
     * preference and upload a token after the "off" had already cleared it — leaving FCM
     * delivering to a device whose user had just disabled it.
     */
    private val mutex = Mutex()

    /**
     * Register with retries. This is a one-shot POST on a fresh connection: on networks with
     * a transparent HTTP proxy (observed returning intermittent 502s on new connections while
     * established ones stay healthy) a single attempt fails silently, leaving the server's
     * token diverged from the toggle. Retrying on the same client reuses the pooled
     * connection, which is exactly the path that works.
     */
    private suspend fun registerWithRetry(
        api: ApiClient,
        config: ClientConfig,
        fcmToken: String? = null,
        clearFcmToken: Boolean = false,
        deviceType: String? = null,
    ): RegisterResult {
        var last = RegisterResult.FAILED
        repeat(ATTEMPTS) { attempt ->
            if (attempt > 0) delay(RETRY_DELAY_MS)
            last = api.registerDetailed(config.clientUuid, config.clientName, fcmToken, clearFcmToken, deviceType)
            // FORBIDDEN and UNAUTHORIZED are answers, not transient failures: retrying the same
            // uuid/token cannot change them.
            if (last == RegisterResult.OK || last == RegisterResult.FORBIDDEN || last == RegisterResult.UNAUTHORIZED) {
                return last
            }
        }
        return last
    }

    private suspend fun fetchToken(context: Context): String? {
        val timeout = ConfigStore.getFcmTokenTimeout(context).coerceAtLeast(1000L)
        return try {
            withTimeoutOrNull(timeout) { FirebaseMessaging.getInstance().token.await() }
        } catch (e: Exception) {
            AppLogger.w(TAG, "FCM token fetch failed (Firebase may be unconfigured): ${e.message}")
            null
        }
    }

    /**
     * Apply the current FCM preference to the server. Must be called while holding [mutex].
     */
    private suspend fun syncLocked(
        context: Context,
        api: ApiClient,
        config: ClientConfig,
        deleteLocalTokenWhenDisabled: Boolean,
    ): RegisterResult {
        if (ConfigStore.isFcmEnabled(context)) {
            val token = fetchToken(context)
            if (token.isNullOrBlank()) {
                // No token to upload. Leave the stored one alone rather than clearing it: the
                // user just asked for FCM, so removing it would be the opposite of the request.
                AppLogger.w(TAG, "No FCM token available, leaving server token unchanged")
                return RegisterResult.FAILED
            }
            return registerWithRetry(api, config, fcmToken = token, deviceType = DeviceId.formFactor(context))
        }

        // Delete the local token too when this is the settings toggle, so FCM stops waking the
        // process at all instead of delivering messages the disabled-guard discards.
        if (deleteLocalTokenWhenDisabled) {
            try {
                val timeout = ConfigStore.getFcmTokenTimeout(context).coerceAtLeast(1000L)
                withTimeoutOrNull(timeout) { FirebaseMessaging.getInstance().deleteToken().await() }
            } catch (e: Exception) {
                AppLogger.w(TAG, "FCM local token delete failed (continuing with server clear): ${e.message}")
            }
        }
        return registerWithRetry(api, config, clearFcmToken = true, deviceType = DeviceId.formFactor(context))
    }

    /**
     * Register this install using the FCM preference in force at the moment the lock is taken,
     * rotating the client uuid once if the server says it belongs to another account.
     *
     * PollService calls this instead of doing its own registration, so a toggle that happens
     * while the service is starting cannot be overwritten by the service's older view of the
     * preference. Returns the config in force afterwards: the uuid may have changed.
     */
    suspend fun syncWithUuidRecovery(
        context: Context,
        config: ClientConfig,
        deleteLocalTokenWhenDisabled: Boolean = false,
    ): Pair<ClientConfig, RegisterResult> = mutex.withLock {
        syncWithUuidRecoveryLocked(context, config, deleteLocalTokenWhenDisabled)
    }

    /** Same as [syncWithUuidRecovery], for callers that already hold [mutex]. */
    private suspend fun syncWithUuidRecoveryLocked(
        context: Context,
        config: ClientConfig,
        deleteLocalTokenWhenDisabled: Boolean,
    ): Pair<ClientConfig, RegisterResult> {
        val appContext = context.applicationContext
        var effective = config
        var api = ApiClient(effective.serverUrl, effective.jwtToken)
        var result = syncLocked(appContext, api, effective, deleteLocalTokenWhenDisabled)

        if (result == RegisterResult.FORBIDDEN) {
            // The uuid was claimed by a previous account (or a reinstall preserved it). A fresh
            // uuid gives this account its own registration; the old row keeps its own token and
            // will be cleared by its owner's logout or by an FCM UNREGISTERED response.
            effective = effective.copy(clientUuid = ConfigStore.rotateClientUuid(appContext))
            api = ApiClient(effective.serverUrl, effective.jwtToken)
            result = syncLocked(appContext, api, effective, deleteLocalTokenWhenDisabled)
        }

        return effective to result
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
            var effective = config
            var result = RegisterResult.FAILED
            // Two rounds: enabling FCM right after disabling it forces Firebase to fetch a brand
            // new token, which can outlast the configured fetch timeout. One immediate failure
            // used to leave the UI showing "on" while the server held no token at all.
            for (attempt in 1..SYNC_ATTEMPTS) {
                if (attempt > 1) delay(RETRY_DELAY_MS)
                val outcome = mutex.withLock {
                    val current = ConfigStore.load(appContext)
                    // Logout/login may have replaced credentials while this coroutine waited for
                    // the lock; never re-register the old account with a stale captured config.
                    if (current.jwtToken.isBlank() ||
                        current.serverUrl.isBlank() ||
                        current.jwtToken != config.jwtToken ||
                        current.serverUrl != config.serverUrl
                    ) {
                        null
                    } else {
                        syncWithUuidRecoveryLocked(appContext, current, deleteLocalTokenWhenDisabled = true)
                    }
                }
                if (outcome == null) {
                    AppLogger.w(TAG, "FCM sync aborted: account changed while waiting")
                    return@launch
                }
                val (cfg, res) = outcome
                effective = cfg
                result = res
                if (res != RegisterResult.FAILED) break
            }
            val rotated = effective.clientUuid != config.clientUuid
            AppLogger.i(
                TAG,
                "FCM state synced (enabled=${ConfigStore.isFcmEnabled(appContext)}, " +
                    "uuid=${if (rotated) "rotated" else "unchanged"}, " +
                    "result=$result)"
            )
            if (rotated) PollService.onClientUuidRotated()
        }
    }

    /**
     * A token was rotated by Firebase. Upload exactly this token rather than re-fetching it:
     * the fetch can still return the previous one, and an "off" state must clear the server
     * rather than let a rotation resurrect delivery.
     */
    fun onTokenRefreshed(context: Context, token: String) {
        if (token.isBlank()) return
        scope.launch {
            val appContext = context.applicationContext
            var rotated = false
            mutex.withLock {
                var config = ConfigStore.load(appContext)
                if (config.jwtToken.isBlank() || config.serverUrl.isBlank()) {
                    AppLogger.w(TAG, "Token rotated while logged out; not uploading")
                    return@withLock
                }
                val enabled = ConfigStore.isFcmEnabled(appContext)
                suspend fun upload(cfg: ClientConfig): RegisterResult {
                    val api = ApiClient(cfg.serverUrl, cfg.jwtToken)
                    return if (enabled) {
                        registerWithRetry(api, cfg, fcmToken = token, deviceType = DeviceId.formFactor(appContext))
                    } else {
                        // The old flow uploaded rotations unconditionally, silently turning FCM
                        // back on server-side for a user who had disabled it.
                        registerWithRetry(api, cfg, clearFcmToken = true, deviceType = DeviceId.formFactor(appContext))
                    }
                }

                var result = upload(config)
                if (result == RegisterResult.FORBIDDEN) {
                    // Same recovery as the other registration paths; without it this install
                    // could never upload again after an account switch.
                    config = config.copy(clientUuid = ConfigStore.rotateClientUuid(appContext))
                    rotated = true
                    result = upload(config)
                }
                AppLogger.i(TAG, "FCM token rotation synced (enabled=$enabled, result=$result)")
            }
            // The live stream is still subscribed under the old uuid; reconnect under the new one.
            if (rotated) PollService.onClientUuidRotated()
        }
    }

    /**
     * Detach this device from the account that is logging out.
     *
     * The captured config is read synchronously before the caller clears the JWT, so the
     * request still authenticates. Deleting the local FCM token is the backstop: if the server
     * call fails (offline logout), Google answers UNREGISTERED for this token and the worker
     * clears it — the old account can no longer push to this device in the meantime.
     */
    fun onLogout(context: Context) {
        val appContext = context.applicationContext
        val config = ConfigStore.load(appContext)
        scope.launch {
            mutex.withLock {
                // Stop local delivery first: this does not need a working network, so the device
                // is detached even if the server is unreachable for the rest of the logout.
                try {
                    withTimeoutOrNull(TOKEN_TIMEOUT_FALLBACK_MS) {
                        FirebaseMessaging.getInstance().deleteToken().await()
                    }
                } catch (e: Exception) {
                    AppLogger.w(TAG, "FCM token delete on logout failed: ${e.message}")
                }
                if (config.serverUrl.isNotBlank() && config.jwtToken.isNotBlank()) {
                    val api = ApiClient(config.serverUrl, config.jwtToken)
                    if (!api.deleteClient(config.clientUuid)) {
                        // Best effort: at least detach the token from the account.
                        registerWithRetry(api, config, clearFcmToken = true, deviceType = DeviceId.formFactor(appContext))
                    }
                }
                AppLogger.i(TAG, "FCM detached on logout")
            }
        }
    }
}
