package dev.phonerelay

import android.view.View
import androidx.work.Configuration
import androidx.work.WorkManager
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** One test per class: the reset is process-wide and keeps the first test's application. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SetupResetTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun aDisconnectedPhoneScansAgainOnlyOnceTheReceiverHasConfirmedTheReset() {
        WorkManager.initialize(context, Configuration.Builder().build())
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val phone = ECKeyGenerator(Curve.P_256).keyID("phone").generate()
        val identity =
            JSONObject().put("installation", "phone").put("owner", "owner")
                .put("origin", "https://skylab.example.ts.net").put("publicKey", JSONObject(phone.toPublicJWK().toJSONString()))
        val store = PhoneResetStore(context) {}
        store.offer(0, identity) { PairingProtocol.sign(it, phone.toECPrivateKey()) }
        store.begin(forgetConnection = false) {}
        store.finishLocal()
        val controller = Robolectric.buildActivity(SetupActivity::class.java).setup()
        try {
            val guide = controller.get()
            // The receiver's made-up address can't be reached.
            waitFor("the failed reset") { guide.said(R.id.setup_problem) == context.getString(R.string.mirroring_reset_failed) }
            assertEquals("Step 1 of 5", guide.said(R.id.setup_count))
            assertEquals("Try again", guide.said(R.id.setup_primary))

            store.acknowledge(store.pending()!!.getString("jws"))
            AndroidPhoneSecurityReset.get(context).refresh()
            waitFor("the scan") { guide.said(R.id.setup_primary) == "Scan code" }
            assertEquals(View.GONE, guide.findViewById<View>(R.id.setup_problem).visibility)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
