package dev.phonerelay

import dev.phonerelay.HopState.ACTION
import dev.phonerelay.HopState.FAILED
import dev.phonerelay.HopState.OFF
import dev.phonerelay.HopState.OK
import dev.phonerelay.HopState.UNKNOWN
import dev.phonerelay.HopState.WAITING
import org.junit.Assert.assertEquals
import org.junit.Test

/** The relay row on the home screen: which part of this phone → receiver → browsers a status is about. */
class RelayHopsTest {
    private val setUpAgain = ConnectionStatus.Failed(ConnectionProblem("Enroll again", requiresSetup = true, retryable = false))
    private val unreachable = ConnectionStatus.Failed(ConnectionProblem("HTTP 502", requiresSetup = false, retryable = true))
    private val connections =
        listOf(ConnectionStatus.Registered, ConnectionStatus.Unregistered, ConnectionStatus.NotEnrolled, setUpAgain, unreachable)

    private fun hops(
        readiness: MirroringReadiness,
        connection: ConnectionStatus = ConnectionStatus.Registered,
        checkFailure: String? = null,
        reset: PhoneResetStatus = PhoneResetStatus.NONE,
    ) = relayHops(connection, checkFailure, readiness, reset)

    @Test
    fun aConnectedPhoneThatJustSyncedShowsEveryPartFine() {
        assertEquals(RelayHops(OK, OK, OK, OK, OK), hops(MirroringReadiness.SYNCED))
    }

    @Test
    fun aPhoneNotSetUpNeedsTheOwnerAndCannotSeeTheReceiverOrTheBrowsers() {
        for (connection in listOf(ConnectionStatus.NotEnrolled, setUpAgain)) {
            for (readiness in MirroringReadiness.entries) {
                assertEquals("$connection $readiness", RelayHops(ACTION, ACTION, UNKNOWN, UNKNOWN, UNKNOWN), hops(readiness, connection))
            }
        }
    }

    @Test
    fun aProblemOnThisPhoneStopsTheLineAtThePhone() {
        val onThePhone =
            mapOf(
                MirroringReadiness.STOPPED to OFF,
                MirroringReadiness.RESETTING to WAITING,
                MirroringReadiness.AWAITING_LISTENER to WAITING,
                MirroringReadiness.ACCESS_REQUIRED to ACTION,
                MirroringReadiness.PAYLOAD_TOO_LARGE to FAILED,
                // Until the owner unlocks after a restart the phone cannot read its pairing, so the browsers are unknown.
                MirroringReadiness.UNLOCK_REQUIRED to WAITING,
            )
        for ((readiness, state) in onThePhone) {
            assertEquals("$readiness", RelayHops(state, state, OK, UNKNOWN, UNKNOWN), hops(readiness))
        }
    }

    @Test
    fun anUploadProblemBreaksTheLinkToTheReceiver() {
        assertEquals(RelayHops(OK, WAITING, OK, UNKNOWN, UNKNOWN), hops(MirroringReadiness.AWAITING_SYNC))
        assertEquals(RelayHops(OK, ACTION, OK, UNKNOWN, UNKNOWN), hops(MirroringReadiness.CREDENTIALS_REJECTED))
        assertEquals(RelayHops(OK, FAILED, OK, UNKNOWN, UNKNOWN), hops(MirroringReadiness.FAILED))
    }

    @Test
    fun aBrowserProblemShowsOnTheBrowsers() {
        assertEquals(RelayHops(OK, OK, OK, ACTION, ACTION), hops(MirroringReadiness.PAIRING_REQUIRED))
        assertEquals(RelayHops(OK, OK, OK, ACTION, ACTION), hops(MirroringReadiness.UNAPPROVED_RECIPIENT))
        assertEquals(RelayHops(OK, OK, OK, WAITING, WAITING), hops(MirroringReadiness.RECIPIENT_CHANGE_PENDING))
        assertEquals(RelayHops(OK, OK, OK, WAITING, WAITING), hops(MirroringReadiness.AWAITING_BROWSER))
        assertEquals(RelayHops(OK, OK, OK, WAITING, WAITING), hops(MirroringReadiness.CLEANUP_PENDING))
    }

    @Test
    fun aConnectionProblemShowsOnTheReceiver() {
        assertEquals(RelayHops(OK, FAILED, FAILED, OK, OK), hops(MirroringReadiness.SYNCED, checkFailure = "timeout"))
        assertEquals(RelayHops(OK, FAILED, FAILED, OK, OK), hops(MirroringReadiness.SYNCED, unreachable))
        // Still checking: the link waits and the receiver is not known yet.
        assertEquals(RelayHops(OK, WAITING, UNKNOWN, OK, OK), hops(MirroringReadiness.SYNCED, ConnectionStatus.Unregistered))
        // The connection outranks an upload problem on the same link.
        assertEquals(RelayHops(OK, FAILED, FAILED, UNKNOWN, UNKNOWN), hops(MirroringReadiness.AWAITING_SYNC, unreachable))
    }

    @Test
    fun aPhoneResetInProgressOverridesThePhone() {
        for (connection in connections) {
            for (readiness in MirroringReadiness.entries) {
                assertEquals(WAITING, hops(readiness, connection, reset = PhoneResetStatus.PENDING).phone)
                for (failed in listOf(PhoneResetStatus.FAILED, PhoneResetStatus.LOCAL_FAILED, PhoneResetStatus.UNAVAILABLE)) {
                    val relay = hops(readiness, connection, reset = failed)
                    assertEquals(FAILED, relay.phone)
                    assertEquals(UNKNOWN, relay.browsers)
                }
            }
        }
    }

    @Test
    fun noSolidLineLeavesAPhoneThatIsNotFineAndTheBrowserLinkMatchesTheBrowsers() {
        for (connection in connections) {
            for (failure in listOf(null, "timeout")) {
                for (readiness in MirroringReadiness.entries) {
                    for (reset in PhoneResetStatus.entries) {
                        val relay = hops(readiness, connection, failure, reset)
                        val case = "$connection $failure $readiness $reset"
                        if (relay.phone != OK) assertEquals(case, relay.phone, relay.phoneLink)
                        assertEquals(case, relay.browsers, relay.browserLink)
                        // The phone always knows its own state.
                        assert(relay.phone != UNKNOWN) { case }
                    }
                }
            }
        }
    }
}
