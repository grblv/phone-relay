package dev.phonerelay

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNotificationListenerService

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
class MirroringTestNotificationsTest {
    @Implements(NotificationListenerService::class)
    class ListenerWithoutRanking : ShadowNotificationListenerService() {
        @Implementation
        override fun getCurrentRanking(): NotificationListenerService.RankingMap? = null
    }

    @Test
    @Config(sdk = [33])
    fun postingPermissionAppDisablementAndChannelBlockingAreNotReportedAsAcceptedPosts() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(NotificationManager::class.java)
        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertEquals(PackageManager.PERMISSION_DENIED, context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        assertEquals(TestNotificationStage.POSTING_DENIED, MirroringTestNotifications.post(context, "denied"))
        assertEquals(0, manager.activeNotifications.size)
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(false)
        assertEquals(TestNotificationStage.POSTING_DENIED, MirroringTestNotifications.post(context, "disabled"))
        shadowOf(manager).setNotificationsEnabled(true)
        val channel = manager.notificationChannels.single()
        channel.importance = NotificationManager.IMPORTANCE_NONE
        manager.createNotificationChannel(channel)
        assertEquals(TestNotificationStage.CHANNEL_BLOCKED, MirroringTestNotifications.post(context, "blocked"))
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test
    fun onlyTheExactOwnAppSampleObservedByTheListenerCanAwaitUploadAndAppExclusionStillApplies() {
        val context = RuntimeEnvironment.getApplication()
        val platform = AndroidMirroringPlatform(context)
        val listener = Robolectric.buildService(MirroringNotificationListener::class.java).get()
        platform.listener = listener
        platform.postTestNotification("latest")
        val sample = context.getSystemService(NotificationManager::class.java).activeNotifications.single()
        assertEquals(TestNotificationStage.NOT_OBSERVED, platform.testNotificationStage("latest", MirroringFilter(emptySet(), false)))
        shadowOf(listener).addActiveNotification(sample)
        assertEquals(TestNotificationStage.AWAITING_UPLOAD, platform.testNotificationStage("latest", MirroringFilter(emptySet(), true)))
        assertEquals(TestNotificationStage.NOT_OBSERVED, platform.testNotificationStage("older", MirroringFilter(emptySet(), false)))
        assertEquals(
            TestNotificationStage.FILTERED_APP,
            platform.testNotificationStage("latest", MirroringFilter(setOf(context.packageName), false)),
        )
    }

    @Test
    fun sampleIsAnOrdinaryDefaultNotificationAndRepeatedTestsReplaceTheSameIdentityWithoutRaisingImportance() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(NotificationManager::class.java)
        assertEquals(TestNotificationStage.POSTED, MirroringTestNotifications.post(context, "first"))
        val first = manager.activeNotifications.single()
        assertEquals("first", MirroringTestNotifications.attempt(context, first))
        assertEquals(context.getString(R.string.mirroring_test_title), first.notification.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("This is a test notification from Phone Relay.", first.notification.extras.getString(Notification.EXTRA_TEXT))
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, manager.getNotificationChannel(first.notification.channelId).importance)
        assertNotNull(first.notification.contentIntent)
        assertFalse(first.notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        manager.getNotificationChannel(first.notification.channelId).also {
            it.importance = NotificationManager.IMPORTANCE_LOW
            manager.createNotificationChannel(it)
        }
        assertEquals(TestNotificationStage.POSTED, MirroringTestNotifications.post(context, "second"))
        val second = manager.activeNotifications.single()
        assertEquals(first.key, second.key)
        assertEquals("second", MirroringTestNotifications.attempt(context, second))
        assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel(second.notification.channelId).importance)
    }
}
