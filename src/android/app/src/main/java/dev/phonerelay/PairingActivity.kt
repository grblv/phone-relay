package dev.phonerelay

import android.Manifest
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeResult
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Internal-only camera/consent screen. No Intent payload, deep link or debug approval path. */
class PairingActivity : ComponentActivity() {
    private lateinit var setup: PhoneSetup
    private lateinit var origin: EditText
    private lateinit var card: StatusCard
    private lateinit var steps: List<TextView>
    private lateinit var camera: DecoratedBarcodeView
    private var current = pairingPresentation(null)
    private val operations =
        PairingOperations(lifecycleScope) {
            // Never surface parser/JOSE/network exceptions containing QR/token material.
            show(current.with(PairingProblem.FAILED))
        }
    private var consent: AlertDialog? = null

    @Volatile private var resumed = false
    private val permission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
            if (allowed) {
                lifecycleScope.launch { lifecycle.withResumed { if (unlocked()) startCamera() } }
            } else {
                show(current.with(PairingProblem.CAMERA_DENIED))
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_pairing)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.pairing_screen)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setup =
            AndroidPhonePairing.setup(applicationContext, ::requireConsent) {
                withContext(Dispatchers.Main.immediate) { MirroringRuntime.get(applicationContext).recipientsChanged() }
            }
        origin = findViewById(R.id.pairing_origin)
        card = findViewById(R.id.pairing_status)
        steps = listOf(R.id.pairing_step_enroll, R.id.pairing_step_approve, R.id.pairing_step_confirm).map { findViewById(it) }
        camera = findViewById(R.id.pairing_camera)
        findViewById<ImageButton>(R.id.pairing_info).apply {
            imageTintList = ColorStateList.valueOf(getColor(R.color.relay_faint))
            setOnClickListener {
                StatusDetailsSheet.show(
                    this@PairingActivity,
                    getString(R.string.pairing_title),
                    StatusDetails(getString(R.string.pairing_guidance)),
                )
            }
        }
        show(current)
        findViewById<Button>(R.id.pairing_scan).setOnClickListener {
            operations.runIfIdle {
                requireConsent()
                if (runCatching { PairingProtocol.origin(origin.text.toString()) }.isFailure) {
                    return@runIfIdle show(current.with(PairingProblem.ADDRESS))
                }
                // The keyboard would cover the camera preview below the address.
                getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(origin.windowToken, 0)
                origin.clearFocus()
                val granted = ContextCompat.checkSelfPermission(this@PairingActivity, Manifest.permission.CAMERA)
                if (granted == PackageManager.PERMISSION_GRANTED) {
                    startCamera()
                } else {
                    permission.launch(Manifest.permission.CAMERA)
                }
            }
        }
        findViewById<Button>(R.id.pairing_retry).setOnClickListener { checkStatus() }
        findViewById<Button>(R.id.pairing_discard).setOnClickListener {
            if (!unlocked()) return@setOnClickListener
            consent =
                AlertDialog.Builder(this).setTitle(R.string.pairing_discard)
                    .setMessage(R.string.pairing_discard_warning).setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        operations.runIfIdle {
                            render(setup.discardApproval())
                        }
                    }.show()
        }
        operations.runIfIdle {
            render(setup.saved())
        }
    }

    private fun unlocked(): Boolean {
        val keyguard = getSystemService(KeyguardManager::class.java)
        return resumed && !keyguard.isDeviceLocked && !keyguard.isKeyguardLocked
    }

    private fun requireConsent() {
        check(unlocked())
    }

    private fun startCamera() {
        requireConsent()
        // An earlier problem no longer applies once the camera opens.
        show(pairingPresentation(current.saved))
        camera.visibility = View.VISIBLE
        camera.decodeSingle(
            object : BarcodeCallback {
                override fun barcodeResult(result: BarcodeResult) {
                    camera.pause()
                    camera.visibility = View.GONE
                    // The camera is closed now, so this scan must not be dropped behind a running operation.
                    operations.runAfterCurrent {
                        val outcome = setup.preview(result.text, origin.text.toString())
                        if (outcome !is ScanOutcome.Ready) {
                            // Only the rejecting source location is logged, never QR content.
                            Log.w("PairingActivity", "Scanned code rejected at ${(outcome as ScanOutcome.Failed).check}")
                            show(current.with(PairingProblem.FAILED))
                            consent =
                                AlertDialog.Builder(this@PairingActivity).setTitle(R.string.pairing_title)
                                    .setMessage(R.string.pairing_scan_rejected).setPositiveButton(android.R.string.ok, null).show()
                            return@runAfterCurrent
                        }
                        val preview = outcome.preview
                        val description =
                            if (preview.task == ScanTask.ENROLL_PHONE) {
                                getString(R.string.pairing_confirm_enrollment, preview.origin)
                            } else {
                                getString(
                                    R.string.pairing_confirm_browser,
                                    preview.origin,
                                    preview.browserId,
                                    preview.requestId,
                                )
                            }
                        if (preview.task == ScanTask.ENROLL_PHONE) {
                            consent =
                                AlertDialog.Builder(this@PairingActivity).setTitle(R.string.pairing_title).setMessage(description)
                                    .setNegativeButton(android.R.string.cancel, null)
                                    .setPositiveButton(R.string.pairing_approve) { _, _ ->
                                        if (!unlocked()) return@setPositiveButton show(current.with(PairingProblem.LOCKED))
                                        operations.runIfIdle { render(setup.approve(preview, origin.text.toString())) }
                                    }.show()
                        } else {
                            // The owner confirms the browser's suggested name, or gives it another.
                            val field = BrowserNameField(this@PairingActivity, preview.suggestedName)
                            consent =
                                field.show(
                                    AlertDialog.Builder(this@PairingActivity).setTitle(R.string.pairing_title).setMessage(description)
                                        .setView(field.view)
                                        .setNegativeButton(android.R.string.cancel, null)
                                        .setPositiveButton(R.string.pairing_approve) { _, _ ->
                                            if (!unlocked()) return@setPositiveButton show(current.with(PairingProblem.LOCKED))
                                            val name = field.name
                                            operations.runIfIdle { render(setup.approve(preview, origin.text.toString(), name)) }
                                        }.create(),
                                )
                        }
                    }
                }
            },
        )
        camera.resume()
    }

    private suspend fun render(state: SetupStatus) {
        // The receiver holds this phone's approval; publish as soon as the browser confirms it.
        if (state.phase == SetupPhase.AWAIT_BROWSER) BrowserConfirmationWorker.enqueue(applicationContext)
        state.origin?.let {
            origin.setText(it)
            origin.isEnabled = false
        }
        show(current.after(state) { setup.saved() })
    }

    private fun checkStatus() {
        operations.runIfIdle {
            render(setup.retry())
        }
    }

    /** Internal for the emulator screenshot showcase. */
    internal fun show(presentation: PairingPresentation) {
        current = presentation
        findViewById<View>(R.id.pairing_retry).visibility = if (presentation.canCheck) View.VISIBLE else View.GONE
        findViewById<View>(R.id.pairing_discard).visibility = if (presentation.canDiscard) View.VISIBLE else View.GONE
        val action =
            if (presentation.checkStatus && presentation.canCheck) {
                StatusAction(getString(R.string.pairing_retry)) {
                    checkStatus()
                }
            } else {
                null
            }
        card.show(
            StatusContent(
                getString(presentation.headline),
                presentation.tone,
                details = StatusDetails(getString(presentation.reason), action),
            ),
        )
        val states = steps.zip(presentation.steps).map { (step, state) -> showStep(step, state) }
        findViewById<View>(R.id.pairing_steps).contentDescription =
            getString(
                R.string.pairing_steps_spoken,
                steps[0].text,
                states[0],
                steps[1].text,
                states[1],
                steps[2].text,
                states[2],
            )
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        // Leaving mid-operation can leave an unread approval or enrollment saved on the phone.
        if (operations.interrupted) operations.runAfterCurrent { render(setup.saved()) }
    }

    override fun onPause() {
        resumed = false
        consent?.dismiss()
        consent = null
        camera.pause()
        camera.visibility = View.GONE
        operations.cancel()
        super.onPause()
    }
}
