package dev.phonerelay

import android.app.Notification
import android.app.Person
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Framework Notification/Bundle fixtures under Robolectric, not physical Android listener evidence. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AndroidNotificationContentTest {
    @Test
    fun aNotificationWhoseTextIsAndroidsRedactionPlaceholderIsMarkedRedacted() {
        val placeholder = "Sensitive notification content hidden"

        fun read(text: String) =
            AndroidNotificationContent.read(
                Notification.Builder(RuntimeEnvironment.getApplication(), "synthetic").setContentTitle("Bank").setContentText(text).build(),
                "code",
                "Bank",
                "bank-app",
                null,
                redactedText = placeholder,
            )
        assertEquals(true, read(placeholder).redacted)
        assertEquals(false, read("Your code is 123456").redacted)
    }

    @Test
    fun onlyANotificationThatIsNotOngoingCanBeDismissed() {
        fun read(ongoing: Boolean) =
            AndroidNotificationContent.read(
                Notification.Builder(RuntimeEnvironment.getApplication(), "synthetic").setContentTitle("Song").setOngoing(ongoing).build(),
                "media",
                "Player",
                "player-app",
                null,
            )
        assertEquals(true, read(ongoing = false).dismissable)
        assertEquals(false, read(ongoing = true).dismissable)
    }

    @Test
    @Config(sdk = [26])
    @Suppress("DEPRECATION")
    fun minimumApiMessagingUsesSupportedCompatibilityExtractionAndExcludesHistoricMessages() {
        val notification =
            Notification.Builder(RuntimeEnvironment.getApplication(), "synthetic")
                .setStyle(
                    Notification.MessagingStyle("Me").setConversationTitle("Thread")
                        .addHistoricMessage(Notification.MessagingStyle.Message("Old history", 1, "Alice"))
                        .addMessage("Current message", 2, "Bob"),
                ).build()
        val source = AndroidNotificationContent.read(notification, "minimum", "Chat", "chat-app", null)
        assertEquals("Thread", source.conversation)
        assertEquals("Bob", source.sender)
        assertEquals(listOf("Bob: Current message"), source.lines)
    }

    @Test
    fun messagingAndInboxStylesExposeOnlyAvailableConversationAndMessageLines() {
        val context = RuntimeEnvironment.getApplication()
        val self = Person.Builder().setName("Me").build()
        val alice = Person.Builder().setName("Alice").build()
        val bob = Person.Builder().setName("Bob").build()
        val notification =
            Notification.Builder(context, "synthetic")
                .setStyle(
                    Notification.MessagingStyle(self).setConversationTitle("Project chat")
                        .addMessage("First 😀", 10, alice).addMessage("Second 🚀", 20, bob),
                ).build()
        val source = AndroidNotificationContent.read(notification, "message", "Chat", "chat-app", null)
        assertEquals("Project chat", source.conversation)
        // The dashboard relies on this framework title to show the conversation and sender apart.
        assertEquals("Project chat: Bob", source.title)
        assertEquals("Bob", source.sender)
        assertEquals(listOf("Alice: First 😀", "Bob: Second 🚀"), source.lines)
        val inbox =
            Notification.Builder(context, "synthetic")
                .setStyle(Notification.InboxStyle().addLine("First inbox line").addLine("Second inbox line")).build()
        assertEquals(
            listOf("First inbox line", "Second inbox line"),
            AndroidNotificationContent.read(inbox, "inbox", "Inbox", "inbox-app", null).lines,
        )
        val partial = Notification.Builder(context, "synthetic").setContentTitle("Title only").build()
        val available = AndroidNotificationContent.read(partial, "partial", "Chat", "chat-app", null)
        assertEquals("Title only", available.title)
        assertEquals("", available.body)
        val absent = AndroidNotificationContent.read(Notification(), "absent", "Chat", "chat-app", null)
        assertEquals("Chat", absent.appName)
        assertEquals("", absent.title)
        assertEquals("", absent.body)
        assertEquals(emptyList<String>(), absent.lines)
    }

    @Test
    @Suppress("DEPRECATION")
    fun aChatOverTheBudgetKeepsItsNewestMessagesInOrder() {
        val style = Notification.MessagingStyle("Me")
        for (index in 1..5) style.addMessage("$index".repeat(5_000), index.toLong(), "Bob")
        val notification = Notification.Builder(RuntimeEnvironment.getApplication(), "synthetic").setStyle(style).build()
        val source = AndroidNotificationContent.read(notification, "long", "Chat", "chat-app", null)
        assertEquals(listOf("Bob: " + "4".repeat(5_000), "Bob: " + "5".repeat(5_000)), source.lines.takeLast(2))
        assertEquals(false, source.lines.any { "1" in it || "2" in it })
        assertEquals(true, source.truncated)
        assertEquals(true, source.textCodepointCount() <= 16_000)
    }

    @Test
    fun frameworkExtrasShareAnAggregateUnicodeBudgetAndDoNotSplitMessageLinesOrEmoji() {
        val notification = Notification()
        notification.extras.putCharSequence(Notification.EXTRA_TITLE, "Title")
        notification.extras.putCharSequence(Notification.EXTRA_TEXT, "😀".repeat(15_990))
        notification.extras.putCharSequence(Notification.EXTRA_BIG_TEXT, "🚀🚀🚀")
        notification.extras.putCharSequence(Notification.EXTRA_CONVERSATION_TITLE, "Conversation")
        notification.extras.putCharSequenceArray(Notification.EXTRA_TEXT_LINES, arrayOf("Not retained"))
        val source = AndroidNotificationContent.read(notification, "bounded", "App", "opaque-app", null)
        assertEquals("😀".repeat(15_990), source.body)
        assertEquals("🚀🚀", source.expandedText)
        assertEquals("", source.conversation)
        assertEquals(emptyList<String>(), source.lines)
        assertEquals(true, source.truncated)
        notification.extras.clear()
        notification.extras.putCharSequenceArray(Notification.EXTRA_TEXT_LINES, arrayOf("😀".repeat(15_998), "🚀🚀"))
        val lines = AndroidNotificationContent.read(notification, "lines", "A", "opaque-app", null)
        assertEquals(listOf("😀".repeat(15_998), "🚀"), lines.lines)
        assertEquals(true, lines.truncated)
        notification.extras.clear()
        notification.extras.putCharSequence(Notification.EXTRA_TITLE, "Keep title")
        val oversizedLabel = AndroidNotificationContent.read(notification, "label", "😀".repeat(16_001), "opaque-app", null)
        assertEquals("Keep title", oversizedLabel.title)
        assertEquals(15_990, oversizedLabel.appName.codePointCount(0, oversizedLabel.appName.length))
        assertEquals(true, oversizedLabel.truncated)
    }

    @Test
    @Config(sdk = [26, 28])
    fun bigTextStylePreservesShortAndExpandedContentAndEncryptedGroupingIdentity() {
        val notification =
            Notification.Builder(RuntimeEnvironment.getApplication(), "synthetic")
                .setContentTitle("Title")
                .setContentText("Short text")
                .setStyle(
                    Notification.BigTextStyle().bigText("Complete expanded text 😀")
                        .setBigContentTitle("Expanded heading").setSummaryText("Distinct style summary"),
                )
                .setGroup("private-group")
                .setGroupSummary(true)
                .setWhen(42)
                .build()
        val source = AndroidNotificationContent.read(notification, "opaque-record", "Synthetic", "opaque-app", "opaque-group")
        assertEquals("Synthetic", source.appName)
        assertEquals("Title", source.title)
        assertEquals("Short text", source.body)
        assertEquals("Complete expanded text 😀", source.expandedText)
        assertEquals("Expanded heading", source.expandedTitle)
        assertEquals("Distinct style summary", source.summaryText)
        assertEquals(42L, source.notificationTime)
        assertEquals("opaque-app", source.appId)
        assertEquals("opaque-group", source.groupId)
        assertEquals(true, source.groupSummary)
        assertFalse(source.truncated)
    }
}
