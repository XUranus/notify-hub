package com.notifyhub.client.ui

// Pre-compiled regexes for preview rendering (avoid per-render compilation)
private val RE_CODE_BLOCK = Regex("```[\\s\\S]*?```")
private val RE_INLINE_CODE = Regex("`([^`]+)`")
private val RE_BOLD = Regex("\\*\\*(.+?)\\*\\*")
private val RE_ITALIC_STAR = Regex("\\*(.+?)\\*")
private val RE_BOLD_UNDER = Regex("__(.+?)__")
private val RE_ITALIC_UNDER = Regex("_(.+?)_")
private val RE_STRIKE = Regex("~~(.+?)~~")
private val RE_HEADING = Regex("^#{1,6}\\s+", RegexOption.MULTILINE)
private val RE_BULLET = Regex("^\\s*[-*+]\\s+", RegexOption.MULTILINE)
private val RE_ORDERED = Regex("^\\s*\\d+\\.\\s+", RegexOption.MULTILINE)
private val RE_IMAGE = Regex("!\\[.*?]\\(.*?\\)")
private val RE_LINK = Regex("\\[([^]]+)]\\([^)]+\\)")
private val RE_HR = Regex("^---+$", RegexOption.MULTILINE)
private val RE_MATH_BLOCK = Regex("\\$\\$[\\s\\S]*?\\$\\$")
private val RE_EXCESS_BLANK_LINES = Regex("\\n(?:[ \\t]*\\n){2,}")
private val RE_PREVIEW_SPACE = Regex("[\\s\\u00A0]+")

/**
 * Strip markdown formatting for multi-line preview rendering (card view).
 * Removes inline code backticks, bold/italic markers, and leading bullet markers.
 * Paragraph breaks are kept, but runs of blank lines are collapsed so whitespace-only
 * lines do not consume the preview's line budget.
 */
internal fun stripMarkdownForPreview(body: String): String {
    val normalized = body.replace("\r\n", "\n").replace('\r', '\n')
    return normalizeLatexDelimiters(normalized)
        .replace(RE_CODE_BLOCK, "[code]")
        .replace(RE_INLINE_CODE, "$1")
        .replace(RE_MATH_BLOCK, "[formula]")
        .replace(RE_BOLD, "$1")
        .replace(RE_ITALIC_STAR, "$1")
        .replace(RE_BOLD_UNDER, "$1")
        .replace(RE_ITALIC_UNDER, "$1")
        .replace(RE_STRIKE, "$1")
        .replace(RE_HEADING, "")
        .replace(RE_BULLET, "• ")
        .replace(RE_ORDERED, "• ")
        .replace(RE_IMAGE, "[image]")
        .replace(RE_LINK, "$1")
        .replace(RE_HR, "—")
        .replace(RE_EXCESS_BLANK_LINES, "\n\n")
        .trim()
}

/**
 * Build a single/two-line preview from a message body.
 *
 * Senders can put leading newlines or blank lines in a body. Compose counts those as lines
 * before applying maxLines/ellipsis, so a body such as "\n\nHello" renders as a blank line
 * followed by only "…", and the row looks sparse. Flatten whitespace for preview display
 * only; detail/copy views keep the raw body.
 */
internal fun previewText(
    body: String,
    format: String? = null,
    maxChars: Int = Int.MAX_VALUE,
): String {
    val source = when (format?.lowercase()) {
        "markdown", "md" -> stripMarkdownForPreview(body)
        else -> body
    }
    val collapsed = source
        .replace("\r\n", "\n")
        .replace('\r', '\n')
        .trim()
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .joinToString(" ")
        .replace(RE_PREVIEW_SPACE, " ")
        .trim()

    if (maxChars == Int.MAX_VALUE || collapsed.length <= maxChars) return collapsed
    if (maxChars <= 0) return ""
    return collapsed.take(maxChars).trimEnd()
}
