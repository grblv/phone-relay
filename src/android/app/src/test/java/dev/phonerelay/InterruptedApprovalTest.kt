package dev.phonerelay

import android.os.Looper
import androidx.work.Configuration
import androidx.work.WorkManager
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CountDownLatch

/** One test per class: the mirroring runtime is process-wide and keeps the first test's application. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class InterruptedApprovalTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun leavingTheScreenWhileAnApprovalIsSentStillFinishesItWithTheSameBytes() {
        WorkManager.initialize(context, Configuration.Builder().build())
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        SoftwareKeyStore.install()
        pairBrowsers(context, emptyMap())
        val session = ReceiverConnections.current!!
        val browser = ECKeyGenerator(Curve.P_256).keyID("browser").generate()
        val now = System.currentTimeMillis()
        val code =
            JSONObject().put("protocol", PairingProtocol.VERSION).put("type", "pair-browser").put("owner", "owner")
                .put("origin", "https://$RECEIVER_HOST").put("installation", "phone").put("browserId", "browser")
                .put("requestId", "request").put("publicKey", JSONObject(browser.toPublicJWK().toJSONString()))
                .put("secret", "s".repeat(43)).put("commitment", PairingProtocol.digest("s".repeat(43)))
                .put("confirmationCommitment", PairingProtocol.digest("c".repeat(43))).put("expiresAt", now + 300_000)
        val approvals = Collections.synchronizedList(mutableListOf<String>())
        val answer = CountDownLatch(1)
        var status = "pending"
        ReceiverConnections.current = { path, body ->
            when (path) {
                "/api/mirroring/pairings/request" -> JSONObject(code.toString()).put("status", status).put("serverNow", now)
                "/api/mirroring/approvals" -> {
                    approvals.add(body)
                    answer.await()
                    status = "approved"
                    JSONObject().put("requestId", "request")
                }
                else -> session(path, body)
            }
        }

        fun saved() = PairingIdentityStore(context).read()!!
        val screen = MainScope()
        try {
            screen.launch {
                val setup = AndroidPhonePairing.setup(context, requireConsent = {}, changed = {})
                setup.approve((setup.preview(code.toString()) as ScanOutcome.Ready).preview, "Work laptop")
            }
            waitFor("the approval") { approvals.size == 1 }
            screen.cancel()
        } finally {
            answer.countDown()
        }
        waitFor("the finished approval") {
            // A pass starts after a short delay.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            !saved().has("pending")
        }
        assertEquals("the first answer was lost", 2, approvals.size)
        assertEquals(1, approvals.toSet().size)
        assertEquals("Work laptop", EnrolledInstallation.of(saved())!!.browserName("browser"))
    }
}
