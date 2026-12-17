package dev.phonerelay

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.widget.ListView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Controlled inventory/preferences checks only; never grants access or reads notification content. */
class AppSelectionTest {
    @Test
    fun pickerExclusionSurvivesAppProcessRestart() {
        val phase = InstrumentationRegistry.getArguments().getString("disposablePickerPhase")
        assumeTrue(phase == "exclude" || phase == "restore")
        check(Build.HARDWARE == "ranchu")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val platform = AndroidMirroringPlatform(context)
        check(!platform.enabled && PairingIdentityStore(context).read() == null && !platform.hasAccess())
        val fixture = instrumentation.context.packageName
        val activity =
            instrumentation.startActivitySync(
                Intent(context, MirroringAppsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        try {
            val list = activity.findViewById<ListView>(R.id.mirroring_apps_list)
            var position = -1

            fun awaitChecked(checked: Boolean) {
                val deadline = SystemClock.elapsedRealtime() + 10_000
                do {
                    var matches = false
                    instrumentation.runOnMainSync {
                        val adapter = list.adapter
                        if (list.isEnabled && adapter != null) {
                            position = (0 until adapter.count).firstOrNull { adapter.getItem(it).toString().endsWith("\n$fixture") } ?: -1
                            matches = position >= 0 && list.isItemChecked(position) == checked
                        }
                    }
                    if (matches) return
                    SystemClock.sleep(50)
                } while (SystemClock.elapsedRealtime() < deadline)
                throw AssertionError("Picker didn't show the non-launcher fixture with checked=$checked")
            }

            val originallyChecked = phase == "exclude"
            awaitChecked(originallyChecked)
            instrumentation.runOnMainSync { list.setSelection(position) }
            instrumentation.waitForIdleSync()
            val location = IntArray(2)
            instrumentation.runOnMainSync {
                val row = checkNotNull(list.getChildAt(position - list.firstVisiblePosition))
                row.getLocationOnScreen(location)
                location[0] += row.width / 2
                location[1] += row.height / 2
            }
            ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand("input tap ${location[0]} ${location[1]}"),
            ).use { it.readBytes() }
            awaitChecked(!originallyChecked)
            assertEquals(!originallyChecked, fixture !in platform.excludedPackages)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun completeCurrentProfileInventoryIncludesTheNonLauncherTestApkAndOwnApp() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val fixture = instrumentation.context.packageName
        assertNull(context.packageManager.getLaunchIntentForPackage(fixture))
        if (Build.VERSION.SDK_INT >= 30) {
            assertEquals(
                PackageManager.PERMISSION_GRANTED,
                context.packageManager.checkPermission(Manifest.permission.QUERY_ALL_PACKAGES, context.packageName),
            )
        }
        val platform = AndroidMirroringPlatform(context)
        val expected = context.packageManager.getInstalledApplications(0).map { it.packageName }.toSet()
        val actual = NotificationMirroring(platform).appSelection().map { it.packageName }.toSet()
        assertTrue(actual.contains(fixture))
        assertTrue(actual.contains(context.packageName))
        assertEquals(expected, actual)
    }

    @Test
    fun exclusionsSurviveNewAndroidAdapterAndServiceInstancesAndUnseenPackagesDefaultToSelected() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val fixture = instrumentation.context.packageName
        val settings = context.getSharedPreferences("notification-mirroring", Context.MODE_PRIVATE)
        val original = settings.getStringSet("excluded-packages", emptySet())!!.toSet()
        try {
            settings.edit().remove("excluded-packages").commit()
            val mirror = NotificationMirroring(AndroidMirroringPlatform(context))
            assertTrue(mirror.appSelection().all { it.selected })
            mirror.setAppSelected(fixture, false)
            mirror.setAppSelected(context.packageName, false)
            // Flush the same preferences file before recreating both public boundaries.
            assertTrue(settings.edit().commit())
            val recreated = NotificationMirroring(AndroidMirroringPlatform(context.createPackageContext(context.packageName, 0)))
            assertFalse(recreated.appSelection().single { it.packageName == fixture }.selected)
            assertFalse(recreated.appSelection().single { it.packageName == context.packageName }.selected)
            assertTrue(recreated.appSelection().filter { it.packageName !in setOf(fixture, context.packageName) }.all { it.selected })
            recreated.setAppSelected(context.packageName, true)
            assertTrue(recreated.appSelection().single { it.packageName == context.packageName }.selected)
        } finally {
            settings.edit().putStringSet("excluded-packages", original).commit()
        }
    }
}
