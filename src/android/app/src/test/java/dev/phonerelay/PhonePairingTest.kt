package dev.phonerelay

import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.crypto.ECDHDecrypter
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PhonePairingTest {
    @Test
    fun savedPresentationShowsTheEnrollmentAndScanFailuresDoNotExposeSecretsOrCreateIdentity() =
        runBlocking {
            val platform = Platform()
            val setup = PhonePairing(platform).setup
            assertEquals(SetupStatus(SetupPhase.EMPTY), setup.saved())
            // A rejection names only the source location that rejected it, never QR content.
            val rejected = setup.preview("malformed QR with private details") as ScanOutcome.Failed
            assertTrue(rejected.check.orEmpty(), rejected.check.orEmpty().matches(Regex("\\w+\\.kt:\\d+")))
            val preview = (setup.preview(platform.enrollment()) as ScanOutcome.Ready).preview
            assertTrue(!preview.toString().contains("t".repeat(43)))
            assertTrue(platform.sent.isEmpty())
            assertEquals(SetupPhase.EMPTY, setup.saved().phase)
            platform.enroll(setup)
            assertEquals(SetupStatus(SetupPhase.ENROLLED, platform.origin), PhonePairing(platform).setup.saved())
        }

    @Test
    fun enrollmentTakesTheOwnerFromTheCodeAndLaterCodesMustNameThatOwner() =
        runBlocking {
            val platform = Platform()
            platform.codeOwner = "firebase-era-owner-id"
            val setup = PhonePairing(platform).setup
            platform.enroll(setup)
            assertEquals("firebase-era-owner-id", platform.state!!.getString("owner"))

            platform.codeOwner = "another-owner"
            val sent = platform.sent.size
            assertTrue(setup.preview(platform.approval()) is ScanOutcome.Failed)
            assertTrue(setup.preview(platform.enrollment()) is ScanOutcome.Failed)
            assertEquals(sent, platform.sent.size)
            assertEquals("firebase-era-owner-id", platform.state!!.getString("owner"))
        }

    @Test
    fun onlyAnEnrollmentCodeOnAPhoneNotSetUpDecidesTheReceiverAddress() =
        runBlocking {
            val platform = Platform()
            val setup = PhonePairing(platform).setup
            val preview = (setup.preview(platform.enrollment()) as ScanOutcome.Ready).preview
            assertEquals("https://skylab.example.ts.net", preview.origin)
            setup.approve(preview)
            assertEquals("https://skylab.example.ts.net", platform.state!!.getString("origin"))

            for (code in listOf(platform.enrollment(), platform.approval())) {
                val elsewhere = JSONObject(code).put("origin", "https://other.example.ts.net").toString()
                assertEquals(ScanRefusal.OTHER_RECEIVER, refusal(setup, elsewhere))
            }
            assertEquals("https://skylab.example.ts.net", platform.state!!.getString("origin"))
        }

    @Test
    fun anEnrollmentCodeForAnAddressOutsideATailnetIsRefused() =
        runBlocking {
            val platform = Platform()
            val setup = PhonePairing(platform).setup
            for (address in listOf("http://skylab.example.ts.net", "https://skylab.example.com", "https://skylab.example.ts.net/path")) {
                val code = JSONObject(platform.enrollment()).put("origin", address).toString()
                assertEquals(address, ScanRefusal.UNREADABLE, refusal(setup, code))
            }
        }

    @Test
    fun aRefusedCodeSaysWhy() =
        runBlocking {
            val platform = Platform()
            val setup = PhonePairing(platform).setup
            val enrollment = platform.enrollment()
            assertEquals(ScanRefusal.UNREADABLE, refusal(setup, "https://example.com"))
            platform.state = JSONObject().put("installation", "phone")
            val browser = platform.approval()
            platform.state = null
            assertEquals(ScanRefusal.ENROLLMENT_NEEDED, refusal(setup, browser))
            platform.now += 600_000
            assertEquals(ScanRefusal.EXPIRED, refusal(setup, enrollment))

            platform.enroll(setup)
            assertEquals(ScanRefusal.BROWSER_NEEDED, refusal(setup, platform.enrollment()))
            val replaced = JSONObject(platform.approval()).put("installation", "replaced").toString()
            assertEquals(ScanRefusal.OTHER_RECEIVER, refusal(setup, replaced))
            val expired = platform.approval()
            platform.now += 300_000
            assertEquals(ScanRefusal.EXPIRED, refusal(setup, expired))
        }

    @Test
    fun aFailedOperationKeepsTheNetworkReasonAndSaysWhetherTheReceiverRefusedIt() =
        runBlocking {
            val platform = Platform()
            val setup = PhonePairing(platform).setup
            val preview = (setup.preview(platform.enrollment()) as ScanOutcome.Ready).preview
            platform.rejection = IOException("Unable to resolve host")
            assertEquals(SetupFailure(reason = "Unable to resolve host"), setup.approve(preview).failure)
            platform.rejection = ReceiverOperationRejected(410)
            assertEquals(SetupFailure(reason = "Receiver rejected the operation [HTTP 410]", refused = true), setup.retry().failure)
            platform.rejection = ReceiverOperationRejected(403, loginRefused = true)
            assertEquals(true, setup.retry().failure!!.loginRefused)
            assertEquals(false, setup.retry().failure!!.refused)
            // Anything else could hold what the code contained.
            platform.rejection = null
            platform.loseAcknowledgement = true
            assertEquals(SetupFailure(), setup.retry().failure)
        }

    @Test
    fun aCodeThatExpiresBeforeItIsApprovedSaysSo() =
        runBlocking {
            val platform = Platform()
            val setup = PhonePairing(platform).setup
            val preview = (setup.preview(platform.enrollment()) as ScanOutcome.Ready).preview
            platform.now += 600_000
            assertEquals(SetupFailure(refusal = ScanRefusal.EXPIRED), setup.approve(preview).failure)
        }

    private suspend fun refusal(
        setup: PhoneSetup,
        code: String,
    ) = (setup.preview(code) as ScanOutcome.Failed).refusal

    @Test
    fun completedEnrollmentAsksForAConnectionCheckOnceAndBrowserApprovalDoesNot() =
        runBlocking {
            val platform = Platform()
            val setup = PhonePairing(platform).setup
            platform.enroll(setup)
            assertEquals(1, platform.enrollments)
            val preview = (setup.preview(platform.approval()) as ScanOutcome.Ready).preview
            setup.approve(preview)
            assertEquals(1, platform.enrollments)
        }

    @Test
    fun approvalUsesLiveAuthorityAndWaitsForBrowserConfirmation() =
        runBlocking {
            val platform = Platform()
            val setup = PhonePairing(platform).setup
            platform.enroll(setup)
            val preview = (setup.preview(platform.approval()) as ScanOutcome.Ready).preview
            assertEquals(ScanTask.APPROVE_BROWSER, preview.task)
            assertEquals("browser", preview.browserId)
            assertEquals("request", preview.requestId)
            assertEquals(SetupPhase.AWAIT_BROWSER, setup.approve(preview).phase)
            val signed = JWSObject.parse(platform.sent.last())
            assertTrue(signed.verify(ECDSAVerifier(platform.phone.toECPublicKey())))
            val command = JSONObject(signed.payload.toString())
            assertEquals(8, command.getInt("sequence"))
            assertEquals(5, command.getInt("epoch"))
            assertTrue(!command.has("secret"))
            val jwe = JSONObject(command.getString("proof"))
            val encrypted =
                JWEObject.parse(
                    listOf(
                        jwe.getString("protected"),
                        jwe.getJSONArray("recipients").getJSONObject(0).getString("encrypted_key"),
                        jwe.getString("iv"),
                        jwe.getString("ciphertext"),
                        jwe.getString("tag"),
                    ).joinToString("."),
                )
            encrypted.decrypt(ECDHDecrypter(platform.browser.toECPrivateKey()))
            assertEquals("s".repeat(43), JSONObject(encrypted.payload.toString()).getString("secret"))
            assertEquals(SetupPhase.AWAIT_BROWSER, setup.retry().phase)
            assertEquals(0, platform.invalidations)
            platform.browserStatus = "paired"
            // Check pairing status runs the recipient change once the browser has confirmed.
            assertEquals(SetupPhase.PAIRED, setup.retry().phase)
            assertEquals(1, platform.invalidations)
        }

    @Test
    fun approvalSendsTheConfirmedNameOnlyInsideTheBrowsersProofAndKeepsItOnThePhone() =
        runBlocking {
            val platform = Platform()
            val setup = PhonePairing(platform).setup
            platform.enroll(setup)
            platform.description = "Chrome on Linux"
            val preview = (setup.preview(platform.approval()) as ScanOutcome.Ready).preview
            assertEquals("Chrome on Linux", preview.suggestedName)
            assertEquals(SetupPhase.AWAIT_BROWSER, setup.approve(preview, "  Laptop Chromium ").phase)
            val command = JSONObject(JWSObject.parse(platform.sent.last()).payload.toString())
            assertTrue(!command.toString().contains("Laptop"))
            assertEquals("Laptop Chromium", platform.proof(command).getString("name"))
            assertEquals("Laptop Chromium", platform.state!!.getJSONObject(PairingProtocol.BROWSER_NAMES).getString("browser"))
        }

    @Test
    fun onlyAPlainBoundedSuggestionIsOfferedAndOnlyAPlainBoundedNameIsAccepted() =
        runBlocking {
            for ((suggested, offered) in listOf<Pair<Any?, String?>>(
                "  Firefox on Linux  " to "Firefox on Linux",
                null to null,
                "" to null,
                "x".repeat(41) to null,
                "Bad\u0007name" to null,
                "Bidi\u202Ename" to null,
                42 to null,
            )) {
                val platform = Platform()
                val setup = PhonePairing(platform).setup
                platform.enroll(setup)
                platform.description = suggested
                val preview = (setup.preview(platform.approval()) as ScanOutcome.Ready).preview
                assertEquals(offered, preview.suggestedName)
            }
            for (name in listOf("", "   ", "x".repeat(41), "Bad\u0007name")) {
                val platform = Platform()
                val setup = PhonePairing(platform).setup
                platform.enroll(setup)
                val sent = platform.sent.size
                val preview = (setup.preview(platform.approval()) as ScanOutcome.Ready).preview
                assertEquals(SetupPhase.FAILED, setup.approve(preview, name).phase)
                assertEquals(sent, platform.sent.size)
                assertTrue(!platform.state!!.has(PairingProtocol.BROWSER_NAMES))
            }
        }

    @Test
    fun browserConfirmationAfterApprovalRunsTheRecipientChangeWithoutAnotherTrigger() =
        runBlocking {
            val platform = Platform()
            val pairing = PhonePairing(platform)
            platform.approveBrowser(pairing.setup)
            platform.onPause = { if (platform.pauses.size == 2) platform.browserStatus = "paired" }
            assertEquals(BrowserConfirmation.PAIRED, pairing.confirmation.await(platform.now + PhonePairing.APPROVAL_LIFETIME_MILLIS))
            assertEquals(1, platform.invalidations)
            assertEquals(listOf(5_000L, 5_000L), platform.pauses)
        }

    @Test
    fun aTransientStatusFailureWaitsLongerWithoutEndingTheCheck() =
        runBlocking {
            val platform = Platform()
            val pairing = PhonePairing(platform)
            platform.approveBrowser(pairing.setup)
            platform.pairingRejection = ReceiverOperationRejected(503)
            platform.onPause = {
                platform.pairingRejection = null
                platform.browserStatus = "paired"
            }
            assertEquals(BrowserConfirmation.PAIRED, pairing.confirmation.await(platform.now + PhonePairing.APPROVAL_LIFETIME_MILLIS))
            assertEquals(listOf(15_000L), platform.pauses)
            assertEquals(1, platform.invalidations)
        }

    @Test
    fun anUnconfirmedApprovalStopsAtItsDeadlineAfterBoundedPolling() =
        runBlocking {
            val platform = Platform()
            val pairing = PhonePairing(platform)
            platform.approveBrowser(pairing.setup)
            val requests = platform.requests.size
            assertEquals(BrowserConfirmation.STOPPED, pairing.confirmation.await(platform.now + PhonePairing.APPROVAL_LIFETIME_MILLIS))
            assertEquals("every 5 seconds, and once at the end", 61, platform.requests.size - requests)
            assertEquals(0, platform.invalidations)
        }

    @Test
    fun anApprovalThatRanOutWhileThePhoneWasOfflineIsStillSettled() =
        runBlocking {
            for (offlineFor in listOf(PhonePairing.APPROVAL_LIFETIME_MILLIS, PhonePairing.APPROVAL_LIFETIME_MILLIS * 3)) {
                val platform = Platform()
                val pairing = PhonePairing(platform)
                platform.approveBrowser(pairing.setup)
                val deadline = platform.now + PhonePairing.APPROVAL_LIFETIME_MILLIS
                platform.now += offlineFor
                platform.pairingRejection = ReceiverOperationRejected(410)
                assertEquals(BrowserConfirmation.STOPPED, pairing.confirmation.await(deadline))
                assertEquals("offline for $offlineFor", 1, platform.approvalsLapsed)
            }
        }

    @Test
    fun expiryDiscardRevocationResetAndLostConsentStopTheCheckWithoutARecipientChange() =
        runBlocking {
            val stops: Map<String, (Platform) -> Unit> =
                mapOf(
                    "expired" to { platform -> platform.pairingRejection = ReceiverOperationRejected(410) },
                    "credentials" to { platform -> platform.pairingRejection = ReceiverOperationRejected(401, loginRefused = true) },
                    "cancelled" to { platform -> platform.browserStatus = "cancelled" },
                    "revocation" to { platform -> platform.state!!.put("revocation", JSONObject().put("browserId", "browser")) },
                    "reset" to { platform -> platform.state = null },
                    "consent lost" to { platform -> platform.allowed = false },
                    "superseded" to { platform -> platform.state!!.put("lastRequest", "newer") },
                    "substituted" to { platform ->
                        platform.liveChange = { it.put("browserId", "unapproved") }
                        platform.browserStatus = "paired"
                    },
                )
            for ((name, stop) in stops) {
                for (immediately in listOf(true, false)) {
                    val platform = Platform()
                    val pairing = PhonePairing(platform)
                    platform.approveBrowser(pairing.setup)
                    if (immediately) stop(platform) else platform.onPause = { stop(platform) }
                    val deadline = platform.now + PhonePairing.APPROVAL_LIFETIME_MILLIS
                    assertEquals(name, BrowserConfirmation.STOPPED, pairing.confirmation.await(deadline))
                    assertTrue(name, platform.now < deadline)
                    assertEquals(name, 0, platform.invalidations)
                }
            }
        }

    @Test
    fun anUnacknowledgedOrDiscardedApprovalIsNeverAwaited() =
        runBlocking {
            val platform = Platform()
            val pairing = PhonePairing(platform)
            platform.enroll(pairing.setup)
            val preview = (pairing.setup.preview(platform.approval()) as ScanOutcome.Ready).preview
            platform.rejection = ReceiverOperationRejected(500)
            assertEquals(SetupPhase.FAILED, pairing.setup.approve(preview).phase)
            val requests = platform.requests.size
            assertEquals(BrowserConfirmation.STOPPED, pairing.confirmation.await(platform.now + PhonePairing.APPROVAL_LIFETIME_MILLIS))
            assertEquals(requests, platform.requests.size)
            // The approval never reached the receiver, so its request is still pending there.
            assertEquals(SetupPhase.ENROLLED, pairing.setup.discardApproval().phase)
            assertEquals(BrowserConfirmation.STOPPED, pairing.confirmation.await(platform.now + PhonePairing.APPROVAL_LIFETIME_MILLIS))
            assertTrue(platform.pauses.isEmpty())
            assertEquals(0, platform.invalidations)
        }

    @Test
    fun approvalPinsTheScannedBrowserKeySoPublicationRefusesAReceiverSubstitutedKey() =
        runBlocking {
            val platform = Platform()
            val setup = PhonePairing(platform).setup
            platform.enroll(setup)
            assertEquals(0, platform.state!!.getJSONObject(PairingProtocol.APPROVED_BROWSERS).length())
            // A new enrollment's signing key works while the phone is locked.
            assertTrue(EnrolledInstallation.of(platform.state)!!.signsWhileLocked)
            val preview = (setup.preview(platform.approval()) as ScanOutcome.Ready).preview
            setup.approve(preview)
            val approved = platform.state!!.getJSONObject(PairingProtocol.APPROVED_BROWSERS)
            assertEquals(platform.browser.toPublicJWK().toJSONString(), approved.getJSONObject("browser").toString())

            fun session(key: ECKey) = recipientSession("browser" to key)
            assertEquals(
                1,
                EnrolledInstallation.of(
                    platform.state!!,
                )!!.publicationRecipients(synced = true, session = session(platform.browser)).length(),
            )
            assertThrows(UnapprovedRecipientException::class.java) {
                EnrolledInstallation.of(
                    platform.state!!,
                )!!.publicationRecipients(synced = true, session = session(ECKeyGenerator(Curve.P_256).keyID("browser").generate()))
            }
            Unit
        }

    @Test
    fun aSavedOperationSaysWhetherItIsThePhonesOwnEnrollment() =
        runBlocking {
            for (approval in listOf(false, true)) {
                val platform = Platform()
                val setup = PhonePairing(platform).setup
                if (approval) platform.enroll(setup)
                val code = if (approval) platform.approval() else platform.enrollment()
                val preview = (setup.preview(code) as ScanOutcome.Ready).preview
                platform.rejection = ReceiverOperationRejected(500)
                setup.approve(preview)
                val saved = PhonePairing(platform).setup.saved()
                assertEquals(SetupPhase.PENDING, saved.phase)
                assertEquals(!approval, saved.enrolling)
            }
            assertEquals(false, SetupStatus(SetupPhase.ENROLLED).enrolling)
        }

    @Test
    fun anApprovalInterruptedWhileBeingSentIsFinishedInTheBackgroundWithItsExactBytes() =
        runBlocking {
            val platform = Platform()
            val setup = PhonePairing(platform).setup
            platform.enroll(setup)
            val preview = (setup.preview(platform.approval()) as ScanOutcome.Ready).preview
            platform.rejection = IOException("Synthetic offline receiver")
            assertEquals(SetupPhase.FAILED, setup.approve(preview).phase)
            val approval = platform.sent.last()
            assertEquals(false, EnrolledInstallation.of(platform.state)!!.publishesContent)

            assertEquals(RevocationRecovery.PENDING, PhonePairing(platform).recovery.recover())
            assertEquals(true, platform.state!!.has("pending"))
            platform.rejection = null
            assertEquals(RevocationRecovery.NONE, PhonePairing(platform).recovery.recover())
            assertEquals(listOf(approval, approval, approval), platform.sent.takeLast(3))
            assertEquals("the browser's confirmation is awaited", 1, platform.approvalsFinished)
            assertEquals(true, EnrolledInstallation.of(platform.state)!!.publishesContent)
            // Nothing is left to finish, and nothing new is approved.
            val sent = platform.sent.size
            assertEquals(RevocationRecovery.NONE, PhonePairing(platform).recovery.recover())
            assertEquals(sent, platform.sent.size)
        }

    @Test
    fun anApprovalTheReceiverRefusesForGoodIsDroppedSoTheOtherBrowsersKeepSyncing() =
        runBlocking {
            for (inBackground in listOf(true, false)) {
                val platform = Platform()
                val setup = PhonePairing(platform).setup
                platform.enroll(setup)
                val preview = (setup.preview(platform.approval()) as ScanOutcome.Ready).preview
                platform.rejection = if (inBackground) IOException("Synthetic offline receiver") else ReceiverOperationRejected(409)
                assertEquals(SetupPhase.FAILED, setup.approve(preview).phase)
                if (inBackground) {
                    platform.rejection = ReceiverOperationRejected(401, loginRefused = true)
                    assertEquals(RevocationRecovery.CREDENTIALS_REJECTED, PhonePairing(platform).recovery.recover())
                    assertEquals(SetupPhase.PENDING, setup.saved().phase)
                    platform.rejection = ReceiverOperationRejected(409)
                    assertEquals(RevocationRecovery.NONE, PhonePairing(platform).recovery.recover())
                }
                assertEquals(SetupPhase.ENROLLED, setup.saved().phase)
                assertEquals(true, EnrolledInstallation.of(platform.state)!!.publishesContent)
                assertEquals(false, platform.approves())
                platform.rejection = null
                platform.approveAgain(setup)
            }
        }

    @Test
    fun enrollmentAndApprovalRetainExactPendingBytesUntilTheReceiverRefusesAnApprovalForGood() =
        runBlocking {
            for (approval in listOf(false, true)) {
                for (status in if (approval) listOf(408, 429, 500) else listOf(400, 401, 403, 408, 409, 429, 500)) {
                    val platform = Platform()
                    val setup = PhonePairing(platform).setup
                    if (approval) platform.enroll(setup)
                    val code = if (approval) platform.approval() else platform.enrollment()
                    val preview = (setup.preview(code) as ScanOutcome.Ready).preview
                    platform.rejection = ReceiverOperationRejected(status)
                    assertEquals(SetupPhase.FAILED, setup.approve(preview).phase)
                    val rejected = platform.sent.last()
                    assertEquals(SetupPhase.PENDING, PhonePairing(platform).setup.saved().phase)
                    platform.rejection = null
                    platform.now += 700_000
                    assertEquals(
                        if (approval) SetupPhase.AWAIT_BROWSER else SetupPhase.ENROLLED,
                        PhonePairing(platform).setup.retry().phase,
                    )
                    assertEquals(rejected, platform.sent.last())
                }
            }
        }

    @Test
    fun newCodesExpireButSavedApprovalReceiptsRecoverAfterExpiry() =
        runBlocking {
            val platform = Platform()
            val setup = PhonePairing(platform).setup
            platform.enroll(setup)
            val code = platform.approval()
            val preview = (setup.preview(code) as ScanOutcome.Ready).preview
            platform.now += 300_000
            assertTrue(setup.preview(code) is ScanOutcome.Failed)
            assertEquals(SetupPhase.FAILED, setup.approve(preview).phase)
            assertEquals(1, platform.sent.size)
            val fresh = (setup.preview(platform.approval()) as ScanOutcome.Ready).preview
            platform.loseAcknowledgement = true
            assertEquals(SetupPhase.FAILED, setup.approve(fresh).phase)
            val first = platform.sent.last()
            platform.now += 700_000
            platform.loseAcknowledgement = false
            assertEquals(SetupPhase.AWAIT_BROWSER, PhonePairing(platform).setup.retry().phase)
            assertEquals(first, platform.sent.last())
        }

    @Test
    fun aDiscardedApprovalThatTheBrowserStillFinishesLeavesItUnapproved() =
        runBlocking {
            val platform = Platform()
            val pairing = PhonePairing(platform)
            val setup = pairing.setup
            platform.loseAcknowledgement = true
            val enrollment = (setup.preview(platform.enrollment()) as ScanOutcome.Ready).preview
            setup.approve(enrollment)
            assertEquals("only an approval can be discarded", SetupPhase.FAILED, setup.discardApproval().phase)
            assertEquals(SetupPhase.PENDING, setup.saved().phase)
            platform.loseAcknowledgement = false
            setup.retry()
            val approval = (setup.preview(platform.approval()) as ScanOutcome.Ready).preview
            platform.loseAcknowledgement = true
            setup.approve(approval, "Work laptop")
            assertEquals(true, platform.approves())
            val requests = platform.requests.size
            assertEquals(SetupPhase.ENROLLED, setup.discardApproval().phase)
            assertEquals(requests, platform.requests.size)
            assertEquals(false, platform.approves())
            assertEquals(null, EnrolledInstallation.of(platform.state)!!.browserName("browser"))

            // The receiver had accepted it, so the browser can finish.
            platform.browserStatus = "paired"
            platform.sessionChange = { it.put("recipients", recipientSession("browser" to platform.browser).getJSONArray("recipients")) }
            assertEquals(SetupPhase.ENROLLED, setup.retry().phase)
            pairing.management.refresh()
            assertEquals(listOf("browser"), pairing.management.status.value.unapprovedBrowserIds)
            assertThrows(UnapprovedRecipientException::class.java) {
                EnrolledInstallation.of(platform.state)!!
                    .publicationRecipients(recipientSession("browser" to platform.browser), synced = true)
            }
            Unit
        }

    @Test
    fun anApprovalDeliveredInTheBackgroundCanStillBeDiscardedAndTheBrowserPairedAgain() =
        runBlocking {
            val platform = Platform()
            val pairing = PhonePairing(platform)
            platform.enroll(pairing.setup)
            assertEquals("nothing to discard", SetupPhase.FAILED, pairing.setup.discardApproval().phase)
            platform.rejection = IOException("Synthetic offline receiver")
            pairing.setup.approve((pairing.setup.preview(platform.approval()) as ScanOutcome.Ready).preview)
            // The screen still offers the discard while a sync delivers the approval.
            platform.rejection = null
            PhonePairing(platform).recovery.recover()
            assertEquals(false, platform.state!!.has("pending"))
            assertEquals(SetupPhase.ENROLLED, pairing.setup.discardApproval().phase)
            assertEquals(false, platform.approves())
            platform.approveAgain(pairing.setup)
        }

    @Test
    fun aSecondBrowserWaitsUntilTheFirstApprovalHasEndedAndNeverLeavesItsKeyBehind() =
        runBlocking {
            val second = ECKeyGenerator(Curve.P_256).keyID("second").generate()
            val platform = Platform()
            val setup = PhonePairing(platform).setup
            platform.approveBrowser(setup)
            platform.statuses["request"] = "approved"
            platform.browserStatus = "pending"
            val sent = platform.sent.size

            suspend fun approveSecond() = setup.approve((setup.preview(platform.approval(second, "second")) as ScanOutcome.Ready).preview)
            platform.background = false
            assertEquals(ScanRefusal.APPROVAL_OPEN, approveSecond().failure?.refusal)
            assertEquals(sent, platform.sent.size)
            assertEquals(listOf(true, false), listOf(platform.approves(), platform.approves("second")))

            platform.expired.add("request")
            assertEquals(SetupPhase.AWAIT_BROWSER, approveSecond().phase)
            assertEquals(listOf(false, true), listOf(platform.approves(), platform.approves("second")))

            // The first one confirmed instead: both stay.
            platform.background = true
            val other = Platform()
            val otherSetup = PhonePairing(other).setup
            other.approveBrowser(otherSetup)
            other.statuses["request"] = "paired"
            other.browserStatus = "pending"
            otherSetup.approve((otherSetup.preview(other.approval(second, "second")) as ScanOutcome.Ready).preview)
            assertEquals(listOf(true, true), listOf(other.approves(), other.approves("second")))
        }

    /** Everything that asks the receiver how the last approval ended. */
    private val approvalChecks: Map<String, suspend (Platform, PhonePairing) -> Unit> =
        mapOf(
            "confirmation" to { platform, pairing -> pairing.confirmation.await(platform.now + 1) },
            "setup" to { platform, pairing ->
                platform.background = false
                pairing.setup.retry()
                platform.background = true
            },
            "sync" to { _, pairing -> pairing.recovery.recover() },
            "browsers" to { _, pairing -> pairing.management.refresh() },
        )

    @Test
    fun anApprovalThatEndsWithoutPairingIsForgottenAndTheBrowserCanBePairedAgain() =
        runBlocking {
            val ends: Map<String, (Platform) -> Unit> =
                mapOf(
                    "expired" to { platform -> platform.pairingRejection = ReceiverOperationRejected(410) },
                    "removed" to { platform -> platform.pairingRejection = ReceiverOperationRejected(404) },
                    "cancelled" to { platform -> platform.browserStatus = "cancelled" },
                )
            for ((end, finish) in ends) {
                for ((asker, ask) in approvalChecks) {
                    val name = "$end, $asker"
                    val platform = Platform()
                    val pairing = PhonePairing(platform)
                    platform.approveBrowser(pairing.setup)
                    assertEquals(name, true, platform.approves())
                    finish(platform)
                    ask(platform, pairing)
                    assertEquals(name, false, platform.approves())
                    platform.pairingRejection = null
                    platform.approveAgain(pairing.setup)
                }
            }
        }

    @Test
    fun anApprovalThatEndsWithoutPairingLetsSyncingResumeOnceAndAConfirmedOneDoesNotNeedTo() =
        runBlocking {
            for ((asker, ask) in approvalChecks) {
                for (paired in listOf(false, true)) {
                    val platform = Platform()
                    val pairing = PhonePairing(platform)
                    platform.approveBrowser(pairing.setup)
                    ask(platform, pairing)
                    assertEquals("still open, $asker", 0, platform.approvalsLapsed)
                    if (paired) platform.browserStatus = "paired" else platform.pairingRejection = ReceiverOperationRejected(410)
                    repeat(2) { ask(platform, pairing) }
                    assertEquals("paired $paired, $asker", if (paired) 0 else 1, platform.approvalsLapsed)
                }
            }
            for (refused in listOf(false, true)) {
                val platform = Platform()
                val pairing = PhonePairing(platform)
                platform.enroll(pairing.setup)
                val preview = (pairing.setup.preview(platform.approval()) as ScanOutcome.Ready).preview
                platform.rejection = ReceiverOperationRejected(if (refused) 409 else 500)
                pairing.setup.approve(preview)
                if (!refused) pairing.setup.discardApproval()
                assertEquals("refused $refused", 1, platform.approvalsLapsed)
            }
        }

    @Test
    fun anApprovalTheBrowserMayStillConfirmStaysAndAConfirmedOneIsKeptForGood() =
        runBlocking {
            val open: Map<String, (Platform) -> Unit> =
                mapOf(
                    "waiting" to {},
                    "unavailable" to { platform -> platform.pairingRejection = ReceiverOperationRejected(503) },
                    "login refused" to { platform -> platform.pairingRejection = ReceiverOperationRejected(401, loginRefused = true) },
                )
            for ((asker, ask) in approvalChecks) {
                val platform = Platform()
                val pairing = PhonePairing(platform)
                platform.approveBrowser(pairing.setup)
                for ((state, apply) in open) {
                    apply(platform)
                    ask(platform, pairing)
                    assertEquals("$state, $asker", true, platform.approves())
                }
                platform.pairingRejection = null
                platform.browserStatus = "paired"
                ask(platform, pairing)
                // A receiver restored from a backup no longer knows the request.
                platform.pairingRejection = ReceiverOperationRejected(404)
                for (check in approvalChecks.values) check(platform, pairing)
                assertEquals("paired, $asker", true, platform.approves())
            }
        }

    @Test
    fun revokingAnotherBrowserEndsAnApprovalUnlessItsBrowserHadConfirmed() =
        runBlocking {
            for (confirmed in listOf(false, true)) {
                for (acknowledged in listOf(false, true)) {
                    val platform = Platform()
                    val pairing = PhonePairing(platform)
                    platform.enroll(pairing.setup)
                    val other = ECKeyGenerator(Curve.P_256).keyID("other").generate()
                    platform.state!!.getJSONObject(PairingProtocol.APPROVED_BROWSERS)
                        .put("other", JSONObject(other.toPublicJWK().toJSONString()))
                    platform.sessionChange = { it.put("recipients", recipientSession("other" to other).getJSONArray("recipients")) }
                    pairing.management.refresh()
                    if (!acknowledged) platform.rejection = IOException("Synthetic offline receiver")
                    pairing.setup.approve((pairing.setup.preview(platform.approval()) as ScanOutcome.Ready).preview)
                    platform.rejection = null
                    if (confirmed) platform.browserStatus = "paired"
                    pairing.management.revoke("other")
                    assertEquals(BrowserManagementReadiness.READY, pairing.management.status.value.readiness)
                    assertEquals("confirmed $confirmed, acknowledged $acknowledged", confirmed, platform.approves())
                    if (!confirmed) platform.approveAgain(pairing.setup)
                }
            }
        }

    @Test
    fun acknowledgementsAreCheckedForEachOperationAndFailedLocalAcknowledgementSavesRetryExactly() =
        runBlocking {
            for (approval in listOf(false, true)) {
                for (diskFailure in listOf(false, true)) {
                    val platform = Platform()
                    val setup = PhonePairing(platform).setup
                    if (approval) platform.enroll(setup)
                    val code = if (approval) platform.approval() else platform.enrollment()
                    val preview = (setup.preview(code) as ScanOutcome.Ready).preview
                    platform.badAcknowledgement = !diskFailure
                    platform.failAcknowledgementSave = diskFailure
                    assertEquals(SetupPhase.FAILED, setup.approve(preview).phase)
                    assertEquals(SetupPhase.PENDING, setup.saved().phase)
                    val first = platform.sent.last()
                    platform.badAcknowledgement = false
                    platform.failAcknowledgementSave = false
                    assertEquals(
                        if (approval) SetupPhase.AWAIT_BROWSER else SetupPhase.ENROLLED,
                        PhonePairing(platform).setup.retry().phase,
                    )
                    assertEquals(first, platform.sent.last())
                }
            }
        }

    @Test
    fun previewConsentRevalidatesLockOriginIdentityAndLiveRequestBeforeSavingApproval() =
        runBlocking {
            for (change in listOf("locked", "origin", "identity", "live", "session")) {
                val platform = Platform()
                val setup = PhonePairing(platform).setup
                platform.enroll(setup)
                val preview = (setup.preview(platform.approval()) as ScanOutcome.Ready).preview
                when (change) {
                    "locked" -> platform.allowed = false
                    "origin" -> platform.state!!.put("origin", "https://other.example.ts.net")
                    "identity" -> platform.state!!.put("installation", "replacement")
                    "live" -> platform.liveChange = { it.put("browserId", "substituted") }
                    "session" -> platform.sessionChange = { it.put("owner", "other") }
                }
                assertEquals(SetupPhase.FAILED, setup.approve(preview).phase)
                assertEquals(1, platform.sent.size)
            }
        }

    @Test
    fun failedPendingWriteCannotTransmitAndConcurrentEnrollmentCannotOverwriteAnIdentity() =
        runBlocking {
            val platform = Platform()
            val first = PhonePairing(platform).setup
            val second = PhonePairing(platform).setup
            val a = (first.preview(platform.enrollment()) as ScanOutcome.Ready).preview
            val b = (second.preview(platform.enrollment()) as ScanOutcome.Ready).preview
            platform.failPendingSave = true
            assertEquals(SetupPhase.FAILED, first.approve(a).phase)
            assertTrue(platform.sent.isEmpty())
            platform.failPendingSave = false
            val saved = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            platform.afterSave = {
                saved.complete(Unit)
                release.await()
            }
            val enrolling = async { first.approve(a) }
            saved.await()
            val competing = async(start = CoroutineStart.UNDISPATCHED) { second.approve(b) }
            assertTrue(!competing.isCompleted)
            release.complete(Unit)
            assertEquals(SetupPhase.ENROLLED, enrolling.await().phase)
            assertEquals(SetupPhase.FAILED, competing.await().phase)
            assertEquals(1, platform.sent.size)
        }

    @Test
    fun cancellationAfterPendingSaveOrTransmissionPropagatesAndKeepsSavedApproval() =
        runBlocking {
            for (duringTransmission in listOf(false, true)) {
                val platform = Platform()
                val setup = PhonePairing(platform).setup
                platform.enroll(setup)
                val preview = (setup.preview(platform.approval()) as ScanOutcome.Ready).preview
                val reached = CompletableDeferred<Unit>()
                val suspendOperation: suspend () -> Unit = {
                    reached.complete(Unit)
                    awaitCancellation()
                }
                if (duringTransmission) platform.afterTransmission = suspendOperation else platform.afterSave = suspendOperation
                val operation = launch { setup.approve(preview) }
                reached.await()
                operation.cancelAndJoin()
                assertTrue(operation.isCancelled)
                assertEquals(SetupPhase.PENDING, PhonePairing(platform).setup.saved().phase)
                platform.afterSave = {}
                platform.afterTransmission = {}
                assertEquals(SetupPhase.AWAIT_BROWSER, PhonePairing(platform).setup.retry().phase)
                assertEquals(0, platform.invalidations)
            }
        }

    @Test
    fun enrollmentSurvivesLostAcknowledgementAndRetriesSavedBytesAfterCodeExpiryAndRecreation() =
        runBlocking {
            val platform = Platform()
            val setup = PhonePairing(platform).setup
            val preview = (setup.preview(platform.enrollment()) as ScanOutcome.Ready).preview
            platform.loseAcknowledgement = true
            assertEquals(SetupPhase.FAILED, setup.approve(preview).phase)
            assertEquals(SetupPhase.PENDING, PhonePairing(platform).setup.saved().phase)
            val first = platform.sent.single()
            assertTrue(JWSObject.parse(first).verify(ECDSAVerifier(platform.phone.toECPublicKey())))
            platform.now += 700_000
            platform.loseAcknowledgement = false
            val recreated = PhonePairing(platform).setup
            assertEquals(SetupPhase.ENROLLED, recreated.retry().phase)
            assertEquals(listOf(first, first), platform.sent)
            assertEquals(0, platform.invalidations)
        }

    internal open class Platform : PhonePairingPlatform {
        val origin = "https://skylab.example.ts.net"
        val phone = ECKeyGenerator(Curve.P_256).keyID("phone").generate()
        val browser = ECKeyGenerator(Curve.P_256).keyID("browser").generate()
        var state: JSONObject? = null
        var now = 1_000_000L

        /** The owner ID that enrollment and pairing codes name. */
        var codeOwner = "owner"

        /** The QR's suggested browser name; null leaves it out. */
        var description: Any? = null
        var allowed = true

        /** False as for Android's setup screen, which has the owner's consent and nothing else. */
        var background = true
        var loseAcknowledgement = false
        var rejection: Exception? = null
        var browserStatus = "pending"
        var badAcknowledgement = false
        var failPendingSave = false
        var failAcknowledgementSave = false
        var afterSave: suspend () -> Unit = {}
        var afterTransmission: suspend () -> Unit = {}
        var liveChange: (JSONObject) -> Unit = {}
        var pairingRejection: Exception? = null
        var onPause: () -> Unit = {}
        val pauses = mutableListOf<Long>()
        var sessionChange: (JSONObject) -> Unit = {}
        private val codes = mutableMapOf<String, JSONObject>()

        /** Pairing requests that are over at the receiver, by ID: it answers 410. */
        val expired = mutableSetOf<String>()

        /** The status of the requests other than the last one scanned. */
        val statuses = mutableMapOf<String, String>()
        var invalidations = 0
        var enrollments = 0
        var approvalsFinished = 0
        var approvalsLapsed = 0
        val sent = mutableListOf<String>()
        val requests = mutableListOf<String>()

        suspend fun enroll(setup: PhoneSetup) {
            val preview = (setup.preview(enrollment()) as ScanOutcome.Ready).preview
            assertEquals(SetupPhase.ENROLLED, setup.approve(preview).phase)
        }

        suspend fun approveBrowser(setup: PhoneSetup) {
            enroll(setup)
            val preview = (setup.preview(approval()) as ScanOutcome.Ready).preview
            assertEquals(SetupPhase.AWAIT_BROWSER, setup.approve(preview).phase)
        }

        /** Whether the phone would sync to the browser with the key it showed. */
        fun approves(browserId: String = "browser") = state!!.getJSONObject(PairingProtocol.APPROVED_BROWSERS).has(browserId)

        /** Scans the same browser's code again and approves it, as after an attempt that failed. */
        suspend fun approveAgain(setup: PhoneSetup) {
            browserStatus = "pending"
            val preview = (setup.preview(approval()) as ScanOutcome.Ready).preview
            assertEquals(SetupPhase.AWAIT_BROWSER, setup.approve(preview).phase)
            assertEquals(true, approves())
        }

        fun approval(
            key: ECKey = browser,
            requestId: String = "request",
        ): String {
            val code =
                JSONObject().put("protocol", PairingProtocol.VERSION).put("type", "pair-browser")
                    .put("owner", codeOwner).put("origin", origin).put("installation", state!!.getString("installation"))
                    .put("browserId", key.keyID).put("requestId", requestId)
                    .put("publicKey", JSONObject(key.toPublicJWK().toJSONString())).put("secret", "s".repeat(43))
                    .put("commitment", PairingProtocol.digest("s".repeat(43)))
                    .put("confirmationCommitment", PairingProtocol.digest("c".repeat(43))).put("expiresAt", now + 300_000)
            codes[requestId] = JSONObject(code.toString())
            description?.let { code.put("description", it) }
            return code.toString()
        }

        /** The approval's proof, decrypted with the browser's key. */
        fun proof(command: JSONObject): JSONObject {
            val jwe = JSONObject(command.getString("proof"))
            val encrypted =
                JWEObject.parse(
                    listOf(
                        jwe.getString("protected"),
                        jwe.getJSONArray("recipients").getJSONObject(0).getString("encrypted_key"),
                        jwe.getString("iv"),
                        jwe.getString("ciphertext"),
                        jwe.getString("tag"),
                    ).joinToString("."),
                )
            encrypted.decrypt(ECDHDecrypter(browser.toECPrivateKey()))
            return JSONObject(encrypted.payload.toString())
        }

        fun enrollment() =
            JSONObject().put("protocol", PairingProtocol.VERSION).put("type", "enroll-phone")
                .put("owner", codeOwner).put("origin", origin).put("token", "t".repeat(43))
                .put("expiresAt", now + 600_000).toString()

        override fun requireConsent() = check(allowed)

        override fun authorized() = allowed && background

        override fun now() = now

        override suspend fun read() = state?.let { JSONObject(it.toString()) }

        override suspend fun save(state: JSONObject) {
            if (failPendingSave && state.has("pending")) error("Synthetic disk failure")
            if (failAcknowledgementSave && !state.has("pending")) error("Synthetic disk failure")
            this.state = JSONObject(state.toString())
            afterSave()
        }

        override suspend fun createSigningKey(installation: String): JSONObject = JSONObject(phone.toPublicJWK().toJSONString())

        override suspend fun prepareReset(state: JSONObject) {}

        override suspend fun enrolled() {
            enrollments++
        }

        override suspend fun approvalFinished() {
            approvalsFinished++
        }

        override suspend fun approvalLapsed() {
            approvalsLapsed++
        }

        override suspend fun sign(command: JSONObject) = PairingProtocol.sign(command, phone.toECPrivateKey())

        override suspend fun changed() {
            invalidations++
        }

        override suspend fun pause(millis: Long) {
            pauses.add(millis)
            now += millis
            onPause()
        }

        override suspend fun call(
            state: JSONObject,
            path: String,
            body: JSONObject?,
        ): JSONObject {
            requests.add(path)
            if (path.endsWith("/session")) {
                return JSONObject().put("protocol", PairingProtocol.VERSION).put("owner", "owner").put("origin", origin)
                    .put(
                        "phone",
                        JSONObject().put("installation", this.state!!.getString("installation"))
                            .put("publicKey", JSONObject(phone.toPublicJWK().toJSONString())).put("sequence", 7).put("epoch", 4),
                    ).put("recipients", JSONArray()).also(sessionChange)
            }
            if (path.contains("/pairings/")) {
                pairingRejection?.let { throw it }
                val id = path.substringAfterLast('/')
                if (id in expired) throw ReceiverOperationRejected(410)
                val code = codes[id] ?: throw ReceiverOperationRejected(404)
                return JSONObject(code.toString()).put("status", statuses[id] ?: browserStatus).put("serverNow", now).also(liveChange)
            }
            if (path.endsWith("/revocations")) {
                // As the receiver does: an approval the browser has not confirmed ends with any revocation.
                if (browserStatus == "approved") browserStatus = "cancelled"
                val jws = body!!.getString("jws")
                return JSONObject().put("jws", jws).put("browserId", state.getJSONObject("revocation").getString("browserId"))
            }
            check(this.state?.has("pending") == true)
            sent.add(body!!.getString("jws"))
            rejection?.let { throw it }
            if (path.endsWith("/approvals")) browserStatus = "approved"
            afterTransmission()
            if (loseAcknowledgement) error("Lost acknowledgement containing secret details")
            if (path.endsWith("/approvals")) {
                return JSONObject().put("requestId", if (badAcknowledgement) "other" else state.getString("lastRequest"))
            }
            return JSONObject().put(
                "phone",
                JSONObject().put("installation", if (badAcknowledgement) "other" else state.getString("installation"))
                    .put("publicKey", state.getJSONObject("publicKey")),
            )
        }
    }
}
