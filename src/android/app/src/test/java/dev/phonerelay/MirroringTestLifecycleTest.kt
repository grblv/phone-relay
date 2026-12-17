package dev.phonerelay

import android.app.NotificationManager
import android.os.Looper
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.work.Configuration
import androidx.work.WorkManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MirroringTestLifecycleTest {
    @Test
    fun settingsPostsARealSampleWithoutCameraPermissionAndShowsAnHonestOutcomeWhileOffAcrossResume() {
        val context = RuntimeEnvironment.getApplication()
        try {
            WorkManager.getInstance(context)
        } catch (_: IllegalStateException) {
            WorkManager.initialize(context, Configuration.Builder().build())
        }
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        MirroringRuntime.get(context).setEnabled(false)
        val controller = Robolectric.buildActivity(MirroringActivity::class.java).setup()
        try {
            val activity = controller.get()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(activity.findViewById<SettingItem>(R.id.mirroring_test).performClick())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, context.getSystemService(NotificationManager::class.java).activeNotifications.size)
            val progress = activity.findViewById<TestProgressView>(R.id.mirroring_test_progress)

            fun assertBlockedWhileMirroringIsOff() {
                // The runtime refreshes 300 ms after a change, then reads the reset state off the main thread.
                for (attempt in 1..50) {
                    val observed = ViewCompat.getStateDescription(progress.findViewById(R.id.test_step_observed))
                    if (observed == activity.getString(R.string.test_step_stopped)) break
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
                    Thread.sleep(10)
                }
                val steps = listOf(R.id.test_step_posted, R.id.test_step_observed, R.id.test_step_uploaded)
                assertEquals(
                    listOf(R.string.test_step_done, R.string.test_step_stopped, R.string.test_step_not_reached).map(activity::getString),
                    steps.map { ViewCompat.getStateDescription(progress.findViewById(it)).toString() },
                )
                val reason = progress.findViewById<TextView>(R.id.test_reason).text.toString()
                assertTrue(reason, reason.contains(activity.getString(R.string.home_mirroring_off)))
                // No standing footnote under the steps: the upload caveat waits for an upload.
                assertTrue(progress.contentDescription.toString(), !progress.contentDescription.contains("browser"))
            }
            assertBlockedWhileMirroringIsOff()
            assertTrue(progress.performClick())
            shadowOf(Looper.getMainLooper()).idle()
            val sheet = ShadowDialog.getLatestDialog() as BottomSheetDialog
            val details = sheet.findViewById<TextView>(R.id.status_details_reason)!!.text
            assertTrue(details.contains(activity.getString(R.string.mirroring_test_blocked)))
            assertTrue(details.contains(activity.getString(R.string.mirroring_stopped)))
            sheet.dismiss()
            controller.pause().resume()
            shadowOf(Looper.getMainLooper()).idle()
            assertBlockedWhileMirroringIsOff()
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
