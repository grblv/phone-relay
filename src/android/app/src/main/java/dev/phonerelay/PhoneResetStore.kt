package dev.phonerelay

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore

/** Content-free no-backup journal. Only a destruction signature survives local key deletion. */
internal class PhoneResetStore(
    private val context: Context,
    private val deleteKeys: () -> Unit = {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val failures =
            keys.aliases().toList().filter {
                it.startsWith("phone-relay-pairing-") || it.startsWith("phone-relay-notification-")
            }.mapNotNull { alias -> runCatching { keys.deleteEntry(alias) }.exceptionOrNull() }
        check(failures.isEmpty()) { "Mirroring key deletion incomplete" }
    },
) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "phone-security-reset"))
    private val lock get() = PairingIdentityStore.fileLock

    private fun read(): JSONObject {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return JSONObject()
        val bytes =
            file.openRead().use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val count = input.read(buffer)
                    if (count == -1) break
                    require(output.size() + count <= 32_768)
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
        require(bytes.size <= 32_768)
        return JSONObject(String(bytes, Charsets.UTF_8))
    }

    private fun write(state: JSONObject) {
        val bytes = state.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= 32_768)
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
            check(file.readFully().contentEquals(bytes))
        } catch (exception: Exception) {
            file.failWrite(output)
            throw exception
        }
    }

    val generation: Long get() = synchronized(lock) { read().optLong("generation") }

    val hasAuthority: Boolean get() = synchronized(lock) { read().has("authority") }

    fun allows(generation: Long): Boolean =
        synchronized(lock) {
            val state = read()
            state.optLong("generation") == generation && !state.optBoolean("localPending") &&
                !state.optBoolean("accountPending") && !state.optBoolean("pending")
        }

    /** Saved before enrollment can leave the phone, so even key loss needs no credentials to recover. */
    fun offer(
        generation: Long,
        identity: JSONObject,
        sign: (JSONObject) -> String,
    ) = synchronized(lock) {
        check(allows(generation))
        val state = read()
        if (state.has("authority")) {
            check(state.getJSONObject("authority").getString("installation") == identity.getString("installation"))
            return@synchronized
        }
        val command =
            JSONObject().put("protocol", PairingProtocol.VERSION).put("type", "reset-phone")
                .put("origin", identity.getString("origin")).put("owner", identity.getString("owner"))
                .put("installation", identity.getString("installation")).put("publicKey", identity.getJSONObject("publicKey"))
        if (identity.has("enrollmentHash")) command.put("enrollmentHash", identity.getString("enrollmentHash"))
        state.put(
            "authority",
            JSONObject().put("origin", identity.getString("origin")).put("installation", identity.getString("installation"))
                .put("jws", sign(command)),
        )
        state.put("unavailable", false)
        write(state)
    }

    fun begin(
        forgetConnection: Boolean = true,
        prepareLegacy: () -> Unit,
    ) = synchronized(lock) {
        var state = read()
        if (state.optBoolean("localPending") || state.optBoolean("pending") || state.optBoolean("accountPending")) {
            // A phone set up again can be disconnected while the same remote destruction is still pending.
            if (forgetConnection && !state.optBoolean("accountPending")) write(state.put("accountPending", true))
            return@synchronized
        }
        var unavailable = false
        if (!state.has("authority")) {
            try {
                prepareLegacy()
            } catch (_: Exception) {
                unavailable = true
            }
            state = read()
        }
        state.put("generation", Math.addExact(state.optLong("generation"), 1L))
            .put("localPending", true).put("accountPending", forgetConnection).put("pending", state.has("authority"))
            .put("unavailable", unavailable).put("failed", false)
        write(state)
    }

    val localPending: Boolean get() = synchronized(lock) { read().optBoolean("localPending") }

    /** Saved as "accountPending" since the sign-in era, so an unfinished reset survives the upgrade. */
    val connectionPending: Boolean get() = synchronized(lock) { read().optBoolean("accountPending") }

    fun connectionForgotten() =
        synchronized(lock) {
            write(read().put("accountPending", false))
        }

    fun finishLocal() =
        synchronized(lock) {
            val state = read()
            if (!state.optBoolean("localPending")) return@synchronized
            // Try every deletion even after a failure; key deletion also cryptographically
            // destroys inaccessible residual ciphertext. Keep the journal fenced until all succeed.
            val operations =
                listOf<() -> Unit>(
                    {
                        check(
                            context.getSharedPreferences("notification-mirroring", Context.MODE_PRIVATE).edit()
                                .remove("enabled").remove("cleanup-state").remove("cleanup-pending")
                                .remove("retry-failures").remove("retry-at").remove("credentials-rejected").remove("retry-reason").commit(),
                        )
                    },
                    {
                        val identity = AtomicFile(File(context.noBackupFilesDir, "pairing-state"))
                        identity.delete()
                        check(!identity.baseFile.exists() && !File(identity.baseFile.path + ".bak").exists())
                    },
                    { NotificationCheckpointStore(context).clear() },
                    { NotificationCheckpointStore(context, AtomicFile(File(context.noBackupFilesDir, "notification-cleanup"))).clear() },
                    { NotificationCheckpointStore(context, pushedTextFile(context)).clear() },
                    { NotificationCheckpointStore(context, receivedTextFile(context)).clear() },
                    { check(carriedOutMutes(context).edit().clear().commit()) },
                    { ReceivedTextNotifications(context).keep(emptySet()) },
                    deleteKeys,
                )
            val failures = operations.mapNotNull { runCatching(it).exceptionOrNull() }
            check(failures.isEmpty()) { "Local mirroring reset incomplete" }
            state.put("localPending", false)
            write(state)
        }

    /**
     * Lets this phone enroll again although the receiver hasn't confirmed the reset. The signature that destroys the old
     * installation waits in [unconfirmed]; nothing else of it is left.
     */
    fun setAside() =
        synchronized(lock) {
            val state = read()
            // Confirmed meanwhile.
            if (!state.optBoolean("pending")) return@synchronized
            check(!state.optBoolean("localPending") && !state.optBoolean("accountPending"))
            val authority = state.remove("authority") as JSONObject
            state.put("unconfirmed", JSONArray(unconfirmed(state) + authority)).put("pending", false).put("failed", false)
            write(state)
        }

    /** The resets [setAside] took out of the way, each still to be confirmed by its receiver. */
    fun unconfirmed(): List<JSONObject> = synchronized(lock) { unconfirmed(read()) }

    private fun unconfirmed(state: JSONObject): List<JSONObject> =
        state.optJSONArray("unconfirmed")?.let { saved -> (0 until saved.length()).map(saved::getJSONObject) }.orEmpty()

    fun pending(): JSONObject? =
        synchronized(lock) {
            val state = read()
            if (state.optBoolean("pending") && !state.optBoolean("localPending")) state.getJSONObject("authority") else null
        }

    fun acknowledge(jws: String) =
        synchronized(lock) {
            val state = read()
            if (state.optBoolean("pending") && state.getJSONObject("authority").getString("jws") == jws) {
                check(!state.optBoolean("localPending"))
                state.remove("authority")
                state.put("pending", false).put("failed", false)
            } else {
                // Never the authority of the installation enrolled since, which no pending reset names.
                val left = unconfirmed(state).filter { it.getString("jws") != jws }
                check(left.size < unconfirmed(state).size)
                state.put("unconfirmed", JSONArray(left))
            }
            write(state)
        }

    fun failed() =
        synchronized(lock) {
            val state = read()
            // The attempt may have begun before the reset was set aside.
            if (state.optBoolean("pending") || state.optBoolean("localPending")) write(state.put("failed", true))
        }

    fun status(): PhoneResetStatus =
        synchronized(lock) {
            val state = read()
            when {
                state.optBoolean("localPending") || state.optBoolean("accountPending") -> PhoneResetStatus.LOCAL_FAILED
                state.optBoolean("unavailable") -> PhoneResetStatus.UNAVAILABLE
                state.optBoolean("failed") -> PhoneResetStatus.FAILED
                state.optBoolean("pending") -> PhoneResetStatus.PENDING
                else -> PhoneResetStatus.NONE
            }
        }
}
