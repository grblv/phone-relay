package dev.phonerelay

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PushedTextStorageTest {
    private val context = RuntimeEnvironment.getApplication()
    private val file = File(context.noBackupFilesDir, "pushed-texts")

    private fun installKey() {
        SoftwareKeyStore.entries["phone-relay-notification-checkpoint"] =
            KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    }

    @Before
    fun setUp() {
        SoftwareKeyStore.install()
        installKey()
    }

    private fun texts(platform: AndroidMirroringPlatform) = runBlocking { platform.pushedTexts().map { it.text } }

    @Test
    fun aPushedTextIsSavedEncryptedOutsideBackupsAndSurvivesARestart() {
        val platform = AndroidMirroringPlatform(context)
        platform.enabled = true
        platform.pushText("Buy milk")
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains("Buy milk"))
        assertEquals(listOf("Buy milk"), texts(AndroidMirroringPlatform(context)))
    }

    @Test
    fun twentyOfTheLongestTextsFit() {
        val platform = AndroidMirroringPlatform(context)
        platform.enabled = true
        // The widest characters on disk: a control character is escaped to six bytes.
        repeat(20) { platform.pushText("\u0001".repeat(15_999) + "a") }
        assertEquals(20, texts(platform).size)
    }

    @Test
    fun turningMirroringOffErasesPushedTextsAndRefusesNewOnes() {
        val platform = AndroidMirroringPlatform(context)
        platform.enabled = true
        platform.pushText("Buy milk")
        platform.enabled = false
        assertFalse(file.exists())
        assertThrows(IllegalStateException::class.java) { platform.pushText("Another") }
        platform.enabled = true
        assertEquals(emptyList<String>(), texts(platform))
    }

    @Test
    fun losingNotificationAccessKeepsPushedTexts() {
        val platform = AndroidMirroringPlatform(context)
        platform.enabled = true
        platform.pushText("Buy milk")
        platform.cleanup = MirroringCleanup(MirroringCleanupState.ACCESS_REQUIRED)
        assertEquals(listOf("Buy milk"), texts(AndroidMirroringPlatform(context)))
    }

    @Test
    fun theBrowsersToChooseFromAreThoseThisPhoneApprovedAndTheReceiverListed() {
        val platform = AndroidMirroringPlatform(context)
        platform.enabled = true
        // "tab" never finished pairing; "stranger" was never approved here.
        pairBrowsers(context, mapOf("laptop" to "Work laptop", "desktop" to null, "tab" to "Tab"), setOf("laptop", "desktop", "stranger"))
        assertEquals(emptyMap<String, String?>(), platform.pairedBrowsers())
        assertTrue(runBlocking { platform.pairing().paired })
        assertEquals(mapOf("laptop" to "Work laptop", "desktop" to null), AndroidMirroringPlatform(context).pairedBrowsers())
    }

    @Test
    fun aBrowserTheReceiverListsWithAnotherKeyIsNotOfferedAndCannotBeSentAText() {
        val platform = AndroidMirroringPlatform(context)
        platform.enabled = true
        pairBrowsers(context, mapOf("laptop" to null, "desktop" to null), rekeyed = setOf("desktop"))
        runBlocking { platform.pairing() }
        assertEquals(mapOf("laptop" to null), platform.pairedBrowsers())
        assertThrows(IllegalArgumentException::class.java) { platform.pushText("Buy milk", "desktop") }
    }

    @Test
    fun aTextForABrowserThatIsNoLongerPairedIsRefused() {
        val platform = AndroidMirroringPlatform(context)
        platform.enabled = true
        pairBrowsers(context, mapOf("laptop" to null))
        runBlocking { platform.pairing() }
        assertThrows(IllegalArgumentException::class.java) { platform.pushText("Buy milk", "desktop") }
        assertEquals(emptyList<String>(), texts(platform))
        platform.pushText("Buy milk", "laptop")
        assertEquals(listOf("Buy milk"), texts(platform))
    }

    @Test
    fun revokingTheChosenBrowserErasesItsTextsEvenWhileTheReceiverIsOffline() {
        val platform = AndroidMirroringPlatform(context)
        platform.enabled = true
        val browsers = mapOf("laptop" to null, "desktop" to null)
        pairBrowsers(context, browsers)
        runBlocking { platform.pairing() }
        platform.pushText("For all")
        platform.pushText("For laptop", "laptop")
        platform.pushText("For desktop", "desktop")
        pairBrowsers(context, browsers, revoking = "laptop")
        assertThrows(RecipientRecoveryPendingException::class.java) { runBlocking { platform.recoverRecipientChange() } }
        assertEquals(
            listOf("For desktop", "For all"),
            PushedTexts(NotificationCheckpointStore(context, pushedTextFile(context))).current().map { it.text },
        )
    }

    @Test
    fun disconnectingThePhoneErasesPushedTexts() {
        val platform = AndroidMirroringPlatform(context)
        platform.enabled = true
        platform.pushText("Buy milk")
        assertTrue(file.exists())
        val reset = PhoneResetStore(context)
        reset.begin { }
        reset.finishLocal()
        assertFalse(file.exists())
    }
}
