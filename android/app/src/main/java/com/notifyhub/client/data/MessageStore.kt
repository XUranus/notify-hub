package com.notifyhub.client.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Whether an incoming copy of an existing message carries more content than the stored row.
 *
 * FCM data payloads are capped at 4 KB, so a message first saved from FCM can have a
 * truncated body and/or missing optional fields. A later SSE/WS/poll copy (or a fetched
 * full row) must replace those content fields while read/flag/local-image state is preserved.
 */
internal fun shouldReplaceContent(incoming: PushMessage, existing: MessageEntity): Boolean {
    if (incoming.body.length != existing.body.length) return incoming.body.length > existing.body.length
    if (incoming.title.length != existing.title.length) return incoming.title.length > existing.title.length
    val incomingMeta = listOfNotNull(
        incoming.tags, incoming.url, incoming.attachment, incoming.format,
        incoming.topicId, incoming.topicName, incoming.topicDisplayName,
        incoming.topicDescription, incoming.topicIcon,
    ).sumOf { it.length }
    val existingMeta = listOfNotNull(
        existing.tags, existing.url, existing.attachment, existing.format,
        existing.topicId, existing.topicName, existing.topicDisplayName,
        existing.topicDescription, existing.topicIcon,
    ).sumOf { it.length }
    return incomingMeta > existingMeta
}

object MessageStore {

    private const val TAG = "MessageStore"
    private const val PREF_NAME = "messages"
    private const val KEY_LIST = "list"
    private const val MAX_MESSAGES = com.notifyhub.client.Constants.MAX_MESSAGES

    private val gson = Gson()

    // ── Conversion helpers ──────────────────────────────────────────────────

    private val LEGACY_TIME_FORMAT = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val OUTPUT_TIME_FORMAT = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    /**
     * Parse the formats this app can be handed into a local date-time.
     *
     * Offset-aware forms are tried first, so a value that carries `Z` or `+08:00` keeps the
     * instant it names. That is the fix for a real shift: the old code always parsed the first 19
     * characters as UTC, while the FCM path formatted the device's *local* wall clock into a
     * `'Z'`-shaped string — so on UTC+8 every FCM message was stored eight hours in the future and
     * read as "just now" forever. A timestamp with no offset is now taken as local time, which is
     * what a bare wall clock actually means.
     *
     * minSdk is 26, so java.time is available without desugaring.
     */
    private fun parseToLocal(raw: String): java.time.LocalDateTime? {
        val s = raw.trim()
        try {
            return java.time.OffsetDateTime.parse(s)
                .atZoneSameInstant(java.time.ZoneId.systemDefault())
                .toLocalDateTime()
        } catch (_: Exception) { }
        // Offset-less ISO 8601, e.g. "2026-07-05T13:59:22.658"
        try { return java.time.LocalDateTime.parse(s) } catch (_: Exception) { }
        // Legacy local wall clock, e.g. "2026-07-05 13:59:22"
        try { return java.time.LocalDateTime.parse(s, LEGACY_TIME_FORMAT) } catch (_: Exception) { }
        return null
    }

    /** Normalize any accepted time format to the local "yyyy-MM-dd HH:mm:ss" we store. */
    fun normalizeTimeFormat(dateStr: String): String {
        val local = parseToLocal(dateStr)
        if (local == null) {
            AppLogger.w("MessageStore", "Date parse failed for: $dateStr")
            return dateStr
        }
        return local.format(OUTPUT_TIME_FORMAT)
    }

    /**
     * The same parse as epoch milliseconds, for relative-time display.
     * Returns null when the string is not a timestamp this app understands.
     */
    fun parseTimestampToMillis(dateStr: String): Long? =
        parseToLocal(dateStr)
            ?.atZone(java.time.ZoneId.systemDefault())
            ?.toInstant()
            ?.toEpochMilli()

    fun PushMessage.toEntity(): MessageEntity = MessageEntity(
        id = id,
        title = title ?: "",
        body = body,
        level = level ?: "INFO",
        receivedAt = createdAt?.let { normalizeTimeFormat(it) } ?: SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(System.currentTimeMillis()),
        isRead = false,
        flagged = false,
        tags = tags,
        priority = priority,
        url = url,
        attachment = attachment,
        format = format,
        topicId = topicId,
        topicName = topicName,
        topicDisplayName = topicDisplayName,
        topicDescription = topicDescription,
        topicIcon = null,
        topicIconId = topicIcon?.takeIf { it.isNotBlank() }?.let(::topicIconId),
    )

    fun MessageSummary.toLocal(): LocalMessage = LocalMessage(
        id = id,
        title = title,
        body = body,
        level = level,
        receivedAt = receivedAt,
        read = isRead,
        flagged = flagged,
        tags = tags,
        priority = priority,
        url = url,
        attachment = attachment,
        format = format,
        localImagePath = localImagePath,
        topicId = topicId,
        topicName = topicName,
        topicDisplayName = topicDisplayName,
        topicDescription = topicDescription,
        topicIcon = topicIcon,
        bodyLoaded = bodyLoaded,
    )

    private fun iconsFor(icons: List<String?>): List<TopicIconEntity> =
        icons
            .mapNotNull { icon -> icon?.takeIf { it.isNotBlank() } }
            .distinct()
            .map { icon -> TopicIconEntity(topicIconId(icon), icon) }

    fun MessageEntity.toLocal(): LocalMessage = LocalMessage(
        id = id,
        title = title,
        body = body,
        level = level,
        receivedAt = receivedAt,
        read = isRead,
        flagged = flagged,
        tags = tags,
        priority = priority,
        url = url,
        attachment = attachment,
        format = format,
        localImagePath = localImagePath,
        topicId = topicId,
        topicName = topicName,
        topicDisplayName = topicDisplayName,
        topicDescription = topicDescription,
        topicIcon = topicIcon,
    )

    fun LocalMessage.toEntity(): MessageEntity = MessageEntity(
        id = id,
        title = title,
        body = body,
        level = level,
        receivedAt = receivedAt,
        isRead = read,
        flagged = flagged,
        tags = tags,
        priority = priority,
        url = url,
        attachment = attachment,
        format = format,
        localImagePath = localImagePath,
        topicId = topicId,
        topicName = topicName,
        topicDisplayName = topicDisplayName,
        topicDescription = topicDescription,
        topicIcon = null,
        topicIconId = topicIcon?.takeIf { it.isNotBlank() }?.let(::topicIconId),
    )

    // ── Initialization / Migration ──────────────────────────────────────────

    private val migrationMutex = Mutex()
    @Volatile private var migrated = false

    /**
     * Move legacy SharedPreferences messages into Room once, serialized with all callers.
     * The old fire-and-forget launch set `migrated = true` first, so a concurrent delete/query
     * could race the insert and a failed migration was never retried.
     */
    private suspend fun ensureMigrated(context: Context) {
        if (migrated) return
        migrationMutex.withLock {
            if (migrated) return
            withContext(Dispatchers.IO) {
                val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                val json = prefs.getString(KEY_LIST, null)
                if (json == null) {
                    migrated = true
                    return@withContext
                }
                if (json == "[]" || json.isBlank()) {
                    prefs.edit().clear().apply()
                    migrated = true
                    return@withContext
                }
                val old: List<LocalMessage> = try {
                    val type = object : TypeToken<List<LocalMessage>>() {}.type
                    gson.fromJson(json, type)
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Migration parse failed", e)
                    return@withContext
                }
                if (old.isEmpty()) {
                    prefs.edit().clear().apply()
                    migrated = true
                    return@withContext
                }
                try {
                    val db = AppDatabase.getInstance(context)
                    val dao = db.messageDao()
                    val entities = old.map { it.toEntity() }
                    val icons = iconsFor(old.map { it.topicIcon })
                    // Insert and clear atomically from the app's perspective: a crash before the
                    // clear leaves prefs in place and the retry is idempotent (same message ids).
                    db.withTransaction {
                        if (icons.isNotEmpty()) dao.insertIcons(icons)
                        dao.insertAll(entities)
                    }
                    prefs.edit().clear().apply()
                    migrated = true
                    AppLogger.i(TAG, "Migrated ${entities.size} messages from SharedPreferences to Room")
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Migration failed (will retry)", e)
                }
            }
        }
    }

    // ── Reactive queries (Flow) ─────────────────────────────────────────────

    fun getAllFlow(context: Context): Flow<List<LocalMessage>> {
        return AppDatabase.getInstance(context).messageDao().getAllFlow()
            .onStart { ensureMigrated(context) }
            .debounce(100)
            .map { list -> list.map { it.toLocal() } }
            .flowOn(Dispatchers.IO)
    }

    fun getFilteredFlow(
        context: Context,
        filter: MessageFilter,
        searchQuery: String = "",
    ): Flow<List<LocalMessage>> {
        val dao = AppDatabase.getInstance(context).messageDao()
        val baseFlow: Flow<List<MessageSummary>> = when {
            searchQuery.isNotBlank() -> dao.searchFlow(searchQuery)
            filter == MessageFilter.UNREAD -> dao.getUnreadFlow()
            filter == MessageFilter.READ -> dao.getReadFlow()
            filter == MessageFilter.FLAGGED -> dao.getFlaggedFlow()
            else -> dao.getAllFlow()
        }
        return baseFlow
            .onStart { ensureMigrated(context) }
            .debounce(100)
            .map { list ->
                list
                    .filter { entity ->
                        when (filter) {
                            MessageFilter.ALL -> true
                            MessageFilter.UNREAD -> !entity.isRead
                            MessageFilter.READ -> entity.isRead
                            MessageFilter.FLAGGED -> entity.flagged
                        }
                    }
                    .map { it.toLocal() }
            }
            .flowOn(Dispatchers.IO)
    }

    fun getUnreadCountFlow(context: Context): Flow<Int> {
        return AppDatabase.getInstance(context).messageDao().getUnreadCountFlow()
            .onStart { ensureMigrated(context) }
            .debounce(100)
            .flowOn(Dispatchers.IO)
    }

    suspend fun getById(context: Context, id: String): LocalMessage? {
        ensureMigrated(context)
        return AppDatabase.getInstance(context).messageDao().getById(id)?.toLocal()
    }

    suspend fun getBody(context: Context, id: String): String? {
        ensureMigrated(context)
        return AppDatabase.getInstance(context).messageDao().getBody(id)
    }

    suspend fun getByIds(context: Context, ids: List<String>): List<LocalMessage> {
        if (ids.isEmpty()) return emptyList()
        ensureMigrated(context)
        return AppDatabase.getInstance(context).messageDao().getByIds(ids).map { it.toLocal() }
    }

    // ── Write operations (suspend) ──────────────────────────────────────────

    /**
     * Save messages, filtering out duplicates that already exist in the local database.
     * Returns only the newly inserted (non-duplicate) messages.
     *
     * The duplicate check, the insert and the cap all run in one transaction. They used to be
     * separate statements, so a message arriving over FCM and SSE at the same moment could pass
     * both existence checks and be inserted twice — producing two notifications, because "new" was
     * computed before the insert.
     */
    suspend fun save(context: Context, messages: List<PushMessage>): List<PushMessage> {
        ensureMigrated(context)
        if (messages.isEmpty()) return emptyList()
        val db = AppDatabase.getInstance(context)

        val repairedIds = mutableSetOf<String>()
        val newMessages = db.withTransaction {
            val dao = db.messageDao()
            // De-duplicate within the batch as well as against the database.
            val unique = messages.distinctBy { it.id }
            val existing = dao.getByIds(unique.map { it.id }).associateBy { it.id }
            val fresh = unique.filter { it.id !in existing }

            val repaired = unique.mapNotNull { msg ->
                val old = existing[msg.id] ?: return@mapNotNull null
                if (!shouldReplaceContent(msg, old)) return@mapNotNull null
                val incoming = msg.toEntity()
                // Keep read/flag/local-image state; only refresh the message content. This
                // repairs a record first stored from a truncated FCM payload when the full
                // message later arrives over SSE/WS/poll or a full fetch.
                old.copy(
                    title = incoming.title,
                    body = incoming.body,
                    level = incoming.level,
                    tags = incoming.tags,
                    priority = incoming.priority,
                    url = incoming.url,
                    attachment = incoming.attachment,
                    format = incoming.format,
                    topicId = incoming.topicId,
                    topicName = incoming.topicName,
                    topicDisplayName = incoming.topicDisplayName,
                    topicDescription = incoming.topicDescription,
                    topicIcon = null,
                    topicIconId = incoming.topicIconId ?: old.topicIconId,
                )
            }

            val icons = iconsFor(unique.map { it.topicIcon })
            if (icons.isNotEmpty()) dao.insertIcons(icons)

            if (fresh.isNotEmpty()) {
                dao.insertAll(fresh.map { it.toEntity() })
                // Enforce the cap here, where it can actually run. trimExcess() computed a value
                // and logged "no-op (handled by the cap in DAO)" while no DAO query trimmed
                // anything, so the database grew without bound.
                dao.trimToNewest(MAX_MESSAGES)
            }
            if (repaired.isNotEmpty()) {
                dao.updateAll(repaired)
                repairedIds.addAll(repaired.map { it.id })
                AppLogger.i(TAG, "Repaired ${repaired.size} message(s) with fuller content")
            }
            fresh
        }

        val freshIds = newMessages.mapTo(mutableSetOf()) { it.id }
        for (msg in messages) {
            if (msg.id in freshIds) continue
            if (msg.id in repairedIds) {
                AppLogger.i(TAG, "Stored message content updated: id=${msg.id}")
            } else {
                AppLogger.w(TAG, "Duplicate message ignored: id=${msg.id}")
            }
        }
        if (newMessages.isNotEmpty()) {
            AppLogger.i(TAG, "Stored ${newMessages.size} new messages (${messages.size - newMessages.size} duplicates)")
        }
        return newMessages
    }

    /**
     * Refresh local message rows with server-side topic metadata.
     *
     * Rows stored from an old truncated FCM payload can lack `topicIcon` entirely. The server
     * topic is authoritative, so matching local rows are refreshed when the app connects.
     */
    suspend fun applyTopicMetadata(context: Context, topics: List<TopicInfo>) {
        if (topics.isEmpty()) return
        ensureMigrated(context)
        val db = AppDatabase.getInstance(context)
        db.withTransaction {
            val dao = db.messageDao()
            for (topic in topics) {
                val topicId = topic.id?.takeIf { it.isNotBlank() } ?: continue
                val icon = topic.icon?.takeIf { it.isNotBlank() }
                val iconId = icon?.let { id ->
                    val key = topicIconId(id)
                    dao.insertIcons(listOf(TopicIconEntity(key, id)))
                    key
                }
                dao.updateTopicMetadata(
                    topicId = topicId,
                    name = topic.name,
                    displayName = topic.displayName,
                    description = topic.description,
                    iconId = iconId,
                )
            }
        }
    }

    suspend fun markAsRead(context: Context, id: String) {
        AppDatabase.getInstance(context).messageDao().markAsRead(id)
    }

    suspend fun markAllAsRead(context: Context, topicId: String? = null) {
        val dao = AppDatabase.getInstance(context).messageDao()
        if (topicId != null) dao.markTopicAsRead(topicId) else dao.markAllAsRead()
    }

    suspend fun toggleFlag(context: Context, id: String) {
        val db = AppDatabase.getInstance(context)
        db.withTransaction {
            val dao = db.messageDao()
            val entity = dao.getById(id)
            if (entity == null) {
                AppLogger.w(TAG, "toggleFlag: message $id not found")
                return@withTransaction
            }
            dao.setFlagged(id, !entity.flagged)
        }
    }

    suspend fun delete(context: Context, id: String): LocalMessage? {
        val db = AppDatabase.getInstance(context)
        return db.withTransaction {
            val dao = db.messageDao()
            val entity = dao.getById(id)
            if (entity == null) {
                AppLogger.w(TAG, "delete: message $id not found")
                return@withTransaction null
            }
            dao.deleteById(id)
            entity.toLocal()
        }
    }

    suspend fun insert(context: Context, message: LocalMessage, index: Int = 0) {
        val db = AppDatabase.getInstance(context)
        val dao = db.messageDao()
        val icons = iconsFor(listOf(message.topicIcon))
        db.withTransaction {
            if (icons.isNotEmpty()) dao.insertIcons(icons)
            dao.insert(message.toEntity())
        }
    }

    suspend fun deleteByIds(context: Context, ids: List<String>) {
        if (ids.isEmpty()) return
        AppDatabase.getInstance(context).messageDao().deleteByIds(ids)
    }

    suspend fun deleteAll(context: Context) {
        AppDatabase.getInstance(context).messageDao().deleteAll()
        AppLogger.i(TAG, "Deleted all messages")
    }

    suspend fun cleanOldMessages(context: Context, days: Int): Int {
        if (days <= 0) return 0
        // Built from the same formatter that writes receivedAt, so the lexicographic
        // `received_at < cutoff` comparison in the DAO compares like with like.
        val cutoff = java.time.LocalDateTime.now()
            .minusDays(days.toLong())
            .format(OUTPUT_TIME_FORMAT)
        val count = AppDatabase.getInstance(context).messageDao().deleteOlderThan(cutoff)
        AppLogger.i(TAG, "Cleaned $count messages older than $days days")
        return count
    }
}
