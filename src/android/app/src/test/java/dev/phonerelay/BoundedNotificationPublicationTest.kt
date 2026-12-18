package dev.phonerelay

import android.util.AtomicFile
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.crypto.ECDHDecrypter
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BoundedNotificationPublicationTest {
    @Test
    fun oversizedRecipientEnvelopeFailsExplicitlyWithoutDroppingRecordsOrAcknowledgingASync() =
        runBlocking {
            val phone = ECKeyGenerator(Curve.P_256).generate()
            val browsers = (1..6).map { ECKeyGenerator(Curve.P_256).keyID("browser-$it").generate() }
            val recipients =
                JSONArray(
                    browsers.map { JSONObject().put("browserId", it.keyID).put("publicKey", JSONObject(it.toPublicJWK().toJSONString())) },
                )
            val publisher = NotificationPublication()
            var uploads = 0
            val platform =
                object : MirroringPlatform {
                    override var enabled = true
                    override var cleanup: MirroringCleanup? = null
                    override var excludedPackages = emptySet<String>()
                    override var skipSilentNotifications = false

                    override fun installedApps() = emptyList<InstalledMirroringApp>()

                    override fun resetFinished() = true

                    override fun hasAccess() = true

                    override fun listenerConnected() = true

                    override suspend fun pairing() = MirroringPairing(true)

                    override suspend fun activeNotifications(filter: MirroringFilter) =
                        MirroringObservation(
                            listOf(MirroringSource("opaque", "", "", "😀".repeat(16_000), 1)),
                        )

                    override suspend fun publish(
                        records: List<MirroringSource>,
                        state: String,
                        omitted: Int,
                        pairing: MirroringPairing?,
                        isCurrent: () -> Boolean,
                    ): Long =
                        publisher.publish(
                            JSONObject().put("protocol", PairingProtocol.VERSION).put("origin", "https://skylab.example.ts.net")
                                .put("owner", "owner").put("installation", "phone").put("epoch", 1).put("revision", 1),
                            recipients,
                            records,
                            state,
                            phone.toECPrivateKey(),
                            omitted,
                        ) { _, _ ->
                            uploads++
                            error("No unsupported envelope may reach transport")
                        }
                }
            val mirror = NotificationMirroring(platform)
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.PAYLOAD_TOO_LARGE, mirror.status.value.readiness)
            assertEquals(null, mirror.status.value.acceptedAt)
            assertEquals(0, uploads)
        }

    @Test
    fun maximumUnicodeLoadThroughNativeBehaviorUsesBoundedRequestsAndIncrementalRecordsForTwoRecipients() =
        runBlocking {
            val phone = ECKeyGenerator(Curve.P_256).keyID("load-phone").generate()
            val browsers = (1..2).map { ECKeyGenerator(Curve.P_256).keyID("load-browser-$it").generate() }
            val recipients =
                JSONArray(
                    browsers.map { JSONObject().put("browserId", it.keyID).put("publicKey", JSONObject(it.toPublicJWK().toJSONString())) },
                )
            val storageContext = RuntimeEnvironment.getApplication()
            val checkpointFile = File(storageContext.noBackupFilesDir, "bounded-recovery")
            val storageKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            var now = 1_000L

            fun restoredPublisher() =
                NotificationPublication(
                    NotificationCheckpointStore(storageContext, AtomicFile(checkpointFile)) { storageKey },
                ) { now }
            var publisher = restoredPublisher()
            var revision = 1
            var recordUploads = 0
            var manifestCommits = 0
            var requestBytes = 0L
            var maximumRequestBytes = 0
            var maximumCheckpointBytes = 0L
            var phase = 1
            val output = System.getenv("BOUNDED_INTEROP_DIRECTORY")?.let { File(it).apply { mkdirs() } }
            val evidence = JSONArray()
            output?.resolve("keys.json")?.writeText(
                JSONObject().put("phone", JSONObject(phone.toJSONString()))
                    .put("browsers", JSONArray(browsers.map { JSONObject(it.toJSONString()) })).toString(),
            )
            val platform =
                object : MirroringPlatform {
                    override var enabled = true
                    override var cleanup: MirroringCleanup? = null
                    override var excludedPackages = emptySet<String>()
                    override var skipSilentNotifications = false

                    override fun installedApps() = emptyList<InstalledMirroringApp>()

                    override fun resetFinished() = true

                    override fun hasAccess() = true

                    override fun listenerConnected() = true

                    override suspend fun pairing() = MirroringPairing(true)

                    override suspend fun activeNotifications(filter: MirroringFilter) =
                        MirroringObservation(
                            (0..200).map { index ->
                                MirroringSource(
                                    PairingProtocol.digest("synthetic-$index"),
                                    "🛰",
                                    "📬",
                                    if (phase >= 3 && index == 199) "🚀" + "😀".repeat(15_997) else "😀".repeat(15_998),
                                    if (index == 200) 0 else 1000L + index,
                                )
                            },
                        )

                    override suspend fun publish(
                        records: List<MirroringSource>,
                        state: String,
                        omitted: Int,
                        pairing: MirroringPairing?,
                        isCurrent: () -> Boolean,
                    ): Long {
                        val context =
                            JSONObject().put("protocol", PairingProtocol.VERSION).put("origin", "https://skylab.example.ts.net")
                                .put(
                                    "owner",
                                    "configured-owner",
                                ).put("installation", "load-phone").put("epoch", if (phase == 4) 3 else 2).put("revision", revision)
                        val activeBrowsers = if (phase == 4) browsers.drop(1) else browsers
                        val activeRecipients = if (phase == 4) JSONArray().put(recipients.getJSONObject(1)) else recipients
                        val file = output?.resolve("publication-$revision.jsonl")
                        file?.writeText("")
                        return publisher.publish(
                            context,
                            activeRecipients,
                            records,
                            state,
                            phone.toECPrivateKey(),
                            omitted,
                        ) { path, body ->
                            maximumCheckpointBytes = maxOf(maximumCheckpointBytes, checkpointFile.length())
                            assertTrue(maximumCheckpointBytes <= 1_048_665)
                            val bytes = body.toString().toByteArray(Charsets.UTF_8).size
                            assertTrue(bytes <= 524_288)
                            requestBytes += bytes
                            maximumRequestBytes = maxOf(maximumRequestBytes, bytes)
                            file?.appendText(
                                JSONObject().put("path", path.removePrefix("/api/mirroring")).put("body", body).toString() + "\n",
                            )
                            val signed = JWSObject.parse(body.getString("jws"))
                            assertTrue(signed.verify(ECDSAVerifier(phone.toECPublicKey())))
                            val payload = JSONObject(signed.payload.toString())
                            if (path.endsWith("/records")) {
                                recordUploads++
                                val expected = records.single { it.id == payload.getString("id") }
                                assertEquals(activeBrowsers.size, payload.getJSONArray("envelopes").length())
                                for ((index, browser) in activeBrowsers.withIndex()) {
                                    val encrypted = JWEObject.parse(payload.getJSONArray("envelopes").getJSONObject(index).getString("jwe"))
                                    encrypted.decrypt(ECDHDecrypter(browser.toECPrivateKey()))
                                    val content = JSONObject(encrypted.payload.toString())
                                    assertEquals("🛰", content.getString("appName"))
                                    assertEquals("📬", content.getString("title"))
                                    assertEquals(expected.body, content.getString("body"))
                                    assertEquals(expected.notificationTime, content.getLong("notificationTime"))
                                    assertFalse(content.getBoolean("truncated"))
                                    assertEquals("", content.getString("expandedText"))
                                    assertEquals("", content.getString("sender"))
                                    assertEquals("", content.getString("conversation"))
                                    assertEquals(0, content.getJSONArray("lines").length())
                                }
                            } else {
                                manifestCommits++
                                assertEquals(200, payload.getJSONArray("records").length())
                                for ((index, browser) in activeBrowsers.withIndex()) {
                                    val encrypted = JWEObject.parse(payload.getJSONArray("details").getJSONObject(index).getString("jwe"))
                                    encrypted.decrypt(ECDHDecrypter(browser.toECPrivateKey()))
                                    assertEquals(1, JSONObject(encrypted.payload.toString()).getInt("omitted"))
                                }
                            }
                            JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 1234 + revision)
                        }
                    }
                }
            val mirror = NotificationMirroring(platform)
            for (step in 1..4) {
                publisher = restoredPublisher()
                revision = step
                phase = step
                recordUploads = 0
                manifestCommits = 0
                requestBytes = 0
                val started = System.nanoTime()
                if (step == 2) {
                    // An immediate repeat sends nothing; the later renewal sends just a manifest.
                    mirror.sourceChanged()
                    assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
                    assertEquals(0L, requestBytes)
                    now += NotificationPublication.UNCHANGED_REUSE_MILLIS
                }
                mirror.sourceChanged()
                assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
                assertEquals(listOf(200, 0, 1, 200)[step - 1], recordUploads)
                assertEquals(1, manifestCommits)
                evidence.put(
                    JSONObject().put("revision", step).put("recordUploads", recordUploads).put("requestBytes", requestBytes)
                        .put(
                            "maximumRequestBytes",
                            maximumRequestBytes,
                        ).put("manifestCommits", manifestCommits).put("maxJvmHeapBytes", Runtime.getRuntime().maxMemory())
                        .put("maximumCheckpointBytes", maximumCheckpointBytes).put("elapsedMs", (System.nanoTime() - started) / 1_000_000),
                )
            }
            output?.resolve("native-evidence.json")?.writeText(evidence.toString(2))
            for ((index, browser) in browsers.withIndex()) {
                val command =
                    JSONObject().put("protocol", PairingProtocol.VERSION).put("origin", "https://skylab.example.ts.net")
                        .put("owner", "configured-owner").put("installation", "load-phone").put("type", "revoke-browser")
                        .put("browserId", browser.keyID).put("sequence", 3 + index).put("epoch", 3 + index)
                output?.resolve("revocation-${index + 1}.json")?.writeText(
                    JSONObject().put("jws", PairingProtocol.sign(command, phone.toECPrivateKey())).toString(),
                )
            }
            Unit
        }
}
