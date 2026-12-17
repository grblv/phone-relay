package dev.phonerelay

import android.util.AtomicFile
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.crypto.spec.SecretKeySpec

/** Actual AtomicFile/AES-GCM with an external synthetic key, not physical Keystore evidence. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PairingIdentityPersistenceTest {
    @Test
    fun aConcurrentMirroringReadCannotInterfereWithSavingRevocationAcrossStoreInstances() {
        val context = RuntimeEnvironment.getApplication()
        val key = SecretKeySpec(ByteArray(16) { 7 }, "AES")
        val file = File(context.noBackupFilesDir, "pairing-state")
        val reader = PairingIdentityStore(context, AtomicFile(file)) { key }
        reader.save(JSONObject().put("owner", "synthetic"))
        val writing = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val reading = CountDownLatch(1)
        val delayedFile =
            object : AtomicFile(file) {
                override fun startWrite(): FileOutputStream {
                    val output = super.startWrite()
                    writing.countDown()
                    check(finish.await(5, TimeUnit.SECONDS))
                    return output
                }
            }
        val writer = PairingIdentityStore(context, delayedFile) { key }
        val workers = Executors.newFixedThreadPool(2)
        try {
            val saved = workers.submit { writer.save(JSONObject().put("owner", "synthetic").put("revocation", "target")) }
            assertTrue(writing.await(5, TimeUnit.SECONDS))
            val loaded =
                workers.submit<JSONObject?> {
                    reading.countDown()
                    reader.read()
                }
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { loaded.get(200, TimeUnit.MILLISECONDS) }
            finish.countDown()
            saved.get(5, TimeUnit.SECONDS)
            assertEquals("target", loaded.get(5, TimeUnit.SECONDS)!!.getString("revocation"))
            assertEquals("target", PairingIdentityStore(context, AtomicFile(file)) { key }.read()!!.getString("revocation"))
        } finally {
            finish.countDown()
            workers.shutdownNow()
        }
    }
}
