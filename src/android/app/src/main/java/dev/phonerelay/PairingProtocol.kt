package dev.phonerelay

import com.nimbusds.jose.EncryptionMethod
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWEAlgorithm
import com.nimbusds.jose.JWEHeader
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.ECDHEncrypter
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.security.PrivateKey

/** The receiver lists a recipient this phone never approved, or with a key other than the approved one. */
class UnapprovedRecipientException : IllegalStateException("Receiver lists a browser this phone did not approve")

/** Wire validation and JOSE only; camera, unlocked consent, tokens and persistence live outside. */
object PairingProtocol {
    const val VERSION = "phone-relay-pairing/1"

    /** Identity-state field: browser ID to the public key approved from this phone's camera scan. */
    const val APPROVED_BROWSERS = "approvedBrowsers"

    /** Identity-state field: browser ID to the name the owner confirmed for it on this phone. */
    const val BROWSER_NAMES = "browserNames"

    /** Identity-state field: the browser the last approval is for, until the receiver says how that approval ended. */
    const val UNCONFIRMED_BROWSER = "unconfirmedBrowser"

    /** A browser name as this phone accepts it: trimmed, 1 to 40 characters, no control or format characters. */
    fun browserName(value: Any?): String? {
        if (value !is String) return null
        val name = value.trim()
        val plain =
            name.codePoints().noneMatch {
                Character.getType(it).let { type -> type == Character.CONTROL.toInt() || type == Character.FORMAT.toInt() }
            }
        return name.takeIf { plain && name.codePointCount(0, name.length) in 1..40 }
    }

    /** The scanned browser's own suggested name, when it is one this phone accepts. */
    fun suggestedName(code: JSONObject): String? = browserName(code.opt("description"))

    /** Renames a browser this phone approved; false, with nothing changed, for any other browser or name. */
    fun rename(
        state: JSONObject,
        browserId: String,
        name: String,
    ): Boolean {
        val confirmed = browserName(name) ?: return false
        if (approvedBrowsers(state)?.has(browserId) != true) return false
        state.put(BROWSER_NAMES, (state.optJSONObject(BROWSER_NAMES) ?: JSONObject()).put(browserId, confirmed))
        return true
    }

    /** Browser ID to when the receiver says it was paired and last seen; either is null when unknown. */
    fun recipientTimes(session: JSONObject): Map<String, Pair<Long?, Long?>> {
        val times = session.optJSONObject("recipientTimes") ?: return emptyMap()

        fun JSONObject.time(field: String) = if (opt(field) is Number) getLong(field) else null
        return times.keys().asSequence().mapNotNull { id ->
            times.optJSONObject(id)?.let { id to (it.time("pairedAt") to it.time("lastSeenAt")) }
        }.toMap()
    }

    /** Identity-state field: true when the installation's signing key works while the phone is locked. */
    const val SIGNS_WHILE_LOCKED = "signsWhileLocked"

    private val identity = Regex("[\\w-]{1,100}")
    private val ownerId = Regex("[\\w-]{1,128}")
    private val secret = Regex("[\\w-]{43}")
    private val hash = Regex("[a-f0-9]{64}")
    private val requestFields =
        listOf(
            "protocol", "origin", "owner", "installation", "requestId", "browserId",
            "publicKey", "commitment", "confirmationCommitment", "expiresAt",
        )

    fun origin(value: String): String {
        val url = URI(value)
        require(url.scheme == "https" && url.host?.endsWith(".ts.net") == true && url.host.length > 7)
        require(url.rawAuthority == url.host && url.rawPath.isNullOrEmpty() && url.rawQuery == null && url.rawFragment == null)
        return value
    }

    fun digest(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    fun publicKey(value: JSONObject): ECKey {
        require(value.keys().asSequence().toSet() == setOf("kty", "crv", "x", "y", "kid"))
        require(value.getString("kty") == "EC" && value.getString("crv") == "P-256")
        require(identity.matches(value.getString("kid")))
        require(secret.matches(value.getString("x")) && secret.matches(value.getString("y")))
        return ECKey.parse(value.toString()).also { it.toECPublicKey() }
    }

    /** Parses JSON from outside the app. Android's parser overflows the stack on deep nesting, which `catch (Exception)` misses. */
    fun json(text: String): JSONObject =
        try {
            JSONObject(text)
        } catch (_: StackOverflowError) {
            throw JSONException("Nested too deeply")
        }

    /**
     * [trustedOrigin] and [owner] are the saved identity's, which the code must name; null accepts the code's own
     * well-formed ones, for a phone that is not set up: the owner approves that address instead of typing it.
     */
    fun scan(
        text: String,
        trustedOrigin: String?,
        owner: String?,
        now: Long,
    ): JSONObject {
        require(text.length <= 8192)
        val code = json(text)
        require(code.getString("protocol") == VERSION && code.get("owner") is String)
        require(ownerId.matches(code.getString("owner")))
        val origin = origin(code.getString("origin"))
        val enrollment = code.getString("type") == "enroll-phone"
        require(enrollment || code.getString("type") == "pair-browser")
        if ((owner != null && code.getString("owner") != owner) || (trustedOrigin != null && origin != trustedOrigin)) {
            throw ScanRefusedException(ScanRefusal.OTHER_RECEIVER)
        }
        val remaining = code.getLong("expiresAt") - now
        if (remaining <= 0) throw ScanRefusedException(ScanRefusal.EXPIRED)
        require(remaining <= if (enrollment) 600_000 else 300_000)
        if (enrollment) {
            require(secret.matches(code.getString("token")))
        } else {
            listOf("installation", "requestId", "browserId").forEach { require(identity.matches(code.getString(it))) }
            require(publicKey(code.getJSONObject("publicKey")).keyID == code.getString("browserId"))
            require(secret.matches(code.getString("secret")))
            require(hash.matches(code.getString("confirmationCommitment")))
            require(digest(code.getString("secret")) == code.getString("commitment"))
        }
        return code
    }

    fun matchRequest(
        code: JSONObject,
        live: JSONObject,
        installation: String,
    ) {
        require(code.getString("installation") == installation && live.getString("status") == "pending")
        require(live.getLong("expiresAt") > live.getLong("serverNow"))
        requestFields.forEach { field ->
            if (field == "publicKey") {
                require(publicKey(code.getJSONObject(field)) == publicKey(live.getJSONObject(field)))
            } else {
                require(code.get(field) == live.get(field))
            }
        }
    }

    fun matchSession(
        state: JSONObject,
        session: JSONObject,
    ) {
        require(session.getString("protocol") == VERSION)
        require(session.getString("owner") == state.getString("owner") && session.getString("origin") == state.getString("origin"))
        val phone = session.getJSONObject("phone")
        require(phone.getString("installation") == state.getString("installation"))
        require(publicKey(phone.getJSONObject("publicKey")) == publicKey(state.getJSONObject("publicKey")))
    }

    internal fun sessionRecipients(session: JSONObject): List<JSONObject> {
        val values = session.getJSONArray("recipients")
        return (0 until values.length()).map { values.getJSONObject(it) }.also { entries ->
            val ids = entries.map { it.getString("browserId") }
            require(ids.all(identity::matches) && ids.distinct().size == ids.size)
        }
    }

    /** Sorted, validated IDs of the session's recipients. */
    fun recipientIds(session: JSONObject): List<String> = sessionRecipients(session).map { it.getString("browserId") }.sorted()

    /** Browser ID to approved public key, or null on an installation paired before keys were pinned. */
    fun approvedBrowsers(state: JSONObject): JSONObject? = state.optJSONObject(APPROVED_BROWSERS)

    /** Pins [publicKey], scanned from the browser's screen, first adopting [session]'s recipients on a legacy installation. */
    fun approve(
        state: JSONObject,
        session: JSONObject,
        browserId: String,
        publicKey: JSONObject,
        name: String? = null,
    ) {
        state.put(APPROVED_BROWSERS, (approvedBrowsers(state) ?: adoptRecipients(session)).put(browserId, publicKey))
        if (name != null) rename(state, browserId, name)
    }

    /**
     * Forgets the last approval. Its browser is unpinned unless it confirmed, so one that finishes pairing anyway counts
     * as unapproved.
     */
    fun dropApproval(state: JSONObject) {
        state.remove("pending")
        state.remove("lastRequest")
        (state.remove(UNCONFIRMED_BROWSER) as? String)?.let { unapprove(state, it) }
    }

    /** Forgets a browser's key and name. */
    fun unapprove(
        state: JSONObject,
        browserId: String,
    ) {
        approvedBrowsers(state)?.remove(browserId)
        state.optJSONObject(BROWSER_NAMES)?.remove(browserId)
    }

    /** Records [session]'s current recipients as approved (trust on first use) on a legacy installation. */
    fun adopt(
        state: JSONObject,
        session: JSONObject,
    ): JSONObject = state.put(APPROVED_BROWSERS, adoptRecipients(session))

    private fun adoptRecipients(session: JSONObject): JSONObject =
        JSONObject().apply {
            sessionRecipients(session).forEach { entry ->
                val id = entry.getString("browserId")
                val key = entry.getJSONObject("publicKey")
                require(publicKey(key).keyID == id)
                put(id, JSONObject(key.toString()))
            }
        }

    fun sign(
        command: JSONObject,
        key: PrivateKey,
    ): String =
        JWSObject(JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType(VERSION)).build(), Payload(command.toString()))
            .apply { sign(ECDSASigner(key, Curve.P_256)) }.serialize()

    fun enrollment(
        code: JSONObject,
        installation: String,
        key: JSONObject,
    ): JSONObject =
        JSONObject()
            .put("protocol", VERSION).put("type", "enroll-phone")
            .put("origin", code.getString("origin")).put("owner", code.getString("owner"))
            .put("installation", installation).put("publicKey", key).put("tokenHash", digest(code.getString("token")))

    fun approval(
        code: JSONObject,
        phoneKey: JSONObject,
        sequence: Long,
        epoch: Long,
        name: String? = null,
    ): JSONObject {
        require(sequence in 1..9_007_199_254_740_991L && epoch in 1..9_007_199_254_740_991L)
        val proof = JSONObject()
        listOf("protocol", "origin", "owner", "installation", "requestId", "browserId", "secret").forEach { proof.put(it, code.get(it)) }
        proof.put("phoneKey", phoneKey)
        // Only the browser can read its name: the proof is encrypted to its key.
        if (name != null) proof.put("name", name)
        // Nimbus's compact, single-recipient path is interoperable. Package its five
        // standard segments as General JWE, not the archived broken JSON encrypter.
        val encrypted =
            JWEObject(
                JWEHeader.Builder(JWEAlgorithm.ECDH_ES_A128KW, EncryptionMethod.A128GCM).keyID(code.getString("browserId")).build(),
                Payload(proof.toString()),
            ).apply { encrypt(ECDHEncrypter(publicKey(code.getJSONObject("publicKey")).toECPublicKey())) }
        val parts = encrypted.serialize().split('.')
        val jwe =
            JSONObject().put("protected", parts[0])
                .put("recipients", JSONArray().put(JSONObject().put("encrypted_key", parts[1])))
                .put("iv", parts[2]).put("ciphertext", parts[3]).put("tag", parts[4])
        return JSONObject().also { command ->
            requestFields.forEach { command.put(it, code.get(it)) }
            command.put("type", "approve-browser").put("sequence", sequence).put("epoch", epoch).put("proof", jwe.toString())
        }
    }
}
