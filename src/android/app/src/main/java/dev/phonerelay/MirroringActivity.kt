package dev.phonerelay

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.activity.ComponentActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** **Settings**: a card for a problem or something unfinished, then each setting as a one-line row. */
class MirroringActivity : ComponentActivity() {
    private lateinit var runtime: MirroringRuntime
    private lateinit var master: SettingItem
    private lateinit var unlockedOnly: SettingItem
    private var unlockedOnlyRead: Job? = null
    private var syncAsked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        syncAsked = savedInstanceState?.getBoolean(SYNC_ASKED) == true
        setContentView(R.layout.activity_mirroring)
        findViewById<View>(R.id.mirroring_screen).padForSystemBars()
        runtime = MirroringRuntime.get(applicationContext)
        master =
            findViewById<SettingItem>(R.id.mirroring_master).apply {
                setChecked(runtime.platform.switchedOn)
                setDetails(StatusDetails(getString(R.string.mirroring_guidance)))
                setOnToggle { checked -> if (checked != runtime.platform.switchedOn) runtime.setEnabled(checked) }
            }
        findViewById<SettingItem>(R.id.mirroring_skip_silent).apply {
            setChecked(runtime.mirror.skipSilentNotifications)
            setDetails(StatusDetails(getString(R.string.mirroring_skip_silent_guidance)))
            setOnToggle(runtime::setSkipSilentNotifications)
        }
        unlockedOnly =
            findViewById<SettingItem>(R.id.mirroring_unlocked_only).apply {
                setChecked(runtime.platform.syncOnlyWhileUnlocked)
                setDetails(StatusDetails(getString(R.string.mirroring_unlocked_only_guidance)))
            }
        findViewById<SettingItem>(R.id.mirroring_access).setOnClickListener { run(HomeAction.OPEN_NOTIFICATION_ACCESS) }
        findViewById<SettingItem>(R.id.mirroring_pair).setOnClickListener { run(HomeAction.PAIR_BROWSER) }
        findViewById<SettingItem>(R.id.mirroring_browsers).setOnClickListener { run(HomeAction.REVIEW_BROWSERS) }
        findViewById<SettingItem>(R.id.mirroring_apps).setOnClickListener { run(HomeAction.SELECT_APPS) }
        findViewById<SettingItem>(R.id.mirroring_phone).setOnClickListener {
            startActivity(Intent(this, PhoneConnectionActivity::class.java))
        }
        syncRow().setOnClickListener {
            syncAsked = true
            run(HomeAction.SYNC_NOW)
            showStatus(runtime.mirror.status.value, AndroidPhoneSecurityReset.get(applicationContext).status.value)
        }
        findViewById<SettingItem>(R.id.mirroring_test).apply {
            setDetails(StatusDetails(getString(R.string.mirroring_test_guidance)))
            setOnClickListener { runtime.sendTestNotification() }
        }
        val progress = findViewById<TestProgressView>(R.id.mirroring_test_progress)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { combine(runtime.muteVersion, runtime.inventoryVersion) { _, _ -> }.collectLatest { showApps() } }
                combine(
                    runtime.mirror.status,
                    AndroidPhoneSecurityReset.get(applicationContext).status,
                    runtime.mirror.testStatus,
                ) { state, reset, test -> Triple(state, reset, test) }.collect { (state, reset, test) ->
                    master.isEnabled = reset in setOf(PhoneResetStatus.NONE, PhoneResetStatus.UNAVAILABLE)
                    master.setChecked(runtime.platform.switchedOn)
                    showStatus(state, reset)
                    progress.show(testNotificationProgress(test, syncing = state.readiness == MirroringReadiness.AWAITING_SYNC))
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        runtime.changed()
        // Access changes on another screen.
        findViewById<SettingItem>(R.id.mirroring_access)
            .setSubtitle(if (runtime.platform.hasAccess()) R.string.mirroring_access_on else R.string.mirroring_access_off)
        showUnlockedOnly()
    }

    override fun onStop() {
        super.onStop()
        if (isChangingConfigurations) return
        syncAsked = false
        syncRow().setSubtitle(R.string.mirroring_sync_subtitle)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // Only for a rotation: Android 8 saves this before onStop clears it.
        outState.putBoolean(SYNC_ASKED, syncAsked && isChangingConfigurations)
    }

    private fun syncRow() = findViewById<SettingItem>(R.id.mirroring_sync)

    /** The home already says that all is well or in progress; after **Sync now**, its row says so too. */
    internal fun showStatus(
        state: MirroringStatus,
        reset: PhoneResetStatus,
    ) {
        val content = mirroringSettingsStatus(state, reset).content(this, run = ::run)
        val card = findViewById<StatusCard>(R.id.mirroring_status)
        val unfinished = state.cleanupPending || reset == PhoneResetStatus.PENDING
        // A card already there also stays for a wait, so retrying a problem doesn't move the settings.
        card.isVisible = content.tone.isProblem || unfinished || card.isVisible && content.tone == StatusTone.WAITING
        card.show(content)
        // The card says what went wrong, and a later sync is not the one asked for.
        if (content.tone.isProblem) syncAsked = false
        when {
            card.isVisible -> syncRow().setSubtitle(R.string.mirroring_sync_subtitle)
            // Keeps the last result.
            !syncAsked -> Unit
            content.tone == StatusTone.OK -> {
                syncAsked = false
                // Without the time, which stays the earlier one when there was nothing new to send.
                syncRow().setSubtitle(getString(R.string.home_mirroring_synced_untimed), spoken = true)
            }
            else -> syncRow().setSubtitle(content.headline, spoken = true, loading = content.loading)
        }
    }

    private suspend fun showApps() {
        // An uninstalled app stays muted in case it comes back, but isn't in Select apps.
        val installed =
            try {
                withContext(Dispatchers.IO) { packageManager.getInstalledApplications(0).map { it.packageName } }
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                // Select apps shows this error; the row keeps its last count.
                return
            }
        val muted = installed.intersect(runtime.platform.excludedPackages).size
        findViewById<SettingItem>(R.id.mirroring_apps).setSubtitle(
            if (muted == 0) {
                getString(R.string.mirroring_apps_all)
            } else {
                resources.getQuantityString(R.plurals.mirroring_apps_excluded, muted, muted)
            },
        )
    }

    private fun run(action: HomeAction) {
        when (action) {
            HomeAction.OPEN_NOTIFICATION_ACCESS -> openNotificationAccess()
            HomeAction.SELECT_APPS -> startActivity(Intent(this, MirroringAppsActivity::class.java))
            HomeAction.PAIR_BROWSER -> startActivity(SetupActivity.pairBrowser(this))
            HomeAction.REVIEW_BROWSERS -> startActivity(Intent(this, PairedBrowsersActivity::class.java))
            HomeAction.SYNC_NOW -> runtime.syncNow()
            // mirroringSettingsStatus never offers these here.
            HomeAction.SET_UP, HomeAction.SET_UP_AGAIN, HomeAction.RETRY_CONNECTION, HomeAction.OPEN_MIRRORING,
            HomeAction.OPEN_PHONE_CONNECTION,
            -> Unit
        }
    }

    /** Read again on every resume: enrolling from this screen changes what the switch may offer. */
    private fun showUnlockedOnly() {
        unlockedOnlyRead?.cancel()
        unlockedOnlyRead =
            lifecycleScope.launch {
                val choice = withContext(Dispatchers.IO) { runtime.platform.unlockedOnlyChoice() }
                val shown = unlockedOnlySwitch(choice, runtime.platform.syncOnlyWhileUnlocked)
                unlockedOnly.setOnToggle {}
                unlockedOnly.setChecked(shown.checked)
                unlockedOnly.isEnabled = shown.enabled
                unlockedOnly.setSubtitle(shown.subtitle)
                unlockedOnly.setDetails(StatusDetails(getString(shown.details)))
                if (shown.enabled) unlockedOnly.setOnToggle(runtime::setSyncOnlyWhileUnlocked)
            }
    }

    private companion object {
        const val SYNC_ASKED = "sync-asked"
    }
}
