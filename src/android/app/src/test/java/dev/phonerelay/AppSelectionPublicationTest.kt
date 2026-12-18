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

class AppSelectionPublicationTest {
    @Test
    fun excludedContentNeverReachesEncryptionTransportAndSuccessfulSyncRemovesPreviouslyPublishedRecords() =
        runBlocking {
            val phone = ECKeyGenerator(Curve.P_256).generate()
            val browser = ECKeyGenerator(Curve.P_256).keyID("browser").generate()
            val recipients =
                JSONArray().put(
                    JSONObject().put("browserId", "browser").put("publicKey", JSONObject(browser.toPublicJWK().toJSONString())),
                )
            val publisher = NotificationPublication()
            val background = MirroringSource("opaque-background", "Synthetic background", "Ongoing", "Initial sample", 20)
            val own = MirroringSource("opaque-own", "Phone Relay", "Test", "Own sample", 10)
            var active = listOf("dev.synthetic.background" to background, "io.github.grblv.phonerelay" to own)
            val staged = mutableMapOf<String, JSONObject>()
            var visible = emptyList<JSONObject>()
            var failCommit = false
            var revision = 1L
            var uploaded = 0
            val platform =
                object : MirroringPlatform {
                    override var enabled = true
                    override var cleanup: MirroringCleanup? = null
                    override var excludedPackages = emptySet<String>()
                    override var skipSilentNotifications = false

                    override fun installedApps() =
                        listOf(
                            InstalledMirroringApp("dev.synthetic.background", "Synthetic background"),
                            InstalledMirroringApp("io.github.grblv.phonerelay", "Phone Relay"),
                        )

                    override fun resetFinished() = true

                    override fun hasAccess() = true

                    override fun listenerConnected() = true

                    override suspend fun pairing() = MirroringPairing(true)

                    // Controlled platform input, not an Android listener/permission/device claim.
                    override suspend fun activeNotifications(filter: MirroringFilter) =
                        MirroringObservation(active.filter { filter.includes(it.first, null) }.map { it.second })

                    override suspend fun publish(
                        records: List<MirroringSource>,
                        state: String,
                        omitted: Int,
                        pairing: MirroringPairing?,
                        isCurrent: () -> Boolean,
                    ): Long =
                        publisher.publish(
                            JSONObject().put("protocol", PairingProtocol.VERSION).put("origin", "https://skylab.example.ts.net")
                                .put("owner", "owner").put("installation", "phone").put("epoch", 1).put("revision", revision),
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
                            for (detail in listOf(
                                "dev.synthetic.background",
                                "io.github.grblv.phonerelay",
                                "Synthetic background",
                                "Own sample",
                                "Excluded update",
                            )) {
                                assertFalse(clear.toString().contains(detail))
                            }
                            if (path.endsWith("/records")) {
                                uploaded++
                                val encrypted = JWEObject.parse(clear.getJSONArray("envelopes").getJSONObject(0).getString("jwe"))
                                encrypted.decrypt(ECDHDecrypter(browser.toECPrivateKey()))
                                val content = JSONObject(encrypted.payload.toString())
                                assertFalse(content.getString("body") == "Excluded update")
                                staged[clear.getString("id")] = content
                            } else {
                                if (failCommit) error("Controlled transport failure")
                                visible =
                                    (0 until clear.getJSONArray("records").length()).map {
                                        staged.getValue(clear.getJSONArray("records").getJSONObject(it).getString("id"))
                                    }
                                revision++
                            }
                            JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 1000 + revision)
                        }
                }
            val mirror = NotificationMirroring(platform)
            mirror.sourceChanged()
            assertEquals(listOf("opaque-background", "opaque-own"), visible.map { it.getString("id") })
            assertEquals(2, uploaded)
            mirror.setAppSelected("dev.synthetic.background", false)
            active = listOf("dev.synthetic.background" to background.copy(body = "Excluded update"), "io.github.grblv.phonerelay" to own)
            failCommit = true
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.FAILED, mirror.status.value.readiness)
            assertEquals(2, visible.size) // Failed contact has not removed last-synced content.
            failCommit = false
            mirror.sourceChanged()
            assertEquals(listOf("opaque-own"), visible.map { it.getString("id") })
            assertEquals(2, uploaded) // Filtering did not upload excluded updates or rewrite the retained record.
            mirror.setAppSelected("io.github.grblv.phonerelay", false)
            mirror.sourceChanged()
            assertTrue(visible.isEmpty())
            active = listOf("dev.synthetic.background" to background.copy(body = "Current sample"))
            mirror.setAppSelected("dev.synthetic.background", true)
            mirror.setAppSelected("io.github.grblv.phonerelay", true)
            mirror.sourceChanged()
            assertEquals(listOf("Current sample"), visible.map { it.getString("body") })
            assertEquals(3, uploaded) // No replay of the removed own-app source.
        }
}
