package dev.phonerelay

import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.work.Configuration
import androidx.work.WorkManager
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A phone security reset on the home screen. In its own class, so it runs in its own JVM: the reset singleton
 * would otherwise keep the store of an earlier test's application.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class HomeScreenResetTest {
    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        try {
            WorkManager.getInstance(context)
        } catch (_: IllegalStateException) {
            WorkManager.initialize(context, Configuration.Builder().build())
        }
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
    }

    private fun headline(card: StatusCard) = card.findViewById<TextView>(R.id.status_headline).text.toString()

    private fun tone(card: StatusCard) = ViewCompat.getStateDescription(card).toString()

    @Test
    fun aPhoneResetInProgressOverridesTheMirroringCardAndItsChangesShow() {
        val phone = ECKeyGenerator(Curve.P_256).keyID("phone").generate()
        val identity =
            JSONObject().put("installation", "phone").put("owner", "owner")
                .put("origin", "https://skylab.example.ts.net").put("publicKey", JSONObject(phone.toPublicJWK().toJSONString()))
        val store = PhoneResetStore(context) {}
        store.offer(0, identity) { PairingProtocol.sign(it, phone.toECPrivateKey()) }
        store.begin(forgetConnection = false) {}
        store.finishLocal()
        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().visible()
        try {
            shadowOf(Looper.getMainLooper()).idle()
            val activity = controller.get()
            val mirroring = activity.findViewById<StatusCard>(R.id.home_mirroring_status)
            assertEquals(activity.getString(R.string.home_reset_pending), headline(mirroring))
            assertEquals(activity.getString(R.string.status_tone_waiting), tone(mirroring))
            val relay = activity.findViewById<RelayLine>(R.id.home_relay)
            assertEquals("This phone Waiting, receiver unknown, browsers unknown", relay.contentDescription)
            // A reset in progress brings the phone connection card back in place of its row.
            assertEquals(View.VISIBLE, activity.findViewById<StatusCard>(R.id.home_phone_status).visibility)
            assertFalse(activity.findViewById<View>(R.id.home_phone_row).isShown)
            store.failed()
            AndroidPhoneSecurityReset.get(context).refresh()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(activity.getString(R.string.home_reset_failed), headline(mirroring))
            assertEquals(activity.getString(R.string.status_tone_failed), tone(mirroring))
            assertEquals("This phone Failed, receiver unknown, browsers unknown", relay.contentDescription)
        } finally {
            controller.stop().destroy()
        }
    }
}
