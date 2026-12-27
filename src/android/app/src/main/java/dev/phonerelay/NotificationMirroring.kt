package dev.phonerelay

import android.app.NotificationManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.UUID

data class MirroringSource(
    val id: String,
    val appName: String,
    val title: String,
    val body: String,
    val notificationTime: Long,
    val truncated: Boolean = false,
    val expandedText: String = "",
    val sender: String = "",
    val conversation: String = "",
    val lines: List<String> = emptyList(),
    val appId: String = "",
    val groupId: String? = null,
    val groupSummary: Boolean = false,
    val expandedTitle: String = "",
    val summaryText: String = "",
    /** Base64 PNG of the app's launcher icon, or empty; travels only inside encrypted content. */
    val appIcon: String = "",
    /** Android replaced the text because it found sensitive content, such as a one-time code. */
    val redacted: Boolean = false,
    /** Text the owner pushed, held in [body]; it names no app. */
    val pushedText: Boolean = false,
    /** The one browser a pushed text is for, or null for all of them. */
    val browserId: String? = null,
    /** A browser may ask the phone to dismiss it: Android refuses to cancel an ongoing notification. */
    val dismissable: Boolean = false,
    /** Process-local correlation only; never serialized into notification envelopes or checkpoints. */
    val testAttempt: String? = null,
)

data class MirroringObservation(val records: List<MirroringSource>, val omitted: Int = 0)

internal fun MirroringSource.textCodepointCount(): Long =
    (sequenceOf(appName, title, body, expandedText, expandedTitle, summaryText, sender, conversation) + lines.asSequence())
        .sumOf { it.codePointCount(0, it.length).toLong() }

data class InstalledMirroringApp(val packageName: String, val appName: String)

data class MirroringAppSelection(val packageName: String, val appName: String, val selected: Boolean)

/** Capture policy applied before Android content extraction and snapshot bounds. Unknown ranking is eligible. */
data class MirroringFilter(val excludedPackages: Set<String>, val skipSilentNotifications: Boolean) {
    fun includes(
        packageName: String,
        importance: Int?,
    ): Boolean =
        packageName !in excludedPackages &&
            (
                !skipSilentNotifications ||
                    (importance != NotificationManager.IMPORTANCE_LOW && importance != NotificationManager.IMPORTANCE_MIN)
            )
}

internal fun normalizedNotificationTime(value: Long): Long = value.takeIf { it in 0..8_640_000_000_000_000L } ?: 0L

enum class MirroringReadiness {
    STOPPED,
    RESETTING,
    CREDENTIALS_REJECTED,
    UNLOCK_REQUIRED,
    ACCESS_REQUIRED,
    PAIRING_REQUIRED,
    RECIPIENT_CHANGE_PENDING,
    AWAITING_BROWSER,
    UNAPPROVED_RECIPIENT,
    AWAITING_LISTENER,
    AWAITING_SYNC,
    SYNCED,
    FAILED,
    PAYLOAD_TOO_LARGE,
    CLEANUP_PENDING,
}

/** The phone's pairing as one mirroring pass read it; publishing later in the same pass reuses the read. */
open class MirroringPairing(
    /** The receiver lists at least one browser, paired or unapproved. */
    val paired: Boolean,
)

/** [failure] is what went wrong, while [readiness] is [MirroringReadiness.FAILED]. */
data class MirroringStatus(
    val readiness: MirroringReadiness,
    val acceptedAt: Long? = null,
    val cleanupPending: Boolean = false,
    val appsReviewed: Boolean = true,
    val failure: String? = null,
)

enum class TestNotificationStage {
    IDLE,
    POSTED,
    POSTING_DENIED,
    CHANNEL_BLOCKED,
    POST_FAILED,
    BLOCKED,
    FILTERED_APP,
    FILTERED_IMPORTANCE,
    NOT_OBSERVED,
    NOT_INCLUDED,
    AWAITING_UPLOAD,
    UPLOAD_FAILED,
    UPLOADED,
}

data class TestNotificationStatus(val stage: TestNotificationStage, val blocker: MirroringReadiness? = null)

/** [reason] is the failure state shown while waiting for [notBefore], and [failure] what went wrong. */
data class MirroringRetryState(
    val failures: Int = 0,
    val notBefore: Long = 0,
    val credentialsRejected: Boolean = false,
    val reason: MirroringReadiness = MirroringReadiness.FAILED,
    val failure: String? = null,
)

/** Content-free durable control state. Acknowledgement is retained until capture can safely resume. */
data class MirroringCleanup(val state: MirroringCleanupState, val pending: Boolean = true)

enum class MirroringCleanupState(val wireValue: String) {
    STOPPED("stopped"),
    ACCESS_REQUIRED("setup-required"),
}

/** External inputs only. Implementations must not persist readable source content. */
interface MirroringPlatform {
    var enabled: Boolean

    /** The switch was never used on this setup, so the first paired browser turns mirroring on. */
    val undecided: Boolean get() = false

    /** Whether the switch shows on: it is on, or turns on with the first paired browser. */
    val switchedOn: Boolean get() = enabled || undecided

    /** The owner has opened **Select apps** or allowed notification access before. */
    var appsReviewed: Boolean
        get() = true
        set(
        @Suppress("UNUSED_PARAMETER") value
        ) {}

    /** Persist control only; a new pending value must fence and discard content checkpoints immediately. */
    var cleanup: MirroringCleanup?
    var excludedPackages: Set<String>
    var skipSilentNotifications: Boolean

    var retryState: MirroringRetryState
        get() = MirroringRetryState()
        set(
        @Suppress("UNUSED_PARAMETER") value
        ) {}

    fun now(): Long = System.currentTimeMillis()

    /** Full installed inventory in the current personal profile, not launcher activities or observed sources. */
    fun installedApps(): List<InstalledMirroringApp>

    /** False while a phone security reset (**Disconnect this phone** or lost keys) is unfinished. */
    fun resetFinished(): Boolean

    fun storageAvailable(): Boolean = true

    fun hasAccess(): Boolean

    fun listenerConnected(): Boolean

    /** Reads the saved identity and, only when it allows content, the receiver session. */
    suspend fun pairing(): MirroringPairing

    /** The recipients changed: fence publication and delete content encrypted for the old recipients. */
    fun recipientsChanged() {}

    /** Retry only an already-consented recipient change. True means publication must remain fenced. */
    suspend fun recoverRecipientChange(): Boolean = false

    /** Apply capture policy using effective ranking before extracting content or choosing the newest 200. */
    suspend fun activeNotifications(filter: MirroringFilter): MirroringObservation

    /** Texts the owner pushed, saved encrypted on this phone. */
    suspend fun pushedTexts(): List<PushedText> = emptyList()

    /** The receiver now holds exactly these pushed texts. */
    suspend fun pushedTextsSynced(ids: Set<String>) {}

    fun postTestNotification(attempt: String): TestNotificationStage = TestNotificationStage.POST_FAILED

    /** Observe only this app's synthetic sample metadata, not readable source content. */
    fun testNotificationStage(
        attempt: String,
        filter: MirroringFilter,
    ): TestNotificationStage = TestNotificationStage.NOT_OBSERVED

    /** [pairing] is this pass's read, or null to read the receiver session afresh. */
    suspend fun publish(
        records: List<MirroringSource>,
        state: String,
        omitted: Int = 0,
        pairing: MirroringPairing? = null,
        isCurrent: () -> Boolean,
    ): Long
}

/** Failed publication states retried with exponential backoff. */
private val BACKOFF_READINESS =
    setOf(
        MirroringReadiness.FAILED,
        MirroringReadiness.UNAPPROVED_RECIPIENT,
        MirroringReadiness.RECIPIENT_CHANGE_PENDING,
        MirroringReadiness.AWAITING_BROWSER,
    )

/** How a sync can end. */
private val SYNC_RESULTS =
    setOf(
        MirroringReadiness.SYNCED,
        MirroringReadiness.FAILED,
        MirroringReadiness.CREDENTIALS_REJECTED,
        MirroringReadiness.PAYLOAD_TOO_LARGE,
        MirroringReadiness.UNAPPROVED_RECIPIENT,
        MirroringReadiness.AWAITING_BROWSER,
    )

/** The results and waits that a new sync answers again. */
private val ANSWERED_BY_SYNC = SYNC_RESULTS + setOf(MirroringReadiness.UNLOCK_REQUIRED, MirroringReadiness.AWAITING_LISTENER)

/**
 * Current-state observation and truthful acknowledgement behind one native seam. A sync runs [syncStarted] before it reads
 * the notifications, and [syncAccepted] once the receiver has them.
 */
class NotificationMirroring(
    private val platform: MirroringPlatform,
    private val syncStarted: () -> Unit = {},
    private val syncAccepted: () -> Unit = {},
) {
    /** Why mirroring does not run while the switch is not on. */
    private val notRunning get() = if (platform.undecided) MirroringReadiness.PAIRING_REQUIRED else MirroringReadiness.STOPPED
    private val mutableStatus = MutableStateFlow(MirroringStatus(if (platform.enabled) MirroringReadiness.AWAITING_SYNC else notRunning))
    val status: StateFlow<MirroringStatus> = mutableStatus
    private val mutableTestStatus = MutableStateFlow(TestNotificationStatus(TestNotificationStage.IDLE))
    val testStatus: StateFlow<TestNotificationStatus> = mutableTestStatus
    private var testAttempt: String? = null
    private var testIncluded: Boolean? = null
    private val mutex = Mutex()

    @Volatile private var generation = 0L

    @Volatile private var authorityGeneration = 0L

    private fun updateStatus(
        readiness: MirroringReadiness,
        acceptedAt: Long? = null,
    ) {
        mutableStatus.value =
            MirroringStatus(
                readiness, acceptedAt, platform.cleanup?.pending == true, platform.appsReviewed,
                platform.retryState.failure.takeIf { readiness == MirroringReadiness.FAILED },
            )
        refreshTestStatus()
    }

    fun sendTestNotification() {
        generation++
        val attempt = UUID.randomUUID().toString()
        val result = platform.postTestNotification(attempt)
        testAttempt = attempt.takeIf { result == TestNotificationStage.POSTED }
        testIncluded = null
        mutableTestStatus.value = TestNotificationStatus(result)
    }

    private fun refreshTestStatus() {
        val attempt = testAttempt ?: return
        // A later renewal/filter/setup change cannot undo this attempt's observed acknowledgement.
        if (testStatus.value.stage == TestNotificationStage.UPLOADED) return
        val blocker =
            when {
                !platform.resetFinished() -> MirroringReadiness.RESETTING
                !platform.enabled -> notRunning
                !platform.storageAvailable() -> MirroringReadiness.UNLOCK_REQUIRED
                !platform.hasAccess() -> MirroringReadiness.ACCESS_REQUIRED
                !platform.listenerConnected() -> MirroringReadiness.AWAITING_LISTENER
                status.value.readiness in
                    setOf(
                        MirroringReadiness.CREDENTIALS_REJECTED, MirroringReadiness.PAIRING_REQUIRED,
                        MirroringReadiness.RECIPIENT_CHANGE_PENDING, MirroringReadiness.CLEANUP_PENDING,
                        MirroringReadiness.AWAITING_BROWSER,
                    ) -> status.value.readiness
                else -> null
            }
        if (blocker != null) {
            mutableTestStatus.value = TestNotificationStatus(TestNotificationStage.BLOCKED, blocker)
            return
        }
        val observed =
            try {
                platform.testNotificationStage(attempt, MirroringFilter(platform.excludedPackages, platform.skipSilentNotifications))
            } catch (_: Exception) {
                TestNotificationStage.NOT_OBSERVED
            }
        if (observed == TestNotificationStage.AWAITING_UPLOAD && testIncluded == false) {
            mutableTestStatus.value = TestNotificationStatus(TestNotificationStage.NOT_INCLUDED)
        } else if (observed != TestNotificationStage.AWAITING_UPLOAD ||
            mutableTestStatus.value.stage != TestNotificationStage.UPLOAD_FAILED
        ) {
            mutableTestStatus.value = TestNotificationStatus(observed)
        }
    }

    val retryDelayMillis: Long get() = (platform.retryState.notBefore - platform.now()).takeIf { it in 1..18_000_000L } ?: 0L

    val retryNeeded: Boolean get() =
        !platform.retryState.credentialsRejected &&
            (
                platform.cleanup?.pending == true && platform.resetFinished() ||
                    status.value.readiness in
                    BACKOFF_READINESS +
                    setOf(
                        MirroringReadiness.AWAITING_LISTENER, MirroringReadiness.UNLOCK_REQUIRED,
                        MirroringReadiness.AWAITING_SYNC, MirroringReadiness.CLEANUP_PENDING,
                    )
            )

    val skipSilentNotifications: Boolean get() = platform.skipSilentNotifications

    fun setSkipSilentNotifications(skip: Boolean) {
        platform.skipSilentNotifications = skip
        observationChanged()
    }

    fun appSelection(): List<MirroringAppSelection> {
        val excluded = platform.excludedPackages
        return platform.installedApps().map {
            MirroringAppSelection(it.packageName, it.appName, it.packageName !in excluded)
        }.sortedWith(compareBy<MirroringAppSelection> { it.appName.lowercase() }.thenBy { it.packageName })
    }

    fun setAppSelected(
        packageName: String,
        selected: Boolean,
    ) = setAppsSelected(listOf(packageName), selected)

    /** Selects or excludes several apps in one saved change, such as every app a search shows. */
    fun setAppsSelected(
        packageNames: Collection<String>,
        selected: Boolean,
    ) {
        require(packageNames.none { it.isBlank() })
        if (packageNames.isEmpty()) return
        platform.excludedPackages =
            if (selected) platform.excludedPackages - packageNames.toSet() else platform.excludedPackages + packageNames
        observationChanged()
    }

    fun appsReviewed() {
        platform.appsReviewed = true
        mutableStatus.update { it.copy(appsReviewed = true) }
    }

    fun observationChanged() {
        generation++
        enforceCapturePolicy()
        if (platform.enabled) {
            updateStatus(if (platform.hasAccess()) MirroringReadiness.AWAITING_SYNC else MirroringReadiness.ACCESS_REQUIRED)
        }
    }

    /**
     * A notification, unlock or network event. The runner publishes again afterwards, so the publish in flight may
     * finish; fencing it would let frequent updates keep any publish from committing. Losing access still fences.
     */
    fun sourceObserved() {
        if (platform.enabled && !platform.hasAccess()) observationChanged()
    }

    /** The owner's own request skips the backoff wait and lifts a refused Tailscale login, which only they can fix. */
    fun ownerAsked() {
        retryNow()
        if (platform.retryState.credentialsRejected) platform.retryState = platform.retryState.copy(credentialsRejected = false)
    }

    /** As [ownerAsked], and says at once that it syncs: the last result is no answer to this request. */
    fun syncNow() {
        ownerAsked()
        if (platform.enabled && status.value.readiness in ANSWERED_BY_SYNC) updateStatus(MirroringReadiness.AWAITING_SYNC)
    }

    /** Something happened that makes a sync worth trying now, so it skips the wait. Failures still count toward the next backoff. */
    fun retryNow() {
        if (platform.retryState.notBefore != 0L) platform.retryState = platform.retryState.copy(notBefore = 0)
    }

    /** Whether the receiver [answered] the last request for what browsers sent; a new process doesn't know yet. */
    private var reachable = false

    /**
     * Follows the phone's other requests to the receiver. The first one [answered] after an outage lifts the wait, which may
     * have hours left. Later ones don't: then only the sync fails, and it keeps backing off. True when it lifted a wait.
     */
    fun receiverAnswered(answered: Boolean): Boolean {
        val back = answered && !reachable
        reachable = answered
        if (!back || retryDelayMillis == 0L) return false
        retryNow()
        return true
    }

    fun settingsChanged(enabled: Boolean) {
        generation++
        platform.enabled = enabled
        if (!enabled) requestCleanup(MirroringCleanupState.STOPPED)
        retryNow()
        enforceCapturePolicy()
        updateStatus(
            when {
                !enabled -> MirroringReadiness.STOPPED
                !platform.hasAccess() -> MirroringReadiness.ACCESS_REQUIRED
                else -> MirroringReadiness.AWAITING_SYNC
            },
        )
    }

    private fun requestCleanup(state: MirroringCleanupState) {
        if (platform.cleanup?.state != state) platform.cleanup = MirroringCleanup(state)
    }

    private fun enforceCapturePolicy() {
        if (platform.enabled && !platform.hasAccess()) requestCleanup(MirroringCleanupState.ACCESS_REQUIRED)
    }

    fun authorizationChanged() {
        generation++
        authorityGeneration++
        ownerAsked()
        updateStatus(if (platform.resetFinished()) MirroringReadiness.AWAITING_SYNC else MirroringReadiness.RESETTING)
    }

    fun recipientsChanged() {
        generation++
        authorityGeneration++
        platform.recipientsChanged()
        retryNow()
        updateStatus(MirroringReadiness.RECIPIENT_CHANGE_PENDING)
    }

    suspend fun sourceChanged() =
        mutex.withLock {
            enforceCapturePolicy()
            val current = generation
            val authority = authorityGeneration
            var publishingTest: String? = null
            var pairing: MirroringPairing? = null

            // Read once, after any cleanup: a cleanup advances the receiver's revision.
            suspend fun paired() = (pairing ?: platform.pairing().also { pairing = it }).paired

            fun show(
                readiness: MirroringReadiness,
                time: Long? = null,
            ) {
                if (current == generation) {
                    // Switched off is off, whether or not the receiver could be told yet.
                    val off = readiness == MirroringReadiness.FAILED && !platform.switchedOn
                    updateStatus(if (off) MirroringReadiness.STOPPED else readiness, time)
                }
            }
            try {
                if (!platform.resetFinished()) {
                    show(MirroringReadiness.RESETTING)
                    return@withLock
                }
                if (!platform.storageAvailable()) {
                    show(MirroringReadiness.UNLOCK_REQUIRED)
                    return@withLock
                }
                if (platform.retryState.credentialsRejected) {
                    show(MirroringReadiness.CREDENTIALS_REJECTED)
                    return@withLock
                }
                if (retryDelayMillis > 0) {
                    show(platform.retryState.reason.takeIf { it in BACKOFF_READINESS } ?: MirroringReadiness.FAILED)
                    return@withLock
                }
                if (platform.recoverRecipientChange()) {
                    show(MirroringReadiness.RECIPIENT_CHANGE_PENDING)
                    return@withLock
                }
                val cleanup = platform.cleanup
                if (cleanup?.pending == true) {
                    show(MirroringReadiness.CLEANUP_PENDING)
                    platform.publish(emptyList(), cleanup.state.wireValue) { current == generation }
                    platform.pushedTextsSynced(emptySet())
                    if (current != generation) return@withLock
                    platform.cleanup = cleanup.copy(pending = false)
                    platform.retryState = MirroringRetryState()
                }
                // Asked again after the wait: the owner may have used the switch meanwhile.
                if (platform.undecided && paired() && platform.undecided) platform.enabled = true
                if (!platform.enabled) {
                    show(notRunning)
                    return@withLock
                }
                if (!platform.hasAccess()) {
                    show(MirroringReadiness.ACCESS_REQUIRED)
                    return@withLock
                }
                platform.appsReviewed = true
                if (!paired()) {
                    show(MirroringReadiness.PAIRING_REQUIRED)
                    return@withLock
                }
                if (!platform.listenerConnected()) {
                    show(MirroringReadiness.AWAITING_LISTENER)
                    return@withLock
                }
                if (current != generation || !platform.enabled || !platform.resetFinished()) return@withLock
                platform.cleanup = null
                syncStarted()
                val observation = platform.activeNotifications(MirroringFilter(platform.excludedPackages, platform.skipSilentNotifications))
                val texts = platform.pushedTexts()
                // Pushed texts keep their place; the oldest notifications make room.
                val room = 200 - texts.size
                val sources =
                    observation.records.map {
                        it.copy(
                            notificationTime = normalizedNotificationTime(it.notificationTime),
                        )
                    }.sortedWith(
                        compareByDescending<MirroringSource> {
                            it.notificationTime
                        }.thenBy { it.id },
                    ).take(room).map(::boundedNotification) +
                        texts.map {
                            MirroringSource(
                                it.id, "", "", it.text, it.pushedAt, pushedText = true, browserId = it.browserId, dismissable = true,
                            )
                        }
                // The last result stays until this sync ends, or the status would flicker at every opening and notification.
                val last = status.value
                if (last.readiness in SYNC_RESULTS) {
                    show(last.readiness, last.acceptedAt)
                } else {
                    show(MirroringReadiness.AWAITING_SYNC)
                }
                publishingTest = testAttempt?.takeIf { attempt -> sources.any { it.testAttempt == attempt } }
                if (testAttempt != null) testIncluded = publishingTest != null
                if (publishingTest != null && testStatus.value.stage != TestNotificationStage.UPLOADED) {
                    mutableTestStatus.value = TestNotificationStatus(TestNotificationStage.AWAITING_UPLOAD)
                } else if (testStatus.value.stage == TestNotificationStage.AWAITING_UPLOAD) {
                    mutableTestStatus.value = TestNotificationStatus(TestNotificationStage.NOT_INCLUDED)
                }
                val acceptedAt =
                    platform.publish(sources, "synced", observation.omitted + maxOf(0, observation.records.size - room), pairing) {
                        current == generation
                    }
                syncAccepted()
                platform.pushedTextsSynced(texts.map { it.id }.toSet())
                if (current == generation && platform.resetFinished()) {
                    platform.retryState = MirroringRetryState()
                    show(MirroringReadiness.SYNCED, acceptedAt)
                    if (publishingTest != null && publishingTest == testAttempt) {
                        mutableTestStatus.value = TestNotificationStatus(TestNotificationStage.UPLOADED)
                    } else if (testStatus.value.stage == TestNotificationStage.AWAITING_UPLOAD) {
                        mutableTestStatus.value = TestNotificationStatus(TestNotificationStage.NOT_INCLUDED)
                    }
                }
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                val readiness =
                    when {
                        exception is NotificationCapacityException -> MirroringReadiness.PAYLOAD_TOO_LARGE
                        exception is RecipientRecoveryPendingException -> MirroringReadiness.RECIPIENT_CHANGE_PENDING
                        exception is BrowserUnconfirmedException -> MirroringReadiness.AWAITING_BROWSER
                        exception is UnapprovedRecipientException -> MirroringReadiness.UNAPPROVED_RECIPIENT
                        exception.credentialsRejected() -> MirroringReadiness.CREDENTIALS_REJECTED
                        else -> MirroringReadiness.FAILED
                    }
                val transportFailure = exception is IOException || exception is ReceiverOperationRejected || exception.credentialsRejected()
                if (current == generation || (authority == authorityGeneration && transportFailure)) {
                    if (readiness in BACKOFF_READINESS) {
                        val failures = (platform.retryState.failures + 1).coerceIn(1, 16)
                        val delay = minOf(18_000_000L, 30_000L shl minOf(failures - 1, 10))
                        val failure = syncFailure(exception).takeIf { readiness == MirroringReadiness.FAILED }
                        platform.retryState = MirroringRetryState(failures, platform.now() + delay, reason = readiness, failure = failure)
                    } else if (readiness == MirroringReadiness.CREDENTIALS_REJECTED) {
                        platform.retryState = MirroringRetryState(credentialsRejected = true)
                    }
                }
                show(readiness)
                if (current == generation && publishingTest != null && publishingTest == testAttempt &&
                    testStatus.value.stage != TestNotificationStage.UPLOADED && readiness != MirroringReadiness.AWAITING_BROWSER
                ) {
                    mutableTestStatus.value =
                        TestNotificationStatus(
                            if (exception is IOException) TestNotificationStage.AWAITING_UPLOAD else TestNotificationStage.UPLOAD_FAILED,
                        )
                }
            }
        }
}

internal fun boundedNotification(source: MirroringSource): MirroringSource {
    var remaining = 16_000
    var truncated = source.truncated

    fun text(value: String): String {
        val points = value.codePointCount(0, value.length)
        val count = minOf(points, remaining)
        remaining -= count
        if (points > count) truncated = true
        return value.substring(0, value.offsetByCodePoints(0, count))
    }
    val identification = source.title.ifEmpty { source.expandedTitle }
    val titleReservation = minOf(1_024, identification.codePointCount(0, identification.length))
    remaining -= titleReservation
    val appName = text(source.appName)
    remaining += titleReservation
    val title = text(source.title)
    val expandedTitle = text(source.expandedTitle)
    val body = text(source.body)
    val expandedText = text(source.expandedText)
    val sender = text(source.sender)
    val conversation = text(source.conversation)
    val summaryText = text(source.summaryText)
    val lines = mutableListOf<String>()
    for (line in source.lines) {
        if (remaining == 0) {
            if (line.isNotEmpty()) truncated = true
            continue
        }
        val bounded = text(line)
        if (bounded.isNotEmpty()) lines.add(bounded)
    }
    return source.copy(
        appName = appName,
        title = title,
        expandedTitle = expandedTitle,
        body = body,
        expandedText = expandedText,
        sender = sender,
        conversation = conversation,
        summaryText = summaryText,
        lines = lines,
        truncated = truncated,
    )
}
