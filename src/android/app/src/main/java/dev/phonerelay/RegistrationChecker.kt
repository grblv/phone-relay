package dev.phonerelay

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

const val CONNECTION_CHECK_INTERVAL_MS = 24 * 60 * 60 * 1000L

internal val setUpLostProblem =
    ConnectionProblem("This phone is no longer set up with your receiver. Set it up again.", requiresSetup = true, retryable = false)

/** The receiver confirmed this phone's enrollment under [owner]. */
data class RegistrationReceipt(val owner: String)

/** [requiresSetup] means the owner has to set the phone up again, unless a later check succeeds after all. */
data class ConnectionProblem(val reason: String, val requiresSetup: Boolean, val retryable: Boolean)

open class ConnectionCheckException(val problem: ConnectionProblem, cause: Throwable? = null) : Exception(problem.reason, cause)

data class RegistrationCheckState(
    val expectedOwner: String? = null,
    val generation: Long = 0,
    val receipt: RegistrationReceipt? = null,
    val problem: ConnectionProblem? = null,
    val notified: Boolean = false,
)

sealed interface ConnectionStatus {
    data object Registered : ConnectionStatus

    data object Unregistered : ConnectionStatus

    data object NotEnrolled : ConnectionStatus

    data class Failed(val problem: ConnectionProblem) : ConnectionStatus
}

enum class ConnectionCheck { APP_OPEN, PERIODIC, UPDATE }

interface RegistrationGateway {
    /** The owner ID of this phone's enrolled installation, or null before enrollment and after a reset. */
    suspend fun currentOwner(): String?

    /** Confirms the receiver holds this phone's enrollment for [owner]; throws [ConnectionCheckException] otherwise. */
    suspend fun confirm(owner: String)
}

interface RegistrationCheckStore {
    fun read(): RegistrationCheckState

    fun update(change: (RegistrationCheckState) -> RegistrationCheckState): RegistrationCheckState
}

interface ConnectionAlerts {
    fun show(problem: ConnectionProblem): Boolean

    fun clear()
}

/** Confirms the enrolled installation with its receiver. The enrollment's owner ID keys each receipt. */
class RegistrationChecker(
    private val gateway: RegistrationGateway,
    private val store: RegistrationCheckStore,
    private val alerts: ConnectionAlerts,
) {
    private data class Session(val owner: String, val generation: Long)

    private val mutex = Mutex()

    /**
     * The last check found no enrollment on this phone, so the next one it finds is new.
     * shortcut: forgotten with the process, so a lost setup can show until the first check after a new one; save it if that matters.
     */
    private var enrollmentMissing = false
    private val stateLock = Any()
    private val mutableStatus = MutableStateFlow(localStatus())
    val status: StateFlow<ConnectionStatus> = mutableStatus.asStateFlow()

    /** Whether this phone has been seen set up and not since disconnected. Reads no encrypted state. */
    val connected: Boolean
        get() = synchronized(stateLock) { store.read().expectedOwner != null }

    /** Ends tracking for **Disconnect this phone**; a check in flight cannot acknowledge or report afterwards. */
    fun forget() {
        synchronized(stateLock) {
            store.update {
                it.copy(expectedOwner = null, generation = it.generation + 1, receipt = null, problem = null, notified = false)
            }
            alerts.clear()
            publish(ConnectionStatus.NotEnrolled)
        }
    }

    suspend fun check(reason: ConnectionCheck): ConnectionStatus =
        mutex.withLock {
            val owner =
                try {
                    gateway.currentOwner()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    return@withLock synchronized(stateLock) {
                        report(ConnectionProblem(failureReason(failure), requiresSetup = false, retryable = true), reason)
                    }
                }
            val session =
                synchronized(stateLock) {
                    val previous = store.read()
                    if (owner == null) {
                        enrollmentMissing = true
                        return@withLock if (previous.expectedOwner == null) {
                            publish(ConnectionStatus.NotEnrolled)
                        } else {
                            report(setUpLostProblem, reason)
                        }
                    }
                    // A receiver that no longer knows this phone starts no new episode: that problem stays until it says otherwise.
                    val state =
                        if (previous.expectedOwner != owner || enrollmentMissing) {
                            enrollmentMissing = false
                            alerts.clear()
                            store.update {
                                it.copy(
                                    expectedOwner = owner,
                                    generation = it.generation + 1,
                                    receipt = null,
                                    problem = null,
                                    notified = false,
                                )
                            }.also { publish(localStatus()) }
                        } else {
                            previous
                        }
                    Session(owner, state.generation)
                }
            try {
                gateway.confirm(session.owner)
                synchronized(stateLock) {
                    staleResult(session)?.let { return@withLock it }
                    store.update { it.copy(receipt = RegistrationReceipt(session.owner), problem = null, notified = false) }
                    alerts.clear()
                    publish(ConnectionStatus.Registered)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: ConnectionCheckException) {
                synchronized(stateLock) {
                    if (!matches(session)) publish(localStatus()) else report(failure.problem, reason)
                }
            } catch (failure: Exception) {
                synchronized(stateLock) {
                    if (!matches(session)) {
                        publish(localStatus())
                    } else {
                        report(ConnectionProblem(failureReason(failure), requiresSetup = false, retryable = true), reason)
                    }
                }
            }
        }

    private fun matches(session: Session): Boolean {
        val state = store.read()
        return state.generation == session.generation && state.expectedOwner == session.owner
    }

    private fun staleResult(session: Session): ConnectionStatus? = if (matches(session)) null else publish(localStatus())

    private fun localStatus(): ConnectionStatus {
        val state = store.read()
        state.problem?.let { return ConnectionStatus.Failed(it) }
        val owner = state.expectedOwner ?: return ConnectionStatus.NotEnrolled
        return if (state.receipt?.owner == owner) ConnectionStatus.Registered else ConnectionStatus.Unregistered
    }

    private fun report(
        problem: ConnectionProblem,
        reason: ConnectionCheck,
    ): ConnectionStatus {
        val state = store.update { it.copy(problem = problem) }
        val background = reason == ConnectionCheck.PERIODIC || reason == ConnectionCheck.UPDATE
        if (!problem.retryable && background && !state.notified && alerts.show(problem)) {
            store.update { it.copy(notified = true) }
        }
        return publish(ConnectionStatus.Failed(problem))
    }

    private fun publish(value: ConnectionStatus): ConnectionStatus {
        mutableStatus.value = value
        return value
    }
}
