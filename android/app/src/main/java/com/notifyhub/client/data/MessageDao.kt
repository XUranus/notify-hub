package com.notifyhub.client.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface MessageDao {

    @Query("SELECT * FROM messages ORDER BY received_at DESC")
    fun getAllFlow(): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE is_read = 0 ORDER BY received_at DESC")
    fun getUnreadFlow(): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE is_read = 1 ORDER BY received_at DESC")
    fun getReadFlow(): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE flagged = 1 ORDER BY received_at DESC")
    fun getFlaggedFlow(): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE (title LIKE '%' || :query || '%' OR body LIKE '%' || :query || '%') ORDER BY received_at DESC")
    fun searchFlow(query: String): Flow<List<MessageEntity>>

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
    suspend fun insertAll(messages: List<MessageEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(message: MessageEntity)

    @Query("DELETE FROM messages WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("DELETE FROM messages WHERE received_at < :cutoffDate")
    suspend fun deleteOlderThan(cutoffDate: String): Int

    @Query("SELECT * FROM messages WHERE id = :id")
    suspend fun getById(id: String): MessageEntity?

    @Update
    suspend fun updateAll(messages: List<MessageEntity>)

    @Query(
        "UPDATE messages SET topic_name = :name, topic_display_name = :displayName, " +
            "topic_description = :description, topic_icon = :icon WHERE topic_id = :topicId"
    )
    suspend fun updateTopicMetadata(
        topicId: String,
        name: String?,
        displayName: String?,
        description: String?,
        icon: String?,
    )

    @Query("SELECT * FROM messages WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<String>): List<MessageEntity>

    @Query("SELECT MAX(received_at) FROM messages")
    suspend fun getLatestReceivedAt(): String?

    /**
     * Delete everything past the newest [keep] rows.
     *
     * Unflagged rows sort first, so eviction takes the oldest unflagged message before it touches
     * a flagged one. `LIMIT -1 OFFSET :keep` is SQLite's "everything after the first keep rows".
     */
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
