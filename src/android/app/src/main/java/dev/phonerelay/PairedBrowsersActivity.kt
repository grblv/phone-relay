package dev.phonerelay

import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isNotEmpty
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Internal unlocked-owner controls; each browser shows the name the owner confirmed on this phone and its short ID. */
open class PairedBrowsersActivity : ComponentActivity() {
    private lateinit var browsers: BrowserManagement
    private lateinit var rows: LinearLayout
    private lateinit var card: StatusCard
    private var operation: Job? = null
    private var consent: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_browsers)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.browsers_screen)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        rows = findViewById(R.id.browsers_rows)
        card = findViewById(R.id.browsers_status)
        show(BrowserManagementStatus())
        findViewById<ImageButton>(R.id.browsers_info).apply {
            imageTintList = ColorStateList.valueOf(getColor(R.color.relay_faint))
            setOnClickListener {
                StatusDetailsSheet.show(
                    this@PairedBrowsersActivity,
                    getString(R.string.browsers_title),
                    StatusDetails(getString(R.string.browsers_guidance)),
                )
            }
        }
        val runtime = MirroringRuntime.get(applicationContext)
        browsers =
            AndroidPhonePairing.management(
                applicationContext,
                authorized = {
                    val keyguard = getSystemService(KeyguardManager::class.java)
                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                        !keyguard.isDeviceLocked && !keyguard.isKeyguardLocked
                },
                changed = { withContext(Dispatchers.Main.immediate) { runtime.recipientsChanged() } },
            )
        findViewById<Button>(R.id.browsers_refresh).setOnClickListener { refresh() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                browsers.status.collect(::show)
            }
        }
    }

    /** Internal for the emulator screenshot showcase. */
    internal fun show(state: BrowserManagementStatus) {
        val presentation = browsersPresentation(state)
        val action =
            presentation.action?.let { action ->
                StatusAction(getString(action.label)) {
                    when (action) {
                        BrowsersAction.RETRY -> refresh()
                        BrowsersAction.PAIR -> startActivity(SetupActivity.pairBrowser(this))
                    }
                }
            }
        card.show(
            StatusContent(presentation.headline(this), presentation.tone, details = StatusDetails(getString(presentation.reason), action)),
        )
        rows.removeAllViews()
        val now = System.currentTimeMillis()
        for (row in browserRows(state)) {
            val view = LayoutInflater.from(this).inflate(R.layout.item_browser, rows, false)
            val label = getString(R.string.browsers_label, row.title(this), row.shortId)
            view.findViewById<TextView>(R.id.setting_title).text = row.title(this)
            view.findViewById<TextView>(R.id.setting_subtitle).text = row.subtitle(this, now)
            view.findViewById<Button>(R.id.browser_revoke).apply {
                contentDescription = getString(R.string.browsers_revoke, label)
                isEnabled = row.revocable
                setOnClickListener { confirmRevoke(row.id, label) }
            }
            if (row.approvedHere && row.revocable) {
                view.contentDescription = getString(R.string.browsers_rename, label)
                view.setOnClickListener { rename(row) }
            }
            rows.addView(view)
        }
        // An empty panel would show as a bare outline.
        rows.isVisible = rows.isNotEmpty()
    }

    private fun rename(row: BrowserRow) {
        val field = BrowserNameField(this, row.details.name)
        consent =
            field.show(
                AlertDialog.Builder(this).setTitle(R.string.browsers_rename_title)
                    .setMessage(R.string.browsers_rename_note)
                    .setView(field.view)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        val name = field.name ?: return@setPositiveButton
                        val refreshing = operation?.isActive == true
                        confirmed {
                            browsers.rename(row.id, name)
                            if (refreshing) browsers.refresh()
                        }
                    }.create(),
            )
    }

    private fun confirmRevoke(
        id: String,
        label: String,
    ) {
        consent =
            AlertDialog.Builder(this).setTitle(R.string.browsers_title)
                .setMessage(getString(R.string.browsers_confirm, label))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok) { _, _ -> confirmed { browsers.revoke(id) } }.show()
    }

    /** Runs what the owner confirmed, ending a refresh that would only delay it. */
    private fun confirmed(change: suspend () -> Unit) {
        operation?.cancel()
        operation = lifecycleScope.launch { change() }
    }

    private fun refresh() {
        if (operation?.isActive != true) {
            operation =
                lifecycleScope.launch {
                    lifecycle.withResumed { }
                    browsers.refresh()
                }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onPause() {
        consent?.dismiss()
        consent = null
        operation?.cancel()
        show(BrowserManagementStatus())
        super.onPause()
    }
}
