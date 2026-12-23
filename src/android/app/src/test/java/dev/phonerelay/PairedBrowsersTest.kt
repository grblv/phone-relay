package dev.phonerelay

import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PairedBrowsersTest {
    @Test
    fun eachBrowserShowsItsNameAndWhenItWasPairedAndLastSeenAndOnlyApprovedOnesCanBeRenamed() =
        runBlocking {
            val platform = Platform()
            platform.recipients = listOf("first", "second", "third")
            platform.state = PairingProtocol.adopt(platform.state, platform.session())
            platform.state.put(PairingProtocol.BROWSER_NAMES, JSONObject().put("first", "Laptop Chromium"))
            platform.recipients = platform.recipients + "intruder"
            platform.times = mapOf("first" to (10L to 20L), "second" to (30L to null))
            val management = PhonePairing(platform).management
            management.refresh()
            val details = management.status.value.details
            assertEquals(BrowserDetails("Laptop Chromium", 10, 20), details["first"])
            assertEquals(BrowserDetails(pairedAt = 30), details["second"])
            assertEquals(BrowserDetails(), details["third"])

            assertTrue(management.rename("second", "  Work Firefox "))
            assertEquals("Work Firefox", management.status.value.details["second"]?.name)
            assertEquals("Work Firefox", platform.state.getJSONObject(PairingProtocol.BROWSER_NAMES).getString("second"))
            for ((id, name) in listOf("second" to "", "second" to "x".repeat(41), "intruder" to "Mine", "missing" to "Mine")) {
                assertTrue(!management.rename(id, name))
            }
            assertEquals("Work Firefox", platform.state.getJSONObject(PairingProtocol.BROWSER_NAMES).getString("second"))
            assertTrue(!platform.state.getJSONObject(PairingProtocol.BROWSER_NAMES).has("intruder"))

            management.revoke("first")
            assertTrue(!platform.state.getJSONObject(PairingProtocol.BROWSER_NAMES).has("first"))
            assertEquals(null, management.status.value.details["first"])
        }

    @Test
    fun unreadableSavedStateIsNotReportedAsKnownRevocationIntent() =
        runBlocking {
            val platform = Platform()
            platform.failRead = true
            assertEquals(RevocationRecovery.FAILED, PhonePairing(platform).recovery.recover())
            assertTrue(platform.sent.isEmpty())
            assertEquals(0, platform.invalidations)
        }

    @Test
    fun cancellationAfterAnyDurableRevocationStageStillInvalidatesAndRecoveryRetainsIntent() =
        runBlocking {
            for (cancelAtWrite in 1..3) {
                val platform = Platform()
                val management = PhonePairing(platform).management
                management.refresh()
                var writes = 0
                lateinit var operation: Job
                platform.afterSave = {
                    writes++
                    if (writes == cancelAtWrite) operation.cancel()
                }
                val start = CompletableDeferred<Unit>()
                val task =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        start.await()
                        management.revoke("first")
                    }
                operation = task
                start.complete(Unit)
                task.join()
                assertTrue(task.isCancelled)
                assertTrue(platform.invalidations >= cancelAtWrite)
                platform.afterSave = {}
                assertEquals(
                    if (cancelAtWrite == 3) RevocationRecovery.NONE else RevocationRecovery.RECOVERED,
                    PhonePairing(platform).recovery.recover(),
                )
                assertEquals(listOf("second"), platform.recipients)
            }
        }

    @Test
    fun only409RebasesSignedRevocationAndMismatchedAcknowledgementsKeepExactBytes() =
        runBlocking {
            for (status in listOf(400, 401, 403, 408, 429, 500, 200)) {
                val platform = Platform()
                val management = PhonePairing(platform).management
                management.refresh()
                platform.revokeRejection = if (status == 200) null else ReceiverOperationRejected(status)
                platform.badAcknowledgement = status == 200
                management.revoke("first")
                assertEquals(BrowserManagementReadiness.PENDING, management.status.value.readiness)
                val first = platform.sent.single()
                platform.revokeRejection = null
                platform.badAcknowledgement = false
                assertEquals(RevocationRecovery.RECOVERED, PhonePairing(platform).recovery.recover())
                assertEquals(listOf(first, first), platform.sent)
            }
        }

    @Test
    fun foregroundAndBackgroundShareTheCommandLockAndRecoveryRechecksAuthorization() =
        runBlocking {
            val platform = Platform()
            val management = PhonePairing(platform).management
            management.refresh()
            val saved = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            platform.afterSave = {
                saved.complete(Unit)
                release.await()
            }
            val foreground = async { management.revoke("first") }
            saved.await()
            val background = async(start = CoroutineStart.UNDISPATCHED) { PhonePairing(platform).recovery.recover() }
            assertTrue(!background.isCompleted)
            release.complete(Unit)
            foreground.await()
            // Whichever gets the lock after the save sends it, once.
            assertEquals(RevocationRecovery.RECOVERED, background.await())
            assertEquals(1, platform.sent.size)
            platform.afterSave = {}
            platform.offline = true
            management.revoke("second")
            platform.offline = false
            platform.allowed = false
            assertEquals(RevocationRecovery.PENDING, PhonePairing(platform).recovery.recover())
            assertEquals(1, platform.sent.size)
            platform.allowed = true
            assertEquals(RevocationRecovery.RECOVERED, PhonePairing(platform).recovery.recover())
        }

    @Test
    fun restrictedRecoveryOnlyFinishesSavedIntentAndReportsDirectOutcomes() =
        runBlocking {
            val platform = Platform()
            assertEquals(RevocationRecovery.NONE, PhonePairing(platform).recovery.recover())
            assertTrue(platform.sent.isEmpty())
            val management = PhonePairing(platform).management
            management.refresh()
            platform.offline = true
            management.revoke("first")
            assertEquals(RevocationRecovery.PENDING, PhonePairing(platform).recovery.recover())
            platform.offline = false
            platform.rejection = ReceiverOperationRejected(401, loginRefused = true)
            assertEquals(RevocationRecovery.CREDENTIALS_REJECTED, PhonePairing(platform).recovery.recover())
            platform.rejection = null
            assertEquals(RevocationRecovery.RECOVERED, PhonePairing(platform).recovery.recover())
            assertEquals(RevocationRecovery.NONE, PhonePairing(platform).recovery.recover())
            assertEquals(listOf("second"), platform.recipients)
        }

    @Test
    fun savedRevocationKeepsItsExclusionButReportsRejectedCredentialsRatherThanNetworkPending() =
        runBlocking {
            val platform = Platform()
            val browsers = PhonePairing(platform).management
            browsers.refresh()
            platform.offline = true
            browsers.revoke("first")
            assertEquals(false, browsers.status.value.credentialsRejected)
            platform.offline = false
            platform.rejection = ReceiverOperationRejected(403, loginRefused = true)
            val recovery = PhonePairing(platform).management
            recovery.refresh()
            assertTrue(recovery.status.value.credentialsRejected)
            assertTrue(platform.state.has("revocation"))
            assertTrue(platform.sent.isEmpty())
            platform.rejection = null
            recovery.refresh()
            assertEquals(false, recovery.status.value.credentialsRejected)
            assertEquals(listOf("second"), platform.recipients)
        }

    @Test
    fun aConfirmedRevokeOrRenameIsSavedAlthoughTheScreenClosesWhileAnotherOperationRuns() =
        runBlocking {
            for (rename in listOf(false, true)) {
                val platform = Platform()
                // Records both browsers as approved here.
                PhonePairing(platform).recovery.recover()
                val management = PhonePairing(platform).management
                management.refresh()
                val answer = CompletableDeferred<Unit>()
                platform.beforeCall = { answer.await() }
                val refresh = launch(start = CoroutineStart.UNDISPATCHED) { PhonePairing(platform).management.refresh() }
                val confirmed =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        if (rename) management.rename("first", "Work laptop") else management.revoke("first")
                    }
                confirmed.cancel()
                platform.allowed = false
                answer.complete(Unit)
                joinAll(refresh, confirmed)
                if (rename) {
                    assertEquals("Work laptop", EnrolledInstallation.of(platform.state)!!.browserName("first"))
                } else {
                    assertEquals("first", EnrolledInstallation.of(platform.state)!!.revoking)
                    assertTrue(platform.sent.isEmpty())
                    platform.allowed = true
                    assertEquals(RevocationRecovery.RECOVERED, PhonePairing(platform).recovery.recover())
                    assertEquals(listOf("second"), platform.recipients)
                }
            }
        }

    @Test
    fun aRevokeConfirmedWhileAnApprovalIsPendingTakesItsPlace() =
        runBlocking {
            val platform = Platform()
            val management = PhonePairing(platform).management
            management.refresh()
            val approval = JSONObject().put("path", "/api/mirroring/approvals").put("body", JSONObject().put("jws", "synthetic"))
            platform.state.put("pending", approval)
            management.revoke("first")
            // The receiver cancels an approval the browser hasn't confirmed with any revocation.
            assertTrue(!platform.state.has("pending"))
            assertTrue(!platform.state.has("revocation"))
            assertEquals(listOf("second"), platform.recipients)
            assertEquals(BrowserManagementReadiness.READY, management.status.value.readiness)
        }

    @Test
    fun identityWriteFailureOrLostAuthorizationCannotSendARevocation() =
        runBlocking {
            for (loseAuthorization in listOf(false, true)) {
                val platform = Platform()
                val browsers = PhonePairing(platform).management
                browsers.refresh()
                if (loseAuthorization) platform.allowed = false else platform.failIntentSave = true
                browsers.revoke("first")
                assertTrue(platform.sent.isEmpty())
                assertTrue(!platform.state.has("revocation"))
                assertEquals(BrowserManagementReadiness.FAILED, browsers.status.value.readiness)
                assertEquals(listOf("first", "second"), platform.recipients)
            }
        }

    @Test
    fun definitiveGenerationRejectionKeepsExclusionButRebasesTheNextExplicitRetry() =
        runBlocking {
            val platform = Platform()
            val browsers = PhonePairing(platform).management
            browsers.refresh()
            platform.rejectGeneration = true
            browsers.revoke("first")
            assertTrue(platform.state.has("revocation"))
            assertTrue(!platform.state.getJSONObject("revocation").has("jws"))
            assertEquals(BrowserManagementReadiness.PENDING, browsers.status.value.readiness)
            browsers.refresh()
            assertEquals(BrowserManagementReadiness.READY, browsers.status.value.readiness)
            assertEquals(2, platform.sent.size)
            val rebased = JSONObject(JWSObject.parse(platform.sent.last()).payload.toString())
            assertEquals(4, rebased.getInt("epoch"))
            assertEquals(listOf("second"), platform.recipients)
        }

    @Test
    fun offlineRevocationPersistsExclusionBeforeAnyNetworkAndStopsNewRevocationsUntilRetried() =
        runBlocking {
            val platform = Platform()
            val browsers = PhonePairing(platform).management
            browsers.refresh()
            platform.offline = true
            browsers.revoke("first")
            assertTrue(platform.state.has("revocation"))
            assertEquals("first", platform.state.getJSONObject("revocation").getString("browserId"))
            assertEquals(BrowserManagementReadiness.PENDING, browsers.status.value.readiness)
            assertEquals(listOf("second"), browsers.status.value.browserIds)
            assertTrue(platform.sent.isEmpty())
            platform.offline = false
            PhonePairing(platform).management.refresh()
            assertEquals(listOf("second"), platform.recipients)
            assertTrue(!platform.state.has("revocation"))
        }

    @Test
    fun finalBrowserRevocationRemainsPendingUntilTheAcknowledgementIsDurablySaved() =
        runBlocking {
            val platform = Platform()
            platform.recipients = listOf("first")
            val browsers = PhonePairing(platform).management
            browsers.refresh()
            platform.failAcknowledgementSave = true
            browsers.revoke("first")
            assertEquals(BrowserManagementReadiness.PENDING, browsers.status.value.readiness)
            assertTrue(browsers.status.value.browserIds.isEmpty())
            assertTrue(platform.state.has("revocation"))
            platform.failAcknowledgementSave = false
            browsers.refresh()
            assertEquals(BrowserManagementReadiness.READY, browsers.status.value.readiness)
            assertTrue(browsers.status.value.browserIds.isEmpty())
            assertEquals(platform.sent.first(), platform.sent.last())
        }

    @Test
    fun revocationIntentPrecedesTransmissionAndLostAcknowledgementRetriesExactBytesAfterRecreation() =
        runBlocking {
            val platform = Platform()
            val browsers = PhonePairing(platform).management
            browsers.refresh()
            assertEquals(listOf("first", "second"), browsers.status.value.browserIds)
            platform.fail = true
            browsers.revoke("first")
            assertEquals(BrowserManagementReadiness.PENDING, browsers.status.value.readiness)
            assertEquals("first", browsers.status.value.pendingBrowserId)
            assertTrue(platform.state.has("revocation"))
            val first = platform.sent.single()
            val signed = JWSObject.parse(first)
            assertTrue(signed.verify(ECDSAVerifier(platform.phone.toECPublicKey())))
            assertEquals("revoke-browser", JSONObject(signed.payload.toString()).getString("type"))
            assertEquals(listOf("second"), browsers.status.value.browserIds)
            platform.fail = false
            val recreated = PhonePairing(platform).management
            recreated.refresh()
            assertEquals(listOf(first, first), platform.sent)
            assertEquals(BrowserManagementReadiness.READY, recreated.status.value.readiness)
            assertEquals(listOf("second"), recreated.status.value.browserIds)
            assertTrue(!platform.state.has("revocation"))
            assertTrue(platform.invalidations >= 2)
        }

    @Test
    fun legacyPairingAdoptsCurrentRecipientsOnceThenFlagsUnknownBrowsersAndRevocationUnpins() =
        runBlocking {
            val platform = Platform()
            assertEquals(RevocationRecovery.NONE, PhonePairing(platform).recovery.recover())
            val adopted = platform.state.getJSONObject(PairingProtocol.APPROVED_BROWSERS)
            assertEquals(setOf("first", "second"), adopted.keys().asSequence().toSet())
            assertEquals(platform.publicKey("first").toString(), adopted.getJSONObject("first").toString())
            assertEquals(
                2,
                EnrolledInstallation.of(platform.state)!!.publicationRecipients(synced = true, session = platform.session()).length(),
            )

            platform.recipients = platform.recipients + "intruder"
            val management = PhonePairing(platform).management
            management.refresh()
            assertEquals(listOf("intruder"), management.status.value.unapprovedBrowserIds)
            val listed = platform.session()
            assertThrows(UnapprovedRecipientException::class.java) {
                EnrolledInstallation.of(platform.state)!!.publicationRecipients(synced = true, session = listed)
            }
            assertEquals(RevocationRecovery.NONE, PhonePairing(platform).recovery.recover())
            assertTrue(!platform.state.getJSONObject(PairingProtocol.APPROVED_BROWSERS).has("intruder"))

            management.revoke("intruder")
            management.revoke("first")
            assertEquals(setOf("second"), platform.state.getJSONObject(PairingProtocol.APPROVED_BROWSERS).keys().asSequence().toSet())
            assertEquals(emptyList<String>(), management.status.value.unapprovedBrowserIds)

            platform.keys["second"] = ECKeyGenerator(Curve.P_256).keyID("second").generate()
            management.refresh()
            assertEquals(listOf("second"), management.status.value.unapprovedBrowserIds)
            val substituted = platform.session()
            assertThrows(UnapprovedRecipientException::class.java) {
                EnrolledInstallation.of(platform.state)!!.publicationRecipients(synced = true, session = substituted)
            }
            Unit
        }

    private class Platform : PhonePairingPlatform {
        val phone = ECKeyGenerator(Curve.P_256).keyID("phone").generate()
        var state =
            JSONObject().put("owner", "owner").put("origin", "https://skylab.example.ts.net")
                .put("installation", "phone").put("publicKey", JSONObject(phone.toPublicJWK().toJSONString())).put("enrolled", true)
        var recipients = listOf("first", "second")

        /** Browser ID to when the receiver says it was paired and last seen. */
        var times = mapOf<String, Pair<Long?, Long?>>()
        val keys = mutableMapOf<String, com.nimbusds.jose.jwk.ECKey>()

        fun publicKey(id: String) =
            JSONObject(keys.getOrPut(id) { ECKeyGenerator(Curve.P_256).keyID(id).generate() }.toPublicJWK().toJSONString())

        suspend fun session() = call(state, "/api/mirroring/session", null)

        var fail = false
        var offline = false
        var rejection: Exception? = null
        var revokeRejection: Exception? = null
        var badAcknowledgement = false
        var failRead = false
        var beforeCall: suspend () -> Unit = {}
        var afterSave: suspend () -> Unit = {}
        var failAcknowledgementSave = false
        var failIntentSave = false
        var allowed = true
        var rejectGeneration = false
        var generation = 2
        var invalidations = 0
        val sent = mutableListOf<String>()

        override fun requireConsent() = check(allowed)

        override fun now() = 1_000_000L

        override suspend fun createSigningKey(installation: String): JSONObject = error("Recovery cannot enroll")

        override suspend fun prepareReset(state: JSONObject) = error("Recovery cannot prepare enrollment")

        override fun authorized() = allowed

        override suspend fun read(): JSONObject {
            if (failRead) error("Encrypted storage unavailable with private details")
            return JSONObject(state.toString())
        }

        override suspend fun save(state: JSONObject) {
            if (failIntentSave) error("Synthetic disk failure")
            if (failAcknowledgementSave && !state.has("revocation")) error("Synthetic disk failure")
            this.state = JSONObject(state.toString())
            afterSave()
        }

        override suspend fun sign(command: JSONObject) = PairingProtocol.sign(command, phone.toECPrivateKey())

        override suspend fun changed() {
            invalidations++
        }

        override suspend fun call(
            state: JSONObject,
            path: String,
            body: JSONObject?,
        ): JSONObject {
            beforeCall()
            rejection?.let { throw it }
            if (offline) error("Synthetic unavailable network")
            if (path.endsWith("revocations")) {
                assertTrue(this.state.has("revocation"))
                assertTrue(invalidations > 0)
                val jws = body!!.getString("jws")
                sent.add(jws)
                revokeRejection?.let { throw it }
                val command = JSONObject(JWSObject.parse(jws).payload.toString())
                if (rejectGeneration) {
                    rejectGeneration = false
                    generation++
                    throw ReceiverOperationRejected(409)
                }
                recipients = recipients - command.getString("browserId")
                if (fail) error("Synthetic lost acknowledgement")
                return JSONObject().put("jws", if (badAcknowledgement) "wrong" else jws).put("browserId", command.getString("browserId"))
                    .put("sequence", command.getLong("sequence")).put("epoch", command.getLong("epoch"))
            }
            return JSONObject().put("protocol", PairingProtocol.VERSION).put("owner", "owner").put("origin", state.getString("origin"))
                .put(
                    "phone",
                    JSONObject().put("installation", "phone").put("publicKey", JSONObject(phone.toPublicJWK().toJSONString()))
                        .put("sequence", generation).put("epoch", generation),
                )
                .put("recipients", JSONArray(recipients.map { JSONObject().put("browserId", it).put("publicKey", publicKey(it)) }))
                .put(
                    "recipientTimes",
                    JSONObject().apply {
                        recipients.forEach { id ->
                            val (pairedAt, lastSeenAt) = times[id] ?: (null to null)
                            put(id, JSONObject().putOpt("pairedAt", pairedAt).putOpt("lastSeenAt", lastSeenAt))
                        }
                    },
                )
        }
    }
}
