package dev.phonerelay

import com.nimbusds.jose.EncryptionMethod
import com.nimbusds.jose.JWEAlgorithm
import com.nimbusds.jose.JWEHeader
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.ECDHEncrypter
import org.json.JSONArray
import org.json.JSONObject
import java.security.PrivateKey

class NotificationCapacityException : IllegalStateException("Encrypted notification publication exceeds transport capacity")

/** One record buffer, compact fingerprints/references, and one retry envelope; never a whole-state ciphertext buffer. */
class NotificationPublication(
    private val store: NotificationPublicationStore? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    companion object {
        /**
         * An identical synced snapshot acknowledged this recently, at the receiver's current revision, is
         * not sent again. Renewal runs every 12 hours, far inside the 24-hour browser expiry.
         */
        const val UNCHANGED_REUSE_MILLIS = 3_600_000L

        /** The receiver deletes record bodies once its snapshot goes 24 hours without a commit. */
        const val ACKNOWLEDGED_REUSE_MILLIS = 20 * 3_600_000L

        /** The receiver closes staging, deleting what was staged, an hour after it opened. */
        const val STAGED_REUSE_MILLIS = 50 * 60_000L

        /**
         * Each record of the snapshot the receiver last accepted from [journal]. Null while a publication is under
         * way or since one failed, and while mirroring isn't syncing: then nobody knows.
         */
        fun synced(journal: JSONObject?): Map<String, Reference>? {
            if (journal == null) return emptyMap()
            if (journal.has("pending") || !journal.has("committed")) return null
            return references(journal.getJSONObject("acknowledged"))
        }

        private fun references(value: JSONObject): MutableMap<String, Reference> =
            value.keys().asSequence().associateWith { id ->
                val reference = value.getJSONObject(id)
                Reference(reference.getString("fingerprint"), reference.getLong("revision"), reference.getString("hash"))
            }.toMutableMap().also { require(it.size <= 200) }
    }

    /** The last acknowledged synced snapshot: its content digest, revision, receiver time and local time. */
    private data class Committed(val desired: String, val revision: Long, val acceptedAt: Long, val at: Long)

    /** A record the receiver holds: its content's fingerprint, the revision that sent it and its signature's hash. */
    data class Reference(val fingerprint: String, val revision: Long, val hash: String)

    private data class RetryRecord(val recordId: String, val jws: String)

    private data class Attempt(
        val scope: String,
        val desired: String,
        val context: JSONObject,
        val references: MutableMap<String, Reference>,
        var retryRecord: RetryRecord? = null,
        var manifest: String? = null,
        val startedAt: Long,
    )

    private var acknowledgedScope: String? = null
    private var acknowledged = emptyMap<String, Reference>()
    private var committed: Committed? = null
    private var pending: Attempt? = null
    private var loaded = false

    private fun encoded(values: Map<String, Reference>): JSONObject =
        JSONObject().apply {
            values.forEach { (id, ref) ->
                put(id, JSONObject().put("fingerprint", ref.fingerprint).put("revision", ref.revision).put("hash", ref.hash))
            }
        }

    private fun load() {
        if (loaded) return
        store?.read()?.let { value ->
            require(value.getInt("version") == 1)
            acknowledgedScope = value.optString("scope").takeIf { it.isNotEmpty() }
            acknowledged = references(value.getJSONObject("acknowledged"))
            committed =
                value.optJSONObject("committed")?.let {
                    Committed(it.getString("desired"), it.getLong("revision"), it.getLong("acceptedAt"), it.getLong("at"))
                }
            pending =
                value.optJSONObject("pending")?.let { attempt ->
                    Attempt(
                        attempt.getString("scope"), attempt.getString("desired"), attempt.getJSONObject("context"),
                        references(attempt.getJSONObject("references")),
                        attempt.optJSONObject("record")?.let { RetryRecord(it.getString("id"), it.getString("jws")) },
                        attempt.optString("manifest").takeIf { it.isNotEmpty() },
                        attempt.optLong("startedAt"),
                    )
                }
        }
        loaded = true
    }

    private fun checkpoint() {
        store?.write(
            JSONObject().put("version", 1).put("scope", acknowledgedScope ?: "")
                .put("acknowledged", encoded(acknowledged)).apply {
                    committed?.let {
                        put(
                            "committed",
                            JSONObject().put("desired", it.desired).put("revision", it.revision)
                                .put("acceptedAt", it.acceptedAt).put("at", it.at),
                        )
                    }
                    pending?.let { attempt ->
                        put(
                            "pending",
                            JSONObject().put("scope", attempt.scope).put("desired", attempt.desired)
                                .put("context", attempt.context).put("references", encoded(attempt.references))
                                .put("startedAt", attempt.startedAt).apply {
                                    attempt.retryRecord?.let { put("record", JSONObject().put("id", it.recordId).put("jws", it.jws)) }
                                    attempt.manifest?.let { put("manifest", it) }
                                },
                        )
                    }
                },
        )
    }

    private fun discardRejectedAttempt(rejection: ReceiverOperationRejected) {
        pending = null
        try {
            checkpoint()
        } catch (failure: Exception) {
            // A superseding observation must fence stale writes, not replace a real 401/403
            // with the journal's generation-check error and thereby bypass credential recovery.
            rejection.addSuppressed(failure)
        }
    }

    suspend fun publish(
        context: JSONObject,
        recipients: JSONArray,
        records: List<MirroringSource>,
        state: String,
        signingKey: PrivateKey,
        omitted: Int = 0,
        textKey: ((browserId: String) -> String)? = null,
        send: suspend (String, JSONObject) -> JSONObject,
    ): Long {
        load()
        require(records.size <= 200 && records.map { it.id }.distinct().size == records.size && (state == "synced" || records.isEmpty()))
        require(omitted >= 0 && (state == "synced" || omitted == 0))
        val scopeContext = JSONObject(context.toString()).apply { remove("revision") }
        val scope = PairingProtocol.digest(scopeContext.toString() + recipients.toString())
        val fingerprints = records.associate { it.id to fingerprint(it) }
        // Counts what the details add, or the first sync after an update from a build without it is skipped as unchanged.
        val details = if (textKey == null) "$omitted" else "$omitted+textKey+mutes"
        val desired = PairingProtocol.digest("$state:$details:" + fingerprints.entries.joinToString { it.key + ":" + it.value })
        val next = context.getLong("revision")
        committed?.let { last ->
            // Same recipients, epoch and content, and nothing else has published since: sending it again changes nothing.
            if (state == "synced" && pending == null && acknowledgedScope == scope && last.desired == desired &&
                next == last.revision + 1 && now() - last.at in 0 until UNCHANGED_REUSE_MILLIS
            ) {
                return last.acceptedAt
            }
        }
        val attempt =
            pending?.takeIf {
                it.scope == scope && it.desired == desired && it.context.getLong("revision") in (next - 1)..next &&
                    now() - it.startedAt in 0 until STAGED_REUSE_MILLIS
            } ?: Attempt(scope, desired, JSONObject(context.toString()), mutableMapOf(), startedAt = now()).also { pending = it }
        val baselineFresh = committed?.let { now() - it.at in 0 until ACKNOWLEDGED_REUSE_MILLIS } == true
        for (source in records) {
            val fingerprint = fingerprints.getValue(source.id)
            if (attempt.references.containsKey(source.id)) continue
            val reusable = acknowledged[source.id]?.takeIf { baselineFresh && acknowledgedScope == scope && it.fingerprint == fingerprint }
            if (reusable != null) {
                attempt.references[source.id] = reusable
                continue
            }
            val jws =
                attempt.retryRecord?.takeIf { it.recordId == source.id }?.jws ?: run {
                    fun signed(source: MirroringSource): String {
                        val record =
                            JSONObject(attempt.context.toString()).put("type", "notification-record").put("id", source.id)
                                .put("envelopes", encrypt(recipients) { contentFor(it, attempt.context, source).toString() })
                        return boundedSignature(record, signingKey)
                    }
                    // The icon is decoration: a record it would push past capacity goes without it.
                    val jws =
                        try {
                            signed(source)
                        } catch (exception: NotificationCapacityException) {
                            if (source.appIcon.isEmpty()) throw exception
                            signed(source.copy(appIcon = ""))
                        }
                    jws.also { attempt.retryRecord = RetryRecord(source.id, it) }
                }
            checkpoint() // Exact bytes must survive process death before any network side effect.
            try {
                send("/api/mirroring/records", JSONObject().put("jws", jws))
            } catch (exception: Exception) {
                if (exception is ReceiverOperationRejected && exception.definitive) {
                    discardRejectedAttempt(exception)
                }
                throw exception
            }
            attempt.references[source.id] = Reference(fingerprint, attempt.context.getLong("revision"), PairingProtocol.digest(jws))
            attempt.retryRecord = null
            checkpoint()
        }
        val jws =
            attempt.manifest ?: run {
                val references = JSONArray()
                records.forEach { source ->
                    val reference = attempt.references.getValue(source.id)
                    references.put(JSONObject().put("id", source.id).put("revision", reference.revision).put("hash", reference.hash))
                }
                val manifest =
                    JSONObject(attempt.context.toString()).put("type", "notification-snapshot")
                        .put("state", state).put("records", references)
                if (state == "synced") {
                    val details = JSONObject(attempt.context.toString()).put("type", "notification-details").put("omitted", omitted)
                    manifest.put(
                        "details",
                        encrypt(recipients) { browserId ->
                            // This build can mute an app for a browser, which asks with that key.
                            textKey?.let { details.put("textKey", it(browserId)).put("mutes", true) }
                            details.toString()
                        },
                    )
                }
                boundedSignature(manifest, signingKey).also { attempt.manifest = it }
            }
        // Commit may succeed without acknowledgement. Never persist the superseded reuse baseline.
        acknowledged = emptyMap()
        acknowledgedScope = null
        committed = null
        checkpoint()
        val accepted =
            try {
                send("/api/mirroring/snapshots", JSONObject().put("jws", jws)).also {
                    require(it.getString("jws") == jws && it.getLong("acceptedAt") > 0)
                }
            } catch (exception: Exception) {
                // The receiver may have committed and removed the formerly active revisions.
                // Keep this exact attempt retryable, but do not reuse the old baseline for a different observation.
                acknowledged = emptyMap()
                acknowledgedScope = null
                if (exception is ReceiverOperationRejected && exception.definitive) {
                    discardRejectedAttempt(exception)
                }
                throw exception
            }
        acknowledged = attempt.references.toMap()
        acknowledgedScope = scope
        committed =
            Committed(desired, attempt.context.getLong("revision"), accepted.getLong("acceptedAt"), now()).takeIf { state == "synced" }
        pending = null
        checkpoint()
        return accepted.getLong("acceptedAt")
    }

    /** Changes with anything a browser would show of [source], and with who may read it. */
    fun fingerprint(source: MirroringSource): String =
        PairingProtocol.digest(content(JSONObject(), source).toString() + source.browserId.orEmpty())

    /** What [browserId] decrypts: the record, or only that it is a pushed text meant for another browser. */
    private fun contentFor(
        browserId: String,
        context: JSONObject,
        source: MirroringSource,
    ): JSONObject =
        if (source.browserId == null || source.browserId == browserId) {
            content(context, source)
        } else {
            content(context, MirroringSource(source.id, "", "", "", 0, pushedText = true)).put("otherBrowser", true)
        }

    private fun content(
        context: JSONObject,
        source: MirroringSource,
    ): JSONObject {
        require(source.textCodepointCount() <= 16_000)
        return JSONObject(context.toString()).put("id", source.id).put("appName", source.appName).put("title", source.title)
            .put("expandedTitle", source.expandedTitle).put("summaryText", source.summaryText)
            .put("body", source.body).put("notificationTime", source.notificationTime).put("truncated", source.truncated)
            .put(
                "expandedText",
                source.expandedText,
            ).put("sender", source.sender).put("conversation", source.conversation)
            .put("lines", JSONArray(source.lines)).put("appId", source.appId)
            .put("groupId", source.groupId ?: JSONObject.NULL).put("groupSummary", source.groupSummary)
            .apply { if (source.appIcon.isNotEmpty()) put("appIcon", source.appIcon) }
            .apply { if (source.redacted) put("redacted", true) }
            .apply { if (source.pushedText) put("pushedText", true) }
            .put("dismissable", source.dismissable)
    }

    private fun encrypt(
        recipients: JSONArray,
        plaintext: (browserId: String) -> String,
    ): JSONArray {
        val envelopes = JSONArray()
        var bytes = 0
        for (index in 0 until recipients.length()) {
            val recipient = recipients.getJSONObject(index)
            val browserId = recipient.getString("browserId")
            val encrypted =
                JWEObject(
                    JWEHeader.Builder(JWEAlgorithm.ECDH_ES_A128KW, EncryptionMethod.A128GCM).keyID(browserId).build(),
                    Payload(plaintext(browserId)),
                ).apply {
                    encrypt(
                        ECDHEncrypter(PairingProtocol.publicKey(recipient.getJSONObject("publicKey")).toECPublicKey()),
                    )
                }.serialize()
            bytes += encrypted.length + browserId.length + 64
            // Reserve the outer context, signature, base64url expansion and transport JSON.
            if (bytes > 350_000) throw NotificationCapacityException()
            envelopes.put(JSONObject().put("browserId", browserId).put("jwe", encrypted))
        }
        require(envelopes.length() > 0)
        return envelopes
    }

    private fun boundedSignature(
        value: JSONObject,
        key: PrivateKey,
    ): String {
        val jws = PairingProtocol.sign(value, key)
        if (JSONObject().put("jws", jws).toString().toByteArray(Charsets.UTF_8).size > 524_288) throw NotificationCapacityException()
        return jws
    }
}

/** What publishing one snapshot needs from Android. One instance serves one publication. */
interface SnapshotPublicationPorts {
    /** The saved pairing identity, or null before pairing. */
    fun identity(): JSONObject?

    /** False once a phone security reset or a new enrollment moved past the identity read here. */
    fun identityCurrent(): Boolean

    fun signingKey(installation: String): PrivateKey

    /** The key [browserId] encrypts its texts to this phone with, as base64url. */
    fun textKey(
        installation: String,
        browserId: String,
    ): String

    fun resetFinished(): Boolean

    /** Mirroring is on, notification access is granted and the listener is connected. */
    fun capturing(): Boolean

    /** The checkpoint journal for synced content, or for a content-free cleanup. */
    fun checkpoint(synced: Boolean): NotificationPublicationStore

    /** Advances when mirroring stops, a cleanup is requested or the recipients change. */
    fun publicationGeneration(): Long

    /** Runs [block] under the publication lock, only while the publication generation is still [generation]. */
    fun <T> fenced(
        generation: Long,
        block: () -> T,
    ): T

    suspend fun call(
        origin: String,
        path: String,
        body: JSONObject? = null,
        isCurrent: () -> Boolean = { true },
    ): JSONObject
}

/**
 * Publishes one observation as the saved pairing identity allows: content only with no pairing awaiting
 * confirmation, a cleanup whenever the phone is enrolled. Each journal write and receiver call is fenced
 * against a stop, a reset, a recipient change and, for content, lost notification access.
 */
class SnapshotPublisher(private val ports: SnapshotPublicationPorts) {
    /** [session] is the receiver session the mirroring pass already read, or null to read it here. */
    suspend fun publish(
        records: List<MirroringSource>,
        state: String,
        omitted: Int,
        session: JSONObject?,
        isCurrent: () -> Boolean,
    ): Long {
        val identity = ports.identity() ?: return 0L
        val enrolled = EnrolledInstallation.of(identity)
        if (enrolled == null) {
            check(state != "synced")
            return 0L
        }
        check(ports.resetFinished() && enrolled.revoking == null && (state != "synced" || enrolled.publishesContent))
        val origin = enrolled.origin
        val live = (session ?: ports.call(origin, "/api/mirroring/session")).also(enrolled::matchSession)
        val installation = enrolled.installation
        val key = ports.signingKey(installation)
        val localGeneration = ports.publicationGeneration()
        val checkpoint = ports.checkpoint(synced = state == "synced")
        val journal =
            object : NotificationPublicationStore {
                override fun read(): JSONObject? =
                    ports.fenced(localGeneration) {
                        check(isCurrent())
                        checkpoint.read()
                    }

                override fun write(value: JSONObject) =
                    ports.fenced(localGeneration) {
                        check(isCurrent())
                        checkpoint.write(value)
                    }
            }
        val context =
            enrolled.command()
                .put("epoch", live.getJSONObject("phone").getLong("epoch"))
                .put("revision", live.getLong("notificationRevision") + 1)
        val recipients = enrolled.publicationRecipients(live, synced = state == "synced")
        val textKey = { browserId: String -> ports.textKey(installation, browserId) }
        return NotificationPublication(journal).publish(context, recipients, records, state, key, omitted, textKey) { path, body ->
            ports.call(origin, path, body) {
                isCurrent() && ports.identityCurrent() && ports.resetFinished() && (state != "synced" || ports.capturing())
            }
        }
    }
}
