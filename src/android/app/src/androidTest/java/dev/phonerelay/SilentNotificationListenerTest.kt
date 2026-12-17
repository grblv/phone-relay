package dev.phonerelay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.service.notification.NotificationListenerService.Ranking
import android.service.notification.StatusBarNotification
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID

class SilentNotificationListenerTest {
    @Test
    fun realListenerFiltersLowAndMinButKeepsMutedDefault() = withListener(::checkImportance)

    private fun checkImportance(
        context: Context,
        platform: AndroidMirroringPlatform,
        manager: NotificationManager,
    ) {
        val attempt = UUID.randomUUID().toString()
        val allowed = TestNotificationStage.AWAITING_UPLOAD
        val filtered = TestNotificationStage.FILTERED_IMPORTANCE
        val unobserved = TestNotificationStage.NOT_OBSERVED
        val skip = MirroringFilter(emptySet(), true)
        val keep = MirroringFilter(emptySet(), false)
        val cases =
            listOf(
                NotificationManager.IMPORTANCE_LOW to filtered,
                NotificationManager.IMPORTANCE_MIN to filtered,
                NotificationManager.IMPORTANCE_DEFAULT to allowed,
            )

        assertEquals(TestNotificationStage.POSTED, platform.postTestNotification(attempt))
        awaitCondition("Listener didn't see the ordinary test notification") {
            platform.testNotificationStage(attempt, skip) == allowed
        }
        assertEquals(
            TestNotificationStage.FILTERED_APP,
            platform.testNotificationStage(attempt, MirroringFilter(setOf(context.packageName), false)),
        )
        val sample = manager.activeNotifications.single { MirroringTestNotifications.attempt(context, it) == attempt }
        for ((importance, expected) in cases) {
            manager.cancel(sample.tag, sample.id)
            awaitCondition("Listener didn't observe removal") { platform.testNotificationStage(attempt, keep) == unobserved }
            val channel = "listener-test-$attempt-$importance"
            manager.createNotificationChannel(
                NotificationChannel(channel, "Synthetic listener test", importance).apply { setSound(null, null) },
            )
            try {
                assertEquals(null, manager.getNotificationChannel(channel).sound)
                manager.notify(
                    sample.tag,
                    sample.id,
                    Notification.Builder.recoverBuilder(context, sample.notification).setChannelId(channel).build(),
                )
                awaitCondition("Listener didn't see the expected Android ranking at importance $importance") {
                    val service = platform.listener ?: return@awaitCondition false
                    val ranking = Ranking()
                    service.currentRanking?.getRanking(sample.key, ranking) == true &&
                        ranking.importance == importance &&
                        platform.testNotificationStage(attempt, keep) == allowed
                }
                assertEquals("Skip silent on at importance $importance", expected, platform.testNotificationStage(attempt, skip))
                assertEquals("Skip silent off at importance $importance", allowed, platform.testNotificationStage(attempt, keep))
            } finally {
                manager.deleteNotificationChannel(channel)
            }
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun listenerExposesExpandedMessagingAndGroupedFieldsWithoutInventingMissingText() =
        withListener { context, platform, manager ->
            val tag = "rich-${UUID.randomUUID()}"
            val channel = "fixture-$tag"
            manager.createNotificationChannel(NotificationChannel(channel, "Synthetic rich test", NotificationManager.IMPORTANCE_LOW))
            try {
                fun builder(id: Int) =
                    Notification.Builder(context, channel).setSmallIcon(android.R.drawable.ic_dialog_info).setWhen(1000L - id)
                manager.notify(
                    tag,
                    1,
                    builder(1).setGroup(tag).setGroupSummary(true).setContentTitle("Group summary").setContentText("Summary preview")
                        .setStyle(Notification.BigTextStyle().bigText("Expanded 😀").setSummaryText("Distinct summary")).build(),
                )
                manager.notify(
                    tag,
                    2,
                    builder(2).setGroup(tag)
                        .setStyle(
                            Notification.MessagingStyle("Me").setConversationTitle("Fixture conversation")
                                .addMessage("First 😀", 1, "Alice").addMessage("Second", 2, "Bob"),
                        ).build(),
                )
                manager.notify(tag, 3, builder(3).setContentTitle("Title only").build())
                manager.notify(tag, 4, builder(4).build())
                for (id in 5..6) {
                    manager.notify(
                        tag,
                        id,
                        builder(id).setGroup("$tag-duplicate").setGroupSummary(id == 5)
                            .setContentTitle("Matching title").setContentText("Matching preview").build(),
                    )
                }
                var observed = emptyMap<Int, StatusBarNotification>()
                awaitCondition("Listener didn't receive all six rich fixtures") {
                    observed =
                        platform.listener?.activeNotifications.orEmpty()
                            .filter { it.packageName == context.packageName && it.tag == tag }.associateBy { it.id }
                    observed.keys == (1..6).toSet()
                }

                fun source(id: Int): MirroringSource {
                    val item = observed.getValue(id)
                    return AndroidNotificationContent.read(
                        item.notification,
                        "fixture-$id",
                        "Phone Relay",
                        "fixture-app",
                        item.groupKey.takeIf { item.isGroup }?.let(PairingProtocol::digest),
                    )
                }
                val summary = source(1)
                val child = source(2)
                assertEquals("Group summary", summary.title)
                assertEquals("Expanded 😀", summary.expandedText)
                assertEquals("Distinct summary", summary.summaryText)
                assertTrue(summary.groupSummary)
                assertFalse(child.groupSummary)
                assertTrue(!summary.groupId.isNullOrEmpty())
                assertEquals(summary.groupId, child.groupId)
                assertEquals("Fixture conversation", child.conversation)
                assertEquals("Bob", child.sender)
                assertEquals(listOf("Alice: First 😀", "Bob: Second"), child.lines)
                assertEquals("Title only", source(3).title)
                assertEquals("", source(3).body)
                assertEquals("Phone Relay", source(4).appName)
                assertEquals("", source(4).title)
                assertEquals("", source(4).body)
                assertTrue(source(4).lines.isEmpty())
                assertTrue(source(5).groupSummary)
                assertFalse(source(6).groupSummary)
                assertEquals(source(5).groupId, source(6).groupId)
                if (InstrumentationRegistry.getArguments().getString("exportRichFixture") == "true") {
                    exportListenerSnapshot(context, (1..6).map(::source))
                }
            } finally {
                manager.deleteNotificationChannel(channel)
            }
        }

    private fun withListener(test: (Context, AndroidMirroringPlatform, NotificationManager) -> Unit) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableListenerTest") == "true")
        check(Build.HARDWARE == "ranchu")
        check(Build.VERSION.SDK_INT == Build.VERSION_CODES.O)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val platform = MirroringRuntime.get(context.applicationContext).platform
        assertFalse(platform.enabled)
        assertTrue(PairingIdentityStore(context).read() == null)
        assertFalse(platform.hasAccess())
        val manager = context.getSystemService(NotificationManager::class.java)
        assertTrue(manager.activeNotifications.isEmpty())
        val listener = ComponentName(context, MirroringNotificationListener::class.java).flattenToString()

        fun listenerSetting(command: String): String =
            ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand("settings $command"),
            ).bufferedReader().use { it.readText().trim() }

        val accessSetting = "secure enabled_notification_listeners"
        assertEquals("null", listenerSetting("get $accessSetting"))
        try {
            // shortcut: Android 8.0 has no notification shell commands; use allow_listener for a newer test image.
            listenerSetting("put $accessSetting $listener")
            awaitCondition("Android didn't connect Phone Relay's listener") { platform.hasAccess() && platform.listenerConnected() }
            test(context, platform, manager)
        } finally {
            manager.cancelAll()
            try {
                // Refresh the compatibility cache with an empty list before restoring the absent setting.
                listenerSetting("put $accessSetting ''")
                awaitCondition("Phone Relay's listener access was not revoked") { !platform.hasAccess() }
            } finally {
                listenerSetting("delete $accessSetting")
                assertEquals("null", listenerSetting("get $accessSetting"))
            }
        }
    }

    private fun awaitCondition(
        message: String,
        condition: () -> Boolean,
    ) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (!condition() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50)
        assertTrue(message, condition())
    }
}
