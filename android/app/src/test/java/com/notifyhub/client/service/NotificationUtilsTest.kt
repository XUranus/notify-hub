package com.notifyhub.client.service

import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationUtilsTest {

    @Test
    fun `collapsed notification text ignores leading blank lines`() {
        assertEquals("Hello world", truncateForNotification("\n\nHello\n\nworld"))
    }

    @Test
    fun `markdown is stripped from the collapsed notification text`() {
        assertEquals("Hi there", truncateForNotification("## Hi\n\n**there**", "markdown"))
    }

    @Test
    fun `long cleaned text is truncated with ellipsis`() {
        val result = truncateForNotification("\n\n" + "a".repeat(200), maxLength = 10)
        assertEquals("aaaaaaa...", result)
        assertEquals(10, result.length)
    }
}
