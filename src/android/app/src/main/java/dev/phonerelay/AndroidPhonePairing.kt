package dev.phonerelay

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Construction exposes only the tasks authorized by each caller's existing context. */
internal object AndroidPhonePairing {
    fun setup(
        context: Context,
        requireConsent: () -> Unit,
        changed: suspend () -> Unit,
    ): PhoneSetup = PhonePairing(Platform(context, consent = requireConsent, changed = changed)).setup

    /** Authority ends with a reset, or when [authorized] fails. */
    fun confirmation(
        context: Context,
        authorized: () -> Boolean,
        changed: suspend () -> Unit,
    ): BrowserConfirmationCheck = PhonePairing(Platform(context, authorized = authorized, changed = changed)).confirmation

    fun management(
        context: Context,
        authorized: () -> Boolean,
        changed: suspend () -> Unit,
    ): BrowserManagement = PhonePairing(Platform(context, authorized = authorized, changed = changed)).management

    fun recovery(
        context: Context,
        authorized: () -> Boolean,
        changed: suspend () -> Unit,
    ): SavedRevocationRecovery = PhonePairing(Platform(context, authorized = authorized, changed = changed)).recovery

    private class Platform(
        private val context: Context,
        private val consent: (() -> Unit)? = null,
        private val authorized: (() -> Boolean)? = null,
        private val changed: suspend () -> Unit = {},
    ) : PhonePairingPlatform {
        private val store = PairingIdentityStore(context)

        override suspend fun enrolled() = withContext(Dispatchers.IO) { PhoneRegistration.enqueue(context) }

        /** The next mirroring pass finishes whatever this operation leaves behind, and its worker survives the process. */
        override suspend fun approvalSaved() = withContext(Dispatchers.Main.immediate) { MirroringRuntime.get(context).syncNow() }

        override suspend fun approvalFinished() = BrowserConfirmationWorker.enqueue(context)

        override suspend fun approvalLapsed() = MirroringRuntime.get(context).syncWithoutWaiting()

        override fun requireConsent() = checkNotNull(consent).invoke()

        override fun now() = System.currentTimeMillis()

        override fun authorized() = authorized?.invoke() == true

        private fun isAuthorized(): Boolean = consent?.let { runCatching(it).isSuccess } ?: authorized()

        override suspend fun read(): JSONObject? = withContext(Dispatchers.IO) { store.read() }

        override suspend fun save(state: JSONObject) = withContext(Dispatchers.IO) { store.save(state) }

        override suspend fun createSigningKey(installation: String): JSONObject =
            withContext(Dispatchers.IO) { store.createSigningKey(installation) }

        override suspend fun prepareReset(state: JSONObject) = withContext(Dispatchers.IO) { store.prepareReset(state) }

        override suspend fun sign(command: JSONObject): String =
            withContext(Dispatchers.IO) {
                check(isAuthorized())
                val key = store.signingKey(command.getString("installation"))
                currentCoroutineContext().ensureActive()
                check(isAuthorized())
                PairingProtocol.sign(command, key)
            }

        override suspend fun call(
            state: JSONObject,
            path: String,
            body: JSONObject?,
        ): JSONObject = PairingReceiverClient(state.getString("origin")).call(path, body) { isAuthorized() }

        override suspend fun changed() = changed.invoke()
    }
}
