package dev.phonerelay

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** **Notification mirroring** settings: the shared status card, then each setting as a one-line row. */
class MirroringActivity : ComponentActivity() {
    private lateinit var runtime: MirroringRuntime
    private lateinit var master: SettingItem
    private lateinit var unlockedOnly: SettingItem
    private var unlockedOnlyRead: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_mirroring)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.mirroring_screen)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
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
        findViewById<SettingItem>(R.id.mirroring_sync).setOnClickListener { run(HomeAction.SYNC_NOW) }
        findViewById<SettingItem>(R.id.mirroring_test).apply {
            setDetails(StatusDetails(getString(R.string.mirroring_test_guidance)))
            setOnClickListener { runtime.sendTestNotification() }
        }
        val status = findViewById<StatusCard>(R.id.mirroring_status)
        val progress = findViewById<TestProgressView>(R.id.mirroring_test_progress)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { runtime.muteVersion.collect { showApps() } }
                combine(
                    runtime.mirror.status,
                    AndroidPhoneSecurityReset.get(applicationContext).status,
                    runtime.mirror.testStatus,
                ) { state, reset, test -> Triple(state, reset, test) }.collect { (state, reset, test) ->
                    master.isEnabled = reset in setOf(PhoneResetStatus.NONE, PhoneResetStatus.UNAVAILABLE)
                    master.setChecked(runtime.platform.switchedOn)
                    status.show(mirroringSettingsStatus(state, reset).content(this@MirroringActivity, run = ::run))
                    progress.show(testNotificationProgress(test))
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        runtime.changed()
        // Access and app selection change on other screens.
        findViewById<SettingItem>(R.id.mirroring_access)
            .setSubtitle(if (runtime.platform.hasAccess()) R.string.mirroring_access_on else R.string.mirroring_access_off)
        showApps()
        showUnlockedOnly()
    }

    private fun showApps() {
        val excluded = runtime.platform.excludedPackages.size
        findViewById<SettingItem>(R.id.mirroring_apps).setSubtitle(
            if (excluded == 0) {
                getString(
                    R.string.mirroring_apps_all,
                )
            } else {
                resources.getQuantityString(R.plurals.mirroring_apps_excluded, excluded, excluded)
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
}
