package com.notifyhub.client.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationCompat
import com.notifyhub.client.Constants
import com.notifyhub.client.MainActivity
import com.notifyhub.client.R
import com.notifyhub.client.data.ApiClient
import com.notifyhub.client.data.ClientConfig
import com.notifyhub.client.data.PollException
import com.notifyhub.client.data.AppLogger
import com.notifyhub.client.data.ConfigStore
import com.notifyhub.client.data.I18n
import com.notifyhub.client.data.LocalMessage
import com.notifyhub.client.data.MessageStore
import com.notifyhub.client.data.AppDatabase
import com.notifyhub.client.data.PushMessage
import com.notifyhub.client.data.SseClient
import com.notifyhub.client.data.WsClient
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.*
import kotlin.coroutines.coroutineContext
import java.io.File
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

class PollService : Service() {

    companion object {
        private const val TAG = "PollService"
        private const val CHANNEL_ID_SERVICE = "notifyhub_service"
        private const val CHANNEL_ID_PUSH = "notifyhub_push"
        private const val NOTIFICATION_ID_SERVICE = 1001
        // Timings live in Constants so this class and the client classes cannot drift apart.
        private const val POLL_INTERVAL_MS = Constants.POLL_INTERVAL_MS
        private const val BATCH_NOTIFICATION_THRESHOLD = Constants.BATCH_NOTIFICATION_THRESHOLD
        private const val DEBOUNCE_DELAY_MS = Constants.DEBOUNCE_DELAY_MS
        private const val MAX_DEBOUNCE_WAIT_MS = Constants.MAX_DEBOUNCE_WAIT_MS

        private const val RECONNECT_BASE_MS = Constants.RECONNECT_BASE_MS
        private const val RECONNECT_MAX_MS = Constants.RECONNECT_MAX_MS

        const val ACTION_START = "com.notifyhub.client.START_POLL"
        const val ACTION_STOP = "com.notifyhub.client.STOP_POLL"

        /** Whether PollService is currently running (for FCM fallback) */
        @Volatile
        var isRunning = false
            private set

        /**
         * Shared reference to the active PollService instance.
         * Used by FCM to feed messages into the debounce pipeline.
         */
        private var instance: PollService? = null

        /**
         * Feed messages into PollService's debounce pipeline (called by FCM).
         * Returns false when the service is gone so the caller can dispatch directly instead
         * of silently dropping the notification.
         */
        fun enqueueMessages(messages: List<PushMessage>): Boolean {
            val svc = instance ?: return false
            if (ConfigStore.isMuted(svc)) return true
            synchronized(svc.pendingMessages) {
                svc.pendingMessages.addAll(messages)
            }
            svc.debounceNotifications()
            return true
        }

        /**
         * The persisted client uuid was replaced (the server reported it belonged to another
         * account). The live stream and the ack path still address the old uuid, so reconnect —
         * otherwise the new registration receives nothing on the already-open stream.
         */
        fun onClientUuidRotated() {
            instance?.restart()
        }
    }

    // Binder for Activity binding
    inner class LocalBinder : Binder() {
        fun getService(): PollService = this@PollService
    }

    private val binder = LocalBinder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var pollJob: Job? = null

    // Observable Compose state for UI (thread-safe for Compose observation)
    val isConnected = mutableStateOf(false)
    /** True while the initial message backlog is being pulled after a (re)start. */
    val isSyncing = mutableStateOf(false)
    val lastPollTime = mutableStateOf<String?>(null)
    val lastError = mutableStateOf<String?>(null)
    val isOfflineMode = mutableStateOf(false)
    val showOfflineDialog = mutableStateOf(false)
    val actualConnectionMode = mutableStateOf("poll") // tracks the real active mode
    @Volatile private var wasConnected = false
    private var reconnectJob: Job? = null
    @Volatile private var syncSettleJob: Job? = null

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AppLogger.d(TAG, "onStartCommand action=${intent?.action}")
        when (intent?.action) {
            ACTION_STOP -> {
                stopPolling()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                startForeground(NOTIFICATION_ID_SERVICE, buildServiceNotification())
                AppLogger.d(TAG, "startForeground done, starting polling")
                startPolling()
            }
        }
        // Always return START_STICKY so the system restarts us if killed,
        // unless the master keep-alive switch is off
        return if (ConfigStore.isKeepAliveEnabled(this)) START_STICKY else START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        AppLogger.i(TAG, "onTaskRemoved called")
        if (ConfigStore.isKeepAliveEnabled(this) && ConfigStore.isKeepAliveTaskRemovedEnabled(this)) {
            AppLogger.i(TAG, "Restarting service after task removed")
            // A startForegroundService from a recently-visible app is permitted, so this path
            // works; a failure is logged with its cause rather than swallowed, since the result is
            // silent non-delivery until the user next opens the app.
            val intent = Intent(this, PollService::class.java).apply { action = ACTION_START }
            try {
                startForegroundService(intent)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to restart on task removed", e)
                // Fall back to the sticky restart the platform performs anyway, so the service
                // still comes back on the next delivery attempt.
                isConnected.value = false
            }
        }
    }

    override fun onDestroy() {
        AppLogger.i(TAG, "PollService destroyed")
        stopPolling()
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Called by the platform when a foreground service of a limited type has run for its daily
     * allowance. `specialUse` is not one of the capped types, so on a correctly declared manifest
     * this should not fire — but if it ever does, stop cleanly rather than being killed, and leave
     * the keep-alive paths (sticky restart, boot receiver, work check) to bring the service back.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppLogger.w(TAG, "onTimeout(startId=$startId, fgsType=$fgsType) — stopping cleanly")
        stopPolling()
        stopSelf(startId)
    }

    fun restart() {
        AppLogger.i(TAG, "PollService restart()")
        stopPolling()
        startPolling()
    }

    @Volatile private var sseClient: SseClient? = null
    @Volatile private var wsClient: WsClient? = null
    @Volatile private var modeJob: Job? = null  // Tracks the active connection mode coroutine
    @Volatile private var currentApi: ApiClient? = null  // For ack'ing messages
    @Volatile private var currentUuid: String? = null

    /**
     * Re-registration loop started when the initial register fails. Without it a first launch
     * on a flaky network left the server with no client row, so no push_messages were created
     * and SSE/WS/Poll had nothing to deliver until the service was manually restarted.
     */
    @Volatile private var registrationJob: Job? = null

    // Notification debounce: accumulate messages and notify in batches
    private val pendingMessages = mutableListOf<PushMessage>()
    @Volatile
    private var debounceJob: Job? = null

    /** When the current notification burst must flush regardless of further arrivals. */
    @Volatile
    private var debounceDeadline = 0L

    /**
     * True while [stopPolling] is running. Read by [scheduleReconnect] so the close/failure
     * callbacks that a deliberate stop provokes do not schedule a new connection.
     */
    @Volatile
    private var stopping = false

    // Reconnect backoff delay — instance variable to avoid static leaks across service restarts
    @Volatile private var reconnectDelay = RECONNECT_BASE_MS

    /**
     * Monotonic token bumped on every intentional teardown (stopPolling, mode switch, re-login).
     * Connection callbacks capture the value at client creation. OkHttp delivers close/failure
     * callbacks asynchronously, so a deliberate stop's callback can arrive after the replacement
     * connection is already up — and scheduleReconnect's mode guard cannot catch a same-mode
     * restart. A stale callback sees a moved epoch and is ignored instead of tearing the new
     * connection down.
     */
    @Volatile private var connectionEpoch = 0L

    private fun startPolling() {
        // onStart()/ACTION_START arrives repeatedly (every foreground transition). The startup
        // job completes once the mode/client is launched, so checking only pollJob restarted
        // every connection and replayed backlogs. Guard against any active transport instead.
        val alreadyActive = pollJob?.isActive == true ||
            modeJob?.isActive == true ||
            sseClient != null ||
            wsClient != null ||
            reconnectJob?.isActive == true ||
            registrationJob?.isActive == true
        if (isRunning && alreadyActive) {
            AppLogger.d(TAG, "startPolling ignored: service already active")
            return
        }
        isRunning = true
        instance = this
        beginSyncing()
        reconnectDelay = RECONNECT_BASE_MS  // Reset backoff on fresh start

        pollJob = scope.launch {
            var config = ConfigStore.load(this@PollService)
            val mode = ConfigStore.getConnectionMode(this@PollService)
            AppLogger.d(TAG, "Connection started: mode=$mode, serverUrl=${config.serverUrl}")

            // Login if JWT is empty
            var jwt = config.jwtToken
            if (jwt.isBlank()) {
                if (config.username.isBlank()) {
                    AppLogger.w(TAG, "No JWT and no username configured, skipping")
                    isConnected.value = false
                    lastError.value = I18n["notif_conn_failed"]
                    showOfflineDialog.value = true
                    // There is no poll loop behind these flags; leaving isRunning true made the
                    // keep-alive worker believe the service was healthy and refuse to restart it.
                    isRunning = false
                    instance = null
                    finishSyncing()
                    return@launch
                }
                AppLogger.d(TAG, "No JWT, attempting login...")
                val loginPair = loginAndCreateApi(config.serverUrl, config.username, config.password)
                if (loginPair == null) {
                    isRunning = false
                    instance = null
                    finishSyncing()
                    return@launch
                }
                jwt = loginPair.second
            }

            // Register this install and apply the current FCM preference in one serialized step.
            // FcmSync shares a lock with the settings toggle and onNewToken, so a toggle that
            // happens during startup cannot be undone by the token this path read a moment ago.
            // It can also rotate the client uuid when the server reports it belongs to another
            // account (403), instead of leaving registration permanently broken.
            val (effectiveConfig, registerResult) = FcmSync.syncWithUuidRecovery(
                this@PollService,
                config.copy(jwtToken = jwt),
            )
            config = effectiveConfig
            val api = ApiClient(config.serverUrl, jwt)

            if (registerResult == ApiClient.RegisterResult.OK) {
                isConnected.value = true
                lastError.value = null
            } else {
                AppLogger.w(TAG, "Initial register failed ($registerResult); will retry in background")
                scheduleRegistrationRetry(config, jwt)
            }

            startMode(mode, config, jwt, api)
        }
    }

    /**
     * Keep trying to register while the service runs. The connection itself may already work
     * (an existing row from a previous run), so this does not gate the mode; it only repairs a
     * missing row so the server can create push_messages again.
     */
    private fun scheduleRegistrationRetry(config: ClientConfig, jwt: String) {
        if (registrationJob?.isActive == true) return
        registrationJob = scope.launch {
            var delayMs = 5_000L
            while (isActive && !stopping) {
                delay(delayMs)
                if (!isActive || stopping) break
                if (!ConfigStore.isConfigured(this@PollService)) break
                // Reload: a re-login may have replaced the JWT (and already registered with it),
                // or another path may have rotated the uuid.
                val latest = ConfigStore.load(this@PollService)
                if (latest.jwtToken.isNotBlank() && latest.jwtToken != jwt) break
                val (effective, result) = FcmSync.syncWithUuidRecovery(
                    this@PollService,
                    latest.copy(jwtToken = jwt),
                )
                if (result == ApiClient.RegisterResult.OK) {
                    AppLogger.i(TAG, "Background registration succeeded")
                    currentUuid = effective.clientUuid
                    isConnected.value = true
                    lastError.value = null
                    break
                }
                if (result == ApiClient.RegisterResult.FORBIDDEN) {
                    // syncWithUuidRecovery already rotated and retried; another 403 means the
                    // server keeps refusing, which retrying cannot fix here.
                    AppLogger.w(TAG, "Background registration still forbidden after uuid rotation")
                    break
                }
                delayMs = (delayMs * 2).coerceAtMost(60_000L)
            }
        }
    }

    /** Start a specific connection mode. Stops any previous mode first. */
    private fun startMode(mode: String, config: ClientConfig, jwt: String, api: ApiClient) {
        // Intentional teardown of whatever ran before: any close/failure callback it emits from
        // here on belongs to a stale connection and must not schedule a reconnect over this one.
        connectionEpoch++

        // Stop previous mode and cancel any pending reconnect
        reconnectJob?.cancel()
        reconnectJob = null
        modeJob?.cancel()
        modeJob = null
        sseClient?.stop()
        sseClient = null
        wsClient?.stop()
        wsClient = null

        // Store for ack'ing messages received via SSE/WS
        currentApi = api
        currentUuid = config.clientUuid

        actualConnectionMode.value = mode
        AppLogger.d(TAG, "Starting mode: $mode")
        when (mode) {
            "sse" -> startSseMode(config, jwt, api)
            "ws" -> startWsMode(config, jwt, api)
            else -> {
                modeJob = scope.launch { startPollMode(config, api) }
            }
        }
    }

    /**
     * Schedule a reconnect with exponential backoff. Reloads fresh config/JWT after the delay
     * to avoid stale credentials. Deduplicates: no-op if mode changed or a reconnect is already pending.
     *
     * [epoch] is the connection generation the callback's client was created under; a callback
     * from a connection that has since been replaced is dropped here, so it cannot stop or
     * schedule over the live one.
     */
    private fun scheduleReconnect(epoch: Long, mode: String, onStop: () -> Unit) {
        // A deliberate stop must stay stopped: stopping a client produces a close/failure callback,
        // and without this guard that callback would immediately schedule a reconnect.
        if (stopping) {
            AppLogger.d(TAG, "Not reconnecting ($mode): a stop is in progress")
            return
        }
        if (epoch != connectionEpoch) {
            AppLogger.d(TAG, "Not reconnecting ($mode): stale connection callback")
            return
        }
        if (ConfigStore.getConnectionMode(this@PollService) != mode || reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            onStop()
            val delay = reconnectDelay
            reconnectDelay = (reconnectDelay * 2).coerceAtMost(RECONNECT_MAX_MS)
            delay(delay)
            // Re-check after the backoff: the user may have switched modes, stopped the service,
            // or re-logged-in (new epoch) while this job was sleeping.
            if (isActive && epoch == connectionEpoch
                && ConfigStore.getConnectionMode(this@PollService) == mode
            ) {
                val freshConfig = ConfigStore.load(this@PollService)
                val freshJwt = freshConfig.jwtToken
                val freshApi = ApiClient(freshConfig.serverUrl, freshJwt)
                // Re-register on every reconnect. A failed initial attempt is otherwise never
                // repaired: the connection can look healthy while the server has no client row
                // and therefore never creates another push_message for this device.
                val (effective, result) = FcmSync.syncWithUuidRecovery(
                    this@PollService,
                    freshConfig.copy(jwtToken = freshJwt),
                )
                currentApi = freshApi
                currentUuid = effective.clientUuid
                if (result == ApiClient.RegisterResult.FAILED) {
                    scheduleRegistrationRetry(effective, freshJwt)
                }
                when (mode) {
                    "sse" -> startSseMode(effective, freshJwt, freshApi)
                    "ws" -> startWsMode(effective, freshJwt, freshApi)
                }
            }
        }
    }

    /**
     * Try switching to a new connection mode.
     * Returns true if switch succeeded (connection established within timeout), false otherwise.
     * On failure, reverts to the previous mode.
     */
    suspend fun trySwitchMode(newMode: String): Boolean {
        val oldMode = ConfigStore.getConnectionMode(this@PollService)
        if (newMode == oldMode) return true

        // Save new mode and restart
        ConfigStore.setConnectionMode(this@PollService, newMode)
        restart()

        // Wait up to 8 seconds for connection
        val startTime = System.currentTimeMillis()
        while (System.currentTimeMillis() - startTime < 8000) {
            delay(500)
            if (isConnected.value && actualConnectionMode.value == newMode) {
                return true
            }
        }

        // Connection failed — revert to old mode
        AppLogger.w(TAG, "Mode switch to $newMode failed, reverting to $oldMode")
        ConfigStore.setConnectionMode(this@PollService, oldMode)
        restart()
        return false
    }

    private suspend fun ackWithRetry(api: ApiClient, uuid: String, ids: List<String>, maxRetries: Int = 3) {
        // ack() reports failure rather than swallowing it, so this loop can actually retry. It
        // never could before: the old ack() caught everything internally and returned Unit.
        for (attempt in 1..maxRetries) {
            if (api.ack(uuid, ids)) return
            AppLogger.w(TAG, "ACK attempt $attempt/$maxRetries failed")
            if (attempt < maxRetries) delay(1000L)
        }
        AppLogger.e(TAG, "ACK failed after $maxRetries attempts")
    }

    private suspend fun handleIncomingMessages(messages: List<PushMessage>, source: String) {
        val now = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        lastPollTime.value = now

        if (messages.isNotEmpty()) {
            scheduleSyncSettled()
            AppLogger.d(TAG, "Received ${messages.size} message(s) via $source")
            val newMessages = MessageStore.save(this@PollService, messages)
            AppLogger.d(TAG, "${messages.size} received, ${newMessages.size} new, ${messages.size - newMessages.size} duplicates")

            // Ack all messages on server (including duplicates) so they won't be re-delivered
            val api = currentApi
            val uuid = currentUuid
            if (api != null && uuid != null) {
                val ids = messages.mapNotNull { it.id }
                if (ids.isNotEmpty()) {
                    scope.launch(Dispatchers.IO) {
                        ackWithRetry(api, uuid, ids)
                    }
                }
            }

            // Only process new (non-duplicate) messages
            if (newMessages.isNotEmpty()) {
                if (ConfigStore.getAutoDownloadImages(this@PollService)) {
                    for (msg in newMessages) {
                        tryAutoDownloadImage(msg)
                    }
                }

                if (!ConfigStore.isMuted(this@PollService)) {
                    // Add to pending queue and reset debounce timer
                    synchronized(pendingMessages) {
                        pendingMessages.addAll(newMessages)
                    }
                    debounceNotifications()
                }
            }
        }
    }

    /**
     * Debounce notification delivery.
     * When messages arrive in rapid succession, wait [DEBOUNCE_DELAY_MS] of silence
     * before sending notifications. This prevents notification storms on reconnect.
     */
    /**
     * Debounce notification delivery.
     *
     * When messages arrive in rapid succession, wait [DEBOUNCE_DELAY_MS] of silence before
     * notifying, which prevents a notification storm on reconnect. The wait is bounded by
     * [MAX_DEBOUNCE_WAIT_MS]: without that ceiling a stream arriving faster than the debounce
     * window reset the timer every time and nothing was ever flushed, so no notifications appeared
     * and `pendingMessages` grew without bound.
     */
    private fun debounceNotifications() {
        // The deadline for this burst is fixed when it starts and survives every reset, so a
        // continuous stream still flushes.
        if (debounceDeadline == 0L) {
            debounceDeadline = System.currentTimeMillis() + MAX_DEBOUNCE_WAIT_MS
        }
        val remainingToDeadline = (debounceDeadline - System.currentTimeMillis()).coerceAtLeast(0L)

        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(DEBOUNCE_DELAY_MS.coerceAtMost(remainingToDeadline))
            // No new messages for DEBOUNCE_DELAY_MS — flush pending notifications
            val toNotify: List<PushMessage>
            synchronized(pendingMessages) {
                toNotify = pendingMessages.toList()
                pendingMessages.clear()
            }
            debounceDeadline = 0L
            if (toNotify.isEmpty()) return@launch

            AppLogger.i(TAG, "Debounce flushed: ${toNotify.size} message(s)")
            if (toNotify.size <= BATCH_NOTIFICATION_THRESHOLD) {
                for (msg in toNotify) {
                    dispatchNotification(msg)
                }
            } else {
                showBatchNotification(toNotify)
                for (msg in toNotify.takeLast(3)) {
                    dispatchNotification(msg)
                }
            }
        }
    }

    /**
     * Enter the "pulling the backlog" state. Only a fresh start (cold start, service restart,
     * mode switch) does this — reconnects after a dropped connection leave the title alone,
     * since the user did not ask for a refresh.
     */
    private fun beginSyncing() {
        syncSettleJob?.cancel()
        syncSettleJob = null
        isSyncing.value = true
    }

    /**
     * Called when a connection comes up and again for every batch that arrives. The title
     * returns to normal after a quiet period, so a multi-page backlog stays "Updating..."
     * until the last page is in, and an empty backlog still settles.
     */
    private fun scheduleSyncSettled() {
        if (!isSyncing.value) return
        syncSettleJob?.cancel()
        syncSettleJob = scope.launch {
            delay(Constants.SYNC_SETTLE_MS)
            isSyncing.value = false
        }
    }

    /** End the initial-pull state immediately (connection failed or attempts exhausted). */
    private fun finishSyncing() {
        syncSettleJob?.cancel()
        syncSettleJob = null
        isSyncing.value = false
    }

    private fun handleConnectionRestored() {
        reconnectDelay = RECONNECT_BASE_MS
        scheduleSyncSettled()
        if (!isConnected.value) {
            AppLogger.i(TAG, "Connection restored")
            if (wasConnected) {
                showStatusNotification(
                    I18n["notif_connected"] ?: "Connected",
                    I18n["notif_connected_body"] ?: "Connection restored"
                )
            }
            isConnected.value = true
            lastError.value = null
        }
        if (isOfflineMode.value || showOfflineDialog.value) {
            isOfflineMode.value = false
            showOfflineDialog.value = false
        }
        wasConnected = true
    }

    /**
     * The re-login performed when a live connection is rejected with 401.
     *
     * This was written out twice, once for SSE and once for WebSocket, sixty lines apart and
     * differing only in which client it restarted and which mode string it compared — so a fix in
     * one was easy to leave out of the other. [stopClient] tears down the caller's own client and
     * [restart] re-establishes that same mode with fresh credentials.
     */
    private fun reloginAfterAuthError(
        epoch: Long,
        config: ClientConfig,
        mode: String,
        stopClient: () -> Unit,
        restart: (ClientConfig, String, ApiClient) -> Unit,
    ) {
        if (epoch != connectionEpoch) {
            AppLogger.d(TAG, "Ignoring stale auth-error callback ($mode): connection was replaced")
            return
        }
        // Any close/failure callback the torn-down client emits from here on is stale.
        connectionEpoch++
        scope.launch {
            stopClient()
            if (config.username.isNotBlank()) {
                val reloginPair = loginAndCreateApi(config.serverUrl, config.username, config.password)
                if (reloginPair != null) {
                    val (newApi, newJwt) = reloginPair
                    // Register with the fresh credentials and apply the current FCM preference.
                    // This also lets the server rotate a uuid owned by another account.
                    val (effective, _) = FcmSync.syncWithUuidRecovery(
                        this@PollService,
                        config.copy(jwtToken = newJwt),
                    )
                    // Only restart if the user has not switched modes in the meantime.
                    if (ConfigStore.getConnectionMode(this@PollService) == mode) {
                        // Acks read these fields, and they used to be left pointing at the
                        // expired JWT — so every ack after a re-login failed silently.
                        currentApi = newApi
                        currentUuid = effective.clientUuid
                        restart(effective, newJwt, newApi)
                    }
                } else {
                    AppLogger.e(TAG, "Re-login failed, clearing JWT")
                    promptForLogin()
                }
            } else {
                AppLogger.e(TAG, "No username stored, clearing JWT and showing login prompt")
                promptForLogin()
            }
        }
    }

    /** Drop the credentials and ask the user to sign in again. */
    private fun promptForLogin() {
        ConfigStore.saveJwtToken(this@PollService, "")
        isConnected.value = false
        lastError.value = I18n["notif_conn_failed"]
        showOfflineDialog.value = true
    }

    private fun startSseMode(config: ClientConfig, jwt: String, api: ApiClient) {
        val epoch = connectionEpoch
        sseClient = SseClient(
            serverUrl = config.serverUrl,
            jwtToken = jwt,
            uuid = config.clientUuid,
            onMessage = { messages ->
                scope.launch {
                    try { handleIncomingMessages(messages, "SSE") }
                    catch (e: Exception) { AppLogger.e(TAG, "SSE message handling failed", e) }
                }
            },
            onConnected = {
                actualConnectionMode.value = "sse"
                scope.launch {
                    try { handleConnectionRestored() }
                    catch (e: Exception) { AppLogger.e(TAG, "SSE connection restored handler failed", e) }
                }
            },
            onError = { e ->
                AppLogger.e(TAG, "SSE error: ${e.message}")
                finishSyncing()
                if (!stopping && epoch == connectionEpoch) handlePollError(e)
                scheduleReconnect(epoch, "sse") { sseClient?.stop(); sseClient = null }
            },
            onClosed = {
                AppLogger.w(TAG, "SSE closed")
                finishSyncing()
                if (!stopping && epoch == connectionEpoch) handlePollError(Exception("SSE connection closed"))
                scheduleReconnect(epoch, "sse") { sseClient?.stop(); sseClient = null }
            },
            onAuthError = {
                AppLogger.w(TAG, "SSE auth error (401), re-logging in...")
                reloginAfterAuthError(
                    epoch, config, "sse",
                    stopClient = { sseClient?.stop(); sseClient = null },
                    restart = ::startSseMode,
                )
            }
        )
        sseClient?.start()
    }

    private fun startWsMode(config: ClientConfig, jwt: String, api: ApiClient) {
        val epoch = connectionEpoch
        wsClient = WsClient(
            serverUrl = config.serverUrl,
            jwtToken = jwt,
            uuid = config.clientUuid,
            onMessage = { messages ->
                scope.launch {
                    try { handleIncomingMessages(messages, "WebSocket") }
                    catch (e: Exception) { AppLogger.e(TAG, "WS message handling failed", e) }
                }
            },
            onConnected = {
                actualConnectionMode.value = "ws"
                scope.launch {
                    try { handleConnectionRestored() }
                    catch (e: Exception) { AppLogger.e(TAG, "WS connection restored handler failed", e) }
                }
            },
            onError = { e ->
                AppLogger.e(TAG, "WS error: ${e.message}")
                finishSyncing()
                if (!stopping && epoch == connectionEpoch) handlePollError(e)
                scheduleReconnect(epoch, "ws") { wsClient?.stop(); wsClient = null }
            },
            onClosed = {
                AppLogger.w(TAG, "WS closed")
                finishSyncing()
                if (!stopping && epoch == connectionEpoch) handlePollError(Exception("WebSocket connection closed"))
                scheduleReconnect(epoch, "ws") { wsClient?.stop(); wsClient = null }
            },
            onAuthError = {
                AppLogger.w(TAG, "WS auth error (401), re-logging in...")
                reloginAfterAuthError(
                    epoch, config, "ws",
                    stopClient = { wsClient?.stop(); wsClient = null },
                    restart = ::startWsMode,
                )
            }
        )
        wsClient?.start()
    }

    private suspend fun startPollMode(config: ClientConfig, api: ApiClient) {
        AppLogger.d(TAG, "Poll loop started")
        var pollConfig = config
        var pollApi = api

        while (coroutineContext.isActive) {
            try {
                val (_, messages) = pollApi.pollRawResponse(pollConfig.clientUuid)
                handleIncomingMessages(messages, "Poll")
                handleConnectionRestored()
                reconnectDelay = RECONNECT_BASE_MS  // Reset backoff on successful poll
                // The steady-state interval, which is POLL_INTERVAL_MS — it used to be the
                // reconnect base, so the declared interval was a constant nothing read.
                delay(POLL_INTERVAL_MS)
            } catch (e: PollException) {
                finishSyncing()
                if (e.code == 401 && pollConfig.username.isNotBlank()) {
                    AppLogger.w(TAG, "JWT expired (401), re-logging in...")
                    val reloginPair = loginAndCreateApi(pollConfig.serverUrl, pollConfig.username, pollConfig.password)
                    if (reloginPair != null) {
                        pollApi = reloginPair.first
                        val newJwt = reloginPair.second
                        val (effective, _) = FcmSync.syncWithUuidRecovery(
                            this@PollService,
                            pollConfig.copy(jwtToken = newJwt),
                        )
                        pollConfig = effective
                        // This field is what handleIncomingMessages uses to ack. It used to be
                        // shadowed by a local and left holding the expired JWT, so every ack
                        // after a re-login failed and the server kept re-delivering.
                        currentApi = pollApi
                        currentUuid = pollConfig.clientUuid
                        AppLogger.d(TAG, "Re-login successful")
                        continue
                    }
                }
                AppLogger.e(TAG, "Poll HTTP error: ${e.code}", e)
                handlePollError(e)
                delay(reconnectDelay)
                reconnectDelay = (reconnectDelay * 2).coerceAtMost(RECONNECT_MAX_MS)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Poll error", e)
                handlePollError(e)
                delay(reconnectDelay)
                reconnectDelay = (reconnectDelay * 2).coerceAtMost(RECONNECT_MAX_MS)
            }
        }
        AppLogger.d(TAG, "Poll loop ended")
    }

    private fun stopPolling(flushPending: Boolean = true) {
        // A deliberate stop. Set this before touching the clients: stopping an SSE or WS client
        // makes OkHttp deliver onFailure (cancel) or onClosed (close), and both of those used to
        // schedule a *reconnect* — so every intentional stop tried to resurrect the connection it
        // had just been told to drop.
        stopping = true
        try {
            // Any callback the clients being stopped emit from here on is stale and must not
            // schedule a reconnect over the next connection.
            connectionEpoch++

            // Flush pending notifications before stopping, except on logout: those messages
            // belong to the account being left, and notifying them after the user signed out
            // would show the previous account's content. They are cleared either way so the
            // next account cannot inherit them.
            synchronized(pendingMessages) {
                if (flushPending && pendingMessages.isNotEmpty()) {
                    val toNotify = pendingMessages.toList()
                    for (msg in toNotify) {
                        dispatchNotification(msg)
                    }
                }
                pendingMessages.clear()
            }
            pollJob?.cancel()
            pollJob = null
            modeJob?.cancel()
            modeJob = null
            sseClient?.stop()
            sseClient = null
            wsClient?.stop()
            wsClient = null
            debounceJob?.cancel()
            debounceJob = null
            debounceDeadline = 0L
            // Cancelled here too. It was never cancelled in this method, so a reconnect scheduled
            // by a previous failure outlived the stop that followed it.
            reconnectJob?.cancel()
            reconnectJob = null
            registrationJob?.cancel()
            registrationJob = null
            isConnected.value = false
            isRunning = false
            instance = null
        } finally {
            stopping = false
        }
    }

    /** Enter offline mode - keep polling silently without showing login prompts */
    fun enterOfflineMode() {
        AppLogger.i(TAG, "Entered offline mode")
        isOfflineMode.value = true
        showOfflineDialog.value = false
    }

    /** Switch account - clear offline mode and go to config screen */
    fun switchAccount() {
        AppLogger.i(TAG, "Switching account")
        isOfflineMode.value = false
        showOfflineDialog.value = false
        wasConnected = false
        // The queued messages belong to the account being left; do not surface them after the
        // switch, when the notification would appear alongside the new account's data.
        stopPolling(flushPending = false)
    }

    private fun handlePollError(e: Exception) {
        if (isOfflineMode.value) {
            wasConnected = false
        } else {
            isConnected.value = false
            lastError.value = e.message ?: I18n["notif_poll_failed"]
            if (wasConnected) {
                // Was connected, now lost - send disconnect notification
                showStatusNotification(I18n["notif_disconnected"] ?: "Disconnected", I18n["notif_disconnected_body"] ?: "Connection lost")
            }
            // Show offline dialog for any connection failure
            showOfflineDialog.value = true
            wasConnected = false
        }
    }

    /**
     * Attempt login, save JWT, return (ApiClient, jwt) or null on failure.
     * Sets isConnected/lastError on failure.
     */
    private suspend fun loginAndCreateApi(
        serverUrl: String, username: String, password: String
    ): Pair<ApiClient, String>? {
        val result = ApiClient.login(serverUrl, username, password)
        if (result.isFailure) {
            AppLogger.e(TAG, "Login failed", result.exceptionOrNull())
            isConnected.value = false
            lastError.value = result.exceptionOrNull()?.message ?: I18n["notif_conn_failed"]
            return null
        }
        val newJwt = result.getOrThrow()
        ConfigStore.saveJwtToken(this@PollService, newJwt)
        AppLogger.d(TAG, "Login successful, JWT saved")
        return Pair(ApiClient(serverUrl, newJwt), newJwt)
    }

    /**
     * Delegates to NotificationDispatcher, which is now the single implementation used by both
     * delivery channels. The FCM fallback used to carry its own copy, and that copy skipped the
     * mute check.
     */
    private fun dispatchNotification(msg: PushMessage) {
        NotificationDispatcher.dispatch(this, msg)
    }

    private fun showBatchNotification(messages: List<PushMessage>) {
        AppLogger.i(TAG, "Showing batch notification for ${messages.size} messages")
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        // Click intent — opens MainActivity
        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        // Build inbox style with last 5 message titles
        val inboxStyle = NotificationCompat.InboxStyle()
            .setBigContentTitle(I18n["notif_batch_title"]?.replace("{count}", messages.size.toString())
                ?: "${messages.size} new messages")
            .setSummaryText(I18n["notif_batch_summary"] ?: "NotifyHub")

        for (msg in messages.takeLast(5).reversed()) {
            inboxStyle.addLine("${msg.title}: ${msg.body.take(80)}")
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID_PUSH)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(I18n["notif_batch_title"]?.replace("{count}", messages.size.toString())
                ?: "${messages.size} new messages")
            .setContentText(messages.lastOrNull()?.title ?: "")
            .setStyle(inboxStyle)
            .setLargeIcon(BitmapFactory.decodeResource(resources, R.drawable.logo))
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(Notification.DEFAULT_ALL)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setGroup("batch_messages")

        // Summary notification for the group
        nm.notify(NotificationDispatcher.notificationId("__batch__"), builder.build())
    }

    private fun decodeTopicIcon(icon: String?): Bitmap? {
        if (icon.isNullOrEmpty()) return null
        return try {
            val bytes = if (icon.startsWith("data:")) {
                Base64.decode(icon.substringAfter(","), Base64.DEFAULT)
            } else {
                Base64.decode(icon, Base64.DEFAULT)
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed to decode topic icon: ${e.message}")
            null
        }
    }

    private fun showStatusNotification(title: String, body: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID_PUSH)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)

        nm.notify(NotificationDispatcher.notificationId("__status__"), builder.build())
    }

    private fun buildServiceNotification(): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val text = I18n["notif_running"]
        return NotificationCompat.Builder(this, CHANNEL_ID_SERVICE)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(I18n["notif_title"])
            .setContentText(text)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            // Service channel (low priority, silent)
            val serviceChannel = NotificationChannel(
                CHANNEL_ID_SERVICE,
                I18n["notif_channel_name"],
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = I18n["notif_channel_desc"]
                setShowBadge(false)
            }
            nm.createNotificationChannel(serviceChannel)

            // Push messages channel (high priority — sound, heads-up, vibrate)
            val pushChannel = NotificationChannel(
                CHANNEL_ID_PUSH,
                I18n["tab_messages"],
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = I18n["notif_title"]
                enableVibration(true)
                enableLights(true)
                setShowBadge(true)
            }
            nm.createNotificationChannel(pushChannel)
        }
    }

    private fun PushMessage.toLocal() = LocalMessage(
        id = id,
        title = title,
        body = body,
        level = level,
        receivedAt = createdAt?.let { MessageStore.normalizeTimeFormat(it) } ?: SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date()),
        tags = tags,
        priority = priority,
        url = url,
        attachment = attachment,
        format = format ?: "text"
    )

    private val MAX_AUTO_DOWNLOAD_SIZE = Constants.MAX_AUTO_DOWNLOAD_SIZE

    /**
     * Bound the auto-download cache.
     *
     * Files were written and never removed, so the directory only grew — including after the
     * message that referenced an image was deleted, which left the file orphaned. This keeps the
     * newest [MAX_CACHED_IMAGES] and drops older ones; a message whose image has been evicted
     * simply shows its remote URL again.
     */
    private fun pruneImageCache(dir: File) {
        try {
            val files = dir.listFiles() ?: return
            if (files.size <= Constants.MAX_CACHED_IMAGES) return
            files.sortedByDescending { it.lastModified() }
                .drop(Constants.MAX_CACHED_IMAGES)
                .forEach { stale ->
                    if (stale.delete()) {
                        AppLogger.d(TAG, "Evicted cached image: ${stale.name}")
                    }
                }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Image cache prune failed: ${e.message}")
        }
    }

    private fun tryAutoDownloadImage(msg: PushMessage) {
        if (msg.attachment == null) return
        scope.launch(Dispatchers.IO) {
            try {
                val att: Map<*, *> = Gson().fromJson(msg.attachment, Map::class.java)
                val url = att["url"]?.toString() ?: return@launch
                val name = att["name"]?.toString() ?: "image"
                val size = (att["size"] as? Number)?.toLong() ?: 0

                // Only download images
                val isImage = name.lowercase().let {
                    it.endsWith(".png") || it.endsWith(".jpg") || it.endsWith(".jpeg") ||
                    it.endsWith(".gif") || it.endsWith(".webp") || it.endsWith(".svg") || it.endsWith(".bmp")
                }
                if (!isImage) return@launch

                // Size check
                if (size > MAX_AUTO_DOWNLOAD_SIZE) return@launch

                // Build full URL
                val serverUrl = ConfigStore.load(this@PollService).serverUrl.trimEnd('/')
                val fullUrl = if (url.startsWith("http")) url else "$serverUrl$url"

                // Reuse the app-wide client (ApiClient.http) rather than building a fresh
                // OkHttpClient — with its own pool and dispatcher — for every image.
                val request = Request.Builder().url(fullUrl).build()
                val bytes = try {
                    ApiClient.downloadClient.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) return@launch
                        val body = response.body ?: return@launch
                        val contentLength = body.contentLength()
                        if (contentLength > MAX_AUTO_DOWNLOAD_SIZE) return@launch
                        // Read at most limit+1 bytes instead of buffering an arbitrarily large body.
                        body.source().readByteArray(MAX_AUTO_DOWNLOAD_SIZE + 1)
                    }
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Auto-download read failed", e)
                    return@launch
                }
                if (bytes.size > MAX_AUTO_DOWNLOAD_SIZE) return@launch

                // Save to internal storage
                val imagesDir = File(filesDir, "notifyhub_images")
                imagesDir.mkdirs()
                val ext = name.substringAfterLast('.', "jpg")
                // A stable key derived from the URL that includes a hash of the *whole* URL. The
                // old key was the sanitized URL truncated to 64 characters, so any two URLs
                // agreeing in their first 64 sanitized characters collided and one silently
                // overwrote the other's file — while the row still pointed at it.
                val safeName = url.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(48) +
                    "_" + url.hashCode().toUInt().toString(16)
                val file = File(imagesDir, "$safeName.$ext")
                file.writeBytes(bytes)
                AppLogger.d(TAG, "Auto-downloaded image: $name -> ${file.absolutePath}")
                pruneImageCache(imagesDir)

                // Update message entity with local path (tied to service lifecycle)
                try {
                    val dao = AppDatabase.getInstance(this@PollService).messageDao()
                    dao.setLocalImagePath(msg.id, file.absolutePath)
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Failed to update local image path", e)
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "Auto-download image failed", e)
            }
        }
    }
}
