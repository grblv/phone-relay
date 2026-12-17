package dev.phonerelay

import android.os.Build
import android.util.AtomicFile
import androidx.test.platform.app.InstrumentationRegistry
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.crypto.ECDHDecrypter
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.util.UUID

/** Synthetic data only. Run prepare/restore in separate instrumentation invocations for actual process death.
 * Does not enroll, grant access, inspect active notifications, or contact a receiver.
 */
class NotificationRecoveryStorageTest {
    @Test
    fun keystorePublicationRestartsWithCompleteUnicodeValues() =
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = instrumentation.targetContext
            val args = InstrumentationRegistry.getArguments()
            val phase = args.getString("recoveryPhase", "roundtrip")
            val count = args.getString("recoveryCount", "200")!!.toInt()
            require(count in listOf(1, 200))
            // Reading a missing identity file with saved reset authority would reset the phone's real pairing.
            check(Build.HARDWARE == "ranchu") { "Run only on a disposable emulator" }
            val identityFile = AtomicFile(File(context.noBackupFilesDir, "recovery-test-identity"))
            val identities = PairingIdentityStore(context, identityFile, resetKeyDeletion = {})
            val checkpoint = NotificationCheckpointStore(context, AtomicFile(File(context.noBackupFilesDir, "recovery-test-checkpoint")))
            val uploads = File(context.noBackupFilesDir, "recovery-test-records.jsonl")
            var installation: String? = null
            try {
                if (phase == "prepare" || phase == "roundtrip") {
                    check(!identityFile.baseFile.exists()) { "Finish the previous synthetic restore before preparing again" }
                    installation = "recovery-test-${UUID.randomUUID()}"
                    val publicKey = identities.createSigningKey(installation)
                    val browsers = (1..2).map { ECKeyGenerator(Curve.P_256).keyID("browser-$it").generate() }
                    identities.save(
                        JSONObject().put("installation", installation).put("phoneKey", publicKey).put("count", count)
                            .put("browsers", JSONArray(browsers.map { JSONObject(it.toJSONString()) })),
                    )
                    checkpoint.clear()
                    uploads.writeText("")
                    var sent = 0
                    try {
                        publish(identities.read()!!, identities, checkpoint, 1) { path, body ->
                            check(path.endsWith("/records"))
                            uploads.appendText(body.toString() + "\n")
                            sent++
                            if (sent == maxOf(1, count / 2)) throw IOException("Synthetic lost record acknowledgement")
                            JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 1234)
                        }
                        error("The synthetic acknowledgement must be lost")
                    } catch (_: IOException) {
                        assertEquals(maxOf(1, count / 2), sent)
                    }
                }
                if (phase == "restore" || phase == "roundtrip") {
                    check(identityFile.baseFile.exists()) { "Prepare in a separate process first" }
                    val fixture = identities.read() ?: error("Prepare in a separate process first")
                    installation = fixture.getString("installation")
                    assertEquals(count, fixture.getInt("count"))
                    var manifest = ""
                    val accepted =
                        publish(fixture, identities, checkpoint, 2) { path, body ->
                            if (path.endsWith("/records")) uploads.appendText(body.toString() + "\n") else manifest = body.getString("jws")
                            JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 1234)
                        }
                    assertEquals(1234L, accepted)
                    assertEquals(count, JSONObject(JWSObject.parse(manifest).payload.toString()).getJSONArray("records").length())
                    val browsers = fixture.getJSONArray("browsers")
                    val observed = mutableSetOf<String>()
                    uploads.forEachLine { line ->
                        val signed = JWSObject.parse(JSONObject(line).getString("jws"))
                        assertTrue(signed.verify(ECDSAVerifier(ECKey.parse(fixture.getJSONObject("phoneKey").toString()))))
                        val record = JSONObject(signed.payload.toString())
                        observed.add(record.getString("id"))
                        for (index in 0..1) {
                            val encrypted = JWEObject.parse(record.getJSONArray("envelopes").getJSONObject(index).getString("jwe"))
                            encrypted.decrypt(ECDHDecrypter(ECKey.parse(browsers.getJSONObject(index).toString())))
                            val content = JSONObject(encrypted.payload.toString())
                            assertEquals("🛰", content.getString("appName"))
                            assertEquals("📬", content.getString("title"))
                            assertEquals("😀".repeat(15_998), content.getString("body"))
                        }
                    }
                    assertEquals(count, observed.size)
                }
                require(phase in listOf("prepare", "restore", "roundtrip"))
            } finally {
                // A prepared fixture stays for the restore phase's separate process.
                if (phase != "prepare") {
                    checkpoint.clear()
                    identityFile.delete()
                    uploads.delete()
                    installation?.let {
                        KeyStore.getInstance(
                            "AndroidKeyStore",
                        ).apply { load(null) }.deleteEntry("phone-relay-pairing-$it")
                    }
                }
            }
        }

    private suspend fun publish(
        fixture: JSONObject,
        identities: PairingIdentityStore,
        checkpoint: NotificationCheckpointStore,
        revision: Long,
        send: suspend (String, JSONObject) -> JSONObject,
    ): Long {
        val browsers = fixture.getJSONArray("browsers")
        val recipients =
            JSONArray(
                (0..1).map { index ->
                    val browser = ECKey.parse(browsers.getJSONObject(index).toString())
                    JSONObject().put("browserId", browser.keyID).put("publicKey", JSONObject(browser.toPublicJWK().toJSONString()))
                },
            )
        val installation = fixture.getString("installation")
        val context =
            JSONObject().put("protocol", PairingProtocol.VERSION).put("origin", "https://synthetic.example.ts.net")
                .put("owner", "synthetic-owner").put("installation", installation).put("epoch", 2).put("revision", revision)
        return NotificationPublication(checkpoint).publish(
            context,
            recipients,
            (1..fixture.getInt("count")).map { MirroringSource("record-$it", "🛰", "📬", "😀".repeat(15_998), it.toLong()) },
            "synced",
            identities.signingKey(installation),
            send = send,
        )
    }
}
