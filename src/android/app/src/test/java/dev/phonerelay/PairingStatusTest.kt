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
class PairingStatusTest {
    private val context = RuntimeEnvironment.getApplication()
    private val none = StepState.NOT_REACHED
    private val done = StepState.DONE
    private val current = StepState.IN_PROGRESS

    @Test
    fun everyPairedBrowsersStateShowsAStatus() {
        val ids = listOf("browser-a", "browser-b")

        fun shown(
            state: BrowserManagementStatus,
            working: Boolean = false,
        ) = browsersPresentation(state, working)

        val loading = shown(BrowserManagementStatus())
        assertEquals(context.getString(R.string.browsers_status_loading), loading.headline(context))
        assertEquals(StatusTone.WAITING, loading.tone)
        assertNull(loading.action)

        val ready = shown(BrowserManagementStatus(BrowserManagementReadiness.READY, ids))
        assertEquals(context.resources.getQuantityString(R.plurals.browsers_status_ready, 2, 2), ready.headline(context))
        assertEquals(StatusTone.OK, ready.tone)

        val empty = shown(BrowserManagementStatus(BrowserManagementReadiness.READY))
        assertEquals(context.getString(R.string.browsers_status_empty), empty.headline(context))
        assertEquals(StatusTone.ACTION, empty.tone)
        assertEquals(BrowsersAction.PAIR, empty.action)

        val unapproved = shown(BrowserManagementStatus(BrowserManagementReadiness.READY, ids, unapprovedBrowserIds = listOf("browser-b")))
        assertEquals(context.getString(R.string.home_mirroring_unapproved), unapproved.headline(context))
        assertEquals(StatusTone.ACTION, unapproved.tone)
        assertEquals(R.string.browsers_unapproved, unapproved.reason)

        val pending = shown(BrowserManagementStatus(BrowserManagementReadiness.PENDING, ids, "browser-c"))
        assertEquals(context.getString(R.string.browsers_status_pending), pending.headline(context))
        assertEquals(StatusTone.WAITING, pending.tone)
        assertEquals(BrowsersAction.RETRY, pending.action)
        assertEquals(R.string.browsers_pending, pending.reason)

        val failure = BrowserManagementStatus(BrowserManagementReadiness.FAILED)
        val failed = shown(failure)
        assertEquals(context.getString(R.string.browsers_status_failed), failed.headline(context))
        assertEquals(StatusTone.FAILED, failed.tone)
        assertEquals(BrowsersAction.RETRY, failed.action)

        // Credential rejection outranks whatever the list last showed.
        val refusal = BrowserManagementStatus(BrowserManagementReadiness.FAILED, credentialsRejected = true)
        val rejected = shown(refusal)
        assertEquals(context.getString(R.string.home_mirroring_login_refused), rejected.headline(context))
        assertEquals(StatusTone.ACTION, rejected.tone)
        assertEquals(R.string.mirroring_credentials_rejected, rejected.reason)

        // Trying again replaces the failure at once.
        for (state in listOf(failure, refusal)) {
            assertEquals(loading.headline(context), shown(state, working = true).headline(context))
        }

        for (state in listOf(loading, ready, empty, unapproved, pending, failed, rejected)) {
            assertTrue(state.headline(context).length <= 40)
        }
    }

    @Test
    fun eachBrowserRowSaysWhetherThisPhoneApprovedItAndRevokesOnlyWhenReady() {
        val ready = BrowserManagementStatus(BrowserManagementReadiness.READY, listOf("a", "b"), unapprovedBrowserIds = listOf("b"))
        assertEquals(listOf(BrowserRow("a", true, true), BrowserRow("b", false, true)), browserRows(ready))
        val pending = ready.copy(readiness = BrowserManagementReadiness.PENDING)
        assertFalse(browserRows(pending).any { it.revocable })
    }

    @Test
    fun eachBrowserRowNamesTheBrowserAndSaysWhenItWasPairedAndLastSeen() {
        val zone = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
        try {
            val now = 1_796_601_600_000L // 2026-12-06 12:00 UTC
            val id = "3f7c2a1b-5d6e-4f80-9a1b-2c3d4e5f6a7b"
            val ready =
                BrowserManagementStatus(
                    BrowserManagementReadiness.READY,
                    listOf(id, "unnamed-browser", "seen-browser", "intruder"),
                    unapprovedBrowserIds = listOf("intruder"),
                    details =
                        mapOf(
                            id to BrowserDetails("Laptop Chromium", 1_795_780_800_000L, now - 180_000),
                            "seen-browser" to BrowserDetails(lastSeenAt = now - 20_000),
                            "intruder" to BrowserDetails(pairedAt = 1_795_780_800_000L),
                        ),
                )
            val rows = browserRows(ready)
            assertEquals(
                listOf(
                    "Laptop Chromium" to "Paired Nov 27, 2026 · last seen 3 minutes ago · 3f7c2a1b",
                    "Unnamed browser" to "unnamed-",
                    "Unnamed browser" to "last seen just now · seen-bro",
                    "Unnamed browser" to "Not approved on this phone · intruder",
                ),
                rows.map { it.title(context) to it.subtitle(context, now) },
            )
        } finally {
            java.util.TimeZone.setDefault(zone)
        }
    }

    @Test
    fun onlyABrowserNotApprovedOnThisPhoneCarriesAnApprovalSubtitle() {
        val now = 1_795_780_000_000L
        val approved = BrowserRow("abcdef1234", approvedHere = true, revocable = true, BrowserDetails(lastSeenAt = now))
        assertEquals("last seen just now · abcdef12", approved.subtitle(context, now))
        val unapproved = BrowserRow("abcdef1234", approvedHere = false, revocable = true, BrowserDetails(lastSeenAt = now))
        assertEquals("Not approved on this phone · abcdef12", unapproved.subtitle(context, now))
    }

    @Test
    fun revokingSaysWhatTheBrowserKeeps() {
        assertEquals(
            "It stops getting new notifications, but it can’t erase what it already showed or copied.",
            context.getString(R.string.browsers_confirm),
        )
    }
}
