package dev.phonerelay

import android.content.Context
import android.util.AtomicFile
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MirroringStopStorageTest {
    @Test
    fun stoppedPlatformRecreationDiscardsContentButPreservesExactContentFreeClearRetryBytes() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val platform = AndroidMirroringPlatform(context)
            platform.enabled = false
            val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val content = NotificationCheckpointStore(context, wrappingKey = { key })
            content.write(JSONObject().put("synthetic", "Obsolete encrypted notification"))
            val file = File(context.noBackupFilesDir, "notification-cleanup")

            fun store() = NotificationCheckpointStore(context, AtomicFile(file)) { key }
            val phone = ECKeyGenerator(Curve.P_256).generate()
            val publication =
                JSONObject().put("protocol", PairingProtocol.VERSION)
                    .put("owner", "owner").put("origin", "https://skylab.example.ts.net")
                    .put("installation", "phone").put("epoch", 1).put("revision", 2)
            var original = ""
            try {
                NotificationPublication(store()).publish(
                    publication,
                    JSONArray(),
                    emptyList(),
                    "stopped",
                    phone.toECPrivateKey(),
                ) { path, body ->
                    assertEquals("/api/mirroring/snapshots", path)
                    original = body.getString("jws")
                    throw IOException("Synthetic lost clear acknowledgement")
                }
            } catch (_: IOException) {
            }
            val recreated = AndroidMirroringPlatform(context)
            assertEquals(MirroringCleanup(MirroringCleanupState.STOPPED), recreated.cleanup)
            assertNull(content.read())
            val acceptedAt =
                NotificationPublication(store()).publish(
                    publication.put("revision", 3),
                    JSONArray(),
                    emptyList(),
                    "stopped",
                    phone.toECPrivateKey(),
                ) { path, body ->
                    assertEquals("/api/mirroring/snapshots", path)
                    assertEquals(original, body.getString("jws"))
                    JSONObject().put("jws", original).put("acceptedAt", 1234)
                }
            assertEquals(1234L, acceptedAt)
        }

    @Test
    fun theBackoffReasonSurvivesPlatformRecreationAndUnknownValuesReadAsFailed() {
        val context = RuntimeEnvironment.getApplication()
        val waiting = MirroringRetryState(2, 91_000, reason = MirroringReadiness.UNAPPROVED_RECIPIENT)
        AndroidMirroringPlatform(context).retryState = waiting
        assertEquals(waiting, AndroidMirroringPlatform(context).retryState)
        val failed = MirroringRetryState(3, 92_000, failure = "timeout")
        AndroidMirroringPlatform(context).retryState = failed
        assertEquals(failed, AndroidMirroringPlatform(context).retryState)
        context.getSharedPreferences(
            "notification-mirroring",
            Context.MODE_PRIVATE,
        ).edit().putString("retry-reason", "REMOVED_STATE").commit()
        assertEquals(MirroringReadiness.FAILED, AndroidMirroringPlatform(context).retryState.reason)
    }

    @Test
    fun accessLossDiscardsEncryptedWorkWithoutChangingTheMasterChoice() {
        val context = RuntimeEnvironment.getApplication()
        val platform = AndroidMirroringPlatform(context)
        platform.enabled = true
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val checkpoint = NotificationCheckpointStore(context, wrappingKey = { key })
        checkpoint.write(JSONObject().put("synthetic", "Obsolete encrypted retry"))
        platform.cleanup = MirroringCleanup(MirroringCleanupState.ACCESS_REQUIRED)
        assertNull(checkpoint.read())
        val recreated = AndroidMirroringPlatform(context)
        assertEquals(true, recreated.enabled)
        assertEquals(MirroringCleanup(MirroringCleanupState.ACCESS_REQUIRED), recreated.cleanup)
    }

    @Test
    fun reviewingTheAppsIsRememberedAcrossPlatformRecreation() {
        val context = RuntimeEnvironment.getApplication()
        val platform = AndroidMirroringPlatform(context)
        assertFalse(platform.appsReviewed)
        platform.appsReviewed = true
        assertTrue(AndroidMirroringPlatform(context).appsReviewed)
    }

    @Test
    fun recreationFinishesLocalDiscardIfProcessDiedAfterSavingCleanupIntent() {
        val context = RuntimeEnvironment.getApplication()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val checkpoint = NotificationCheckpointStore(context, wrappingKey = { key })
        checkpoint.write(JSONObject().put("synthetic", "obsolete encrypted retry content"))
        context.getSharedPreferences("notification-mirroring", Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", false).putString("cleanup-state", "stopped").putBoolean("cleanup-pending", true).commit()
        val recreated = AndroidMirroringPlatform(context)
        assertFalse(recreated.enabled)
        assertEquals(MirroringCleanup(MirroringCleanupState.STOPPED), recreated.cleanup)
        assertNull(checkpoint.read())
    }

    @Test
    fun masterOffImmediatelyDeletesEncryptedWorkAndKeepsContentFreeCleanupAcrossPlatformRecreation() {
        val context = RuntimeEnvironment.getApplication()
        val platform = AndroidMirroringPlatform(context)
        assertFalse(platform.enabled)
        assertTrue(platform.undecided)
        assertNull(platform.cleanup)
        platform.enabled = true
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val checkpoint = NotificationCheckpointStore(context, wrappingKey = { key })
        checkpoint.write(JSONObject().put("synthetic", "obsolete encrypted retry content"))
        platform.enabled = false
        assertNull(checkpoint.read())
        val recreated = AndroidMirroringPlatform(context)
        assertFalse(recreated.enabled)
        assertFalse(recreated.undecided)
        assertEquals(MirroringCleanup(MirroringCleanupState.STOPPED), recreated.cleanup)
        recreated.enabled = true
        assertEquals(MirroringCleanup(MirroringCleanupState.STOPPED), recreated.cleanup)
    }
}
