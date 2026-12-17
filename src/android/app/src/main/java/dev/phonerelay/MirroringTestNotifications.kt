package dev.phonerelay

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.service.notification.StatusBarNotification

/** Ordinary own-app notification; correlation metadata stays local and grants no authority. */
object MirroringTestNotifications {
    private const val CHANNEL = "mirroring-tests"
    private const val TAG = "mirroring-test"
    private const val ID = 2
    private const val ATTEMPT = "dev.phonerelay.TEST_ATTEMPT"

    fun post(
        context: Context,
        attempt: String,
    ): TestNotificationStage =
        try {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.mirroring_test_channel), NotificationManager.IMPORTANCE_DEFAULT),
            )
            val channel = manager.getNotificationChannel(CHANNEL)
            when {
                Build.VERSION.SDK_INT >= 33 &&
                    context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED ||
                    !manager.areNotificationsEnabled() -> TestNotificationStage.POSTING_DENIED
                channel.importance == NotificationManager.IMPORTANCE_NONE ||
                    (
                        Build.VERSION.SDK_INT >= 28 &&
                            channel.group?.let { manager.getNotificationChannelGroup(it)?.isBlocked } == true
                    ) -> TestNotificationStage.CHANNEL_BLOCKED
                else -> {
                    manager.notify(
                        TAG,
                        ID,
                        Notification.Builder(context, CHANNEL)
                            .setSmallIcon(R.drawable.ic_notification_relay)
                            .setContentTitle(context.getString(R.string.mirroring_test_title))
                            .setContentText(context.getString(R.string.mirroring_test_body))
                            .setContentIntent(
                                PendingIntent.getActivity(
                                    context,
                                    0,
                                    Intent(context, MirroringActivity::class.java),
                                    PendingIntent.FLAG_IMMUTABLE,
                                ),
                            ).setAutoCancel(true)
                            .addExtras(Bundle().apply { putString(ATTEMPT, attempt) })
                            .build(),
                    )
                    TestNotificationStage.POSTED
                }
            }
        } catch (_: SecurityException) {
            TestNotificationStage.POSTING_DENIED
        } catch (_: RuntimeException) {
            TestNotificationStage.POST_FAILED
        }

    fun attempt(
        context: Context,
        notification: StatusBarNotification,
    ): String? =
        if (notification.packageName == context.packageName && notification.tag == TAG && notification.id == ID) {
            notification.notification.extras.getString(ATTEMPT)
        } else {
            null
        }
}
