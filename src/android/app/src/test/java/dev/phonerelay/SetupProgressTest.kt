package dev.phonerelay

import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.Button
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

/** One test: the mirroring runtime and reset are process-wide and keep the first test's application. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SetupProgressTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun reopeningTheAppContinuesAtTheFirstUnfinishedStepUntilSetupEnds() {
        WorkManager.initialize(context, Configuration.Builder().build())
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        saveIdentity(context, enrolled = true)
        val platform = MirroringRuntime.get(context).platform

        // Set up before the guide existed, or finished: the home screen.
        val home = Robolectric.buildActivity(MainActivity::class.java).create()
        assertFalse(home.get().isFinishing)
        home.destroy()

        platform.settingUp = true
        val opened = Robolectric.buildActivity(MainActivity::class.java).create()
        assertEquals(SetupActivity::class.java.name, shadowOf(opened.get()).nextStartedActivity.component!!.className)
        opened.destroy()

        val pairing = Robolectric.buildActivity(SetupActivity::class.java).setup()
        waitFor("step 2") { pairing.get().said(R.id.setup_title) == "Pair a browser" }
        assertEquals("Step 2 of 5", pairing.get().said(R.id.setup_count))
        assertTrue(pairing.get().said(R.id.setup_text).contains("https://skylab.example.ts.net"))
        pairing.pause().stop().destroy()

        // Mirroring saw the paired browser and turned itself on.
        context.getSharedPreferences("notification-mirroring", Context.MODE_PRIVATE).edit().putBoolean("enabled", true).commit()
        val paired = Robolectric.buildActivity(SetupActivity::class.java).setup()
        var next: Intent? = null
        waitFor("step 3") { shadowOf(paired.get()).nextStartedActivity?.also { next = it } != null }
        assertEquals(MirroringAppsActivity::class.java.name, next!!.component!!.className)
        paired.pause().stop().destroy()

        val apps = Robolectric.buildActivity(MirroringAppsActivity::class.java, next).setup()
        val go = apps.get().findViewById<Button>(R.id.mirroring_apps_continue)
        waitFor("the app list") { go.isEnabled }
        assertEquals("Step 3 of 5", apps.get().findViewById<TextView>(R.id.mirroring_apps_step).text.toString())
        assertFalse("looking at the list is not a choice", platform.appsReviewed)
        go.performClick()
        assertTrue(platform.appsReviewed)
        assertEquals(SetupActivity::class.java.name, shadowOf(apps.get()).nextStartedActivity.component!!.className)
        apps.pause().stop().destroy()

        val access = Robolectric.buildActivity(SetupActivity::class.java).setup()
        waitFor("step 4") { access.get().said(R.id.setup_title) == "Allow notification access" }
        assertEquals("Open notification access", access.get().said(R.id.setup_primary))
        access.get().onBackPressedDispatcher.onBackPressed()
        assertEquals(MirroringAppsActivity::class.java.name, shadowOf(access.get()).nextStartedActivity.component!!.className)
        access.pause().stop().destroy()

        // Adding a browser later is the same step alone.
        platform.settingUp = false
        val another = Robolectric.buildActivity(SetupActivity::class.java, SetupActivity.pairBrowser(context)).setup()
        waitFor("the browser step") { another.get().said(R.id.setup_title) == "Pair a browser" }
        assertEquals(View.GONE, another.get().findViewById<View>(R.id.setup_count).visibility)
        another.pause().stop().destroy()
    }
}
