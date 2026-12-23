package dev.phonerelay

import android.content.Context
import android.util.AtomicFile
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import javax.crypto.spec.SecretKeySpec

/** Actual no-backup files/crypto, synthetic connection-forgetting/Keystore deletion and HTTP boundaries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PhoneSecurityResetTest {
    @Test
    fun secondOfflineDisconnectDurablyRearmsTheConnectionPhaseEvenWithAnExistingRemoteReset() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val phone = ECKeyGenerator(Curve.P_256).keyID("phone").generate()
            val identity =
                JSONObject().put("installation", "phone").put("owner", "owner")
                    .put("origin", "https://skylab.example.ts.net").put("publicKey", JSONObject(phone.toPublicJWK().toJSONString()))
            val store = PhoneResetStore(context) {}
            store.offer(0, identity) { PairingProtocol.sign(it, phone.toECPrivateKey()) }
            var tracked = true
            PhoneSecurityReset(store, {}, { tracked = false }) { _, _ -> error("Offline") }.disconnect()
            tracked = true // A connection check finding the owner again does not approve mirroring.
            var sends = 0
            val repeated =
                PhoneSecurityReset(
                    store,
                    {},
                    { throw IllegalStateException("Synthetic process loss before forgetting the connection") },
                ) { _, _ ->
                    sends++
                    error("Disconnecting must not contact the receiver")
                }
            assertThrows(IllegalStateException::class.java) { repeated.disconnect() }
            assertEquals(0, sends)
            val recreated =
                PhoneSecurityReset(PhoneResetStore(context) {}, {}, { tracked = false }) { _, _ ->
                    JSONObject().put("installation", "phone").put("reset", true)
                }
            assertFalse(recreated.recover())
            assertFalse(tracked)
        }

    @Test
    fun keyLossBetweenSigningAndCheckpointWriteCannotRecreateDeletedEncryptedWorkOrItsWrappingKey() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val phone = ECKeyGenerator(Curve.P_256).keyID("phone").generate()
            val browser = ECKeyGenerator(Curve.P_256).keyID("browser").generate()
            val identity =
                JSONObject().put("installation", "phone").put("owner", "owner")
                    .put("origin", "https://skylab.example.ts.net").put("publicKey", JSONObject(phone.toPublicJWK().toJSONString()))
            var keyLost = false
            val identities =
                PairingIdentityStore(context, resetKeyDeletion = {}) {
                    if (keyLost) throw android.security.keystore.KeyPermanentlyInvalidatedException()
                    SecretKeySpec(ByteArray(16) { 7 }, "AES")
                }
            identities.save(identity)
            val resets = PhoneResetStore(context) {}
            resets.offer(0, identity) { PairingProtocol.sign(it, phone.toECPrivateKey()) }
            var wrappingKeyUses = 0
            val checkpoint =
                NotificationCheckpointStore(context) {
                    wrappingKeyUses++
                    SecretKeySpec(ByteArray(16) { 9 }, "AES")
                }
            val publication =
                NotificationPublication(
                    object : NotificationPublicationStore {
                        override fun read() = checkpoint.read()

                        override fun write(value: JSONObject) {
                            // Resume a signed writer after another task has finished permanent-key-loss cleanup.
                            keyLost = true
                            assertNull(identities.read())
                            checkpoint.write(value)
                        }
                    },
                )
            val contextFields =
                JSONObject().put("protocol", PairingProtocol.VERSION).put("origin", identity.getString("origin"))
                    .put("owner", "owner").put("installation", "phone").put("epoch", 1).put("revision", 1)
            val recipients =
                JSONArray().put(
                    JSONObject().put("browserId", "browser").put("publicKey", JSONObject(browser.toPublicJWK().toJSONString())),
                )
            var sends = 0
            val failure =
                runCatching {
                    publication.publish(
                        contextFields,
                        recipients,
                        listOf(MirroringSource("record", "Synthetic", "Title", "Private body", 1)),
                        "synced",
                        phone.toECPrivateKey(),
                    ) { _, _ ->
                        sends++
                        error("Stale publication must never reach transport")
                    }
                }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals(0, sends)
            assertEquals(0, wrappingKeyUses)
            assertFalse(File(context.noBackupFilesDir, "notification-publication").exists())
            resets.acknowledge(resets.pending()!!.getString("jws"))
            assertThrows(IllegalStateException::class.java) { checkpoint.write(JSONObject()) }
            val lateConstructed =
                NotificationCheckpointStore(context, generation = identities.generation) {
                    error("Old authority must not wrap a new key")
                }
            assertThrows(IllegalStateException::class.java) { lateConstructed.write(JSONObject()) }
            val fresh = NotificationCheckpointStore(context) { SecretKeySpec(ByteArray(16) { 9 }, "AES") }
            fresh.write(JSONObject().put("synthetic", "new generation"))
            assertEquals("new generation", fresh.read()!!.getString("synthetic"))
        }

    @Test
    fun destructionTransportUsesOnlyTheFixedResetRouteWithoutCredentials() =
        runBlocking {
            val bytes = ByteArrayOutputStream()
            lateinit var connection: HttpURLConnection
            val client =
                PairingReceiverClient(
                    "https://skylab.example.ts.net",
                    openConnection = { url ->
                        object : HttpURLConnection(url) {
                            override fun connect() {}

                            override fun disconnect() {}

                            override fun usingProxy() = false

                            override fun getOutputStream() = bytes

                            override fun getResponseCode() = 200

                            override fun getInputStream() = """{"installation":"phone","reset":true}""".byteInputStream()
                        }.also { connection = it }
                    },
                )
            assertTrue(client.destroy("synthetic-destruction-signature").getBoolean("reset"))
            assertEquals("/api/mirroring/reset", connection.url.path)
            assertEquals("POST", connection.requestMethod)
            assertNull(connection.getRequestProperty("Authorization"))
            assertFalse(connection.instanceFollowRedirects)
            assertEquals(setOf("jws"), JSONObject(bytes.toString("UTF-8")).keys().asSequence().toSet())
        }

    @Test
    fun lostLegacyKeysStillDeleteLocalContentAndReportThatRemoteCleanupCannotBeClaimed() {
        val context = RuntimeEnvironment.getApplication()
        var forgotten = false
        var deleted = false
        val reset =
            PhoneSecurityReset(
                PhoneResetStore(context) { deleted = true },
                { throw IllegalStateException("Synthetic lost legacy key") },
                { forgotten = true },
            ) { _, _ -> error("No reset authority") }
        reset.disconnect()
        assertTrue(forgotten)
        assertTrue(deleted)
        assertEquals(PhoneResetStatus.UNAVAILABLE, reset.status.value)
    }

    @Test
    fun permanentStorageKeyLossTurnsMirroringOffAndUsesSavedDestructionAuthorityWithoutForgettingTheConnection() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val phone = ECKeyGenerator(Curve.P_256).keyID("phone").generate()
            val identity =
                JSONObject().put("installation", "phone").put("owner", "owner")
                    .put("origin", "https://skylab.example.ts.net").put("publicKey", JSONObject(phone.toPublicJWK().toJSONString()))
            var lost = false
            val store =
                PairingIdentityStore(context, resetKeyDeletion = {}) {
                    if (lost) throw android.security.keystore.KeyPermanentlyInvalidatedException()
                    SecretKeySpec(ByteArray(16) { 7 }, "AES")
                }
            store.save(identity)
            val resets = PhoneResetStore(context) {}
            resets.offer(0, identity) { PairingProtocol.sign(it, phone.toECPrivateKey()) }
            context.getSharedPreferences("notification-mirroring", Context.MODE_PRIVATE).edit().putBoolean("enabled", true).commit()
            lost = true
            assertNull(store.read())
            assertFalse(AndroidMirroringPlatform(context).enabled)
            assertTrue(AndroidMirroringPlatform(context).undecided)
            val recovery =
                PhoneSecurityReset(resets, { error("No keys") }, { error("Preserve the connection tracking") }) { _, _ ->
                    JSONObject().put("installation", "phone").put("reset", true)
                }
            assertFalse(recovery.recover())
            assertNull(PairingIdentityStore(context).read())
        }

    @Test
    fun processRecreationAfterLocalDeletionStillForgetsTheConnectionWithoutKeys() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val store = PhoneResetStore(context) {}
            val reset =
                PhoneSecurityReset(store, {}, { throw IllegalStateException("Synthetic interrupted connection forgetting") }) { _, _ ->
                    error("No remote installation")
                }
            assertThrows(IllegalStateException::class.java) { reset.disconnect() }
            var forgotten = false
            val recreated = PhoneSecurityReset(PhoneResetStore(context) {}, {}, { forgotten = true }) { _, _ -> error("No authority") }
            assertFalse(recreated.recover())
            assertTrue(forgotten)
        }

    @Test
    fun failedLocalDeletionStillForgetsTheConnectionAndRecoveryFinishesBeforeAnyRemoteDestruction() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val phone = ECKeyGenerator(Curve.P_256).keyID("phone").generate()
            val identity =
                JSONObject().put("installation", "phone").put("owner", "owner")
                    .put("origin", "https://skylab.example.ts.net").put("publicKey", JSONObject(phone.toPublicJWK().toJSONString()))
            var failDelete = true

            fun store() = PhoneResetStore(context) { check(!failDelete) }
            store().offer(0, identity) { PairingProtocol.sign(it, phone.toECPrivateKey()) }
            var forgotten = 0
            var sent = 0
            val reset =
                PhoneSecurityReset(store(), {}, { forgotten++ }) { _, _ ->
                    sent++
                    error("Local deletion not finished")
                }
            assertThrows(IllegalStateException::class.java) { reset.disconnect() }
            assertEquals(1, forgotten)
            assertEquals(PhoneResetStatus.LOCAL_FAILED, reset.status.value)
            assertFalse(store().allows(store().generation))
            assertTrue(reset.recover())
            // Remote destruction waits for local deletion to finish.
            assertEquals(0, sent)
            failDelete = false
            val recreated =
                PhoneSecurityReset(store(), { error("Do not recreate authority") }, { forgotten++ }) { _, _ ->
                    sent++
                    JSONObject().put("installation", "other").put("reset", true)
                }
            assertTrue(recreated.recover())
            assertEquals(1, sent)
            assertEquals(1, forgotten)
            assertEquals(PhoneResetStatus.FAILED, recreated.status.value)
            assertTrue(store().pending() != null)
        }

    @Test
    fun aResetSetAsideWhileItIsBeingSentNeitherBlocksNorTouchesTheNextInstallation() =
        runBlocking {
            for (answered in listOf(true, false)) {
                val context = RuntimeEnvironment.getApplication()
                File(context.noBackupFilesDir, "phone-security-reset").delete()

                fun identity(
                    id: String,
                    key: ECKey,
                ) = JSONObject().put("installation", id).put("owner", "owner").put("origin", "https://$id.example.ts.net")
                    .put("publicKey", JSONObject(key.toPublicJWK().toJSONString()))
                val old = ECKeyGenerator(Curve.P_256).keyID("old").generate()
                val new = ECKeyGenerator(Curve.P_256).keyID("new").generate()
                val store = PhoneResetStore(context) {}
                store.offer(0, identity("old", old)) { PairingProtocol.sign(it, old.toECPrivateKey()) }
                lateinit var reset: PhoneSecurityReset
                val sent = mutableListOf<String>()
                var reachable = answered
                reset =
                    PhoneSecurityReset(store, {}, {}) { origin, _ ->
                        sent.add(origin)
                        if (sent.size == 1) {
                            reset.setUpAnyway()
                            store.offer(store.generation, identity("new", new)) { PairingProtocol.sign(it, new.toECPrivateKey()) }
                        }
                        if (!reachable) throw IOException("Synthetic dead receiver")
                        JSONObject().put("installation", "old").put("reset", true)
                    }
                reset.disconnect()
                assertFalse(store.allows(store.generation))
                assertEquals(!answered, reset.recover())
                assertEquals(PhoneResetStatus.NONE, reset.status.value)
                assertTrue(store.allows(store.generation))
                assertEquals(if (answered) emptyList() else listOf("https://old.example.ts.net"), reset.unconfirmedReceivers())
                // Disconnecting the new installation too keeps both resets, each for its own receiver.
                sent.clear()
                sent.add("")
                reachable = false
                reset.disconnect()
                assertTrue(reset.recover())
                val expected = listOf("https://new.example.ts.net") + if (answered) emptyList() else listOf("https://old.example.ts.net")
                assertEquals(expected, sent.drop(1))
                assertEquals(PhoneResetStatus.FAILED, reset.status.value)
            }
        }

    @Test
    fun enrollmentCannotLeaveThePhoneBeforeDestructionAuthorityIsSaved() =
        runBlocking {
            val platform =
                object : PhonePairingTest.Platform() {
                    var prepared = false

                    override suspend fun prepareReset(state: JSONObject) {
                        prepared = true
                        assertEquals(PairingProtocol.digest(JSONObject(enrollment()).getString("token")), state.getString("enrollmentHash"))
                        throw IOException("Synthetic reset journal write failure")
                    }
                }
            val setup = PhonePairing(platform).setup
            val preview = (setup.preview(platform.enrollment()) as ScanOutcome.Ready).preview
            assertEquals(SetupPhase.FAILED, setup.approve(preview).phase)
            assertTrue(platform.prepared)
            assertTrue(platform.sent.isEmpty())
        }

    @Test
    fun offlineDisconnectDeletesLocalContentAndKeysBeforeRetryingWithNoCredentialsOrPrivateKey() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val phone = ECKeyGenerator(Curve.P_256).keyID("phone").generate()
            val identity =
                JSONObject().put("installation", "phone").put("owner", "owner")
                    .put("origin", "https://skylab.example.ts.net").put("publicKey", JSONObject(phone.toPublicJWK().toJSONString()))
            var keyDeleted = false

            fun store() = PhoneResetStore(context) { keyDeleted = true }
            val oldStore = PairingIdentityStore(context, storageKey = { SecretKeySpec(ByteArray(16) { 7 }, "AES") })
            oldStore.save(identity)
            store().offer(0, identity) { command -> PairingProtocol.sign(command, phone.toECPrivateKey()) }
            val key = SecretKeySpec(ByteArray(16) { 9 }, "AES")
            val content = NotificationCheckpointStore(context, wrappingKey = { key })
            val cleanup = NotificationCheckpointStore(context, AtomicFile(File(context.noBackupFilesDir, "notification-cleanup"))) { key }
            content.write(JSONObject().put("synthetic", "Private obsolete notification"))
            cleanup.write(JSONObject().put("synthetic", "Old signed clear"))
            context.getSharedPreferences("notification-mirroring", Context.MODE_PRIVATE).edit().putBoolean("enabled", true).commit()
            var tracked = true
            var sends = 0
            val reset =
                PhoneSecurityReset(store(), {}, { tracked = false }) { _, _ ->
                    sends++
                    throw IOException("Synthetic offline")
                }
            reset.disconnect()
            assertFalse(tracked)
            assertTrue(keyDeleted)
            assertEquals(PhoneResetStatus.PENDING, reset.status.value)
            assertEquals(0, sends)
            assertNull(oldStore.read())
            assertThrows(IllegalStateException::class.java) { oldStore.save(identity) }
            assertNull(content.read())
            assertNull(cleanup.read())
            assertFalse(AndroidMirroringPlatform(context).enabled)
            assertTrue(AndroidMirroringPlatform(context).undecided)
            assertTrue(reset.recover())
            assertEquals(PhoneResetStatus.FAILED, reset.status.value)
            val pending = store().pending()!!
            assertFalse(pending.toString().contains("Private obsolete"))
            val jws = pending.getString("jws")
            assertTrue(JWSObject.parse(jws).verify(ECDSAVerifier(phone.toECPublicKey())))
            var attempts = 0
            val recreated =
                PhoneSecurityReset(store(), { error("Deleted keys must not be read") }, { error("Already forgotten") }) { origin, sent ->
                    assertEquals("https://skylab.example.ts.net", origin)
                    assertEquals(jws, sent)
                    attempts++
                    if (attempts == 1) throw IOException("Synthetic acknowledgement loss")
                    JSONObject().put("installation", "phone").put("reset", true)
                }
            assertTrue(recreated.recover())
            assertFalse(recreated.recover())
            assertEquals(PhoneResetStatus.NONE, recreated.status.value)
            assertNull(store().pending())
            assertThrows(IllegalStateException::class.java) { oldStore.save(identity) }
            assertNull(PairingIdentityStore(context).read())
        }
}
