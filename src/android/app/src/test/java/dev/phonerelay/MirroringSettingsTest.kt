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
class MirroringSettingsTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun everyTestStageShowsHowFarTheTestGotAndWhereItStopped() {
        val none = StepState.NOT_REACHED
        val done = StepState.DONE
        val stopped = StepState.STOPPED
        val active = StepState.IN_PROGRESS
        val expected =
            mapOf(
                TestNotificationStage.IDLE to listOf(none, none, none),
                TestNotificationStage.POSTED to listOf(done, active, none),
                TestNotificationStage.POSTING_DENIED to listOf(stopped, none, none),
                TestNotificationStage.CHANNEL_BLOCKED to listOf(stopped, none, none),
                TestNotificationStage.POST_FAILED to listOf(stopped, none, none),
                TestNotificationStage.BLOCKED to listOf(done, stopped, none),
                TestNotificationStage.FILTERED_APP to listOf(done, stopped, none),
                TestNotificationStage.FILTERED_IMPORTANCE to listOf(done, stopped, none),
                TestNotificationStage.NOT_OBSERVED to listOf(done, stopped, none),
                TestNotificationStage.NOT_INCLUDED to listOf(done, done, stopped),
                TestNotificationStage.AWAITING_UPLOAD to listOf(done, done, active),
                TestNotificationStage.UPLOAD_FAILED to listOf(done, done, stopped),
                TestNotificationStage.UPLOADED to listOf(done, done, done),
            )
        assertEquals(TestNotificationStage.entries.toSet(), expected.keys)
        for ((stage, steps) in expected) {
            assertEquals(stage.name, steps, testNotificationProgress(TestNotificationStatus(stage)).steps)
        }
        // After a failed sync the upload only waits for the next try. The last success stays the status during a sync.
        for ((readiness, upload) in mapOf(
            MirroringReadiness.FAILED to StepState.WAITING,
            MirroringReadiness.UNAPPROVED_RECIPIENT to StepState.WAITING,
            MirroringReadiness.PAYLOAD_TOO_LARGE to StepState.WAITING,
            MirroringReadiness.AWAITING_SYNC to active,
            MirroringReadiness.SYNCED to active,
        )) {
            assertEquals(
                readiness.name,
                listOf(done, done, upload),
                testNotificationProgress(TestNotificationStatus(TestNotificationStage.AWAITING_UPLOAD), readiness).steps,
            )
        }
    }

    @Test
    fun eachTestStageHasItsOwnOneLineReasonAndKeepsItsFullExplanation() {
        val reasons =
            TestNotificationStage.entries.map { stage ->
                val progress = testNotificationProgress(TestNotificationStatus(stage, MirroringReadiness.RESETTING))
                val reason = progress.reason(context)
                assertTrue("$stage: $reason", reason.length <= 80 && '\n' !in reason)
                assertTrue(stage.name, progress.details(context).length > reason.length)
                reason
            }
        assertEquals(reasons.size, reasons.toSet().size)
    }

    @Test
    fun theUploadCaveatIsInTheDetailsOnlyOnceTheTestReachesUploaded() {
        val caveat = "doesn’t mean a browser has shown it"
        for (stage in TestNotificationStage.entries) {
            val details = testNotificationProgress(TestNotificationStatus(stage)).details(context)
            assertEquals(stage.name, stage == TestNotificationStage.UPLOADED, details.contains(caveat))
        }
    }

    @Test
    fun aBlockedTestNamesWhatBlocksMirroringAndExplainsItInTheDetails() {
        val progress = testNotificationProgress(TestNotificationStatus(TestNotificationStage.BLOCKED, MirroringReadiness.RESETTING))
        assertTrue(progress.reason(context).contains(context.getString(R.string.home_mirroring_resetting)))
        val details = progress.details(context)
        assertTrue(details.contains(context.getString(R.string.mirroring_test_blocked)))
        assertTrue(details.contains(context.getString(R.string.mirroring_resetting)))
    }

    @Test
    fun theSettingsStatusMatchesTheHomeCardWithoutOfferingTheScreenItIsOn() {
        for (readiness in MirroringReadiness.entries) {
            val status = MirroringStatus(readiness, acceptedAt = 1_000)
            val home = mirroringHomeStatus(status, PhoneResetStatus.NONE)
            val settings = mirroringSettingsStatus(status, PhoneResetStatus.NONE)
            assertEquals(readiness.name, home.headline(context), settings.headline(context))
            assertEquals(readiness.name, home.tone, settings.tone)
            // This screen is the settings.
            val expected = home.action.takeUnless { it == HomeAction.OPEN_MIRRORING }
            assertEquals(readiness.name, expected, settings.action)
        }
        for (reset in PhoneResetStatus.entries - PhoneResetStatus.NONE) {
            val status = MirroringStatus(MirroringReadiness.SYNCED, cleanupPending = true)
            assertEquals(
                mirroringHomeStatus(status, reset).headline(context),
                mirroringSettingsStatus(status, reset).headline(context),
            )
            assertNull(reset.name, mirroringSettingsStatus(status, reset).subtitle(context))
        }
    }

    @Test
    fun pendingBrowserCleanupShowsAsANoteBesideAnotherStatus() {
        val cleanup = context.getString(R.string.mirroring_cleanup_pending)
        val stopped = mirroringSettingsStatus(MirroringStatus(MirroringReadiness.STOPPED, cleanupPending = true), PhoneResetStatus.NONE)
        assertEquals(context.getString(R.string.mirroring_settings_cleanup_note), stopped.subtitle(context))
        assertTrue(stopped.reason(context).endsWith(cleanup))

        val clearing =
            mirroringSettingsStatus(MirroringStatus(MirroringReadiness.CLEANUP_PENDING, cleanupPending = true), PhoneResetStatus.NONE)
        assertNull(clearing.subtitle(context))
        assertEquals(cleanup, clearing.reason(context))
        assertNull(mirroringSettingsStatus(MirroringStatus(MirroringReadiness.STOPPED), PhoneResetStatus.NONE).subtitle(context))
    }

    @Test
    fun syncOnlyWhileUnlockedHasAOneLineSubtitleForEachPresentation() {
        for (choice in UnlockedOnlyChoice.entries) {
            val shown = unlockedOnlySwitch(choice, stored = false)
            val subtitle = context.getString(shown.subtitle)
            assertTrue("$choice: $subtitle", subtitle.length <= 80)
            assertTrue(choice.name, context.getString(shown.details).length > subtitle.length)
        }
        assertFalse(unlockedOnlySwitch(UnlockedOnlyChoice.NOT_ENROLLED, stored = false).enabled)
    }

    @Test
    fun theFewerOfTheMutedAndTheSelectedAppsLeadTheListAndTheMutedOnesOnATie() {
        fun leading(
            muted: String,
            selected: String,
        ) = leadingApps((muted + selected).map { MirroringAppSelection("$it", "App $it", it in selected) }).sorted().joinToString("")
        assertEquals("ab", leading(muted = "ab", selected = "cde"))
        assertEquals("de", leading(muted = "abc", selected = "de"))
        assertEquals("ab", leading(muted = "ab", selected = "cd"))
        assertEquals("", leading(muted = "", selected = "abc"))
        assertEquals("", leading(muted = "abc", selected = ""))
    }

    @Test
    fun appSearchMatchesTheNameOrPackageIgnoringCaseAndSpaces() {
        val apps =
            listOf(
                MirroringAppSelection("com.android.camera2", "Camera", true),
                MirroringAppSelection("org.mozilla.firefox", "Firefox", false),
                MirroringAppSelection("io.github.grblv.phonerelay", "Phone Relay", true),
            )
        assertEquals(apps, matchingApps(apps, ""))
        assertEquals(apps, matchingApps(apps, "   "))
        assertEquals(listOf("Camera"), matchingApps(apps, " CAM ").map { it.appName })
        assertEquals(listOf("Firefox"), matchingApps(apps, "mozilla").map { it.appName })
        assertEquals(emptyList<MirroringAppSelection>(), matchingApps(apps, "zzz"))
    }
}
