package dev.phonerelay

import android.Manifest
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.work.Configuration
import androidx.work.WorkManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/** A new install. Camera/lifecycle boundary only; no claim about a real camera, enrollment, or Keystore. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SetupScreenTest {
    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        try {
            WorkManager.getInstance(context)
        } catch (_: IllegalStateException) {
            WorkManager.initialize(context, Configuration.Builder().build())
        }
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
    }

    private fun withGuide(block: (SetupActivity, ActivityController<SetupActivity>) -> Unit) {
        val controller = Robolectric.buildActivity(SetupActivity::class.java).setup()
        try {
            waitFor("step 1") { controller.get().said(R.id.setup_title) == "Connect to your receiver" }
            block(controller.get(), controller)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun SetupActivity.shown(id: Int) = findViewById<View>(id).visibility == View.VISIBLE

    @Test
    fun aNewInstallOpensTheGuideInsteadOfTheHomeScreen() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        assertTrue(controller.get().isFinishing)
        assertEquals(SetupActivity::class.java.name, shadowOf(controller.get()).nextStartedActivity.component!!.className)
        controller.destroy()
    }

    @Test
    fun theFirstStepSaysWhereTheCodeIsAndOffersOneButton() =
        withGuide { guide, _ ->
            assertTrue(guide.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            assertEquals("Step 1 of 5", guide.said(R.id.setup_count))
            assertEquals("Scan the enrollment code from your receiver. A code lasts ten minutes.", guide.said(R.id.setup_text))
            assertEquals("Scan code", guide.said(R.id.setup_primary))
            assertFalse(guide.shown(R.id.setup_secondary))
            assertFalse(guide.shown(R.id.setup_problem))
        }

    @Test
    fun scanningShowsOnlyTheCameraAndLeavingTheScreenClosesIt() =
        withGuide { guide, controller ->
            shadowOf(guide.application).grantPermissions(Manifest.permission.CAMERA)
            guide.findViewById<Button>(R.id.setup_primary).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(guide.shown(R.id.setup_camera))
            assertFalse(guide.shown(R.id.setup_primary))
            controller.pause()
            assertFalse(guide.shown(R.id.setup_camera))
            controller.resume()
            waitFor("the scan button") { guide.shown(R.id.setup_primary) }
        }
}

internal fun SetupActivity.said(id: Int) = findViewById<TextView>(id).text.toString()

/** Storage and network run off the main thread. */
internal fun waitFor(
    what: String,
    ready: () -> Boolean,
) {
    val deadline = System.nanoTime() + 20_000_000_000
    while (!ready()) {
        check(System.nanoTime() < deadline) { "Timed out waiting for $what" }
        Thread.sleep(10)
        shadowOf(Looper.getMainLooper()).idle()
    }
}
