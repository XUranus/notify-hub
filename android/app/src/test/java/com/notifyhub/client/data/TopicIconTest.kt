package com.notifyhub.client.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TopicIconTest {

    @Test
    fun `topic icon ids are deterministic and content addressed`() {
        val a = topicIconId("ICON_A")
        val b = topicIconId("ICON_A")
        val c = topicIconId("ICON_B")
        assertEquals(a, b)
        assertNotEquals(a, c)
    }

    @Test
    fun `entity conversion stores icon in normalized column`() {
        val msg = LocalMessage(
            id = "m1",
            title = "Title",
            body = "Body",
            level = "INFO",
            receivedAt = "2026-07-05 13:00:00",
            topicIcon = "ICON",
        )
        val entity = with(MessageStore) { msg.toEntity() }
        assertNull(entity.topicIcon)
        assertEquals(topicIconId("ICON"), entity.topicIconId)
    }

    @Test
    fun `summary conversion preserves preview state`() {
        val summary = MessageSummary(
            id = "m1",
            title = "Title",
            body = "preview",
            bodyLoaded = false,
            level = "INFO",
            receivedAt = "2026-07-05 13:00:00",
            isRead = false,
            flagged = false,
            tags = null,
            priority = 0,
            url = null,
            attachment = null,
            format = "text",
            localImagePath = null,
            topicId = "t1",
            topicName = "Topic",
            topicDisplayName = null,
            topicDescription = null,
            topicIcon = "ICON",
        )
        val local = with(MessageStore) { summary.toLocal() }
        assertFalse(local.bodyLoaded)
        assertEquals("preview", local.body)
        assertEquals("ICON", local.topicIcon)
    }

    @Test
    fun `full entity conversion is marked loaded`() {
        val entity = MessageEntity(
            id = "m1",
            title = "Title",
            body = "full body",
            level = "INFO",
            receivedAt = "2026-07-05 13:00:00",
            topicIcon = "ICON",
            topicIconId = topicIconId("ICON"),
        )
        val local = with(MessageStore) { entity.toLocal() }
        assertTrue(local.bodyLoaded)
        assertEquals("full body", local.body)
    }
}
