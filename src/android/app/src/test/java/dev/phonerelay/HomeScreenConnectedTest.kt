package dev.phonerelay

import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.work.Configuration
import androidx.work.WorkManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun aConnectedPhoneShowsOnlyWhatMirroringNeeds() {
        WorkManager.initialize(context, Configuration.Builder().build())
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        saveIdentity(context, enrolled = false)
        RegistrationStateStore(context).update { it.copy(expectedOwner = "owner", receipt = RegistrationReceipt("owner")) }
        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().visible()
        try {
            shadowOf(Looper.getMainLooper()).idle()
            val activity = controller.get()
            // Only mirroring is left to need the owner.
            assertEquals(
                activity.getString(R.string.home_mirroring_pair),
                activity.findViewById<TextView>(R.id.chat_problem_headline).text.toString(),
            )
            assertFalse(activity.findViewById<View>(R.id.chat_problem_settings).isShown)
        } finally {
            controller.stop().destroy()
        }
    }
}
