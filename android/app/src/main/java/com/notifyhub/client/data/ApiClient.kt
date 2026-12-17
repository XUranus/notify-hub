package com.notifyhub.client.data

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.notifyhub.client.Constants
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source
import java.io.InputStream
import java.util.concurrent.TimeUnit

class PollException(val code: Int, message: String) : Exception(message)

class ApiClient(private val serverUrl: String, private val jwtToken: String) {
    // One client for the whole app. Every ApiClient used to build its own, and
    // tryAutoDownloadImage built another per image, so each carried a separate connection pool and
    // dispatcher and connection reuse never happened on the paths that need it most.
    private val client: OkHttpClient get() = http

    private val gson = Gson()
    private val JSON = "application/json; charset=utf-8".toMediaType()

    companion object {
        private const val TAG = "ApiClient"

        /** The app-wide HTTP client. Timeouts are refined per call with newBuilder(). */
        private val http: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(Constants.CONNECT_TIMEOUT_SECS, TimeUnit.SECONDS)
                .readTimeout(Constants.READ_TIMEOUT_SECS, TimeUnit.SECONDS)
                .build()
        }

        /**
         * The same client, for callers outside this class that need plain HTTP (image downloads).
         * Exposed so they share the connection pool instead of each building their own client.
         */
        val downloadClient: OkHttpClient get() = http


        /**
         * Login with username/email + password. Returns JWT token on success.
         */
        fun login(serverUrl: String, username: String, password: String): Result<String> {
            // Reuses the app-wide client rather than building a one-shot one.
            val httpClient = http
            val gsonInstance = Gson()
            val jsonType = "application/json; charset=utf-8".toMediaType()

            val body = gsonInstance.toJson(mapOf(
                "emailOrUsername" to username,
                "password" to password
            ))

            val request = Request.Builder()
                .url("${serverUrl.trimEnd('/')}/api/auth/login")
                .post(body.toRequestBody(jsonType))
                .build()

            return try {
                httpClient.newCall(request).execute().use { resp ->
                    val respBody = resp.body?.string() ?: ""
                    if (!resp.isSuccessful) {
                        val errorMsg = try {
                            val parsed = gsonInstance.fromJson(respBody, Map::class.java) as? Map<*, *>
                            parsed?.get("error")?.toString() ?: "HTTP ${resp.code}"
                        } catch (_: Exception) { "HTTP ${resp.code}" }
                        return Result.failure(Exception(errorMsg))
                    }
                    val parsed = gsonInstance.fromJson(respBody, Map::class.java) as? Map<*, *>
                    @Suppress("UNCHECKED_CAST")
                    val data = parsed?.get("data") as? Map<String, Any>
                    val token = data?.get("token")?.toString()
                    if (token.isNullOrBlank()) {
                        return Result.failure(Exception("No token in response"))
                    }
                    AppLogger.i(TAG, "Login successful for user=$username")
                    Result.success(token)
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "Login error", e)
                Result.failure(e)
            }
        }
    }

    fun register(uuid: String, name: String, fcmToken: String? = null, clearFcmToken: Boolean = false, deviceType: String? = null): Boolean =
        registerDetailed(uuid, name, fcmToken, clearFcmToken, deviceType) == RegisterResult.OK

    /**
     * Register and report why it failed.
     *
     * A 403 means the server already has this uuid under another account; callers rotate the
     * uuid and retry instead of treating it as a transient network failure (which used to leave
     * the app permanently unable to register while every connection appeared to work).
     */
    fun registerDetailed(
        uuid: String,
        name: String,
        fcmToken: String? = null,
        clearFcmToken: Boolean = false,
        deviceType: String? = null,
    ): RegisterResult {
        val arch = (System.getProperty("os.arch") as? String) ?: "arm64"
        val payload = mutableMapOf<String, Any>(
            "uuid" to uuid,
            "name" to name,
            "os" to "android",
            "arch" to arch,
            "desktop" to "Android",
            // Read from the build rather than a literal: this said 0.6.2 in three places in the
            // Android tree alone, with nothing keeping them in step with versionName.
            "appVersion" to com.notifyhub.client.BuildConfig.VERSION_NAME
        )
        if (deviceType != null) {
            payload["deviceType"] = deviceType
        }
        if (!fcmToken.isNullOrBlank()) {
            payload["fcmToken"] = fcmToken
        } else if (clearFcmToken) {
            // The server keeps the stored token when the field is omitted, so an explicit
            // empty string is the only way to actually stop server-side FCM delivery.
            payload["fcmToken"] = ""
        }
        val body = gson.toJson(payload)

        val request = Request.Builder()
            .url("${serverUrl.trimEnd('/')}/api/user/push/register")
            .post(body.toRequestBody(JSON))
            .header("Authorization", "Bearer $jwtToken")
            .build()

        return try {
            client.newCall(request).execute().use { resp ->
                when {
                    resp.isSuccessful -> {
                        AppLogger.i(TAG, "Client registered")
                        RegisterResult.OK
                    }
                    resp.code == 403 -> {
                        AppLogger.w(TAG, "Register forbidden: uuid belongs to another account")
                        RegisterResult.FORBIDDEN
                    }
                    resp.code == 401 -> {
                        AppLogger.w(TAG, "Register unauthorized: JWT expired")
                        RegisterResult.UNAUTHORIZED
                    }
                    else -> {
                        AppLogger.w(TAG, "Register failed: ${resp.code}")
                        RegisterResult.FAILED
                    }
                }
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Register error", e)
            RegisterResult.FAILED
        }
    }

    /**
     * Remove this install's server-side registration, including its undelivered backlog.
     * Called on logout so the account being left cannot keep the device as a push target.
     */
    fun deleteClient(uuid: String): Boolean {
        val request = Request.Builder()
            .url("${serverUrl.trimEnd('/')}/api/user/push/clients/$uuid")
            .delete()
            .header("Authorization", "Bearer $jwtToken")
            .build()

        return try {
            client.newCall(request).execute().use { resp ->
                // 404 is success for this purpose: the row is already gone.
                val ok = resp.isSuccessful || resp.code == 404
                if (!ok) AppLogger.w(TAG, "Delete client failed: ${resp.code}")
                ok
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Delete client error", e)
            false
        }
    }

    enum class RegisterResult { OK, FORBIDDEN, UNAUTHORIZED, FAILED }

    fun updateClient(uuid: String, name: String): Boolean {
        val body = gson.toJson(mapOf(
            "uuid" to uuid,
            "name" to name,
        ))

        val request = Request.Builder()
            .url("${serverUrl.trimEnd('/')}/api/user/push/client")
            .patch(body.toRequestBody(JSON))
            .header("Authorization", "Bearer $jwtToken")
            .build()

        return try {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    AppLogger.w(TAG, "Update client failed: ${resp.code}")
                } else {
                    AppLogger.i(TAG, "Client updated")
                }
                resp.isSuccessful
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Update client error", e)
            false
        }
    }

    /** Returns true if the response was a 401 (JWT expired) */
    fun isJwtExpired(code: Int): Boolean = code == 401

    fun poll(uuid: String): List<PushMessage> {
        val request = Request.Builder()
            .url("${serverUrl.trimEnd('/')}/api/user/push/poll?uuid=$uuid")
            .get()
            .header("Authorization", "Bearer $jwtToken")
            .build()

        return try {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    AppLogger.w(TAG, "Poll failed: ${resp.code}")
                    return emptyList()
                }
                val body = resp.body?.string() ?: return emptyList()
                val type = object : TypeToken<ApiResponse<List<PushMessage>>>() {}.type
                val apiResp: ApiResponse<List<PushMessage>> = gson.fromJson(body, type)
                AppLogger.d(TAG, "Poll returned ${apiResp.data?.size ?: 0} messages")
                apiResp.data ?: emptyList()
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Poll error", e)
            emptyList()
        }
    }

    fun pollRawResponse(uuid: String): Pair<Int, List<PushMessage>> {
        val request = Request.Builder()
            .url("${serverUrl.trimEnd('/')}/api/user/push/poll?uuid=$uuid")
            .get()
            .header("Authorization", "Bearer $jwtToken")
            .build()

        return client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                AppLogger.w(TAG, "Poll failed: ${resp.code}")
                throw PollException(resp.code, "HTTP ${resp.code}")
            }
            val body = resp.body?.string() ?: throw PollException(resp.code, "Empty response body")
            val type = object : TypeToken<ApiResponse<List<PushMessage>>>() {}.type
            val apiResp: ApiResponse<List<PushMessage>> = gson.fromJson(body, type)
            val messages = apiResp.data ?: emptyList()
            AppLogger.d(TAG, "Poll returned ${messages.size} messages, code=${resp.code}")
            Pair(resp.code, messages)
        }
    }

    /**
     * Fetch one push message by its push id with the full body and metadata.
     *
     * FCM data payloads are capped at 4 KB, so a long body can be truncated and optional
     * fields dropped in the wake-up payload. Callers use this before persisting an FCM
     * message so local history/details retain the complete message.
     */
    fun getPushMessage(id: String): PushMessage? {
        val request = Request.Builder()
            .url("${serverUrl.trimEnd('/')}/api/user/push/messages/$id")
            .get()
            .header("Authorization", "Bearer $jwtToken")
            .build()

        return try {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    AppLogger.w(TAG, "Fetch push message failed: ${resp.code}")
                    return null
                }
                val body = resp.body?.string() ?: return null
                val type = object : TypeToken<ApiResponse<PushMessage>>() {}.type
                val apiResp: ApiResponse<PushMessage> = gson.fromJson(body, type)
                apiResp.data
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Fetch push message error", e)
            null
        }
    }

    /** List server topics so older local messages can be repaired with current metadata/icons. */
    fun getTopics(): List<TopicInfo> {
        val request = Request.Builder()
            .url("${serverUrl.trimEnd('/')}/api/user/topics?limit=200")
            .get()
            .header("Authorization", "Bearer $jwtToken")
            .build()

        return try {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    AppLogger.w(TAG, "List topics failed: ${resp.code}")
                    return emptyList()
                }
                val body = resp.body?.string() ?: return emptyList()
                val type = object : TypeToken<ApiResponse<List<TopicInfo>>>() {}.type
                val apiResp: ApiResponse<List<TopicInfo>> = gson.fromJson(body, type)
                apiResp.data ?: emptyList()
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "List topics error", e)
            emptyList()
        }
    }

    /**
     * Acknowledge messages on the server so they won't be re-delivered via poll.
     *
     * Returns whether the server accepted them. It used to swallow every exception and return
     * Unit, so the three-attempt retry loop in PollService could never observe a failure and was
     * dead code — a failed ack was neither retried nor reported.
     */
    fun ack(uuid: String, ids: List<String>): Boolean {
        if (ids.isEmpty()) return true
        val body = gson.toJson(mapOf("uuid" to uuid, "messageIds" to ids))
        val request = Request.Builder()
            .url("${serverUrl.trimEnd('/')}/api/user/push/ack")
            .post(body.toRequestBody(JSON))
            .header("Authorization", "Bearer $jwtToken")
            .build()
        return try {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    AppLogger.w(TAG, "Ack failed: ${resp.code}")
                    false
                } else {
                    AppLogger.d(TAG, "Acked ${ids.size} messages")
                    true
                }
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Ack error", e)
            false
        }
    }

    fun send(
        channel: String,
        to: String,
        subject: String? = null,
        body: String? = null,
        tags: List<String>? = null,
        priority: Int? = null,
        url: String? = null,
        format: String? = null,
        idempotencyKey: String? = null,
        attachmentName: String? = null,
        attachmentUrl: String? = null,
    ): Result<String> {
        val payload = mutableMapOf<String, Any>(
            "channel" to channel,
            "to" to to,
        )
        subject?.let { payload["subject"] = it }
        body?.let { payload["body"] = it }
        tags?.takeIf { it.isNotEmpty() }?.let { payload["tags"] = it }
        priority?.let { payload["priority"] = it }
        url?.let { payload["url"] = it }
        format?.let { payload["format"] = it }
        // The server deduplicates on this key, so a double-tap cannot deliver twice.
        idempotencyKey?.let { payload["idempotencyKey"] = it }
        if (attachmentName != null) {
            val att = mutableMapOf<String, Any>("name" to attachmentName)
            attachmentUrl?.let { att["url"] = it }
            payload["attachment"] = att
        }

        val jsonBody = gson.toJson(payload)
        val request = Request.Builder()
            .url("${serverUrl.trimEnd('/')}/api/v1/send")
            .post(jsonBody.toRequestBody(JSON))
            .header("Authorization", "Bearer $jwtToken")
            .build()

        return try {
            client.newCall(request).execute().use { resp ->
                val respBody = resp.body?.string() ?: ""
                if (!resp.isSuccessful) {
                    val errorMsg = try {
                        val parsed = gson.fromJson(respBody, Map::class.java) as? Map<*, *>
                        parsed?.get("error")?.toString() ?: "HTTP ${resp.code}"
                    } catch (_: Exception) { "HTTP ${resp.code}" }
                    return Result.failure(Exception(errorMsg))
                }
                val parsed = gson.fromJson(respBody, Map::class.java) as? Map<*, *>
                val data = parsed?.get("data") as? Map<*, *>
                val messageId = data?.get("messageId")?.toString() ?: ""
                AppLogger.i(TAG, "Message sent to=$to channel=$channel")
                Result.success(messageId)
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Send error", e)
            Result.failure(e)
        }
    }

    data class UploadQuota(
        val maxFileSize: Long?,    // null = unlimited (admin)
        val maxTotalSize: Long?,   // null = unlimited (admin)
        val usedBytes: Long,
        val remainingBytes: Long?, // null = unlimited (admin)
        val fileCount: Int,
        val isAdmin: Boolean,
    )
    fun getUploadQuota(): Result<UploadQuota> {
        val request = Request.Builder()
            .url("${serverUrl.trimEnd('/')}/api/user/upload/quota")
            .get()
            .header("Authorization", "Bearer $jwtToken")
            .build()

        return try {
            client.newCall(request).execute().use { resp ->
                val body = resp.body?.string() ?: ""
                if (!resp.isSuccessful) {
                    val errorMsg = try {
                        val parsed = gson.fromJson(body, Map::class.java) as? Map<*, *>
                        parsed?.get("error")?.toString() ?: "HTTP ${resp.code}"
                    } catch (_: Exception) { "HTTP ${resp.code}" }
                    return Result.failure(Exception(errorMsg))
                }
                val parsed = gson.fromJson(body, Map::class.java) as? Map<*, *>
                @Suppress("UNCHECKED_CAST")
                val data = parsed?.get("data") as? Map<String, Any> ?: return Result.failure(Exception("No data"))
                AppLogger.d(TAG, "Upload quota fetched")
                // These names are the contract both clients already read — the desktop client in
                // ComposeModal.tsx reads maxFileSize and remainingBytes too. The server used to
                // answer with only {used, limit}, so every field here resolved to null and both
                // guards in the composer were skipped.
                Result.success(UploadQuota(
                    maxFileSize = (data["maxFileSize"] as? Number)?.toLong(),
                    maxTotalSize = (data["maxTotalSize"] as? Number)?.toLong(),
                    usedBytes = (data["usedBytes"] as? Number)?.toLong() ?: 0L,
                    remainingBytes = (data["remainingBytes"] as? Number)?.toLong(),
                    fileCount = (data["fileCount"] as? Number)?.toInt() ?: 0,
                    isAdmin = data["isAdmin"] as? Boolean ?: false,
                ))
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Get upload quota error", e)
            Result.failure(e)
        }
    }

    fun uploadFile(
        fileName: String,
        mimeType: String,
        inputStream: InputStream,
        declaredSize: Long = -1L,
    ): Result<Map<String, Any?>> {
        // The whole file used to be read into a ByteArray here, with no cap. A large pick threw
        // OutOfMemoryError — an Error, so the caller's `catch (e: Exception)` never saw it and the
        // process died. The stream is now passed straight to OkHttp, which writes it out in
        // chunks, so peak memory is bounded by the buffer rather than by the file.
        val body = object : okhttp3.RequestBody() {
            override fun contentType() = mimeType.toMediaTypeOrNull()
            override fun contentLength(): Long = declaredSize
            override fun writeTo(sink: BufferedSink) {
                inputStream.source().use { source -> sink.writeAll(source) }
            }
        }

        val requestBody = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", fileName, body)
            .build()

        val request = Request.Builder()
            .url("${serverUrl.trimEnd('/')}/api/user/upload")
            .post(requestBody)
            .header("Authorization", "Bearer $jwtToken")
            .build()

        // Uploads get their own deadline: a long transfer on a slow link is not a hung request.
        val uploadClient = http.newBuilder()
            .readTimeout(Constants.UPLOAD_TIMEOUT_SECS, TimeUnit.SECONDS)
            .writeTimeout(Constants.UPLOAD_TIMEOUT_SECS, TimeUnit.SECONDS)
            .callTimeout(Constants.UPLOAD_TIMEOUT_SECS, TimeUnit.SECONDS)
            .build()

        return try {
            uploadClient.newCall(request).execute().use { resp ->
                val bodyText = resp.body?.string() ?: ""
                if (!resp.isSuccessful) {
                    val errorMsg = try {
                        val parsed = gson.fromJson(bodyText, Map::class.java) as? Map<*, *>
                        parsed?.get("error")?.toString() ?: "HTTP ${resp.code}"
                    } catch (_: Exception) { "HTTP ${resp.code}" }
                    return Result.failure(Exception(errorMsg))
                }
                val parsed = gson.fromJson(bodyText, Map::class.java) as? Map<*, *>
                @Suppress("UNCHECKED_CAST")
                val data = parsed?.get("data") as? Map<String, Any?> ?: return Result.failure(Exception("No data"))
                AppLogger.i(TAG, "Uploaded file=$fileName")
                Result.success(data)
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Upload file error", e)
            Result.failure(e)
        }
    }

    fun deleteTopic(topicId: String): Boolean {
        val request = Request.Builder()
            .url("${serverUrl.trimEnd('/')}/api/v1/topic/$topicId")
            .delete()
            .header("Authorization", "Bearer $jwtToken")
            .build()

        return try {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    AppLogger.w(TAG, "Delete topic failed: ${resp.code}")
                } else {
                    AppLogger.i(TAG, "Topic deleted")
                }
                resp.isSuccessful
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Delete topic error", e)
            false
        }
    }

    fun listClients(): List<Map<String, Any?>> {
        val request = Request.Builder()
            .url("${serverUrl.trimEnd('/')}/api/user/clients")
            .get()
            .header("Authorization", "Bearer $jwtToken")
            .build()

        return try {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    AppLogger.w(TAG, "List clients failed: ${resp.code}")
                    return emptyList()
                }
                val body = resp.body?.string() ?: return emptyList()
                val type = object : TypeToken<ApiResponse<List<Map<String, Any>>>>() {}.type
                val apiResp: ApiResponse<List<Map<String, Any>>> = gson.fromJson(body, type)
                @Suppress("UNCHECKED_CAST")
                val clients = apiResp.data as? List<Map<String, Any?>> ?: emptyList()
                AppLogger.d(TAG, "Listed ${clients.size} clients")
                clients
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "List clients error", e)
            emptyList()
        }
    }
}
