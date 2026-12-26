package dev.phonerelay

import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.Button
import androidx.work.Configuration
import androidx.work.WorkManager
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import javax.crypto.spec.SecretKeySpec

/** One test per class: the connection checker and reset are process-wide and keep the first test's application. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class UnconfirmedEnrollmentScreenTest {
    private val context = RuntimeEnvironment.getApplication()

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test
    fun aFirstEnrollmentTheReceiverNeverConfirmedCanBeDisconnected() {
        WorkManager.initialize(context, Configuration.Builder().build())
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        SoftwareKeyStore.install()
        SoftwareKeyStore.entries["phone-relay-pairing-storage"] = SecretKeySpec(ByteArray(32) { 3 }, "AES")
        // Saved before sending; the receiver then refused it for good, so it never became enrolled.
        val phone = ECKeyGenerator(Curve.P_256).keyID("phone").generate()
        SoftwareKeyStore.entries["phone-relay-pairing-phone"] = phone.toECPrivateKey()
        PairingIdentityStore(context).save(
            JSONObject().put("installation", "phone").put("owner", "owner").put("origin", "https://skylab.example.ts.net")
                .put("publicKey", JSONObject(phone.toPublicJWK().toJSONString())).put("enrolled", false)
                .put("enrollmentHash", "hash"),
        )
        val controller = Robolectric.buildActivity(PhoneConnectionActivity::class.java, Intent()).setup()
        try {
            idle()
            val disconnect = controller.get().findViewById<Button>(R.id.disconnect)
            assertEquals(View.VISIBLE, disconnect.visibility)

            disconnect.performClick()
            ShadowDialog.getLatestDialog().findViewById<Button>(R.id.confirm_yes).performClick()
            for (attempt in 1..500) {
                if (disconnect.visibility == View.GONE) break
                Thread.sleep(10)
                idle()
            }
            assertEquals(View.GONE, disconnect.visibility)
            // With the saved state gone, a new scan can enroll again.
            assertFalse(File(context.noBackupFilesDir, "pairing-state").exists())
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
