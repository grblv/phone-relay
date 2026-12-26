package dev.phonerelay

import org.json.JSONArray
import org.json.JSONObject

/**
 * This phone installation as its saved pairing identity describes it, once enrolled: the authority every signed
 * command names, and the judge of which browsers are paired. Only the pairing flow and the security reset read the
 * identity directly, because they also handle state from before enrollment finished.
 */
class EnrolledInstallation private constructor(private val state: JSONObject) {
    val origin: String = state.getString("origin")
    val owner: String = state.getString("owner")
    val installation: String = state.getString("installation")

    /** The browser whose revocation has begun; it is no longer paired. */
    val revoking: String? = state.optJSONObject("revocation")?.getString("browserId")

    /** Installations enrolled before locked signing keep an unlock-only key and record nothing. */
    val signsWhileLocked: Boolean = state.optBoolean(PairingProtocol.SIGNS_WHILE_LOCKED)

    /** No approval waits for the receiver to acknowledge it and no revocation has begun. */
    val publishesContent: Boolean = !state.has("pending") && !state.has("revocation")

    /** The browser approved last may still confirm. */
    val awaitsBrowser: Boolean = state.has(PairingProtocol.UNCONFIRMED_BROWSER)

    /** Browser ID to the key approved from this phone's camera scan; null before approvals were recorded. */
    private val approved: JSONObject? = PairingProtocol.approvedBrowsers(state)

    /** Whether this phone approved [browserId], with whatever key; [pairedBrowsers] also checks the key. */
    fun approves(browserId: String): Boolean = approved?.has(browserId) == true

    /** The name the owner confirmed on this phone. */
    fun browserName(browserId: String): String? =
        state.optJSONObject(PairingProtocol.BROWSER_NAMES)?.takeIf { it.has(browserId) }?.getString(browserId)

    /** protocol, origin, owner and installation: the start of every signed command. */
    fun command(): JSONObject =
        JSONObject().put("protocol", PairingProtocol.VERSION).put("origin", origin).put("owner", owner)
            .put("installation", installation)

    /** Throws unless [session] is this installation's receiver session. */
    fun matchSession(session: JSONObject) = PairingProtocol.matchSession(state, session)

    /** The browsers [session] lists with the key this phone approved, less the one being revoked. */
    fun pairedBrowsers(session: JSONObject): Set<String> {
        val approved = approved ?: return emptySet()
        return PairingProtocol.recipientIds(session).toSet() - unapproved(approved, session).toSet() - setOfNotNull(revoking)
    }

    /** The browsers [session] lists without the key this phone approved; none before approvals were recorded. */
    fun unapprovedBrowsers(session: JSONObject): List<String> = approved?.let { unapproved(it, session) }.orEmpty()

    /** Content (`synced`) only when every listed browser is approved with that key; a content-free cleanup to the whole list. */
    fun publicationRecipients(
        session: JSONObject,
        synced: Boolean,
    ): JSONArray {
        if (synced) {
            val approved = approved ?: error("Approved browsers are not recorded on this phone")
            if (unapproved(approved, session).isNotEmpty()) throw UnapprovedRecipientException()
        }
        return session.getJSONArray("recipients")
    }

    private fun unapproved(
        approved: JSONObject,
        session: JSONObject,
    ): List<String> =
        PairingProtocol.sessionRecipients(session).filterNot { entry ->
            val id = entry.getString("browserId")
            val pinned = approved.optJSONObject(id) ?: return@filterNot false
            runCatching {
                val key = PairingProtocol.publicKey(entry.getJSONObject("publicKey"))
                key.keyID == id && key == PairingProtocol.publicKey(pinned)
            }.getOrDefault(false)
        }.map { it.getString("browserId") }

    companion object {
        /** Null unless [state] is enrolled. A copy, so later edits to [state] change nothing here. */
        fun of(state: JSONObject?): EnrolledInstallation? =
            state?.takeIf { it.optBoolean("enrolled") }?.let { EnrolledInstallation(JSONObject(it.toString())) }
    }
}
