package com.notifyhub.client.ui

import android.content.Context
import android.widget.Toast
import com.notifyhub.client.data.ApiClient
import com.notifyhub.client.data.AppLogger
import com.notifyhub.client.data.ClientConfig
import com.notifyhub.client.data.ConfigStore
import com.notifyhub.client.data.DeviceId
import com.notifyhub.client.data.I18n

/**
 * Shared helper for the login-then-register flow used by ConfigScreen and SettingsScreen.
 * Uses Thread + Handler to avoid Compose coroutine lifecycle issues.
 */
object ConnectHelper {

    private const val TAG = "ConnectHelper"

    /**
     * Register with this install's uuid, rotating it once if the server says it belongs to
     * another account. The deterministic device uuid survives re-installs, so logging in as a
     * different user on the same device used to hit 403 forever with no way forward.
     * Returns the uuid that was actually registered and whether registration succeeded.
     */
    private fun registerWithUuidRecovery(
        context: Context,
        api: ApiClient,
        clientUuid: String,
        clientName: String,
    ): Pair<String, Boolean> {
        var uuid = clientUuid
        val deviceType = DeviceId.formFactor(context)
        var result = api.registerDetailed(uuid, clientName, deviceType = deviceType)
        if (result == ApiClient.RegisterResult.FORBIDDEN) {
            AppLogger.w(TAG, "Uuid belongs to another account, rotating and retrying")
            uuid = ConfigStore.rotateClientUuid(context)
            result = api.registerDetailed(uuid, clientName, deviceType = deviceType)
        }
        return uuid to (result == ApiClient.RegisterResult.OK)
    }

    /**
     * Connect via JWT (from QR code): register with existing JWT, save config.
     */
    fun connectWithJwt(
        context: Context,
        serverUrl: String,
        jwt: String,
        clientUuid: String,
        clientName: String,
        onSuccess: (ClientConfig) -> Unit,
        onError: (String) -> Unit
    ) {
        Thread {
            try {
                AppLogger.d(TAG, "connectWithJwt: registering...")
                val api = ApiClient(serverUrl, jwt)
                val (registeredUuid, registered) = registerWithUuidRecovery(context, api, clientUuid, clientName)
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    if (registered) {
                        val newConfig = ClientConfig(
                            serverUrl = serverUrl,
                            username = "",
                            password = "",
                            jwtToken = jwt,
                            clientUuid = registeredUuid,
                            clientName = clientName
                        )
                        ConfigStore.save(context, newConfig)
                        onSuccess(newConfig)
                    } else {
                        onError(I18n["settings_connect_failed"])
                    }
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "connectWithJwt failed", e)
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    onError(e.message ?: I18n["settings_connect_failed"])
                }
            }
        }.start()
    }

    /**
     * Connect via username/password: login → get JWT → register → save config.
     */
    fun connectWithCredentials(
        context: Context,
        serverUrl: String,
        username: String,
        password: String,
        clientUuid: String,
        clientName: String,
        onSuccess: (ClientConfig) -> Unit,
        onError: (String) -> Unit
    ) {
        Thread {
            try {
                AppLogger.d(TAG, "connectWithCredentials: logging in...")
                val loginResult = ApiClient.login(serverUrl, username, password)
                if (loginResult.isFailure) {
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        onError(loginResult.exceptionOrNull()?.message ?: I18n["settings_connect_failed"])
                    }
                    return@Thread
                }
                val jwt = loginResult.getOrThrow()
                val api = ApiClient(serverUrl, jwt)
                val (registeredUuid, registered) = registerWithUuidRecovery(context, api, clientUuid, clientName)
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    if (registered) {
                        val newConfig = ClientConfig(serverUrl, username, password, jwt, registeredUuid, clientName)
                        ConfigStore.save(context, newConfig)
                        onSuccess(newConfig)
                    } else {
                        onError(I18n["settings_connect_failed"])
                    }
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "connectWithCredentials failed", e)
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    onError(e.message ?: I18n["settings_connect_failed"])
                }
            }
        }.start()
    }
}
