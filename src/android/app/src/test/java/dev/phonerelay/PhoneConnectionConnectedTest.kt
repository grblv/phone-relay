package dev.phonerelay

import android.content.Intent
import android.os.Looper
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetDialog
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** In its own class, so it runs in its own JVM: the connection checker keeps the first test's application. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PhoneConnectionConnectedTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun aConnectedPhoneSaysConnectedOnThePhoneConnectionScreen() {
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        RegistrationStateStore(context).update { it.copy(expectedOwner = "owner", receipt = RegistrationReceipt("owner")) }
        val controller = Robolectric.buildActivity(PhoneConnectionActivity::class.java, Intent()).setup()
        try {
            shadowOf(Looper.getMainLooper()).idle()
            val card = controller.get().findViewById<StatusCard>(R.id.phone_connection_status)
            assertEquals("Connected", card.findViewById<TextView>(R.id.status_headline).text.toString())
            card.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val sheet = ShadowDialog.getLatestDialog() as BottomSheetDialog
            assertEquals("Phone set up", sheet.findViewById<TextView>(R.id.status_details_reason)!!.text.toString())
            sheet.dismiss()
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
