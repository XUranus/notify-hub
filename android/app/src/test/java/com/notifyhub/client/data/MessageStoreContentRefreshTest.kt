package com.notifyhub.client.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the repair path for messages first stored from a truncated FCM payload.
 *
 * FCM data is capped at 4 KB; when the full copy later arrives (or an FCM message is fetched
 * in full), MessageStore.save must refresh only content and keep read/flag/local-image state.
 */
class MessageStoreContentRefreshTest {

    private fun push(
        body: String = "body",
        title: String = "Title",
        tags: String? = null,
        url: String? = null,
        attachment: String? = null,
        topicName: String? = null,
        topicDescription: String? = null,
        topicDisplayName: String? = null,
        topicIcon: String? = null,
    ) = PushMessage(
        id = "push-id",
        clientUuid = "client-uuid",
        title = title,
        body = body,
        level = "INFO",
        delivered = true,
        createdAt = "2026-12-03T09:00:00Z",
        tags = tags,
        url = url,
        attachment = attachment,
        format = "text",
        topicName = topicName,
        topicDescription = topicDescription,
        topicDisplayName = topicDisplayName,
        topicIcon = topicIcon,
    )

    private fun entityFrom(msg: PushMessage) = MessageEntity(
        id = msg.id,
        title = msg.title,
        body = msg.body,
        level = msg.level,
        tags = msg.tags,
        priority = msg.priority,
        url = msg.url,
        attachment = msg.attachment,
        format = msg.format,
        topicId = msg.topicId,
        topicName = msg.topicName,
        topicDisplayName = msg.topicDisplayName,
        topicDescription = msg.topicDescription,
        topicIcon = msg.topicIcon,
    )

    @Test
    fun `full body replaces a truncated body`() {
        val full = push(body = "the complete message body")
        val truncated = entityFrom(push(body = "the complete"))
        assertTrue(shouldReplaceContent(full, truncated))
    }

    @Test
    fun `a truncated duplicate does not overwrite the full body`() {
        val full = entityFrom(push(body = "the complete message body"))
        val truncated = push(body = "the complete")
        assertFalse(shouldReplaceContent(truncated, full))
    }

    @Test
    fun `a longer title replaces a truncated title when bodies match`() {
        val full = push(title = "Complete subject line", body = "same body")
        val truncated = entityFrom(push(title = "Complete subject", body = "same body"))
        assertTrue(shouldReplaceContent(full, truncated))
    }

    @Test
    fun `missing optional fields are restored when bodies match`() {
        val full = push(url = "https://example.com/file", attachment = "{\"name\":\"file\"}")
        val truncated = entityFrom(push(url = null, attachment = null))
        assertTrue(shouldReplaceContent(full, truncated))
    }

    @Test
    fun `attachment-only message is repaired even with an empty body`() {
        val full = push(body = "", url = "https://example.com/file", attachment = "{\"name\":\"file\"}")
        val truncated = entityFrom(push(body = ""))
        assertTrue(shouldReplaceContent(full, truncated))
    }

    @Test
    fun `identical copy is not rewritten`() {
        val msg = push(tags = "[\"tag\"]", url = "https://example.com", topicIcon = "data:image/png;base64,AA==")
        assertFalse(shouldReplaceContent(msg, entityFrom(msg)))
    }
}
