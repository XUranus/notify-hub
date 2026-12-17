package com.notifyhub.client.ui

import com.notifyhub.client.data.LocalMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for `groupByTopic`, which backs the topic list and the topic-detail filter.
 *
 * The filtering that decides what a topic detail shows is `(it.topicId ?: "__no_topic__") == key`,
 * and the range-select bug fixed alongside these tests came from resolving indices against a
 * different list than the one rendered — so the grouping key is worth pinning down.
 */
class TopicGroupingTest {

    private fun msg(
        id: String,
        topicId: String? = null,
        topicName: String? = null,
        topicDisplayName: String? = null,
        topicDescription: String? = null,
        topicIcon: String? = null,
        receivedAt: String = "2026-07-05 13:00:00",
    ) = LocalMessage(
        id = id,
        title = "t",
        body = "b",
        level = "info",
        receivedAt = receivedAt,
        topicId = topicId,
        topicName = topicName,
        topicDisplayName = topicDisplayName,
        topicDescription = topicDescription,
        topicIcon = topicIcon,
    )

    @Test
    fun `messages with no topic are grouped under the sentinel key`() {
        val groups = groupByTopic(listOf(msg("a"), msg("b")))
        assertEquals(1, groups.size)
        assertEquals("__no_topic__", groups[0].key)
        assertNull(groups[0].topicId)
        assertEquals(2, groups[0].messages.size)
    }

    @Test
    fun `each topic id becomes its own group`() {
        val groups = groupByTopic(
            listOf(
                msg("a", topicId = "t1", topicName = "Alpha"),
                msg("b", topicId = "t2", topicName = "Beta"),
                msg("c", topicId = "t1", topicName = "Alpha"),
            )
        )
        assertEquals(2, groups.size)
        assertEquals(2, groups.first { it.key == "t1" }.messages.size)
        assertEquals(1, groups.first { it.key == "t2" }.messages.size)
    }

    @Test
    fun `the sentinel key matches the filter used by the topic detail`() {
        val groups = groupByTopic(listOf(msg("a"), msg("b", topicId = "t1")))
        val untopiced = groups.first { it.key == "__no_topic__" }
        // This is the shape MainScreen filters with; if it drifts, topic detail shows the wrong set.
        val rendered = listOf(msg("a"), msg("b", topicId = "t1"))
            .filter { (it.topicId ?: "__no_topic__") == untopiced.key }
        assertEquals(listOf("a"), rendered.map { it.id })
    }

    @Test
    fun `messages within a group are newest first`() {
        val groups = groupByTopic(
            listOf(
                msg("old", topicId = "t1", receivedAt = "2026-07-05 10:00:00"),
                msg("new", topicId = "t1", receivedAt = "2026-07-05 12:00:00"),
            )
        )
        assertEquals(listOf("new", "old"), groups[0].messages.map { it.id })
    }

    @Test
    fun `real topics sort ahead of the untopiced group`() {
        val groups = groupByTopic(
            listOf(
                msg("x", receivedAt = "2026-07-05 23:00:00"),
                msg("y", topicId = "t1", receivedAt = "2026-07-05 01:00:00"),
            )
        )
        assertTrue(
            "a real topic should precede the __no_topic__ group",
            groups.first().topicId != null
        )
    }

    @Test
    fun `an older non-empty icon fills in when the newest message lacks one`() {
        val groups = groupByTopic(
            listOf(
                msg("new", topicId = "t1", topicName = "Alpha", receivedAt = "2026-07-05 12:00:00"),
                msg(
                    "old", topicId = "t1", topicName = "Alpha",
                    topicIcon = "data:image/png;base64,AAA",
                    receivedAt = "2026-07-05 10:00:00",
                ),
            )
        )
        assertEquals("data:image/png;base64,AAA", groups.first { it.key == "t1" }.topicIcon)
    }

    @Test
    fun `the newest message icon still wins when it is present`() {
        val groups = groupByTopic(
            listOf(
                msg(
                    "new", topicId = "t1", topicIcon = "data:image/png;base64,NEW",
                    receivedAt = "2026-07-05 12:00:00",
                ),
                msg(
                    "old", topicId = "t1", topicIcon = "data:image/png;base64,OLD",
                    receivedAt = "2026-07-05 10:00:00",
                ),
            )
        )
        assertEquals("data:image/png;base64,NEW", groups.first { it.key == "t1" }.topicIcon)
    }

    @Test
    fun `older metadata fills in blank fields on the newest message`() {
        val groups = groupByTopic(
            listOf(
                msg("new", topicId = "t1", topicDisplayName = " ", receivedAt = "2026-07-05 12:00:00"),
                msg(
                    "old", topicId = "t1", topicName = "alpha", topicDisplayName = "Alpha",
                    topicDescription = "desc", receivedAt = "2026-07-05 10:00:00",
                ),
            )
        )
        val group = groups.first { it.key == "t1" }
        assertEquals("alpha", group.topicName)
        assertEquals("Alpha", group.topicDisplayName)
        assertEquals("desc", group.topicDescription)
    }

    @Test
    fun `an empty list yields no groups`() {
        assertTrue(groupByTopic(emptyList()).isEmpty())
    }
}
