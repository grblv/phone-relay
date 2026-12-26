package dev.phonerelay

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** With Robolectric for Android's own JSON parser: the desktop library's has a depth limit. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PairingReceiverClientTest {
    private fun refusal(
        status: Int,
        body: String,
    ): Exception =
        runBlocking {
            val client =
                PairingReceiverClient(
                    "https://skylab.example.ts.net",
                    openConnection = { url ->
                        object : HttpURLConnection(url) {
                            override fun connect() {}

                            override fun disconnect() {}

                            override fun usingProxy() = false

                            override fun getResponseCode() = status

                            override fun getErrorStream() = body.byteInputStream()
                        }
                    },
                )
            try {
                client.call("/api/mirroring/session")
                error("The receiver refused the request")
            } catch (exception: ReceiverOperationRejected) {
                exception
            }
        }

    @Test
    fun onlyTheReceiversLoginCodeMarksARefusedTailscaleLogin() {
        for (status in listOf(401, 403)) {
            assertTrue(refusal(status, """{"error":"Refused","code":"tailscale-login"}""").credentialsRejected())
        }
        // An unknown phone, a bad phone signature or a revoked browser.
        for (status in listOf(401, 403)) {
            assertFalse(refusal(status, """{"error":"Valid phone signature required"}""").credentialsRejected())
        }
        assertFalse(refusal(401, "not json").credentialsRejected())
    }

    @Test
    fun anAnswerNestedTooDeeplyToReadFailsLikeAnyOther() {
        val answer = "{\"deep\":" + "[".repeat(20_000) + "]".repeat(20_000) + "}"
        val client =
            PairingReceiverClient(
                "https://skylab.example.ts.net",
                openConnection = { url ->
                    object : HttpURLConnection(url) {
                        override fun connect() {}

                        override fun disconnect() {}

                        override fun usingProxy() = false

                        override fun getResponseCode() = 200

                        override fun getInputStream() = answer.byteInputStream()
                    }
                },
            )
        assertThrows(JSONException::class.java) { runBlocking { client.call("/api/mirroring/session") } }
    }

    @Test
    fun ownerRequestsCarryNoBearerTokenBecauseServeIdentifiesTheOwner() =
        runBlocking {
            var connection: HttpURLConnection? = null
            val client =
                PairingReceiverClient(
                    "https://skylab.example.ts.net",
                    openConnection = { url ->
                        object : HttpURLConnection(url) {
                            override fun connect() {}

                            override fun disconnect() {}

                            override fun usingProxy() = false

                            override fun getOutputStream() = ByteArrayOutputStream()

                            override fun getResponseCode() = 200

                            override fun getInputStream() = """{"accepted":true}""".byteInputStream()
                        }.also { connection = it }
                    },
                )

            val result = client.call("/api/mirroring/records", JSONObject().put("jws", "synthetic-command"))

            assertTrue(result.getBoolean("accepted"))
            assertNull(connection!!.getRequestProperty("Authorization"))
        }

    @Test
    fun lostConsentDuringOutputStreamAcquisitionCannotTransmitApprovalEvenWithoutCancellation() =
        runBlocking {
            val consent = AtomicBoolean(true)
            val bytes = ByteArrayOutputStream()
            var disconnected = false
            val client =
                PairingReceiverClient(
                    "https://skylab.example.ts.net",
                    openConnection = { url ->
                        object : HttpURLConnection(url) {
                            override fun connect() {}

                            override fun disconnect() {
                                disconnected = true
                            }

                            override fun usingProxy() = false

                            override fun getOutputStream(): ByteArrayOutputStream {
                                consent.set(false)
                                return bytes
                            }
                        }
                    },
                )
            val result =
                runCatching {
                    client.call("/api/mirroring/approvals", JSONObject().put("jws", "synthetic-saved-approval")) { consent.get() }
                }
            assertTrue(result.exceptionOrNull() is IllegalStateException)
            assertEquals(0, bytes.size())
            assertTrue(disconnected)
        }

    @Test
    fun cancellationWhileAcquiringTheOutputStreamCannotTransmitTheSavedApproval() =
        runBlocking {
            val acquiring = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val bytes = ByteArrayOutputStream()
            var disconnected = false
            val client =
                PairingReceiverClient(
                    "https://skylab.example.ts.net",
                    openConnection = { url ->
                        object : HttpURLConnection(url) {
                            override fun connect() {}

                            override fun disconnect() {
                                disconnected = true
                            }

                            override fun usingProxy() = false

                            override fun getOutputStream(): ByteArrayOutputStream {
                                acquiring.complete(Unit)
                                check(release.await(5, TimeUnit.SECONDS))
                                return bytes
                            }

                            override fun getResponseCode() = 200

                            override fun getInputStream() = """{"requestId":"synthetic-request"}""".byteInputStream()
                        }
                    },
                )
            val approval = async { client.call("/api/mirroring/approvals", JSONObject().put("jws", "synthetic-saved-approval")) }
            try {
                withTimeout(5_000) { acquiring.await() }
                approval.cancel()
            } finally {
                release.countDown()
            }
            withTimeout(5_000) { approval.join() }
            assertTrue(approval.isCancelled)
            assertEquals(0, bytes.size())
            assertTrue(disconnected)
        }

    @Test
    fun cancellingACallEndsAHeldRequestAtOnceRatherThanAtTheReadTimeout() =
        runBlocking {
            val waiting = CompletableDeferred<Unit>()
            val disconnected = CountDownLatch(1)
            val client =
                PairingReceiverClient(
                    "https://skylab.example.ts.net",
                    openConnection = { url ->
                        object : HttpURLConnection(url) {
                            override fun connect() {}

                            override fun disconnect() = disconnected.countDown()

                            override fun usingProxy() = false

                            // The receiver answers only when something arrives, or after the hold.
                            override fun getResponseCode(): Int {
                                waiting.complete(Unit)
                                if (!disconnected.await(30, TimeUnit.SECONDS)) return 200
                                throw java.net.SocketException("Socket closed")
                            }
                        }
                    },
                )
            val held =
                async(kotlinx.coroutines.Dispatchers.IO) { client.call("/api/mirroring/texts?after=v1", readTimeoutMillis = 600_000) }
            withTimeout(5_000) { waiting.await() }
            held.cancel()
            withTimeout(5_000) { held.join() }
            assertTrue(held.isCancelled)
        }
}
