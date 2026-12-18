package dev.phonerelay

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
import java.io.File

class SilentNotificationPublicationTest {
    @Test
    fun importanceChangesRemoveAndRestoreOnlyActiveEncryptedRecordsAtSuccessfulSynchronization() =
        runBlocking {
            val phone = ECKeyGenerator(Curve.P_256).keyID("test-phone").generate()
            val browser = ECKeyGenerator(Curve.P_256).keyID("test-browser").generate()
            val recipients =
                JSONArray().put(
                    JSONObject().put("browserId", "test-browser").put("publicKey", JSONObject(browser.toPublicJWK().toJSONString())),
                )
            val publisher = NotificationPublication()
            val names = listOf("Low sample", "Min sample", "Default DND sample", "High muted sample", "Unknown ranking sample")
            var active =
                names.mapIndexed {
                        index,
                        name,
                    ->
                    MirroringSource(PairingProtocol.digest(name), "Synthetic", name, name, 50L - index)
                }
            var importance = mapOf(names[0] to 2, names[1] to 1, names[2] to 3, names[3] to 4)
            val staged = mutableMapOf<String, JSONObject>()
            var visible = emptyList<JSONObject>()
            var failCommit = false
            var revision = 1L
            var sent = JSONArray()
            var uploads = 0
            val publications = JSONArray()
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

                    // Controlled ranking input, with production filter policy; no DND/volume inference.
                    override suspend fun activeNotifications(filter: MirroringFilter) =
                        MirroringObservation(active.filter { filter.includes("dev.synthetic", importance[it.title]) })

                    override suspend fun publish(
                        records: List<MirroringSource>,
                        state: String,
                        omitted: Int,
                        pairing: MirroringPairing?,
                        isCurrent: () -> Boolean,
                    ): Long =
                        publisher.publish(
                            JSONObject().put("protocol", PairingProtocol.VERSION).put("origin", "https://skylab.example.ts.net")
                                .put(
                                    "owner",
                                    "configured-owner",
                                ).put("installation", "test-phone").put("epoch", 1).put("revision", revision),
                            recipients,
                            records,
                            state,
                            phone.toECPrivateKey(),
                            omitted,
                        ) { path, body ->
                            check(isCurrent())
                            val signed = JWSObject.parse(body.getString("jws"))
                            assertTrue(signed.verify(ECDSAVerifier(phone.toECPublicKey())))
                            val clear = JSONObject(signed.payload.toString())
                            for (name in names + listOf("Synthetic", "dev.synthetic")) assertFalse(clear.toString().contains(name))
                            if (path.endsWith("/records")) {
                                uploads++
                                val encrypted = JWEObject.parse(clear.getJSONArray("envelopes").getJSONObject(0).getString("jwe"))
                                encrypted.decrypt(ECDHDecrypter(browser.toECPrivateKey()))
                                staged[clear.getString("id")] = JSONObject(encrypted.payload.toString())
                                sent.put(body.getString("jws"))
                            } else {
                                if (failCommit) error("Controlled unavailable transport")
                                visible =
                                    (0 until clear.getJSONArray("records").length()).map {
                                        staged.getValue(clear.getJSONArray("records").getJSONObject(it).getString("id"))
                                    }
                                publications.put(JSONObject().put("recordJwses", sent).put("manifestJws", body.getString("jws")))
                                sent = JSONArray()
                                revision++
                            }
                            JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 1000 + revision)
                        }
                }
            val mirror = NotificationMirroring(platform)
            mirror.sourceChanged()
            assertEquals(names, visible.map { it.getString("body") })
            assertEquals(5, uploads)
            mirror.setSkipSilentNotifications(true)
            failCommit = true
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.FAILED, mirror.status.value.readiness)
            assertEquals(names, visible.map { it.getString("body") })
            failCommit = false
            mirror.sourceChanged()
            assertEquals(listOf("Default DND sample", "High muted sample", "Unknown ranking sample"), visible.map { it.getString("body") })
            assertEquals(5, uploads) // Retained records are reused; filtered records do not reach encryption transport.
            importance = importance + mapOf("Low sample" to 3, "Default DND sample" to 2)
            mirror.sourceChanged()
            assertEquals(listOf("Low sample", "High muted sample", "Unknown ranking sample"), visible.map { it.getString("body") })
            active = active.filter { it.title != "Min sample" }
            mirror.setSkipSilentNotifications(false)
            mirror.sourceChanged()
            assertEquals(
                listOf("Low sample", "Default DND sample", "High muted sample", "Unknown ranking sample"),
                visible.map { it.getString("body") },
            )
            assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
            System.getenv("SILENT_INTEROP_FILE")?.let {
                File(it).writeText(
                    JSONObject().put("phoneKey", JSONObject(phone.toPublicJWK().toJSONString()))
                        .put("phonePrivateKey", JSONObject(phone.toJSONString()))
                        .put("browserPrivateKey", JSONObject(browser.toJSONString())).put("publications", publications).toString(),
                )
            }
            Unit
        }
}
