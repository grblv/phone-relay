package dev.phonerelay

import android.Manifest
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/** Camera/lifecycle boundary only; no claim about a real camera, enrollment, or Keystore. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PairingLifecycleTest {
    private fun withScreen(block: (PairingActivity, ActivityController<PairingActivity>) -> Unit) {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val controller = Robolectric.buildActivity(PairingActivity::class.java).create().start().resume().visible()
        try {
            block(controller.get(), controller)
        } finally {
            controller.stop().destroy()
        }
    }

    private fun PairingActivity.headline() =
        findViewById<StatusCard>(R.id.pairing_status).findViewById<TextView>(R.id.status_headline).text.toString()

    private fun PairingActivity.scan() {
        findViewById<Button>(R.id.pairing_scan).performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun scanningWithoutAUsableReceiverAddressAsksForItAndKeepsTheCameraClosed() =
        withScreen { activity, controller ->
            assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            for (address in listOf("", "not an address", "http://relay.example.ts.net", "https://relay.example.com")) {
                activity.show(pairingPresentation(SetupStatus(SetupPhase.EMPTY)))
                activity.findViewById<EditText>(R.id.pairing_origin).setText(address)
                activity.scan()
                assertEquals(address, "Check the receiver address", activity.headline())
                assertEquals(View.GONE, activity.findViewById<View>(R.id.pairing_camera).visibility)
            }
            controller.pause()
            assertEquals(View.GONE, activity.findViewById<View>(R.id.pairing_camera).visibility)
        }

    @Test
    fun openingTheCameraReplacesAnEarlierProblemWithThePhonesSetupStatus() =
        withScreen { activity, _ ->
            shadowOf(activity.application).grantPermissions(Manifest.permission.CAMERA)
            activity.findViewById<EditText>(R.id.pairing_origin).setText("https://relay.example.ts.net")
            for ((phase, headline) in mapOf(SetupPhase.EMPTY to "Not set up", SetupPhase.ENROLLED to "Set up · pair a browser")) {
                activity.show(pairingPresentation(SetupStatus(phase)).with(PairingProblem.CAMERA_DENIED))
                activity.scan()
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.pairing_camera).visibility)
                assertEquals(headline, activity.headline())
            }
        }

    @Test
    fun scanningClosesTheKeyboardThatWouldCoverTheCamera() =
        withScreen { activity, _ ->
            shadowOf(activity.application).grantPermissions(Manifest.permission.CAMERA)
            val address = activity.findViewById<EditText>(R.id.pairing_origin)
            val keyboard = activity.getSystemService(InputMethodManager::class.java)
            address.setText("https://relay.example.ts.net")
            address.requestFocus()
            keyboard.showSoftInput(address, 0)
            assertTrue(shadowOf(keyboard).isSoftInputVisible)
            activity.scan()
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.pairing_camera).visibility)
            assertFalse(shadowOf(keyboard).isSoftInputVisible)
        }

    @Test
    fun checkingAndDiscardingAreOfferedOnlyWhenThePhoneHoldsSomethingToActOn() =
        withScreen { activity, _ ->
            fun shown(id: Int) = activity.findViewById<View>(id).visibility == View.VISIBLE
            // Setup on the phone, whether it can be checked, whether an approval can be discarded.
            val expected =
                listOf(
                    Triple(null, false, false),
                    Triple(SetupStatus(SetupPhase.EMPTY), false, false),
                    Triple(SetupStatus(SetupPhase.PENDING, enrolling = true), true, false),
                    Triple(SetupStatus(SetupPhase.PENDING), true, true),
                    Triple(SetupStatus(SetupPhase.ENROLLED), true, false),
                    Triple(SetupStatus(SetupPhase.AWAIT_BROWSER), true, false),
                    Triple(SetupStatus(SetupPhase.PAIRED), true, false),
                    Triple(SetupStatus(SetupPhase.FAILED), true, false),
                )
            for ((status, check, discard) in expected) {
                val presentation = pairingPresentation(status)
                for (shown in listOf(presentation) + PairingProblem.entries.map { presentation.with(it) }) {
                    activity.show(shown)
                    assertEquals("check $status", check, shown(R.id.pairing_retry))
                    assertEquals("discard $status", discard, shown(R.id.pairing_discard))
                }
            }
        }

    @Test
    fun returningToTheScreenFinishesAReadThatLeavingItInterrupted() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val controller = Robolectric.buildActivity(PairingActivity::class.java).create().start().resume().pause().resume()
        try {
            val checking = context.getString(R.string.pairing_status_checking)
            val deadline = System.nanoTime() + 5_000_000_000
            while (controller.get().headline() == checking && System.nanoTime() < deadline) {
                Thread.sleep(10)
                shadowOf(Looper.getMainLooper()).idle()
            }
            assertNotEquals(checking, controller.get().headline())
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
