package dev.phonerelay

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import com.nimbusds.jose.EncryptionMethod
import com.nimbusds.jose.JWEAlgorithm
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.crypto.DirectDecrypter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** What carrying out browser requests needs from Android, for one collection and the installation it began with. */
interface BrowserRequestPorts {
    fun installation(): EnrolledInstallation

    fun pairedBrowsers(): Set<String>

    /** The key this phone gave [browserId] for its texts. */
    fun textKey(browserId: String): ByteArray

    fun sign(command: JSONObject): String

    /** Whether this phone already received the text, even if it was removed since. */
    fun knows(id: String): Boolean

    /** Saves the text, then notifies. */
    fun receive(text: ReceivedText)

    /** Each record of the snapshot this phone last synced. Null while nobody knows which one the receiver has. */
    fun synced(): Map<String, NotificationPublication.Reference>?

    /** Removes [record] from the phone, if it still says what [shown] does. False when that has to wait. */
    fun remove(
        record: String,
        shown: NotificationPublication.Reference,
    ): Boolean

    /** The package of the app that browsers know as [appId], if it is installed. */
    fun installed(appId: String): String?

    suspend fun call(
        path: String,
        body: JSONObject? = null,
    ): JSONObject

    /**
     * This collection is over, and a sync accepted before it began covers every dismissal and mute that asked for one. So
     * nothing is left to acknowledge, unless this collection failed or was cut off.
     */
    fun nothingToAcknowledge()
}

/**
 * The mutes this phone carried out, by ID, with when their browser sent them. The receiver can list one again, and that
 * must not undo what the owner chose since, also after a restart or while mirroring was off.
 */
internal fun carriedOutMutes(context: Context): SharedPreferences = context.getSharedPreferences("carried-out-mutes", Context.MODE_PRIVATE)

/**
 * Collects what paired browsers left at the receiver for this phone, and carries out each dismissal and mute once.
 *
 * What it removed or turned off is settled, and acknowledged to the receiver, only once that has accepted a sync that
 * began afterwards: until then browsers still list what is gone. [sync] asks for that sync. Each collection gets [newPorts].
 */
class BrowserRequests(
    private val carriedOutMutes: SharedPreferences,
    private val newPorts: () -> BrowserRequestPorts,
    private val turnOff: suspend (packageName: String) -> Unit,
    private val sync: () -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
) {
    /**
     * The receiver's list as this phone last read it. [awaitsSync]: something in it can't be settled before this phone's
     * next sync, so the same list has to be read again after it.
     */
    private class Collected(val version: String, val awaitsSync: Boolean = false)

    private val lock = Any()

    /** How many syncs this process has started, and the last of them that the receiver accepted. */
    private var started = 0L
    private val accepted = MutableStateFlow(0L)

    /**
     * The dismissals this process carried out, by ID, each with [started] at that time. If they were noted by record, one
     * that is never listed again would settle the next dismissal of that record.
     */
    private val dismissedAfter = mutableMapOf<String, Long>()

    /** The dismissals that couldn't be carried out at once, by ID, each with [started] when it asked for a sync. */
    private val waitingAfter = mutableMapOf<String, Long>()

    /** The mutes this process carried out or found carried out, by ID, each with [started] at that time. */
    private val mutedAfter = mutableMapOf<String, Long>()

    /** Held from the check whether a mute was carried out until that is saved: a collection cut off meanwhile still finishes it. */
    private val muting = Mutex()

    /** A sync is about to read what the phone shows. Syncs run one at a time. */
    fun syncStarted() {
        synchronized(lock) { started++ }
    }

    /** The receiver accepted the sync that started last. */
    fun syncAccepted() {
        accepted.value = synchronized(lock) { started }
    }

    /**
     * Collects once and, while [inUse] says the phone may wait for more, keeps a held request at the receiver, so that the
     * next text, dismissal or mute arrives at once. [collected] hears why each collection failed, or null; one that was cut
     * off isn't reported.
     *
     * Something on the list may have to wait for this phone's next sync, and a request held for long may have lost its
     * connection without the phone noticing. So a sync the receiver accepts ends the held request when either applies and
     * asks again. A phone that may not wait still collects once more when a sync accepted during the last collection may settle
     * something on the list.
     */
    suspend fun watch(
        inUse: () -> Boolean,
        pause: suspend (millis: Long) -> Unit,
        collected: (failure: Exception?) -> Unit,
    ) {
        var seen: Collected? = null
        var syncs = accepted.value

        fun awaitsSync() = seen?.awaitsSync == true
        do {
            val before = syncs
            syncs = accepted.value
            // A sync since the last collection began may settle what waits: without a version, the receiver lists it all at once.
            if (awaitsSync() && syncs > before) seen = null
            val asked = elapsed()
            val wait =
                try {
                    coroutineScope {
                        val request = async { collect(seen?.version, syncs) }
                        val replacement =
                            async { accepted.first { it > syncs && (awaitsSync() || elapsed() - asked >= REPLACE_AFTER_MILLIS) } }
                        select {
                            request.onAwait {
                                collected(null)
                                // An unchanged list still waits for what it waited for.
                                if (it.version != seen?.version) seen = it
                            }
                            replacement.onAwait {}
                        }
                        coroutineContext.cancelChildren()
                    }
                    // A receiver with no room to hold the request answers at once.
                    MIN_INTERVAL_MILLIS - (elapsed() - asked)
                } catch (exception: Exception) {
                    if (exception is CancellationException) throw exception
                    collected(exception)
                    seen = null
                    RETRY_MILLIS
                }
            if (wait > 0 && inUse()) pause(wait)
            // After a failure nobody knows what is on the list.
        } while (inUse() || seen?.awaitsSync != false && accepted.value > syncs)
    }

    /**
     * Passing the last [Collected.version] as [after] makes the receiver answer only once something changed. [syncs] is
     * [accepted] from before this collection. What only a later sync settled counts as not acknowledged yet, because this
     * collection may already have passed it by.
     */
    private suspend fun collect(
        after: String?,
        syncs: Long,
    ): Collected =
        withContext(Dispatchers.IO) {
            val ports = newPorts()
            try {
                Collector(ports).collect(after)
            } finally {
                val settledBefore =
                    synchronized(lock) { (dismissedAfter.values + waitingAfter.values + mutedAfter.values).all { syncs > it } }
                if (settledBefore) ports.nothingToAcknowledge()
            }
        }

    /** Whether the receiver has accepted a sync that began after the change noted for [key]; null when none is noted. */
    private fun Map<String, Long>.settled(key: String): Boolean? = synchronized(lock) { this[key]?.let { accepted.value > it } }

    /** Call this only after the change itself: a sync that began before it may still have read the phone as it was. */
    private fun MutableMap<String, Long>.note(key: String) = synchronized(lock) { this[key] = started }

    /** One pass over what waits at the receiver. */
    private inner class Collector(private val ports: BrowserRequestPorts) {
        suspend fun collect(after: String?): Collected {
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
                val id = entry.getString("id")
                if (dismiss(id, record, revision, hash)) saved.put(id) else awaitsSync = true
            }
            for (entry in left("mutes")) {
                val id = entry.getString("id")
                val content = open("mute", id, entry.getString("jwe"), entry.getString("browserId"), installation)
                val appId = content?.opt("appId") as? String ?: continue
                if (mute(id, appId, content.getLong("sentAt"))) saved.put(id) else awaitsSync = true
            }
            if (saved.length() > 0) {
                val command = installation.command().put("type", "collect-texts").put("ids", saved)
                ports.call("/api/mirroring/texts/collected", JSONObject().put("jws", ports.sign(command)))
            }
            return Collected(version, awaitsSync)
        }

        /**
         * Dismisses [record] if the snapshot last synced has it at [revision], with [hash] unless that is null, and it still
         * shows what that snapshot says. The receiver chooses revisions, so only the hash proves what the owner saw.
         * True once the dismissal is settled.
         */
        private fun dismiss(
            id: String,
            record: String,
            revision: Long,
            hash: String?,
        ): Boolean {
            val synced = ports.synced()
            if (synced != null) {
                val shown = synced[record]?.takeIf { it.revision == revision && (hash == null || it.hash == hash) }
                val settled = dismissedAfter.settled(id)
                // A sync since the dismissal still has the record when its app posted it again unchanged, or Android refused.
                if (shown == null || settled == true) {
                    synchronized(lock) {
                        waitingAfter.remove(id)
                        // If the record is still there and the acknowledgement gets lost, this keeps it from being removed again.
                        if (shown == null) dismissedAfter.remove(id)
                    }
                    return true
                }
                if (settled == false) return false
                if (ports.remove(record, shown)) {
                    dismissedAfter.note(id)
                    sync()
                    return false
                }
            }
            // Asks only once until a sync is accepted: the app collects again after each attempt to sync, also a failed one, and
            // that collection would ask again.
            if (waitingAfter.settled(id) != false) {
                waitingAfter.note(id)
                sync()
            }
            return false
        }

        /** Turns off the app that browsers know as [appId], if it is installed, once for each mute [id]. True once it is settled. */
        private suspend fun mute(
            id: String,
            appId: String,
            sentAt: Long,
        ): Boolean =
            muting.withLock {
                mutedAfter.settled(id)?.let { return it }
                // A restart loses whether a sync since the mute was accepted, so one already carried out waits for the next.
                val packageName = if (id in carriedOutMutes) null else ports.installed(appId)
                // The screen turning off can cancel this. Cut off halfway, it would turn the app off a second time later.
                withContext(NonCancellable) {
                    packageName?.let { turnOff(it) }
                    // Before the rest, so that the next collection tries a failed save again.
                    rememberMute(id, sentAt)
                    mutedAfter.note(id)
                    sync()
                }
                false
            }

        /** Also forgets the mutes so old that the phone refuses them anyway. */
        private fun rememberMute(
            id: String,
            sentAt: Long,
        ) {
            val expired = now() - ReceivedText.LIFETIME_MILLIS
            val old = carriedOutMutes.all.filterValues { it as Long <= expired }.keys
            check(carriedOutMutes.edit().apply { old.forEach(::remove) }.putLong(id, sentAt).commit())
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
}

private const val MIN_INTERVAL_MILLIS = 3_000L
private const val RETRY_MILLIS = 30_000L

/** Replacing a held request while a sync has the radio on costs little, and frequent syncs replace one at most once a minute. */
private const val REPLACE_AFTER_MILLIS = 60_000L
