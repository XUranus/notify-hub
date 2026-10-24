package com.notifyhub.client.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class LatexDelimiterTest {

    @Test
    fun `dollar inline math becomes markwon inline math`() {
        assertEquals(
            "Euler: \$\$e^{i\\pi}+1=0\$\$",
            normalizeLatexDelimiters("Euler: \$e^{i\\pi}+1=0\$")
        )
    }

    @Test
    fun `currency is not treated as math`() {
        assertEquals(
            "costs \$5 and \$10",
            normalizeLatexDelimiters("costs \$5 and \$10")
        )
    }

    @Test
    fun `paren delimiters become inline math`() {
        assertEquals(
            "\$\$a^2+b^2=c^2\$\$",
            normalizeLatexDelimiters("\\(a^2+b^2=c^2\\)")
        )
    }

    @Test
    fun `bracket delimiters become a display block`() {
        assertEquals(
            "\n\$\$\n\\frac{a}{b}\n\$\$\n",
            normalizeLatexDelimiters("\\[\n\\frac{a}{b}\n\\]")
        )
    }

    @Test
    fun `single line bracket delimiters become a display block`() {
        assertEquals(
            "\n\$\$\nE=mc^2\n\$\$\n",
            normalizeLatexDelimiters("\\[E=mc^2\\]")
        )
    }

    @Test
    fun `existing dollar blocks are untouched`() {
        val input = "\$\$\nx^2\n\$\$"
        assertEquals(input, normalizeLatexDelimiters(input))
    }

    @Test
    fun `fenced code blocks are untouched`() {
        val input = "```\n\$x\$\n```"
        assertEquals(input, normalizeLatexDelimiters(input))
    }

    @Test
    fun `inline code spans are untouched`() {
        val input = "`\$x\$`"
        assertEquals(input, normalizeLatexDelimiters(input))
    }

    @Test
    fun `inline code with latex delimiters is untouched`() {
        val input = "`\\[x\\]` and `\\(y\\)`"
        assertEquals(input, normalizeLatexDelimiters(input))
    }

    @Test
    fun `fenced code with latex delimiters is untouched`() {
        val input = "```\n\\[x\\]\n\\(y\\)\n```"
        assertEquals(input, normalizeLatexDelimiters(input))
    }

    @Test
    fun `math survives markdown splitting`() {
        val normalized = normalizeLatexDelimiters("value: \$x^2\$")
        assertEquals("value: \$\$x^2\$\$", normalized)
    }
}
