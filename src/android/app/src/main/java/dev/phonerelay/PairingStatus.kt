package dev.phonerelay

import android.content.Context
import android.text.format.DateUtils
import androidx.annotation.StringRes

/**
 * The pairing screen's status: a headline and tone, the three steps (enroll phone, approve browser, browser
 * confirms), the full reason, and whether **Check pairing status** is the fix. [saved] is the setup behind it, which
 * a problem leaves in place.
 */
internal class PairingPresentation(
    @StringRes val headline: Int,
    val tone: StatusTone,
    val steps: List<StepState>,
    @StringRes val reason: Int,
    val checkStatus: Boolean,
    val saved: SetupStatus?,
) {
    /** Checking reads the receiver as this phone, so the phone must have an identity. */
    val canCheck = saved != null && saved.phase != SetupPhase.EMPTY

    /** Only an approval the receiver has not acknowledged can be discarded. */
    val canDiscard = saved?.phase == SetupPhase.PENDING && !saved.enrolling

    /** A failed operation or missing camera permission: new headline and reason, same steps; a failure can be rechecked. */
    fun with(
        problem: PairingProblem,
        saved: SetupStatus? = this.saved,
    ) = PairingPresentation(problem.headline, problem.tone, steps, problem.reason, checkStatus || problem == PairingProblem.FAILED, saved)
}

internal enum class PairingProblem(
    @StringRes val headline: Int,
    val tone: StatusTone,
    @StringRes val reason: Int,
) {
    FAILED(R.string.pairing_status_failed, StatusTone.FAILED, R.string.pairing_failed),
    CAMERA_DENIED(R.string.pairing_status_camera_denied, StatusTone.ACTION, R.string.pairing_camera_denied),
    ADDRESS(R.string.pairing_status_address, StatusTone.ACTION, R.string.pairing_address),
    LOCKED(R.string.pairing_status_locked, StatusTone.ACTION, R.string.pairing_locked),
}

/** [status] is null while the saved state is still being read. */
internal fun pairingPresentation(status: SetupStatus?): PairingPresentation {
    val none = StepState.NOT_REACHED
    val done = StepState.DONE
    val current = StepState.IN_PROGRESS
    return when (status?.phase) {
        null ->
            PairingPresentation(
                R.string.pairing_status_checking,
                StatusTone.WAITING,
                listOf(none, none, none),
                R.string.pairing_guidance,
                false,
                status,
            )
        SetupPhase.EMPTY ->
            PairingPresentation(
                R.string.pairing_status_empty,
                StatusTone.ACTION,
                listOf(current, none, none),
                R.string.pairing_guidance,
                false,
                status,
            )
        SetupPhase.PENDING ->
            if (status.enrolling) {
                PairingPresentation(
                    R.string.pairing_status_enrollment_pending,
                    StatusTone.ACTION,
                    listOf(current, none, none),
                    R.string.pairing_retry_pending,
                    true,
                    status,
                )
            } else {
                PairingPresentation(
                    R.string.pairing_status_approval_pending,
                    StatusTone.ACTION,
                    listOf(done, current, none),
                    R.string.pairing_retry_pending,
                    true,
                    status,
                )
            }
        SetupPhase.ENROLLED ->
            PairingPresentation(
                R.string.pairing_status_enrolled,
                StatusTone.OK,
                listOf(done, current, none),
                R.string.pairing_enrolled,
                false,
                status,
            )
        SetupPhase.AWAIT_BROWSER ->
            PairingPresentation(
                R.string.pairing_status_await_browser,
                StatusTone.WAITING,
                listOf(done, done, current),
                R.string.pairing_await_browser,
                true,
                status,
            )
        SetupPhase.PAIRED ->
            PairingPresentation(
                R.string.pairing_status_paired,
                StatusTone.OK,
                listOf(done, done, done),
                R.string.pairing_paired,
                false,
                status,
            )
        // The saved state could not be read, so no step is known to be reached.
        SetupPhase.FAILED ->
            PairingPresentation(
                R.string.pairing_status_failed,
                StatusTone.FAILED,
                listOf(none, none, none),
                R.string.pairing_failed,
                true,
                status,
            )
    }
}

/**
 * What the screen shows after an operation ends in [result]. A failure does not undo the steps already reached, but
 * [read] says what the phone holds now: an approval the receiver never acknowledged stays saved.
 */
internal suspend fun PairingPresentation.after(
    result: SetupStatus,
    read: suspend () -> SetupStatus,
): PairingPresentation {
    if (result.phase != SetupPhase.FAILED) return pairingPresentation(result)
    val reached = steps.any { it != StepState.NOT_REACHED }
    return (if (reached) this else pairingPresentation(result)).with(PairingProblem.FAILED, read())
}

/** What fixes a **Paired browsers** status. */
internal enum class BrowsersAction(
    @StringRes val label: Int,
) {
    RETRY(R.string.browsers_retry),
    PAIR(R.string.home_action_pair),
}

internal class BrowsersPresentation(
    private val headline: (Context) -> String,
    val tone: StatusTone,
    @StringRes val reason: Int,
    val action: BrowsersAction? = null,
) {
    fun headline(context: Context): String = headline.invoke(context)
}

internal fun browsersPresentation(state: BrowserManagementStatus): BrowsersPresentation {
    fun text(
        @StringRes headline: Int,
    ): (Context) -> String = { it.getString(headline) }
    if (state.credentialsRejected) {
        return BrowsersPresentation(text(R.string.home_mirroring_login_refused), StatusTone.ACTION, R.string.mirroring_credentials_rejected)
    }
    return when (state.readiness) {
        BrowserManagementReadiness.LOADING ->
            BrowsersPresentation(
                text(R.string.browsers_status_loading),
                StatusTone.WAITING,
                R.string.browsers_loading,
            )
        BrowserManagementReadiness.PENDING ->
            BrowsersPresentation(
                text(R.string.browsers_status_pending),
                StatusTone.WAITING,
                R.string.browsers_pending,
                BrowsersAction.RETRY,
            )
        BrowserManagementReadiness.FAILED ->
            BrowsersPresentation(text(R.string.browsers_status_failed), StatusTone.FAILED, R.string.browsers_failed, BrowsersAction.RETRY)
        BrowserManagementReadiness.READY ->
            when {
                state.unapprovedBrowserIds.isNotEmpty() ->
                    BrowsersPresentation(text(R.string.home_mirroring_unapproved), StatusTone.ACTION, R.string.browsers_unapproved)
                state.browserIds.isEmpty() ->
                    BrowsersPresentation(
                        text(R.string.browsers_status_empty),
                        StatusTone.ACTION,
                        R.string.browsers_empty,
                        BrowsersAction.PAIR,
                    )
                else -> {
                    val count = state.browserIds.size
                    BrowsersPresentation(
                        { it.resources.getQuantityString(R.plurals.browsers_status_ready, count, count) },
                        StatusTone.OK,
                        R.string.browsers_guidance,
                    )
                }
            }
    }
}

/** One listed browser profile: whether this phone approved it, whether it can be revoked now, and what is known about it. */
internal data class BrowserRow(
    val id: String,
    val approvedHere: Boolean,
    val revocable: Boolean,
    val details: BrowserDetails = BrowserDetails(),
) {
    /** The start of the browser ID, which its dashboard also shows. */
    val shortId: String get() = id.take(8)

    fun title(context: Context): String = details.name ?: context.getString(R.string.browsers_unnamed)

    fun subtitle(
        context: Context,
        now: Long,
    ): String {
        val parts =
            if (!approvedHere) {
                listOf(context.getString(R.string.browsers_not_approved_here))
            } else {
                listOfNotNull(
                    details.pairedAt?.let {
                        context.getString(
                            R.string.browsers_paired_on,
                            DateUtils.formatDateTime(context, it, PAIRED_DATE),
                        )
                    },
                    details.lastSeenAt?.let {
                        context.getString(
                            R.string.browsers_last_seen,
                            if (now - it < DateUtils.MINUTE_IN_MILLIS) {
                                context.getString(R.string.browsers_seen_now)
                            } else {
                                DateUtils.getRelativeTimeSpanString(it, now, DateUtils.MINUTE_IN_MILLIS).toString()
                            },
                        )
                    },
                )
            }
        return (parts + shortId).joinToString(" · ")
    }
}

private const val PAIRED_DATE = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_ABBREV_MONTH

internal fun browserRows(state: BrowserManagementStatus): List<BrowserRow> =
    state.browserIds.map {
        BrowserRow(
            it,
            it !in state.unapprovedBrowserIds,
            state.readiness == BrowserManagementReadiness.READY,
            state.details[it] ?: BrowserDetails(),
        )
    }
