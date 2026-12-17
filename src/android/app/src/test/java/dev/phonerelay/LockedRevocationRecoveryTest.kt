package dev.phonerelay

import android.app.KeyguardManager
import android.content.Context
import android.os.UserManager
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import javax.crypto.spec.SecretKeySpec

/**
 * The owner approved a revocation on the unlocked phone and it was saved before reaching the receiver. The
 * restricted background recovery finishes it through the real mirroring platform, encrypted store, signing key
 * lookup and receiver client: while locked when the key signs while locked, otherwise only after unlock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LockedRevocationRecoveryTest {
    private val context = RuntimeEnvironment.getApplication()
    private val phone = ECKeyGenerator(Curve.P_256).keyID("phone").generate()
    private val receiver = Receiver(phone)

    @Before
    fun installKeysAndReceiver() {
        SoftwareKeyStore.install()
        SoftwareKeyStore.entries["phone-relay-pairing-storage"] = SecretKeySpec(ByteArray(32) { 3 }, "AES")
        SoftwareKeyStore.entries["phone-relay-pairing-phone"] = phone.toECPrivateKey()
        ReceiverConnections.current = receiver::answer
    }

    @Test
    fun aLockedPhoneWhoseKeySignsWhileLockedFinishesASavedRevocation() {
        saveRevocation(signsWhileLocked = true)
        phoneState(unlockedSinceBoot = true, locked = true)

        assertFinishes()
    }

    @Test
    fun anOlderKeyLeavesTheSavedRevocationWaitingWhileLockedAndFinishesItOnUnlock() {
        saveRevocation(signsWhileLocked = false)
        phoneState(unlockedSinceBoot = true, locked = true)
        assertWaitsWithoutContactingTheReceiver()

        phoneState(unlockedSinceBoot = true, locked = false)
        assertFinishes()
    }

    @Test
    fun syncOnlyWhileUnlockedLeavesTheSavedRevocationWaitingWhileLockedAndFinishesItOnUnlock() {
        saveRevocation(signsWhileLocked = true)
        AndroidMirroringPlatform(context).syncOnlyWhileUnlocked = true
        phoneState(unlockedSinceBoot = true, locked = true)
        assertWaitsWithoutContactingTheReceiver()

        phoneState(unlockedSinceBoot = true, locked = false)
        assertFinishes()
    }

    @Test
    fun nothingFinishesASavedRevocationBeforeTheFirstUnlockAfterBootButItFinishesLockedAfterIt() {
        saveRevocation(signsWhileLocked = true)
        phoneState(unlockedSinceBoot = false, locked = true)
        assertWaitsWithoutContactingTheReceiver()

        // Unlocked once, then locked again: the key that signs while locked finishes the saved intent.
        phoneState(unlockedSinceBoot = true, locked = true)
        assertFinishes()
    }

    private fun saveRevocation(signsWhileLocked: Boolean) {
        val state =
            JSONObject().put("owner", "owner").put("origin", "https://$RECEIVER_HOST").put("installation", "phone")
                .put("publicKey", JSONObject(phone.toPublicJWK().toJSONString())).put("enrolled", true)
                .put(
                    PairingProtocol.APPROVED_BROWSERS,
                    JSONObject().put("first", receiver.publicKey("first")).put("second", receiver.publicKey("second")),
                )
                .put("revocation", JSONObject().put("browserId", "first"))
        if (signsWhileLocked) state.put(PairingProtocol.SIGNS_WHILE_LOCKED, true)
        PairingIdentityStore(context).save(state)
    }

    private fun phoneState(
        unlockedSinceBoot: Boolean,
        locked: Boolean,
    ) {
        shadowOf(context.getSystemService(Context.USER_SERVICE) as UserManager).setUserUnlocked(unlockedSinceBoot)
        shadowOf(context.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(locked)
    }

    private fun recover() = runBlocking { AndroidMirroringPlatform(context).recoverRecipientChange() }

    private fun assertWaitsWithoutContactingTheReceiver() {
        assertThrows(RecipientRecoveryPendingException::class.java) { recover() }
        assertTrue(receiver.requests.isEmpty())
        assertEquals("first", PairingIdentityStore(context).read()!!.getJSONObject("revocation").getString("browserId"))
    }

    private fun assertFinishes() {
        assertFalse(recover())
        val jws = JWSObject.parse(receiver.revocations.single())
        assertTrue(jws.verify(ECDSAVerifier(phone.toECPublicKey())))
        val command = JSONObject(jws.payload.toString())
        assertEquals("revoke-browser", command.getString("type"))
        assertEquals("first", command.getString("browserId"))
        assertEquals(listOf("second"), receiver.recipients)
        val state = PairingIdentityStore(context).read()!!
        assertFalse(state.has("revocation"))
        assertEquals(listOf("second"), PairingProtocol.approvedBrowsers(state)!!.keys().asSequence().toList())
    }
}

/** The receiver's session and revocation routes for one phone, as the real receiver client reaches them. */
private class Receiver(private val phone: ECKey) {
    var recipients = listOf("first", "second")
    val requests = mutableListOf<String>()
    val revocations = mutableListOf<String>()
    private val keys = mutableMapOf<String, ECKey>()

    fun publicKey(id: String) =
        JSONObject(keys.getOrPut(id) { ECKeyGenerator(Curve.P_256).keyID(id).generate() }.toPublicJWK().toJSONString())

    @Synchronized
    fun answer(
        path: String,
        body: String,
    ): JSONObject {
        requests.add(path)
        return when (path) {
            "/api/mirroring/session" ->
                JSONObject().put("protocol", PairingProtocol.VERSION).put("owner", "owner").put("origin", "https://$RECEIVER_HOST")
                    .put(
                        "phone",
                        JSONObject().put("installation", "phone").put("publicKey", JSONObject(phone.toPublicJWK().toJSONString()))
                            .put("sequence", 2).put("epoch", 2),
                    )
                    .put("recipients", JSONArray(recipients.map { JSONObject().put("browserId", it).put("publicKey", publicKey(it)) }))
            "/api/mirroring/revocations" -> {
                val jws = JSONObject(body).getString("jws")
                revocations.add(jws)
                val target = JSONObject(JWSObject.parse(jws).payload.toString()).getString("browserId")
                recipients = recipients - target
                JSONObject().put("jws", jws).put("browserId", target)
            }
            else -> error("Unexpected receiver route $path")
        }
    }
}
