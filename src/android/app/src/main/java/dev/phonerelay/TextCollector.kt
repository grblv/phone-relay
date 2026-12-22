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
     * Dismisses [record] if the snapshot this phone last synced has it at [revision]. True once that snapshot
     * doesn't, which is when the dismissal is done and every browser stops listing the record.
     */
    fun dismiss(
        record: String,
        revision: Long,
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

/** Collects the texts and dismissals that browsers left at the receiver for this phone. */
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
        val texts = waiting.getJSONArray("texts")
        val installation = ports.installation()
        val browsers = ports.pairedBrowsers()
        val saved = JSONArray()
        var awaitsSync = false
        for (entry in (0 until texts.length()).map(texts::getJSONObject)) {
            val id = entry.getString("id")
            val browserId = entry.getString("browserId")
            if (!Regex("[\\w-]{1,100}").matches(id)) continue
            // The receiver only takes texts from browsers it lists, so the phone's next sync lists this one too.
            if (browserId !in browsers) {
                awaitsSync = true
                continue
            }
            // A known text only lost its acknowledgement.
            if (!ports.knows(id)) ports.receive(read(id, browserId, installation) ?: continue)
            saved.put(id)
        }
        val dismissals = waiting.optJSONArray("dismissals") ?: JSONArray()
        for (entry in (0 until dismissals.length()).map(dismissals::getJSONObject)) {
            val id = entry.getString("id")
            val browserId = entry.getString("browserId")
            if (!Regex("[\\w-]{1,100}").matches(id)) continue
            if (browserId !in browsers) {
                awaitsSync = true
                continue
            }
            val (record, revision) = dismissal(entry, browserId, installation) ?: continue
            if (ports.dismiss(record, revision)) saved.put(id) else awaitsSync = true
        }
        if (saved.length() > 0) {
            val command = installation.command().put("type", "collect-texts").put("ids", saved)
            ports.call("/api/mirroring/texts/collected", JSONObject().put("jws", ports.sign(command)))
        }
        return Collected(version, awaitsSync)
    }

    /** The record and revision to dismiss, or null when that browser didn't seal it for them, this phone, now. */
    private fun dismissal(
        entry: JSONObject,
        browserId: String,
        installation: EnrolledInstallation,
    ): Pair<String, Long>? {
        val content = open(entry.getString("jwe"), browserId) ?: return null
        val record = entry.getString("record")
        val revision = (entry.opt("revision") as? Number)?.toLong() ?: return null
        val expected =
            installation.command().put("type", "dismissal").put("browserId", browserId).put("id", entry.getString("id"))
                .put("record", record)
        if (expected.keys().asSequence().any { content.opt(it) != expected.get(it) }) return null
        if ((content.opt("revision") as? Number)?.toLong() != revision) return null
        val sentAt = (content.opt("sentAt") as? Number)?.toLong() ?: return null
        return (record to revision).takeIf { now() - sentAt < ReceivedText.LIFETIME_MILLIS }
    }

    /** What [browserId] sealed with the key this phone gave it, or null. */
    private fun open(
        jwe: String,
        browserId: String,
    ): JSONObject? =
        try {
            val encrypted = JWEObject.parse(jwe)
            val header = encrypted.header
            require(header.algorithm == JWEAlgorithm.DIR && header.encryptionMethod == EncryptionMethod.A256GCM)
            require(header.compressionAlgorithm == null)
            encrypted.decrypt(DirectDecrypter(ports.textKey(browserId)))
            JSONObject(encrypted.payload.toString())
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
        val content = open(jwe, browserId) ?: return null
        val expected = installation.command().put("type", "text-to-phone").put("browserId", browserId).put("id", id)
        if (expected.keys().asSequence().any { content.opt(it) != expected.get(it) }) return null
        val text = content.opt("text") as? String ?: return null
        val sentAt = (content.opt("sentAt") as? Number)?.toLong() ?: return null
        val sendable = text.isNotBlank() && PushedText.characters(text) <= PushedText.MAX_CHARACTERS
        return if (sendable && now() - sentAt < ReceivedText.LIFETIME_MILLIS) ReceivedText(id, text, browserId, sentAt) else null
    }
}

/**
 * Asks once for what browsers left and, while [inUse] says the phone may wait for more, keeps a request at the receiver
 * so the next text or dismissal arrives at once.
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
