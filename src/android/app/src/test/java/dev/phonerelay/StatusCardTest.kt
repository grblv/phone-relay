package dev.phonerelay

import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class StatusCardTest {
    private fun withActivity(block: (ComponentActivity) -> Unit) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        controller.get().setTheme(R.style.Theme_PhoneRelay)
        controller.setup()
        try {
            block(controller.get())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun eachToneShowsItsOwnIconAndColourAndSpeaksItsName() =
        withActivity { activity ->
            val card = StatusCard(activity)
            val icon = card.findViewById<ImageView>(R.id.status_icon)
            val headline = card.findViewById<TextView>(R.id.status_headline)
            val icons = mutableSetOf<Int>()
            for (tone in StatusTone.entries) {
                card.show(StatusContent("Synced", tone))
                val resource = shadowOf(icon.drawable).createdFromResId
                assertEquals(tone.icon, resource)
                icons.add(resource)
                assertEquals(ContextCompat.getColor(activity, tone.color), icon.imageTintList!!.defaultColor)
                // The headline takes the tone too; fine is the text colour, so only a problem stands out.
                assertEquals(ContextCompat.getColor(activity, tone.color), headline.currentTextColor)
                val label = activity.getString(tone.label)
                assertEquals("$label: Synced", headline.contentDescription)
                assertEquals(label, ViewCompat.getStateDescription(card))
            }
            // Shape, not only colour, tells the tones apart.
            assertEquals(StatusTone.entries.size, icons.size)
        }

    @Test
    fun theCardIsAQuietPanelWithA15spHeadlineAndOneSmallMetaLine() =
        withActivity { activity ->
            val card = StatusCard(activity)
            card.show(StatusContent("Synced · 14:37", StatusTone.OK, subtitle = "2 browsers"))
            val sp = { value: Float -> value * activity.resources.displayMetrics.scaledDensity }
            val dp = { value: Int -> (value * activity.resources.displayMetrics.density).toInt() }
            assertEquals(sp(15f), card.findViewById<TextView>(R.id.status_headline).textSize)
            val meta = card.findViewById<TextView>(R.id.status_meta)
            assertEquals(sp(12f), meta.textSize)
            assertEquals(ContextCompat.getColor(activity, R.color.relay_faint), meta.currentTextColor)
            assertEquals(dp(18), card.findViewById<ImageView>(R.id.status_icon).layoutParams.width)
            assertEquals(ContextCompat.getColor(activity, R.color.relay_surface), card.cardBackgroundColor.defaultColor)
            assertEquals(ContextCompat.getColor(activity, R.color.relay_border), card.strokeColorStateList!!.defaultColor)
            assertEquals(dp(14).toFloat(), card.radius)
        }

    @Test
    fun aLongHeadlineWrapsToASecondLineInsteadOfBeingCutOff() =
        withActivity { activity ->
            val card = StatusCard(activity)
            card.show(StatusContent("Allow notification access", StatusTone.ACTION))
            assertEquals(2, card.findViewById<TextView>(R.id.status_headline).maxLines)
        }

    @Test
    fun theDetailsActionIsAFilledButton() =
        withActivity { activity ->
            val sheet =
                StatusDetailsSheet.show(
                    activity,
                    "Allow notification access",
                    StatusDetails("Reason", StatusAction("Open settings") {}),
                )
            val action = sheet.findViewById<com.google.android.material.button.MaterialButton>(R.id.status_details_action)!!
            // A filled button has a solid background in the primary colour; a text button's is transparent.
            assertEquals(ContextCompat.getColor(activity, R.color.relay_accent), action.backgroundTintList!!.defaultColor)
            val limit = 15 * activity.resources.displayMetrics.scaledDensity
            for (id in listOf(R.id.status_details_title, R.id.status_details_reason, R.id.status_details_action)) {
                assertTrue(sheet.findViewById<TextView>(id)!!.textSize <= limit)
            }
            sheet.dismiss()
        }

    @Test
    fun aChangedHeadlineOrToneIsAnnouncedAndRestartsTheTimeButARepeatDoesNot() =
        withActivity { activity ->
            val card = StatusCard(activity)
            val headline = card.findViewById<TextView>(R.id.status_headline)
            val meta = card.findViewById<TextView>(R.id.status_meta)
            assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, headline.accessibilityLiveRegion)
            var now = 1_795_780_000_000L
            card.clock = { now }
            card.show(StatusContent("Syncing…", StatusTone.WAITING))
            val first = meta.text.toString()
            assertTrue(first, first.startsWith("since "))

            now += 3 * 60 * 60_000L
            card.show(StatusContent("Syncing…", StatusTone.WAITING, subtitle = "2 browsers"))
            // The subtitle and the time share one meta line.
            assertEquals("2 browsers · $first", meta.text.toString())

            card.show(StatusContent("Synced · 14:37", StatusTone.OK))
            assertEquals("Synced · 14:37", headline.text.toString())
            assertNotEquals(first, meta.text.toString())
            val changed = meta.text.toString()
            now += 3 * 60 * 60_000L
            card.show(StatusContent("Synced · 14:37", StatusTone.FAILED))
            assertNotEquals(changed, meta.text.toString())
        }

    @Test
    fun aCardWithDetailsOpensTheReasonAndItsOneActionInASecureSheet() =
        withActivity { activity ->
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            val card = StatusCard(activity)
            activity.setContentView(card)
            card.show(StatusContent("Waiting for unlock", StatusTone.WAITING))
            assertFalse(card.isClickable)
            assertEquals(View.GONE, card.findViewById<View>(R.id.status_details_affordance).visibility)

            var opened = 0
            card.show(
                StatusContent(
                    "Allow notification access",
                    StatusTone.ACTION,
                    details = StatusDetails("Phone Relay needs notification access to mirror.", StatusAction("Open settings") { opened++ }),
                ),
            )
            assertEquals(View.VISIBLE, card.findViewById<View>(R.id.status_details_affordance).visibility)
            val node = AccessibilityNodeInfoCompat.wrap(card.createAccessibilityNodeInfo())
            assertEquals(
                activity.getString(R.string.status_details),
                node.actionList.single { it.id == AccessibilityNodeInfoCompat.ACTION_CLICK }.label,
            )
            assertTrue(card.performClick())
            shadowOf(Looper.getMainLooper()).idle()
            val sheet = ShadowDialog.getLatestDialog() as BottomSheetDialog
            assertTrue(sheet.isShowing)
            assertEquals("Allow notification access", sheet.findViewById<TextView>(R.id.status_details_title)!!.text.toString())
            assertTrue(ViewCompat.isAccessibilityHeading(sheet.findViewById<TextView>(R.id.status_details_title)!!))
            assertEquals(
                "Phone Relay needs notification access to mirror.",
                sheet.findViewById<TextView>(R.id.status_details_reason)!!.text.toString(),
            )
            // A dialog has its own window, so the secure flag must be carried over explicitly.
            assertTrue(sheet.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            val action = sheet.findViewById<Button>(R.id.status_details_action)!!
            assertEquals("Open settings", action.text.toString())
            action.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, opened)
            assertFalse(sheet.isShowing)

            // Details without an action show no button.
            val reasonOnly = StatusDetailsSheet.show(activity, "Synced", StatusDetails("Both browsers are current."))
            assertEquals(View.GONE, reasonOnly.findViewById<Button>(R.id.status_details_action)!!.visibility)
            reasonOnly.dismiss()
        }
}
