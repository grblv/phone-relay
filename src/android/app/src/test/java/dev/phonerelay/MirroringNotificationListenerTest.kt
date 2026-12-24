package dev.phonerelay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.service.notification.StatusBarNotification
import androidx.work.Configuration
import androidx.work.WorkManager
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MirroringNotificationListenerTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun onlyNotificationsOfSelectedAppsStartASync() {
        WorkManager.initialize(context, Configuration.Builder().build())
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("chat", "Chat", NotificationManager.IMPORTANCE_DEFAULT))
        manager.notify(1, Notification.Builder(context, "chat").setSmallIcon(android.R.drawable.ic_dialog_info).build())
        val notification = manager.activeNotifications.single()
        val listener = Robolectric.buildService(MirroringNotificationListener::class.java).get()
        val events: List<(StatusBarNotification) -> Unit> = listOf(listener::onNotificationPosted, listener::onNotificationRemoved)
        for (event in events) {
            MirroringRuntime::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
            val runtime = MirroringRuntime.get(context)
            // On without notification access: starting a sync shows that at once.
            runtime.platform.enabled = true
            runtime.platform.excludedPackages = setOf(context.packageName)
            val before = runtime.mirror.status.value
            event(notification)
            assertEquals(before, runtime.mirror.status.value)
            runtime.platform.excludedPackages = emptySet()
            event(notification)
            assertEquals(MirroringReadiness.ACCESS_REQUIRED, runtime.mirror.status.value.readiness)
            runtime.platform.enabled = false
            runtime.platform.cleanup = null
        }
    }
}
