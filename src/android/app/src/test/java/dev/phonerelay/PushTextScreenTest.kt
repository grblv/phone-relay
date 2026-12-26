package dev.phonerelay

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.AutoCompleteTextView
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.work.Configuration
import androidx.work.WorkManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.time.Duration
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PushTextScreenTest {
    private val context = RuntimeEnvironment.getApplication()
    private val opened = mutableListOf<ActivityController<*>>()

    @Before
    fun setUp() {
        SoftwareKeyStore.install()
        SoftwareKeyStore.entries["phone-relay-notification-checkpoint"] =
            KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        runCatching { WorkManager.initialize(context, Configuration.Builder().build()) }
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        allowAccess(true)
        // The process-wide runtime would keep the previous test's files.
        MirroringRuntime::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        platform.enabled = true
        platform.appsReviewed = true
    }

    @After
    fun tearDown() {
        opened.forEach { it.pause().stop().destroy() }
        platform.enabled = false
    }

    private val platform get() = MirroringRuntime.get(context).platform

    private fun allowAccess(allowed: Boolean) =
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            if (allowed) "${context.packageName}/dev.phonerelay.MirroringNotificationListener" else "",
        )

    /** File work runs on real background threads; each settles before the main looper shows its result. */
    private fun settle() =
        repeat(20) {
            Thread.sleep(10)
            shadowOf(Looper.getMainLooper()).idle()
        }

    private fun open(intent: Intent = Intent(context, PushTextActivity::class.java)): PushTextActivity {
        val controller = Robolectric.buildActivity(PushTextActivity::class.java, intent).setup()
        opened.add(controller)
        settle()
        return controller.get()
    }

    private fun share(
        text: String,
        subject: String? = null,
    ) = open(
        Intent(Intent.ACTION_SEND).setClass(context, PushTextActivity::class.java).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, text).putExtra(Intent.EXTRA_SUBJECT, subject),
    )

    private val PushTextActivity.field get() = findViewById<EditText>(R.id.push_text_field)
    private val PushTextActivity.push get() = findViewById<Button>(R.id.push_text_action)
    private val PushTextActivity.card get() = findViewById<View>(R.id.chat_problem)
    private val PushTextActivity.cardHeadline get() = findViewById<TextView>(R.id.chat_problem_headline).text.toString()
    private val PushTextActivity.rows get() = findViewById<ViewGroup>(R.id.push_text_rows)

    private fun saved() = runBlocking { platform.pushedTexts().map { it.text } }

    @Test
    fun pushingSavesTheTextClearsTheFieldAndListsItAsWaiting() {
        val screen = open()
        assertFalse(screen.push.isEnabled)
        assertEquals(0, screen.rows.childCount)
        screen.field.setText(" Buy milk\n")
        assertTrue(screen.push.isEnabled)
        screen.push.performClick()
        settle()
        assertEquals(listOf(" Buy milk\n"), saved())
        assertEquals("", screen.field.text.toString())
        assertEquals(1, screen.rows.childCount)
        assertEquals("Buy milk", screen.rows.getChildAt(0).findViewById<TextView>(R.id.text_body).text.toString())
        assertEquals(listOf("Waiting to sync · All browsers"), screen.subtitles())
    }

    @Test
    fun pushingAndRemovingATextRetryAtOnceButKeepTheProblemShownUntilTheNextResult() {
        val runtime = MirroringRuntime.get(context)
        val later = System.currentTimeMillis() + 3_600_000
        val problems =
            mapOf(
                MirroringReadiness.FAILED to MirroringRetryState(failures = 3, notBefore = later, failure = "Synthetic failure"),
                MirroringReadiness.CREDENTIALS_REJECTED to MirroringRetryState(credentialsRejected = true),
            )
        for ((readiness, retry) in problems) {
            fun keepsTheProblem(ask: suspend () -> Unit) {
                platform.retryState = retry
                runtime.changed()
                waitFor("$readiness") {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
                    runtime.mirror.status.value.readiness == readiness
                }
                val problem = runtime.mirror.status.value
                runBlocking { ask() }
                assertEquals(0L, platform.retryState.notBefore)
                assertFalse(platform.retryState.credentialsRejected)
                assertEquals(problem, runtime.mirror.status.value)
            }
            keepsTheProblem { runtime.pushText("Buy milk", null) }
            keepsTheProblem { runtime.removePushedText(platform.pushedTexts().single().id) }
        }
    }

    @Test
    fun aTextDismissedInABrowserLeavesTheChatWhileTheProblemShownStaysTheSame() {
        val runtime = MirroringRuntime.get(context)
        runBlocking { platform.pushText("Buy milk", null) }
        val later = System.currentTimeMillis() + 3_600_000
        platform.retryState = MirroringRetryState(failures = 3, notBefore = later, failure = "Synthetic failure")

        fun sync() {
            runtime.changed()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            settle()
        }
        val screen = open()
        sync()
        val problem = runtime.mirror.status.value
        assertEquals(MirroringReadiness.FAILED, problem.readiness)
        assertEquals(1, screen.rows.childCount)

        runBlocking { platform.removePushedText(platform.pushedTexts().single().id) }
        sync()
        assertEquals(problem, runtime.mirror.status.value)
        assertEquals(0, screen.rows.childCount)
    }

    @Test
    fun theFieldTakesNoTypingWhileItsTextIsPushed() {
        val screen = open()
        screen.field.setText("hello")
        whileBackgroundWaits {
            screen.push.performClick()
            // Typing now would be cleared with the pushed text.
            assertFalse(screen.field.isEnabled)
        }
        settle()
        assertTrue(screen.field.isEnabled)
    }

    private val PushTextActivity.picker get() = findViewById<View>(R.id.push_text_target_row)
    private val PushTextActivity.target get() = findViewById<AutoCompleteTextView>(R.id.push_text_target)

    private fun PushTextActivity.subtitles() =
        (0 until rows.childCount).map { rows.getChildAt(it).findViewById<TextView>(R.id.text_state).text.toString() }

    private fun pair(vararg browsers: Pair<String, String?>) {
        pairBrowsers(context, mapOf(*browsers))
        runBlocking { platform.pairing() }
    }

    private fun PushTextActivity.choose(position: Int) =
        target.onItemClickListener.onItemClick(null, null, position, target.adapter.getItemId(position))

    @Test
    fun theChosenBrowserStaysAfterAPushAndAReopenedScreenStartsAtAllBrowsers() {
        pair("laptop-0123" to "Work laptop", "desktop-456" to null)
        val screen = open()
        assertEquals(View.VISIBLE, screen.picker.visibility)
        assertEquals("All browsers", screen.target.text.toString())
        val choices = (0 until screen.target.adapter.count).map { screen.target.adapter.getItem(it).toString() }
        assertEquals(listOf("All browsers", "Unnamed browser (desktop-)", "Work laptop (laptop-0)"), choices)
        screen.choose(2)
        screen.field.setText("Buy milk")
        screen.push.performClick()
        settle()
        assertEquals(listOf("laptop-0123"), runBlocking { platform.pushedTexts().map { it.browserId } })
        assertEquals(listOf("Waiting to sync · Work laptop (laptop-0)"), screen.subtitles())
        assertEquals("Work laptop (laptop-0)", screen.target.text.toString())
        screen.field.setText("Eggs")
        screen.push.performClick()
        settle()
        assertEquals(listOf("laptop-0123", "laptop-0123"), runBlocking { platform.pushedTexts().map { it.browserId } })
        assertEquals("All browsers", open().target.text.toString())
    }

    @Test
    fun withOneBrowserThereIsNothingToChoose() {
        pair("laptop" to "Work laptop")
        val screen = open()
        assertEquals(View.GONE, screen.picker.visibility)
        screen.field.setText("Buy milk")
        screen.push.performClick()
        settle()
        assertEquals(listOf("Waiting to sync · All browsers"), screen.subtitles())
    }

    @Test
    fun whilePushingCannotWorkThereIsNothingToChoose() {
        pair("laptop" to null, "desktop" to null)
        allowAccess(false)
        assertFalse(open().picker.isShown)
    }

    @Test
    fun rotatingTheScreenKeepsTheChosenBrowserWithTheUnsentText() {
        pair("laptop" to "Work laptop", "desktop" to "Desktop")
        open().choose(2)
        val rotated = opened.last().recreate().get() as PushTextActivity
        settle()
        assertEquals("Work laptop (laptop)", rotated.target.text.toString())
        rotated.field.setText("Buy milk")
        rotated.push.performClick()
        settle()
        assertEquals(listOf("laptop"), runBlocking { platform.pushedTexts().map { it.browserId } })
    }

    @Test
    fun removeTakesTheTextOffTheList() {
        runBlocking { platform.pushText("Buy milk") }
        val screen = open()
        val remove = screen.rows.getChildAt(0).findViewById<Button>(R.id.text_remove)
        assertEquals("Remove Buy milk", remove.contentDescription.toString())
        remove.performClick()
        settle()
        assertEquals(emptyList<String>(), saved())
        assertEquals(0, screen.rows.childCount)
    }

    @Test
    fun aRemovalThatFailedCanBeTriedAgainAndItsErrorGoesOnceItWorks() {
        runBlocking { platform.pushText("Buy milk") }
        val screen = open()
        val key = "phone-relay-notification-checkpoint"
        val real = SoftwareKeyStore.entries.getValue(key)
        val remove = screen.rows.getChildAt(0).findViewById<Button>(R.id.text_remove)
        SoftwareKeyStore.entries[key] = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        remove.performClick()
        settle()
        assertTrue(screen.findViewById<View>(R.id.push_text_error).isShown)
        assertTrue(remove.isEnabled)
        SoftwareKeyStore.entries[key] = real
        remove.performClick()
        settle()
        assertEquals(emptyList<String>(), saved())
        assertFalse(screen.findViewById<View>(R.id.push_text_error).isShown)
    }

    @Test
    fun aHiddenBoxHasItsReasonUnlessTheBrowsersStillNeedTheOwnerOrAreBeingCleared() {
        val off = MirroringReadiness.STOPPED
        assertEquals(off, chatReadiness(off, MirroringReadiness.SYNCED))
        assertEquals(off, chatReadiness(off, MirroringReadiness.FAILED))
        assertEquals(MirroringReadiness.SYNCED, chatReadiness(null, MirroringReadiness.SYNCED))
        val kept =
            listOf(
                MirroringReadiness.CLEANUP_PENDING,
                MirroringReadiness.RESETTING,
                MirroringReadiness.CREDENTIALS_REJECTED,
                MirroringReadiness.UNAPPROVED_RECIPIENT,
            )
        for (readiness in kept) assertEquals(readiness, chatReadiness(off, readiness))
    }

    @Test
    fun textOverTheLimitShowsItsLengthAndCannotBePushed() {
        val screen = open()
        screen.field.setText("😀".repeat(16_001))
        assertFalse(screen.push.isEnabled)
        assertEquals("16,001 characters. The limit is 16,000.", screen.findViewById<TextView>(R.id.push_text_error).text.toString())
        screen.field.setText("😀".repeat(16_000))
        assertTrue(screen.push.isEnabled)
        assertFalse(screen.findViewById<View>(R.id.push_text_error).isShown)
    }

    @Test
    fun sharingPrefillsTheFieldAndPushesNothingByItself() {
        assertEquals("https://example.com", share("https://example.com").field.text.toString())
        assertEquals("A page\nhttps://example.com", share("https://example.com", "A page").field.text.toString())
        // Some apps repeat the title in the text.
        assertEquals("A page https://example.com", share("A page https://example.com", "A page").field.text.toString())
        assertEquals(emptyList<String>(), saved())
    }

    @Test
    fun beforeTheFirstBrowserIsPairedPushAsksForOne() {
        context.getSharedPreferences("notification-mirroring", Context.MODE_PRIVATE).edit().remove("enabled").commit()
        val screen = share("https://example.com")
        assertFalse(screen.push.isShown)
        assertEquals(
            context.getString(R.string.home_mirroring_pair),
            screen.cardHeadline,
        )
    }

    @Test
    fun withMirroringOffTheReasonReplacesPushAndTheTextStays() {
        platform.enabled = false
        val screen = share("https://example.com")
        assertFalse(screen.push.isShown)
        assertEquals(View.VISIBLE, screen.card.visibility)
        assertEquals(
            context.getString(R.string.home_mirroring_off),
            screen.cardHeadline,
        )
        assertEquals("https://example.com", screen.field.text.toString())
    }

    @Test
    fun withoutNotificationAccessTheScreenAsksForItAndKeepsThePushedTexts() {
        runBlocking { platform.pushText("Buy milk") }
        allowAccess(false)
        val screen = open()
        assertFalse(screen.push.isShown)
        assertEquals(
            context.getString(R.string.home_mirroring_access),
            screen.cardHeadline,
        )
        assertEquals(1, screen.rows.childCount)
    }

    @Test
    fun theHomePushesTextItselfWhileMirroringIsOn() {
        saveIdentity(context, enrolled = false)
        // Saving the identity starts a fresh key store.
        SoftwareKeyStore.entries["phone-relay-notification-checkpoint"] =
            KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        pair("laptop" to "Work laptop")

        fun home() =
            Robolectric.buildActivity(MainActivity::class.java).setup().also {
                opened.add(it)
                settle()
            }.get()
        val screen = home()
        val field = screen.findViewById<EditText>(R.id.push_text_field)
        assertTrue(field.isShown)
        field.setText("Buy milk")
        screen.findViewById<Button>(R.id.push_text_action).performClick()
        settle()
        assertEquals(listOf("Buy milk"), saved())
        val rows = screen.findViewById<ViewGroup>(R.id.push_text_rows)
        assertEquals("Buy milk", rows.getChildAt(0).findViewById<TextView>(R.id.text_body).text.toString())
        platform.enabled = false
        assertFalse(home().findViewById<View>(R.id.push_text_field).isShown)
    }

    @Test
    fun theHomeLeavesOutPushTextWhenPushingCannotWorkAndThereAreNoTexts() {
        saveIdentity(context, enrolled = false)
        pair("laptop" to "Work laptop")
        allowAccess(false)
        val screen =
            Robolectric.buildActivity(MainActivity::class.java).setup().also {
                opened.add(it)
                settle()
            }.get()
        assertFalse(screen.findViewById<View>(R.id.push_text_field).isShown)
        assertTrue(screen.findViewById<View>(R.id.chat_problem).isShown)
    }

    @Test
    fun withoutTextsTheStatusAndPairedBrowsersFillTheMiddleAndTheFirstTextOpensTheChat() {
        pair("laptop" to "Work laptop", "desktop" to null)
        val screen = open()

        fun shown(id: Int) = screen.findViewById<View>(id).isShown
        assertTrue(shown(R.id.chat_rest))
        assertFalse(shown(R.id.chat_status))
        assertEquals("2 paired browsers", screen.findViewById<TextView>(R.id.chat_rest_browsers).text.toString())
        screen.field.setText("Buy milk")
        screen.push.performClick()
        settle()
        assertFalse(shown(R.id.chat_rest))
        assertTrue(shown(R.id.chat_status))
        assertEquals(
            screen.findViewById<TextView>(R.id.chat_rest_headline).text.toString(),
            screen.findViewById<TextView>(R.id.chat_status).text.toString(),
        )
    }

    @Test
    fun aRevokedChoiceReturnsToAllBrowsers() {
        pair("laptop" to "Work laptop", "desktop" to "Desktop", "tablet" to "Tablet")
        val screen = open()
        screen.choose(2)
        pair("laptop" to "Work laptop", "desktop" to "Desktop")
        opened.last().pause().stop().start().resume()
        settle()
        assertEquals("All browsers", screen.target.text.toString())
        screen.field.setText("Buy milk")
        screen.push.performClick()
        settle()
        assertEquals(listOf(null), runBlocking { platform.pushedTexts().map { it.browserId } })
    }
}
