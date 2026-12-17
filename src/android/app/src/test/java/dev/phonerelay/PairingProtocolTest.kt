package dev.phonerelay

import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.crypto.ECDHDecrypter
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PairingProtocolTest {
    private val now = 1_800_000_000_000L
    private val origin = "https://receiver.example.ts.net"
    private val browser = ECKeyGenerator(Curve.P_256).keyID("test-browser").generate()
    private val phone = ECKeyGenerator(Curve.P_256).keyID("test-phone").generate()
    private val secret = "a".repeat(43)

    private fun code(): JSONObject =
        JSONObject().put("protocol", PairingProtocol.VERSION).put("type", "pair-browser")
            .put("origin", origin).put("owner", "test-owner").put("installation", "test-phone")
            .put("browserId", "test-browser").put("requestId", "test-request")
            .put("publicKey", JSONObject(browser.toPublicJWK().toJSONString()))
            .put("secret", secret).put("commitment", PairingProtocol.digest(secret))
            .put("confirmationCommitment", PairingProtocol.digest("b".repeat(43))).put("expiresAt", now + 300_000)

    private fun scan(value: JSONObject) = PairingProtocol.scan(value.toString(), origin, "test-owner", now)

    @Test
    fun validatesTailnetOriginWithoutUserInfoPortPathOrQuery() {
        assertEquals(origin, PairingProtocol.origin(origin))
        listOf(
            "http://receiver.example.ts.net",
            "$origin/",
            "$origin?token=x",
            "$origin:443",
            "https://user@receiver.example.ts.net",
            "https://evil.test",
        )
            .forEach { assertThrows(Exception::class.java) { PairingProtocol.origin(it) } }
    }

    @Test
    fun rejectsWrongContextOrSecretAndPrivateOrSubstitutedKeys() {
        assertEquals("test-request", scan(code()).getString("requestId"))
        listOf("owner" to "other", "origin" to "https://other.example.ts.net", "protocol" to "other", "secret" to "b".repeat(43))
            .forEach { (field, value) -> assertThrows(Exception::class.java) { scan(code().put(field, value)) } }
        assertThrows(Exception::class.java) { scan(code().put("publicKey", JSONObject(browser.toJSONString()))) }
        assertThrows(Exception::class.java) { scan(code().put("publicKey", JSONObject(phone.toPublicJWK().toJSONString()))) }
    }

    @Test
    fun enforcesExpiryBoundaryAndMaximumLifetime() {
        listOf(now - 1, now, now + 300_001).forEach { expires ->
            assertThrows(Exception::class.java) { scan(code().put("expiresAt", expires)) }
        }
        scan(code().put("expiresAt", now + 1))
    }

    @Test
    fun validatesEnrollmentWithoutContactingAnOrigin() {
        val enrollment =
            JSONObject().put("protocol", PairingProtocol.VERSION).put("type", "enroll-phone")
                .put("origin", origin).put("owner", "test-owner").put("token", secret).put("expiresAt", now + 600_000)
        scan(enrollment)
        assertThrows(Exception::class.java) { scan(enrollment.put("expiresAt", now + 600_001)) }
        assertThrows(Exception::class.java) { scan(enrollment.put("expiresAt", now + 1).put("token", "short")) }
    }

    @Test
    fun aPhoneWithoutAnIdentityTakesAWellFormedOwnerFromTheCode() {
        val enrollment =
            JSONObject().put("protocol", PairingProtocol.VERSION).put("type", "enroll-phone")
                .put("origin", origin).put("owner", "Firebase_UID-28charactersAbc").put("token", secret).put("expiresAt", now + 600_000)
        assertEquals("Firebase_UID-28charactersAbc", PairingProtocol.scan(enrollment.toString(), origin, null, now).getString("owner"))
        listOf("", "two words", "owner/../other", "o".repeat(129)).forEach { owner ->
            assertThrows(owner, Exception::class.java) {
                PairingProtocol.scan(JSONObject(enrollment.toString()).put("owner", owner).toString(), origin, null, now)
            }
        }
        assertThrows(Exception::class.java) {
            PairingProtocol.scan(JSONObject(enrollment.toString()).put("owner", 7).toString(), origin, null, now)
        }
    }

    @Test
    fun comparesEveryLiveRequestFieldAndRequiresPending() {
        val scanned = code()
        val live = JSONObject(scanned.toString()).put("status", "pending").put("serverNow", now)
        PairingProtocol.matchRequest(scanned, live, "test-phone")
        listOf("owner", "origin", "installation", "requestId", "browserId", "commitment", "confirmationCommitment", "protocol")
            .forEach { field ->
                assertThrows(Exception::class.java) {
                    PairingProtocol.matchRequest(scanned, JSONObject(live.toString()).put(field, "substitution"), "test-phone")
                }
            }
        assertThrows(Exception::class.java) { PairingProtocol.matchRequest(scanned, live.put("status", "paired"), "test-phone") }
        assertThrows(Exception::class.java) {
            PairingProtocol.matchRequest(scanned, live.put("status", "pending").put("serverNow", now + 300_000), "test-phone")
        }
    }

    @Test
    fun signsEnrollmentAndEncryptsSingleRecipientApprovalWithNimbus() {
        val scanned = code()
        // A non-ASCII name checks that the proof's UTF-8 survives into the browser.
        val name = "Zoë's Firefox · Küche"
        val command = PairingProtocol.approval(scanned, JSONObject(phone.toPublicJWK().toJSONString()), 1, 1, name)
        assertFalse(command.has("secret"))
        // The name travels only inside the proof. "Firefox" catches it plain or JSON-escaped; base64url ciphertext of
        // this size matches seven fixed letters about once in 10^10 runs, where "Zo" matched about one run in five.
        assertFalse(command.toString().contains("Firefox"))
        val signed = PairingProtocol.sign(command, phone.toECPrivateKey())
        val jws = JWSObject.parse(signed)
        assertTrue(jws.verify(ECDSAVerifier(phone.toECPublicKey())))
        assertEquals(PairingProtocol.VERSION, jws.header.type.toString())
        val jwe = JSONObject(command.getString("proof"))
        assertEquals(1, jwe.getJSONArray("recipients").length())
        val compact =
            listOf(
                jwe.getString("protected"),
                jwe.getJSONArray("recipients").getJSONObject(0).getString("encrypted_key"),
                jwe.getString("iv"),
                jwe.getString("ciphertext"),
                jwe.getString("tag"),
            ).joinToString(".")
        val encrypted = JWEObject.parse(compact)
        encrypted.decrypt(ECDHDecrypter(browser.toECPrivateKey()))
        val proof = JSONObject(encrypted.payload.toString())
        assertEquals(secret, proof.getString("secret"))
        assertEquals("test-phone", proof.getString("installation"))
        assertEquals(name, proof.getString("name"))
        assertFalse(proof.getJSONObject("phoneKey").has("d"))
        assertThrows(Exception::class.java) { JWEObject.parse(compact).decrypt(ECDHDecrypter(phone.toECPrivateKey())) }
        // Optional cross-runtime evidence: software TEST keys only, no device/enrollment material.
        System.getenv("PAIRING_INTEROP_FILE")?.let { path ->
            File(path).writeText(
                JSONObject().put("code", scanned).put("approvalJws", signed).put("name", name)
                    .put("browserPrivateKey", JSONObject(browser.toJSONString())).toString(),
            )
        }
    }

    @Test
    fun publicationRecipientsMustBeExactlyPhoneApprovedKeys() {
        val approved = JSONObject().put("test-browser", JSONObject(browser.toPublicJWK().toJSONString()))
        val state = JSONObject().put(PairingProtocol.APPROVED_BROWSERS, approved)

        fun session(vararg entries: Pair<String, com.nimbusds.jose.jwk.ECKey>) = recipientSession(*entries)
        assertEquals(1, PairingProtocol.approvedRecipients(state, session("test-browser" to browser)).length())
        assertEquals(0, PairingProtocol.approvedRecipients(state, session()).length())
        val other = ECKeyGenerator(Curve.P_256).keyID("test-browser").generate()
        val renamed = ECKeyGenerator(Curve.P_256).keyID("intruder").generate()
        for (listed in listOf(
            session("test-browser" to other),
            session("test-browser" to browser, "intruder" to renamed),
            session("intruder" to browser),
        )) {
            assertThrows(UnapprovedRecipientException::class.java) { PairingProtocol.approvedRecipients(state, listed) }
        }
        assertEquals(listOf("test-browser"), PairingProtocol.unapprovedRecipients(state, session("test-browser" to other)))
        assertThrows(IllegalArgumentException::class.java) {
            PairingProtocol.approvedRecipients(state, session("test-browser" to browser, "test-browser" to browser))
        }
        val legacy =
            assertThrows(IllegalStateException::class.java) {
                PairingProtocol.approvedRecipients(JSONObject(), session("test-browser" to browser))
            }
        assertFalse(legacy is UnapprovedRecipientException)
        assertThrows(IllegalArgumentException::class.java) { PairingProtocol.adopt(JSONObject(), session("test-browser" to renamed)) }
    }

    @Test
    fun contentFreeCleanupUsesTheReceiverListWhileContentStillRequiresApprovedKeys() {
        val state = JSONObject().put(PairingProtocol.APPROVED_BROWSERS, JSONObject())
        val intruder = ECKeyGenerator(Curve.P_256).keyID("intruder").generate()
        val listed = recipientSession("intruder" to intruder)
        for (cleanup in listOf("stopped", "setup-required")) {
            assertEquals(listed.getJSONArray("recipients"), PairingProtocol.publicationRecipients(state, listed, cleanup))
            assertEquals(listed.getJSONArray("recipients"), PairingProtocol.publicationRecipients(JSONObject(), listed, cleanup))
        }
        assertThrows(UnapprovedRecipientException::class.java) { PairingProtocol.publicationRecipients(state, listed, "synced") }
    }
}
