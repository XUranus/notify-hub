package com.notifyhub.client.data

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject

data class ClientConfig(
    val serverUrl: String,
    val username: String,
    val password: String,
    val jwtToken: String,
    val clientUuid: String,
    val clientName: String
)

object ConfigStore {
    private const val PREFS_NAME = "notifyhub_config"

    // Observable theme state for Compose recomposition
    var themeMode by mutableIntStateOf(0)
        private set
    var colorSchemeIdx by mutableIntStateOf(0)
        private set

    fun init(context: Context) {
        themeMode = getThemeMode(context)
        colorSchemeIdx = getColorScheme(context)
    }
    private const val KEY_SERVER_URL = "server_url"
    private const val KEY_USERNAME = "username"
    private const val KEY_PASSWORD = "password"
    private const val KEY_JWT_TOKEN = "jwt_token"
    private const val KEY_CLIENT_UUID = "client_uuid"
    private const val KEY_CLIENT_NAME = "client_name"
    private const val KEY_LAST_USERNAME = "last_username"

    private fun prefs(context: Context): SharedPreferences {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    // ── Credential storage ──
    // Password and JWT are sealed with SecretBox (AndroidKeyStore AES-GCM) before they touch
    // disk. Legacy plaintext from before the encryption existed is upgraded in place on the
    // first load after the update.

    @Volatile private var secretsUpgraded = false

    /** Read a credential field: sealed values are decrypted, legacy plaintext passes through.
     *  A value that cannot be decrypted (prefs restored onto a different device, where the
     *  Keystore key does not exist) reads as empty — the same state as a fresh install, so the
     *  login flow recovers instead of looping on a broken token. */
    private fun readSecret(p: SharedPreferences, key: String): String {
        val stored = p.getString(key, "") ?: ""
        if (stored.isEmpty() || !SecretBox.isSealed(stored)) return stored
        return SecretBox.unseal(stored) ?: ""
    }

    /** Seal a credential before writing. Falls back to plaintext (logged by SecretBox) on
     *  devices where the Keystore is unusable, so notifications keep working. */
    private fun sealSecret(value: String): String =
        if (value.isEmpty() || SecretBox.isSealed(value)) value else SecretBox.seal(value) ?: value

    private fun upgradeLegacySecrets(p: SharedPreferences) {
        if (secretsUpgraded) return
        secretsUpgraded = true
        for (key in listOf(KEY_PASSWORD, KEY_JWT_TOKEN)) {
            val stored = p.getString(key, "") ?: ""
            if (stored.isNotEmpty() && !SecretBox.isSealed(stored)) {
                SecretBox.seal(stored)?.let { sealed -> p.edit().putString(key, sealed).apply() }
            }
        }
    }

    fun load(context: Context): ClientConfig {
        val p = prefs(context)
        var uuid = p.getString(KEY_CLIENT_UUID, null)
        if (uuid == null) {
            uuid = DeviceId.generate(context)
            p.edit().putString(KEY_CLIENT_UUID, uuid).apply()
        }
        upgradeLegacySecrets(p)
        // Use last username for auto-fill if current username is empty
        val username = p.getString(KEY_USERNAME, "")?.ifBlank {
            p.getString(KEY_LAST_USERNAME, "") ?: ""
        } ?: ""
        val config = ClientConfig(
            serverUrl = p.getString(KEY_SERVER_URL, "") ?: "",
            username = username,
            password = readSecret(p, KEY_PASSWORD),
            jwtToken = readSecret(p, KEY_JWT_TOKEN),
            clientUuid = uuid,
            clientName = p.getString(KEY_CLIENT_NAME, android.os.Build.MODEL) ?: android.os.Build.MODEL
        )
        // Logged without the credentials or the client UUID. `load()` is called on nearly every
        // screen, and the UUID is this account's delivery address — worth keeping out of a log
        // that is readable on a debug build.
        AppLogger.d("ConfigStore", "Loaded config: serverUrl=${config.serverUrl}, configured=${!config.serverUrl.isBlank()}")
        return config
    }

    fun save(context: Context, config: ClientConfig) {
        prefs(context).edit().apply {
            putString(KEY_SERVER_URL, config.serverUrl)
            putString(KEY_USERNAME, config.username)
            putString(KEY_PASSWORD, sealSecret(config.password))
            putString(KEY_JWT_TOKEN, sealSecret(config.jwtToken))
            putString(KEY_CLIENT_NAME, config.clientName)
            apply()
        }
        AppLogger.i("ConfigStore", "Config saved")
    }

    fun saveJwtToken(context: Context, jwtToken: String) {
        prefs(context).edit().putString(KEY_JWT_TOKEN, sealSecret(jwtToken)).apply()
    }

    /**
     * Replace this install's client uuid with a fresh one.
     *
     * The uuid is the device's server-side identity, and the server refuses to move an existing
     * uuid to another account. Rotating lets a new account register cleanly instead of every
     * register returning 403 while the rest of the connection works.
     */
    fun rotateClientUuid(context: Context): String {
        val uuid = java.util.UUID.randomUUID().toString()
        prefs(context).edit().putString(KEY_CLIENT_UUID, uuid).apply()
        AppLogger.i("ConfigStore", "Client UUID rotated")
        return uuid
    }

    fun clearJwt(context: Context) {
        // Save username for auto-fill on next login
        val savedUsername = prefs(context).getString(KEY_USERNAME, "") ?: ""
        prefs(context).edit()
            .putString(KEY_JWT_TOKEN, "")
            .putString(KEY_USERNAME, "")
            .putString(KEY_PASSWORD, "")
            .putString(KEY_LAST_USERNAME, savedUsername)
            .apply()
        AppLogger.i("ConfigStore", "JWT cleared")
    }

    fun isConfigured(context: Context): Boolean {
        val p = prefs(context)
        return !p.getString(KEY_SERVER_URL, "").isNullOrBlank()
                && (!p.getString(KEY_USERNAME, "").isNullOrBlank()
                || !p.getString(KEY_JWT_TOKEN, "").isNullOrBlank())
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
        AppLogger.i("ConfigStore", "All config cleared")
    }

    // Mute notification support
    private const val KEY_MUTE_UNTIL = "mute_until"

    fun getMuteUntil(context: Context): Long {
        return prefs(context).getLong(KEY_MUTE_UNTIL, 0)
    }

    fun isMuted(context: Context): Boolean {
        return System.currentTimeMillis() < getMuteUntil(context)
    }

    fun setMute(context: Context, durationMillis: Long) {
        val until = if (durationMillis <= 0) 0 else System.currentTimeMillis() + durationMillis
        prefs(context).edit().putLong(KEY_MUTE_UNTIL, until).apply()
    }

    fun clearMute(context: Context) {
        prefs(context).edit().putLong(KEY_MUTE_UNTIL, 0).apply()
    }

    // Auto-clean messages support
    private const val KEY_AUTO_CLEAN_DAYS = "auto_clean_days"

    fun getAutoCleanDays(context: Context): Int {
        return prefs(context).getInt(KEY_AUTO_CLEAN_DAYS, 0)
    }

    fun setAutoCleanDays(context: Context, days: Int) {
        prefs(context).edit().putInt(KEY_AUTO_CLEAN_DAYS, days).apply()
    }

    // Theme support
    private const val KEY_THEME_MODE = "theme_mode"       // 0=system, 1=light, 2=dark
    private const val KEY_COLOR_SCHEME = "color_scheme"   // 0=indigo, 1=blue, 2=teal, 3=green, 4=orange, 5=red, 6=purple

    fun getThemeMode(context: Context): Int = prefs(context).getInt(KEY_THEME_MODE, 0)
    fun setThemeMode(context: Context, mode: Int) {
        prefs(context).edit().putInt(KEY_THEME_MODE, mode).apply()
        themeMode = mode
    }

    fun getColorScheme(context: Context): Int = prefs(context).getInt(KEY_COLOR_SCHEME, 0)
    fun setColorScheme(context: Context, scheme: Int) {
        prefs(context).edit().putInt(KEY_COLOR_SCHEME, scheme).apply()
        colorSchemeIdx = scheme
    }

    // Auto-download images support
    private const val KEY_AUTO_DOWNLOAD_IMAGES = "auto_download_images"

    fun getAutoDownloadImages(context: Context): Boolean = prefs(context).getBoolean(KEY_AUTO_DOWNLOAD_IMAGES, false)
    fun setAutoDownloadImages(context: Context, enabled: Boolean) = prefs(context).edit().putBoolean(KEY_AUTO_DOWNLOAD_IMAGES, enabled).apply()

    // Logging support
    private const val KEY_LOG_ENABLED = "log_enabled"
    private const val KEY_LOG_LEVEL = "log_level"   // 0=DEBUG, 1=INFO, 2=WARN, 3=ERROR

    fun isLogEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_LOG_ENABLED, true)
    fun setLogEnabled(context: Context, enabled: Boolean) = prefs(context).edit().putBoolean(KEY_LOG_ENABLED, enabled).apply()

    fun getLogLevel(context: Context): Int = prefs(context).getInt(KEY_LOG_LEVEL, 1)
    fun setLogLevel(context: Context, level: Int) = prefs(context).edit().putInt(KEY_LOG_LEVEL, level).apply()

    // Topic view mode: "messages" | "topics"
    private const val KEY_VIEW_MODE = "view_mode"

    fun getViewMode(context: Context): String = prefs(context).getString(KEY_VIEW_MODE, "messages") ?: "messages"
    fun setViewMode(context: Context, mode: String) = prefs(context).edit().putString(KEY_VIEW_MODE, mode).apply()

    // Connection mode: "sse" | "ws" | "poll"
    private const val KEY_CONNECTION_MODE = "connection_mode"

    fun getConnectionMode(context: Context): String = prefs(context).getString(KEY_CONNECTION_MODE, "sse") ?: "sse"
    fun setConnectionMode(context: Context, mode: String) = prefs(context).edit().putString(KEY_CONNECTION_MODE, mode).apply()

    // ── FCM Settings ──
    private const val KEY_FCM_ENABLED = "fcm_enabled"
    fun isFcmEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_FCM_ENABLED, true)
    fun setFcmEnabled(context: Context, enabled: Boolean) = prefs(context).edit().putBoolean(KEY_FCM_ENABLED, enabled).apply()

    // ── FCM Token Timeout ──
    private const val KEY_FCM_TOKEN_TIMEOUT = "fcm_token_timeout"
    fun getFcmTokenTimeout(context: Context): Long {
        val value = prefs(context).getString(KEY_FCM_TOKEN_TIMEOUT, "3000") ?: "3000"
        return value.toLongOrNull() ?: 3000L
    }
    fun setFcmTokenTimeout(context: Context, timeoutMs: Long) {
        prefs(context).edit().putString(KEY_FCM_TOKEN_TIMEOUT, timeoutMs.toString()).apply()
    }

    // ── Keep-Alive Settings ──
    // Master switch — controls all keep-alive strategies
    private const val KEY_KEEP_ALIVE_ENABLED = "keep_alive_enabled"
    fun isKeepAliveEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_KEEP_ALIVE_ENABLED, true)
    fun setKeepAliveEnabled(context: Context, enabled: Boolean) = prefs(context).edit().putBoolean(KEY_KEEP_ALIVE_ENABLED, enabled).apply()

    // WorkManager periodic health check (checks service every 15 min)
    private const val KEY_KEEP_ALIVE_WORKMANAGER = "keep_alive_workmanager"
    fun isKeepAliveWorkManagerEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_KEEP_ALIVE_WORKMANAGER, true)
    fun setKeepAliveWorkManagerEnabled(context: Context, enabled: Boolean) = prefs(context).edit().putBoolean(KEY_KEEP_ALIVE_WORKMANAGER, enabled).apply()

    // Restart service when user swipes away from recents (onTaskRemoved)
    private const val KEY_KEEP_ALIVE_TASK_REMOVED = "keep_alive_task_removed"
    fun isKeepAliveTaskRemovedEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_KEEP_ALIVE_TASK_REMOVED, true)
    fun setKeepAliveTaskRemovedEnabled(context: Context, enabled: Boolean) = prefs(context).edit().putBoolean(KEY_KEEP_ALIVE_TASK_REMOVED, enabled).apply()

    // Auto-start service after device reboot
    private const val KEY_KEEP_ALIVE_BOOT = "keep_alive_boot"
    fun isKeepAliveBootEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_KEEP_ALIVE_BOOT, true)
    fun setKeepAliveBootEnabled(context: Context, enabled: Boolean) = prefs(context).edit().putBoolean(KEY_KEEP_ALIVE_BOOT, enabled).apply()

    // Auto-restart service if found dead (used by WorkManager worker)
    private const val KEY_KEEP_ALIVE_SERVICE_RESTART = "keep_alive_service_restart"
    fun isKeepAliveServiceRestartEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_KEEP_ALIVE_SERVICE_RESTART, true)
    fun setKeepAliveServiceRestartEnabled(context: Context, enabled: Boolean) = prefs(context).edit().putBoolean(KEY_KEEP_ALIVE_SERVICE_RESTART, enabled).apply()

    // Backup & Restore

    /**
     * The prefs files this app actually writes.
     *
     * The list was `notifyhub_config`, `notifyhub_messages` and `notifyhub_prefs`. Two problems:
     * `notifyhub_messages` is not a file this app has ever written to (messages live in Room, and
     * the legacy cache was named `messages`), and I18n writes the language to `notifyhub_prefs`,
     * which is here — so the correct set is these two. Messages themselves are not included;
     * exporting them is a separate feature this backup never had.
     */
    private val ALL_PREFS = listOf(PREFS_NAME, I18N_PREFS_NAME)

    private const val I18N_PREFS_NAME = "notifyhub_prefs"

    /** Keys that are credentials and are excluded from a backup unless explicitly included. */
    private val SECRET_KEYS = setOf(KEY_PASSWORD, KEY_JWT_TOKEN)

    /** Marks a file as one of ours, so an unrelated JSON cannot be mistaken for a backup. */
    private const val BACKUP_MARKER = "notifyhub_backup"
    private const val BACKUP_VERSION = 1

    /**
     * Serialise settings to JSON.
     *
     * `includeSecrets` defaults to false: the file is named like something you would share or sync,
     * and `notifyhub_config` holds the account password and a live JWT, so the default export used
     * to carry full credentials into Downloads or a cloud drive. With `includeSecrets = true` the
     * exported values are the Keystore-sealed forms — they decrypt only on this device, so a
     * backup restored elsewhere yields empty credentials and a fresh login instead of a live
     * session, and only values saved after this encryption existed are sealed at all.
     */
    fun backupToJson(context: Context, includeSecrets: Boolean = false): String {
        val root = JSONObject()
        root.put(BACKUP_MARKER, BACKUP_VERSION)
        for (name in ALL_PREFS) {
            val sp = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            val obj = JSONObject()
            for ((key, value) in sp.all) {
                if (!includeSecrets && key in SECRET_KEYS) continue
                obj.put(key, when (value) {
                    is String -> JSONObject().apply { put("type", "string"); put("value", value) }
                    is Int -> JSONObject().apply { put("type", "int"); put("value", value) }
                    is Long -> JSONObject().apply { put("type", "long"); put("value", value) }
                    is Float -> JSONObject().apply { put("type", "float"); put("value", value.toDouble()) }
                    is Boolean -> JSONObject().apply { put("type", "boolean"); put("value", value) }
                    else -> JSONObject().apply { put("type", "string"); put("value", value.toString()) }
                })
            }
            root.put(name, obj)
        }
        AppLogger.d("ConfigStore", "Backup created (secrets included: $includeSecrets)")
        return root.toString(2)
    }

    /**
     * Result of an attempted restore, so the UI can say what actually happened.
     */
    enum class RestoreResult { OK, NOT_A_BACKUP, FAILED }

    /**
     * Apply a backup.
     *
     * Validated, committed, and pruned. It used to fail only on a JSON parse error and skip
     * unknown files, so `{}` or any unrelated document returned true and the app restarted
     * claiming success; it flushed with `apply()` (asynchronous) while the caller immediately
     * called `Runtime.exit(0)`, so the restored settings could be lost; and it never pruned, so
     * stale keys from this device survived alongside the restored ones.
     */
    fun restoreFromJson(context: Context, json: String): RestoreResult {
        return try {
            val root = JSONObject(json)
            // Shape check: without this, any valid JSON at all counted as a successful restore.
            if (!root.has(BACKUP_MARKER)) {
                AppLogger.w("ConfigStore", "Not a NotifyHub backup (no marker)")
                return RestoreResult.NOT_A_BACKUP
            }
            for (name in ALL_PREFS) {
                if (!root.has(name)) continue
                val obj = root.getJSONObject(name)
                val editor = context.getSharedPreferences(name, Context.MODE_PRIVATE).edit()
                    // Replace, not merge: keys absent from the backup are cleared, so a restored
                    // device cannot keep this device's older account state alongside it.
                    .clear()
                for (key in obj.keys()) {
                    val entry = obj.getJSONObject(key)
                    when (entry.getString("type")) {
                        "string" -> editor.putString(key, entry.getString("value"))
                        "int" -> editor.putInt(key, entry.getInt("value"))
                        "long" -> editor.putLong(key, entry.getLong("value"))
                        "float" -> editor.putFloat(key, entry.getDouble("value").toFloat())
                        "boolean" -> editor.putBoolean(key, entry.getBoolean("value"))
                    }
                }
                // commit(), not apply(): the caller restarts the process immediately, and apply()
                // only schedules the write.
                if (!editor.commit()) {
                    AppLogger.e("ConfigStore", "restoreFromJson: commit failed for $name", null)
                    return RestoreResult.FAILED
                }
            }
            AppLogger.i("ConfigStore", "Backup restored")
            RestoreResult.OK
        } catch (e: Exception) {
            AppLogger.e("ConfigStore", "restoreFromJson failed", e)
            RestoreResult.FAILED
        }
    }
}
