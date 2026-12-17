package dev.phonerelay

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.core.view.ViewCompat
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

    private fun headline(card: StatusCard) = card.findViewById<TextView>(R.id.status_headline).text.toString()

    private fun tone(card: StatusCard) = ViewCompat.getStateDescription(card).toString()

    @Test
    fun aPhoneNotSetUpOpensToTwoStatusCardsAndSetUpIsTheConnectionFix() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            shadowOf(Looper.getMainLooper()).idle()
            val activity = controller.get()
            val phone = activity.findViewById<StatusCard>(R.id.home_phone_status)
            assertEquals(activity.getString(R.string.home_phone_set_up), headline(phone))
            assertEquals(activity.getString(R.string.status_tone_action), tone(phone))
            assertEquals(View.VISIBLE, phone.visibility)
            assertFalse(activity.findViewById<View>(R.id.home_phone_row).isShown)
            assertEquals(View.VISIBLE, activity.findViewById<StatusCard>(R.id.home_mirroring_status).visibility)
            // The relay row shows the break on this phone; it cannot see a receiver or browsers yet.
            val relay = activity.findViewById<RelayLine>(R.id.home_relay)
            assertEquals(View.VISIBLE, relay.visibility)
            assertEquals("This phone Action needed, receiver unknown, browsers unknown", relay.contentDescription)

            phone.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val sheet = ShadowDialog.getLatestDialog() as BottomSheetDialog
            assertEquals(
                activity.getString(R.string.set_up_prompt),
                sheet.findViewById<TextView>(R.id.status_details_reason)!!.text.toString(),
            )
            assertEquals(
                activity.getString(R.string.home_action_set_up),
                sheet.findViewById<Button>(R.id.status_details_action)!!.text.toString(),
            )
            sheet.dismiss()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun theSectionsHaveSentenceCaseHeadingsAndNoSeparateSettingsLinks() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val texts = mutableListOf<String>()

            fun collect(view: View) {
                if (view is TextView && view.visibility == View.VISIBLE) texts.add(view.text.toString())
                if (view is ViewGroup) for (child in 0 until view.childCount) collect(view.getChildAt(child))
            }
            collect(controller.get().findViewById(R.id.screen))
            assertTrue(texts.toString(), texts.containsAll(listOf("Phone Relay", "Notification mirroring", "Phone connection")))
            assertFalse(texts.toString(), texts.any { it.equals("settings", ignoreCase = true) })
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun theMirroringCardsSettingsActionOpensMirroringSettings() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.findViewById<StatusCard>(R.id.home_mirroring_status).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val sheet = ShadowDialog.getLatestDialog() as BottomSheetDialog
            val action = sheet.findViewById<Button>(R.id.status_details_settings)!!
            assertEquals(activity.getString(R.string.home_action_open_mirroring), action.text.toString())
            action.performClick()
            assertEquals(MirroringActivity::class.java.name, shadowOf(activity).nextStartedActivity.component!!.className)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun aPhoneCardWithAFixStillOffersThePhoneConnectionSettings() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.findViewById<StatusCard>(R.id.home_phone_status).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val sheet = ShadowDialog.getLatestDialog() as BottomSheetDialog
            assertEquals(
                activity.getString(R.string.home_action_set_up),
                sheet.findViewById<Button>(R.id.status_details_action)!!.text.toString(),
            )
            val settings = sheet.findViewById<Button>(R.id.status_details_settings)!!
            assertEquals("Open phone connection settings", settings.text.toString())
            settings.performClick()
            assertEquals(PhoneConnectionActivity::class.java.name, shadowOf(activity).nextStartedActivity.component!!.className)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
