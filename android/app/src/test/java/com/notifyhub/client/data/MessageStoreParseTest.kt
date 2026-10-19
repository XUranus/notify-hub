package com.notifyhub.client.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.ZoneId

/**
 * Pure-function tests for the timestamp handling introduced by A4.
 *
 * These pin the behaviour that was wrong before: the old parser took `dateStr.take(19)` and always
 * read it as UTC, so an offset-bearing value lost its instant and a local wall clock was silently
 * reinterpreted. The bug this guards against is a real one — the FCM path formatted the device's
 * local time into a `'Z'`-shaped string, so on UTC+8 every FCM message was stored eight hours in
 * the future and displayed as "just now" indefinitely.
 */
class MessageStoreParseTest {

    @Test
    fun `normalises the stored local format unchanged`() {
        assertEquals("2026-07-05 13:59:22", MessageStore.normalizeTimeFormat("2026-07-05 13:59:22"))
    }

    @Test
    fun `an offset is honoured, not discarded`() {
        // 13:59:22+08:00 is 05:59:22 UTC. In a UTC zone that is the local time we expect.
        val original = ZoneId.systemDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
            assertEquals("2026-07-05 05:59:22", MessageStore.normalizeTimeFormat("2026-07-05T13:59:22+08:00"))
        } finally {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(original))
        }
    }

    @Test
    fun `iso instant with Z is converted to the local zone`() {
        val original = ZoneId.systemDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
            assertEquals("2026-07-05 13:59:22", MessageStore.normalizeTimeFormat("2026-07-05T13:59:22.658Z"))
        } finally {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(original))
        }
    }

    @Test
    fun `an offset-less timestamp is read as local time, not as UTC`() {
        // The regression: this string used to be parsed as UTC and shifted by the device offset.
        val original = ZoneId.systemDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Shanghai"))
            assertEquals("2026-07-05 13:59:22", MessageStore.normalizeTimeFormat("2026-07-05T13:59:22"))
        } finally {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(original))
        }
    }

    @Test
    fun `unparseable input is returned untouched rather than throwing`() {
        assertEquals("not a date", MessageStore.normalizeTimeFormat("not a date"))
        assertEquals("", MessageStore.normalizeTimeFormat(""))
    }

    @Test
    fun `parseTimestampToMillis returns null for junk`() {
        assertNull(MessageStore.parseTimestampToMillis("definitely not a timestamp"))
    }

    @Test
    fun `parseTimestampToMillis resolves a known instant`() {
        val millis = MessageStore.parseTimestampToMillis("2026-07-05T13:59:22Z")
        assertNotNull(millis)
        assertEquals(
            java.time.Instant.parse("2026-07-05T13:59:22Z").toEpochMilli(),
            millis
        )
    }
}
