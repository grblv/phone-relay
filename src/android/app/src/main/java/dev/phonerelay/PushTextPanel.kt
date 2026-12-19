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

/**
 * The push text field, its browser choice and the list of pushed and received texts, in `view_push_text`.
 * [showsProblem] is false where the screen already shows the mirroring status: there a problem hides the field instead,
 * and [heading] shows only while the field or a text does.
 */
internal class PushTextPanel(
    private val activity: ComponentActivity,
    savedInstanceState: Bundle?,
    private val showsProblem: Boolean,
    private val heading: View? = null,
) {
    private val runtime = MirroringRuntime.get(activity.applicationContext)
    private val input = activity.findViewById<TextInputLayout>(R.id.push_text_input)
    val field: EditText = activity.findViewById(R.id.push_text_field)
    private val push = activity.findViewById<Button>(R.id.push_text_action)
    private val picker = activity.findViewById<TextInputLayout>(R.id.push_text_target_input)
    private val choice = activity.findViewById<MaterialAutoCompleteTextView>(R.id.push_text_target)
    private val rows = activity.findViewById<LinearLayout>(R.id.push_text_rows)
    private var browsers = emptyMap<String, String?>()

    /** The browser the next push goes to, or null for all of them. */
    private var target: String? = savedInstanceState?.getString("target")

    /** The listed texts shown whole. */
    val expanded = mutableSetOf<String>()

    init {
        savedInstanceState?.getStringArrayList("expanded")?.let(expanded::addAll)
        activity.findViewById<Button>(R.id.push_text_allow).setOnClickListener {
            activity.startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName),
            )
        }
        field.doAfterTextChanged { checkText() }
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
        val reset = AndroidPhoneSecurityReset.get(activity.applicationContext)
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(runtime.mirror.status, reset.status, runtime.receivedTextVersion) { status, reset, _ -> status to reset }
                    .collect { (status, reset) ->
                        showStatus(status, reset)
                        showTexts()
                    }
            }
        }
    }

    fun save(outState: Bundle) {
        outState.putString("target", target)
        outState.putStringArrayList("expanded", ArrayList(expanded))
    }

    fun resume() {
        // Access may have changed in the system settings.
        runtime.changed()
        showStatus(runtime.mirror.status.value, AndroidPhoneSecurityReset.get(activity.applicationContext).status.value)
    }

    private fun checkText() {
        val text = field.text.toString()
        val length = PushedText.characters(text)
        val numbers = NumberFormat.getIntegerInstance()
        input.error =
            if (length > PushedText.MAX_CHARACTERS) {
                activity.getString(R.string.push_text_too_long, numbers.format(length), numbers.format(PushedText.MAX_CHARACTERS))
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
        activity.lifecycleScope.launch {
            try {
                block()
                showTexts()
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                checkText()
                input.error = activity.getString(failure, failureReason(exception))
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
        if (!showsProblem) input.isVisible = push.isVisible
        activity.findViewById<View>(R.id.push_text_blocked).isVisible =
            blocker == null && ReceivedTextNotifications(activity).blocked()
        showPicker()
        showHeading()
        if (!showsProblem) return
        val shown = mirroringHomeStatus(blocker?.let { status.copy(readiness = it) } ?: status, reset)
        val problem = blocker != null || shown.tone == StatusTone.ACTION || shown.tone == StatusTone.FAILED
        activity.findViewById<View>(R.id.push_text_problem).isVisible = problem
        if (problem) activity.findViewById<StatusCard>(R.id.push_text_status).show(shown.content(activity, run = ::run))
    }

    private fun targetName(browserId: String?): String =
        if (browserId == null) {
            activity.getString(R.string.push_text_all)
        } else {
            activity.getString(
                R.string.browsers_label,
                browsers[browserId] ?: activity.getString(R.string.browsers_unnamed),
                browserId.take(8),
            )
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
            input.error = activity.getString(R.string.push_text_unreadable, failureReason(exception))
            return
        }
        rows.removeAllViews()
        val views =
            pushed.map { text ->
                val state = if (text.synced) time(text.pushedAt) else activity.getString(R.string.push_text_waiting)
                text.pushedAt to
                    row(rows, text.id, text.text, activity.getString(R.string.push_text_state, state, targetName(text.browserId))) {
                        runtime.removePushedText(text.id)
                    }
            } +
                received.map { text ->
                    val from = activity.getString(R.string.received_text_from, targetName(text.browserId))
                    val view =
                        row(rows, text.id, text.text, activity.getString(R.string.push_text_state, time(text.sentAt), from)) {
                            runtime.removeReceivedText(text.id)
                        }
                    view.findViewById<Button>(R.id.text_copy).apply {
                        isVisible = true
                        contentDescription = activity.getString(R.string.received_text_copy_label, text.text.trim())
                        setOnClickListener { copyText(activity, text.text) }
                    }
                    text.sentAt to view
                }
        views.sortedByDescending { it.first }.forEach { rows.addView(it.second) }
        // An empty panel would show as a bare outline.
        rows.isVisible = rows.isNotEmpty()
        showHeading()
    }

    private fun showHeading() {
        heading?.isVisible = input.isVisible || rows.isVisible
    }

    private fun time(at: Long) = DateFormat.getTimeFormat(activity).format(Date(at))

    private fun row(
        rows: LinearLayout,
        id: String,
        text: String,
        state: String,
        remove: suspend () -> Unit,
    ): View {
        val view = LayoutInflater.from(activity).inflate(R.layout.item_text, rows, false)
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
            contentDescription = activity.getString(R.string.push_text_remove_label, text.trim())
            setOnClickListener {
                isEnabled = false
                change(R.string.push_text_remove_failed, remove)
            }
        }
        return view
    }

    private fun run(action: HomeAction) {
        when (action) {
            HomeAction.OPEN_NOTIFICATION_ACCESS -> activity.openNotificationAccess()
            HomeAction.SELECT_APPS -> activity.startActivity(Intent(activity, MirroringAppsActivity::class.java))
            HomeAction.PAIR_BROWSER -> activity.startActivity(SetupActivity.pairBrowser(activity))
            HomeAction.REVIEW_BROWSERS -> activity.startActivity(Intent(activity, PairedBrowsersActivity::class.java))
            HomeAction.OPEN_MIRRORING -> activity.startActivity(Intent(activity, MirroringActivity::class.java))
            HomeAction.SYNC_NOW -> runtime.syncNow()
            // mirroringHomeStatus never offers these.
            HomeAction.SET_UP, HomeAction.SET_UP_AGAIN, HomeAction.RETRY_CONNECTION, HomeAction.OPEN_PHONE_CONNECTION -> Unit
        }
    }

    private companion object {
        const val COLLAPSED_LINES = 2
    }
}
