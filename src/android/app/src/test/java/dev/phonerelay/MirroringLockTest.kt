package dev.phonerelay

import android.app.KeyguardManager
import android.content.Context
import android.os.Looper
import android.os.UserManager
import android.widget.CompoundButton
import android.widget.TextView
import androidx.work.Configuration
import androidx.work.WorkManager
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MirroringLockTest {
    private val unread: () -> Boolean = { error("key state must not be read") }

    @Test
    fun nothingPublishesBeforeTheFirstUnlockAfterBootWhateverTheKeyOrPreference() {
        assertFalse(publicationAllowed(userUnlocked = false, deviceLocked = true, syncOnlyWhileUnlocked = false, signsWhileLocked = unread))
        assertFalse(publicationAllowed(userUnlocked = false, deviceLocked = false, syncOnlyWhileUnlocked = false) { true })
    }

    @Test
    fun anUnlockedPhonePublishesWithoutReadingTheKeyStateWhateverThePreference() {
        assertTrue(publicationAllowed(userUnlocked = true, deviceLocked = false, syncOnlyWhileUnlocked = false, signsWhileLocked = unread))
        assertTrue(publicationAllowed(userUnlocked = true, deviceLocked = false, syncOnlyWhileUnlocked = true, signsWhileLocked = unread))
    }

    @Test
    fun aLockedPhonePublishesOnlyWhenItsKeyWorksWhileLockedAndTheOwnerAllowsIt() {
        assertTrue(publicationAllowed(userUnlocked = true, deviceLocked = true, syncOnlyWhileUnlocked = false) { true })
        assertFalse(publicationAllowed(userUnlocked = true, deviceLocked = true, syncOnlyWhileUnlocked = false) { false })
        assertFalse(publicationAllowed(userUnlocked = true, deviceLocked = true, syncOnlyWhileUnlocked = true, signsWhileLocked = unread))
    }

    @Test
    fun syncOnlyWhileUnlockedIsOffByDefaultAndPersists() {
        val context = RuntimeEnvironment.getApplication()
        assertFalse(AndroidMirroringPlatform(context).syncOnlyWhileUnlocked)
        AndroidMirroringPlatform(context).syncOnlyWhileUnlocked = true
        assertTrue(AndroidMirroringPlatform(context).syncOnlyWhileUnlocked)
    }

    @Test
    fun onlyNewEnrollmentsRecordAKeyThatSignsWhileLocked() {
        assertTrue(PairingProtocol.signsWhileLocked(JSONObject().put(PairingProtocol.SIGNS_WHILE_LOCKED, true)))
        assertFalse(PairingProtocol.signsWhileLocked(JSONObject().put("enrolled", true)))
    }

    @Test
    fun aLockedPhoneWithoutReadablePairingStateKeepsWaitingForUnlock() {
        val context = RuntimeEnvironment.getApplication()
        val platform = AndroidMirroringPlatform(context)
        val keyguard = shadowOf(context.getSystemService(KeyguardManager::class.java))
        val users = shadowOf(context.getSystemService(Context.USER_SERVICE) as UserManager)

        users.setUserUnlocked(true)
        keyguard.setIsDeviceLocked(false)
        assertTrue(platform.storageAvailable())
        keyguard.setIsDeviceLocked(true)
        assertFalse(platform.storageAvailable())
        users.setUserUnlocked(false)
        keyguard.setIsDeviceLocked(false)
        assertFalse(platform.storageAvailable())
    }

    @Test
    fun theSyncOnlyWhileUnlockedChoiceFollowsTheSavedIdentity() {
        val locked = JSONObject().put("enrolled", true).put(PairingProtocol.SIGNS_WHILE_LOCKED, true)
        assertEquals(UnlockedOnlyChoice.NOT_ENROLLED, unlockedOnlyChoice { null })
        // A pending enrollment already records its key, but nothing publishes until it is acknowledged.
        assertEquals(
            UnlockedOnlyChoice.NOT_ENROLLED,
            unlockedOnlyChoice { JSONObject(locked.toString()).put("enrolled", false) },
        )
        assertEquals(UnlockedOnlyChoice.CHOOSABLE, unlockedOnlyChoice { locked })
        assertEquals(UnlockedOnlyChoice.FIXED_ON, unlockedOnlyChoice { JSONObject().put("enrolled", true) })
        // Publication treats unreadable state as an unlock-only key, so the switch says the same.
        assertEquals(UnlockedOnlyChoice.FIXED_ON, unlockedOnlyChoice { error("Storage unavailable") })
    }

    @Test
    fun theSwitchShowsTheStoredSettingUnlessTheKeyFixesItOn() {
        for (stored in listOf(false, true)) {
            assertEquals(
                UnlockedOnlySwitch(stored, true, R.string.mirroring_unlocked_only_subtitle, R.string.mirroring_unlocked_only_guidance),
                unlockedOnlySwitch(UnlockedOnlyChoice.CHOOSABLE, stored),
            )
            assertEquals(
                UnlockedOnlySwitch(true, false, R.string.mirroring_unlocked_only_fixed_subtitle, R.string.mirroring_unlocked_only_fixed),
                unlockedOnlySwitch(UnlockedOnlyChoice.FIXED_ON, stored),
            )
            // Before enrollment: the real setting, not selectable, and no older-installation explanation.
            assertEquals(
                UnlockedOnlySwitch(stored, false, R.string.mirroring_unlocked_only_unenrolled, R.string.mirroring_unlocked_only_guidance),
                unlockedOnlySwitch(UnlockedOnlyChoice.NOT_ENROLLED, stored),
            )
        }
    }

    @Test
    fun theMirroringScreenReadsTheSyncOnlyWhileUnlockedSettingAgainOnEveryResume() {
        val context = RuntimeEnvironment.getApplication()
        try {
            WorkManager.getInstance(context)
        } catch (_: IllegalStateException) {
            WorkManager.initialize(context, Configuration.Builder().build())
        }
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        AndroidMirroringPlatform(context).syncOnlyWhileUnlocked = false
        val controller = Robolectric.buildActivity(MirroringActivity::class.java).setup()
        try {
            val activity = controller.get()
            val setting = activity.findViewById<SettingItem>(R.id.mirroring_unlocked_only)
            val switch = setting.findViewById<CompoundButton>(R.id.setting_switch)
            val guidance = setting.findViewById<TextView>(R.id.setting_subtitle)
            val unenrolled = activity.getString(R.string.mirroring_unlocked_only_unenrolled)

            fun awaitShown(checked: Boolean) {
                repeat(200) {
                    if (guidance.text.toString() == unenrolled && switch.isChecked == checked) return
                    shadowOf(Looper.getMainLooper()).idle()
                    Thread.sleep(10)
                }
            }
            awaitShown(checked = false)
            assertEquals(unenrolled, guidance.text.toString())
            assertFalse(switch.isChecked)
            assertFalse(setting.isEnabled)

            // Changed while another screen was in front: the switch shows it on return.
            controller.pause()
            AndroidMirroringPlatform(context).syncOnlyWhileUnlocked = true
            controller.resume()
            awaitShown(checked = true)
            assertTrue(switch.isChecked)
            assertFalse(setting.isEnabled)
            assertTrue(AndroidMirroringPlatform(context).syncOnlyWhileUnlocked)
        } finally {
            AndroidMirroringPlatform(context).syncOnlyWhileUnlocked = false
            controller.pause().stop().destroy()
        }
    }
}
