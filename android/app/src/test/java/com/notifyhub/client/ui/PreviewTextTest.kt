package com.notifyhub.client.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class PreviewTextTest {

    @Test
    fun `leading blank lines are removed before ellipsis layout`() {
        assertEquals("Hello world", previewText("\n\nHello\n\nworld"))
    }

    @Test
    fun `whitespace-only body produces an empty preview`() {
        assertEquals("", previewText("  \n\t\r\n \u00A0 "))
    }

    @Test
    fun `blank lines and repeated spaces collapse to single spaces`() {
        assertEquals(
            "line1 line2 line3",
            previewText("  line1 \r\n\r\n\t line2   \n \n line3  ")
        )
    }

    @Test
    fun `truncation happens after whitespace is cleaned`() {
        assertEquals(
            "Visible",
            previewText("\n".repeat(500) + "Visible message", maxChars = 7)
        )
        assertEquals("Hello", previewText("\n\n   Hello   \n\n", maxChars = 5))
    }

    @Test
    fun `markdown formatting is stripped for compact previews`() {
        assertEquals(
            "Title bold text [code]",
            previewText("## Title\n\n**bold** `text`\n\n```kotlin\ncode\n```", "markdown")
        )
    }

    @Test
    fun `markdown preview keeps paragraph breaks but drops excess blank lines`() {
        assertEquals(
            "para1\n\npara2",
            stripMarkdownForPreview("\n\npara1\n\n\n\npara2\n\n")
        )
    }
}
