package dev.phonerelay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

internal class ConnectionNotifications(private val context: Context) : ConnectionAlerts {
    private val manager = context.getSystemService(NotificationManager::class.java)

    override fun show(problem: ConnectionProblem): Boolean {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.connection_channel), NotificationManager.IMPORTANCE_DEFAULT),
        )
        val blocked = manager.getNotificationChannel(CHANNEL).importance == NotificationManager.IMPORTANCE_NONE
        if (!manager.areNotificationsEnabled() || blocked) {
            return false
        }
        val openApp =
            PendingIntent.getActivity(
                context,
                1,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        val notification =
            Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification_relay)
                .setContentTitle(
                    context.getString(
                        if (problem.requiresSetup) R.string.connection_set_up_title else R.string.connection_attention_title,
                    ),
                )
                .setContentText(context.getString(R.string.connection_attention_body))
                .setStyle(Notification.BigTextStyle().bigText(context.getString(R.string.connection_attention_body)))
                .setContentIntent(openApp)
                .setCategory(Notification.CATEGORY_ERROR)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .build()
        return try {
            manager.notify(CHANNEL, 2, notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    override fun clear() {
        manager.cancel(CHANNEL, 2)
    }

    private companion object {
        const val CHANNEL = "connection-status"
    }
}
