package dev.phonerelay

import android.content.Context
import androidx.annotation.StringRes

/**
 * The **Settings** status: the home card's, without an action that opens this screen,
 * and with pending browser cleanup as a note beside any other status.
 */
internal fun mirroringSettingsStatus(
    status: MirroringStatus,
    reset: PhoneResetStatus,
): HomeStatus {
    val home = mirroringHomeStatus(status, reset)
    val action = home.action.takeUnless { it == HomeAction.OPEN_MIRRORING }
    val cleanupNote = reset.messageResource == null && status.cleanupPending && status.readiness != MirroringReadiness.CLEANUP_PENDING
    return if (cleanupNote) {
        home.copy(action = action, note = R.string.mirroring_settings_cleanup_note, noteReason = R.string.mirroring_cleanup_pending)
    } else {
        home.copy(action = action)
    }
}

/** The muted apps, or the selected ones if those are fewer: a few among hundreds can only be found at the top of the list. */
internal fun leadingApps(apps: List<MirroringAppSelection>): Set<String> {
    val (selected, muted) = apps.partition { it.selected }
    return (if (selected.size < muted.size) selected else muted).map { it.packageName }.toSet()
}

/** The apps whose name or package contains [query], ignoring case and surrounding spaces; all apps for a blank query. */
internal fun matchingApps(
    apps: List<MirroringAppSelection>,
    query: String,
): List<MirroringAppSelection> {
    val text = query.trim()
    if (text.isEmpty()) return apps
    return apps.filter { it.appName.contains(text, ignoreCase = true) || it.packageName.contains(text, ignoreCase = true) }
}

/** How **Sync only while unlocked** shows: its stored state unless the key fixes it on, a subtitle, and the full explanation. */
internal data class UnlockedOnlySwitch(
    val checked: Boolean,
    val enabled: Boolean,
    @StringRes val subtitle: Int,
    @StringRes val details: Int,
)

internal fun unlockedOnlySwitch(
    choice: UnlockedOnlyChoice,
    stored: Boolean,
): UnlockedOnlySwitch =
    when (choice) {
        UnlockedOnlyChoice.CHOOSABLE ->
            UnlockedOnlySwitch(stored, true, R.string.mirroring_unlocked_only_subtitle, R.string.mirroring_unlocked_only_guidance)
        UnlockedOnlyChoice.FIXED_ON ->
            UnlockedOnlySwitch(true, false, R.string.mirroring_unlocked_only_fixed_subtitle, R.string.mirroring_unlocked_only_fixed)
        UnlockedOnlyChoice.NOT_ENROLLED ->
            UnlockedOnlySwitch(stored, false, R.string.mirroring_unlocked_only_unenrolled, R.string.mirroring_unlocked_only_guidance)
    }

/** One step of **Send test notification**: posted, observed or uploaded. */
enum class StepState(
    val tone: StatusTone,
    @StringRes val label: Int,
) {
    NOT_REACHED(StatusTone.OFF, R.string.test_step_not_reached),
    IN_PROGRESS(StatusTone.WAITING, R.string.test_step_in_progress),
    WAITING(StatusTone.WAITING, R.string.status_tone_waiting),
    DONE(StatusTone.OK, R.string.test_step_done),
    STOPPED(StatusTone.FAILED, R.string.test_step_stopped),
}

/** How far the latest test got: three [steps], a one-line reason and the full explanation for the details sheet. */
internal class TestProgress(
    val steps: List<StepState>,
    @StringRes private val reason: Int,
    @StringRes private val details: Int,
    private val blocker: MirroringReadiness?,
) {
    fun reason(context: Context): String =
        blocker?.let { context.getString(reason, mirroringHomeStatus(MirroringStatus(it), PhoneResetStatus.NONE).headline(context)) }
            ?: context.getString(reason)

    fun details(context: Context): String =
        context.getString(details) + (blocker?.let { "\n\n" + context.getString(it.messageResource) } ?: "")
}

/** [readiness] tells an upload under way from the wait after a failed one, which can last hours and stays the status during a retry. */
internal fun testNotificationProgress(
    status: TestNotificationStatus,
    readiness: MirroringReadiness = MirroringReadiness.AWAITING_SYNC,
): TestProgress {
    val none = StepState.NOT_REACHED
    val done = StepState.DONE
    val stopped = StepState.STOPPED

    fun progress(
        posted: StepState,
        observed: StepState,
        uploaded: StepState,
        @StringRes reason: Int,
    ) = TestProgress(
        listOf(posted, observed, uploaded),
        reason,
        status.stage.messageResource,
        status.blocker.takeIf { status.stage == TestNotificationStage.BLOCKED },
    )
    return when (status.stage) {
        TestNotificationStage.IDLE -> progress(none, none, none, R.string.mirroring_test_reason_idle)
        TestNotificationStage.POSTED -> progress(done, StepState.IN_PROGRESS, none, R.string.mirroring_test_reason_posted)
        TestNotificationStage.POSTING_DENIED -> progress(stopped, none, none, R.string.mirroring_test_reason_denied)
        TestNotificationStage.CHANNEL_BLOCKED -> progress(stopped, none, none, R.string.mirroring_test_reason_channel_blocked)
        TestNotificationStage.POST_FAILED -> progress(stopped, none, none, R.string.mirroring_test_reason_post_failed)
        TestNotificationStage.BLOCKED ->
            if (status.blocker == null) {
                progress(done, stopped, none, R.string.mirroring_test_reason_unobserved)
            } else {
                progress(done, stopped, none, R.string.mirroring_test_reason_blocked)
            }
        TestNotificationStage.FILTERED_APP -> progress(done, stopped, none, R.string.mirroring_test_reason_filtered_app)
        TestNotificationStage.FILTERED_IMPORTANCE -> progress(done, stopped, none, R.string.mirroring_test_reason_filtered_importance)
        TestNotificationStage.NOT_OBSERVED -> progress(done, stopped, none, R.string.mirroring_test_reason_unobserved)
        TestNotificationStage.NOT_INCLUDED -> progress(done, done, stopped, R.string.mirroring_test_reason_not_included)
        TestNotificationStage.AWAITING_UPLOAD ->
            progress(
                done,
                done,
                if (readiness in setOf(MirroringReadiness.AWAITING_SYNC, MirroringReadiness.SYNCED)) {
                    StepState.IN_PROGRESS
                } else {
                    StepState.WAITING
                },
                R.string.mirroring_test_reason_pending,
            )
        TestNotificationStage.UPLOAD_FAILED -> progress(done, done, stopped, R.string.mirroring_test_reason_upload_failed)
        TestNotificationStage.UPLOADED -> progress(done, done, done, R.string.mirroring_test_reason_uploaded)
    }
}

internal val MirroringReadiness.messageResource: Int
    get() =
        when (this) {
            MirroringReadiness.STOPPED -> R.string.mirroring_stopped
            MirroringReadiness.CLEANUP_PENDING -> R.string.mirroring_cleanup_pending
            MirroringReadiness.RESETTING -> R.string.mirroring_resetting
            MirroringReadiness.CREDENTIALS_REJECTED -> R.string.mirroring_credentials_rejected
            MirroringReadiness.UNLOCK_REQUIRED -> R.string.mirroring_unlock_required
            MirroringReadiness.ACCESS_REQUIRED -> R.string.mirroring_access_required
            MirroringReadiness.PAIRING_REQUIRED -> R.string.mirroring_pairing_required
            MirroringReadiness.RECIPIENT_CHANGE_PENDING -> R.string.browsers_pending
            MirroringReadiness.AWAITING_BROWSER -> R.string.mirroring_browser_pending
            MirroringReadiness.UNAPPROVED_RECIPIENT -> R.string.mirroring_unapproved_recipient
            MirroringReadiness.AWAITING_LISTENER -> R.string.mirroring_listener_pending
            MirroringReadiness.AWAITING_SYNC -> R.string.mirroring_pending
            MirroringReadiness.SYNCED -> R.string.mirroring_synced
            MirroringReadiness.FAILED -> R.string.mirroring_failed
            MirroringReadiness.PAYLOAD_TOO_LARGE -> R.string.mirroring_payload_too_large
        }

private val TestNotificationStage.messageResource: Int
    get() =
        when (this) {
            TestNotificationStage.IDLE -> R.string.mirroring_test_idle
            TestNotificationStage.POSTED -> R.string.mirroring_test_posted
            TestNotificationStage.POSTING_DENIED -> R.string.mirroring_test_denied
            TestNotificationStage.CHANNEL_BLOCKED -> R.string.mirroring_test_channel_blocked
            TestNotificationStage.POST_FAILED -> R.string.mirroring_test_post_failed
            TestNotificationStage.BLOCKED -> R.string.mirroring_test_blocked
            TestNotificationStage.FILTERED_APP -> R.string.mirroring_test_filtered_app
            TestNotificationStage.FILTERED_IMPORTANCE -> R.string.mirroring_test_filtered_importance
            TestNotificationStage.NOT_OBSERVED -> R.string.mirroring_test_unobserved
            TestNotificationStage.NOT_INCLUDED -> R.string.mirroring_test_not_included
            TestNotificationStage.AWAITING_UPLOAD -> R.string.mirroring_test_pending
            TestNotificationStage.UPLOAD_FAILED -> R.string.mirroring_test_upload_failed
            TestNotificationStage.UPLOADED -> R.string.mirroring_test_uploaded
        }
