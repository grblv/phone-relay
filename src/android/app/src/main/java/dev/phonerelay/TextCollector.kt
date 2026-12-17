package dev.phonerelay

import com.nimbusds.jose.EncryptionMethod
import com.nimbusds.jose.JWEAlgorithm
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.crypto.DirectDecrypter
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** What collecting texts needs from Android. */
interface TextCollectionPorts {
    fun identity(): JSONObject

    fun pairedBrowsers(): Set<String>

    /** The key this phone gave [browserId] for its texts. */
    fun textKey(browserId: String): ByteArray

    fun sign(command: JSONObject): String

    /** Whether this phone already received the text, even if it was removed since. */
    fun knows(id: String): Boolean

    /** Saves the text, then notifies. */
    fun receive(text: ReceivedText)

    suspend fun call(
        path: String,
        body: JSONObject? = null,
    ): JSONObject
}

/** Collects the texts that browsers left at the receiver for this phone. */
class TextCollector(
    private val ports: TextCollectionPorts,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /**
     * Returns the version to pass as [after] next time, which makes the receiver answer only once something changed;
     * null when a text waits for a browser this phone has not listed yet, so the next call reads the list again.
     */
    suspend fun collect(after: String? = null): String? {
        val waiting = ports.call("/api/mirroring/texts" + after?.let { "?after=$it" }.orEmpty())
        val version = waiting.getString("version")
        // Held as long as the receiver allows: what is still there, this phone refused before.
        if (version == after) return version
        val texts = waiting.getJSONArray("texts")
        val identity = ports.identity()
        val browsers = ports.pairedBrowsers()
        val saved = JSONArray()
        var unlisted = false
        for (entry in (0 until texts.length()).map(texts::getJSONObject)) {
            val id = entry.getString("id")
            val browserId = entry.getString("browserId")
            if (!Regex("[\\w-]{1,100}").matches(id)) continue
            // The receiver only takes texts from browsers it lists, so the phone's next sync lists this one too.
            if (browserId !in browsers) {
                unlisted = true
                continue
            }
            // A known text only lost its acknowledgement.
            if (!ports.knows(id)) ports.receive(read(id, browserId, identity) ?: continue)
            saved.put(id)
        }
        if (saved.length() > 0) {
            val command =
                JSONObject().put("protocol", PairingProtocol.VERSION).put("type", "collect-texts").put("ids", saved)
                    .put("origin", identity.getString("origin")).put("owner", identity.getString("owner"))
                    .put("installation", identity.getString("installation"))
            ports.call("/api/mirroring/texts/collected", JSONObject().put("jws", ports.sign(command)))
        }
        return version.takeUnless { unlisted }
    }

    /** The text, or null when it is gone, too old or not written by that browser for this phone. */
    private suspend fun read(
        id: String,
        browserId: String,
        identity: JSONObject,
    ): ReceivedText? {
        val jwe =
            try {
                ports.call("/api/mirroring/texts/$id").getString("jwe")
            } catch (rejected: ReceiverOperationRejected) {
                if (rejected.status == 404) return null
                throw rejected
            }
        val content =
            try {
                val encrypted = JWEObject.parse(jwe)
                val header = encrypted.header
                require(header.algorithm == JWEAlgorithm.DIR && header.encryptionMethod == EncryptionMethod.A256GCM)
                require(header.compressionAlgorithm == null)
                encrypted.decrypt(DirectDecrypter(ports.textKey(browserId)))
                JSONObject(encrypted.payload.toString())
            } catch (_: Exception) {
                return null
            }
        val expected =
            mapOf(
                "protocol" to PairingProtocol.VERSION,
                "type" to "text-to-phone",
                "origin" to identity.getString("origin"),
                "owner" to identity.getString("owner"),
                "installation" to identity.getString("installation"),
                "browserId" to browserId,
                "id" to id,
            )
        if (expected.any { (field, value) -> content.opt(field) != value }) return null
        val text = content.opt("text") as? String ?: return null
        val sentAt = (content.opt("sentAt") as? Number)?.toLong() ?: return null
        val sendable = text.isNotBlank() && PushedText.characters(text) <= PushedText.MAX_CHARACTERS
        return if (sendable && now() - sentAt < ReceivedText.LIFETIME_MILLIS) ReceivedText(id, text, browserId, sentAt) else null
    }
}

/**
 * Asks once for waiting texts and, while the owner is using the phone, keeps a request waiting at the receiver so the
 * next text arrives at once. A sleeping phone holds no request.
 */
internal suspend fun watchTexts(
    inUse: () -> Boolean,
    pause: suspend (Long) -> Unit,
    elapsed: () -> Long,
    collect: suspend (after: String?) -> String?,
) {
    var version: String? = null
    do {
        val started = elapsed()
        val wait =
            try {
                version = collect(version)
                // A receiver with no room to hold the request answers at once.
                MIN_INTERVAL_MILLIS - (elapsed() - started)
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                version = null
                RETRY_MILLIS
            }
        if (wait > 0 && inUse()) pause(wait)
    } while (inUse())
}

private const val MIN_INTERVAL_MILLIS = 3_000L
private const val RETRY_MILLIS = 30_000L
