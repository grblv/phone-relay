package dev.phonerelay

import android.content.Context
import android.content.res.ColorStateList
import android.os.Build
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes

/** Setup's steps in order, from first opening to the first successful phone sync. */
internal enum class SetupStep(
    @StringRes val title: Int,
) {
    ENROLL(R.string.setup_enroll_title),
    PAIR(R.string.home_mirroring_pair),
    APPS(R.string.mirroring_apps),
    ACCESS(R.string.home_mirroring_access),
    SYNC(R.string.setup_sync_title),
    ;

    fun count(context: Context): String = context.getString(R.string.setup_step, ordinal + 1, entries.size)

    /** Fills in `view_setup_progress`. */
    fun show(progress: View) {
        progress.findViewById<TextView>(R.id.setup_count).text = count(progress.context)
        val bars = progress.findViewById<LinearLayout>(R.id.setup_bars)
        val unit = progress.resources.displayMetrics.density
        bars.removeAllViews()
        for (step in entries) {
            val bar = View(progress.context)
            bar.setBackgroundResource(R.drawable.setup_bar)
            val colour = if (step <= this) R.color.relay_accent else R.color.relay_divider
            bar.backgroundTintList = ColorStateList.valueOf(progress.context.getColor(colour))
            val size = LinearLayout.LayoutParams(0, (5 * unit).toInt(), 1f)
            if (step.ordinal > 0) size.marginStart = (6 * unit).toInt()
            bars.addView(bar, size)
        }
    }
}

/** Read from what the phone holds, so reopening the app finds the same step. */
internal fun setupStep(
    status: SetupStatus,
    paired: Boolean,
    appsReviewed: Boolean,
    access: Boolean,
): SetupStep =
    when {
        status.phase == SetupPhase.EMPTY || status.enrolling -> SetupStep.ENROLL
        !paired && status.phase != SetupPhase.PAIRED -> SetupStep.PAIR
        !appsReviewed -> SetupStep.APPS
        !access -> SetupStep.ACCESS
        else -> SetupStep.SYNC
    }

internal enum class SetupButton(
    @StringRes val label: Int,
) {
    SCAN(R.string.setup_scan),
    RETRY(R.string.home_action_retry),
    SET_UP_AGAIN(R.string.home_phone_set_up_again),
    SET_UP_ANYWAY(R.string.setup_anyway),
    DISCARD(R.string.pairing_discard),
    OPEN_ACCESS(R.string.home_action_open_access),
    OPEN_APP_INFO(R.string.setup_open_app_info),
    OPEN_APP_LIST(R.string.setup_open_app_list),
    GO_HOME(R.string.setup_go_home),
}

/** What a step says: one line on what to do, a [problem] when something stopped it, and its buttons. */
internal class SetupPage(
    val step: SetupStep,
    val text: ((Context) -> String)?,
    val problem: ((Context) -> String)? = null,
    val primary: SetupButton? = null,
    val secondary: SetupButton? = null,
)

private fun text(
    @StringRes resource: Int,
    vararg arguments: String,
): (Context) -> String = { it.getString(resource, *arguments) }

internal fun enrollPage(
    status: SetupStatus,
    reset: PhoneResetStatus,
): SetupPage {
    val resetMessage = reset.messageResource?.let { text(it) }
    val line = text(R.string.setup_enroll_text)
    return when {
        // The phone cannot save a new identity until the old one is gone from it, and waits for the receiver's
        // confirmation unless the owner chooses not to.
        resetMessage != null && reset != PhoneResetStatus.UNAVAILABLE ->
            SetupPage(
                SetupStep.ENROLL,
                line,
                resetMessage,
                SetupButton.RETRY,
                if (reset == PhoneResetStatus.LOCAL_FAILED) null else SetupButton.SET_UP_ANYWAY,
            )
        status.phase == SetupPhase.EMPTY ->
            SetupPage(SetupStep.ENROLL, line, status.failure?.message() ?: resetMessage, SetupButton.SCAN)
        status.failure?.refused == true ->
            SetupPage(SetupStep.ENROLL, line, text(R.string.setup_enroll_refused), SetupButton.SET_UP_AGAIN)
        else ->
            SetupPage(
                SetupStep.ENROLL,
                line,
                status.failure?.message() ?: text(R.string.setup_enroll_pending),
                SetupButton.RETRY,
                SetupButton.SET_UP_AGAIN,
            )
    }
}

/** [enrollmentLost]: the receiver answered that it no longer knows this phone, so no browser can pair with it. */
internal fun pairPage(
    status: SetupStatus,
    enrollmentLost: Boolean,
): SetupPage {
    val line = text(R.string.setup_pair_text, status.origin.orEmpty())
    val problem = status.failure?.message()
    return when {
        enrollmentLost -> SetupPage(SetupStep.PAIR, line, text(R.string.setup_enrollment_lost), SetupButton.SET_UP_AGAIN)
        status.phase == SetupPhase.AWAIT_BROWSER || status.phase == SetupPhase.PAIRED ->
            SetupPage(SetupStep.PAIR, text(R.string.setup_pair_waiting), problem)
        status.phase == SetupPhase.PENDING ->
            SetupPage(
                SetupStep.PAIR,
                line,
                problem ?: text(R.string.setup_approval_pending),
                SetupButton.RETRY,
                SetupButton.DISCARD,
            )
        else -> SetupPage(SetupStep.PAIR, line, problem, SetupButton.SCAN)
    }
}

/** [cameBack]: the owner has been to Android's settings and access is still off, which Android may have blocked. */
internal fun accessPage(
    cameBack: Boolean,
    sdk: Int = Build.VERSION.SDK_INT,
): SetupPage {
    val (problem, secondary) =
        when {
            !cameBack || sdk < Build.VERSION_CODES.TIRAMISU -> null to null
            // On Android 13, app info has Allow restricted settings only when it is opened from the app list.
            sdk == Build.VERSION_CODES.TIRAMISU -> text(R.string.setup_access_blocked_app_list) to SetupButton.OPEN_APP_LIST
            else -> text(R.string.setup_access_blocked) to SetupButton.OPEN_APP_INFO
        }
    return SetupPage(SetupStep.ACCESS, text(R.string.setup_access_text), problem, SetupButton.OPEN_ACCESS, secondary)
}

/** [slow]: the wait has gone on long enough to offer the home screen, which follows the sync as well. */
internal fun syncPage(
    status: MirroringStatus,
    slow: Boolean,
): SetupPage {
    val failed =
        status.readiness in
            setOf(
                MirroringReadiness.FAILED,
                MirroringReadiness.CREDENTIALS_REJECTED,
                MirroringReadiness.UNAPPROVED_RECIPIENT,
                MirroringReadiness.PAYLOAD_TOO_LARGE,
            )
    return SetupPage(
        SetupStep.SYNC,
        if (failed) null else text(R.string.setup_sync_text),
        if (failed) mirroringHomeStatus(status, PhoneResetStatus.NONE)::reason else null,
        if (failed) SetupButton.RETRY else null,
        if (failed || slow) SetupButton.GO_HOME else null,
    )
}

private fun SetupFailure.message(): (Context) -> String =
    when {
        refusal != null ->
            text(
                when (refusal) {
                    ScanRefusal.UNREADABLE -> R.string.setup_scan_unreadable
                    ScanRefusal.ENROLLMENT_NEEDED -> R.string.setup_scan_enrollment_needed
                    ScanRefusal.BROWSER_NEEDED -> R.string.setup_scan_browser_needed
                    ScanRefusal.EXPIRED -> R.string.setup_scan_expired
                    ScanRefusal.OTHER_RECEIVER -> R.string.setup_scan_other_receiver
                    ScanRefusal.REVOKING -> R.string.setup_scan_revoking
                    ScanRefusal.APPROVAL_OPEN -> R.string.setup_scan_approval_open
                },
            )
        loginRefused -> text(R.string.setup_login_refused)
        unfinished -> text(R.string.setup_pair_unfinished)
        reason != null -> text(R.string.setup_failed_reason, reason)
        else -> text(R.string.setup_failed)
    }
