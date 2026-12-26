package dev.phonerelay

import android.Manifest
import android.content.Intent
import android.graphics.Rect
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.work.Configuration
import androidx.work.WorkManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
            // A cancelled read still releases its lock on the main looper, which the next test replaces.
            repeat(10) {
                Thread.sleep(10)
                shadowOf(Looper.getMainLooper()).idle()
            }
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

    @Test
    fun cancelClosesTheCameraAndBringsTheStepBack() =
        withGuide { guide, _ ->
            shadowOf(guide.application).grantPermissions(Manifest.permission.CAMERA)
            assertFalse(guide.shown(R.id.setup_cancel))
            guide.findViewById<Button>(R.id.setup_primary).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(guide.shown(R.id.setup_picture))
            guide.findViewById<Button>(R.id.setup_cancel).performClick()
            assertFalse(guide.shown(R.id.setup_camera))
            assertFalse(guide.shown(R.id.setup_cancel))
            assertTrue(guide.shown(R.id.setup_primary))
            assertTrue(guide.shown(R.id.setup_picture))
        }

    @Test
    fun theWayToRestrictedSettingsOpensTheAppListOnAndroid13AndAppInfoOnNewerOnes() =
        withGuide { guide, _ ->
            fun opened(sdk: Int): Intent {
                guide.show(accessPage(cameBack = true, sdk = sdk))
                guide.findViewById<Button>(R.id.setup_secondary).performClick()
                return shadowOf(guide).nextStartedActivity
            }
            assertEquals(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS, opened(sdk = 33).action)
            val appInfo = opened(sdk = 34)
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, appInfo.action)
            assertEquals("package:${context.packageName}", appInfo.dataString)
        }

    @Test
    fun aScreenReaderHearsEachNewStep() =
        withGuide { guide, _ ->
            fun heard() = ViewCompat.getAccessibilityPaneTitle(guide.findViewById(R.id.setup_screen)).toString()
            assertEquals("Step 1 of 5: Connect to your receiver", heard())
            guide.show(accessPage(cameBack = false))
            assertEquals("Step 4 of 5: ${guide.said(R.id.setup_title)}", heard())
        }

    @Test
    @Config(qualifiers = "w320dp-h480dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun atTheLargestTextSizeOnASmallPhoneEveryPartOfAProblemCanBeReached() {
        RuntimeEnvironment.setFontScale(2f)
        withGuide { guide, _ ->
            guide.show(enrollPage(SetupStatus(SetupPhase.EMPTY), PhoneResetStatus.FAILED))
            shadowOf(Looper.getMainLooper()).idle()
            for (id in listOf(R.id.setup_title, R.id.setup_primary, R.id.setup_secondary)) {
                val view = guide.findViewById<View>(id)
                view.requestRectangleOnScreen(Rect(0, 0, view.width, view.height), true)
                shadowOf(Looper.getMainLooper()).idle()
                val visible = Rect()
                view.getGlobalVisibleRect(visible)
                val name = guide.resources.getResourceEntryName(id)
                assertTrue("$name: ${view.height}", view.height >= 48)
                assertEquals(name, view.height, visible.height())
            }
        }
    }

    @Test
    fun aProblemMovesNothingAboveItAndThePictureIsHiddenFromScreenReaders() =
        withGuide { guide, _ ->
            fun top(id: Int): Int {
                shadowOf(Looper.getMainLooper()).idle()
                return IntArray(2).also(guide.findViewById<View>(id)::getLocationInWindow)[1]
            }
            val places = listOf(R.id.setup_count, R.id.setup_picture, R.id.setup_title, R.id.setup_text)
            guide.show(enrollPage(SetupStatus(SetupPhase.EMPTY), PhoneResetStatus.NONE))
            val before = places.map(::top)
            val expired = SetupFailure(refusal = ScanRefusal.EXPIRED)
            guide.show(enrollPage(SetupStatus(SetupPhase.EMPTY, failure = expired), PhoneResetStatus.NONE))
            assertTrue(guide.shown(R.id.setup_problem))
            assertEquals(before, places.map(::top))
            assertTrue(top(R.id.setup_problem) < top(R.id.setup_primary))
            assertEquals(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                guide.findViewById<View>(R.id.setup_picture).importantForAccessibility,
            )
        }
}

internal fun SetupActivity.said(id: Int) = findViewById<TextView>(id).text.toString()

/**
 * Keeps new background work from starting until [look] is done, so a screen can be checked while it still waits. A slow
 * main thread would otherwise find the work finished already.
 */
internal fun whileBackgroundWaits(look: () -> Unit) {
    val threads = maxOf(64, Runtime.getRuntime().availableProcessors())
    val held = CountDownLatch(threads)
    val release = CountDownLatch(1)
    repeat(threads) {
        CoroutineScope(Dispatchers.IO).launch {
            held.countDown()
            release.await()
        }
    }
    try {
        check(held.await(20, TimeUnit.SECONDS)) { "Background work is still running" }
        look()
    } finally {
        release.countDown()
    }
}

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
