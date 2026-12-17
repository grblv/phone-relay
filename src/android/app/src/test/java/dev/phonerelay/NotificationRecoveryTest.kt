package dev.phonerelay

import android.content.Context
import android.util.AtomicFile
import com.nimbusds.jose.JWSObject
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
import java.io.IOException
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class NotificationRecoveryTest {
    @Test
    fun corruptedCheckpointFailsAuthenticationAndCannotFallBackToReadableOrUnverifiedWork() {
        val context = RuntimeEnvironment.getApplication()
        val file = File(context.noBackupFilesDir, "corrupted-checkpoint")
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = NotificationCheckpointStore(context, AtomicFile(file)) { key }
        val value = JSONObject().put("synthetic", "Confidential pending state")
        store.write(value)
        assertEquals(value.toString(), NotificationCheckpointStore(context, AtomicFile(file)) { key }.read().toString())
        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        file.writeBytes(bytes)
        var rejected = false
        try {
            NotificationCheckpointStore(context, AtomicFile(file)) { key }.read()
        } catch (
            _: javax.crypto.AEADBadTagException,
        ) {
            rejected = true
        }
        assertTrue(rejected)
        store.clear()
        assertEquals(null, store.read())
    }

    @Test
    fun lostManifestAcknowledgementSurvivesRestartButAnOfflineRemovalNeverReplaysThePendingBody() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val file = File(context.noBackupFilesDir, "manifest-recovery")
            val storageKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

            fun publisher() = NotificationPublication(NotificationCheckpointStore(context, AtomicFile(file)) { storageKey })
            val phone = ECKeyGenerator(Curve.P_256).generate()
            val browser = ECKeyGenerator(Curve.P_256).keyID("browser").generate()
            val recipients =
                JSONArray().put(
                    JSONObject().put("browserId", "browser")
                        .put("publicKey", JSONObject(browser.toPublicJWK().toJSONString())),
                )
            val publicationContext =
                JSONObject().put("protocol", PairingProtocol.VERSION)
                    .put("origin", "https://skylab.example.ts.net").put("owner", "owner")
                    .put("installation", "phone").put("epoch", 1).put("revision", 1)
            val source = MirroringSource("opaque", "App", "Title", "Offline arrival", 1)
            val manifests = mutableListOf<String>()
            var uploads = 0
            var fail = true
            val send: suspend (String, JSONObject) -> JSONObject = { path, body ->
                if (path.endsWith("/records")) {
                    uploads++
                } else {
                    manifests.add(body.getString("jws"))
                    if (fail) throw IOException("Synthetic lost commit acknowledgement")
                }
                JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 1234)
            }
            try {
                publisher().publish(publicationContext, recipients, listOf(source), "synced", phone.toECPrivateKey(), send = send)
            } catch (_: IOException) {
            }
            fail = false
            publicationContext.put("revision", 2)
            publisher().publish(publicationContext, recipients, listOf(source), "synced", phone.toECPrivateKey(), send = send)
            assertEquals(manifests[0], manifests[1])
            assertEquals(1, uploads)
            // Lose another acknowledgement, then remove the source while the process/listener is unavailable.
            fail = true
            try {
                publisher().publish(
                    publicationContext,
                    recipients,
                    listOf(source.copy(body = "Removed offline")),
                    "synced",
                    phone.toECPrivateKey(),
                    send = send,
                )
            } catch (_: IOException) {
            }
            fail = false
            publicationContext.put("revision", 3)
            publisher().publish(publicationContext, recipients, emptyList(), "synced", phone.toECPrivateKey(), send = send)
            assertEquals(2, uploads)
            val current = JSONObject(JWSObject.parse(manifests.last()).payload.toString())
            assertEquals(3, current.getInt("revision"))
            assertEquals(0, current.getJSONArray("records").length())
        }

    @Test
    fun encryptedCheckpointSurvivesRecreationAndRetriesExactlyTheUnacknowledgedRecord() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication() as Context
            val file = File(context.noBackupFilesDir, "notification-recovery-test")
            val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

            fun store() = NotificationCheckpointStore(context, AtomicFile(file)) { key }
            val phone = ECKeyGenerator(Curve.P_256).generate()
            val browser = ECKeyGenerator(Curve.P_256).keyID("browser").generate()
            val recipients =
                JSONArray().put(
                    JSONObject().put("browserId", "browser").put("publicKey", JSONObject(browser.toPublicJWK().toJSONString())),
                )
            val publicationContext =
                JSONObject().put("protocol", PairingProtocol.VERSION)
                    .put("origin", "https://skylab.example.ts.net").put("owner", "owner")
                    .put("installation", "phone").put("epoch", 1).put("revision", 1)
            val records = listOf(MirroringSource("opaque", "Private app", "Private title", "Private body 😀", 1))
            var first = ""
            try {
                NotificationPublication(
                    store(),
                ).publish(publicationContext, recipients, records, "synced", phone.toECPrivateKey()) { _, body ->
                    first = body.getString("jws")
                    throw IOException("Synthetic acknowledgement loss")
                }
            } catch (_: IOException) {
            }
            assertTrue(first.isNotEmpty())
            assertTrue(file.exists())
            assertFalse(file.readText(Charsets.ISO_8859_1).contains(first))
            assertFalse(file.readText(Charsets.ISO_8859_1).contains("Private body"))
            val sent = mutableListOf<String>()
            val accepted =
                NotificationPublication(store()).publish(
                    JSONObject(publicationContext.toString()).put("revision", 2),
                    recipients,
                    records,
                    "synced",
                    phone.toECPrivateKey(),
                ) { _, body ->
                    sent.add(body.getString("jws"))
                    JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 1234)
                }
            assertEquals(first, sent.first())
            assertEquals(1234L, accepted)
            assertEquals(1, JSONObject(JWSObject.parse(sent.last()).payload.toString()).getInt("revision"))
        }
}
