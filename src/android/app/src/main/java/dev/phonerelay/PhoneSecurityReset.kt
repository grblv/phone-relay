package dev.phonerelay

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

internal enum class PhoneResetStatus { NONE, PENDING, FAILED, LOCAL_FAILED, UNAVAILABLE }

/** Disconnecting never waits for transport. Recovery has no receiver credentials or private keys. */
internal class PhoneSecurityReset(
    private val store: PhoneResetStore,
    private val prepareLegacy: () -> Unit,
    private val forgetConnection: () -> Unit,
    private val send: suspend (origin: String, jws: String) -> JSONObject,
) {
    private val mutableStatus = MutableStateFlow(store.status())
    val status: StateFlow<PhoneResetStatus> = mutableStatus
    private val retry = Mutex()

    fun refresh(): PhoneResetStatus = store.status().also { mutableStatus.value = it }

    @Synchronized fun disconnect() {
        try {
            store.begin(prepareLegacy = prepareLegacy)
            store.finishLocal()
        } finally {
            try {
                forgetConnection()
                store.connectionForgotten()
            } finally {
                mutableStatus.value = store.status()
            }
        }
    }

    @Synchronized fun resumeLocalReset() {
        try {
            if (store.localPending || store.connectionPending) {
                try {
                    if (store.localPending) store.finishLocal()
                } finally {
                    if (store.connectionPending) {
                        forgetConnection()
                        store.connectionForgotten()
                    }
                }
            }
        } finally {
            mutableStatus.value = store.status()
        }
    }

    /** The owner sets the phone up again without waiting for the receiver; [recover] keeps trying to reach it. */
    @Synchronized fun setUpAnyway() {
        try {
            store.setAside()
        } finally {
            mutableStatus.value = store.status()
        }
    }

    /** The receivers that haven't confirmed a reset [setUpAnyway] stopped waiting for. */
    fun unconfirmedReceivers(): List<String> = store.unconfirmed().map { it.getString("origin") }.distinct()

    private suspend fun destroy(authority: JSONObject) {
        val jws = authority.getString("jws")
        val response = send(authority.getString("origin"), jws)
        require(response.getString("installation") == authority.getString("installation") && response.getBoolean("reset"))
        store.acknowledge(jws)
    }

    /** True means durable work remains. */
    suspend fun recover(): Boolean =
        retry.withLock {
            try {
                resumeLocalReset()
                store.pending()?.let { destroy(it) }
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                store.failed()
            } finally {
                mutableStatus.value = store.status()
            }
            for (authority in store.unconfirmed()) {
                try {
                    destroy(authority)
                } catch (exception: Exception) {
                    if (exception is CancellationException) throw exception
                    // One receiver that is gone doesn't hold up the others; the phone connection screen names it.
                }
            }
            store.localPending || store.connectionPending || store.pending() != null || store.unconfirmed().isNotEmpty()
        }
}
