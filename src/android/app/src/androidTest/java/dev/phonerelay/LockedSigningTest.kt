package dev.phonerelay

import android.app.KeyguardManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * Disposable-emulator check that new keys sign while the phone is locked, run in phases around an adb screen lock:
 * `prepare` while unlocked, `sign` while locked, `cleanup` afterwards. A new installation key
 * signs while locked; a key made the way older installations were cannot.
 */
class LockedSigningTest {
    private val installation = "locked-signing-check"
    private val olderAlias = "locked-signing-check-older"

    @Test
    fun aNewInstallationKeySignsWhileLockedAndAnOlderStyleKeyDoesNot() {
        val phase = InstrumentationRegistry.getArguments().getString("disposableLockedSigningPhase")
        assumeTrue(phase in setOf("prepare", "sign", "cleanup"))
        check(Build.HARDWARE == "ranchu") { "Run only on a disposable emulator" }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val locked = context.getSystemService(KeyguardManager::class.java).isDeviceLocked
        when (phase) {
            "prepare" -> {
                assertFalse(locked)
                cleanup(keys)
                PairingIdentityStore(context).createSigningKey(installation)
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                    initialize(
                        KeyGenParameterSpec.Builder(olderAlias, KeyProperties.PURPOSE_SIGN)
                            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1")).setDigests(KeyProperties.DIGEST_SHA256)
                            .setUnlockedDeviceRequired(true).build(),
                    )
                }.generateKeyPair()
                assertTrue(signs(PairingIdentityStore(context).signingKey(installation)))
                assertTrue(signs(keys.getKey(olderAlias, null) as PrivateKey))
            }
            "sign" -> {
                assertTrue("Lock the emulator before the sign phase", locked)
                assertTrue(signs(PairingIdentityStore(context).signingKey(installation)))
                assertFalse(signs(keys.getKey(olderAlias, null) as PrivateKey))
            }
            else -> cleanup(keys)
        }
    }

    private fun signs(key: PrivateKey): Boolean =
        runCatching {
            Signature.getInstance("SHA256withECDSA").run {
                initSign(key)
                update("synthetic locked-signing check".toByteArray())
                sign().isNotEmpty()
            }
        }.getOrDefault(false)

    private fun cleanup(keys: KeyStore) {
        listOf("phone-relay-pairing-$installation", olderAlias).filter(keys::containsAlias).forEach(keys::deleteEntry)
    }
}
