package dev.phonerelay

import android.content.Context
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.Security
import java.security.cert.Certificate
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.spec.SecretKeySpec

/** The receiver host the Robolectric doubles below accept. */
internal const val RECEIVER_HOST = "skylab.example.ts.net"

private class ReceiverConnection(
    url: URL,
    private val answer: (String, String) -> JSONObject,
) : HttpURLConnection(url) {
    private val sent = ByteArrayOutputStream()
    private val response by lazy { answer(url.path, String(sent.toByteArray(), Charsets.UTF_8)).toString().toByteArray() }

    override fun connect() {}

    override fun disconnect() {}

    override fun usingProxy() = false

    override fun getOutputStream(): OutputStream = sent

    override fun getResponseCode(): Int = response.let { 200 }

    override fun getInputStream(): InputStream = ByteArrayInputStream(response)
}

/**
 * Routes the real receiver client's HTTPS connections for [RECEIVER_HOST] to [current], which answers a path and
 * request body. The URL handler factory is set once per JVM; Gradle forks a JVM for each test class.
 */
internal object ReceiverConnections {
    @Volatile var current: ((path: String, body: String) -> JSONObject)? = null

    init {
        URL.setURLStreamHandlerFactory { protocol ->
            if (protocol != "https") {
                null
            } else {
                object : URLStreamHandler() {
                    override fun openConnection(url: URL): URLConnection {
                        require(url.host == RECEIVER_HOST)
                        return ReceiverConnection(url, checkNotNull(current))
                    }
                }
            }
        }
    }
}

/**
 * Software entries under the "AndroidKeyStore" name, so the real encrypted store and signing key lookup run on
 * the JVM. It does not emulate the Keystore's unlock rules, which only a device or emulator can show.
 */
internal object SoftwareKeyStore {
    val entries = ConcurrentHashMap<String, Key>()

    fun install() {
        entries.clear()
        Security.removeProvider("AndroidKeyStore")
        Security.addProvider(SoftwareKeyStoreProvider())
    }

    private class SoftwareKeyStoreProvider : Provider("AndroidKeyStore", 1.0, "Software keys for JVM tests") {
        init {
            putService(
                object : Provider.Service(this, "KeyStore", "AndroidKeyStore", Spi::class.java.name, null, null) {
                    override fun newInstance(constructorParameter: Any?): Any = Spi()
                },
            )
        }
    }

    private class Spi : KeyStoreSpi() {
        override fun engineGetKey(
            alias: String,
            password: CharArray?,
        ): Key? = entries[alias]

        override fun engineGetCertificateChain(alias: String): Array<Certificate>? = null

        override fun engineGetCertificate(alias: String): Certificate? = null

        override fun engineGetCreationDate(alias: String): Date? = null

        override fun engineSetKeyEntry(
            alias: String,
            key: Key,
            password: CharArray?,
            chain: Array<out Certificate>?,
        ) {
            entries[alias] = key
        }

        override fun engineSetKeyEntry(
            alias: String,
            key: ByteArray,
            chain: Array<out Certificate>?,
        ): Unit = throw UnsupportedOperationException()

        override fun engineSetCertificateEntry(
            alias: String,
            cert: Certificate,
        ): Unit = throw UnsupportedOperationException()

        override fun engineDeleteEntry(alias: String) {
            entries.remove(alias)
        }

        override fun engineAliases(): Enumeration<String> = Collections.enumeration(entries.keys.toList())

        override fun engineContainsAlias(alias: String) = entries.containsKey(alias)

        override fun engineSize() = entries.size

        override fun engineIsKeyEntry(alias: String) = entries.containsKey(alias)

        override fun engineIsCertificateEntry(alias: String) = false

        override fun engineGetCertificateAlias(cert: Certificate): String? = null

        override fun engineStore(
            stream: OutputStream?,
            password: CharArray?,
        ) {}

        override fun engineLoad(
            stream: InputStream?,
            password: CharArray?,
        ) {}
    }
}

/**
 * Saves an enrolled phone that approved and named the browsers [approved], while the receiver lists [listed], each
 * with the key the phone approved; [rekeyed] browsers are listed with another key.
 */
internal fun pairBrowsers(
    context: Context,
    approved: Map<String, String?>,
    listed: Set<String> = approved.keys,
    revoking: String? = null,
    rekeyed: Set<String> = emptySet(),
) {
    fun key(id: String) = ECKeyGenerator(Curve.P_256).keyID(id).generate()

    fun public(key: ECKey) = JSONObject(key.toPublicJWK().toJSONString())
    val signing = key("phone")
    SoftwareKeyStore.entries["phone-relay-pairing-storage"] = SecretKeySpec(ByteArray(32) { 3 }, "AES")
    SoftwareKeyStore.entries["phone-relay-pairing-phone"] = signing.toECPrivateKey()
    val phone = public(signing)
    val keys = approved.keys.associateWith(::key)
    val state =
        JSONObject().put("owner", "owner").put("origin", "https://$RECEIVER_HOST").put("installation", "phone")
            .put("publicKey", phone).put("enrolled", true)
            .put(PairingProtocol.APPROVED_BROWSERS, JSONObject(keys.mapValues { public(it.value) }))
            .put(PairingProtocol.BROWSER_NAMES, JSONObject(approved.filterValues { it != null }))
    if (revoking != null) state.put("revocation", JSONObject().put("browserId", revoking))
    PairingIdentityStore(context).save(state)
    ReceiverConnections.current = { path, _ ->
        if (path != "/api/mirroring/session") throw IOException("Synthetic offline receiver")
        JSONObject().put("protocol", PairingProtocol.VERSION).put("owner", "owner").put("origin", "https://$RECEIVER_HOST")
            .put("phone", JSONObject().put("installation", "phone").put("publicKey", phone).put("sequence", 2).put("epoch", 2))
            .put(
                "recipients",
                JSONArray(
                    listed.map {
                        val key = keys[it]?.takeIf { _ -> it !in rekeyed } ?: key(it)
                        JSONObject().put("browserId", it).put("publicKey", public(key))
                    },
                ),
            )
    }
}

/** A phone that holds an identity, as it does from the moment it sends its enrollment. */
internal fun saveIdentity(
    context: Context,
    enrolled: Boolean,
) {
    SoftwareKeyStore.install()
    SoftwareKeyStore.entries["phone-relay-pairing-storage"] = SecretKeySpec(ByteArray(32) { 3 }, "AES")
    val phone = ECKeyGenerator(Curve.P_256).keyID("phone").generate()
    SoftwareKeyStore.entries["phone-relay-pairing-phone"] = phone.toECPrivateKey()
    PairingIdentityStore(context).save(
        JSONObject().put("installation", "phone").put("owner", "owner").put("origin", "https://skylab.example.ts.net")
            .put("publicKey", JSONObject(phone.toPublicJWK().toJSONString())).put("enrolled", enrolled).put("enrollmentHash", "hash"),
    )
}
