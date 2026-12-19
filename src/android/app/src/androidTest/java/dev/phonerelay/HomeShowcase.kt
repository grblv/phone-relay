package dev.phonerelay

import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.view.View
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
                    activity.findViewById<View>(R.id.home_push_text_section).visibility = View.VISIBLE
                    // The field shows unless pushing can't work; without a paired browser it would always be hidden.
                    val field = if (status.readiness == MirroringReadiness.ACCESS_REQUIRED) View.GONE else View.VISIBLE
                    for (id in listOf(R.id.home_push_text_heading, R.id.push_text_input, R.id.push_text_action)) {
                        activity.findViewById<View>(id).visibility = field
                    }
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
    }

    private fun save(
        bitmap: Bitmap,
        file: File,
    ) {
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }
}
