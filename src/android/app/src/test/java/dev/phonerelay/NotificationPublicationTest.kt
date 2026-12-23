package dev.phonerelay

import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.crypto.ECDHDecrypter
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

class NotificationPublicationTest {
    @Test
    fun testCorrelationDoesNotEnterSignedEnvelopesDecryptedContentOrDurableCheckpoints() =
        runBlocking {
            val phone = ECKeyGenerator(Curve.P_256).generate()
            val browser = ECKeyGenerator(Curve.P_256).keyID("browser").generate()
            val recipients =
                JSONArray().put(
                    JSONObject().put("browserId", "browser").put("publicKey", JSONObject(browser.toPublicJWK().toJSONString())),
                )
            val publisher =
                NotificationPublication(
                    object : NotificationPublicationStore {
                        override fun read(): JSONObject? = null

                        override fun write(value: JSONObject) {
                            assertFalse(value.toString().contains("local-attempt"))
                            assertFalse(value.toString().contains("Ordinary sample"))
                        }
                    },
                )
            var received = false
            val accepted =
                publisher.publish(
                    JSONObject().put("protocol", PairingProtocol.VERSION).put("origin", "https://skylab.example.ts.net")
                        .put("owner", "owner").put("installation", "phone").put("epoch", 1).put("revision", 1),
                    recipients,
                    listOf(MirroringSource("test", "Phone Relay", "Test", "Ordinary sample", 1, testAttempt = "local-attempt")),
                    "synced",
                    phone.toECPrivateKey(),
                ) { path, body ->
                    val signed = JWSObject.parse(body.getString("jws"))
                    assertTrue(signed.verify(ECDSAVerifier(phone.toECPublicKey())))
                    val clear = JSONObject(signed.payload.toString())
                    assertFalse(clear.toString().contains("local-attempt"))
                    assertFalse(clear.toString().contains("Ordinary sample"))
                    if (path.endsWith("/records")) {
                        val encrypted = JWEObject.parse(clear.getJSONArray("envelopes").getJSONObject(0).getString("jwe"))
                        encrypted.decrypt(ECDHDecrypter(browser.toECPrivateKey()))
                        val content = JSONObject(encrypted.payload.toString())
                        assertEquals("Ordinary sample", content.getString("body"))
                        assertFalse(content.toString().contains("local-attempt"))
                        received = true
                    }
                    JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 1234)
                }
            assertTrue(received)
            assertEquals(1234L, accepted)
        }

    @Test
    fun rejectedCredentialsAreNotReplacedByCheckpointFencingAfterAnObservationChanges() =
        runBlocking {
            for (endpoint in listOf("/records", "/snapshots")) {
                for (status in listOf(401, 403)) {
                    val phone = ECKeyGenerator(Curve.P_256).generate()
                    val browser = ECKeyGenerator(Curve.P_256).keyID("browser").generate()
                    val recipients =
                        JSONArray().put(
                            JSONObject().put("browserId", "browser")
                                .put("publicKey", JSONObject(browser.toPublicJWK().toJSONString())),
                        )
                    var current = true
                    val gate = CompletableDeferred<Unit>()
                    val waiting = CompletableDeferred<Unit>()
                    val publisher =
                        NotificationPublication(
                            object : NotificationPublicationStore {
                                override fun read(): JSONObject? = null

                                override fun write(value: JSONObject) {
                                    check(current)
                                }
                            },
                        )
                    val result =
                        async {
                            try {
                                publisher.publish(
                                    JSONObject().put("protocol", PairingProtocol.VERSION)
                                        .put("origin", "https://skylab.example.ts.net").put("owner", "owner")
                                        .put("installation", "phone").put("epoch", 1).put("revision", 1),
                                    recipients,
                                    listOf(MirroringSource("a", "App", "Title", "Body", 1)),
                                    "synced",
                                    phone.toECPrivateKey(),
                                ) { path, body ->
                                    if (path.endsWith(endpoint)) {
                                        waiting.complete(Unit)
                                        gate.await()
                                        throw ReceiverOperationRejected(status)
                                    }
                                    JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 1234)
                                }
                                null
                            } catch (exception: Exception) {
                                exception
                            }
                        }
                    waiting.await()
                    current = false
                    gate.complete(Unit)
                    val rejection = result.await()
                    assertTrue(rejection is ReceiverOperationRejected)
                    assertEquals(status, (rejection as ReceiverOperationRejected).status)
                }
            }
        }

    @Test
    fun lostRecordAcknowledgementRetriesExactBytesButDefinitiveRejectionStartsANewPublication() =
        runBlocking {
            val phone = ECKeyGenerator(Curve.P_256).generate()
            val browser = ECKeyGenerator(Curve.P_256).keyID("browser").generate()
            val recipients =
                JSONArray().put(
                    JSONObject().put("browserId", "browser").put("publicKey", JSONObject(browser.toPublicJWK().toJSONString())),
                )
            val context =
                JSONObject().put("protocol", PairingProtocol.VERSION).put("origin", "https://skylab.example.ts.net")
                    .put("owner", "owner").put("installation", "phone").put("epoch", 1).put("revision", 1)
            val publisher = NotificationPublication()
            val records = listOf(MirroringSource("a", "App", "Title", "Body", 1))
            val uploads = mutableListOf<String>()
            var failure = 1
            val send: suspend (String, JSONObject) -> JSONObject = { path, body ->
                if (path.endsWith("/records")) {
                    uploads.add(body.getString("jws"))
                    if (failure == 1) error("Synthetic lost record acknowledgement")
                    if (failure == 2) throw ReceiverOperationRejected(409)
                }
                JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 1234)
            }
            try {
                publisher.publish(context, recipients, records, "synced", phone.toECPrivateKey(), send = send)
            } catch (
                _: IllegalStateException,
            ) {
            }
            context.put("revision", 2)
            failure = 2
            try {
                publisher.publish(context, recipients, records, "synced", phone.toECPrivateKey(), send = send)
            } catch (
                _: IllegalStateException,
            ) {
            }
            assertEquals(uploads[0], uploads[1])
            failure = 0
            publisher.publish(context, recipients, records, "synced", phone.toECPrivateKey(), send = send)
            assertEquals(2, JSONObject(JWSObject.parse(uploads[2]).payload.toString()).getInt("revision"))
            // A gateway/server failure is not proof the receiver rejected the write.
            val transientUploads = mutableListOf<String>()
            val transientPublisher = NotificationPublication()
            for (attempt in 1..2) {
                try {
                    transientPublisher.publish(context, recipients, records, "synced", phone.toECPrivateKey()) { path, body ->
                        if (path.endsWith("/records")) {
                            transientUploads.add(body.getString("jws"))
                            if (attempt == 1) throw ReceiverOperationRejected(503)
                        }
                        JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 1234)
                    }
                } catch (_: ReceiverOperationRejected) {
                }
            }
            assertEquals(transientUploads[0], transientUploads[1])
        }

    @Test
    fun unchangedObservationsReuseRecordsAndLostCommitAcknowledgementsRetryIdenticalBytes() =
        runBlocking {
            val phone = ECKeyGenerator(Curve.P_256).generate()
            val browser = ECKeyGenerator(Curve.P_256).keyID("browser").generate()
            val recipients =
                JSONArray().put(
                    JSONObject().put("browserId", "browser").put("publicKey", JSONObject(browser.toPublicJWK().toJSONString())),
                )
            val context =
                JSONObject().put("protocol", PairingProtocol.VERSION).put("origin", "https://skylab.example.ts.net")
                    .put("owner", "owner").put("installation", "phone").put("epoch", 1).put("revision", 1)
            var clock = 0L
            val publisher = NotificationPublication(now = { clock })
            val sources = listOf(MirroringSource("a", "App", "Title", "First", 1), MirroringSource("b", "App", "Title", "Second", 2))
            val uploads = mutableListOf<String>()
            val commits = mutableListOf<String>()
            var loseAcknowledgement = false
            val send: suspend (String, JSONObject) -> JSONObject = { path, body ->
                if (path.endsWith("/records")) {
                    uploads.add(body.getString("jws"))
                } else {
                    commits.add(body.getString("jws"))
                    if (loseAcknowledgement) error("Synthetic lost acknowledgement")
                }
                JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 1234)
            }
            publisher.publish(context, recipients, sources, "synced", phone.toECPrivateKey(), send = send)
            assertEquals(2, uploads.size)
            context.put("revision", 2)
            // Renewal: past the reuse window an unchanged observation sends a manifest only.
            clock += NotificationPublication.UNCHANGED_REUSE_MILLIS
            publisher.publish(context, recipients, sources, "synced", phone.toECPrivateKey(), send = send)
            assertEquals(2, uploads.size)
            assertEquals(2, commits.size)
            context.put("revision", 3)
            loseAcknowledgement = true
            val changed = listOf(sources[0].copy(body = "Changed"), sources[1])
            try {
                publisher.publish(context, recipients, changed, "synced", phone.toECPrivateKey(), send = send)
            } catch (
                _: IllegalStateException,
            ) {
            }
            assertEquals(3, uploads.size)
            context.put("revision", 4)
            loseAcknowledgement = false
            publisher.publish(context, recipients, changed, "synced", phone.toECPrivateKey(), send = send)
            assertEquals(3, uploads.size)
            assertEquals(commits[2], commits[3])
            val manifest = JSONObject(JWSObject.parse(commits.last()).payload.toString())
            assertEquals(3, manifest.getInt("revision"))
            assertEquals(1, manifest.getJSONArray("records").getJSONObject(1).getInt("revision"))
            // A lost commit may already have deleted old references at the receiver.
            context.put("revision", 4)
            loseAcknowledgement = true
            try {
                publisher.publish(
                    context,
                    recipients,
                    listOf(sources[0].copy(body = "Uncertain"), sources[1]),
                    "synced",
                    phone.toECPrivateKey(),
                    send = send,
                )
            } catch (
                _: IllegalStateException,
            ) {
            }
            context.put("revision", 5)
            loseAcknowledgement = false
            publisher.publish(context, recipients, changed, "synced", phone.toECPrivateKey(), send = send)
            assertEquals(6, uploads.size)
        }

    @Test
    fun referencesTheReceiverMayHaveExpiredAreSentAfresh() =
        runBlocking {
            val phone = ECKeyGenerator(Curve.P_256).generate()
            val browser = ECKeyGenerator(Curve.P_256).keyID("browser").generate()
            val recipients =
                JSONArray().put(
                    JSONObject().put("browserId", "browser").put("publicKey", JSONObject(browser.toPublicJWK().toJSONString())),
                )
            val context =
                JSONObject().put("protocol", PairingProtocol.VERSION).put("origin", "https://skylab.example.ts.net")
                    .put("owner", "owner").put("installation", "phone").put("epoch", 1).put("revision", 1)
            var clock = 0L
            val publisher = NotificationPublication(now = { clock })
            val sources = listOf(MirroringSource("a", "App", "Title", "First", 1))
            val uploads = mutableListOf<String>()
            var loseRecordAcknowledgement = true
            val send: suspend (String, JSONObject) -> JSONObject = { path, body ->
                if (path.endsWith("/records")) {
                    uploads.add(body.getString("jws"))
                    if (loseRecordAcknowledgement) error("Synthetic lost record acknowledgement")
                }
                JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 1234)
            }
            try {
                publisher.publish(context, recipients, sources, "synced", phone.toECPrivateKey(), send = send)
            } catch (_: IllegalStateException) {
            }
            // The receiver closes staging an hour after it opened, deleting what was staged.
            clock += 61 * 60_000L
            loseRecordAcknowledgement = false
            publisher.publish(context, recipients, sources, "synced", phone.toECPrivateKey(), send = send)
            assertNotEquals(uploads[0], uploads[1])

            // A snapshot left 24 hours without a commit loses its record bodies at the receiver.
            context.put("revision", 2)
            clock += 23 * 3_600_000L
            publisher.publish(context, recipients, sources, "synced", phone.toECPrivateKey(), send = send)
            assertEquals(3, uploads.size)
        }

    @Test
    fun anIdenticalSnapshotJustAcknowledgedIsNotSentAgainUntilSomethingChangesOrItIsDueForRenewal() =
        runBlocking {
            val phone = ECKeyGenerator(Curve.P_256).generate()

            fun recipient(id: String) =
                JSONObject().put("browserId", id)
                    .put("publicKey", JSONObject(ECKeyGenerator(Curve.P_256).keyID(id).generate().toPublicJWK().toJSONString()))
            val one = JSONArray().put(recipient("browser"))
            val two = JSONArray(one.toString()).put(recipient("second"))
            val sources = listOf(MirroringSource("a", "App", "Title", "First", 1))
            val checkpoint =
                object : NotificationPublicationStore {
                    var value: JSONObject? = null

                    override fun read() = value?.let { JSONObject(it.toString()) }

                    override fun write(value: JSONObject) {
                        this.value = JSONObject(value.toString())
                    }
                }
            var clock = 1_000L
            var receiverRevision = 0L
            val sent = mutableListOf<String>()
            val send: suspend (String, JSONObject) -> JSONObject = { path, body ->
                sent.add(path)
                if (path.endsWith("/snapshots")) receiverRevision++
                JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 5_000 + receiverRevision)
            }

            // Each call is a fresh publisher, as on the phone, so the skip survives process death.
            suspend fun publish(
                records: List<MirroringSource> = sources,
                recipients: JSONArray = one,
                epoch: Int = 1,
                state: String = "synced",
            ): Long {
                val context =
                    JSONObject().put("protocol", PairingProtocol.VERSION).put("origin", "https://skylab.example.ts.net")
                        .put("owner", "owner").put("installation", "phone").put("epoch", epoch).put("revision", receiverRevision + 1)
                return NotificationPublication(checkpoint, now = { clock })
                    .publish(context, recipients, records, state, phone.toECPrivateKey(), send = send)
            }
            assertEquals(5_001L, publish())
            assertEquals(listOf("/api/mirroring/records", "/api/mirroring/snapshots"), sent)

            // The recovery job 30 s after a change finds nothing new: nothing is sent, the last acceptance stands.
            clock += 30_000
            assertEquals(5_001L, publish())
            assertEquals(2, sent.size)

            // Every real change still publishes at once.
            assertEquals(5_002L, publish(records = listOf(sources[0].copy(body = "Changed"))))
            assertEquals(5_003L, publish())
            assertEquals(5_004L, publish(recipients = two))
            assertEquals(5_005L, publish(recipients = two, epoch = 2))
            receiverRevision++ // Something else published, such as a cleanup or another attempt.
            assertEquals(5_007L, publish(recipients = two, epoch = 2))
            val published = sent.size
            assertEquals(5_007L, publish(recipients = two, epoch = 2))
            assertEquals(published, sent.size)

            // Renewal: an hour later the unchanged snapshot is sent again, as a manifest only.
            clock += NotificationPublication.UNCHANGED_REUSE_MILLIS
            assertEquals(5_008L, publish(recipients = two, epoch = 2))
            assertEquals(listOf("/api/mirroring/snapshots"), sent.drop(published))
            // A clock that went backwards never skips.
            clock -= 2 * NotificationPublication.UNCHANGED_REUSE_MILLIS
            assertEquals(5_009L, publish(recipients = two, epoch = 2))
            // Cleanup snapshots are never skipped.
            assertEquals(5_010L, publish(records = emptyList(), recipients = two, epoch = 2, state = "stopped"))
            assertEquals(5_011L, publish(records = emptyList(), recipients = two, epoch = 2, state = "stopped"))
        }

    @Test
    fun theFirstSyncAfterAnUpdateSendsTheTextKeyThoughNoNotificationChanged() =
        runBlocking {
            val phone = ECKeyGenerator(Curve.P_256).generate()
            val browser = ECKeyGenerator(Curve.P_256).keyID("browser").generate()
            val checkpoint =
                object : NotificationPublicationStore {
                    var value: JSONObject? = null

                    override fun read() = value?.let { JSONObject(it.toString()) }

                    override fun write(value: JSONObject) {
                        this.value = JSONObject(value.toString())
                    }
                }
            val snapshots = mutableListOf<JSONObject>()

            suspend fun publish(textKey: ((String) -> String)?) {
                val context =
                    JSONObject().put("protocol", PairingProtocol.VERSION).put("origin", "https://skylab.example.ts.net")
                        .put("owner", "owner").put("installation", "phone").put("epoch", 1).put("revision", snapshots.size + 1)
                NotificationPublication(checkpoint, now = { 1_000 }).publish(
                    context,
                    recipients(listOf(browser)),
                    listOf(MirroringSource("a", "App", "Title", "First", 1)),
                    "synced",
                    phone.toECPrivateKey(),
                    textKey = textKey,
                ) { path, body ->
                    val jws = body.getString("jws")
                    if (path.endsWith("/snapshots")) snapshots.add(JSONObject(JWSObject.parse(jws).payload.toString()))
                    JSONObject().put("jws", jws).put("acceptedAt", 1234)
                }
            }
            publish(textKey = null) // The build before the update knew no text key.
            publish(textKey = { "key-for-$it" })

            assertEquals(2, snapshots.size)
            val details = JWEObject.parse(snapshots[1].getJSONArray("details").getJSONObject(0).getString("jwe"))
            details.decrypt(ECDHDecrypter(browser.toECPrivateKey()))
            assertEquals("key-for-browser", JSONObject(details.payload.toString()).getString("textKey"))

            publish(textKey = { "key-for-$it" })
            assertEquals(2, snapshots.size)
        }

    @Test
    fun theFirstSyncOfABuildThatCanMuteTellsTheBrowserSoEvenIfNothingElseChanged() =
        runBlocking {
            val phone = ECKeyGenerator(Curve.P_256).keyID("phone").generate()
            val browser = ECKeyGenerator(Curve.P_256).keyID("browser").generate()
            var saved: JSONObject? = null
            val checkpoint =
                object : NotificationPublicationStore {
                    override fun read() = saved?.let { JSONObject(it.toString()) }

                    override fun write(value: JSONObject) {
                        saved = JSONObject(value.toString())
                    }
                }
            val snapshots = mutableListOf<JSONObject>()
            val source = MirroringSource("a", "App", "Title", "First", 1)

            suspend fun publish() =
                NotificationPublication(checkpoint, now = { 1_000 }).publish(
                    JSONObject().put("protocol", PairingProtocol.VERSION).put("origin", "https://skylab.example.ts.net")
                        .put("owner", "owner").put("installation", "phone").put("epoch", 1).put("revision", snapshots.size + 1),
                    recipients(listOf(browser)),
                    listOf(source),
                    "synced",
                    phone.toECPrivateKey(),
                    textKey = { "key-for-$it" },
                ) { path, body ->
                    val jws = body.getString("jws")
                    if (path.endsWith("/snapshots")) snapshots.add(JSONObject(JWSObject.parse(jws).payload.toString()))
                    JSONObject().put("jws", jws).put("acceptedAt", 1234)
                }
            publish()
            // What the build before the update left behind.
            val before = PairingProtocol.digest("synced:0+textKey:a:" + NotificationPublication().fingerprint(source))
            saved!!.getJSONObject("committed").put("desired", before)
            publish()
            assertEquals(2, snapshots.size)
            val details = JWEObject.parse(snapshots[1].getJSONArray("details").getJSONObject(0).getString("jwe"))
            details.decrypt(ECDHDecrypter(browser.toECPrivateKey()))
            assertEquals(true, JSONObject(details.payload.toString()).opt("mutes"))
            publish()
            assertEquals(2, snapshots.size)
        }

    @Test
    fun actualNimbusPublicationEncryptsContextAndContentAndSignsTheCompleteManifest() =
        runBlocking {
            val phone = ECKeyGenerator(Curve.P_256).keyID("test-phone").generate()
            val browser = ECKeyGenerator(Curve.P_256).keyID("test-browser").generate()
            val context =
                JSONObject().put("protocol", PairingProtocol.VERSION).put("origin", "https://skylab.example.ts.net")
                    .put("owner", "configured-owner").put("installation", "test-phone").put("epoch", 1).put("revision", 1)
            val recipients =
                JSONArray().put(
                    JSONObject().put("browserId", "test-browser").put("publicKey", JSONObject(browser.toPublicJWK().toJSONString())),
                )
            val sent = mutableListOf<Pair<String, JSONObject>>()
            val publisher = NotificationPublication()
            val accepted =
                publisher.publish(
                    context,
                    recipients,
                    listOf(MirroringSource("opaque-id", "Synthetic app", "Test title", "Test body 😀", 42)),
                    "synced",
                    phone.toECPrivateKey(),
                ) { path, body ->
                    sent.add(path to body)
                    JSONObject().put("acceptedAt", 1234).put("jws", body.getString("jws"))
                }
            assertEquals(1234L, accepted)
            val recordJws = sent.first().second.getString("jws")
            val record = JWSObject.parse(recordJws)
            assertTrue(record.verify(ECDSAVerifier(phone.toECPublicKey())))
            assertFalse(record.payload.toString().contains("Synthetic app"))
            val envelope = JSONObject(record.payload.toString()).getJSONArray("envelopes").getJSONObject(0)
            val encrypted = JWEObject.parse(envelope.getString("jwe"))
            encrypted.decrypt(ECDHDecrypter(browser.toECPrivateKey()))
            val content = JSONObject(encrypted.payload.toString())
            assertEquals("Test body 😀", content.getString("body"))
            assertEquals("opaque-id", content.getString("id"))
            assertEquals(1, content.getInt("revision"))
            val manifestJws = sent.last().second.getString("jws")
            val manifest = JWSObject.parse(manifestJws)
            assertTrue(manifest.verify(ECDSAVerifier(phone.toECPublicKey())))
            assertEquals(
                PairingProtocol.digest(recordJws),
                JSONObject(manifest.payload.toString()).getJSONArray("records").getJSONObject(0).getString("hash"),
            )
            System.getenv("NOTIFICATION_INTEROP_FILE")?.let { path ->
                val publications = JSONArray().put(JSONObject().put("recordJws", recordJws).put("manifestJws", manifestJws))
                for (revision in 2..3) {
                    val operations = mutableListOf<Pair<String, JSONObject>>()
                    publisher.publish(
                        JSONObject(context.toString()).put("revision", revision),
                        recipients,
                        if (revision == 2) {
                            listOf(
                                MirroringSource("opaque-id", "Synthetic app", "Test title", "Updated body 😀", 43),
                            )
                        } else {
                            emptyList()
                        },
                        "synced",
                        phone.toECPrivateKey(),
                    ) { endpoint, body ->
                        operations.add(endpoint to body)
                        JSONObject().put("acceptedAt", 1234 + revision).put("jws", body.getString("jws"))
                    }
                    publications.put(
                        JSONObject().put("manifestJws", operations.last().second.getString("jws"))
                            .put("recordJws", if (revision == 2) operations.first().second.getString("jws") else JSONObject.NULL),
                    )
                }
                File(path).writeText(
                    JSONObject().put("recordJws", recordJws).put("manifestJws", manifestJws)
                        .put(
                            "phoneKey",
                            JSONObject(phone.toPublicJWK().toJSONString()),
                        ).put("phonePrivateKey", JSONObject(phone.toJSONString()))
                        .put("browserPrivateKey", JSONObject(browser.toJSONString())).put("publications", publications).toString(),
                )
            }
            Unit
        }

    private fun browsers(count: Int) = (1..count).map { ECKeyGenerator(Curve.P_256).keyID("browser-$it").generate() }

    private fun recipients(browsers: List<com.nimbusds.jose.jwk.ECKey>) =
        JSONArray(browsers.map { JSONObject().put("browserId", it.keyID).put("publicKey", JSONObject(it.toPublicJWK().toJSONString())) })

    private fun iconContext(revision: Long) =
        JSONObject().put("protocol", PairingProtocol.VERSION).put("origin", "https://skylab.example.ts.net")
            .put("owner", "owner").put("installation", "phone").put("epoch", 1).put("revision", revision)

    /** Decrypted content of every uploaded record, for one browser. */
    private fun contents(
        uploads: List<String>,
        browser: com.nimbusds.jose.jwk.ECKey,
    ) = uploads.map { jws ->
        val envelopes = JSONObject(JWSObject.parse(jws).payload.toString()).getJSONArray("envelopes")
        val envelope = (0 until envelopes.length()).map(envelopes::getJSONObject).single { it.getString("browserId") == browser.keyID }
        val encrypted = JWEObject.parse(envelope.getString("jwe"))
        encrypted.decrypt(ECDHDecrypter(browser.toECPrivateKey()))
        JSONObject(encrypted.payload.toString())
    }

    @Test
    fun anAppIconTravelsOnlyInsideEncryptedContentAndARecordWithoutOneOmitsTheField() =
        runBlocking {
            val phone = ECKeyGenerator(Curve.P_256).generate()
            val browser = browsers(1)
            val icon = Base64.getEncoder().encodeToString(ByteArray(600) { it.toByte() })
            val checkpoints = mutableListOf<String>()
            val uploads = mutableListOf<String>()
            NotificationPublication(
                object : NotificationPublicationStore {
                    override fun read(): JSONObject? = null

                    override fun write(value: JSONObject) {
                        checkpoints.add(value.toString())
                    }
                },
            ).publish(
                iconContext(1),
                recipients(browser),
                listOf(MirroringSource("with", "Mail", "Title", "Body", 2, appIcon = icon), MirroringSource("without", "Notes", "", "", 1)),
                "synced",
                phone.toECPrivateKey(),
            ) { path, body ->
                assertFalse(JSONObject(JWSObject.parse(body.getString("jws")).payload.toString()).toString().contains(icon))
                if (path.endsWith("/records")) uploads.add(body.getString("jws"))
                JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 1234)
            }
            val (with, without) = contents(uploads, browser[0])
            assertEquals(icon, with.getString("appIcon"))
            assertFalse(without.has("appIcon"))
            assertTrue(checkpoints.none { it.contains(icon) })
        }

    @Test
    fun aNotificationAndroidRedactedIsMarkedRedactedAndAnOrdinaryOneOmitsTheField() =
        runBlocking {
            val phone = ECKeyGenerator(Curve.P_256).generate()
            val browser = browsers(1)
            val uploads = mutableListOf<String>()
            NotificationPublication().publish(
                iconContext(1),
                recipients(browser),
                listOf(
                    MirroringSource("code", "Bank", "Sensitive notification content hidden", "", 2, redacted = true),
                    MirroringSource("plain", "Notes", "Title", "Body", 1),
                ),
                "synced",
                phone.toECPrivateKey(),
            ) { path, body ->
                if (path.endsWith("/records")) uploads.add(body.getString("jws"))
                JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 1234)
            }
            val (code, plain) = contents(uploads, browser[0])
            assertTrue(code.getBoolean("redacted"))
            assertFalse(plain.has("redacted"))
        }

    @Test
    fun aPushedTextIsMarkedInsideTheEncryptionAndANotificationOmitsTheField() =
        runBlocking {
            val phone = ECKeyGenerator(Curve.P_256).generate()
            val browser = browsers(1)
            val uploads = mutableListOf<String>()
            NotificationPublication().publish(
                iconContext(1),
                recipients(browser),
                listOf(
                    MirroringSource("text", "", "", "Buy milk", 2, pushedText = true),
                    MirroringSource("plain", "Notes", "Title", "Body", 1),
                ),
                "synced",
                phone.toECPrivateKey(),
            ) { path, body ->
                if (path.endsWith("/records")) uploads.add(body.getString("jws"))
                JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 1234)
            }
            val (text, plain) = contents(uploads, browser[0])
            assertTrue(text.getBoolean("pushedText"))
            assertEquals("Buy milk", text.getString("body"))
            assertFalse(plain.has("pushedText"))
            assertFalse(uploads.any { JWSObject.parse(it).payload.toString().contains("pushedText") })
        }

    @Test
    fun whetherTheBrowserMayDismissARecordTravelsInsideTheEncryptionAndChangesTheRecord() =
        runBlocking {
            val phone = ECKeyGenerator(Curve.P_256).generate()
            val browser = browsers(1)
            val uploads = mutableListOf<String>()
            val journal = MemoryPublicationStore()
            val publication = NotificationPublication(journal)

            suspend fun publish(
                revision: Long,
                dismissable: Boolean,
            ) = publication.publish(
                iconContext(revision),
                recipients(browser),
                listOf(MirroringSource("song", "Player", "Song", "", 1, dismissable = dismissable)),
                "synced",
                phone.toECPrivateKey(),
            ) { path, body ->
                if (path.endsWith("/records")) uploads.add(body.getString("jws"))
                JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 1234)
            }
            publish(1, dismissable = true)
            assertEquals(mapOf("song" to 1L), NotificationPublication.synced(journal.read())?.mapValues { it.value.revision })
            publish(2, dismissable = false)
            assertEquals(listOf(true, false), contents(uploads, browser[0]).map { it.getBoolean("dismissable") })
            assertFalse(uploads.any { JWSObject.parse(it).payload.toString().contains("dismissable") })
            assertEquals(mapOf("song" to 2L), NotificationPublication.synced(journal.read())?.mapValues { it.value.revision })
        }

    @Test
    fun noSyncedRevisionIsKnownWhileAPublicationIsUnderWay() {
        assertEquals(emptyMap<String, NotificationPublication.Reference>(), NotificationPublication.synced(null))
        val unfinished =
            JSONObject().put("version", 1).put("acknowledged", JSONObject()).put("pending", JSONObject())
        assertEquals(null, NotificationPublication.synced(unfinished))
    }

    @Test
    fun onlyTheChosenBrowserReceivesAPushedTextIncludingAfterTheRecipientsChange() =
        runBlocking {
            val phone = ECKeyGenerator(Curve.P_256).generate()
            val (laptop, desktop, tablet) = browsers(3)
            val publisher = NotificationPublication()
            val uploads = mutableListOf<String>()

            suspend fun publish(
                revision: Long,
                paired: List<com.nimbusds.jose.jwk.ECKey>,
                browserId: String?,
            ): List<String> {
                uploads.clear()
                publisher.publish(
                    iconContext(revision),
                    recipients(paired),
                    listOf(MirroringSource("text", "", "", "Buy milk", 2, pushedText = true, browserId = browserId)),
                    "synced",
                    phone.toECPrivateKey(),
                ) { path, body ->
                    if (path.endsWith("/records")) uploads.add(body.getString("jws"))
                    JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 1234)
                }
                return uploads.toList()
            }

            fun assertOnlyLaptopReads(
                sent: List<String>,
                others: List<com.nimbusds.jose.jwk.ECKey>,
            ) {
                val text = contents(sent, laptop).single()
                assertEquals("Buy milk", text.getString("body"))
                assertFalse(text.has("otherBrowser"))
                for (other in others) {
                    val marker = contents(sent, other).single()
                    assertFalse(marker.toString().contains("milk"))
                    assertTrue(marker.getBoolean("otherBrowser"))
                    assertTrue(marker.getBoolean("pushedText"))
                    assertEquals(0, marker.getLong("notificationTime"))
                }
            }
            assertOnlyLaptopReads(publish(1, listOf(laptop, desktop), laptop.keyID), listOf(desktop))
            assertOnlyLaptopReads(publish(2, listOf(laptop, desktop, tablet), laptop.keyID), listOf(desktop, tablet))
            // Unchanged, it is reused; meant for another browser, it never is.
            assertEquals(0, publish(3, listOf(laptop, desktop, tablet), laptop.keyID).size)
            val moved = publish(3, listOf(laptop, desktop, tablet), desktop.keyID)
            assertTrue(contents(moved, laptop).single().getBoolean("otherBrowser"))
            assertEquals("Buy milk", contents(moved, desktop).single().getString("body"))
            // A browser that is gone leaves the text unreadable to everyone.
            val orphaned = publish(4, listOf(desktop, tablet), laptop.keyID)
            for (browser in listOf(desktop, tablet)) {
                assertTrue(contents(orphaned, browser).single().getBoolean("otherBrowser"))
            }
        }

    @Test
    fun aChangedIconRepublishesItsRecordAndAnUnchangedOneIsReused() =
        runBlocking {
            val phone = ECKeyGenerator(Curve.P_256).generate()
            val browser = browsers(1)
            val publisher = NotificationPublication()
            val uploads = mutableListOf<String>()
            val send: suspend (String, JSONObject) -> JSONObject = { path, body ->
                if (path.endsWith("/records")) uploads.add(body.getString("jws"))
                JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 1234)
            }
            val mail = MirroringSource("mail", "Mail", "Title", "Body", 2, appIcon = "AAAA")
            val notes = MirroringSource("notes", "Notes", "Title", "Body", 1, appIcon = "BBBB")
            publisher.publish(iconContext(1), recipients(browser), listOf(mail, notes), "synced", phone.toECPrivateKey(), send = send)
            assertEquals(2, uploads.size)
            publisher.publish(
                iconContext(2),
                recipients(browser),
                listOf(mail.copy(appIcon = "CCCC"), notes),
                "synced",
                phone.toECPrivateKey(),
                send = send,
            )
            assertEquals(3, uploads.size)
            assertEquals("CCCC", contents(uploads, browser[0]).last().getString("appIcon"))
        }

    @Test
    fun aRecordItsIconWouldPushPastTransportCapacityIsPublishedWithoutTheIcon() =
        runBlocking {
            val phone = ECKeyGenerator(Curve.P_256).generate()
            // Four recipients carry the longest text, but not that text plus an icon at the cap.
            val browser = browsers(4)
            val icon = Base64.getEncoder().encodeToString(ByteArray(NotificationAppIcons.MAX_BYTES))
            val uploads = mutableListOf<String>()
            NotificationPublication().publish(
                iconContext(1),
                recipients(browser),
                listOf(MirroringSource("long", "", "", "😀".repeat(16_000), 1, appIcon = icon)),
                "synced",
                phone.toECPrivateKey(),
            ) { path, body ->
                if (path.endsWith("/records")) uploads.add(body.getString("jws"))
                JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 1234)
            }
            val content = contents(uploads, browser[0]).single()
            assertEquals("😀".repeat(16_000), content.getString("body"))
            assertFalse(content.has("appIcon"))
        }
}

private class MemoryPublicationStore : NotificationPublicationStore {
    private var saved: String? = null

    override fun read() = saved?.let(::JSONObject)

    override fun write(value: JSONObject) {
        saved = value.toString()
    }
}
