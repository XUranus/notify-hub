package com.notifyhub.client.service

import com.notifyhub.client.ui.previewText

fun truncateForNotification(text: String, format: String? = null, maxLength: Int = 100): String {
    if (maxLength <= 0) return ""
    val preview = previewText(text, format)
    if (preview.length <= maxLength) return preview
    val keep = (maxLength - 3).coerceAtLeast(1)
    return preview.take(keep).trimEnd() + "..."
}
