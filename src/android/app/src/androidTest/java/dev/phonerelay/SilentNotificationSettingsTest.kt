package dev.phonerelay

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Preferences only: does not grant notification access, change channels or observe personal notifications. */
class SilentNotificationSettingsTest {
    @Test
    fun skipSilentDefaultsOffAndSurvivesFreshAndroidAdapterAndServiceInstances() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = context.getSharedPreferences("notification-mirroring", Context.MODE_PRIVATE)
        val existed = settings.contains("skip-silent")
        val original = settings.getBoolean("skip-silent", false)
        try {
            assertTrue(settings.edit().remove("skip-silent").commit())
            val mirror = NotificationMirroring(AndroidMirroringPlatform(context))
            assertFalse(mirror.skipSilentNotifications)
            mirror.setSkipSilentNotifications(true)
            assertTrue(settings.edit().commit())
            val recreated = NotificationMirroring(AndroidMirroringPlatform(context.createPackageContext(context.packageName, 0)))
            assertTrue(recreated.skipSilentNotifications)
            recreated.setSkipSilentNotifications(false)
            assertTrue(settings.edit().commit())
            assertFalse(NotificationMirroring(AndroidMirroringPlatform(context)).skipSilentNotifications)
        } finally {
            val edit = settings.edit()
            if (existed) edit.putBoolean("skip-silent", original) else edit.remove("skip-silent")
            assertTrue(edit.commit())
        }
    }
}
