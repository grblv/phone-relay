package dev.phonerelay

import android.app.Activity
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.work.Configuration
import androidx.work.WorkManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MirroringScreenTest {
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

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun sheetReason(): String {
        idle()
        val sheet = ShadowDialog.getLatestDialog() as BottomSheetDialog
        val reason = sheet.findViewById<TextView>(R.id.status_details_reason)!!.text.toString()
        sheet.dismiss()
        return reason
    }

    private fun <T : Activity> withScreen(
        screen: Class<T>,
        test: (T) -> Unit,
    ) {
        val controller = Robolectric.buildActivity(screen).setup()
        try {
            idle()
            test(controller.get())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun theMirroringScreenLeadsWithTheSharedStatusCard() =
        withScreen(MirroringActivity::class.java) { activity ->
            val card = activity.findViewById<StatusCard>(R.id.mirroring_status)
            assertEquals(
                activity.getString(R.string.home_mirroring_pair),
                card.findViewById<TextView>(R.id.status_headline).text.toString(),
            )
            assertEquals(activity.getString(R.string.status_tone_action), ViewCompat.getStateDescription(card).toString())
            val content = card.parent as android.view.ViewGroup
            // The settings sit on a panel below the card.
            var settings: View = activity.findViewById(R.id.mirroring_master)
            while (settings.parent != content) settings = settings.parent as View
            assertTrue(content.indexOfChild(card) < content.indexOfChild(settings))
        }

    @Test
    fun eachSettingHasAOneLineSubtitleAndItsFullExplanationInADetailsSheet() =
        withScreen(MirroringActivity::class.java) { activity ->
            val settings =
                mapOf(
                    R.id.mirroring_master to R.string.mirroring_guidance,
                    R.id.mirroring_skip_silent to R.string.mirroring_skip_silent_guidance,
                    R.id.mirroring_unlocked_only to R.string.mirroring_unlocked_only_guidance,
                    R.id.mirroring_test to R.string.mirroring_test_guidance,
                )
            for ((id, explanation) in settings) {
                val setting = activity.findViewById<SettingItem>(id)
                val subtitle = setting.findViewById<TextView>(R.id.setting_subtitle)
                assertTrue(subtitle.text.length in 1..80)
                // One short line of text; it may wrap once on a narrow screen rather than being cut off.
                assertEquals(2, subtitle.maxLines)
                assertTrue(setting.findViewById<View>(R.id.setting_info).performClick())
                assertEquals(activity.getString(explanation), sheetReason())
            }
        }

    @Test
    fun switchesUseTheAccentOnAndNeutralsOff() =
        withScreen(MirroringActivity::class.java) { activity ->
            val switch =
                activity.findViewById<SettingItem>(R.id.mirroring_skip_silent)
                    .findViewById<MaterialSwitch>(R.id.setting_switch)
            val track = switch.trackTintList!!
            val off = intArrayOf(android.R.attr.state_enabled)
            val on = intArrayOf(android.R.attr.state_enabled, android.R.attr.state_checked)
            assertEquals(activity.getColor(R.color.relay_well), track.getColorForState(off, 0))
            assertEquals(activity.getColor(R.color.relay_accent), track.getColorForState(on, 0))
            // The thumb of an unchecked switch must stand out from its track.
            assertEquals(activity.getColor(R.color.relay_muted), switch.thumbTintList!!.getColorForState(off, 0))
        }

    @Test
    fun tappingAToggleRowChangesTheStoredSetting() =
        withScreen(MirroringActivity::class.java) { activity ->
            val runtime = MirroringRuntime.get(context)
            val setting = activity.findViewById<SettingItem>(R.id.mirroring_skip_silent)
            val switch = setting.findViewById<CompoundButton>(R.id.setting_switch)
            val before = runtime.mirror.skipSilentNotifications
            assertEquals(before, switch.isChecked)
            try {
                assertTrue(setting.performClick())
                assertEquals(!before, runtime.mirror.skipSilentNotifications)
                assertEquals(!before, switch.isChecked)
            } finally {
                runtime.setSkipSilentNotifications(before)
            }
        }

    @Test
    fun recreatingTheScreenKeepsEachStoredSetting() {
        val runtime = MirroringRuntime.get(context)
        val before = runtime.mirror.skipSilentNotifications
        runtime.setSkipSilentNotifications(true)
        val controller = Robolectric.buildActivity(MirroringActivity::class.java).setup()
        try {
            idle()
            controller.recreate()
            idle()
            assertTrue(runtime.mirror.skipSilentNotifications)
            val setting = controller.get().findViewById<SettingItem>(R.id.mirroring_skip_silent)
            assertTrue(setting.isChecked)
        } finally {
            controller.pause().stop().destroy()
            runtime.setSkipSilentNotifications(before)
        }
    }

    @Test
    fun theSetupRowsOpenTheirScreens() =
        withScreen(MirroringActivity::class.java) { activity ->
            val targets =
                mapOf(
                    R.id.mirroring_pair to SetupActivity::class.java.name,
                    R.id.mirroring_browsers to PairedBrowsersActivity::class.java.name,
                    R.id.mirroring_apps to MirroringAppsActivity::class.java.name,
                    R.id.mirroring_phone to PhoneConnectionActivity::class.java.name,
                )
            for ((id, target) in targets) {
                assertTrue(activity.findViewById<SettingItem>(id).performClick())
                assertEquals(target, shadowOf(activity).nextStartedActivity.component!!.className)
            }
            val access = activity.findViewById<SettingItem>(R.id.mirroring_access)
            assertEquals(
                activity.getString(R.string.mirroring_access_off),
                access.findViewById<TextView>(R.id.setting_subtitle).text.toString(),
            )
            assertTrue(access.performClick())
            assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        }

    @Test
    fun theAppsRowCountsMutedAppsAlsoWhenABrowserMutesOneMeanwhile() =
        withScreen(MirroringActivity::class.java) { activity ->
            val runtime = MirroringRuntime.get(context)
            val apps = listOf("com.example.a", "com.example.b", "com.example.c")

            fun subtitle(): String {
                idle()
                return activity.findViewById<View>(R.id.mirroring_apps).findViewById<TextView>(R.id.setting_subtitle).text.toString()
            }
            try {
                assertEquals("All apps selected", subtitle())
                runBlocking { runtime.mute(apps[0]) }
                assertEquals("1 app muted", subtitle())
                runBlocking { apps.forEach { runtime.mute(it) } }
                assertEquals("3 apps muted", subtitle())
            } finally {
                runtime.setAppsSelected(apps, true)
            }
        }

    @Test
    fun appSelectionShowsOneLineOfGuidanceAndEachAppAsASwitch() =
        withScreen(MirroringAppsActivity::class.java) { activity ->
            val guidance = activity.findViewById<TextView>(R.id.mirroring_apps_summary)
            assertEquals(activity.getString(R.string.mirroring_apps_summary), guidance.text.toString())
            assertTrue(activity.findViewById<View>(R.id.mirroring_apps_info).performClick())
            assertEquals(activity.getString(R.string.mirroring_apps_guidance), sheetReason())

            val list = activity.findViewById<ListView>(R.id.mirroring_apps_list)
            for (attempt in 1..200) {
                if (list.isEnabled && list.adapter != null) break
                idle()
                Thread.sleep(10)
            }
            val position = (0 until list.adapter.count).first { list.adapter.getItem(it).toString().endsWith("\n${context.packageName}") }
            // The runtime is process-wide, so read its own platform rather than this test's application.
            val platform = MirroringRuntime.get(context).platform
            assertFalse(context.packageName in platform.excludedPackages)
            val row = list.adapter.getView(position, null, list)
            assertTrue(row.findViewById<CompoundButton>(R.id.setting_switch).isChecked)
            try {
                list.performItemClick(row, position, list.adapter.getItemId(position))
                assertTrue(context.packageName in platform.excludedPackages)
                assertFalse(list.adapter.getView(position, null, list).findViewById<CompoundButton>(R.id.setting_switch).isChecked)
            } finally {
                MirroringRuntime.get(context).setAppSelected(context.packageName, true)
            }
        }

    @Test
    fun appSelectionSearchesAndSelectsOrDeselectsOnlyTheShownApps() {
        val synthetic = mapOf("com.example.camera" to "Camera", "com.example.calendar" to "Calendar", "com.example.maps" to "Maps")
        for ((name, label) in synthetic) {
            shadowOf(context.packageManager).installPackage(
                PackageInfo().apply {
                    packageName = name
                    applicationInfo =
                        ApplicationInfo().apply {
                            packageName = name
                            nonLocalizedLabel = label
                        }
                },
            )
        }
        shadowOf(context.packageManager).setApplicationIcon("com.example.camera", ColorDrawable(Color.GREEN))
        val runtime = MirroringRuntime.get(context)
        withScreen(MirroringAppsActivity::class.java) { activity ->
            val list = activity.findViewById<ListView>(R.id.mirroring_apps_list)
            val select = activity.findViewById<Button>(R.id.mirroring_apps_select_all)
            val deselect = activity.findViewById<Button>(R.id.mirroring_apps_deselect_all)

            fun await(condition: () -> Boolean) {
                for (attempt in 1..200) {
                    if (condition()) return
                    idle()
                    Thread.sleep(10)
                }
            }

            fun shown() = (0 until list.adapter.count).map { list.adapter.getItem(it).toString().substringBefore('\n') }

            fun checked(name: String) =
                list.adapter.getView(shown().indexOf(name), null, list).findViewById<CompoundButton>(R.id.setting_switch).isChecked
            await { list.isEnabled && list.adapter != null && list.adapter.count > synthetic.size }
            try {
                assertEquals(activity.getString(R.string.mirroring_apps_select_all), select.text.toString())
                activity.findViewById<EditText>(R.id.mirroring_apps_search).setText(" CA")
                idle()
                assertEquals(listOf("Calendar", "Camera"), shown())
                assertEquals(activity.getString(R.string.mirroring_apps_deselect_matches), deselect.text.toString())

                assertTrue(deselect.performClick())
                idle()
                assertEquals(setOf("com.example.camera", "com.example.calendar"), runtime.platform.excludedPackages)
                assertFalse(checked("Camera"))

                activity.findViewById<EditText>(R.id.mirroring_apps_search).setText("")
                idle()
                assertTrue(shown().containsAll(synthetic.values))
                assertTrue(checked("Maps"))
                assertFalse(checked("Calendar"))
                assertTrue(select.performClick())
                idle()
                assertEquals(emptySet<String>(), runtime.platform.excludedPackages)
                assertTrue(checked("Calendar"))

                // A browser mutes an app while the owner is searching.
                activity.findViewById<EditText>(R.id.mirroring_apps_search).setText(" CA")
                idle()
                val adapter = list.adapter
                runBlocking { runtime.mute("com.example.camera") }
                idle()
                assertFalse(checked("Camera"))
                assertTrue(checked("Calendar"))
                // The same rows, so the list keeps its place.
                assertSame(adapter, list.adapter)
                assertEquals(listOf("Calendar", "Camera"), shown())
                runtime.setAppSelected("com.example.camera", true)
                activity.findViewById<EditText>(R.id.mirroring_apps_search).setText("")
                idle()

                // And while the owner has scrolled down.
                list.layoutParams = list.layoutParams.apply { height = 1 }.also { (it as? LinearLayout.LayoutParams)?.weight = 0f }
                idle()
                list.setSelection(2)
                idle()
                assertEquals(2, list.firstVisiblePosition)
                runBlocking { runtime.mute("com.example.camera") }
                idle()
                assertFalse(checked("Camera"))
                assertEquals(2, list.firstVisiblePosition)
                runtime.setAppSelected("com.example.camera", true)

                // A row shows its app's icon once it has loaded off the main thread, and none if the app has none.
                fun icon(name: String) = list.adapter.getView(shown().indexOf(name), null, list).findViewById<ImageView>(R.id.app_icon)
                icon("Camera")
                icon("Maps")
                await { icon("Camera").drawable != null }
                assertNotNull(icon("Camera").drawable)
                assertNull(icon("Maps").drawable)
            } finally {
                runtime.setAppsSelected(synthetic.keys + context.packageName, true)
            }
        }
    }
}
