package dev.phonerelay

import android.Manifest
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class TestNotificationPermissionTest {
    @Test
    fun sendTestReportsPostingDenialAndPostsAfterPermissionGrant() {
        val permission = InstrumentationRegistry.getArguments().getString("disposablePostingPermission")
        assumeTrue(permission == "denied" || permission == "granted")
        check(Build.HARDWARE == "ranchu")
        check(Build.VERSION.SDK_INT >= 33)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val platform = AndroidMirroringPlatform(context)
        check(!platform.enabled && PairingIdentityStore(context).read() == null && !platform.hasAccess())
        val manager = context.getSystemService(NotificationManager::class.java)
        val granted = permission == "granted"
        assertEquals(granted, context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
        assertTrue(manager.activeNotifications.isEmpty())
        val mirroring = NotificationMirroring(platform)
        try {
            repeat(2) {
                mirroring.sendTestNotification()
                assertEquals(
                    if (granted) TestNotificationStage.POSTED else TestNotificationStage.POSTING_DENIED,
                    mirroring.testStatus.value.stage,
                )
                assertEquals(if (granted) 1 else 0, manager.activeNotifications.size)
            }
        } finally {
            manager.cancelAll()
        }
    }
}
