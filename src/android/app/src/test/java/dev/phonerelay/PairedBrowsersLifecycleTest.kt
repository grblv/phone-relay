package dev.phonerelay

import android.view.View
import android.widget.TextView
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

/** Real AndroidX Activity lifecycle and rendered status, without an enrollment or network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PairedBrowsersLifecycleTest {
    class ObservedActivity : PairedBrowsersActivity() {
        var statusDuringResume = ""

        override fun onResume() {
            super.onResume()
            statusDuringResume = findViewById<StatusCard>(R.id.browsers_status).findViewById<TextView>(R.id.status_headline).text.toString()
        }
    }

    private fun setUpApp() {
        val context = RuntimeEnvironment.getApplication()
        try {
            WorkManager.getInstance(context)
        } catch (_: IllegalStateException) {
            WorkManager.initialize(context, Configuration.Builder().build())
        }
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
    }

    @Test
    fun openingManagementWaitsForResumedBeforeCheckingAuthorization() {
        setUpApp()
        val controller = Robolectric.buildActivity(ObservedActivity::class.java).create().start().resume().visible()
        try {
            val activity = controller.get()
            assertEquals(activity.getString(R.string.browsers_status_loading), activity.statusDuringResume)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            // This phone is not set up: once resumed, an honest failure is expected rather than network work.
            assertEquals(
                activity.getString(R.string.browsers_status_failed),
                activity.findViewById<StatusCard>(R.id.browsers_status).findViewById<TextView>(R.id.status_headline).text.toString(),
            )
            controller.pause()
            assertEquals(
                activity.getString(R.string.browsers_status_loading),
                activity.findViewById<StatusCard>(R.id.browsers_status).findViewById<TextView>(R.id.status_headline).text.toString(),
            )
            controller.resume().visible()
            shadowOf(android.os.Looper.getMainLooper()).idle()
            // An equal StateFlow result must still restore the UI cleared during pause.
            assertEquals(
                activity.getString(R.string.browsers_status_failed),
                activity.findViewById<StatusCard>(R.id.browsers_status).findViewById<TextView>(R.id.status_headline).text.toString(),
            )
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun theBrowserPanelShowsOnlyWhileThereAreBrowsersToList() {
        setUpApp()
        val controller = Robolectric.buildActivity(PairedBrowsersActivity::class.java).setup()
        try {
            val activity = controller.get()
            shadowOf(android.os.Looper.getMainLooper()).idle()
            val rows = activity.findViewById<View>(R.id.browsers_rows)
            // An empty panel would show as a bare outline.
            assertEquals(View.GONE, rows.visibility)
            activity.show(BrowserManagementStatus(BrowserManagementReadiness.READY, listOf("chromium-4f2a")))
            assertEquals(View.VISIBLE, rows.visibility)
            activity.show(BrowserManagementStatus(BrowserManagementReadiness.READY, emptyList()))
            assertEquals(View.GONE, rows.visibility)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun tappingAnApprovedBrowserOffersToRenameItAndOnlyAcceptsAPlainName() {
        setUpApp()
        val controller = Robolectric.buildActivity(PairedBrowsersActivity::class.java).setup()
        try {
            val activity = controller.get()
            shadowOf(android.os.Looper.getMainLooper()).idle()
            activity.show(
                BrowserManagementStatus(
                    BrowserManagementReadiness.READY,
                    listOf("3f7c2a1b-5d6e", "intruder"),
                    unapprovedBrowserIds = listOf("intruder"),
                    details = mapOf("3f7c2a1b-5d6e" to BrowserDetails("Laptop Chromium")),
                ),
            )
            val rows = activity.findViewById<android.view.ViewGroup>(R.id.browsers_rows)
            assertEquals("Laptop Chromium", rows.getChildAt(0).findViewById<TextView>(R.id.setting_title).text.toString())
            assertEquals("Rename Laptop Chromium (3f7c2a1b)", rows.getChildAt(0).contentDescription)
            assertEquals(false, rows.getChildAt(1).isClickable)

            rows.getChildAt(0).performClick()
            val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            val field = findEditText(dialog.window!!.decorView)!!
            val ok = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
            assertEquals("Laptop Chromium", field.text.toString())
            assertEquals(true, ok.isEnabled)
            field.setText("   ")
            assertEquals(false, ok.isEnabled)
            field.setText("Work Chromium")
            assertEquals(true, ok.isEnabled)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun findEditText(view: View): android.widget.EditText? =
        view as? android.widget.EditText
            ?: (view as? android.view.ViewGroup)?.let { group ->
                (0 until group.childCount).firstNotNullOfOrNull { findEditText(group.getChildAt(it)) }
            }
}
