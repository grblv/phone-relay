package dev.phonerelay

import android.app.Notification
import android.os.Bundle
import androidx.core.app.NotificationCompat

/** Supported framework extras only; never remote views, images, actions or underlying conversations. */
object AndroidNotificationContent {
    fun read(
        notification: Notification,
        id: String,
        appName: CharSequence,
        appId: String,
        groupId: String?,
        /** Android's text for a notification it redacted from this listener; null where Android has none. */
        redactedText: String? = null,
    ): MirroringSource {
        var truncated = false

        // Bound every copy before conversion; the aggregate budget is applied before returning.
        fun text(
            value: CharSequence?,
            limit: Int = 16_000,
        ): String {
            if (value == null) return ""
            var end = 0
            var count = 0
            while (end < value.length && count < limit) {
                end += Character.charCount(Character.codePointAt(value, end))
                count++
            }
            if (end < value.length) truncated = true
            return value.subSequence(0, end).toString()
        }
        val extras = notification.extras
        val title = text(extras?.getCharSequence(Notification.EXTRA_TITLE))
        val body = text(extras?.getCharSequence(Notification.EXTRA_TEXT))
        val expanded = text(extras?.getCharSequence(Notification.EXTRA_BIG_TEXT))
        val expandedTitle = text(extras?.getCharSequence(Notification.EXTRA_TITLE_BIG))
        val summaryText = text(extras?.getCharSequence(Notification.EXTRA_SUMMARY_TEXT))
        val label = text(appName)
        val conversation = text(extras?.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE))

        @Suppress("DEPRECATION")
        val messages = extras?.getParcelableArray(Notification.EXTRA_MESSAGES)

        fun message(index: Int): NotificationCompat.MessagingStyle.Message? {
            // Android's direct bundle reader is public only on API 30+. AndroidX supports our API 26 minimum.
            // Parse one current message at a time, without duplicating whole message/history arrays.
            val singleExtras =
                Bundle(extras).apply {
                    putParcelableArray(Notification.EXTRA_MESSAGES, arrayOf(messages!![index]))
                    remove(Notification.EXTRA_HISTORIC_MESSAGES)
                }
            val single = Notification().apply { this.extras = singleExtras }
            return NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(single)?.messages?.firstOrNull()
        }

        @Suppress("DEPRECATION")
        val sender = if (messages.isNullOrEmpty()) "" else text(message(messages.lastIndex)?.sender)
        val base =
            boundedNotification(
                MirroringSource(
                    id, label, title, body, normalizedNotificationTime(notification.`when`), truncated,
                    expandedText = expanded, sender = sender, conversation = conversation, appId = appId, groupId = groupId,
                    groupSummary = groupId != null && (notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0,
                    expandedTitle = expandedTitle, summaryText = summaryText,
                    redacted = redactedText != null && body == redactedText,
                    dismissable = (notification.flags and Notification.FLAG_ONGOING_EVENT) == 0,
                ),
            )
        var remaining = 16_000 - base.textCodepointCount().toInt()
        val lines = mutableListOf<String>()
        if (messages != null) {
            // Newest first, so a long chat loses its oldest messages.
            for (index in messages.indices.reversed()) {
                if (remaining == 0) {
                    truncated = true
                    break
                }
                val entry = message(index) ?: continue

                @Suppress("DEPRECATION")
                val name = text(entry.sender, remaining)
                val content = text(entry.text, remaining)
                val line = text(if (name.isNotEmpty()) "$name: $content" else content, remaining)
                if (line.isNotEmpty()) lines.add(0, line)
                remaining -= line.codePointCount(0, line.length)
            }
        }
        for (value in extras?.getCharSequenceArray(Notification.EXTRA_TEXT_LINES) ?: emptyArray()) {
            if (remaining == 0) {
                truncated = true
                break
            }
            val line = text(value, remaining)
            if (line.isNotEmpty()) lines.add(line)
            remaining -= line.codePointCount(0, line.length)
        }
        return base.copy(lines = lines, truncated = base.truncated || truncated)
    }
}
