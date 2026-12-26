package dev.phonerelay

import android.app.Activity
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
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
import kotlinx.coroutines.sync.Mutex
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
import org.robolectric.android.controller.ActivityController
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

    private fun install(
        name: String,
        label: CharSequence,
    ) = shadowOf(context.packageManager).installPackage(
        PackageInfo().apply {
            packageName = name
            applicationInfo =
                ApplicationInfo().apply {
                    packageName = name
                    nonLocalizedLabel = label
                }
        },
    )

    private fun MirroringActivity.appsSubtitle() =
        findViewById<View>(R.id.mirroring_apps).findViewById<TextView>(R.id.setting_subtitle).text.toString()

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
    fun theScreenIsTitledSettings() =
        withScreen(MirroringActivity::class.java) { activity ->
            assertEquals("Settings", activity.findViewById<TextView>(R.id.mirroring_heading).text.toString())
        }

    @Test
    fun theSettingsShowACardOnlyForAProblemOrAnUnfinishedCleanupOrReset() =
        withScreen(MirroringActivity::class.java) { activity ->
            val card = activity.findViewById<View>(R.id.mirroring_status)
            val quiet =
                setOf(
                    MirroringReadiness.SYNCED,
                    MirroringReadiness.AWAITING_SYNC,
                    MirroringReadiness.AWAITING_LISTENER,
                    MirroringReadiness.UNLOCK_REQUIRED,
                    MirroringReadiness.RECIPIENT_CHANGE_PENDING,
                    MirroringReadiness.AWAITING_BROWSER,
                    MirroringReadiness.RESETTING,
                )

            fun cardAfterASync(
                status: MirroringStatus,
                reset: PhoneResetStatus = PhoneResetStatus.NONE,
            ): Boolean {
                activity.showStatus(MirroringStatus(MirroringReadiness.SYNCED), PhoneResetStatus.NONE)
                activity.showStatus(status, reset)
                return card.isShown
            }
            for (readiness in MirroringReadiness.entries) {
                val status = MirroringStatus(readiness, cleanupPending = readiness == MirroringReadiness.CLEANUP_PENDING)
                assertEquals("$readiness", readiness !in quiet, cardAfterASync(status))
            }
            assertTrue(cardAfterASync(MirroringStatus(MirroringReadiness.UNLOCK_REQUIRED, cleanupPending = true)))
            assertTrue(cardAfterASync(MirroringStatus(MirroringReadiness.RESETTING), PhoneResetStatus.PENDING))
        }

    @Test
    fun aCardStaysWhileItsProblemIsRetriedSoTheSettingsDoNotJump() =
        withScreen(MirroringActivity::class.java) { activity ->
            val card = activity.findViewById<View>(R.id.mirroring_status)

            fun cardAt(readiness: MirroringReadiness): Boolean {
                activity.showStatus(MirroringStatus(readiness), PhoneResetStatus.NONE)
                return card.isShown
            }
            assertTrue(cardAt(MirroringReadiness.FAILED))
            assertTrue(cardAt(MirroringReadiness.AWAITING_SYNC))
            assertEquals("Syncing…", card.findViewById<TextView>(R.id.status_headline).text.toString())
            assertFalse(cardAt(MirroringReadiness.SYNCED))
            assertFalse(cardAt(MirroringReadiness.AWAITING_SYNC))
        }

    /** Runs [test] with a runtime of this test's own application, which gets its package broadcasts and notification access. */
    private fun withOwnRuntime(test: (MirroringRuntime) -> Unit) {
        val instance = MirroringRuntime::class.java.getDeclaredField("instance").apply { isAccessible = true }
        val shared = instance.get(null)
        instance.set(null, null)
        try {
            test(MirroringRuntime.get(context))
        } finally {
            instance.set(null, shared)
        }
    }

    /** The settings during a sync that doesn't end: no other pass gets the lock. */
    private fun whileSyncing(test: (ActivityController<MirroringActivity>) -> Unit) =
        withOwnRuntime { runtime ->
            fun allow(listener: String) = Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", listener)
            allow("${context.packageName}/dev.phonerelay.MirroringNotificationListener")
            val mutex = NotificationMirroring::class.java.getDeclaredField("mutex").apply { isAccessible = true }
            val passes = mutex.get(runtime.mirror) as Mutex
            assertTrue(passes.tryLock())
            runtime.setEnabled(true)
            val controller = Robolectric.buildActivity(MirroringActivity::class.java).setup()
            try {
                idle()
                test(controller)
            } finally {
                controller.pause().stop().destroy()
                runtime.setEnabled(false)
                passes.unlock()
                allow("")
                // AndroidX keeps the last list it read for the next test.
                assertFalse(runtime.platform.hasAccess())
            }
        }

    private val MirroringActivity.syncRow get() = findViewById<View>(R.id.mirroring_sync)
    private val MirroringActivity.syncSubtitle get() = syncRow.findViewById<TextView>(R.id.setting_subtitle)
    private val MirroringActivity.syncIcon get() = syncSubtitle.compoundDrawablesRelative[0]?.let { shadowOf(it).createdFromResId }

    private fun MirroringActivity.syncTextAt(
        readiness: MirroringReadiness,
        acceptedAt: Long? = null,
    ): String {
        showStatus(MirroringStatus(readiness, acceptedAt), PhoneResetStatus.NONE)
        return syncSubtitle.text.toString()
    }

    private val syncDescription = "Sends the current notifications again"

    @Test
    fun syncNowReportsThatSyncInItsOwnRowAndSpeaksIt() =
        whileSyncing { controller ->
            val activity = controller.get()
            assertEquals(syncDescription, activity.syncTextAt(MirroringReadiness.SYNCED))
            assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, activity.syncSubtitle.accessibilityLiveRegion)

            assertTrue(activity.syncRow.performClick())
            assertEquals("Syncing…", activity.syncSubtitle.text.toString())
            assertEquals(R.drawable.ic_loading, activity.syncIcon)
            assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, activity.syncSubtitle.accessibilityLiveRegion)
            // Without the time: a sync that found nothing new keeps the earlier one.
            assertEquals("Synced", activity.syncTextAt(MirroringReadiness.SYNCED, acceptedAt = 1_000))
            assertNull(activity.syncIcon)
            // A later sync is not the one asked for.
            assertEquals("Synced", activity.syncTextAt(MirroringReadiness.AWAITING_SYNC))
        }

    @Test
    fun aFailedSyncNowIsReportedOnTheCardAndALaterSyncIsNotItsAnswer() =
        whileSyncing { controller ->
            val activity = controller.get()
            val card = activity.findViewById<View>(R.id.mirroring_status)
            activity.syncTextAt(MirroringReadiness.SYNCED)
            assertTrue(activity.syncRow.performClick())
            assertEquals(syncDescription, activity.syncTextAt(MirroringReadiness.FAILED))
            assertTrue(card.isShown)
            assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, activity.syncSubtitle.accessibilityLiveRegion)
            assertEquals(syncDescription, activity.syncTextAt(MirroringReadiness.SYNCED))

            // Asked for while the card is there, the sync shows on the card, and its success in the row.
            activity.syncTextAt(MirroringReadiness.FAILED)
            assertTrue(activity.syncRow.performClick())
            assertTrue(card.isShown)
            assertEquals("Syncing…", card.findViewById<TextView>(R.id.status_headline).text.toString())
            assertEquals(syncDescription, activity.syncSubtitle.text.toString())
            assertEquals("Synced", activity.syncTextAt(MirroringReadiness.SYNCED))
            assertFalse(card.isShown)
        }

    @Test
    fun settingsThatAndroidClosedAndRestoredDoNotReportAnEarlierSyncNow() =
        whileSyncing { controller ->
            controller.get().syncTextAt(MirroringReadiness.SYNCED)
            assertTrue(controller.get().syncRow.performClick())
            // Android 8 saves the state before it stops the screen.
            val state = Bundle()
            controller.saveInstanceState(state)
            val restored = Robolectric.buildActivity(MirroringActivity::class.java).setup(state)
            try {
                idle()
                assertEquals(syncDescription, restored.get().syncSubtitle.text.toString())
            } finally {
                restored.pause().stop().destroy()
            }
        }

    @Test
    fun rotatingThePhoneKeepsTheSyncRequestAndLeavingTheSettingsClearsIt() =
        whileSyncing { controller ->
            controller.get().syncTextAt(MirroringReadiness.SYNCED)
            assertTrue(controller.get().syncRow.performClick())
            controller.recreate()
            idle()
            assertEquals("Syncing…", controller.get().syncSubtitle.text.toString())

            controller.pause().stop()
            assertEquals(syncDescription, controller.get().syncSubtitle.text.toString())
            controller.start().resume()
            idle()
            assertEquals(syncDescription, controller.get().syncSubtitle.text.toString())
        }

    @Test
    fun anUnpairedPhoneShowsItsCardAboveTheSettings() =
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
            apps.forEach { install(it, it) }

            fun awaitSubtitle(expected: String) = waitFor(expected) { activity.appsSubtitle() == expected }
            try {
                awaitSubtitle("All apps selected")
                runBlocking { runtime.mute(apps[0]) }
                awaitSubtitle("1 app muted")
                runBlocking { apps.forEach { runtime.mute(it) } }
                awaitSubtitle("3 apps muted")
            } finally {
                runtime.setAppsSelected(apps, true)
            }
        }

    @Test
    fun theAppsRowLeavesOutMutedAppsThatAreNoLongerInstalled() {
        val runtime = MirroringRuntime.get(context)
        val apps = listOf("com.example.a", "com.example.gone")
        install(apps[0], "A")
        runtime.setAppsSelected(apps, false)
        try {
            withScreen(MirroringActivity::class.java) { activity ->
                waitFor("the muted apps") { activity.appsSubtitle() == "1 app muted" }
            }
        } finally {
            runtime.setAppsSelected(apps, true)
        }
    }

    @Test
    fun mutedAppsLeadTheListAndAppsKeepTheirPlaceUntilTheScreenIsOpenedAgain() {
        val names = listOf("Alpha", "Bravo", "Charlie", "Delta", "Echo")
        names.forEach { install("com.example.$it", it) }
        val runtime = MirroringRuntime.get(context)

        fun MirroringAppsActivity.names(): List<String> {
            val list = findViewById<ListView>(R.id.mirroring_apps_list)
            waitFor("the app list") { list.isEnabled }
            return (0 until list.adapter.count).map { list.adapter.getItem(it).toString().substringBefore('\n') }.filter { it in names }
        }
        runtime.setAppSelected("com.example.Delta", false)
        val screen = Robolectric.buildActivity(MirroringAppsActivity::class.java).setup()
        try {
            val opened = listOf("Delta", "Alpha", "Bravo", "Charlie", "Echo")
            assertEquals(opened, screen.get().names())
            runtime.setAppSelected("com.example.Charlie", false)
            runtime.setAppSelected("com.example.Delta", true)
            screen.pause().resume()
            assertEquals(opened, screen.get().names())
            screen.recreate()
            assertEquals(opened, screen.get().names())
            withScreen(MirroringAppsActivity::class.java) { again ->
                assertEquals(listOf("Charlie", "Alpha", "Bravo", "Delta", "Echo"), again.names())
            }
        } finally {
            screen.pause().stop().destroy()
            runtime.setAppsSelected(names.map { "com.example.$it" }, true)
        }
    }

    @Test
    fun theAppsRowFollowsAnUninstallWhileTheSettingsAreOpen() =
        withOwnRuntime { runtime ->
            val apps = listOf("com.example.a", "com.example.b")
            apps.forEach { install(it, it) }
            runtime.setAppsSelected(apps, false)
            withScreen(MirroringActivity::class.java) { activity ->
                waitFor("both apps") { activity.appsSubtitle() == "2 apps muted" }
                shadowOf(context.packageManager).deletePackage(apps[0])
                context.sendBroadcast(Intent(Intent.ACTION_PACKAGE_REMOVED, Uri.parse("package:${apps[0]}")))
                waitFor("the app that is left") { activity.appsSubtitle() == "1 app muted" }
            }
        }

    @Test
    fun theAppsRowHasItsFullHeightBeforeTheAppsAreCounted() =
        withScreen(MirroringActivity::class.java) { activity ->
            val row = activity.layoutInflater.inflate(R.layout.activity_mirroring, null).findViewById<View>(R.id.mirroring_apps)
            assertEquals(View.VISIBLE, row.findViewById<View>(R.id.setting_subtitle).visibility)
        }

    @Test
    fun selectAppsShowsThatItLoadsInTheListsPlace() {
        val controller = Robolectric.buildActivity(MirroringAppsActivity::class.java)

        fun shown() = listOf(R.id.mirroring_apps_busy, R.id.mirroring_apps_list).map { controller.get().findViewById<View>(it).visibility }
        try {
            whileBackgroundWaits {
                controller.create().start().postCreate(null).resume()
                assertEquals(listOf(View.VISIBLE, View.GONE), shown())
                val busy = controller.get().findViewById<ImageView>(R.id.mirroring_apps_busy)
                assertEquals(R.drawable.ic_loading, shadowOf(busy.drawable).createdFromResId)
            }
            waitFor("the apps") { shown() == listOf(View.GONE, View.VISIBLE) }
            // Coming back reads the apps again, behind the list that is already there.
            whileBackgroundWaits {
                controller.pause().resume()
                idle()
                assertEquals(listOf(View.GONE, View.VISIBLE), shown())
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun searchingAfterTheAppsCouldNotLoadDoesNotLookLikeLoading() {
        val unreadable =
            object : CharSequence by "Unreadable" {
                override fun toString(): String = error("Synthetic failure")
            }
        install("dev.example.unreadable", unreadable)
        withScreen(MirroringAppsActivity::class.java) { activity ->
            val status = activity.findViewById<TextView>(R.id.mirroring_apps_status)
            val failed = activity.getString(R.string.mirroring_apps_failed)
            waitFor("the failure") { status.text.toString() == failed }
            activity.findViewById<EditText>(R.id.mirroring_apps_search).setText("ca")
            assertEquals(View.GONE, activity.findViewById<View>(R.id.mirroring_apps_busy).visibility)
            assertEquals(failed, status.text.toString())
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
        for ((name, label) in synthetic) install(name, label)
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
