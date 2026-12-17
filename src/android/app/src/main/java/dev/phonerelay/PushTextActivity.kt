package dev.phonerelay

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.format.DateFormat
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isNotEmpty
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.util.Date

/** Why a push can't be sent even later without the owner, or null when pushing works. */
internal fun pushTextBlocker(
    undecided: Boolean,
    enabled: Boolean,
    access: Boolean,
    readiness: MirroringReadiness,
): MirroringReadiness? =
    when {
        undecided -> MirroringReadiness.PAIRING_REQUIRED
        !enabled -> MirroringReadiness.STOPPED
        !access -> MirroringReadiness.ACCESS_REQUIRED
        readiness == MirroringReadiness.PAIRING_REQUIRED -> readiness
        else -> null
    }

/** What another app shared: its title, unless the text repeats it, on the line above the text. */
internal fun sharedText(intent: Intent): String {
    val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
    val title = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim().orEmpty()
    return if (title.isEmpty() || title in text) text else "$title\n$text"
}

/** **Push text**: sends typed or shared text to the paired browsers, and lists it with what browsers sent here. */
class PushTextActivity : ComponentActivity() {
    private lateinit var runtime: MirroringRuntime
    private lateinit var input: TextInputLayout
    private lateinit var field: EditText
    private lateinit var push: Button
    private lateinit var picker: TextInputLayout
    private lateinit var choice: MaterialAutoCompleteTextView
    private var browsers = emptyMap<String, String?>()

    /** The browser the next push goes to, or null for all of them. */
    private var target: String? = null

    /** The listed texts shown whole. */
    private val expanded = mutableSetOf<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_push_text)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.push_text_screen)) { view, insets ->
            val bars =
                insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime(),
                )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        runtime = MirroringRuntime.get(applicationContext)
        input = findViewById(R.id.push_text_input)
        field = findViewById(R.id.push_text_field)
        push = findViewById(R.id.push_text_action)
        picker = findViewById(R.id.push_text_target_input)
        choice = findViewById(R.id.push_text_target)
        target = savedInstanceState?.getString("target")
        if (savedInstanceState == null) {
            intent.getStringExtra(RECEIVED_TEXT)?.let(expanded::add)
        } else {
            savedInstanceState.getStringArrayList("expanded")?.let(expanded::addAll)
        }
        findViewById<Button>(R.id.push_text_allow).setOnClickListener {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        }
        field.doAfterTextChanged { checkText() }
        if (savedInstanceState == null && intent.action == Intent.ACTION_SEND) field.setText(sharedText(intent))
        checkText()
        push.setOnClickListener {
            val text = field.text.toString()
            val browserId = target
            push.isEnabled = false
            // Text typed meanwhile would be cleared with the pushed text.
            field.isEnabled = false
            change(R.string.push_text_failed) {
                try {
                    runtime.pushText(text, browserId)
                    field.text.clear()
                } finally {
                    field.isEnabled = true
                }
            }
        }
        val reset = AndroidPhoneSecurityReset.get(applicationContext)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(runtime.mirror.status, reset.status, runtime.receivedTextVersion) { status, reset, _ -> status to reset }
                    .collect { (status, reset) ->
                        showStatus(status, reset)
                        showTexts()
                    }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("target", target)
        outState.putStringArrayList("expanded", ArrayList(expanded))
    }

    override fun onResume() {
        super.onResume()
        // Access may have changed in the system settings.
        runtime.changed()
        showStatus(runtime.mirror.status.value, AndroidPhoneSecurityReset.get(applicationContext).status.value)
    }

    private fun checkText() {
        val text = field.text.toString()
        val length = PushedText.characters(text)
        val numbers = NumberFormat.getIntegerInstance()
        input.error =
            if (length > PushedText.MAX_CHARACTERS) {
                getString(R.string.push_text_too_long, numbers.format(length), numbers.format(PushedText.MAX_CHARACTERS))
            } else {
                null
            }
        push.isEnabled = text.isNotBlank() && length <= PushedText.MAX_CHARACTERS
        // Android crashes an app whose saved screen state is too large; pushable text always fits.
        field.isSaveEnabled = text.length <= 2 * PushedText.MAX_CHARACTERS
    }

    /** Runs a change to the pushed texts, then shows the list, or the real reason it failed. */
    private fun change(
        failure: Int,
        block: suspend () -> Unit,
    ) {
        lifecycleScope.launch {
            try {
                block()
                showTexts()
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                checkText()
                input.error = getString(failure, failureReason(exception))
            }
        }
    }

    private fun showStatus(
        status: MirroringStatus,
        reset: PhoneResetStatus,
    ) {
        val platform = runtime.platform
        val blocker = pushTextBlocker(platform.undecided, platform.enabled, platform.hasAccess(), status.readiness)
        push.isVisible = blocker == null
        findViewById<View>(R.id.push_text_blocked).isVisible = blocker == null && ReceivedTextNotifications(this).blocked()
        showPicker()
        val shown = mirroringHomeStatus(blocker?.let { status.copy(readiness = it) } ?: status, reset)
        val problem = blocker != null || shown.tone == StatusTone.ACTION || shown.tone == StatusTone.FAILED
        findViewById<View>(R.id.push_text_problem).isVisible = problem
        if (problem) findViewById<StatusCard>(R.id.push_text_status).show(shown.content(this, run = ::run))
    }

    private fun targetName(browserId: String?): String =
        if (browserId == null) {
            getString(R.string.push_text_all)
        } else {
            getString(R.string.browsers_label, browsers[browserId] ?: getString(R.string.browsers_unnamed), browserId.take(8))
        }

    private fun showPicker() {
        picker.isVisible = push.isVisible && browsers.size > 1
    }

    private fun showBrowsers(paired: Map<String, String?>) {
        // Replacing unchanged choices would close the open list.
        if (paired != browsers) {
            browsers = paired
            val choices = listOf(null) + paired.keys.sortedBy(::targetName)
            choice.setSimpleItems(choices.map(::targetName).toTypedArray())
            choice.setOnItemClickListener { _, _, position, _ -> target = choices[position] }
        }
        if (paired.size < 2 || target !in paired) target = null
        choice.setText(targetName(target), false)
        showPicker()
    }

    private suspend fun showTexts() {
        val pushed: List<PushedText>
        val received: List<ReceivedText>
        try {
            showBrowsers(withContext(Dispatchers.IO) { runtime.platform.pairedBrowsers() })
            pushed = runtime.platform.pushedTexts()
            received = runtime.platform.receivedTexts()
        } catch (exception: Exception) {
            if (exception is CancellationException) throw exception
            input.error = getString(R.string.push_text_unreadable, failureReason(exception))
            return
        }
        val rows = findViewById<LinearLayout>(R.id.push_text_rows)
        rows.removeAllViews()
        val views =
            pushed.map { text ->
                val state = if (text.synced) time(text.pushedAt) else getString(R.string.push_text_waiting)
                text.pushedAt to
                    row(rows, text.id, text.text, getString(R.string.push_text_state, state, targetName(text.browserId))) {
                        runtime.removePushedText(text.id)
                    }
            } +
                received.map { text ->
                    val from = getString(R.string.received_text_from, targetName(text.browserId))
                    val view =
                        row(rows, text.id, text.text, getString(R.string.push_text_state, time(text.sentAt), from)) {
                            runtime.removeReceivedText(text.id)
                        }
                    view.findViewById<Button>(R.id.text_copy).apply {
                        isVisible = true
                        contentDescription = getString(R.string.received_text_copy_label, text.text.trim())
                        setOnClickListener { copyText(this@PushTextActivity, text.text) }
                    }
                    text.sentAt to view
                }
        views.sortedByDescending { it.first }.forEach { rows.addView(it.second) }
        // An empty panel would show as a bare outline.
        rows.isVisible = rows.isNotEmpty()
    }

    private fun time(at: Long) = DateFormat.getTimeFormat(this).format(Date(at))

    private fun row(
        rows: LinearLayout,
        id: String,
        text: String,
        state: String,
        remove: suspend () -> Unit,
    ): View {
        val view = LayoutInflater.from(this).inflate(R.layout.item_text, rows, false)
        val title = view.findViewById<TextView>(R.id.setting_title)
        title.text = text.trim()
        val more = view.findViewById<Button>(R.id.text_more)

        fun render() {
            title.maxLines = if (id in expanded) Int.MAX_VALUE else COLLAPSED_LINES
            more.setText(if (id in expanded) R.string.received_text_less else R.string.received_text_more)
        }
        render()
        // Only a laid out text knows whether it is cut off; an expanded one is longer than the cut.
        title.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val layout = title.layout ?: return@addOnLayoutChangeListener
            val long = layout.lineCount > COLLAPSED_LINES || layout.getEllipsisCount(layout.lineCount - 1) > 0
            if (more.isVisible != long) more.post { more.isVisible = long }
        }
        more.setOnClickListener {
            if (!expanded.remove(id)) expanded.add(id)
            render()
        }
        view.findViewById<TextView>(R.id.setting_subtitle).text = state
        view.findViewById<Button>(R.id.text_remove).apply {
            contentDescription = getString(R.string.push_text_remove_label, text.trim())
            setOnClickListener {
                isEnabled = false
                change(R.string.push_text_remove_failed, remove)
            }
        }
        return view
    }

    private fun run(action: HomeAction) {
        when (action) {
            HomeAction.OPEN_NOTIFICATION_ACCESS -> openNotificationAccess()
            HomeAction.SELECT_APPS -> startActivity(Intent(this, MirroringAppsActivity::class.java))
            HomeAction.PAIR_BROWSER -> startActivity(SetupActivity.pairBrowser(this))
            HomeAction.REVIEW_BROWSERS -> startActivity(Intent(this, PairedBrowsersActivity::class.java))
            HomeAction.OPEN_MIRRORING -> startActivity(Intent(this, MirroringActivity::class.java))
            HomeAction.SYNC_NOW -> runtime.syncNow()
            // mirroringHomeStatus never offers these.
            HomeAction.SET_UP, HomeAction.SET_UP_AGAIN, HomeAction.RETRY_CONNECTION, HomeAction.OPEN_PHONE_CONNECTION -> Unit
        }
    }

    companion object {
        /** The received text whose notification was tapped. */
        const val RECEIVED_TEXT = "received-text"
        private const val COLLAPSED_LINES = 2
    }
}
