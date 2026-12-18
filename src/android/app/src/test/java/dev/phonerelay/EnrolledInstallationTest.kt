package dev.phonerelay

import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EnrolledInstallationTest {
    private val phone = key("phone")
    private val laptop = key("laptop")

    private fun key(id: String) = ECKeyGenerator(Curve.P_256).keyID(id).generate()

    private fun public(key: ECKey) = JSONObject(key.toPublicJWK().toJSONString())

    private fun state(change: JSONObject.() -> Unit = {}) =
        JSONObject().put("owner", "owner").put("origin", "https://receiver.example.ts.net").put("installation", "phone")
            .put("publicKey", public(phone)).put("enrolled", true)
            .put(PairingProtocol.APPROVED_BROWSERS, JSONObject().put("laptop", public(laptop)))
            .apply(change)

    private fun installation(change: JSONObject.() -> Unit = {}) = EnrolledInstallation.of(state(change))!!

    private fun JSONObject.legacy() = remove(PairingProtocol.APPROVED_BROWSERS)

    private fun JSONObject.revoking(browserId: String) = put("revocation", JSONObject().put("browserId", browserId))

    @Test
    fun onlyAnEnrolledIdentityIsAnEnrolledInstallation() {
        assertNull(EnrolledInstallation.of(null))
        assertNull(EnrolledInstallation.of(state { put("enrolled", false) }))
        assertNull(EnrolledInstallation.of(state { remove("enrolled") }))
        assertEquals("phone", installation().installation)
    }

    @Test
    fun aBrowserIsPairedOnlyWhileTheReceiverListsItWithTheKeyThisPhoneApproved() {
        val desktop = key("desktop")
        assertEquals(setOf("laptop"), installation().pairedBrowsers(recipientSession("laptop" to laptop, "desktop" to desktop)))
        assertEquals(emptySet<String>(), installation().pairedBrowsers(recipientSession("laptop" to key("laptop"))))
        assertEquals(emptySet<String>(), installation().pairedBrowsers(recipientSession()))
        assertEquals(emptySet<String>(), installation { revoking("laptop") }.pairedBrowsers(recipientSession("laptop" to laptop)))
        assertEquals(emptySet<String>(), installation { legacy() }.pairedBrowsers(recipientSession("laptop" to laptop)))
    }

    @Test
    fun approvalIsKnownWithoutASession() {
        assertTrue(installation().approves("laptop"))
        assertFalse(installation().approves("desktop"))
        assertFalse(installation { legacy() }.approves("laptop"))
    }

    @Test
    fun anUnapprovedBrowserIsOneListedWithoutTheKeyThisPhoneApproved() {
        val listed = recipientSession("laptop" to key("laptop"), "desktop" to key("desktop"))
        assertEquals(listOf("laptop", "desktop"), installation().unapprovedBrowsers(listed))
        assertEquals(emptyList<String>(), installation().unapprovedBrowsers(recipientSession("laptop" to laptop)))
        // Before approvals were recorded there is nothing to compare against.
        assertEquals(emptyList<String>(), installation { legacy() }.unapprovedBrowsers(listed))
    }

    @Test
    fun contentGoesOnlyToExactlyTheBrowsersThisPhoneApprovedWithThoseKeys() {
        assertEquals(1, installation().publicationRecipients(recipientSession("laptop" to laptop), synced = true).length())
        assertEquals(0, installation().publicationRecipients(recipientSession(), synced = true).length())
        for (listed in listOf(
            recipientSession("laptop" to key("laptop")),
            recipientSession("laptop" to laptop, "intruder" to key("intruder")),
            recipientSession("intruder" to laptop),
        )) {
            assertThrows(UnapprovedRecipientException::class.java) { installation().publicationRecipients(listed, synced = true) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            installation().publicationRecipients(recipientSession("laptop" to laptop, "laptop" to laptop), synced = true)
        }
        val legacy =
            assertThrows(IllegalStateException::class.java) {
                installation { legacy() }.publicationRecipients(recipientSession("laptop" to laptop), synced = true)
            }
        assertFalse(legacy is UnapprovedRecipientException)
    }

    @Test
    fun aContentFreeCleanupGoesToTheWholeReceiverList() {
        val listed = recipientSession("intruder" to key("intruder"))
        val noneApproved = installation { put(PairingProtocol.APPROVED_BROWSERS, JSONObject()) }
        for (installation in listOf(noneApproved, installation { legacy() })) {
            assertEquals(listed.getJSONArray("recipients"), installation.publicationRecipients(listed, synced = false))
        }
        assertThrows(UnapprovedRecipientException::class.java) { noneApproved.publicationRecipients(listed, synced = true) }
    }

    @Test
    fun contentIsPublishedOnlyWithNoPairingAwaitingConfirmationAndNoRevocation() {
        assertTrue(installation().publishesContent)
        assertNull(installation().revoking)
        assertFalse(installation { put("pending", JSONObject().put("requestId", "request")) }.publishesContent)
        val revoking = installation { revoking("laptop") }
        assertFalse(revoking.publishesContent)
        assertEquals("laptop", revoking.revoking)
    }

    @Test
    fun everySignedCommandStartsWithTheProtocolReceiverOwnerAndInstallation() {
        val command = installation().command()
        assertEquals(
            mapOf(
                "protocol" to PairingProtocol.VERSION,
                "origin" to "https://receiver.example.ts.net",
                "owner" to "owner",
                "installation" to "phone",
            ),
            command.keys().asSequence().associateWith { command.get(it) },
        )
    }

    @Test
    fun aSessionMustNameThisInstallationAndItsKey() {
        val session =
            recipientSession().put("protocol", PairingProtocol.VERSION).put("owner", "owner")
                .put("origin", "https://receiver.example.ts.net")
                .put("phone", JSONObject().put("installation", "phone").put("publicKey", public(phone)))
        installation().matchSession(session)
        session.getJSONObject("phone").put("publicKey", public(key("phone")))
        assertThrows(IllegalArgumentException::class.java) { installation().matchSession(session) }
    }

    @Test
    fun browserNamesComeFromThePhone() {
        val named = installation { put(PairingProtocol.BROWSER_NAMES, JSONObject().put("laptop", "Work laptop")) }
        assertEquals("Work laptop", named.browserName("laptop"))
        assertNull(named.browserName("desktop"))
    }

    @Test
    fun onlyNewEnrollmentsRecordAKeyThatSignsWhileLocked() {
        assertTrue(installation { put(PairingProtocol.SIGNS_WHILE_LOCKED, true) }.signsWhileLocked)
        assertFalse(installation().signsWhileLocked)
    }
}
