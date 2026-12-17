package dev.phonerelay

import android.app.AlertDialog
import android.content.DialogInterface
import android.os.Looper
import android.widget.Button
import androidx.work.Configuration
import androidx.work.WorkManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** One test per class: the connection checker and reset are process-wide and keep the first test's application. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SetUpAgainTest {
    private val context = RuntimeEnvironment.getApplication()

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test
    fun aPhoneTheReceiverNoLongerKnowsIsClearedAfterConfirmingAndStartsTheGuide() {
        WorkManager.initialize(context, Configuration.Builder().build())
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        saveIdentity(context, enrolled = true)
        RegistrationStateStore(context).update { it.copy(expectedOwner = "owner", problem = setUpLostProblem) }
        val excluded = MirroringRuntime.get(context).platform.apply { excludedPackages = setOf("com.example.private") }
        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().visible()
        try {
            idle()
            val home = controller.get()
            home.findViewById<StatusCard>(R.id.home_phone_status).performClick()
            idle()
            val fix = (ShadowDialog.getLatestDialog() as BottomSheetDialog).findViewById<Button>(R.id.status_details_action)!!
            assertEquals("Set up again", fix.text.toString())
            fix.performClick()
            idle()
            // Nothing is deleted before the owner confirms.
            assertTrue(PairingIdentityStore(context).saved)
            (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            waitFor("the reset") { !PairingIdentityStore(context).saved }
            waitFor("the guide") {
                shadowOf(home).nextStartedActivity?.component?.className == SetupActivity::class.java.name
            }
            assertFalse(PhoneRegistration.checker(context).connected)
            assertEquals(setOf("com.example.private"), excluded.excludedPackages)
        } finally {
            controller.stop().destroy()
        }
    }
}
