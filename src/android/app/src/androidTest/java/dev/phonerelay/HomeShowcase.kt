package dev.phonerelay

import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.view.View
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Screenshots of the home screen in the states the redesign names, and of the phone connection screen, for
 * review. Runs only on an emulator and only when asked with `-e homeShowcase <name>`; the first captures are the
 * real not-set-up states, the others show a connected phone's row, the mirroring card and the relay row through
 * the same functions the app uses. Writes PNGs to the app's files directory.
 */
class HomeShowcase {
    @Test
    fun captureTheHomeScreenStates() {
        val name = InstrumentationRegistry.getArguments().getString("homeShowcase")
        assumeTrue(name != null && name.matches(Regex("[a-z]{1,10}")))
        check(Build.HARDWARE == "ranchu")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity =
            instrumentation.startActivitySync(
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        try {
            instrumentation.waitForIdleSync()
            SystemClock.sleep(1_500)
            save(instrumentation.uiAutomation.takeScreenshot(), File(context.filesDir, "home-not-set-up-$name.png"))
            val connected = phoneConnectionStatus(ConnectionStatus.Registered, null)
            val states =
                mapOf(
                    "synced" to MirroringStatus(MirroringReadiness.SYNCED, acceptedAt = System.currentTimeMillis() - 120_000),
                    "select-apps" to MirroringStatus(MirroringReadiness.ACCESS_REQUIRED, appsReviewed = false),
                    "access" to MirroringStatus(MirroringReadiness.ACCESS_REQUIRED),
                    "unlock" to MirroringStatus(MirroringReadiness.UNLOCK_REQUIRED),
                    "failed" to MirroringStatus(MirroringReadiness.FAILED),
                )
            for ((state, status) in states) {
                instrumentation.runOnMainSync {
                    (activity as MainActivity).showPhone(connected, PhoneResetStatus.NONE)
                    activity.findViewById<View>(R.id.home_push_text_panel).visibility = View.VISIBLE
                    activity.findViewById<StatusCard>(R.id.home_mirroring_status)
                        .show(mirroringHomeStatus(status, PhoneResetStatus.NONE).content(activity) {})
                    activity.findViewById<RelayLine>(R.id.home_relay)
                        .show(relayHops(ConnectionStatus.Registered, null, status.readiness, PhoneResetStatus.NONE))
                }
                instrumentation.waitForIdleSync()
                SystemClock.sleep(600)
                save(instrumentation.uiAutomation.takeScreenshot(), File(context.filesDir, "home-$state-$name.png"))
            }
        } finally {
            activity.finish()
        }
        val connection =
            instrumentation.startActivitySync(
                Intent(context, PhoneConnectionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        try {
            instrumentation.waitForIdleSync()
            SystemClock.sleep(1_000)
            save(instrumentation.uiAutomation.takeScreenshot(), File(context.filesDir, "connection-not-set-up-$name.png"))
        } finally {
            connection.finish()
        }
    }

    private fun save(
        bitmap: Bitmap,
        file: File,
    ) {
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }
}
