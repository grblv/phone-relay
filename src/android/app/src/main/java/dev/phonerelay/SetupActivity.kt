package dev.phonerelay

import android.Manifest
import android.app.Dialog
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeResult
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The setup guide: one step at a time from first opening to the first sync, in place of the home screen. With
 * [PAIR_ONLY] it is only the browser step, and closes once the browser is paired. **Select apps** is its own
 * screen, which returns here. Internal-only camera and consent: no Intent payload, deep link or debug approval path.
 */
class SetupActivity : ComponentActivity() {
    private lateinit var setup: PhoneSetup
    private lateinit var runtime: MirroringRuntime
    private lateinit var reset: PhoneSecurityReset
    private lateinit var connection: RegistrationChecker
    private lateinit var camera: DecoratedBarcodeView
    private var pairOnly = false

    /** Null until the saved setup has been read. */
    private val status = MutableStateFlow<SetupStatus?>(null)
    private val operations =
        // Never surface parser/JOSE/network exceptions containing QR/token material.
        PairingOperations(lifecycleScope) { status.value = status.value?.copy(failure = SetupFailure()) }
    private var consent: Dialog? = null
    private var cameraDenied = false
    private var openedAccess = false

    /** A browser approval was sent from this screen and not seen acknowledged. */
    private var approving = false

    /** This screen, before it was recreated, waited for the browser. */
    private var awaited = false
    private var slowSync = false
    private var slowTimer: Job? = null
    private var recovering = false

    @Volatile private var resumed = false
    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
            cameraDenied = !allowed
            render()
            if (allowed) lifecycleScope.launch { lifecycle.withResumed { if (unlocked()) startCamera() } }
        }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_setup)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.setup_screen)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        // The browser step alone needs a phone that is set up.
        pairOnly = intent.getBooleanExtra(PAIR_ONLY, false) && PairingIdentityStore(applicationContext).saved
        openedAccess = savedInstanceState?.getBoolean(OPENED_ACCESS) == true
        approving = savedInstanceState?.getBoolean(APPROVING) == true
        awaited = savedInstanceState?.getBoolean(AWAITED) == true
        runtime = MirroringRuntime.get(applicationContext)
        reset = AndroidPhoneSecurityReset.get(applicationContext)
        connection = PhoneRegistration.checker(applicationContext)
        setup =
            AndroidPhonePairing.setup(applicationContext, ::requireConsent) {
                withContext(Dispatchers.Main.immediate) { runtime.recipientsChanged() }
            }
        camera = findViewById(R.id.setup_camera)
        // The step already says what to scan.
        camera.setStatusText("")
        findViewById<Button>(R.id.setup_cancel).setOnClickListener { closeCamera() }
        findViewById<ImageView>(R.id.setup_bell).imageTintList = ColorStateList.valueOf(getColor(R.color.relay_on_soft))
        findViewById<TextView>(R.id.setup_problem).apply {
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_tone_failed, 0, 0, 0)
            compoundDrawableTintList = ColorStateList.valueOf(getColor(R.color.relay_failure))
        }
        val back =
            onBackPressedDispatcher.addCallback(this, enabled = false) {
                openApps()
            }
        lifecycleScope.launch {
            // Not before the screen is resumed: a step that is already done opens the next screen.
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                launch {
                    combine(status, runtime.mirror.status, reset.status, connection.status) { _, _, _, _ -> }.collect {
                        render()
                        back.isEnabled = step() == SetupStep.ACCESS
                    }
                }
                launch { status.collectLatest { awaitBrowser() } }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(OPENED_ACCESS, openedAccess)
        outState.putBoolean(APPROVING, approving)
        outState.putBoolean(AWAITED, status.value?.let { it.phase == SetupPhase.AWAIT_BROWSER } ?: awaited)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (cameraAllowed()) cameraDenied = false
        runtime.changed()
        operations.runAfterCurrent(yields = true) { load() }
        finishReset()
        checkConnection()
    }

    override fun onPause() {
        resumed = false
        consent?.dismiss()
        consent = null
        closeCamera()
        operations.cancel()
        super.onPause()
    }

    private fun unlocked(): Boolean {
        val keyguard = getSystemService(KeyguardManager::class.java)
        return resumed && !keyguard.isDeviceLocked && !keyguard.isKeyguardLocked
    }

    private fun requireConsent() = check(unlocked())

    private fun cameraAllowed() = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    /**
     * Shows what the phone holds, then asks the receiver about an operation that leaving the screen or the network
     * interrupted.
     */
    private suspend fun load() {
        val saved = setup.saved()
        // Already asking the receiver whether the browser has confirmed.
        if (status.value?.phase == SetupPhase.AWAIT_BROWSER) return
        val waits = awaited && saved.phase == SetupPhase.ENROLLED
        awaited = false
        status.value = if (waits) saved.copy(phase = SetupPhase.AWAIT_BROWSER) else saved
        when {
            waits -> Unit
            saved.phase == SetupPhase.PENDING -> retry()
            // The saved state does not say whether a browser still has to confirm; the receiver does.
            saved.phase == SetupPhase.ENROLLED && (approving || !pairOnly && !paired()) -> {
                val live = setup.retry()
                status.value =
                    when {
                        // An old request that ran out needs no explanation, only a new scan.
                        live.failure?.refused == true -> saved
                        // An approval that never left the phone makes this the browser paired before.
                        pairOnly && live.phase == SetupPhase.PAIRED -> saved
                        else -> settled(live)
                    }
            }
        }
        approving = false
    }

    private suspend fun retry() {
        status.value = settled(setup.retry())
    }

    /** A failure leaves the phone where it was, so the step shows what is saved with the reason beside it. */
    private suspend fun settled(result: SetupStatus): SetupStatus {
        // The receiver holds this phone's approval; publish as soon as the browser confirms it, even if this screen closes.
        if (result.phase == SetupPhase.AWAIT_BROWSER) BrowserConfirmationWorker.enqueue(applicationContext)
        return if (result.phase == SetupPhase.FAILED) setup.saved().copy(failure = result.failure) else result
    }

    private suspend fun awaitBrowser() {
        while (true) {
            val waiting = status.value?.takeIf { it.phase == SetupPhase.AWAIT_BROWSER } ?: return
            val live = setup.retry()
            status.value =
                when {
                    live.phase == SetupPhase.ENROLLED || live.failure?.refused == true -> {
                        // The browser gave up, or the code ran out.
                        SetupStatus(SetupPhase.ENROLLED, waiting.origin, failure = SetupFailure(unfinished = true))
                    }
                    live.phase == SetupPhase.FAILED -> waiting.copy(failure = live.failure)
                    else -> live
                }
            delay(PhonePairing.CONFIRMATION_POLL_MILLIS)
        }
    }

    /** An earlier disconnection must reach the receiver before the phone can enroll again. */
    private fun finishReset() {
        if (recovering || reset.status.value == PhoneResetStatus.NONE) return
        recovering = true
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { reset.recover() }
            } finally {
                recovering = false
            }
        }
    }

    /** Tells a phone the receiver no longer knows, and starts the daily check of one it does. */
    private fun checkConnection() {
        lifecycleScope.launch {
            try {
                PhoneRegistration.checkForeground(applicationContext, ConnectionCheck.APP_OPEN)
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                Log.w("SetupActivity", "Connection check failed: ${exception.javaClass.simpleName}")
            }
        }
    }

    /** Mirroring turns itself on once it has seen a paired browser, and asks for one again if none is left. */
    private fun paired() = !runtime.platform.undecided && runtime.mirror.status.value.readiness != MirroringReadiness.PAIRING_REQUIRED

    private fun step(): SetupStep? {
        val status = status.value ?: return null
        val step = setupStep(status, paired(), runtime.platform.appsReviewed, runtime.platform.hasAccess())
        return if (pairOnly && step > SetupStep.PAIR) SetupStep.PAIR else step
    }

    private fun render() {
        if (isFinishing || !resumed) return
        val status = status.value ?: return
        val step = step() ?: return
        if (pairOnly && status.phase == SetupPhase.PAIRED) return finish()
        when (step) {
            SetupStep.ENROLL -> show(enrollPage(status, reset.status.value))
            SetupStep.PAIR -> show(pairPage(status, (connection.status.value as? ConnectionStatus.Failed)?.problem?.requiresSetup == true))
            SetupStep.APPS -> openApps()
            SetupStep.ACCESS -> show(accessPage(openedAccess))
            SetupStep.SYNC -> firstSync()
        }
    }

    private fun firstSync() {
        show(syncPage(runtime.mirror.status.value, slowSync))
        val preferences = getPreferences(MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= 33 && !preferences.getBoolean(ASKED_TO_NOTIFY, false)) {
            preferences.edit().putBoolean(ASKED_TO_NOTIFY, true).apply()
            return notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (runtime.mirror.status.value.readiness == MirroringReadiness.SYNCED) return goHome()
        if (slowTimer == null) {
            slowTimer =
                lifecycleScope.launch {
                    delay(SLOW_SYNC_MILLIS)
                    slowSync = true
                    render()
                }
        }
    }

    /** Internal for the emulator screenshot showcase. */
    internal fun show(page: SetupPage) {
        val problem = if (cameraDenied) getString(R.string.setup_camera_denied) else page.problem?.invoke(this)
        findViewById<View>(R.id.setup_progress).apply {
            page.step.show(this)
            isVisible = !pairOnly
        }
        showPicture(page)
        val title = getString(page.step.title)
        findViewById<TextView>(R.id.setup_title).setTextIfChanged(title)
        val heard = if (pairOnly) title else getString(R.string.status_spoken, page.step.count(this), title)
        ViewCompat.setAccessibilityPaneTitle(findViewById(R.id.setup_screen), heard)
        findViewById<TextView>(R.id.setup_text).apply {
            setTextIfChanged(page.text?.invoke(context))
            isVisible = page.text != null
        }
        findViewById<TextView>(R.id.setup_problem).apply {
            val appeared = problem != null && text.toString() != problem
            setTextIfChanged(problem)
            isVisible = problem != null && !camera.isVisible
            // With large text the step scrolls, and the problem would be below the edge.
            if (appeared) post { requestRectangleOnScreen(Rect(0, 0, width, height)) }
        }
        showButton(R.id.setup_primary, page.primary)
        showButton(R.id.setup_secondary, if (cameraDenied) SetupButton.OPEN_APP_INFO else page.secondary)
        findViewById<View>(R.id.setup_cancel).isVisible = camera.isVisible
    }

    private fun showPicture(page: SetupPage) {
        findViewById<View>(R.id.setup_picture).isVisible = !camera.isVisible
        val links = findViewById<SetupLinks>(R.id.setup_links)
        links.isVisible = page.step != SetupStep.ACCESS
        findViewById<View>(R.id.setup_bell).isVisible = page.step == SetupStep.ACCESS
        // Without a main button there is nothing to do but wait.
        val waiting = page.primary == null
        when (page.step) {
            SetupStep.ENROLL -> links.show(shown = 2, connected = 1, moving = false)
            SetupStep.PAIR -> links.show(shown = 3, connected = if (waiting) 3 else 2, moving = waiting)
            else -> links.show(shown = 3, connected = 3, moving = waiting)
        }
    }

    private fun showButton(
        id: Int,
        button: SetupButton?,
    ) = findViewById<Button>(id).run {
        isVisible = button != null && !camera.isVisible
        if (button == null) return@run
        setText(button.label)
        setOnClickListener { run(button) }
    }

    private fun run(button: SetupButton) {
        when (button) {
            SetupButton.SCAN ->
                operations.runIfIdle {
                    requireConsent()
                    if (cameraAllowed()) startCamera() else cameraPermission.launch(Manifest.permission.CAMERA)
                }
            SetupButton.RETRY ->
                when {
                    step() == SetupStep.SYNC -> runtime.syncNow()
                    reset.status.value != PhoneResetStatus.NONE -> finishReset()
                    else -> operations.runIfIdle { retry() }
                }
            SetupButton.SET_UP_AGAIN -> consent = confirmSetUpAgain()
            SetupButton.SET_UP_ANYWAY -> confirmSetUpAnyway()
            SetupButton.DISCARD -> confirmDiscard()
            SetupButton.OPEN_ACCESS -> {
                openedAccess = true
                openNotificationAccess()
            }
            SetupButton.OPEN_APP_INFO ->
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            SetupButton.GO_HOME -> goHome()
        }
    }

    private fun openApps() {
        startActivity(Intent(this, MirroringAppsActivity::class.java).putExtra(MirroringAppsActivity.SETUP, true))
        finish()
    }

    private fun goHome() {
        runtime.platform.settingUp = false
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    private fun confirmSetUpAnyway() {
        if (!unlocked()) return
        consent =
            confirmSheet(getString(R.string.setup_anyway_title), getString(R.string.setup_anyway_text), R.string.setup_anyway) {
                operations.runIfIdle {
                    withContext(Dispatchers.IO) {
                        reset.setUpAnyway()
                        PhoneResetWorker.enqueue(applicationContext)
                    }
                }
            }
    }

    private fun confirmDiscard() {
        if (!unlocked()) return
        consent =
            confirmSheet(
                getString(R.string.pairing_discard),
                getString(R.string.pairing_discard_warning),
                R.string.pairing_discard_confirm,
            ) { operations.runIfIdle { status.value = settled(setup.discardApproval()) } }
    }

    private fun startCamera() {
        requireConsent()
        // An earlier problem no longer applies once the camera opens.
        status.value = status.value?.copy(failure = null)
        camera.visibility = View.VISIBLE
        render()
        camera.decodeSingle(
            object : BarcodeCallback {
                override fun barcodeResult(result: BarcodeResult) {
                    closeCamera()
                    // The camera is closed now, so this scan must not be dropped behind a running operation.
                    operations.runAfterCurrent { scanned(result.text) }
                }
            },
        )
        camera.resume()
    }

    private fun closeCamera() {
        camera.pause()
        camera.visibility = View.GONE
        render()
    }

    private suspend fun scanned(text: String) {
        when (val outcome = setup.preview(text)) {
            is ScanOutcome.Failed -> {
                // Only the rejecting source location is logged, never QR content.
                Log.w("SetupActivity", "Scanned code rejected at ${outcome.check}")
                status.value = status.value?.copy(failure = SetupFailure(refusal = outcome.refusal))
            }
            is ScanOutcome.Ready -> confirm(outcome.preview)
        }
    }

    private fun confirm(preview: PairingPreview) {
        if (preview.task == ScanTask.ENROLL_PHONE) {
            consent =
                confirmSheet(
                    getString(R.string.setup_enroll_confirm),
                    getString(R.string.setup_enroll_confirm_text),
                    R.string.pairing_approve,
                    address = preview.origin,
                ) { approve(preview, null) }
            return
        }
        // The owner confirms the browser's suggested name, or gives it another.
        consent =
            confirmSheet(
                getString(R.string.home_mirroring_pair),
                getString(R.string.pairing_confirm_browser),
                R.string.pairing_approve,
                details = getString(R.string.pairing_confirm_details, preview.origin, preview.browserId, preview.requestId),
                browserName = preview.suggestedName.orEmpty(),
            ) { name -> approve(preview, name) }
    }

    private fun approve(
        preview: PairingPreview,
        name: String?,
    ) = operations.runIfIdle {
        // From here until the first sync, opening the app returns to the guide.
        if (preview.task == ScanTask.ENROLL_PHONE) runtime.platform.settingUp = true
        approving = preview.task == ScanTask.APPROVE_BROWSER
        status.value = settled(setup.approve(preview, name))
        approving = false
        if (preview.task == ScanTask.ENROLL_PHONE) checkConnection()
    }

    companion object {
        private const val PAIR_ONLY = "pair-only"
        private const val OPENED_ACCESS = "opened-access"
        private const val APPROVING = "approving"
        private const val AWAITED = "awaited"
        private const val ASKED_TO_NOTIFY = "notificationPermissionRequested"
        private const val SLOW_SYNC_MILLIS = 15_000L

        /** Whether the guide stands in for the home screen. Reads no encrypted state. */
        fun needed(context: Context) = !PairingIdentityStore(context).saved || MirroringRuntime.get(context).platform.settingUp

        /** The guide alone in its task, so Back leaves the app. */
        fun guide(context: Context): Intent =
            Intent(context, SetupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)

        fun pairBrowser(context: Context): Intent = Intent(context, SetupActivity::class.java).putExtra(PAIR_ONLY, true)
    }
}

/** Phone Relay's own page where Android has one, otherwise the list of every app with access. */
internal fun ComponentActivity.openNotificationAccess() {
    if (Build.VERSION.SDK_INT >= 30) {
        val own =
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                ComponentName(this, MirroringNotificationListener::class.java).flattenToString(),
            )
        try {
            return startActivity(own)
        } catch (_: ActivityNotFoundException) {
            // Not every Android has the page.
        }
    }
    startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
}

/**
 * Confirms, deletes the enrollment as **Disconnect this phone** does, and opens the guide at its first step. The
 * phone refuses a new enrollment code while it holds an identity, so this is the only way to enroll it again.
 */
internal fun ComponentActivity.confirmSetUpAgain(): Dialog =
    confirmSheet(getString(R.string.setup_again_title), getString(R.string.setup_again_text), R.string.home_phone_set_up_again) {
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { PhoneRegistration.disconnect(applicationContext) }
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                // The reset journal keeps what is unfinished; the guide's first step shows it and retries.
                Log.w("SetupActivity", "Reset incomplete: ${exception.javaClass.simpleName}")
            }
            startActivity(SetupActivity.guide(this@confirmSetUpAgain))
        }
    }
