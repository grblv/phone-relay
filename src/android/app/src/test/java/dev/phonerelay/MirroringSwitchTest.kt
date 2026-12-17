package dev.phonerelay

import android.os.Looper
import android.widget.TextView
import androidx.work.Configuration
import androidx.work.WorkManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Alone in its class: the runtime is process-wide, and using the switch can't be undone there. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MirroringSwitchTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun theSwitchStartsOnAndStaysOffOnceTheOwnerTurnsItOff() {
        WorkManager.initialize(context, Configuration.Builder().build())
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val controller = Robolectric.buildActivity(MirroringActivity::class.java).setup()
        try {
            shadowOf(Looper.getMainLooper()).idle()
            val activity = controller.get()
            val master = activity.findViewById<SettingItem>(R.id.mirroring_master)
            val card = activity.findViewById<StatusCard>(R.id.mirroring_status)
            assertTrue(master.isChecked)
            assertEquals("Pair a browser", card.findViewById<TextView>(R.id.status_headline).text.toString())

            assertTrue(master.performClick())
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(master.isChecked)
            assertFalse(MirroringRuntime.get(context).platform.undecided)
            controller.recreate()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(controller.get().findViewById<SettingItem>(R.id.mirroring_master).isChecked)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
