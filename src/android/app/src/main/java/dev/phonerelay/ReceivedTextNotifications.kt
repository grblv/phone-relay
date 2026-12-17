package dev.phonerelay

import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.service.notification.StatusBarNotification
import android.widget.Toast

/** The first web link in [text], without the punctuation of the sentence around it. */
internal fun webLink(text: String): String? {
    val link = Regex("https?://[^\\s<>\"]+").find(text)?.value?.trimEnd('.', ',', ';', ':', '!', '?', '\'') ?: return null
    // Keep a closing bracket that the address itself opened, as in /wiki/Relay_(device).
    val url = if (link.endsWith(')') && '(' !in link) link.trimEnd(')') else link
    return url.takeIf { Uri.parse(it).host?.isNotEmpty() == true }
}

/** One notification per text a browser sent. They are never mirrored back to browsers. */
class ReceivedTextNotifications(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun show(
        text: ReceivedText,
        browserName: String?,
    ) {
        createChannel()
        val title = context.getString(R.string.received_text_from, browserName ?: context.getString(R.string.browsers_unnamed))
        val link = webLink(text.text)
        val locked = context.getSystemService(KeyguardManager::class.java).isDeviceLocked

        fun builder() =
            Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_notification_relay)
                .setWhen(text.sentAt).setShowWhen(true)

        fun action(
            label: Int,
            action: String,
            value: String,
        ) = Notification.Action.Builder(
            null,
            context.getString(label),
            activity(
                Intent(context, ReceivedTextActionActivity::class.java).setAction(action).setData(Uri.fromParts("text", text.id, null))
                    .putExtra(ReceivedTextActionActivity.VALUE, value),
            ),
        ).build()
        val notification =
            builder().setContentTitle(title).setContentText(text.text).setStyle(Notification.BigTextStyle().bigText(text.text))
                .setContentIntent(
                    activity(
                        Intent(context, PushTextActivity::class.java).setData(Uri.fromParts("text", text.id, null))
                            .putExtra(PushTextActivity.RECEIVED_TEXT, text.id),
                    ),
                )
                .addAction(action(R.string.received_text_copy, ReceivedTextActionActivity.COPY, text.text))
                .apply { if (link != null) addAction(action(R.string.received_text_open, ReceivedTextActionActivity.OPEN, link)) }
                // Kept off a locked screen whatever it may show: PRIVATE would follow Android's setting, which shows all by default.
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setTimeoutAfter((text.sentAt + ReceivedText.LIFETIME_MILLIS - System.currentTimeMillis()).coerceAtLeast(1))
                .setAutoCancel(true)
                // Locked, the line below vibrates instead. Android mutes a notification only as part of a group.
                .apply { if (locked) setGroup(CHANNEL).setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY) }
                .build()
        manager.notify(text.id, ID, notification)
        if (locked) {
            manager.notify(
                LOCKED_ID,
                builder().setContentTitle(context.getString(R.string.received_text_locked))
                    .setContentIntent(activity(Intent(context, PushTextActivity::class.java)))
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setTimeoutAfter(ReceivedText.LIFETIME_MILLIS)
                    .setAutoCancel(true)
                    .build(),
            )
        }
    }

    /** The texts themselves show now. */
    fun unlocked() = manager.cancel(LOCKED_ID)

    private fun activity(intent: Intent) =
        PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** Clears the notifications of every other text. */
    fun keep(ids: Set<String>) {
        manager.activeNotifications.filter { owns(it) && it.tag != null && it.tag !in ids }.forEach { manager.cancel(it.tag, it.id) }
        if (ids.isEmpty()) manager.cancel(LOCKED_ID)
    }

    /** By channel, which also covers the summary Android adds over several. */
    fun owns(notification: StatusBarNotification) =
        notification.packageName == context.packageName && notification.notification.channelId == CHANNEL

    fun blocked(): Boolean {
        createChannel()
        return !manager.areNotificationsEnabled() ||
            manager.getNotificationChannel(CHANNEL).importance == NotificationManager.IMPORTANCE_NONE
    }

    private fun createChannel() =
        manager.createNotificationChannel(
            // High, so a text the owner has just sent pops up over the app in use.
            NotificationChannel(CHANNEL, context.getString(R.string.received_text_channel), NotificationManager.IMPORTANCE_HIGH),
        )

    companion object {
        const val ID = 3
        private const val LOCKED_ID = 4
        private const val CHANNEL = "received-texts"
    }
}

/** Copies a text or opens its link, then clears its notification. */
class ReceivedTextActionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val value = intent.getStringExtra(VALUE)
        if (value != null && perform(value)) {
            getSystemService(NotificationManager::class.java).cancel(intent.data?.schemeSpecificPart, ReceivedTextNotifications.ID)
        }
        finish()
    }

    private fun perform(value: String): Boolean {
        if (intent.action == COPY) {
            copyText(this, value)
            return true
        }
        return try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(value)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.received_text_no_app, Toast.LENGTH_LONG).show()
            false
        }
    }

    companion object {
        const val COPY = "copy"
        const val OPEN = "open"
        const val VALUE = "value"
    }
}

/** Android 13 and later confirm the copy themselves. */
internal fun copyText(
    context: Context,
    text: String,
) = context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, text))
