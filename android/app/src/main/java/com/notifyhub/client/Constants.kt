package com.notifyhub.client

/**
 * Timings and defaults, in one place, all of them actually read.
 *
 * This file previously declared eighteen entries of which thirteen had zero references — every
 * poll interval, every UI timeout, the SSE and WebSocket timeouts — so the values a reader would
 * have trusted were not the values in effect: the real ones were literals scattered across
 * ApiClient, SseClient, WsClient and PollService. The dead entries are gone and the live ones are
 * wired to the classes that own them, so this file now describes the app truthfully.
 */
object Constants {
    // ── Default Server Configuration ──
    const val DEFAULT_SERVER_URL = "http://localhost:9527"

    // ── Timeouts (seconds) ──
    /** Connect deadline for ordinary API calls. */
    const val CONNECT_TIMEOUT_SECS = 10L

    /** Read deadline for ordinary API calls. */
    const val READ_TIMEOUT_SECS = 30L

    /**
     * SSE read timeout. The server sends a keep-alive every 30s, so a connection silent for
     * longer than this is treated as dead and reconnected.
     */
    const val SSE_TIMEOUT_SECS = 90L

    /** WebSocket ping interval, which is how a half-open connection is detected. */
    const val WS_PING_INTERVAL_SECS = 30L

    /** Upload deadline. A real file transfer is not a hung request. */
    const val UPLOAD_TIMEOUT_SECS = 120L

    // ── Connection behaviour ──
    /** Poll interval in poll mode. */
    const val POLL_INTERVAL_MS = 5000L

    /**
     * Quiet period after the last initial-sync batch before the dashboard title drops its
     * "Updating..." state. Also used when the backlog is empty, so a fresh connection settles.
     */
    const val SYNC_SETTLE_MS = 2000L

    /** First reconnect delay; doubles up to [RECONNECT_MAX_MS]. */
    const val RECONNECT_BASE_MS = 5000L

    /** Ceiling on the reconnect backoff. */
    const val RECONNECT_MAX_MS = 120_000L

    // ── Notifications ──
    /** Silence required before a burst of messages is notified. */
    const val DEBOUNCE_DELAY_MS = 3000L

    /** Ceiling on the debounce window, so a continuous stream still flushes. */
    const val MAX_DEBOUNCE_WAIT_MS = 10_000L

    /**
     * Above this many, a burst becomes one summary notification instead of many.
     */
    const val BATCH_NOTIFICATION_THRESHOLD = 5

    // ── Storage ──
    /**
     * Newest messages kept; older ones are evicted as new ones arrive.
     */
    const val MAX_MESSAGES = 15_000

    /**
     * Largest attachment the client will auto-download.
     */
    const val MAX_AUTO_DOWNLOAD_SIZE = 5 * 1024 * 1024L

    /**
     * Auto-downloaded images kept on disk; older ones are evicted as new ones arrive.
     */
    const val MAX_CACHED_IMAGES = 200
}
