package dev.phonerelay

import android.content.Context
import android.text.format.DateUtils
import androidx.annotation.StringRes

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

/** [working]: the list is being read or changed right now, so an earlier failure no longer shows. */
internal fun browsersPresentation(
    state: BrowserManagementStatus,
    working: Boolean,
): BrowsersPresentation {
    fun text(
        @StringRes headline: Int,
    ): (Context) -> String = { it.getString(headline) }
    if (state.credentialsRejected && !working) {
        return BrowsersPresentation(text(R.string.home_mirroring_login_refused), StatusTone.ACTION, R.string.mirroring_credentials_rejected)
    }
    return when (state.readiness.takeUnless { working && it == BrowserManagementReadiness.FAILED } ?: BrowserManagementReadiness.LOADING) {
        BrowserManagementReadiness.LOADING ->
            BrowsersPresentation(text(R.string.browsers_status_loading), StatusTone.WAITING, R.string.browsers_loading)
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
