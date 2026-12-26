package dev.phonerelay

import android.content.Context
import android.content.Intent
import android.text.format.DateFormat
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import java.util.Date

/** The one thing that fixes a home status; the home screen decides how to run it. */
enum class HomeAction(
    @StringRes val label: Int,
) {
    SET_UP(R.string.home_action_set_up),
    SET_UP_AGAIN(R.string.home_phone_set_up_again),
    RETRY_CONNECTION(R.string.home_action_retry),
    OPEN_NOTIFICATION_ACCESS(R.string.home_action_open_access),
    SELECT_APPS(R.string.mirroring_apps),
    PAIR_BROWSER(R.string.home_action_pair),
    REVIEW_BROWSERS(R.string.home_action_review_browsers),
    OPEN_MIRRORING(R.string.home_action_open_mirroring),
    OPEN_PHONE_CONNECTION(R.string.home_action_open_phone_connection),
    SYNC_NOW(R.string.home_action_sync_now),
}

/**
 * A status card's content: a short headline and tone, the full reason behind it, and at most one fix. A [note]
 * is the subtitle and adds [noteReason] to the reason. [loading] is as in [StatusContent].
 */
data class HomeStatus(
    @StringRes val headline: Int,
    val tone: StatusTone,
    val action: HomeAction? = null,
    @StringRes private val reasonResource: Int,
    private val reasonText: String? = null,
    private val reasonArgument: String? = null,
    private val syncedAt: Long? = null,
    @StringRes private val note: Int? = null,
    @StringRes private val noteReason: Int? = null,
    val loading: Boolean = false,
) {
    fun headline(context: Context): String =
        syncedAt?.let { context.getString(headline, DateFormat.getTimeFormat(context).format(Date(it))) }
            ?: context.getString(headline)

    fun reason(context: Context): String {
        val reason = reasonText ?: reasonArgument?.let { context.getString(reasonResource, it) } ?: context.getString(reasonResource)
        return noteReason?.let { reason + "\n\n" + context.getString(it) } ?: reason
    }

    fun subtitle(context: Context): String? = note?.let(context::getString)

    /** The details offer the fix, and [settings] as well unless it is the fix: the section's one way into its settings. */
    fun content(
        context: Context,
        settings: HomeAction? = null,
        run: (HomeAction) -> Unit,
    ): StatusContent {
        fun offer(action: HomeAction?) = action?.let { StatusAction(context.getString(it.label)) { run(it) } }
        return StatusContent(
            headline(context),
            tone,
            subtitle(context),
            StatusDetails(reason(context), offer(action), offer(settings.takeUnless { it == action })),
            loading,
        )
    }
}

fun phoneConnectionStatus(
    state: ConnectionStatus,
    checkFailure: String?,
): HomeStatus =
    when {
        checkFailure != null ->
            HomeStatus(
                R.string.home_phone_check_failed,
                StatusTone.FAILED,
                HomeAction.RETRY_CONNECTION,
                R.string.connection_failed,
                checkFailure,
            )
        state == ConnectionStatus.NotEnrolled ->
            HomeStatus(R.string.home_phone_set_up, StatusTone.ACTION, HomeAction.SET_UP, R.string.set_up_prompt)
        state == ConnectionStatus.Unregistered ->
            HomeStatus(
                R.string.home_phone_checking,
                StatusTone.WAITING,
                reasonResource = R.string.checking_connection,
                loading = true,
            )
        state is ConnectionStatus.Failed -> {
            val problem = state.problem
            HomeStatus(
                if (problem.requiresSetup) R.string.home_phone_set_up_again else R.string.home_phone_failed,
                if (problem.requiresSetup) StatusTone.ACTION else StatusTone.FAILED,
                if (problem.requiresSetup) HomeAction.SET_UP_AGAIN else HomeAction.RETRY_CONNECTION,
                R.string.connection_failed,
                reasonArgument = problem.reason,
            )
        }
        else -> HomeStatus(R.string.home_phone_connected, StatusTone.OK, reasonResource = R.string.configured)
    }

/** Runs a fix that [mirroringHomeStatus] offers. */
internal fun ComponentActivity.runMirroringAction(action: HomeAction) {
    when (action) {
        HomeAction.PAIR_BROWSER -> startActivity(SetupActivity.pairBrowser(this))
        HomeAction.OPEN_NOTIFICATION_ACCESS -> openNotificationAccess()
        HomeAction.SELECT_APPS -> startActivity(Intent(this, MirroringAppsActivity::class.java))
        HomeAction.REVIEW_BROWSERS -> startActivity(Intent(this, PairedBrowsersActivity::class.java))
        HomeAction.OPEN_MIRRORING -> startActivity(Intent(this, MirroringActivity::class.java))
        HomeAction.SYNC_NOW -> MirroringRuntime.get(applicationContext).syncNow()
        HomeAction.SET_UP, HomeAction.SET_UP_AGAIN, HomeAction.RETRY_CONNECTION, HomeAction.OPEN_PHONE_CONNECTION ->
            error("Not a mirroring action: $action")
    }
}

/** Something the owner has to know or do, shown as a card. */
internal val StatusTone.isProblem get() = this == StatusTone.ACTION || this == StatusTone.FAILED || this == StatusTone.OFF

/**
 * The one status the home shows: a problem before a wait, and among those a security reset, then the [phone]
 * connection, then [mirroring]. During a [reset], [mirroring] is the reset's own status.
 */
internal fun homeStatus(
    phone: HomeStatus?,
    mirroring: HomeStatus,
    reset: PhoneResetStatus,
): HomeStatus {
    val statuses = if (reset == PhoneResetStatus.NONE) listOfNotNull(phone, mirroring) else listOfNotNull(mirroring, phone)
    return statuses.firstOrNull { it.tone.isProblem } ?: statuses.firstOrNull { it.tone == StatusTone.WAITING } ?: mirroring
}

/** The reason beside its headline on a card, without a first sentence that only repeats it. */
internal fun cardReason(
    headline: String,
    reason: String,
) = reason.removePrefix("$headline. ")

/** A phone security reset in progress outranks every mirroring state: mirroring stays fenced until it finishes. */
internal fun mirroringHomeStatus(
    status: MirroringStatus,
    reset: PhoneResetStatus,
): HomeStatus {
    reset.messageResource?.let { message ->
        return when (reset) {
            PhoneResetStatus.PENDING -> HomeStatus(R.string.home_reset_pending, StatusTone.WAITING, reasonResource = message)
            PhoneResetStatus.FAILED -> HomeStatus(R.string.home_reset_failed, StatusTone.FAILED, reasonResource = message)
            PhoneResetStatus.LOCAL_FAILED -> HomeStatus(R.string.home_reset_local_failed, StatusTone.FAILED, reasonResource = message)
            else -> HomeStatus(R.string.home_reset_unavailable, StatusTone.FAILED, reasonResource = message)
        }
    }
    val readiness = status.readiness
    val reason = readiness.messageResource

    fun status(
        @StringRes headline: Int,
        tone: StatusTone,
        action: HomeAction? = null,
        loading: Boolean = false,
    ) = HomeStatus(headline, tone, action, reason, loading = loading)
    // Every app starts selected, so the owner sees the list before anything can be sent.
    if (readiness == MirroringReadiness.ACCESS_REQUIRED && !status.appsReviewed) {
        return HomeStatus(R.string.home_mirroring_apps, StatusTone.ACTION, HomeAction.SELECT_APPS, R.string.mirroring_apps_first)
    }
    return when (readiness) {
        MirroringReadiness.SYNCED -> {
            val time = status.acceptedAt?.takeIf { it > 0 }
            HomeStatus(
                if (time == null) R.string.home_mirroring_synced_untimed else R.string.home_mirroring_synced,
                StatusTone.OK,
                reasonResource = reason,
                syncedAt = time,
            )
        }
        MirroringReadiness.AWAITING_SYNC -> status(R.string.home_mirroring_syncing, StatusTone.WAITING, loading = true)
        MirroringReadiness.AWAITING_LISTENER -> status(R.string.home_mirroring_listener, StatusTone.WAITING)
        MirroringReadiness.RECIPIENT_CHANGE_PENDING -> status(R.string.home_mirroring_recipients, StatusTone.WAITING)
        MirroringReadiness.AWAITING_BROWSER -> status(R.string.home_mirroring_browser, StatusTone.WAITING)
        MirroringReadiness.CLEANUP_PENDING -> status(R.string.home_mirroring_cleanup, StatusTone.WAITING)
        MirroringReadiness.UNLOCK_REQUIRED -> status(R.string.home_mirroring_unlock, StatusTone.WAITING)
        MirroringReadiness.RESETTING -> status(R.string.home_mirroring_resetting, StatusTone.WAITING)
        MirroringReadiness.CREDENTIALS_REJECTED -> status(R.string.home_mirroring_login_refused, StatusTone.ACTION, HomeAction.SYNC_NOW)
        MirroringReadiness.ACCESS_REQUIRED -> status(R.string.home_mirroring_access, StatusTone.ACTION, HomeAction.OPEN_NOTIFICATION_ACCESS)
        MirroringReadiness.PAIRING_REQUIRED -> status(R.string.home_mirroring_pair, StatusTone.ACTION, HomeAction.PAIR_BROWSER)
        MirroringReadiness.UNAPPROVED_RECIPIENT -> status(R.string.home_mirroring_unapproved, StatusTone.ACTION, HomeAction.REVIEW_BROWSERS)
        MirroringReadiness.FAILED ->
            HomeStatus(
                R.string.home_mirroring_failed,
                StatusTone.FAILED,
                HomeAction.SYNC_NOW,
                if (status.failure == null) reason else R.string.mirroring_failed_reason,
                reasonArgument = status.failure,
            )
        MirroringReadiness.PAYLOAD_TOO_LARGE -> status(R.string.home_mirroring_too_large, StatusTone.FAILED, HomeAction.OPEN_MIRRORING)
        MirroringReadiness.STOPPED -> status(R.string.home_mirroring_off, StatusTone.OFF, HomeAction.OPEN_MIRRORING)
    }
}
