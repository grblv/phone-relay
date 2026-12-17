package dev.phonerelay

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

interface NotificationPublicationStore {
    fun read(): JSONObject?

    fun write(value: JSONObject)
}

/** The owner's pushed texts, in the same encrypted format as the publication checkpoint. */
internal fun pushedTextFile(context: Context) = AtomicFile(File(context.noBackupFilesDir, "pushed-texts"))

/** The texts browsers sent to this phone, in the same format. */
internal fun receivedTextFile(context: Context) = AtomicFile(File(context.noBackupFilesDir, "received-texts"))

/** A bounded publication checkpoint, not a serialized snapshot or notification archive.
 * Bulk GCM runs in software; Keystore only wraps a fresh 32-byte per-write key.
 */
class NotificationCheckpointStore(
    context: Context,
    private val file: AtomicFile = AtomicFile(File(context.noBackupFilesDir, "notification-publication")),
    private val generation: Long = PhoneResetStore(context).generation,
    private val wrappingKey: (() -> SecretKey)? = null,
) : NotificationPublicationStore {
    private val reset = PhoneResetStore(context)

    private fun key(): SecretKey {
        wrappingKey?.let { return it() }
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "phone-relay-notification-checkpoint"
        if (!keys.containsAlias(alias)) {
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(
                    KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build(),
                )
            }.generateKey()
        }
        return keys.getKey(alias, null) as SecretKey
    }

    fun clear() =
        synchronized(lock) {
            file.delete()
            check(!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists())
        }

    override fun read(): JSONObject? =
        synchronized(PairingIdentityStore.fileLock) {
            if (!reset.allows(generation)) return@synchronized null
            synchronized(lock) {
                if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return@synchronized null
                val bytes =
                    file.openRead().use { input ->
                        val output = ByteArrayOutputStream()
                        val buffer = ByteArray(4096)
                        while (true) {
                            val count = input.read(buffer)
                            if (count == -1) break
                            require(output.size() + count <= MAX_BYTES + 89)
                            output.write(buffer, 0, count)
                        }
                        output.toByteArray()
                    }
                require(bytes.size in 91..MAX_BYTES + 89 && bytes[0] == 1.toByte())
                val unwrap = Cipher.getInstance("AES/GCM/NoPadding")
                unwrap.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
                val contentKey = unwrap.doFinal(bytes.copyOfRange(13, 61))
                val decrypt = Cipher.getInstance("AES/GCM/NoPadding")
                decrypt.init(Cipher.DECRYPT_MODE, SecretKeySpec(contentKey, "AES"), GCMParameterSpec(128, bytes.copyOfRange(61, 73)))
                JSONObject(String(decrypt.doFinal(bytes.copyOfRange(73, bytes.size)), Charsets.UTF_8))
            }
        }

    override fun write(value: JSONObject) =
        synchronized(PairingIdentityStore.fileLock) {
            // Share the reset lock through the write: a check alone races deletion/key regeneration.
            check(reset.allows(generation))
            synchronized(lock) {
                val plaintext = value.toString().toByteArray(Charsets.UTF_8)
                require(plaintext.size <= MAX_BYTES)
                val contentKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
                val wrap = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
                val wrapped = wrap.doFinal(contentKey.encoded)
                val encrypt = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, contentKey) }
                val ciphertext = encrypt.doFinal(plaintext)
                val bytes =
                    ByteBuffer.allocate(1 + 12 + 48 + 12 + ciphertext.size)
                        .put(1.toByte()).put(wrap.iv).put(wrapped).put(encrypt.iv).put(ciphertext).array()
                val output = file.startWrite()
                try {
                    output.write(bytes)
                    file.finishWrite(output)
                    check(file.readFully().contentEquals(bytes))
                } catch (exception: Exception) {
                    file.failWrite(output)
                    throw exception
                }
            }
        }

    companion object {
        // Fits twenty pushed texts of the longest length, with every character escaped.
        private const val MAX_BYTES = 2_097_152
        private val lock = Any()
    }
}
