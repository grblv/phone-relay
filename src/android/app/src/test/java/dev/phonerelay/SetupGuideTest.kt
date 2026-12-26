package dev.phonerelay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Which step the guide is on, and what each step says and offers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SetupGuideTest {
    private val context = RuntimeEnvironment.getApplication()
    private val origin = "https://skylab.example.ts.net"

    private fun SetupPage.said() = text!!(context)

    private fun SetupPage.problem() = problem?.invoke(context)

    @Test
    fun theGuideIsOnTheFirstStepThePhoneHasNotFinished() {
        val enrolled = SetupStatus(SetupPhase.ENROLLED, origin)
        assertEquals(SetupStep.ENROLL, setupStep(SetupStatus(SetupPhase.EMPTY), paired = false, appsReviewed = false, access = false))
        val unconfirmed = SetupStatus(SetupPhase.PENDING, origin, enrolling = true)
        assertEquals(SetupStep.ENROLL, setupStep(unconfirmed, paired = false, appsReviewed = true, access = true))
        assertEquals(SetupStep.PAIR, setupStep(enrolled, paired = false, appsReviewed = false, access = false))
        assertEquals(
            SetupStep.PAIR,
            setupStep(SetupStatus(SetupPhase.AWAIT_BROWSER, origin), paired = false, appsReviewed = true, access = true),
        )
        assertEquals(SetupStep.PAIR, setupStep(SetupStatus(SetupPhase.PENDING, origin), paired = false, appsReviewed = true, access = true))
        // The pairing just confirmed, before mirroring has noticed it.
        assertEquals(
            SetupStep.APPS,
            setupStep(SetupStatus(SetupPhase.PAIRED, origin), paired = false, appsReviewed = false, access = false),
        )
        assertEquals(SetupStep.APPS, setupStep(enrolled, paired = true, appsReviewed = false, access = false))
        assertEquals(SetupStep.ACCESS, setupStep(enrolled, paired = true, appsReviewed = true, access = false))
        assertEquals(SetupStep.SYNC, setupStep(enrolled, paired = true, appsReviewed = true, access = true))
    }

    @Test
    fun enrollingOffersAScanAndThenTheWayOutOfAnEnrollmentThatDidNotFinish() {
        val ready = enrollPage(SetupStatus(SetupPhase.EMPTY), PhoneResetStatus.NONE)
        assertEquals(SetupButton.SCAN, ready.primary)
        assertNull(ready.secondary)
        assertNull(ready.problem())

        val offline = SetupStatus(SetupPhase.PENDING, origin, enrolling = true, failure = SetupFailure(reason = "timeout"))
        val unreached = enrollPage(offline, PhoneResetStatus.NONE)
        assertTrue(unreached.problem(), unreached.problem()!!.contains("timeout"))
        assertEquals(SetupButton.RETRY, unreached.primary)
        assertEquals(SetupButton.SET_UP_AGAIN, unreached.secondary)

        val refused = enrollPage(offline.copy(failure = SetupFailure(refused = true)), PhoneResetStatus.NONE)
        assertEquals("Your receiver refused the enrollment code. It may have expired or been replaced.", refused.problem())
        assertEquals(SetupButton.SET_UP_AGAIN, refused.primary)
        assertNull(refused.secondary)
    }

    @Test
    fun enrollingWaitsWhileTheReceiverHasNotConfirmedAnEarlierReset() {
        for (reset in listOf(PhoneResetStatus.PENDING, PhoneResetStatus.FAILED, PhoneResetStatus.LOCAL_FAILED)) {
            val page = enrollPage(SetupStatus(SetupPhase.EMPTY), reset)
            assertEquals(context.getString(reset.messageResource!!), page.problem())
            assertEquals(SetupButton.RETRY, page.primary)
            // What is left on this phone itself has to go first.
            assertEquals(if (reset == PhoneResetStatus.LOCAL_FAILED) null else SetupButton.SET_UP_ANYWAY, page.secondary)
        }
        // Nothing is left to send, so the phone can enroll.
        assertEquals(SetupButton.SCAN, enrollPage(SetupStatus(SetupPhase.EMPTY), PhoneResetStatus.UNAVAILABLE).primary)
    }

    @Test
    fun pairingNamesTheDashboardAddressAndWaitsWithoutAButton() {
        val ready = pairPage(SetupStatus(SetupPhase.ENROLLED, origin), enrollmentLost = false)
        assertTrue(ready.said(), ready.said().contains(origin) && ready.said().contains("Pair this browser"))
        assertEquals(SetupButton.SCAN, ready.primary)

        val waiting = pairPage(SetupStatus(SetupPhase.AWAIT_BROWSER, origin), enrollmentLost = false)
        assertEquals("Approved. Waiting for the browser to confirm…", waiting.said())
        assertNull(waiting.primary)
        assertNull(waiting.secondary)
    }

    @Test
    fun anApprovalTheReceiverNeverAcknowledgedCanBeRetriedOrDiscarded() {
        val stuck = pairPage(SetupStatus(SetupPhase.PENDING, origin), enrollmentLost = false)
        assertEquals(SetupButton.RETRY, stuck.primary)
        assertEquals(SetupButton.DISCARD, stuck.secondary)
        assertEquals("Your receiver hasn’t confirmed this approval.", stuck.problem())
    }

    @Test
    fun pairingOnAPhoneTheReceiverNoLongerKnowsOffersSettingItUpAgain() {
        val lost = pairPage(SetupStatus(SetupPhase.ENROLLED, origin), enrollmentLost = true)
        assertEquals(SetupButton.SET_UP_AGAIN, lost.primary)
        assertEquals("Your receiver no longer recognizes this phone.", lost.problem())
    }

    @Test
    fun everyRefusedCodeHasItsOwnExplanation() {
        val said =
            ScanRefusal.entries.map {
                pairPage(SetupStatus(SetupPhase.ENROLLED, origin, failure = SetupFailure(refusal = it)), enrollmentLost = false).problem()
            }
        assertEquals(ScanRefusal.entries.size, said.filterNotNull().toSet().size)
    }

    @Test
    fun aRefusedTailscaleLoginSaysSoInsteadOfBlamingTheCode() {
        val status = SetupStatus(SetupPhase.PENDING, origin, enrolling = true, failure = SetupFailure(loginRefused = true))
        val page = enrollPage(status, PhoneResetStatus.NONE)
        assertEquals(
            "Your receiver refused this phone’s Tailscale login. Sign in to Tailscale with your own account, then try again.",
            page.problem(),
        )
        assertEquals(SetupButton.RETRY, page.primary)
    }

    @Test
    fun notificationAccessExplainsRestrictedSettingsOnlyAfterComingBackWithoutItOnAnAndroidThatHasThem() {
        assertNull(accessPage(cameBack = false, sdk = 36).problem())
        assertNull(accessPage(cameBack = true, sdk = 32).problem())
        val blocked = accessPage(cameBack = true, sdk = 34)
        assertTrue(blocked.problem()!!.contains("Allow restricted settings"))
        assertEquals(SetupButton.OPEN_ACCESS, blocked.primary)
        assertEquals(SetupButton.OPEN_APP_INFO, blocked.secondary)
    }

    @Test
    fun onAndroid13RestrictedSettingsAreReachedThroughTheAppList() {
        val blocked = accessPage(cameBack = true, sdk = 33)
        assertEquals(
            "If Android blocked it, open Android’s app list, choose Phone Relay, " +
                "then Allow restricted settings in the ⋮ menu. Then try again.",
            blocked.problem(),
        )
        assertEquals(SetupButton.OPEN_ACCESS, blocked.primary)
        assertEquals("Open app list", context.getString(blocked.secondary!!.label))
    }

    @Test
    fun theFirstSyncShowsAFailureWithItsReasonAndAWayHome() {
        val working =
            listOf(
                MirroringReadiness.AWAITING_SYNC,
                MirroringReadiness.AWAITING_LISTENER,
                // Not caught up with the steps just finished.
                MirroringReadiness.ACCESS_REQUIRED,
                MirroringReadiness.PAIRING_REQUIRED,
                MirroringReadiness.STOPPED,
            )
        for (readiness in working) {
            val page = syncPage(MirroringStatus(readiness), slow = false)
            assertNull("$readiness", page.problem())
            assertNull("$readiness", page.primary)
            assertNull("$readiness", page.secondary)
        }
        val failures =
            listOf(
                MirroringReadiness.FAILED,
                MirroringReadiness.CREDENTIALS_REJECTED,
                MirroringReadiness.UNAPPROVED_RECIPIENT,
                MirroringReadiness.PAYLOAD_TOO_LARGE,
            )
        for (readiness in failures) {
            val page = syncPage(MirroringStatus(readiness), slow = false)
            // Nothing is being sent any more, so the step stops saying so.
            assertNull("$readiness", page.text)
            assertEquals("$readiness", context.getString(readiness.messageResource), page.problem())
            assertEquals("$readiness", SetupButton.RETRY, page.primary)
            assertEquals("$readiness", SetupButton.GO_HOME, page.secondary)
        }
        val failed = syncPage(MirroringStatus(MirroringReadiness.FAILED, failure = "timeout"), slow = false)
        assertTrue(failed.problem()!!.contains("timeout"))
    }

    @Test
    fun aFirstSyncThatTakesLongCanBeLeftRunning() {
        val page = syncPage(MirroringStatus(MirroringReadiness.AWAITING_LISTENER), slow = true)
        assertEquals(SetupButton.GO_HOME, page.secondary)
    }
}
