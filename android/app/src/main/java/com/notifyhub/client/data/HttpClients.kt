package com.notifyhub.client.data

import com.notifyhub.client.Constants
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Process-wide OkHttp clients for long-lived push transports.
 *
 * Creating one client per SseClient/WsClient instance leaked a dispatcher thread pool and
 * connection pool on every reconnect; reusing these also lets healthy connections be pooled.
 */
object HttpClients {
    val sse: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(Constants.CONNECT_TIMEOUT_SECS, TimeUnit.SECONDS)
            // Keep-alives arrive every 30s, so silence beyond SSE_TIMEOUT_SECS means the
            // connection is dead and should be re-established.
            .readTimeout(Constants.SSE_TIMEOUT_SECS, TimeUnit.SECONDS)
            .build()
    }

    val ws: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(Constants.CONNECT_TIMEOUT_SECS, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .pingInterval(Constants.WS_PING_INTERVAL_SECS, TimeUnit.SECONDS)
            .build()
    }
}
