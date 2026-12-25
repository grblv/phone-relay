package dev.phonerelay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.work.Configuration
import androidx.work.WorkManager
import com.google.android.material.bottomsheet.BottomSheetDialog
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class HomeScreenTest {
    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        try {
            WorkManager.getInstance(context)
        } catch (_: IllegalStateException) {
            WorkManager.initialize(context, Configuration.Builder().build())
        }
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        saveIdentity(context, enrolled = false)
    }

    /** The texts are read on real background threads; each settles before the main looper shows its result. */
    private fun home(block: (MainActivity) -> Unit) {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            repeat(20) {
                Thread.sleep(10)
                shadowOf(Looper.getMainLooper()).idle()
            }
            block(controller.get())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun MainActivity.text(id: Int) = findViewById<TextView>(id).text.toString()

    private fun MainActivity.shown(id: Int) = findViewById<View>(id).isShown

    @Test
    fun aPhoneNotSetUpShowsOneCardWithTheReasonTheFixAndThePhoneConnectionSettings() =
        home { activity ->
            assertTrue(activity.shown(R.id.chat_problem))
            assertEquals(activity.getString(R.string.home_phone_set_up), activity.text(R.id.chat_problem_headline))
            assertEquals(activity.getString(R.string.set_up_prompt), activity.text(R.id.chat_problem_reason))
            assertEquals(activity.getString(R.string.home_action_set_up), activity.text(R.id.chat_problem_action))
            assertFalse(activity.shown(R.id.chat_rest))
            assertFalse(activity.shown(R.id.chat_box))
            val settings = activity.findViewById<Button>(R.id.chat_problem_settings)
            assertEquals("Open phone connection settings", settings.text.toString())
            settings.performClick()
            assertEquals(PhoneConnectionActivity::class.java.name, shadowOf(activity).nextStartedActivity.component!!.className)
        }

    @Test
    fun theHeaderIconOpensTheSettings() =
        home { activity ->
            val settings = activity.findViewById<View>(R.id.home_mirroring_settings)
            assertTrue(settings.isShown)
            assertEquals("Settings", settings.contentDescription.toString())
            settings.performClick()
            assertEquals(MirroringActivity::class.java.name, shadowOf(activity).nextStartedActivity.component!!.className)
        }

    @Test
    @Config(qualifiers = "xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun thePushArrowAndTheSettingsIconSitInTheMiddleOfTheirButtons() =
        home { activity ->
            activity.findViewById<View>(R.id.chat_box).isVisible = true
            val icons = mapOf(R.id.push_text_action to R.color.relay_on_accent, R.id.home_mirroring_settings to R.color.relay_muted)
            for ((id, colour) in icons) {
                val button = activity.findViewById<Button>(id).apply { isEnabled = true }
                shadowOf(Looper.getMainLooper()).idle()
                val drawn = Bitmap.createBitmap(button.width, button.height, Bitmap.Config.ARGB_8888)
                button.draw(Canvas(drawn))
                val icon = Rect()
                for (x in 0 until drawn.width) {
                    for (y in 0 until drawn.height) {
                        if (drawn.getPixel(x, y) == activity.getColor(colour)) icon.union(Rect(x, y, x + 1, y + 1))
                    }
                }
                val margins = "${activity.resources.getResourceEntryName(id)}: $icon in ${button.width} x ${button.height}"
                assertFalse(margins, icon.isEmpty)
                assertEquals(margins, icon.left.toFloat(), (button.width - icon.right).toFloat(), 2f)
                assertEquals(margins, icon.top.toFloat(), (button.height - icon.bottom).toFloat(), 2f)
            }
        }

    @Test
    fun everyMirroringStatusShowsAsACardOrAsAStatusThatOpensItsReason() =
        home { activity ->
            for (readiness in MirroringReadiness.entries) {
                val status = mirroringHomeStatus(MirroringStatus(readiness), PhoneResetStatus.NONE)
                activity.chat.showStatus(status, null)
                val problem = status.tone in setOf(StatusTone.ACTION, StatusTone.FAILED, StatusTone.OFF)
                assertEquals("$readiness card", problem, activity.shown(R.id.chat_problem))
                assertEquals("$readiness middle", !problem, activity.shown(R.id.chat_rest))
                if (problem) {
                    assertEquals(status.headline(activity), activity.text(R.id.chat_problem_headline))
                    val reason = activity.text(R.id.chat_problem_reason)
                    assertTrue("$readiness: $reason", status.reason(activity).endsWith(reason))
                    assertFalse("$readiness: $reason", reason.startsWith(status.headline(activity) + "."))
                    assertEquals("$readiness fix", status.action != null, activity.shown(R.id.chat_problem_action))
                    status.action?.let { assertEquals(activity.getString(it.label), activity.text(R.id.chat_problem_action)) }
                } else {
                    assertEquals(status.headline(activity), activity.text(R.id.chat_rest_headline))
                    activity.findViewById<View>(R.id.chat_rest).performClick()
                    val sheet = ShadowDialog.getLatestDialog() as BottomSheetDialog
                    assertEquals(status.reason(activity), sheet.findViewById<TextView>(R.id.status_details_reason)!!.text.toString())
                    sheet.dismiss()
                }
            }
        }

    @Test
    fun theStatusIconsMoveDuringASyncAndNotDuringAWait() =
        home { activity ->
            fun icons(readiness: MirroringReadiness): Set<Int> {
                activity.chat.showStatus(mirroringHomeStatus(MirroringStatus(readiness), PhoneResetStatus.NONE), null)
                val middle = activity.findViewById<ImageView>(R.id.chat_rest_icon).drawable
                val line = activity.findViewById<TextView>(R.id.chat_status).compoundDrawablesRelative[0]
                return setOf(middle, line).map { shadowOf(it).createdFromResId }.toSet()
            }
            assertEquals(setOf(R.drawable.ic_loading), icons(MirroringReadiness.AWAITING_SYNC))
            assertEquals(setOf(R.drawable.ic_tone_waiting), icons(MirroringReadiness.UNLOCK_REQUIRED))
        }

    @Test
    fun aScreenReaderHearsThatTheStatusOpensItsDetails() =
        home { activity ->
            activity.chat.showStatus(mirroringHomeStatus(MirroringStatus(MirroringReadiness.SYNCED), PhoneResetStatus.NONE), null)
            val actions = activity.findViewById<View>(R.id.chat_rest).createAccessibilityNodeInfo().actionList
            assertTrue(actions.any { it.label == activity.getString(R.string.status_details) })
        }

    @Test
    fun aFailureShowsWhereTheRelayBreaks() =
        home { activity ->
            val failed = mirroringHomeStatus(MirroringStatus(MirroringReadiness.FAILED), PhoneResetStatus.NONE)
            val hops = relayHops(ConnectionStatus.Registered, null, MirroringReadiness.FAILED, PhoneResetStatus.NONE)
            activity.chat.showStatus(failed, hops)
            assertTrue(activity.shown(R.id.home_relay))
            activity.chat.showStatus(mirroringHomeStatus(MirroringStatus(MirroringReadiness.STOPPED), PhoneResetStatus.NONE), hops)
            assertFalse(activity.shown(R.id.home_relay))
        }
}
