package dev.phonerelay

import android.util.AtomicFile
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.spec.SecretKeySpec

/** Module retry over real encrypted AtomicFile storage, with software signing keys. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EncryptedPhonePairingTest {
    @Test
    fun enrollmentAndApprovalRetryFromNewEncryptedStoreInstancesWithoutResigning() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val file = File(context.noBackupFilesDir, "pairing-interface-test")
            val key = SecretKeySpec(ByteArray(16) { 9 }, "AES")

            fun store() = PairingIdentityStore(context, AtomicFile(file)) { key }
            val platform =
                object : PhonePairingTest.Platform() {
                    override suspend fun read() = store().read()

                    override suspend fun save(state: JSONObject) {
                        store().save(state)
                        // Simulated receiver observes the persisted state, not the live object.
                        this.state = store().read()
                    }
                }
            for (approval in listOf(false, true)) {
                val setup = PhonePairing(platform).setup
                val code = if (approval) platform.approval() else platform.enrollment()
                val preview = (setup.preview(code, platform.origin) as ScanOutcome.Ready).preview
                platform.loseAcknowledgement = true
                assertEquals(SetupPhase.FAILED, setup.approve(preview, platform.origin).phase)
                val sent = platform.sent.last()
                assertFalse(file.readText().contains(sent))
                assertFalse(file.readText().contains("t".repeat(43)))
                platform.now += 700_000
                platform.loseAcknowledgement = false
                val recreated = PhonePairing(platform).setup
                assertEquals(SetupPhase.PENDING, recreated.saved().phase)
                assertEquals(if (approval) SetupPhase.AWAIT_BROWSER else SetupPhase.ENROLLED, recreated.retry().phase)
                assertEquals(sent, platform.sent.last())
            }
        }
}
