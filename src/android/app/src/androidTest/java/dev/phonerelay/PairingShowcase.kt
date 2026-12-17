package dev.phonerelay

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.view.WindowManager
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Screenshots of the pairing and **Paired browsers** screens for review. Runs only on an emulator and only when
 * asked with `-e pairingShowcase <name>`. Both screens set FLAG_SECURE, so this test code clears it on the
 * disposable emulator; the app has no switch that removes it. The first capture of each screen is its real
 * not-set-up state; the others show states through the same mapping functions the app uses. Writes PNGs to
 * the app's files directory and changes no setting.
 */
class PairingShowcase {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun captureThePairingScreens() {
        val name = InstrumentationRegistry.getArguments().getString("pairingShowcase")
        assumeTrue(name != null && name.matches(Regex("[a-z]{1,10}")))
        check(Build.HARDWARE == "ranchu")
        val pairing = open(PairingActivity::class.java)
        try {
            capture("pairing-not-set-up-$name")
            val phases =
                mapOf(
                    "enrolled" to SetupStatus(SetupPhase.ENROLLED),
                    "waiting" to SetupStatus(SetupPhase.AWAIT_BROWSER),
                    "paired" to SetupStatus(SetupPhase.PAIRED),
                )
            for ((state, status) in phases) {
                instrumentation.runOnMainSync { pairing.show(pairingPresentation(status)) }
                capture("pairing-$state-$name")
            }
        } finally {
            pairing.finish()
        }
        val browsers = open(PairedBrowsersActivity::class.java)
        try {
            capture("browsers-not-set-up-$name")
            val states =
                mapOf(
                    "ready" to BrowserManagementStatus(BrowserManagementReadiness.READY, listOf("chromium-4f2a", "firefox-91c0")),
                    "unapproved" to
                        BrowserManagementStatus(
                            BrowserManagementReadiness.READY,
                            listOf("chromium-4f2a", "unknown-7d13"),
                            unapprovedBrowserIds = listOf("unknown-7d13"),
                        ),
                )
            for ((state, status) in states) {
                instrumentation.runOnMainSync { browsers.show(status) }
                capture("browsers-$state-$name")
            }
        } finally {
            browsers.finish()
        }
    }

    private fun <T : Activity> open(screen: Class<T>): T {
        @Suppress("UNCHECKED_CAST")
        val activity = instrumentation.startActivitySync(Intent(context, screen).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as T
        instrumentation.runOnMainSync { activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
        SystemClock.sleep(1_500)
        return activity
    }

    private fun capture(file: String) {
        instrumentation.waitForIdleSync()
        SystemClock.sleep(800)
        val bitmap: Bitmap = instrumentation.uiAutomation.takeScreenshot()
        File(context.filesDir, "$file.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }
}
