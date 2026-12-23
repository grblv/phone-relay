package dev.phonerelay

import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.test.platform.app.InstrumentationRegistry
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Screenshots of the home screen's states for review. Runs only on an emulator, and only when asked with
 * `-e homeShowcase <name>`. The guide replaces the home screen until setup, so an emulator that was never set up
 * gets a stand-in enrollment for an unreachable receiver. Shows each state through the same functions the app uses.
 * Writes PNGs to the app's files directory.
 */
class HomeShowcase {
    @Test
    fun captureTheHomeScreenStates() {
        val name = InstrumentationRegistry.getArguments().getString("homeShowcase")
        assumeTrue(name != null && name.matches(Regex("[a-z]{1,10}")))
        check(Build.HARDWARE == "ranchu")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val identities = PairingIdentityStore(context)
        if (!identities.saved) {
            val phone = ECKeyGenerator(Curve.P_256).keyID("phone").generate()
            identities.save(
                JSONObject().put("installation", "showcase").put("owner", "owner").put("origin", "https://receiver.invalid")
                    .put("publicKey", JSONObject(phone.toPublicJWK().toJSONString())).put("enrolled", false),
            )
        }
        val activity =
            instrumentation.startActivitySync(
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        try {
            instrumentation.waitForIdleSync()
            // The app's own first renders, and its connection check against the unreachable receiver, land first.
            SystemClock.sleep(3000)
            val paired = mapOf("chromium-4f2a" to "Work laptop", "firefox-91c0" to "Living room PC")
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
                    val hops = relayHops(ConnectionStatus.Registered, null, status.readiness, PhoneResetStatus.NONE)
                    (activity as MainActivity).chat.showTexts(paired, emptyList(), emptyList())
                    activity.chat.showStatus(mirroringHomeStatus(status, PhoneResetStatus.NONE), hops)
                    // The box shows unless pushing can't work; without a paired browser it would always be hidden.
                    activity.findViewById<View>(R.id.chat_box).visibility =
                        if (status.readiness == MirroringReadiness.ACCESS_REQUIRED) View.GONE else View.VISIBLE
                }
                instrumentation.waitForIdleSync()
                SystemClock.sleep(600)
                save(instrumentation.uiAutomation.takeScreenshot(), File(context.filesDir, "home-$state-$name.png"))
            }
            val now = System.currentTimeMillis()
            val directions =
                "Parking is behind the station, not in front. Take the second exit, pass the bakery and turn left at the post " +
                    "office. The gate opens at nine and the machine only takes cards. If it is shut, ring the bell on the right. " +
                    "The footpath to the house starts at the far end, by the bus stop, and takes about five minutes."
            for ((state, readiness) in mapOf(
                "chat" to MirroringReadiness.SYNCED,
                "chat-failed" to MirroringReadiness.FAILED,
                "chat-off" to MirroringReadiness.STOPPED,
            )) {
                instrumentation.runOnMainSync {
                    val hops = relayHops(ConnectionStatus.Registered, null, readiness, PhoneResetStatus.NONE)
                    val chat = (activity as MainActivity).chat
                    chat.showTexts(
                        paired,
                        listOf(
                            PushedText("milk", "Milk, eggs, coffee", now - 3_000_000, synced = true),
                            PushedText("link", "https://example.com/recipes/42", now, browserId = "firefox-91c0"),
                        ),
                        listOf(
                            ReceivedText("parking", directions, "chromium-4f2a", now - 2_400_000),
                            ReceivedText("room", "Room 4, second floor", "chromium-4f2a", now - 1_800_000),
                        ),
                    )
                    val status = MirroringStatus(readiness, acceptedAt = now - 120_000)
                    chat.showStatus(mirroringHomeStatus(status, PhoneResetStatus.NONE), hops)
                    activity.findViewById<View>(R.id.chat_box).visibility =
                        if (readiness == MirroringReadiness.STOPPED) View.GONE else View.VISIBLE
                }
                instrumentation.waitForIdleSync()
                SystemClock.sleep(600)
                save(instrumentation.uiAutomation.takeScreenshot(), File(context.filesDir, "home-$state-$name.png"))
            }
            instrumentation.runOnMainSync {
                val failed = mirroringHomeStatus(MirroringStatus(MirroringReadiness.FAILED), PhoneResetStatus.NONE)
                val hops = relayHops(ConnectionStatus.Registered, null, MirroringReadiness.FAILED, PhoneResetStatus.NONE)
                (activity as MainActivity).chat.showStatus(failed, hops)
                activity.chat.field.run {
                    setText("Milk, eggs, coffee and the parcel from the post office")
                    requestFocus()
                    context.getSystemService(InputMethodManager::class.java).showSoftInput(this, 0)
                }
                activity.findViewById<View>(R.id.chat_box).visibility = View.VISIBLE
            }
            SystemClock.sleep(1500)
            save(instrumentation.uiAutomation.takeScreenshot(), File(context.filesDir, "home-typing-$name.png"))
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
