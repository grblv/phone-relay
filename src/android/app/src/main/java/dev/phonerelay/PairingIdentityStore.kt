package dev.phonerelay

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import org.json.JSONObject
import java.io.File
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** No-backup encrypted state includes exact in-flight bytes, never credentials. */
class PairingIdentityStore(
    context: Context,
    private val file: AtomicFile = AtomicFile(File(context.noBackupFilesDir, "pairing-state")),
    resetKeyDeletion: (() -> Unit)? = null,
    private val storageKey: (() -> SecretKey)? = null,
) {
    private val keys by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }
    private val encryptionAlias = "phone-relay-pairing-storage"
    private val reset = if (resetKeyDeletion == null) PhoneResetStore(context) else PhoneResetStore(context, resetKeyDeletion)
    internal val generation = reset.generation

    internal fun current(): Boolean = reset.allows(generation)

    private fun encryptionKey(create: Boolean = true): SecretKey {
        storageKey?.let { return it() }
        if (!keys.containsAlias(encryptionAlias)) {
            if (!create) throw KeyPermanentlyInvalidatedException()
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(
                    KeyGenParameterSpec.Builder(encryptionAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build(),
                )
            }.generateKey()
        }
        return keys.getKey(encryptionAlias, null) as SecretKey
    }

    /** Whether any pairing state is saved, enrolled or not. Reads no encrypted state. */
    val saved: Boolean get() = file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()

    fun read(): JSONObject? =
        synchronized(fileLock) {
            if (!current()) return@synchronized null
            if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) {
                if (reset.hasAuthority) {
                    reset.begin(forgetConnection = false) { throw IllegalStateException("Pairing state lost") }
                    reset.finishLocal()
                }
                return@synchronized null
            }
            try {
                val bytes = file.readFully()
                require(bytes.size in 29..65536)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, encryptionKey(create = false), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
                JSONObject(String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8))
            } catch (_: KeyPermanentlyInvalidatedException) {
                reset.begin(forgetConnection = false) { throw IllegalStateException("Pairing key lost") }
                reset.finishLocal()
                null
            }
        }

    fun save(state: JSONObject) =
        synchronized(fileLock) {
            check(current())
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, encryptionKey())
            val bytes = cipher.iv + cipher.doFinal(state.toString().toByteArray(Charsets.UTF_8))
            val output = file.startWrite()
            try {
                output.write(bytes)
                file.finishWrite(output)
                // AtomicFile logs some rename failures rather than throwing. Never acknowledge an unsaved intent.
                check(file.readFully().contentEquals(bytes))
            } catch (error: Exception) {
                file.failWrite(output)
                throw error
            }
        }

    fun createSigningKey(installation: String): JSONObject =
        synchronized(fileLock) {
            check(current())
            val alias = "phone-relay-pairing-$installation"
            require(!keys.containsAlias(alias))
            val spec =
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1")).setDigests(KeyProperties.DIGEST_SHA256)
            // Usable while locked once the phone has been unlocked since boot, so mirroring can publish while
            // locked; human approvals keep their own unlocked-screen checks. See ADR 0004.
            val pair =
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                    initialize(spec.build())
                }.generateKeyPair()
            JSONObject(ECKey.Builder(Curve.P_256, pair.public as ECPublicKey).keyID(installation).build().toJSONString())
        }

    fun signingKey(installation: String): PrivateKey =
        synchronized(fileLock) {
            check(current())
            val key = keys.getKey("phone-relay-pairing-$installation", null)
            if (key !is PrivateKey) {
                reset.begin(forgetConnection = false) { throw IllegalStateException("Pairing key lost") }
                reset.finishLocal()
                throw KeyPermanentlyInvalidatedException()
            }
            key
        }

    fun prepareReset(state: JSONObject) =
        reset.offer(generation, state) { PairingProtocol.sign(it, signingKey(state.getString("installation"))) }

    companion object {
        // AtomicFile.openRead can recover/delete an in-progress write. All instances share this lock,
        // including background mirroring readers that do not acquire the coroutine operation mutex.
        internal val fileLock = Any()
    }
}
