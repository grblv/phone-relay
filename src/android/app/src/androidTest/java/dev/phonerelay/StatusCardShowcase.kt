package dev.phonerelay

import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Screenshots of the status card in every tone and of its details sheet, for review. Runs only on an
 * emulator and only when asked with `-e statusShowcase <name>`; writes PNGs to the app's files directory.
 */
class StatusCardShowcase {
    @Test
    fun captureEveryToneAndTheDetailsSheet() {
        val name = InstrumentationRegistry.getArguments().getString("statusShowcase")
        assumeTrue(name != null && name.matches(Regex("[a-z]{1,10}")))
        check(Build.HARDWARE == "ranchu")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity =
            instrumentation.startActivitySync(
                Intent(context, MirroringAppsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        try {
            val cards = mutableListOf<StatusCard>()
            instrumentation.runOnMainSync {
                val column = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                val samples =
                    listOf(
                        StatusContent("Synced · 14:37", StatusTone.OK, "2 browsers"),
                        StatusContent("Waiting for unlock", StatusTone.WAITING, "Sync only while unlocked is on"),
                        StatusContent(
                            "Allow notification access",
                            StatusTone.ACTION,
                            details =
                                StatusDetails(
                                    "Phone Relay reads notifications only with notification access. " +
                                        "Nothing is captured until you allow it.",
                                    StatusAction("Open settings") {},
                                ),
                        ),
                        StatusContent("Sync failed · retrying 14:40", StatusTone.FAILED, "The receiver could not be reached"),
                        StatusContent("Off", StatusTone.OFF),
                    )
                for (sample in samples) {
                    val card = StatusCard(activity).apply { show(sample) }
                    column.addView(
                        card,
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                            .apply { setMargins(48, 24, 48, 0) },
                    )
                    cards.add(card)
                }
                activity.setContentView(ScrollView(activity).apply { addView(column) })
            }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(800)
            save(instrumentation.uiAutomation.takeScreenshot(), File(context.filesDir, "status-cards-$name.png"))
            instrumentation.runOnMainSync { cards[2].performClick() }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(1_200)
            save(instrumentation.uiAutomation.takeScreenshot(), File(context.filesDir, "status-sheet-$name.png"))
        } finally {
            activity.finish()
        }
    }

    private fun save(
        bitmap: Bitmap,
        file: File,
    ) {
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }
}
