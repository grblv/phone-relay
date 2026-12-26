package dev.phonerelay

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.work.Configuration
import androidx.work.WorkManager
import com.google.android.material.button.MaterialButton
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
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
class PhoneConnectionScreenTest {
    private val context = RuntimeEnvironment.getApplication()

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun state(activity: PhoneConnectionActivity) = activity.findViewById<TextView>(R.id.phone_connection_state).text.toString()

    @Test
    fun disconnectThisPhoneIsOfferedOnceSetUpAndAsksBeforeTheSecurityReset() {
        WorkManager.initialize(context, Configuration.Builder().build())
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val fresh = Robolectric.buildActivity(PhoneConnectionActivity::class.java, Intent()).setup()
        try {
            idle()
            assertEquals(View.GONE, fresh.get().findViewById<Button>(R.id.disconnect).visibility)
            assertEquals(context.getString(R.string.phone_connection_not_set_up), state(fresh.get()))
        } finally {
            fresh.pause().stop().destroy()
        }

        // A set-up phone: enrollment saved its destruction authority, and its connection check knows the owner.
        val phone = ECKeyGenerator(Curve.P_256).keyID("phone").generate()
        val identity =
            JSONObject().put("installation", "phone").put("owner", "owner")
                .put("origin", "https://skylab.example.ts.net").put("publicKey", JSONObject(phone.toPublicJWK().toJSONString()))
        val resets = PhoneResetStore(context) {}
        resets.offer(0, identity) { PairingProtocol.sign(it, phone.toECPrivateKey()) }
        RegistrationStateStore(context).update { it.copy(expectedOwner = "owner") }
        val mirroring = context.getSharedPreferences("notification-mirroring", Context.MODE_PRIVATE)
        mirroring.edit().putBoolean("enabled", true).commit()
        val controller = Robolectric.buildActivity(PhoneConnectionActivity::class.java, Intent()).setup()
        try {
            idle()
            val activity = controller.get()
            val disconnect = activity.findViewById<MaterialButton>(R.id.disconnect)
            assertEquals(View.VISIBLE, disconnect.visibility)
            assertNull(disconnect.icon)
            assertEquals(activity.getString(R.string.disconnect_phone), disconnect.text.toString())
            assertEquals(activity.getString(R.string.phone_connection_set_up), state(activity))

            // A double tap asks once, and leaving the screen takes the question away.
            repeat(2) { disconnect.performClick() }
            assertEquals(1, ShadowDialog.getShownDialogs().count { it.isShowing })
            controller.pause()
            assertEquals(0, ShadowDialog.getShownDialogs().count { it.isShowing })
            controller.resume()

            // Nothing is deleted before the owner confirms, and Cancel leaves the phone set up.
            for (answer in listOf(R.id.confirm_cancel, R.id.confirm_yes)) {
                disconnect.performClick()
                idle()
                assertNull(disconnect.icon)
                assertEquals(0L, resets.generation)
                assertTrue(mirroring.contains("enabled"))
                ShadowDialog.getLatestDialog().findViewById<Button>(answer).performClick()
            }
            assertEquals(R.drawable.ic_loading, shadowOf(disconnect.icon).createdFromResId)
            for (attempt in 1..500) {
                if (disconnect.visibility == View.GONE) break
                Thread.sleep(10)
                idle()
            }
            assertEquals(View.GONE, disconnect.visibility)
            assertEquals(activity.getString(R.string.phone_connection_not_set_up), state(activity))
            assertEquals(1L, resets.generation)
            assertNotEquals(PhoneResetStatus.NONE, AndroidPhoneSecurityReset.get(context).status.value)
            // The remote destruction is still to be sent, by the saved authority alone.
            assertTrue(resets.hasAuthority)
            assertFalse(mirroring.contains("enabled"))
            assertNull(RegistrationStateStore(context).read().expectedOwner)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
