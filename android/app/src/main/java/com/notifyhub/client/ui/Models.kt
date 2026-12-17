package com.notifyhub.client.ui

import androidx.compose.ui.unit.dp
import com.notifyhub.client.data.I18n
import com.notifyhub.client.data.LocalMessage

// ── Constants ──
const val TOPIC_PREVIEW_MAX_CHARS = 200
val TOPIC_CARD_VERTICAL_PADDING = 14.dp

// ── Topic Grouping ──
data class TopicGroup(
    val key: String,
    val topicId: String?,
    val topicName: String?,
    val topicDisplayName: String?,
    val topicDescription: String?,
    val topicIcon: String?,
    val messages: List<LocalMessage>,
)

fun groupByTopic(messages: List<LocalMessage>): List<TopicGroup> {
    val groups = mutableMapOf<String, MutableList<LocalMessage>>()
    for (m in messages) {
        val key = m.topicId ?: "__no_topic__"
        groups.getOrPut(key) { mutableListOf() }.add(m)
    }
    return groups.entries.map { (key, msgs) ->
        val sorted = msgs.sortedByDescending { it.receivedAt }
        val latest = sorted.first()
        // Newest message metadata is preferred, but a message delivered over the old FCM
        // path could have lost its optional topicIcon (payload cap). Fall back to an older
        // message in the same topic so one incomplete row does not blank the whole topic.
        fun firstText(selector: (LocalMessage) -> String?): String? =
            sorted.firstNotNullOfOrNull { selector(it)?.takeIf { value -> value.isNotBlank() } }
        TopicGroup(
            key = key,
            topicId = latest.topicId,
            topicName = latest.topicName?.takeIf { it.isNotBlank() } ?: firstText { it.topicName },
            topicDisplayName = latest.topicDisplayName?.takeIf { it.isNotBlank() } ?: firstText { it.topicDisplayName },
            topicDescription = latest.topicDescription?.takeIf { it.isNotBlank() } ?: firstText { it.topicDescription },
            topicIcon = latest.topicIcon?.takeIf { it.isNotBlank() } ?: firstText { it.topicIcon },
            messages = sorted,
        )
    }.sortedWith(compareByDescending<TopicGroup> { it.topicId != null }.thenByDescending { it.messages.firstOrNull()?.receivedAt ?: "" })
}

/**
 * The one level-to-colour mapping for the whole app.
 *
 * There used to be three copies that disagreed: one mapped WARN to amber and had a DEBUG branch,
 * another mapped WARN to tertiary and had none, so a message's avatar border and its level badge
 * could show different colours for the same value and DEBUG fell through to the neutral colour.
 *
 * [inBadge] only picks the WARN colour: a badge sits on a tinted surface where tertiary reads
 * better, while the amber used for borders is unreadable there. Every other level is the same
 * in both placements.
 */
/**
 * Open a message's URL in whatever app handles it, refusing anything that is not web.
 *
 * The URL comes from whoever sent the message, and it was handed straight to ACTION_VIEW. A
 * `content://` or `file://` value resolves on Android and would have been passed to a third-party
 * handler, which is a way to hand an app's private files to an arbitrary viewer. Only http and
 * https are followed.
 */
fun openMessageUrl(context: android.content.Context, url: String) {
    val scheme = runCatching { android.net.Uri.parse(url).scheme?.lowercase() }.getOrNull()
    if (scheme != "http" && scheme != "https") {
        android.widget.Toast.makeText(
            context,
            com.notifyhub.client.data.I18n["msg_url_blocked"],
            android.widget.Toast.LENGTH_SHORT
        ).show()
        return
    }
    try {
        context.startActivity(
            android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
        )
    } catch (_: android.content.ActivityNotFoundException) {
        android.widget.Toast.makeText(
            context,
            com.notifyhub.client.data.I18n["msg_url_no_handler"],
            android.widget.Toast.LENGTH_SHORT
        ).show()
    }
}

@androidx.compose.runtime.Composable
fun levelColorFor(level: String, inBadge: Boolean): androidx.compose.ui.graphics.Color {
    return when (level.uppercase()) {
        "ERROR" -> androidx.compose.material3.MaterialTheme.colorScheme.error
        "WARN", "WARNING" ->
            if (inBadge) androidx.compose.material3.MaterialTheme.colorScheme.tertiary
            else androidx.compose.ui.graphics.Color(0xFFF59E0B)
        "DEBUG" -> androidx.compose.material3.MaterialTheme.colorScheme.tertiary
        else -> androidx.compose.material3.MaterialTheme.colorScheme.primary
    }
}

private val RELATIVE_DATE_FORMATTER =
    java.time.format.DateTimeFormatter.ofPattern("MM/dd")

fun formatRelativeTime(dateStr: String): String {
    // Delegates the parse to MessageStore, which handles the offset properly. The old body here
    // did `utcFmt.parse(dateStr.take(19))`, parsing any timestamp as UTC regardless of the offset
    // it carried, and allocated three SimpleDateFormats per call — from a per-item loop.
    val millis = com.notifyhub.client.data.MessageStore.parseTimestampToMillis(dateStr)
        ?: return dateStr
    val diff = System.currentTimeMillis() - millis

    // Clock skew or a future-dated message would otherwise render as a negative age.
    if (diff < 0) return I18n["time_just_now"]

    return when {
        diff < 60_000 -> I18n["time_just_now"]
        diff < 3_600_000 -> "${(diff / 60_000).toInt()}${I18n["time_minutes_ago"]}"
        diff < 86_400_000 -> "${(diff / 3_600_000).toInt()}${I18n["time_hours_ago"]}"
        diff < 2_592_000_000 -> "${(diff / 86_400_000).toInt()}${I18n["time_days_ago"]}"
        else -> RELATIVE_DATE_FORMATTER.format(
            java.time.Instant.ofEpochMilli(millis).atZone(java.time.ZoneId.systemDefault())
        )
    }
}
