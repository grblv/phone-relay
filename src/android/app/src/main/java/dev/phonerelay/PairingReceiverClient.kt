package dev.phonerelay

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/** [loginRefused]: the receiver refused this phone's Tailscale login, not the phone or the operation. */
class ReceiverOperationRejected(
    val status: Int,
    val loginRefused: Boolean = false,
) : IllegalStateException("Receiver rejected the operation") {
    val definitive: Boolean get() = status in 400..499 && status != 408 && status != 429
}

class OwnerLoginRefusedException : IllegalStateException("The receiver refused this phone's Tailscale login")

/** Serve refused this phone's Tailscale login: missing (401) or not the owner's (403). */
internal fun Exception.credentialsRejected(): Boolean =
    (this is ReceiverOperationRejected && loginRefused) || this is OwnerLoginRefusedException

/** The receiver's mark on a refused Tailscale login, as `loginRefusedCode` in `src/tailnet/contracts.ts`. */
private const val LOGIN_REFUSED_CODE = "tailscale-login"

/** Tailscale Serve identifies the owner by login, so requests carry no credentials; signatures carry authority. */
class PairingReceiverClient(
    private val origin: String,
    private val openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    suspend fun call(
        path: String,
        body: JSONObject? = null,
        readTimeoutMillis: Int = 15_000,
        isCurrent: () -> Boolean = { true },
    ): JSONObject {
        require(PairingProtocol.origin(origin) == origin && path.startsWith("/api/mirroring/"))
        check(isCurrent())
        return exchange(path, body, readTimeoutMillis, isCurrent)
    }

    /** Reset accepts only a destruction signature from the installation's pinned key. */
    suspend fun destroy(jws: String): JSONObject {
        require(PairingProtocol.origin(origin) == origin)
        return exchange("/api/mirroring/reset", JSONObject().put("jws", jws), 15_000) { true }
    }

    private suspend fun exchange(
        path: String,
        body: JSONObject?,
        readTimeoutMillis: Int,
        isCurrent: () -> Boolean,
    ): JSONObject =
        withContext(Dispatchers.IO) {
            val operation = currentCoroutineContext()

            fun requireCurrent() {
                operation.ensureActive()
                check(isCurrent())
            }

            requireCurrent()
            val connection = openConnection(URL(origin + path))
            // A held request blocks in a read until the receiver answers, so only closing the connection ends it.
            val closer =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        connection.disconnect()
                    }
                }
            try {
                requireCurrent()
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 15_000
                connection.readTimeout = readTimeoutMillis
                if (body != null) {
                    connection.requestMethod = "POST"
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json")
                    val bytes = body.toString().toByteArray(Charsets.UTF_8)
                    require(bytes.size <= 524_288)
                    connection.setFixedLengthStreamingMode(bytes.size)
                    requireCurrent()
                    connection.outputStream.use {
                        requireCurrent()
                        it.write(bytes)
                    }
                }
                requireCurrent()
                val status = connection.responseCode
                if (status != 200) {
                    val loginRefused =
                        status in setOf(401, 403) &&
                            runCatching {
                                val error = ByteArrayOutputStream()
                                connection.errorStream.use { input ->
                                    val buffer = ByteArray(4096)
                                    while (error.size() < 4096) {
                                        val count = input.read(buffer, 0, 4096 - error.size())
                                        if (count == -1) break
                                        error.write(buffer, 0, count)
                                    }
                                }
                                JSONObject(error.toString(Charsets.UTF_8.name())).optString("code") == LOGIN_REFUSED_CODE
                            }.getOrDefault(false)
                    throw ReceiverOperationRejected(status, loginRefused)
                }
                requireCurrent()
                val bytes =
                    connection.inputStream.use { input ->
                        val output = ByteArrayOutputStream()
                        val buffer = ByteArray(4096)
                        while (true) {
                            requireCurrent()
                            val count = input.read(buffer)
                            requireCurrent()
                            if (count == -1) break
                            require(output.size() + count <= 524_288)
                            output.write(buffer, 0, count)
                        }
                        output.toByteArray()
                    }
                require(bytes.size <= 524_288)
                requireCurrent()
                PairingProtocol.json(String(bytes, Charsets.UTF_8))
            } catch (exception: Exception) {
                // Closing the connection for a cancellation fails the read: report the cancellation instead.
                operation.ensureActive()
                throw exception
            } finally {
                closer.cancel()
                connection.disconnect()
            }
        }
}
