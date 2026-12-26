package dev.phonerelay

import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RegistrationCheckerTest {
    @Test
    fun everyCheckConfirmsTheEnrollmentWithTheReceiver() =
        runBlocking {
            val fixture = Fixture()

            assertEquals(ConnectionStatus.Registered, fixture.checker.check(ConnectionCheck.APP_OPEN))
            assertEquals(ConnectionStatus.Registered, fixture.checker.check(ConnectionCheck.PERIODIC))
            assertEquals(listOf("owner", "owner"), fixture.gateway.confirmations)
        }

    @Test
    fun aPhoneThatWasNeverSetUpIsNotEnrolledWithoutAPromptOrAReceiverCall() =
        runBlocking {
            val fixture = Fixture()
            fixture.gateway.owner = null

            assertEquals(ConnectionStatus.NotEnrolled, fixture.checker.check(ConnectionCheck.PERIODIC))
            assertTrue(fixture.alerts.shown.isEmpty())
            assertTrue(fixture.gateway.confirmations.isEmpty())
            assertFalse(fixture.checker.connected)
        }

    @Test
    fun theFirstCheckAfterEnrollmentLearnsTheOwnerAndConfirmsIt() =
        runBlocking {
            val fixture = Fixture()
            fixture.gateway.owner = null
            fixture.checker.check(ConnectionCheck.APP_OPEN)
            fixture.gateway.owner = "owner"

            assertEquals(ConnectionStatus.Registered, fixture.checker.check(ConnectionCheck.UPDATE))
            assertTrue(fixture.checker.connected)
            assertEquals(listOf("owner"), fixture.gateway.confirmations)
        }

    @Test
    fun backgroundChecksPromptOnceWhenAnEnrolledPhoneLosesItsSetUp() =
        runBlocking {
            val fixture = Fixture()
            fixture.checker.check(ConnectionCheck.APP_OPEN)
            fixture.gateway.owner = null

            val result = fixture.checker.check(ConnectionCheck.PERIODIC)
            fixture.checker.check(ConnectionCheck.PERIODIC)
            RegistrationChecker(fixture.gateway, fixture.store, fixture.alerts).check(ConnectionCheck.PERIODIC)

            assertTrue((result as ConnectionStatus.Failed).problem.requiresSetup)
            assertFalse(result.problem.retryable)
            assertEquals(1, fixture.alerts.shown.size)
            assertTrue(fixture.alerts.shown.single().requiresSetup)
        }

    @Test
    fun aReceiverThatNoLongerHoldsThisPhonePromptsToSetUpAgain() =
        runBlocking {
            val fixture = Fixture()
            fixture.checker.check(ConnectionCheck.APP_OPEN)
            fixture.gateway.confirmFailure = ConnectionCheckException(setUpLostProblem)

            assertEquals(ConnectionStatus.Failed(setUpLostProblem), fixture.checker.check(ConnectionCheck.PERIODIC))
            assertEquals(listOf(setUpLostProblem), fixture.alerts.shown)
        }

    @Test
    fun aPhoneTheReceiverNoLongerKnowsKeepsSayingSoDuringEachCheckAndPromptsOnce() =
        runBlocking {
            val fixture = Fixture()
            fixture.gateway.confirmFailure = ConnectionCheckException(setUpLostProblem)
            fixture.checker.check(ConnectionCheck.PERIODIC)
            val during = mutableListOf<ConnectionStatus>()
            fixture.gateway.beforeConfirm = { during += fixture.checker.status.value }

            fixture.checker.check(ConnectionCheck.APP_OPEN)
            assertEquals(setUpLostProblem, fixture.alerts.active)
            fixture.checker.check(ConnectionCheck.PERIODIC)
            assertEquals(1, fixture.alerts.shown.size)
            assertEquals(List(2) { ConnectionStatus.Failed(setUpLostProblem) }, during)

            fixture.gateway.confirmFailure = null
            assertEquals(ConnectionStatus.Registered, fixture.checker.check(ConnectionCheck.APP_OPEN))
            assertNull(fixture.alerts.active)
        }

    @Test
    fun settingUpAgainClearsThePromptAndStartsANewEpisode() =
        runBlocking {
            val fixture = Fixture()
            fixture.checker.check(ConnectionCheck.APP_OPEN)
            fixture.gateway.owner = null
            fixture.checker.check(ConnectionCheck.PERIODIC)
            fixture.gateway.owner = "owner"
            fixture.gateway.beforeConfirm = {
                assertEquals(ConnectionStatus.Unregistered, fixture.checker.status.value)
            }

            assertEquals(ConnectionStatus.Registered, fixture.checker.check(ConnectionCheck.APP_OPEN))
            assertNull(fixture.alerts.active)
            fixture.gateway.owner = null
            fixture.checker.check(ConnectionCheck.PERIODIC)
            assertEquals(2, fixture.alerts.shown.size)
        }

    @Test
    fun temporaryNetworkFailuresDoNotAlert() =
        runBlocking {
            val fixture = Fixture()
            val problem = ConnectionProblem("Network unavailable", false, true)
            fixture.gateway.confirmFailure = ConnectionCheckException(problem)

            assertEquals(ConnectionStatus.Failed(problem), fixture.checker.check(ConnectionCheck.PERIODIC))
            assertTrue(fixture.alerts.shown.isEmpty())
        }

    @Test
    fun aCheckThatCannotReadTheEnrollmentFailsRetryablyWithoutAlerting() =
        runBlocking {
            val fixture = Fixture()
            fixture.gateway.ownerFailure = IllegalStateException("Synthetic storage failure")

            val status = fixture.checker.check(ConnectionCheck.PERIODIC)
            assertTrue(status is ConnectionStatus.Failed && status.problem.retryable && !status.problem.requiresSetup)
            assertTrue(fixture.alerts.shown.isEmpty())
            assertTrue(fixture.gateway.confirmations.isEmpty())
        }

    @Test(timeout = 5_000)
    fun disconnectingSuppressesAnInFlightBackgroundFailure() =
        runBlocking {
            val fixture = Fixture()
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            fixture.gateway.beforeConfirm = {
                entered.complete(Unit)
                finish.await()
            }
            fixture.gateway.confirmFailure = ConnectionCheckException(ConnectionProblem("Refused", false, false))
            val check = async { fixture.checker.check(ConnectionCheck.PERIODIC) }
            entered.await()

            fixture.checker.forget()
            fixture.gateway.owner = null
            finish.complete(Unit)

            assertEquals(ConnectionStatus.NotEnrolled, check.await())
            assertEquals(ConnectionStatus.NotEnrolled, fixture.checker.check(ConnectionCheck.PERIODIC))
            assertTrue(fixture.alerts.shown.isEmpty())
        }

    @Test
    fun aConfirmedEnrollmentSurvivesProcessRecreation() =
        runBlocking {
            val fixture = Fixture()
            fixture.checker.check(ConnectionCheck.APP_OPEN)
            val restarted = RegistrationChecker(fixture.gateway, fixture.store, fixture.alerts)

            assertEquals(ConnectionStatus.Registered, restarted.status.value)
        }

    @Test
    fun aDifferentOwnerCannotReuseAnotherOwnersConfirmation() =
        runBlocking {
            val fixture = Fixture()
            fixture.checker.check(ConnectionCheck.APP_OPEN)
            fixture.gateway.owner = "other-owner"
            fixture.gateway.beforeConfirm = {
                assertEquals(ConnectionStatus.Unregistered, fixture.checker.status.value)
            }

            assertEquals(ConnectionStatus.Registered, fixture.checker.check(ConnectionCheck.APP_OPEN))
            assertEquals(listOf("owner", "other-owner"), fixture.gateway.confirmations)
        }

    @Test
    fun failedConfirmationsAreRetriedOnTheNextCheck() =
        runBlocking {
            val fixture = Fixture()
            fixture.gateway.confirmFailure = ConnectionCheckException(ConnectionProblem("Request timed out", false, true))
            val first = fixture.checker.check(ConnectionCheck.APP_OPEN)
            fixture.gateway.confirmFailure = null

            assertTrue((first as ConnectionStatus.Failed).problem.retryable)
            assertEquals(ConnectionStatus.Registered, fixture.checker.check(ConnectionCheck.UPDATE))
            assertEquals(listOf("owner", "owner"), fixture.gateway.confirmations)
            assertTrue(fixture.alerts.shown.isEmpty())
        }

    @Test
    fun blockedNotificationsRetainTheReasonAndCanBeShownLater() =
        runBlocking {
            val fixture = Fixture()
            fixture.checker.check(ConnectionCheck.APP_OPEN)
            fixture.gateway.owner = null
            fixture.alerts.canShow = false
            val failed = fixture.checker.check(ConnectionCheck.PERIODIC)
            val restarted = RegistrationChecker(fixture.gateway, fixture.store, fixture.alerts)

            assertEquals(failed, restarted.status.value)
            assertTrue(fixture.alerts.shown.isEmpty())
            fixture.alerts.canShow = true
            restarted.check(ConnectionCheck.PERIODIC)
            assertEquals(1, fixture.alerts.shown.size)
        }

    @Test
    fun foregroundFailuresWaitForTheBackgroundCheckBeforeNotifying() =
        runBlocking {
            val fixture = Fixture()
            fixture.checker.check(ConnectionCheck.APP_OPEN)
            fixture.gateway.confirmFailure = ConnectionCheckException(ConnectionProblem("Refused", false, false))
            fixture.checker.check(ConnectionCheck.APP_OPEN)
            assertTrue(fixture.alerts.shown.isEmpty())

            fixture.checker.check(ConnectionCheck.PERIODIC)
            fixture.checker.check(ConnectionCheck.PERIODIC)
            assertEquals(1, fixture.alerts.shown.size)
        }

    @Test(timeout = 5_000)
    fun concurrentForegroundAndPeriodicChecksRunOneAtATime() =
        runBlocking {
            val fixture = Fixture()
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            fixture.gateway.beforeConfirm = {
                entered.complete(Unit)
                finish.await()
            }
            val first = async { fixture.checker.check(ConnectionCheck.APP_OPEN) }
            entered.await()
            val second = async { fixture.checker.check(ConnectionCheck.PERIODIC) }
            yield()

            assertTrue(fixture.gateway.confirmations.isEmpty())
            finish.complete(Unit)
            assertEquals(ConnectionStatus.Registered, first.await())
            assertEquals(ConnectionStatus.Registered, second.await())
            assertEquals(listOf("owner", "owner"), fixture.gateway.confirmations)
        }

    @Test(timeout = 5_000)
    fun aConfirmationFinishingAfterDisconnectCannotAcknowledgeTheOldEnrollment() =
        runBlocking {
            val fixture = Fixture()
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            fixture.gateway.beforeConfirm = {
                entered.complete(Unit)
                finish.await()
            }
            val check = async { fixture.checker.check(ConnectionCheck.APP_OPEN) }
            entered.await()
            fixture.checker.forget()
            finish.complete(Unit)

            assertEquals(ConnectionStatus.NotEnrolled, check.await())
            assertEquals(ConnectionStatus.NotEnrolled, fixture.checker.status.value)
            fixture.gateway.beforeConfirm = null
            assertEquals(ConnectionStatus.Registered, fixture.checker.check(ConnectionCheck.APP_OPEN))
            assertEquals(2, fixture.gateway.confirmations.size)
            assertTrue(fixture.alerts.shown.isEmpty())
        }

    @Test
    fun disconnectingClearsAnExistingAlertAndStopsTracking() =
        runBlocking {
            val fixture = Fixture()
            fixture.checker.check(ConnectionCheck.APP_OPEN)
            fixture.gateway.owner = null
            fixture.checker.check(ConnectionCheck.PERIODIC)

            fixture.checker.forget()

            assertNull(fixture.alerts.active)
            assertFalse(fixture.checker.connected)
            assertEquals(ConnectionStatus.NotEnrolled, fixture.checker.status.value)
            assertEquals(ConnectionStatus.NotEnrolled, fixture.checker.check(ConnectionCheck.PERIODIC))
            assertEquals(1, fixture.alerts.shown.size)
        }

    @Test(timeout = 5_000)
    fun cancellationDoesNotTurnIntoAFailureOrNotification() =
        runBlocking {
            val fixture = Fixture()
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            fixture.gateway.beforeConfirm = {
                entered.complete(Unit)
                finish.await()
            }
            val check = async { fixture.checker.check(ConnectionCheck.PERIODIC) }
            entered.await()

            check.cancelAndJoin()

            assertTrue(check.isCancelled)
            assertTrue(fixture.alerts.shown.isEmpty())
            assertTrue(fixture.gateway.confirmations.isEmpty())
            assertTrue(fixture.checker.connected)
        }

    @Test
    fun permanentFailuresAskForAttentionWithoutAskingToSetUpAgain() =
        runBlocking {
            val fixture = Fixture()
            val problem = ConnectionProblem("Synthetic permanent failure", false, false)
            fixture.gateway.confirmFailure = ConnectionCheckException(problem)

            assertEquals(ConnectionStatus.Failed(problem), fixture.checker.check(ConnectionCheck.PERIODIC))
            assertEquals(listOf(problem), fixture.alerts.shown)
            assertFalse(fixture.alerts.shown.single().requiresSetup)
        }

    @Test
    fun aNetworkInterruptionDoesNotRestartAnUnresolvedNotificationEpisode() =
        runBlocking {
            val fixture = Fixture()
            val refused = ConnectionCheckException(ConnectionProblem("Synthetic permanent failure", false, false))
            fixture.gateway.confirmFailure = refused
            fixture.checker.check(ConnectionCheck.PERIODIC)
            fixture.gateway.confirmFailure = ConnectionCheckException(ConnectionProblem("Network unavailable", false, true))
            fixture.checker.check(ConnectionCheck.PERIODIC)
            fixture.gateway.confirmFailure = refused
            fixture.checker.check(ConnectionCheck.PERIODIC)

            assertEquals(1, fixture.alerts.shown.size)
        }

    @Test
    fun aSessionNamingThisInstallationConfirmsTheEnrollment() {
        val (identity, session) = enrolledSession()

        requireEnrolled(EnrolledInstallation.of(identity)!!, session)
    }

    @Test
    fun aSessionWithAnotherPhoneOrNoneAsksToSetUpAgain() {
        val (identity, session) = enrolledSession()
        val other = JSONObject(ECKeyGenerator(Curve.P_256).keyID("other-phone").generate().toPublicJWK().toJSONString())
        for (changed in listOf(
            JSONObject(session.toString()).put("phone", JSONObject.NULL),
            JSONObject(session.toString()).put("phone", session.getJSONObject("phone").put("installation", "other-phone")),
            JSONObject(session.toString()).put("phone", JSONObject(session.getJSONObject("phone").toString()).put("publicKey", other)),
            JSONObject(session.toString()).put("owner", "other-owner"),
        )) {
            val failure =
                assertThrows(ConnectionCheckException::class.java) { requireEnrolled(EnrolledInstallation.of(identity)!!, changed) }
            assertEquals(setUpLostProblem, failure.problem)
        }
    }

    private fun enrolledSession(): Pair<JSONObject, JSONObject> {
        val key = JSONObject(ECKeyGenerator(Curve.P_256).keyID("test-phone").generate().toPublicJWK().toJSONString())
        val origin = "https://receiver.example.ts.net"
        val identity =
            JSONObject().put("origin", origin).put("owner", "owner").put("installation", "test-phone").put("publicKey", key)
                .put("enrolled", true)
        val session =
            JSONObject().put("protocol", PairingProtocol.VERSION).put("origin", origin).put("owner", "owner")
                .put("phone", JSONObject().put("installation", "test-phone").put("publicKey", JSONObject(key.toString())))
        return identity to session
    }

    private class Fixture {
        val gateway = FakeGateway()
        val store = MemoryStore()
        val alerts = FakeAlerts()
        val checker = RegistrationChecker(gateway, store, alerts)
    }

    private class FakeGateway : RegistrationGateway {
        /** The enrolled installation's owner ID; null before enrollment or after a reset deletes the identity. */
        var owner: String? = "owner"
        var ownerFailure: Exception? = null

        /** Owners the receiver was asked to confirm, oldest first, including refused ones. */
        val confirmations = mutableListOf<String>()
        var beforeConfirm: (suspend () -> Unit)? = null
        var confirmFailure: Exception? = null

        override suspend fun currentOwner(): String? {
            ownerFailure?.let { throw it }
            return owner
        }

        override suspend fun confirm(owner: String) {
            beforeConfirm?.invoke()
            confirmations += owner
            confirmFailure?.let { throw it }
        }
    }

    private class MemoryStore : RegistrationCheckStore {
        private var state = RegistrationCheckState()

        override fun read(): RegistrationCheckState = state

        override fun update(change: (RegistrationCheckState) -> RegistrationCheckState): RegistrationCheckState {
            state = change(state)
            return state
        }
    }

    private class FakeAlerts : ConnectionAlerts {
        val shown = mutableListOf<ConnectionProblem>()
        var active: ConnectionProblem? = null
        var canShow = true

        override fun show(problem: ConnectionProblem): Boolean {
            if (!canShow) return false
            shown += problem
            active = problem
            return true
        }

        override fun clear() {
            active = null
        }
    }
}
