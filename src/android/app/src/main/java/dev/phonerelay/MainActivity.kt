package dev.phonerelay

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private lateinit var phoneStatus: StatusCard
    private lateinit var mirroringStatus: StatusCard
    private lateinit var relay: RelayLine
    private lateinit var connection: RegistrationChecker
    private lateinit var runtime: MirroringRuntime
    private var checkInProgress = false
    private var checkFailure: String? = null
    private lateinit var reset: PhoneSecurityReset
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            renderConnection()
            checkConnection()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            // In dark mode the navigation bar scrim is the dark page colour.
            navigationBarStyle = SystemBarStyle.auto(getColor(R.color.relay_background), android.graphics.Color.rgb(11, 11, 12)),
        )
        setContentView(R.layout.activity_main)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.screen)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        phoneStatus = findViewById(R.id.home_phone_status)
        mirroringStatus = findViewById(R.id.home_mirroring_status)
        relay = findViewById(R.id.home_relay)
        findViewById<View>(R.id.home_phone_row).setOnClickListener {
            startActivity(Intent(this, PhoneConnectionActivity::class.java))
        }
        findViewById<View>(R.id.home_push_text).setOnClickListener {
            startActivity(Intent(this, PushTextActivity::class.java))
        }
        connection = PhoneRegistration.checker(applicationContext)
        reset = AndroidPhoneSecurityReset.get(applicationContext)
        runtime = MirroringRuntime.get(applicationContext)
        renderConnection()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                connection.status.collect { renderConnection() }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(runtime.mirror.status, reset.status) { status, reset -> status to reset }
                    .collect { (status, reset) -> renderMirroring(status, reset) }
            }
        }
        // Battery requests moved to their own app; drop the channel an earlier install created.
        getSystemService(NotificationManager::class.java).deleteNotificationChannel("battery-requests")
        if (Build.VERSION.SDK_INT >= 33 && !getPreferences(MODE_PRIVATE).getBoolean("notificationPermissionRequested", false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("notificationPermissionRequested", true).apply()
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onResume() {
        super.onResume()
        // Settings, permissions and enrollment may have changed on another screen.
        renderConnection()
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { reset.resumeLocalReset() }
                // Also before enrollment is known: the check learns the owner from a new enrollment.
                checkConnection()
                if (reset.status.value != PhoneResetStatus.NONE) {
                    withContext(Dispatchers.IO) { PhoneResetWorker.enqueue(applicationContext) }
                }
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                renderMirroring(runtime.mirror.status.value, PhoneResetStatus.LOCAL_FAILED)
                withContext(Dispatchers.IO) { PhoneResetWorker.enqueue(applicationContext) }
            }
        }
    }

    private fun renderConnection(resetStatus: PhoneResetStatus = reset.status.value) {
        val status =
            phoneConnectionStatus(connection.status.value, checkFailure)
        showPhone(status, resetStatus)
        relay.show(relayHops(connection.status.value, checkFailure, runtime.mirror.status.value.readiness, resetStatus))
    }

    /** The phone connection card on a problem, otherwise the plain row. Internal for the emulator screenshot showcase. */
    internal fun showPhone(
        status: HomeStatus,
        resetStatus: PhoneResetStatus,
    ) {
        phoneStatus.show(status.content(this, HomeAction.OPEN_PHONE_CONNECTION, ::run))
        val card = showsPhoneCard(status, resetStatus)
        for (view in listOf(
            phoneStatus,
            findViewById<View>(R.id.home_phone_heading),
        )) view.visibility = if (card) View.VISIBLE else View.GONE
        findViewById<View>(R.id.home_phone_panel).visibility = if (card) View.GONE else View.VISIBLE
    }

    private fun renderMirroring(
        status: MirroringStatus,
        resetStatus: PhoneResetStatus,
    ) {
        findViewById<View>(R.id.home_push_text_panel).visibility = if (runtime.platform.enabled) View.VISIBLE else View.GONE
        mirroringStatus.show(mirroringHomeStatus(status, resetStatus).content(this, HomeAction.OPEN_MIRRORING, ::run))
        // A reset brings the phone connection card back.
        renderConnection(resetStatus)
    }

    private fun run(action: HomeAction) {
        when (action) {
            HomeAction.SET_UP, HomeAction.PAIR_BROWSER -> startActivity(Intent(this, PairingActivity::class.java))
            HomeAction.RETRY_CONNECTION -> {
                checkFailure = null
                checkConnection()
            }
            HomeAction.OPEN_NOTIFICATION_ACCESS -> startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            HomeAction.SELECT_APPS -> startActivity(Intent(this, MirroringAppsActivity::class.java))
            HomeAction.REVIEW_BROWSERS -> startActivity(Intent(this, PairedBrowsersActivity::class.java))
            HomeAction.OPEN_MIRRORING -> startActivity(Intent(this, MirroringActivity::class.java))
            HomeAction.OPEN_PHONE_CONNECTION -> startActivity(Intent(this, PhoneConnectionActivity::class.java))
            HomeAction.SYNC_NOW -> runtime.syncNow()
        }
    }

    private fun checkConnection() {
        if (checkInProgress) return
        lifecycleScope.launch {
            checkInProgress = true
            try {
                PhoneRegistration.checkForeground(applicationContext, ConnectionCheck.APP_OPEN)
                checkFailure = null
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                checkFailure = getString(R.string.connection_failed, failureReason(exception))
            } finally {
                checkInProgress = false
                renderConnection()
            }
        }
    }
}
