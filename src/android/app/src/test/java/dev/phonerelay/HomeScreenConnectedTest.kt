package dev.phonerelay

import android.os.Looper
import android.view.View
import androidx.work.Configuration
import androidx.work.WorkManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A connected phone on the home screen. In its own class, so it runs in its own JVM: the connection checker
 * would otherwise keep an earlier test's application. The activity is not resumed, so no connection check runs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class HomeScreenConnectedTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun aConnectedPhoneShowsNoPhoneRowAndTheMirroringSettingsRowOpensMirroringSettings() {
        WorkManager.initialize(context, Configuration.Builder().build())
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        saveIdentity(context, enrolled = false)
        RegistrationStateStore(context).update { it.copy(expectedOwner = "owner", receipt = RegistrationReceipt("owner")) }
        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().visible()
        try {
            shadowOf(Looper.getMainLooper()).idle()
            val activity = controller.get()
            assertEquals(View.GONE, activity.findViewById<View>(R.id.home_phone_status).visibility)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.home_phone_heading).visibility)
            val row = activity.findViewById<SettingItem>(R.id.home_mirroring_settings)
            assertTrue(row.isShown)
            row.performClick()
            assertEquals(MirroringActivity::class.java.name, shadowOf(activity).nextStartedActivity.component!!.className)
        } finally {
            controller.stop().destroy()
        }
    }
}
