package dev.phonerelay

import android.app.Dialog
import android.app.KeyguardManager
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.isNotEmpty
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Internal unlocked-owner controls; each browser shows the name the owner confirmed on this phone and its short ID. */
open class PairedBrowsersActivity : ComponentActivity() {
    private lateinit var browsers: BrowserManagement
    private lateinit var rows: LinearLayout
    private lateinit var card: StatusCard
    private var operation: Job? = null

    /** [operation] is running. A saved revocation can also wait for hours with nothing under way. */
    private val working = MutableStateFlow(false)
    private var consent: Dialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_browsers)
        findViewById<View>(R.id.browsers_screen).padForSystemBars()
        rows = findViewById(R.id.browsers_rows)
        card = findViewById(R.id.browsers_status)
        show(BrowserManagementStatus())
        findViewById<ImageButton>(R.id.browsers_info).apply {
            imageTintList = ColorStateList.valueOf(getColor(R.color.relay_muted))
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
                combine(browsers.status, working, ::Pair).collect { (state, working) -> show(state, working) }
            }
        }
    }

    /** Internal for the emulator screenshot showcase. */
    internal fun show(
        state: BrowserManagementStatus,
        working: Boolean = false,
    ) {
        val presentation = browsersPresentation(state, working)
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
            StatusContent(
                presentation.headline(this),
                presentation.tone,
                details = StatusDetails(getString(presentation.reason), action),
                loading = working,
            ),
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
        consent =
            confirmSheet(
                getString(R.string.browsers_rename_title),
                getString(R.string.browsers_rename_note),
                R.string.browsers_rename_action,
                browserName = row.details.name.orEmpty(),
            ) { name ->
                val refreshing = operation?.isActive == true
                if (name != null) {
                    confirmed {
                        browsers.rename(row.id, name)
                        if (refreshing) browsers.refresh()
                    }
                }
            }
    }

    private fun confirmRevoke(
        id: String,
        label: String,
    ) {
        consent =
            confirmSheet(
                getString(R.string.browsers_revoke, label),
                getString(R.string.browsers_confirm),
                R.string.browsers_revoke_action,
            ) { confirmed { browsers.revoke(id) } }
    }

    /** Runs what the owner confirmed, ending a refresh that would only delay it. */
    private fun confirmed(change: suspend () -> Unit) {
        operation?.cancel()
        start(change)
    }

    private fun refresh() {
        if (operation?.isActive != true) {
            start {
                lifecycle.withResumed { }
                browsers.refresh()
            }
        }
    }

    private fun start(work: suspend () -> Unit) {
        operation =
            lifecycleScope.launch {
                working.value = true
                work()
                // A cancelled one has made way for the next, or for the refresh on return.
                if (isActive) working.value = false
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
