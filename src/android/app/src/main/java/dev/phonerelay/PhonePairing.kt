package dev.phonerelay

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

class RecipientRecoveryPendingException : IOException("Saved recipient change is awaiting synchronization")

/** The receiver takes no notifications until the browser approved last confirms, or its approval runs out. */
class BrowserUnconfirmedException : IOException("The approved browser hasn't confirmed")

enum class BrowserManagementReadiness { LOADING, READY, PENDING, FAILED }

data class BrowserManagementStatus(
    val readiness: BrowserManagementReadiness = BrowserManagementReadiness.LOADING,
    val browserIds: List<String> = emptyList(),
    val pendingBrowserId: String? = null,
    val credentialsRejected: Boolean = false,
    /** Listed by the receiver without a standing approval on this phone for that key; publication refuses them. */
    val unapprovedBrowserIds: List<String> = emptyList(),
    /** What this phone and the receiver know about each listed browser. */
    val details: Map<String, BrowserDetails> = emptyMap(),
)

/** A listed browser's name on this phone, and when the receiver says it was paired and last seen; null when unknown. */
data class BrowserDetails(val name: String? = null, val pairedAt: Long? = null, val lastSeenAt: Long? = null)

enum class SetupPhase { EMPTY, PENDING, ENROLLED, AWAIT_BROWSER, PAIRED, FAILED }

/** Why a [SetupPhase.FAILED] operation failed. [reason] is a network failure's text, never one that could hold a code. */
data class SetupFailure(
    val reason: String? = null,
    val refusal: ScanRefusal? = null,
    /** The receiver refused the operation for good, so repeating it cannot help. */
    val refused: Boolean = false,
    val loginRefused: Boolean = false,
    /** The browser never confirmed the approval. */
    val unfinished: Boolean = false,
)

/** [enrolling]: a [SetupPhase.PENDING] operation is this phone's own enrollment rather than a browser approval. */
data class SetupStatus(
    val phase: SetupPhase,
    val origin: String? = null,
    val enrolling: Boolean = false,
    val failure: SetupFailure? = null,
)

enum class ScanTask { ENROLL_PHONE, APPROVE_BROWSER }

/** Opaque consent preview: no mutable JSON, token-bearing toString, or copy operation. */
sealed class PairingPreview(
    val task: ScanTask,
    val origin: String,
    val browserId: String?,
    val requestId: String?,
    /** The browser's own suggested name, when it is one this phone accepts. */
    val suggestedName: String?,
)

private class ScannedPreview(
    val code: String,
    val owner: String,
    task: ScanTask,
    origin: String,
    browserId: String?,
    requestId: String?,
    suggestedName: String?,
) : PairingPreview(task, origin, browserId, requestId, suggestedName)

enum class ScanRefusal { UNREADABLE, ENROLLMENT_NEEDED, BROWSER_NEEDED, EXPIRED, OTHER_RECEIVER, REVOKING, APPROVAL_OPEN }

internal class ScanRefusedException(val refusal: ScanRefusal) : IllegalArgumentException()

sealed interface ScanOutcome {
    data class Ready(val preview: PairingPreview) : ScanOutcome

    /** [check] is the app source location that rejected the code, never exception text that could hold QR content. */
    data class Failed(val refusal: ScanRefusal, val check: String? = null) : ScanOutcome
}

interface PhoneSetup {
    suspend fun saved(): SetupStatus

    /** An enrollment code on a phone with no identity also supplies the receiver's address; every other code must match it. */
    suspend fun preview(text: String): ScanOutcome

    /** [name] is the owner's name for an approved browser; a browser approval without one stores none. */
    suspend fun approve(
        preview: PairingPreview,
        name: String? = null,
    ): SetupStatus

    suspend fun retry(): SetupStatus

    suspend fun discardApproval(): SetupStatus
}

interface BrowserManagement {
    val status: StateFlow<BrowserManagementStatus>

    suspend fun refresh()

    suspend fun revoke(browserId: String)

    /** Renames a browser this phone approved; false, with nothing changed, when it cannot. */
    suspend fun rename(
        browserId: String,
        name: String,
    ): Boolean
}

enum class RevocationRecovery { NONE, RECOVERED, PENDING, CREDENTIALS_REJECTED, FAILED }

fun interface SavedRevocationRecovery {
    suspend fun recover(): RevocationRecovery
}

enum class BrowserConfirmation { PAIRED, STOPPED }

fun interface BrowserConfirmationCheck {
    /**
     * Polls the last acknowledged browser approval until [deadline]. When the browser confirms, runs the
     * recipient change and returns [BrowserConfirmation.PAIRED]; any other end returns [BrowserConfirmation.STOPPED].
     */
    suspend fun await(deadline: Long): BrowserConfirmation
}

/** Existing external storage, cryptography, transport and caller-context variation. */
internal interface PhonePairingPlatform {
    /** Throws unless the person can still consent: the setup screen is resumed and the phone unlocked. */
    fun requireConsent()

    fun now(): Long

    suspend fun createSigningKey(installation: String): JSONObject

    suspend fun prepareReset(state: JSONObject)

    fun authorized(): Boolean

    suspend fun read(): JSONObject?

    /** Callers check [authorized] or [requireConsent] first; a change the owner confirmed is saved even after the screen closes. */
    suspend fun save(state: JSONObject)

    suspend fun sign(command: JSONObject): String

    suspend fun call(
        state: JSONObject,
        path: String,
        body: JSONObject? = null,
    ): JSONObject

    suspend fun changed()

    /** The receiver accepted this installation's enrollment; the connection check confirms it next. */
    suspend fun enrolled() {}

    /** A browser approval is saved and about to be sent: from here on it has to finish, even if the app is left now. */
    suspend fun approvalSaved() {}

    /** The receiver has an approval that was finished in the background; the browser confirms it next. */
    suspend fun approvalFinished() {}

    /**
     * The phone gave up an approval without its browser pairing, so a sync is worth trying. The receiver may still refuse it
     * for a while: it holds an approval that the owner discarded until that runs out.
     */
    suspend fun approvalLapsed() {}

    suspend fun pause(millis: Long) = delay(millis)
}

/** Owns durable identity commands; Android consent and presentation remain outside. */
internal class PhonePairing(private val platform: PhonePairingPlatform) {
    companion object {
        // Across views and instances; publication deliberately does not acquire this mutex.
        private val commands = Mutex()

        /** Longest time a browser pairing request, and so an approval of it, stays open. */
        const val APPROVAL_LIFETIME_MILLIS = 300_000L
        const val CONFIRMATION_POLL_MILLIS = 5_000L
        const val CONFIRMATION_RETRY_MILLIS = 15_000L
    }

    private enum class ConfirmationStep { PAIRED, WAITING, FAILED, STOPPED }

    private val managementStatus = MutableStateFlow(BrowserManagementStatus())
    val management: BrowserManagement =
        object : BrowserManagement {
            override val status: StateFlow<BrowserManagementStatus> = managementStatus

            override suspend fun refresh() {
                manage(recoveryOnly = false)
            }

            override suspend fun revoke(browserId: String) {
                if (confirmed { beginRevocation(browserId, it) }) manage(recoveryOnly = false)
            }

            override suspend fun rename(
                browserId: String,
                name: String,
            ): Boolean =
                confirmed { allowed ->
                    try {
                        check(allowed)
                        val state = platform.read() ?: return@confirmed false
                        if (!state.optBoolean("enrolled") || !PairingProtocol.rename(state, browserId, name)) return@confirmed false
                        platform.save(state)
                        val current = managementStatus.value
                        val name = EnrolledInstallation.of(state)?.browserName(browserId)
                        val renamed = (current.details[browserId] ?: BrowserDetails()).copy(name = name)
                        managementStatus.value = current.copy(details = current.details + (browserId to renamed))
                        true
                    } catch (exception: Exception) {
                        if (exception is CancellationException) throw exception
                        false
                    }
                }
        }
    val recovery = SavedRevocationRecovery { manage(recoveryOnly = true) }
    val confirmation = BrowserConfirmationCheck { deadline -> awaitBrowser(deadline) }

    val setup: PhoneSetup =
        object : PhoneSetup {
            override suspend fun saved(): SetupStatus =
                setupOperation {
                    val state = platform.read()
                    if (state == null) {
                        SetupStatus(SetupPhase.EMPTY)
                    } else {
                        if (state.has("pending")) {
                            status(state, SetupPhase.PENDING).copy(enrolling = !state.optBoolean("enrolled"))
                        } else {
                            status(state, SetupPhase.ENROLLED)
                        }
                    }
                }

            override suspend fun preview(text: String): ScanOutcome =
                commands.withLock {
                    try {
                        platform.requireConsent()
                        val state = platform.read()
                        // A phone with no identity takes its owner ID and receiver address from the enrollment code.
                        val code = PairingProtocol.scan(text, state?.getString("origin"), state?.getString("owner"), platform.now())
                        val owner = code.getString("owner")
                        val enrollment = code.getString("type") == "enroll-phone"
                        if (enrollment) {
                            if (state != null) throw ScanRefusedException(ScanRefusal.BROWSER_NEEDED)
                        } else {
                            if (state == null) throw ScanRefusedException(ScanRefusal.ENROLLMENT_NEEDED)
                            if (state.has("revocation")) throw ScanRefusedException(ScanRefusal.REVOKING)
                            requireApprovalIdentity(state, code, owner)
                            if (state.getString("installation") != code.getString("installation")) {
                                throw ScanRefusedException(ScanRefusal.OTHER_RECEIVER)
                            }
                        }
                        platform.requireConsent()
                        ScanOutcome.Ready(
                            ScannedPreview(
                                code.toString(),
                                owner,
                                if (enrollment) ScanTask.ENROLL_PHONE else ScanTask.APPROVE_BROWSER,
                                code.getString("origin"),
                                code.optString("browserId").takeUnless { enrollment },
                                code.optString("requestId").takeUnless { enrollment },
                                PairingProtocol.suggestedName(code).takeUnless { enrollment },
                            ),
                        )
                    } catch (exception: Exception) {
                        if (exception is CancellationException) throw exception
                        ScanOutcome.Failed(
                            (exception as? ScanRefusedException)?.refusal ?: ScanRefusal.UNREADABLE,
                            exception.stackTrace.firstOrNull { it.className.startsWith("dev.phonerelay") }
                                ?.let { "${it.fileName}:${it.lineNumber}" },
                        )
                    }
                }

            override suspend fun approve(
                preview: PairingPreview,
                name: String?,
            ): SetupStatus =
                setupOperation {
                    val scanned = preview as ScannedPreview
                    val owner = scanned.owner
                    platform.requireConsent()
                    var state = platform.read()
                    val code =
                        PairingProtocol.scan(
                            scanned.code,
                            state?.getString("origin"),
                            state?.getString("owner") ?: owner,
                            platform.now(),
                        )
                    val enrollment = code.getString("type") == "enroll-phone"
                    if (enrollment) {
                        require(state == null)
                        val installation = UUID.randomUUID().toString()
                        state =
                            JSONObject().put("owner", owner).put("origin", code.getString("origin"))
                                .put("installation", installation).put("enrolled", false)
                                .put(PairingProtocol.APPROVED_BROWSERS, JSONObject())
                        state.put("publicKey", platform.createSigningKey(installation))
                            .put(PairingProtocol.SIGNS_WHILE_LOCKED, true)
                        state.put("enrollmentHash", PairingProtocol.digest(code.getString("token")))
                    } else {
                        requireApprovalIdentity(state, code, owner)
                        // One at a time: the receiver takes no other approval, and this one must not hide how that one ends.
                        if (state!!.has(PairingProtocol.UNCONFIRMED_BROWSER) &&
                            checkApproval(state, platform::requireConsent) == ConfirmationStep.WAITING
                        ) {
                            throw ScanRefusedException(ScanRefusal.APPROVAL_OPEN)
                        }
                    }
                    val confirmed = name?.let { requireNotNull(PairingProtocol.browserName(it)) { "Browser name" } }
                    val identity = state!!
                    val command =
                        if (enrollment) {
                            PairingProtocol.enrollment(code, identity.getString("installation"), identity.getJSONObject("publicKey"))
                        } else {
                            val live = platform.call(identity, "/api/mirroring/pairings/${code.getString("requestId")}")
                            PairingProtocol.matchRequest(code, live, identity.getString("installation"))
                            val session = platform.call(identity, "/api/mirroring/session")
                            PairingProtocol.matchSession(identity, session)
                            val phone = session.getJSONObject("phone")
                            platform.requireConsent()
                            withContext(Dispatchers.Default) {
                                PairingProtocol.approval(
                                    code,
                                    identity.getJSONObject("publicKey"),
                                    phone.getLong("sequence") + 1,
                                    phone.getLong("epoch") + 1,
                                    confirmed,
                                )
                            }.also {
                                identity.put("lastRequest", code.getString("requestId"))
                                    .put(PairingProtocol.UNCONFIRMED_BROWSER, code.getString("browserId"))
                                // Pin the key scanned from the browser's screen, never one the receiver supplies later.
                                PairingProtocol.approve(
                                    identity,
                                    session,
                                    code.getString("browserId"),
                                    code.getJSONObject("publicKey"),
                                    confirmed,
                                )
                            }
                        }
                    platform.requireConsent()
                    val body = JSONObject().put("jws", platform.sign(command))
                    if (enrollment) body.put("token", code.getString("token"))
                    identity.put(
                        "pending",
                        JSONObject().put("path", if (enrollment) "/api/mirroring/enroll" else "/api/mirroring/approvals").put("body", body),
                    )
                    platform.save(identity)
                    if (!enrollment) platform.approvalSaved()
                    sendPending(identity)
                }

            override suspend fun retry(): SetupStatus =
                setupOperation {
                    val state = platform.read() ?: error("No identity")
                    platform.requireConsent()
                    if (state.has("pending")) {
                        sendPending(state)
                    } else {
                        val session = platform.call(state, "/api/mirroring/session")
                        PairingProtocol.matchSession(state, session)
                        val step = if (state.has("lastRequest")) checkApproval(state, platform::requireConsent) else null
                        platform.requireConsent()
                        if (step == ConfirmationStep.PAIRED) platform.changed()
                        status(
                            state,
                            when (step) {
                                ConfirmationStep.PAIRED -> SetupPhase.PAIRED
                                ConfirmationStep.WAITING -> SetupPhase.AWAIT_BROWSER
                                else -> SetupPhase.ENROLLED
                            },
                        )
                    }
                }

            override suspend fun discardApproval(): SetupStatus =
                setupOperation {
                    platform.requireConsent()
                    val state = platform.read() ?: error("No identity")
                    require(state.getBoolean("enrolled") && !state.has("revocation"))
                    // A sync may have delivered the approval while the screen still offered this.
                    require(state.has("pending") || state.has(PairingProtocol.UNCONFIRMED_BROWSER))
                    platform.requireConsent()
                    lapse(state)
                    status(state, SetupPhase.ENROLLED)
                }
        }

    private fun requireApprovalIdentity(
        state: JSONObject?,
        code: JSONObject,
        owner: String,
    ) {
        require(state != null && state.getBoolean("enrolled") && !state.has("pending") && !state.has("revocation"))
        require(state.getString("owner") == owner && state.getString("origin") == code.getString("origin"))
    }

    /** Sends the exact bytes the owner approved, while [requireAllowed] doesn't throw. */
    private suspend fun sendPending(
        state: JSONObject,
        requireAllowed: () -> Unit = platform::requireConsent,
    ): SetupStatus {
        requireAllowed()
        val pending = state.getJSONObject("pending")
        if (pending.getString("path") == "/api/mirroring/enroll") platform.prepareReset(state)
        val result =
            try {
                platform.call(state, pending.getString("path"), pending.getJSONObject("body"))
            } catch (exception: ReceiverOperationRejected) {
                // An approval that can never succeed would only keep the other browsers from syncing.
                if (state.optBoolean("enrolled") && exception.definitive && !exception.loginRefused) lapse(state)
                throw exception
            }
        requireAllowed()
        if (pending.getString("path") == "/api/mirroring/enroll") {
            val phone = result.getJSONObject("phone")
            require(phone.getString("installation") == state.getString("installation"))
            require(
                PairingProtocol.publicKey(phone.getJSONObject("publicKey")) == PairingProtocol.publicKey(state.getJSONObject("publicKey")),
            )
            state.put("enrolled", true)
        } else {
            require(result.getString("requestId") == state.getString("lastRequest"))
        }
        state.remove("pending")
        platform.save(state)
        if (pending.getString("path") == "/api/mirroring/enroll") platform.enrolled()
        return status(state, if (state.has("lastRequest")) SetupPhase.AWAIT_BROWSER else SetupPhase.ENROLLED)
    }

    private fun status(
        state: JSONObject,
        phase: SetupPhase,
    ) = SetupStatus(phase, state.getString("origin"))

    private suspend fun setupOperation(block: suspend () -> SetupStatus): SetupStatus =
        commands.withLock {
            try {
                block()
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                val rejection = exception as? ReceiverOperationRejected
                SetupStatus(
                    SetupPhase.FAILED,
                    failure =
                        SetupFailure(
                            // Only transport failures: a parser or signing error could quote the scanned code.
                            reason = exception.takeIf { it is IOException || rejection != null }?.let(::failureReason),
                            refusal = (exception as? ScanRefusedException)?.refusal,
                            refused = rejection?.definitive == true && !rejection.loginRefused,
                            loginRefused = rejection?.loginRefused == true,
                        ),
                )
            }
        }

    /** Finishes an approval that leaving the app or the network interrupted; one the receiver refuses for good is gone. */
    private suspend fun finishApproval(state: JSONObject) {
        try {
            sendPending(state) { check(platform.authorized()) }
        } catch (exception: ReceiverOperationRejected) {
            if (state.has("pending")) throw exception
            return
        }
        platform.approvalFinished()
    }

    /**
     * Asks the receiver how the last approval stands, and settles it when it is over: [ConfirmationStep.WAITING] until the
     * browser confirms, [ConfirmationStep.PAIRED] once it has, [ConfirmationStep.STOPPED] after any other end, such as
     * expiry. Changes nothing when [requireAllowed] throws.
     */
    private suspend fun checkApproval(
        state: JSONObject,
        requireAllowed: () -> Unit = { check(platform.authorized()) },
    ): ConfirmationStep {
        val request = state.getString("lastRequest")
        val live =
            try {
                platform.call(state, "/api/mirroring/pairings/$request")
            } catch (exception: ReceiverOperationRejected) {
                // Anything but expired or removed says nothing about the approval.
                if (exception.status != 410 && exception.status != 404) throw exception
                null
            }
        requireAllowed()
        val step =
            when (live?.takeIf { it.getString("requestId") == request }?.getString("status")) {
                "approved" -> ConfirmationStep.WAITING
                // Never publish to a browser this phone has not approved with the scanned key.
                "paired" ->
                    if (PairingProtocol.approvedBrowsers(state)?.has(live.getString("browserId")) == true) {
                        ConfirmationStep.PAIRED
                    } else {
                        ConfirmationStep.STOPPED
                    }
                else -> ConfirmationStep.STOPPED
            }
        if (step != ConfirmationStep.WAITING) settleApproval(state, paired = step == ConfirmationStep.PAIRED)
        return step
    }

    /** Records how an approval ended, once: a browser that is [paired] keeps its key whatever the receiver says later. */
    private suspend fun settleApproval(
        state: JSONObject,
        paired: Boolean,
    ) {
        if (!state.has(PairingProtocol.UNCONFIRMED_BROWSER)) return
        if (!paired) return lapse(state)
        state.remove(PairingProtocol.UNCONFIRMED_BROWSER)
        platform.save(state)
    }

    /** Forgets an approval that ended without its browser pairing. */
    private suspend fun lapse(state: JSONObject) {
        PairingProtocol.dropApproval(state)
        platform.save(state)
        platform.approvalLapsed()
    }

    /** Settles an approval whose end nobody was waiting for, such as one that expired while the phone was offline. */
    private suspend fun settleOpenApproval(state: JSONObject) {
        if (!state.has(PairingProtocol.UNCONFIRMED_BROWSER) || state.has("pending")) return
        try {
            checkApproval(state)
        } catch (exception: Exception) {
            if (exception is CancellationException) throw exception
        }
    }

    /**
     * Runs a [change] the owner just confirmed, telling it whether that was allowed. Leaving the screen while another
     * operation holds the lock doesn't take the confirmation back.
     */
    private suspend fun confirmed(change: suspend (allowed: Boolean) -> Boolean): Boolean {
        val allowed = platform.authorized()
        return withContext(NonCancellable) { commands.withLock { change(allowed) } }
    }

    /** Saves the revocation before any network request; true once it is saved. */
    private suspend fun beginRevocation(
        browserId: String,
        allowed: Boolean,
    ): Boolean {
        val current = managementStatus.value
        return try {
            check(allowed)
            val state = platform.read() ?: error("Enroll first")
            require(state.getBoolean("enrolled") && !state.has("revocation") && browserId in current.browserIds)
            // The receiver cancels an approval the browser hasn't confirmed with any revocation, so this one is not sent anymore.
            // Whether the browser had confirmed is checked once the receiver has the revocation.
            state.remove("pending")
            platform.save(state.put("revocation", JSONObject().put("browserId", browserId)))
            platform.changed()
            managementStatus.value =
                BrowserManagementStatus(
                    BrowserManagementReadiness.PENDING,
                    current.browserIds - browserId,
                    browserId,
                    details = current.details - browserId,
                )
            true
        } catch (exception: Exception) {
            if (exception is CancellationException) throw exception
            managementStatus.value = current.copy(readiness = BrowserManagementReadiness.FAILED)
            false
        }
    }

    private suspend fun saveRevocation(state: JSONObject) {
        // Fence publication even if cancellation arrives immediately after the durable write.
        // Only the write + invalidation is non-cancellable, never signing or transport.
        withContext(NonCancellable) {
            check(platform.authorized())
            platform.save(state)
            platform.changed()
        }
        currentCoroutineContext().ensureActive()
    }

    private suspend fun manage(recoveryOnly: Boolean): RevocationRecovery =
        commands.withLock {
            var state: JSONObject? = null
            try {
                if (recoveryOnly) {
                    state = platform.read()
                    if (state?.optBoolean("enrolled") == true && state.has("pending")) finishApproval(state)
                    if (state?.has("revocation") != true) {
                        state?.let {
                            settleOpenApproval(it)
                            adoptLegacyApprovals(it)
                        }
                        return@withLock RevocationRecovery.NONE
                    }
                    // Fence saved exclusion before any recovery network work or readiness failure.
                    platform.changed()
                }
                check(platform.authorized())
                if (!recoveryOnly) state = platform.read()
                var identity = state ?: error("Enroll first")
                require(identity.getBoolean("enrolled"))
                if (identity.has("pending")) finishApproval(identity)
                if (identity.has("revocation")) {
                    var pending = identity.getJSONObject("revocation")
                    val target = pending.getString("browserId")
                    managementStatus.value =
                        managementStatus.value.copy(readiness = BrowserManagementReadiness.PENDING, pendingBrowserId = target)
                    platform.changed()
                    if (!pending.has("jws")) {
                        val session = managementSession(identity)
                        require(target in PairingProtocol.recipientIds(session))
                        val phone = session.getJSONObject("phone")
                        val command =
                            JSONObject().put("protocol", PairingProtocol.VERSION).put("type", "revoke-browser")
                                .put("origin", identity.getString("origin")).put("owner", identity.getString("owner"))
                                .put("installation", identity.getString("installation")).put("browserId", target)
                                .put("sequence", phone.getLong("sequence") + 1).put("epoch", phone.getLong("epoch") + 1)
                        require(
                            command.getLong("sequence") in 1..9_007_199_254_740_991L &&
                                command.getLong("epoch") in 1..9_007_199_254_740_991L,
                        )
                        val jws = platform.sign(command)
                        check(platform.authorized())
                        pending = JSONObject(pending.toString()).put("jws", jws)
                        val updated = JSONObject(identity.toString()).put("revocation", pending)
                        saveRevocation(updated)
                        identity = updated
                        state = identity
                    }
                    check(platform.authorized())
                    val result =
                        try {
                            platform.call(identity, "/api/mirroring/revocations", JSONObject().put("jws", pending.getString("jws")))
                        } catch (exception: ReceiverOperationRejected) {
                            if (exception.status == 409) {
                                val updated = JSONObject(identity.toString())
                                updated.getJSONObject("revocation").remove("jws")
                                saveRevocation(updated)
                                state = updated
                            }
                            throw exception
                        }
                    check(platform.authorized())
                    require(result.getString("jws") == pending.getString("jws") && result.getString("browserId") == target)
                    val acknowledged =
                        JSONObject(identity.toString()).apply {
                            remove("revocation")
                            PairingProtocol.unapprove(this, target)
                        }
                    saveRevocation(acknowledged)
                    identity = acknowledged
                    state = identity
                }
                settleOpenApproval(identity)
                val session = managementSession(identity)
                check(platform.authorized())
                val ids = PairingProtocol.recipientIds(session)
                val enrolled = checkNotNull(EnrolledInstallation.of(identity))
                val times = PairingProtocol.recipientTimes(session)
                managementStatus.value =
                    BrowserManagementStatus(
                        BrowserManagementReadiness.READY,
                        ids,
                        unapprovedBrowserIds = enrolled.unapprovedBrowsers(session),
                        details = ids.associateWith { BrowserDetails(enrolled.browserName(it), times[it]?.first, times[it]?.second) },
                    )
                RevocationRecovery.RECOVERED
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                val pending = state?.optJSONObject("revocation")
                managementStatus.value =
                    managementStatus.value.copy(
                        readiness = if (pending != null) BrowserManagementReadiness.PENDING else BrowserManagementReadiness.FAILED,
                        pendingBrowserId = pending?.getString("browserId"),
                        credentialsRejected = exception.credentialsRejected(),
                    )
                when {
                    exception.credentialsRejected() -> RevocationRecovery.CREDENTIALS_REJECTED
                    recoveryOnly && state == null -> RevocationRecovery.FAILED
                    else -> RevocationRecovery.PENDING
                }
            }
        }

    /**
     * Installations paired before the phone pinned approved keys record the receiver's current
     * recipients once (trust on first use). Until that succeeds, publication stays refused.
     */
    private suspend fun adoptLegacyApprovals(state: JSONObject) {
        if (PairingProtocol.approvedBrowsers(state) != null || !state.optBoolean("enrolled") || state.has("pending")) return
        try {
            val session = managementSession(state)
            val adopted = PairingProtocol.adopt(JSONObject(state.toString()), session)
            check(platform.authorized())
            platform.save(adopted)
        } catch (exception: Exception) {
            if (exception is CancellationException) throw exception
        }
    }

    private suspend fun awaitBrowser(deadline: Long): BrowserConfirmation {
        var requestId: String? = null
        while (true) {
            // The last check comes after the deadline: only the receiver's answer that the approval ran out ends it on the phone.
            val last = platform.now() >= deadline
            val step =
                commands.withLock {
                    try {
                        check(platform.authorized())
                        val state = platform.read()
                        // A reset, an unacknowledged or superseded approval, or a revocation ends the check.
                        if (state == null || !state.optBoolean("enrolled") ||
                            state.has("pending") || state.has("revocation") || !state.has("lastRequest") ||
                            (requestId != null && requestId != state.getString("lastRequest"))
                        ) {
                            return@withLock ConfirmationStep.STOPPED
                        }
                        requestId = state.getString("lastRequest")
                        checkApproval(state).also { if (it == ConfirmationStep.PAIRED) platform.changed() }
                    } catch (exception: Exception) {
                        if (exception is CancellationException) throw exception
                        when {
                            !platform.authorized() -> ConfirmationStep.STOPPED
                            // Credentials rejected: waiting cannot help.
                            exception is ReceiverOperationRejected && exception.definitive -> ConfirmationStep.STOPPED
                            else -> ConfirmationStep.FAILED
                        }
                    }
                }
            when (step) {
                ConfirmationStep.PAIRED -> return BrowserConfirmation.PAIRED
                ConfirmationStep.STOPPED -> return BrowserConfirmation.STOPPED
                ConfirmationStep.WAITING -> if (last) return BrowserConfirmation.STOPPED else platform.pause(CONFIRMATION_POLL_MILLIS)
                ConfirmationStep.FAILED -> if (last) return BrowserConfirmation.STOPPED else platform.pause(CONFIRMATION_RETRY_MILLIS)
            }
        }
    }

    private suspend fun managementSession(state: JSONObject): JSONObject {
        check(platform.authorized())
        val session = platform.call(state, "/api/mirroring/session")
        PairingProtocol.matchSession(state, session)
        check(platform.authorized())
        return session
    }
}
