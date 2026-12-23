package dev.phonerelay

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Button
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Screenshots of the setup guide and **Paired browsers** for review. Runs only on an emulator and only when asked
 * with `-e setupShowcase <name>`. Both screens set FLAG_SECURE, so this test code clears it on the disposable
 * emulator; the app has no switch that removes it. The pages come from the same functions the app uses. Writes PNGs
 * to the app's files directory and changes no setting.
 */
class SetupShowcase {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun captureTheSetupScreens() {
        val name = InstrumentationRegistry.getArguments().getString("setupShowcase")
        assumeTrue(name != null && name.matches(Regex("[a-z]{1,10}")))
        check(Build.HARDWARE == "ranchu")
        val guide = open(SetupActivity::class.java)
        try {
            val origin = "https://your-receiver.your-tailnet.ts.net"
            val pages =
                mapOf(
                    "enroll" to enrollPage(SetupStatus(SetupPhase.EMPTY), PhoneResetStatus.NONE),
                    "old-receiver" to enrollPage(SetupStatus(SetupPhase.EMPTY), PhoneResetStatus.FAILED),
                    "offline" to
                        enrollPage(
                            SetupStatus(
                                SetupPhase.PENDING,
                                origin,
                                enrolling = true,
                                failure = SetupFailure(reason = "connection timed out"),
                            ),
                            PhoneResetStatus.NONE,
                        ),
                    "pair" to pairPage(SetupStatus(SetupPhase.ENROLLED, origin), enrollmentLost = false),
                    "waiting" to pairPage(SetupStatus(SetupPhase.AWAIT_BROWSER, origin), enrollmentLost = false),
                    "unconfirmed" to pairPage(SetupStatus(SetupPhase.PENDING, origin), enrollmentLost = false),
                    "access" to accessPage(cameBack = false),
                    "access-blocked" to accessPage(cameBack = true),
                    "sync" to syncPage(MirroringStatus(MirroringReadiness.AWAITING_SYNC), slow = true),
                    "sync-failed" to syncPage(MirroringStatus(MirroringReadiness.FAILED), slow = false),
                )
            for ((state, page) in pages) {
                instrumentation.runOnMainSync { guide.show(page) }
                capture("setup-$state-$name")
            }
            instrumentation.runOnMainSync { guide.show(pages.getValue("pair")) }
            val sheets =
                mapOf<String, () -> Dialog>(
                    "approve-receiver" to {
                        guide.confirmSheet(
                            guide.getString(R.string.setup_enroll_confirm),
                            guide.getString(R.string.setup_enroll_confirm_text),
                            R.string.pairing_approve,
                            address = origin,
                        ) {}
                    },
                    "approve-browser" to {
                        guide.confirmSheet(
                            guide.getString(R.string.home_mirroring_pair),
                            guide.getString(R.string.pairing_confirm_browser),
                            R.string.pairing_approve,
                            details = guide.getString(R.string.pairing_confirm_details, origin, "chromium-4f2a", "request-7d13"),
                            browserName = "Work laptop",
                        ) {}
                    },
                    "anyway" to {
                        guide.confirmSheet(
                            guide.getString(R.string.setup_anyway_title),
                            guide.getString(R.string.setup_anyway_text),
                            R.string.setup_anyway,
                        ) {}
                    },
                )
            for ((state, open) in sheets) {
                lateinit var sheet: Dialog
                instrumentation.runOnMainSync {
                    sheet = open()
                    sheet.window!!.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
                capture("sheet-$state-$name")
                instrumentation.runOnMainSync { sheet.dismiss() }
            }
            // Last, because opening the camera shows the step the phone is really on.
            val grant = "pm grant ${context.packageName} ${Manifest.permission.CAMERA}"
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(grant)).use { it.readBytes() }
            instrumentation.runOnMainSync {
                guide.show(pages.getValue("enroll"))
                guide.findViewById<Button>(R.id.setup_primary).performClick()
            }
            SystemClock.sleep(3_000)
            capture("setup-camera-$name")
        } finally {
            guide.finish()
        }
        val step = Intent(context, MirroringAppsActivity::class.java).putExtra(MirroringAppsActivity.SETUP, true)
        val apps = instrumentation.startActivitySync(step.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        SystemClock.sleep(3_000)
        capture("setup-apps-$name")
        apps.finish()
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
