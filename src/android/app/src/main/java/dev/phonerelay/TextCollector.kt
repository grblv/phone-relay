package dev.phonerelay

import com.nimbusds.jose.EncryptionMethod
import com.nimbusds.jose.JWEAlgorithm
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.crypto.DirectDecrypter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import org.json.JSONArray
import org.json.JSONObject

/** What collecting texts needs from Android. */
interface TextCollectionPorts {
    fun installation(): EnrolledInstallation

    fun pairedBrowsers(): Set<String>

    /** The key this phone gave [browserId] for its texts. */
    fun textKey(browserId: String): ByteArray

    fun sign(command: JSONObject): String

    /** Whether this phone already received the text, even if it was removed since. */
    fun knows(id: String): Boolean

    /** Saves the text, then notifies. */
    fun receive(text: ReceivedText)

    /**
     * Dismisses [record] if the snapshot this phone last synced has it at [revision] with this [hash], the signed
     * record's; null from a dashboard that sends none. True once that snapshot doesn't, which is when the dismissal is
     * done and every browser stops listing the record.
     */
    fun dismiss(
        record: String,
        revision: Long,
        hash: String?,
    ): Boolean

    /**
     * Turns off the app that browsers know as [appId], once for each mute [id], which its browser sent at [sentAt]. True
     * once a sync made since has been accepted.
     */
    suspend fun mute(
        id: String,
        appId: String,
        sentAt: Long,
    ): Boolean

    suspend fun call(
        path: String,
        body: JSONObject? = null,
    ): JSONObject
}

/**
 * The receiver's list as this phone last read it. [awaitsSync]: something in it can't be settled before this phone's next
 * sync, so the same list has to be read again after it.
 */
data class Collected(val version: String, val awaitsSync: Boolean = false)

/** Collects the texts, dismissals and mutes that browsers left at the receiver for this phone. */
class TextCollector(
    private val ports: TextCollectionPorts,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Passing the last [Collected.version] as [after] makes the receiver answer only once something changed. */
    suspend fun collect(after: String? = null): Collected {
        val waiting = ports.call("/api/mirroring/texts" + after?.let { "?after=$it" }.orEmpty())
        val version = waiting.getString("version")
        // Held as long as the receiver allows: what is still there, this phone refused before.
        if (version == after) return Collected(version)
        val installation = ports.installation()
        val browsers = ports.pairedBrowsers()
        val saved = JSONArray()
        var awaitsSync = false

        /** What paired browsers left of this [kind]. Notes when an unlisted browser's has to wait for a sync. */
        fun left(kind: String): List<JSONObject> {
            val entries = waiting.optJSONArray(kind) ?: JSONArray()
            return (0 until entries.length()).map(entries::getJSONObject)
                .filter { Regex("[\\w-]{1,100}").matches(it.getString("id")) }
                .filter { entry ->
                    // The receiver only takes these from browsers it lists, so the phone's next sync lists this one too.
                    (entry.getString("browserId") in browsers).also { if (!it) awaitsSync = true }
                }
        }
        for (entry in left("texts")) {
            val id = entry.getString("id")
            // A known text only lost its acknowledgement.
            if (!ports.knows(id)) ports.receive(read(id, entry.getString("browserId"), installation) ?: continue)
            saved.put(id)
        }
        for (entry in left("dismissals")) {
            val (record, revision, hash) = dismissal(entry, installation) ?: continue
            if (ports.dismiss(record, revision, hash)) saved.put(entry.getString("id")) else awaitsSync = true
        }
        for (entry in left("mutes")) {
            val id = entry.getString("id")
            val content = open("mute", id, entry.getString("jwe"), entry.getString("browserId"), installation)
            val appId = content?.opt("appId") as? String ?: continue
            if (ports.mute(id, appId, content.getLong("sentAt"))) saved.put(id) else awaitsSync = true
        }
        if (saved.length() > 0) {
            val command = installation.command().put("type", "collect-texts").put("ids", saved)
            ports.call("/api/mirroring/texts/collected", JSONObject().put("jws", ports.sign(command)))
        }
        return Collected(version, awaitsSync)
    }

    /** The record, revision and hash to dismiss, or null when that browser didn't seal it for them, this phone, now. */
    private fun dismissal(
        entry: JSONObject,
        installation: EnrolledInstallation,
    ): Triple<String, Long, String?>? {
        val content =
            open("dismissal", entry.getString("id"), entry.getString("jwe"), entry.getString("browserId"), installation) ?: return null
        val record = entry.getString("record")
        val revision = (entry.opt("revision") as? Number)?.toLong() ?: return null
        // shortcut: a dashboard from before the hash sends none; require it once no browser can still have that one open.
        val hash = content.opt("hash")
        if (hash != null && hash !is String) return null
        return Triple(record, revision, hash as String?).takeIf {
            content.opt("record") == record && (content.opt("revision") as? Number)?.toLong() == revision
        }
    }

    /**
     * What [browserId] sealed for this phone within 24 hours of now, before or after, with the key this phone gave it and
     * under this [type] and [id], or null.
     */
    private fun open(
        type: String,
        id: String,
        jwe: String,
        browserId: String,
        installation: EnrolledInstallation,
    ): JSONObject? {
        val content = decrypt(jwe, browserId) ?: return null
        val expected = installation.command().put("type", type).put("browserId", browserId).put("id", id)
        if (expected.keys().asSequence().any { content.opt(it) != expected.get(it) }) return null
        val sentAt = (content.opt("sentAt") as? Number)?.toLong() ?: return null
        val now = now()
        return content.takeIf { sentAt > now - ReceivedText.LIFETIME_MILLIS && sentAt <= now + ReceivedText.LIFETIME_MILLIS }
    }

    private fun decrypt(
        jwe: String,
        browserId: String,
    ): JSONObject? =
        try {
            val encrypted = JWEObject.parse(jwe)
            val header = encrypted.header
            require(header.algorithm == JWEAlgorithm.DIR && header.encryptionMethod == EncryptionMethod.A256GCM)
            require(header.compressionAlgorithm == null)
            encrypted.decrypt(DirectDecrypter(ports.textKey(browserId)))
            PairingProtocol.json(encrypted.payload.toString())
        } catch (_: Exception) {
            null
        }

    /** The text, or null when it is gone, too old or not written by that browser for this phone. */
    private suspend fun read(
        id: String,
        browserId: String,
        installation: EnrolledInstallation,
    ): ReceivedText? {
        val jwe =
            try {
                ports.call("/api/mirroring/texts/$id").getString("jwe")
            } catch (rejected: ReceiverOperationRejected) {
                if (rejected.status == 404) return null
                throw rejected
            }
        val content = open("text-to-phone", id, jwe, browserId, installation) ?: return null
        val text = content.opt("text") as? String ?: return null
        val sendable = text.isNotBlank() && PushedText.characters(text) <= PushedText.MAX_CHARACTERS
        return if (sendable) ReceivedText(id, text, browserId, content.getLong("sentAt")) else null
    }
}

/**
 * Asks once for what browsers left and, while [inUse] says the phone may wait for more, keeps a request at the receiver
 * so the next text, dismissal or mute arrives at once.
 *
 * Something on the list may have to wait for this phone's next sync, and a request held for long may have lost its
 * connection without the phone noticing. So a sync, which [synced] reports, ends the request when either applies and
 * asks again.
 */
internal suspend fun watchTexts(
    inUse: () -> Boolean,
    pause: suspend (Long) -> Unit,
    synced: ReceiveChannel<Unit>,
    elapsed: () -> Long,
    collect: suspend (after: String?) -> Collected,
) {
    var seen: Collected? = null
    var syncedMeanwhile = false

    fun awaitsSync() = seen?.awaitsSync == true
    do {
        // That sync may have finished while the last answer was handled, or since.
        if (awaitsSync() && (syncedMeanwhile || synced.tryReceive().isSuccess)) seen = null
        syncedMeanwhile = false
        val started = elapsed()
        val wait =
            try {
                coroutineScope {
                    val request = async { collect(seen?.version) }
                    val replacement =
                        async {
                            do {
                                synced.receive()
                                syncedMeanwhile = true
                            } while (!awaitsSync() && elapsed() - started < REPLACE_AFTER_MILLIS)
                        }
                    select {
                        // An unchanged list still waits for what it waited for.
                        request.onAwait { if (it.version != seen?.version) seen = it }
                        // Without a version, the receiver answers with the whole list at once.
                        replacement.onAwait { if (awaitsSync()) seen = null }
                    }
                    coroutineContext.cancelChildren()
                }
                // A receiver with no room to hold the request answers at once.
                MIN_INTERVAL_MILLIS - (elapsed() - started)
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                seen = null
                RETRY_MILLIS
            }
        if (wait > 0 && inUse()) pause(wait)
    } while (inUse())
}

private const val MIN_INTERVAL_MILLIS = 3_000L
private const val RETRY_MILLIS = 30_000L

/** Replacing a request while a sync has the radio on costs little, and frequent syncs replace one at most once a minute. */
private const val REPLACE_AFTER_MILLIS = 60_000L
