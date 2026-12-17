package dev.phonerelay

import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.widget.ScrollView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Screenshots of the **Notification mirroring** and **Select apps** screens for review. Runs only on an emulator
 * and only when asked with `-e mirroringShowcase <name>`. The first captures are the real not-set-up screen,
 * top and bottom; the others show states through the same mapping functions the app uses. Writes PNGs to the
 * app's files directory and changes no setting.
 */
class MirroringShowcase {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun captureTheMirroringScreens() {
        val name = InstrumentationRegistry.getArguments().getString("mirroringShowcase")
        assumeTrue(name != null && name.matches(Regex("[a-z]{1,10}")))
        check(Build.HARDWARE == "ranchu")
        val activity =
            instrumentation.startActivitySync(Intent(context, MirroringActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            settle()
            capture("mirroring-not-set-up-$name")
            scroll(activity, bottom = true)
            settle()
            capture("mirroring-not-set-up-bottom-$name")
            val states =
                mapOf(
                    "synced" to
                        Pair(
                            MirroringStatus(MirroringReadiness.SYNCED, acceptedAt = System.currentTimeMillis() - 60_000),
                            TestNotificationStatus(TestNotificationStage.UPLOADED),
                        ),
                    "waiting" to
                        Pair(
                            MirroringStatus(MirroringReadiness.UNLOCK_REQUIRED),
                            TestNotificationStatus(TestNotificationStage.AWAITING_UPLOAD),
                        ),
                    "filtered" to
                        Pair(MirroringStatus(MirroringReadiness.FAILED), TestNotificationStatus(TestNotificationStage.FILTERED_APP)),
                )
            for ((state, shown) in states) {
                instrumentation.runOnMainSync {
                    activity.findViewById<StatusCard>(R.id.mirroring_status)
                        .show(mirroringSettingsStatus(shown.first, PhoneResetStatus.NONE).content(activity) {})
                    activity.findViewById<TestProgressView>(R.id.mirroring_test_progress).show(testNotificationProgress(shown.second))
                }
                scroll(activity, bottom = state != "synced")
                settle()
                capture("mirroring-$state-$name")
            }
            // The test progress at Uploaded, then its details with the upload caveat.
            instrumentation.runOnMainSync {
                activity.findViewById<TestProgressView>(R.id.mirroring_test_progress)
                    .show(testNotificationProgress(TestNotificationStatus(TestNotificationStage.UPLOADED)))
            }
            scroll(activity, bottom = true)
            settle()
            capture("mirroring-uploaded-$name")
            instrumentation.runOnMainSync { activity.findViewById<TestProgressView>(R.id.mirroring_test_progress).performClick() }
            settle()
            capture("mirroring-uploaded-details-$name")
        } finally {
            activity.finish()
        }
        val apps =
            instrumentation.startActivitySync(Intent(context, MirroringAppsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            SystemClock.sleep(1_500)
            settle()
            capture("mirroring-apps-$name")
        } finally {
            apps.finish()
        }
    }

    private fun scroll(
        activity: android.app.Activity,
        bottom: Boolean,
    ) {
        instrumentation.runOnMainSync {
            val screen = activity.findViewById<ScrollView>(R.id.mirroring_screen)
            screen.scrollTo(0, if (bottom) screen.getChildAt(0).height else 0)
        }
    }

    private fun settle() {
        instrumentation.waitForIdleSync()
        SystemClock.sleep(800)
    }

    private fun capture(file: String) {
        val bitmap: Bitmap = instrumentation.uiAutomation.takeScreenshot()
        File(context.filesDir, "$file.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }
}
