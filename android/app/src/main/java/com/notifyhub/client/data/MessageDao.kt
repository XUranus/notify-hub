package com.notifyhub.client.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface MessageDao {

    @Query(
        "SELECT m.id, m.title, substr(m.body, 1, 500) AS body, " +
            "CASE WHEN length(m.body) > 500 THEN 0 ELSE 1 END AS body_loaded, " +
            "m.level, m.received_at, m.is_read, m.flagged, m.tags, m.priority, m.url, m.attachment, " +
            "m.format, m.local_image_path, m.topic_id, m.topic_name, m.topic_display_name, " +
            "m.topic_description, COALESCE(ti.icon, m.topic_icon) AS topic_icon " +
            "FROM messages m LEFT JOIN topic_icons ti ON ti.id = m.topic_icon_id " +
            "ORDER BY m.received_at DESC"
    )
    fun getAllFlow(): Flow<List<MessageSummary>>

    @Query(
        "SELECT m.id, m.title, substr(m.body, 1, 500) AS body, " +
            "CASE WHEN length(m.body) > 500 THEN 0 ELSE 1 END AS body_loaded, " +
            "m.level, m.received_at, m.is_read, m.flagged, m.tags, m.priority, m.url, m.attachment, " +
            "m.format, m.local_image_path, m.topic_id, m.topic_name, m.topic_display_name, " +
            "m.topic_description, COALESCE(ti.icon, m.topic_icon) AS topic_icon " +
            "FROM messages m LEFT JOIN topic_icons ti ON ti.id = m.topic_icon_id " +
            "WHERE m.is_read = 0 ORDER BY m.received_at DESC"
    )
    fun getUnreadFlow(): Flow<List<MessageSummary>>

    @Query(
        "SELECT m.id, m.title, substr(m.body, 1, 500) AS body, " +
            "CASE WHEN length(m.body) > 500 THEN 0 ELSE 1 END AS body_loaded, " +
            "m.level, m.received_at, m.is_read, m.flagged, m.tags, m.priority, m.url, m.attachment, " +
            "m.format, m.local_image_path, m.topic_id, m.topic_name, m.topic_display_name, " +
            "m.topic_description, COALESCE(ti.icon, m.topic_icon) AS topic_icon " +
            "FROM messages m LEFT JOIN topic_icons ti ON ti.id = m.topic_icon_id " +
            "WHERE m.is_read = 1 ORDER BY m.received_at DESC"
    )
    fun getReadFlow(): Flow<List<MessageSummary>>

    @Query(
        "SELECT m.id, m.title, substr(m.body, 1, 500) AS body, " +
            "CASE WHEN length(m.body) > 500 THEN 0 ELSE 1 END AS body_loaded, " +
            "m.level, m.received_at, m.is_read, m.flagged, m.tags, m.priority, m.url, m.attachment, " +
            "m.format, m.local_image_path, m.topic_id, m.topic_name, m.topic_display_name, " +
            "m.topic_description, COALESCE(ti.icon, m.topic_icon) AS topic_icon " +
            "FROM messages m LEFT JOIN topic_icons ti ON ti.id = m.topic_icon_id " +
            "WHERE m.flagged = 1 ORDER BY m.received_at DESC"
    )
    fun getFlaggedFlow(): Flow<List<MessageSummary>>

    @Query(
        "SELECT m.id, m.title, substr(m.body, 1, 500) AS body, " +
            "CASE WHEN length(m.body) > 500 THEN 0 ELSE 1 END AS body_loaded, " +
            "m.level, m.received_at, m.is_read, m.flagged, m.tags, m.priority, m.url, m.attachment, " +
            "m.format, m.local_image_path, m.topic_id, m.topic_name, m.topic_display_name, " +
            "m.topic_description, COALESCE(ti.icon, m.topic_icon) AS topic_icon " +
            "FROM messages m LEFT JOIN topic_icons ti ON ti.id = m.topic_icon_id " +
            "WHERE (m.title LIKE '%' || :query || '%' OR m.body LIKE '%' || :query || '%') " +
            "ORDER BY m.received_at DESC"
    )
    fun searchFlow(query: String): Flow<List<MessageSummary>>

    @Query("SELECT COUNT(*) FROM messages WHERE is_read = 0")
    fun getUnreadCountFlow(): Flow<Int>

    @Query("UPDATE messages SET is_read = 1 WHERE id = :id")
    suspend fun markAsRead(id: String)

    @Query("UPDATE messages SET is_read = 1 WHERE is_read = 0")
    suspend fun markAllAsRead()

    @Query("UPDATE messages SET is_read = 1 WHERE is_read = 0 AND (topic_id = :topicId OR (topic_id IS NULL AND :topicId = '__no_topic__'))")
    suspend fun markTopicAsRead(topicId: String)

    @Query("UPDATE messages SET flagged = :flagged WHERE id = :id")
    suspend fun setFlagged(id: String, flagged: Boolean)

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun deleteById(id: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertIcons(icons: List<TopicIconEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(messages: List<MessageEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(message: MessageEntity)

    @Query("DELETE FROM messages WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("DELETE FROM messages WHERE received_at < :cutoffDate")
    suspend fun deleteOlderThan(cutoffDate: String): Int

    @Query(
        "SELECT m.id, m.title, m.body, m.level, m.received_at, m.is_read, m.flagged, m.tags, " +
            "m.priority, m.url, m.attachment, m.format, m.local_image_path, m.topic_id, m.topic_name, " +
            "m.topic_display_name, m.topic_description, COALESCE(ti.icon, m.topic_icon) AS topic_icon, " +
            "m.topic_icon_id " +
            "FROM messages m LEFT JOIN topic_icons ti ON ti.id = m.topic_icon_id WHERE m.id = :id"
    )
    suspend fun getById(id: String): MessageEntity?

    @Query("SELECT body FROM messages WHERE id = :id")
    suspend fun getBody(id: String): String?

    @Update
    suspend fun updateAll(messages: List<MessageEntity>)

    @Query(
        "UPDATE messages SET topic_name = :name, topic_display_name = :displayName, " +
            "topic_description = :description, topic_icon_id = :iconId, topic_icon = NULL " +
            "WHERE topic_id = :topicId"
    )
    suspend fun updateTopicMetadata(
        topicId: String,
        name: String?,
        displayName: String?,
        description: String?,
        iconId: String?,
    )

    @Query(
        "SELECT m.id, m.title, m.body, m.level, m.received_at, m.is_read, m.flagged, m.tags, " +
            "m.priority, m.url, m.attachment, m.format, m.local_image_path, m.topic_id, m.topic_name, " +
            "m.topic_display_name, m.topic_description, COALESCE(ti.icon, m.topic_icon) AS topic_icon, " +
            "m.topic_icon_id " +
            "FROM messages m LEFT JOIN topic_icons ti ON ti.id = m.topic_icon_id WHERE m.id IN (:ids)"
    )
    suspend fun getByIds(ids: List<String>): List<MessageEntity>

    @Query("SELECT MAX(received_at) FROM messages")
    suspend fun getLatestReceivedAt(): String?

    @Query(
        "DELETE FROM messages WHERE id IN (" +
            "SELECT id FROM messages ORDER BY flagged ASC, received_at DESC LIMIT -1 OFFSET :keep" +
            ")"
    )
    suspend fun trimToNewest(keep: Int): Int

    @Query("DELETE FROM messages")
    suspend fun deleteAll()

    @Query("UPDATE messages SET local_image_path = :path WHERE id = :id")
    suspend fun setLocalImagePath(id: String, path: String)
}
