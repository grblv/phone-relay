package dev.phonerelay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class HomeStatusTest {
    private val context = RuntimeEnvironment.getApplication()

    private fun phone(
        state: ConnectionStatus,
        checkFailure: String? = null,
    ) = phoneConnectionStatus(state, checkFailure)

    @Test
    fun everyConnectionStateHasAShortHeadlineToneAndFix() {
        val failure = ConnectionProblem("Server unreachable", requiresSetup = false, retryable = true)
        val lost = ConnectionProblem("This phone is no longer set up with your receiver.", requiresSetup = true, retryable = false)
        val cases =
            listOf(
                phone(ConnectionStatus.Registered) to Triple(R.string.home_phone_connected, StatusTone.OK, null),
                phone(ConnectionStatus.Unregistered) to Triple(R.string.home_phone_checking, StatusTone.WAITING, null),
                phone(ConnectionStatus.NotEnrolled) to Triple(R.string.home_phone_set_up, StatusTone.ACTION, HomeAction.SET_UP),
                phone(ConnectionStatus.Failed(failure)) to
                    Triple(R.string.home_phone_failed, StatusTone.FAILED, HomeAction.RETRY_CONNECTION),
                phone(ConnectionStatus.Failed(lost)) to
                    Triple(R.string.home_phone_set_up_again, StatusTone.ACTION, HomeAction.SET_UP_AGAIN),
                phone(ConnectionStatus.NotEnrolled, checkFailure = "Connection check failed: offline") to
                    Triple(R.string.home_phone_check_failed, StatusTone.FAILED, HomeAction.RETRY_CONNECTION),
            )
        for ((status, expected) in cases) {
            assertEquals(expected, Triple(status.headline, status.tone, status.action))
            assertTrue(context.getString(status.headline).length <= 40)
        }
        // The full cause stays available behind the headline.
        assertEquals(
            context.getString(R.string.connection_failed, "Server unreachable"),
            phone(ConnectionStatus.Failed(failure)).reason(context),
        )
        assertEquals(
            "Connection check failed: offline",
            phone(ConnectionStatus.NotEnrolled, checkFailure = "Connection check failed: offline").reason(context),
        )
        assertEquals(context.getString(R.string.set_up_prompt), phone(ConnectionStatus.NotEnrolled).reason(context))
        assertEquals("Phone set up", phone(ConnectionStatus.Registered).reason(context))
    }

    @Test
    fun theHomeShowsAProblemBeforeAWaitAndAResetThenThePhoneConnectionThenMirroring() {
        fun mirroring(
            readiness: MirroringReadiness,
            reset: PhoneResetStatus = PhoneResetStatus.NONE,
        ) = mirroringHomeStatus(MirroringStatus(readiness), reset)
        val connected = phone(ConnectionStatus.Registered)
        val checking = phone(ConnectionStatus.Unregistered)
        val offline = phone(ConnectionStatus.Registered, checkFailure = "offline")
        val synced = mirroring(MirroringReadiness.SYNCED)
        val syncing = mirroring(MirroringReadiness.AWAITING_SYNC)
        val off = mirroring(MirroringReadiness.STOPPED)
        val none = PhoneResetStatus.NONE

        assertEquals(synced, homeStatus(connected, synced, none))
        assertEquals(syncing, homeStatus(connected, syncing, none))
        assertEquals(checking, homeStatus(checking, synced, none))
        assertEquals(off, homeStatus(checking, off, none))
        assertEquals(offline, homeStatus(offline, off, none))
        // The screen that sharing opens follows only mirroring.
        assertEquals(synced, homeStatus(null, synced, none))
        for (reset in PhoneResetStatus.entries - PhoneResetStatus.NONE - PhoneResetStatus.PENDING) {
            val resetting = mirroring(MirroringReadiness.SYNCED, reset)
            assertEquals("$reset", resetting, homeStatus(offline, resetting, reset))
        }
    }

    @Test
    fun everyMirroringStateHasAShortHeadlineToneAndFix() {
        val expected =
            mapOf(
                MirroringReadiness.SYNCED to Pair(StatusTone.OK, null),
                MirroringReadiness.AWAITING_SYNC to Pair(StatusTone.WAITING, null),
                MirroringReadiness.AWAITING_LISTENER to Pair(StatusTone.WAITING, null),
                MirroringReadiness.RECIPIENT_CHANGE_PENDING to Pair(StatusTone.WAITING, null),
                MirroringReadiness.AWAITING_BROWSER to Pair(StatusTone.WAITING, null),
                MirroringReadiness.CLEANUP_PENDING to Pair(StatusTone.WAITING, null),
                MirroringReadiness.UNLOCK_REQUIRED to Pair(StatusTone.WAITING, null),
                MirroringReadiness.RESETTING to Pair(StatusTone.WAITING, null),
                MirroringReadiness.CREDENTIALS_REJECTED to Pair(StatusTone.ACTION, HomeAction.SYNC_NOW),
                MirroringReadiness.ACCESS_REQUIRED to Pair(StatusTone.ACTION, HomeAction.OPEN_NOTIFICATION_ACCESS),
                MirroringReadiness.PAIRING_REQUIRED to Pair(StatusTone.ACTION, HomeAction.PAIR_BROWSER),
                MirroringReadiness.UNAPPROVED_RECIPIENT to Pair(StatusTone.ACTION, HomeAction.REVIEW_BROWSERS),
                MirroringReadiness.FAILED to Pair(StatusTone.FAILED, HomeAction.SYNC_NOW),
                MirroringReadiness.PAYLOAD_TOO_LARGE to Pair(StatusTone.FAILED, HomeAction.OPEN_MIRRORING),
                MirroringReadiness.STOPPED to Pair(StatusTone.OFF, HomeAction.OPEN_MIRRORING),
            )
        assertEquals(MirroringReadiness.entries.toSet(), expected.keys)
        val headlines = mutableSetOf<String>()
        for ((readiness, outcome) in expected) {
            val status = mirroringHomeStatus(MirroringStatus(readiness, acceptedAt = 1_795_780_000_000L), PhoneResetStatus.NONE)
            assertEquals(readiness.name, outcome, Pair(status.tone, status.action))
            val headline = status.headline(context)
            assertTrue("$readiness: $headline", headline.length <= 40)
            headlines.add(headline)
            assertTrue(status.reason(context).isNotEmpty())
        }
        // No two states read the same.
        assertEquals(expected.size, headlines.size)
        val synced =
            mirroringHomeStatus(
                MirroringStatus(MirroringReadiness.SYNCED, acceptedAt = 1_795_780_000_000L),
                PhoneResetStatus.NONE,
            )
        assertTrue(synced.headline(context).startsWith("Synced · "))
        assertNull(synced.subtitle(context))
    }

    @Test
    fun onlyWhatIsUnderWayNowIsLoading() {
        fun loading(status: HomeStatus) = status.content(context) {}.loading
        assertTrue(loading(phone(ConnectionStatus.Unregistered)))
        assertFalse(loading(phone(ConnectionStatus.Registered)))
        // Android can take hours to connect the listener.
        assertEquals(
            listOf(MirroringReadiness.AWAITING_SYNC),
            MirroringReadiness.entries.filter { loading(mirroringHomeStatus(MirroringStatus(it), PhoneResetStatus.NONE)) },
        )
        // A reset can wait hours for the receiver.
        assertFalse(loading(mirroringHomeStatus(MirroringStatus(MirroringReadiness.SYNCED), PhoneResetStatus.PENDING)))
    }

    @Test
    fun beforeNotificationAccessTheCardOffersSelectApps() {
        val status = mirroringHomeStatus(MirroringStatus(MirroringReadiness.ACCESS_REQUIRED, appsReviewed = false), PhoneResetStatus.NONE)
        assertEquals("Select apps to mirror", status.headline(context))
        assertEquals(Pair(StatusTone.ACTION, HomeAction.SELECT_APPS), Pair(status.tone, status.action))
        assertEquals(
            "Every app starts selected. Turn off the ones you don’t want in your browsers, then allow notification access.",
            status.reason(context),
        )
    }

    @Test
    fun aPhoneResetInProgressOverridesEveryMirroringState() {
        val tones =
            mapOf(
                PhoneResetStatus.PENDING to StatusTone.WAITING,
                PhoneResetStatus.FAILED to StatusTone.FAILED,
                PhoneResetStatus.LOCAL_FAILED to StatusTone.FAILED,
                PhoneResetStatus.UNAVAILABLE to StatusTone.FAILED,
            )
        for ((reset, tone) in tones) {
            for (readiness in MirroringReadiness.entries) {
                val status = mirroringHomeStatus(MirroringStatus(readiness), reset)
                assertEquals("$reset over $readiness", tone, status.tone)
                assertNull(status.action)
                assertEquals(context.getString(reset.messageResource!!), status.reason(context))
                assertTrue(status.headline(context).length <= 40)
            }
        }
    }

    @Test
    fun problemMessagesSayWhatToDo() {
        fun reason(
            readiness: MirroringReadiness,
            reset: PhoneResetStatus = PhoneResetStatus.NONE,
        ) = mirroringHomeStatus(MirroringStatus(readiness), reset).reason(context)
        assertEquals("Too many notifications to sync. Leave out some apps in Select apps.", reason(MirroringReadiness.PAYLOAD_TOO_LARGE))
        assertEquals("Sync failed. Check Tailscale on this phone; Phone Relay retries automatically.", reason(MirroringReadiness.FAILED))
        assertEquals(
            "Sync failed. Error: timeout. Phone Relay retries automatically; if it can’t connect, check Tailscale on this phone.",
            mirroringHomeStatus(MirroringStatus(MirroringReadiness.FAILED, failure = "timeout"), PhoneResetStatus.NONE).reason(context),
        )
        assertEquals(
            "This phone’s mirroring keys were deleted, but Phone Relay couldn’t reach your receiver to finish the reset. " +
                "Replace this phone’s entry on your receiver, then set the phone up again.",
            reason(MirroringReadiness.SYNCED, PhoneResetStatus.UNAVAILABLE),
        )
        assertEquals(
            "This phone’s mirroring keys were deleted, but Phone Relay couldn’t reach your receiver to finish the reset. " +
                "Check Tailscale on this phone; Phone Relay retries automatically.",
            reason(MirroringReadiness.SYNCED, PhoneResetStatus.FAILED),
        )
        assertEquals("Your notifications reached your receiver.", reason(MirroringReadiness.SYNCED))
    }
}
