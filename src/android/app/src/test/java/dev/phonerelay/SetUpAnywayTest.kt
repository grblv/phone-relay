package dev.phonerelay

import android.app.AlertDialog
import android.content.DialogInterface
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.work.Configuration
import androidx.work.WorkManager
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
import java.io.IOException

/** One test per class: the reset is process-wide and keeps the first test's application. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SetUpAnywayTest {
    private val context = RuntimeEnvironment.getApplication()

    private fun texts(view: View): List<String> =
        when (view) {
            is TextView -> if (view.isShown) listOf(view.text.toString()) else emptyList()
            is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
            else -> emptyList()
        }

    private fun connectionScreen(): List<String> {
        val controller = Robolectric.buildActivity(PhoneConnectionActivity::class.java).setup()
        return texts(controller.get().window.decorView).also { controller.pause().stop().destroy() }
    }

    @Test
    fun aPhoneWhoseOldReceiverNeverAnswersIsSetUpAgainAfterConfirmingAndKeepsTryingToReachIt() {
        WorkManager.initialize(context, Configuration.Builder().build())
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        SoftwareKeyStore.install()
        val old = ECKeyGenerator(Curve.P_256).keyID("old").generate()
        val identity =
            JSONObject().put("installation", "old").put("owner", "owner").put("origin", "https://$RECEIVER_HOST")
                .put("publicKey", JSONObject(old.toPublicJWK().toJSONString()))
        val store = PhoneResetStore(context) {}
        store.offer(0, identity) { PairingProtocol.sign(it, old.toECPrivateKey()) }
        store.begin(forgetConnection = false) {}
        store.finishLocal()
        val destruction = store.pending()!!.getString("jws")
        ReceiverConnections.current = { _, _ -> throw IOException("Synthetic dead receiver") }

        val controller = Robolectric.buildActivity(SetupActivity::class.java).setup()
        val guide = controller.get()
        waitFor("the failed reset") { guide.said(R.id.setup_problem) == context.getString(R.string.mirroring_reset_failed) }
        assertEquals("Try again", guide.said(R.id.setup_primary))
        assertEquals("Set up anyway", guide.said(R.id.setup_secondary))
        guide.findViewById<Button>(R.id.setup_secondary).performClick()
        assertEquals("Try again", guide.said(R.id.setup_primary))
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        waitFor("the scan") { guide.said(R.id.setup_primary) == "Scan code" }
        controller.pause().stop().destroy()

        // Set up with a new receiver, which gets its own reset signature.
        saveIdentity(context, enrolled = true)
        val state = PairingIdentityStore(context).read()!!
        PairingIdentityStore(context).prepareReset(state)
        val line = "Your old receiver, https://$RECEIVER_HOST, hasn’t confirmed this phone’s reset. Phone Relay keeps trying."
        assertTrue(line in connectionScreen())

        val reset = AndroidPhoneSecurityReset.get(context)
        assertTrue("still to be confirmed", runBlocking { reset.recover() })
        assertEquals("the new setup isn't blocked", PhoneResetStatus.NONE, reset.status.value)
        ReceiverConnections.current = { path, body ->
            assertEquals("/api/mirroring/reset", path)
            assertEquals(destruction, JSONObject(body).getString("jws"))
            JSONObject().put("installation", "old").put("reset", true)
        }
        assertFalse(runBlocking { reset.recover() })
        assertFalse(line in connectionScreen())
        assertTrue("the new installation keeps its own", store.hasAuthority)
        assertEquals(state.toString(), PairingIdentityStore(context).read().toString())
    }
}
