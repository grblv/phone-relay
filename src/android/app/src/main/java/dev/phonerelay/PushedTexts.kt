package dev.phonerelay

import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

/**
 * Text the owner sends to the paired browser [browserId], or to all of them when it is null; [synced] while the
 * last sync the receiver accepted held it.
 */
data class PushedText(
    val id: String,
    val text: String,
    val pushedAt: Long,
    val synced: Boolean = false,
    val browserId: String? = null,
) {
    companion object {
        const val MAX_CHARACTERS = 16_000

        fun characters(text: String) = text.codePointCount(0, text.length)
    }
}

/** The pushed texts this phone holds for a day each. [store] keeps them encrypted. */
class PushedTexts(
    private val store: NotificationPublicationStore,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Newest first. */
    fun current(): List<PushedText> = synchronized(lock) { read().filter(::unexpired) }

    fun push(
        text: String,
        browserId: String? = null,
    ) = synchronized(lock) {
        require(text.isNotBlank() && PushedText.characters(text) <= PushedText.MAX_CHARACTERS)
        val id = ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        write((listOf(PushedText(id, text, now(), browserId = browserId)) + current()).take(MAX_TEXTS))
    }

    fun remove(id: String) = synchronized(lock) { write(current().filter { it.id != id }) }

    /** Deletes the texts for a browser that is no longer paired; they never go to another one. */
    fun keepFor(browserIds: Set<String>) =
        synchronized(lock) {
            val saved = read()
            val kept = saved.filter { it.browserId == null || it.browserId in browserIds }
            if (kept != saved) write(kept)
        }

    /** Records which texts the receiver now holds, and erases the expired ones. */
    fun synced(ids: Set<String>) =
        synchronized(lock) {
            val saved = read()
            val next = saved.filter(::unexpired).map { it.copy(synced = it.id in ids) }
            if (next != saved) write(next)
        }

    private fun unexpired(text: PushedText) = now() - text.pushedAt < LIFETIME_MILLIS

    private fun read(): List<PushedText> {
        val texts = store.read()?.getJSONArray("texts") ?: return emptyList()
        return (0 until texts.length()).map(texts::getJSONObject).map {
            PushedText(
                it.getString("id"),
                it.getString("text"),
                it.getLong("pushedAt"),
                it.getBoolean("synced"),
                it.optString("browserId").takeIf(String::isNotEmpty),
            )
        }
    }

    private fun write(texts: List<PushedText>) =
        store.write(
            JSONObject().put(
                "texts",
                JSONArray(
                    texts.map {
                        JSONObject().put("id", it.id).put("text", it.text).put("pushedAt", it.pushedAt).put("synced", it.synced)
                            .put("browserId", it.browserId)
                    },
                ),
            ),
        )

    private companion object {
        const val MAX_TEXTS = 20
        const val LIFETIME_MILLIS = 24 * 3_600_000L

        /** The screen and the sync each open the same file. */
        val lock = Any()
    }
}
