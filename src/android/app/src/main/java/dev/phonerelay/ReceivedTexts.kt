package dev.phonerelay

import org.json.JSONArray
import org.json.JSONObject

/** Text the paired browser [browserId] sent to this phone. */
data class ReceivedText(val id: String, val text: String, val browserId: String, val sentAt: Long) {
    companion object {
        const val LIFETIME_MILLIS = 24 * 3_600_000L
    }
}

/**
 * The texts browsers sent to this phone, for a day each. A removed text leaves its ID behind until then, so the
 * receiver offering it again can't bring it back. [store] keeps them encrypted.
 */
class ReceivedTexts(
    private val store: NotificationPublicationStore,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private data class Entry(val id: String, val text: String?, val browserId: String, val sentAt: Long)

    /** Newest first. */
    fun current(): List<ReceivedText> =
        synchronized(lock) { read().mapNotNull { entry -> entry.text?.let { ReceivedText(entry.id, it, entry.browserId, entry.sentAt) } } }

    fun knows(id: String) = synchronized(lock) { read().any { it.id == id } }

    fun add(text: ReceivedText) =
        synchronized(lock) {
            val entries = (read() + Entry(text.id, text.text, text.browserId, text.sentAt)).sortedByDescending { it.sentAt }
            val kept = entries.filter { it.text != null }.take(MAX_TEXTS).toSet()
            write(entries.map { if (it in kept) it else it.copy(text = null) })
        }

    fun remove(id: String) = synchronized(lock) { write(read().map { if (it.id == id) it.copy(text = null) else it }) }

    /** Deletes the texts from browsers that are no longer paired, and those older than a day. */
    fun keepFor(browserIds: Set<String>) =
        synchronized(lock) {
            val kept = read().filter { it.browserId in browserIds }
            if (kept != saved()) write(kept)
        }

    private fun read(): List<Entry> = saved().filter { now() - it.sentAt < ReceivedText.LIFETIME_MILLIS }

    private fun saved(): List<Entry> {
        val texts = store.read()?.getJSONArray("texts") ?: return emptyList()
        return (0 until texts.length()).map(texts::getJSONObject).map {
            Entry(it.getString("id"), if (it.has("text")) it.getString("text") else null, it.getString("browserId"), it.getLong("sentAt"))
        }
    }

    private fun write(entries: List<Entry>) =
        store.write(
            JSONObject().put(
                "texts",
                JSONArray(
                    entries.map {
                        JSONObject().put("id", it.id).put("text", it.text).put("browserId", it.browserId).put("sentAt", it.sentAt)
                    },
                ),
            ),
        )

    private companion object {
        const val MAX_TEXTS = 20

        /** The screen and the collector each open the same file. */
        val lock = Any()
    }
}
