package dev.phonerelay

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.text.format.DateFormat
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isNotEmpty
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.util.Date

/** What the phone knows of its own connection: the last check, or why it could not check. [retrying]: the owner's own check runs. */
internal class PhoneConnection(val status: ConnectionStatus, val checkFailure: String?, val retrying: Boolean)

/**
 * The chat with the paired browsers, in `activity_chat`: the status, a card for a problem, the pushed and received
 * texts, and the box that pushes one. Without texts the status fills the middle. [connection] is null on a screen
 * that follows only mirroring.
 */
internal class ChatPanel(
    private val activity: ComponentActivity,
    savedInstanceState: Bundle?,
    private val run: (HomeAction) -> Unit,
    private val connection: (() -> PhoneConnection)? = null,
) {
    private val foot: View

    init {
        val transparent = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT)
        activity.enableEdgeToEdge(transparent, transparent)
        activity.setContentView(R.layout.activity_chat)
        foot = activity.findViewById(R.id.chat_foot)
        ViewCompat.setOnApplyWindowInsetsListener(activity.findViewById(R.id.screen)) { view, insets ->
            val bars =
                insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime(),
                )
            view.updatePadding(bars.left, bars.top, bars.right)
            // The box's card reaches the bottom edge, or the keyboard.
            foot.updatePadding(bottom = bars.bottom)
            insets
        }
    }

    private val runtime = MirroringRuntime.get(activity.applicationContext)
    private val reset = AndroidPhoneSecurityReset.get(activity.applicationContext)
    private val problem = activity.findViewById<MaterialCardView>(R.id.chat_problem)
    private val relay = activity.findViewById<RelayLine>(R.id.home_relay)
    private val rest = activity.findViewById<View>(R.id.chat_rest)
    private val header = activity.findViewById<View>(R.id.chat_header)
    private val line = activity.findViewById<TextView>(R.id.chat_status)
    private val thread = activity.findViewById<ScrollView>(R.id.chat_thread)
    private val rows = activity.findViewById<LinearLayout>(R.id.push_text_rows)
    private val box = activity.findViewById<View>(R.id.chat_box)
    val field: EditText = activity.findViewById(R.id.push_text_field)
    private val push = activity.findViewById<Button>(R.id.push_text_action)
    private val error = activity.findViewById<TextView>(R.id.push_text_error)
    private val picker = activity.findViewById<View>(R.id.push_text_target_row)
    private val choice = activity.findViewById<MaterialAutoCompleteTextView>(R.id.push_text_target)
    private var browsers = emptyMap<String, String?>()

    /** False until the texts have been read once, or could not be. */
    private var loaded = false

    /** The error says that the texts could not be read. */
    private var unreadable = false

    /** The browser the next push goes to, or null for all of them. */
    private var target: String? = savedInstanceState?.getString("target")

    /** The texts shown whole. */
    private val expanded = mutableSetOf<String>()

    /** The texts longer than the cut. Remembered, so texts read again keep their height and the chat its place. */
    private val long = mutableSetOf<String>()

    /** The text to keep at the top, at [revealedAt], until the owner scrolls. */
    private var revealed: String? = null
    private var revealedAt = 0

    /** The newest text stays in view until the owner scrolls away from it. */
    private var atEnd = true

    init {
        savedInstanceState?.getStringArrayList("expanded")?.let(expanded::addAll)
        activity.findViewById<Button>(R.id.push_text_allow).setOnClickListener {
            activity.startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName),
            )
        }
        thread.setOnScrollChangeListener { _, _, y, _, _ ->
            if (y != revealedAt) revealed = null
            atEnd = revealed == null && !thread.canScrollVertically(1)
        }
        // A new text, a longer one and the keyboard all move the end.
        for (view in listOf(thread, rows)) {
            view.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                if (bottom - top != oldBottom - oldTop) thread.post(::keepPlace)
            }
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
                    revealed = null
                    atEnd = true
                } finally {
                    field.isEnabled = true
                }
            }
        }
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(runtime.mirror.status, reset.status, runtime.receivedTextVersion) { _, _, _ -> }.collect {
                    render()
                    readTexts()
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
        render()
    }

    fun expand(id: String) {
        expanded.add(id)
    }

    fun reveal(id: String) {
        revealed = id
    }

    private fun keepPlace() {
        val text = revealed?.let { id -> (0 until rows.childCount).map(rows::getChildAt).firstOrNull { it.tag == id } }
        if (text != null) {
            atEnd = false
            revealedAt = text.top.coerceAtMost(rows.height - thread.height).coerceAtLeast(0)
            thread.scrollTo(0, revealedAt)
        } else if (atEnd) {
            thread.scrollTo(0, rows.height)
        }
    }

    private fun checkText() {
        val text = field.text.toString()
        val length = PushedText.characters(text)
        val numbers = NumberFormat.getIntegerInstance()
        showError(
            if (length > PushedText.MAX_CHARACTERS) {
                activity.getString(R.string.push_text_too_long, numbers.format(length), numbers.format(PushedText.MAX_CHARACTERS))
            } else {
                null
            },
        )
        push.isEnabled = field.isEnabled && text.isNotBlank() && length <= PushedText.MAX_CHARACTERS
        // Android crashes an app whose saved screen state is too large; pushable text always fits.
        field.isSaveEnabled = text.length <= 2 * PushedText.MAX_CHARACTERS
    }

    /** Outside the box, so a failure shows while the box is hidden. */
    private fun showError(text: String?) {
        error.text = text
        error.isVisible = text != null
        showFoot()
    }

    /** The card behind the box, only while there is something on it. */
    private fun showFoot() {
        foot.background = if (box.isVisible || error.isVisible) activity.getDrawable(R.drawable.chat_foot) else null
    }

    /** Runs a change to the pushed texts, then shows them, or the real reason it failed. */
    private fun change(
        failure: Int,
        block: suspend () -> Unit,
    ) {
        activity.lifecycleScope.launch {
            try {
                block()
                // An earlier failure is settled.
                checkText()
                readTexts()
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                checkText()
                showError(activity.getString(failure, failureReason(exception)))
            }
        }
    }

    fun render(resetStatus: PhoneResetStatus = reset.status.value) {
        val platform = runtime.platform
        val status = runtime.mirror.status.value
        val blocker = pushTextBlocker(platform.undecided, platform.enabled, platform.hasAccess(), status.readiness)
        box.isVisible = blocker == null
        showFoot()
        activity.findViewById<View>(R.id.push_text_blocked).isVisible =
            blocker == null && ReceivedTextNotifications(activity).blocked()
        val mirroring = mirroringHomeStatus(status.copy(readiness = chatReadiness(blocker, status.readiness)), resetStatus)
        val phone = connection?.invoke()
        val phoneStatus = phone?.let { phoneConnectionStatus(it.status, it.checkFailure) }
        // A check the owner asked for stays in view, where another problem would otherwise take its place.
        val shown = phoneStatus?.takeIf { phone?.retrying == true } ?: homeStatus(phoneStatus, mirroring, resetStatus)
        showStatus(
            shown,
            phone?.let { relayHops(it.status, it.checkFailure, status.readiness, resetStatus) },
            HomeAction.OPEN_PHONE_CONNECTION.takeIf { shown === phoneStatus },
        )
    }

    /** Internal for tests and the emulator screenshot showcase. */
    internal fun showStatus(
        status: HomeStatus,
        hops: RelayHops?,
        settings: HomeAction? = null,
    ) {
        val content = status.content(activity, settings, run)
        val details = checkNotNull(content.details)
        val spoken = activity.getString(R.string.status_spoken, activity.getString(content.tone.label), content.headline)
        val colour = ColorStateList.valueOf(activity.getColor(content.tone.color))
        problem.isVisible = content.tone.isProblem
        if (content.tone.isProblem) {
            val failed = content.tone == StatusTone.FAILED
            problem.setCardBackgroundColor(activity.getColor(if (failed) R.color.relay_failure_card else R.color.relay_surface))
            activity.findViewById<ImageView>(R.id.chat_problem_icon).apply {
                setImageResource(content.tone.icon)
                imageTintList = colour
            }
            activity.findViewById<TextView>(R.id.chat_problem_headline).apply {
                setTextIfChanged(content.headline)
                setTextColor(colour)
                contentDescription = spoken
            }
            activity.findViewById<TextView>(R.id.chat_problem_reason).setTextIfChanged(cardReason(content.headline, details.reason))
            if (failed && hops != null) relay.show(hops) else relay.isVisible = false
            showAction(R.id.chat_problem_action, details.action)
            showAction(R.id.chat_problem_settings, details.settings)
        } else {
            val open = View.OnClickListener { StatusDetailsSheet.show(activity, content.headline, details) }
            activity.findViewById<ImageView>(R.id.chat_rest_icon).apply {
                showTone(content.tone, content.loading)
                imageTintList = ColorStateList.valueOf(activity.getColor(R.color.relay_on_soft))
            }
            activity.findViewById<TextView>(R.id.chat_rest_headline).apply {
                setTextIfChanged(content.headline)
                contentDescription = spoken
            }
            line.setTextIfChanged(content.headline)
            line.contentDescription = spoken
            line.showIcon(content.tone.icon(content.loading))
            line.compoundDrawableTintList = colour
            rest.setOnClickListener(open)
            rest.saysDetails(true)
            header.setOnClickListener(open)
        }
        showMiddle()
    }

    private fun showAction(
        id: Int,
        action: StatusAction?,
    ) {
        activity.findViewById<Button>(id).apply {
            isVisible = action != null
            text = action?.label
            setOnClickListener { action?.run?.invoke() }
        }
    }

    /** The status is the card for a problem, the middle without texts, or the line under the name beside them. */
    private fun showMiddle() {
        val texts = rows.isNotEmpty()
        rest.isVisible = loaded && !texts && !problem.isVisible
        thread.isVisible = !rest.isVisible
        line.isVisible = texts && !problem.isVisible
        header.isClickable = line.isVisible
        header.isFocusable = line.isVisible
        header.saysDetails(line.isVisible)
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
        picker.isVisible = browsers.size > 1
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
        activity.findViewById<TextView>(R.id.chat_rest_browsers).apply {
            isVisible = paired.isNotEmpty()
            text = resources.getQuantityString(R.plurals.browsers_status_ready, paired.size, paired.size)
        }
    }

    private suspend fun readTexts() {
        val paired: Map<String, String?>
        val pushed: List<PushedText>
        val received: List<ReceivedText>
        try {
            paired = withContext(Dispatchers.IO) { runtime.platform.pairedBrowsers() }
            pushed = runtime.platform.pushedTexts()
            received = runtime.platform.receivedTexts()
        } catch (exception: Exception) {
            if (exception is CancellationException) throw exception
            showError(activity.getString(R.string.push_text_unreadable, failureReason(exception)))
            unreadable = true
            loaded = true
            showMiddle()
            return
        }
        if (unreadable) {
            unreadable = false
            checkText()
        }
        showTexts(paired, pushed, received)
    }

    /** Internal for the emulator screenshot showcase. */
    internal fun showTexts(
        paired: Map<String, String?>,
        pushed: List<PushedText>,
        received: List<ReceivedText>,
    ) {
        showBrowsers(paired)
        val bubbles = pushed.map { it.pushedAt to pushedBubble(it) } + received.map { it.sentAt to receivedBubble(it) }
        rows.removeAllViews()
        bubbles.sortedBy { it.first }.forEach { rows.addView(it.second) }
        loaded = true
        showMiddle()
    }

    private fun time(at: Long) = DateFormat.getTimeFormat(activity).format(Date(at))

    /** On the right, and paler until it has synced. */
    private fun pushedBubble(text: PushedText): View {
        val state = if (text.synced) time(text.pushedAt) else activity.getString(R.string.push_text_waiting)
        return bubble(
            text.id,
            text.text,
            activity.getString(R.string.push_text_state, state, targetName(text.browserId)),
            if (text.synced) R.color.relay_accent else R.color.relay_soft,
            if (text.synced) R.color.relay_on_accent else R.color.relay_on_soft,
        ) { runtime.removePushedText(text.id) }
    }

    /** On the left, with a copy button. */
    private fun receivedBubble(text: ReceivedText): View {
        val from = activity.getString(R.string.received_text_from, targetName(text.browserId))
        val view =
            bubble(
                text.id,
                text.text,
                activity.getString(R.string.push_text_state, time(text.sentAt), from),
                R.color.relay_surface,
                R.color.relay_text,
                received = true,
            ) { runtime.removeReceivedText(text.id) }
        view.findViewById<Button>(R.id.text_copy).apply {
            isVisible = true
            contentDescription = activity.getString(R.string.received_text_copy_label, text.text.trim())
            setOnClickListener { copyText(activity, text.text) }
        }
        return view
    }

    private fun bubble(
        id: String,
        text: String,
        state: String,
        background: Int,
        foreground: Int,
        received: Boolean = false,
        remove: suspend () -> Unit,
    ): View {
        val view = LayoutInflater.from(activity).inflate(R.layout.item_text, rows, false) as LinearLayout
        view.tag = id
        val inset = (56 * activity.resources.displayMetrics.density).toInt()
        view.gravity = if (received) Gravity.START else Gravity.END
        view.findViewById<View>(R.id.text_bubble).apply {
            setBackgroundResource(if (received) R.drawable.bubble_received else R.drawable.bubble_sent)
            backgroundTintList = ColorStateList.valueOf(activity.getColor(background))
            (layoutParams as LinearLayout.LayoutParams).run { if (received) marginEnd = inset else marginStart = inset }
        }
        val body = view.findViewById<TextView>(R.id.text_body)
        body.text = text.trim()
        body.setTextColor(activity.getColor(foreground))
        val more = view.findViewById<Button>(R.id.text_more)
        more.setTextColor(activity.getColor(foreground))
        more.isVisible = id in long

        fun render() {
            body.maxLines = if (id in expanded) Int.MAX_VALUE else COLLAPSED_LINES
            more.setText(if (id in expanded) R.string.received_text_less else R.string.received_text_more)
        }
        render()
        // Only a laid out text knows whether it is cut off; an expanded one is longer than the cut.
        body.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val layout = body.layout ?: return@addOnLayoutChangeListener
            val cut = layout.lineCount > COLLAPSED_LINES || layout.getEllipsisCount(layout.lineCount - 1) > 0
            if (cut) long.add(id) else long.remove(id)
            if (more.isVisible != cut) more.post { more.isVisible = cut }
        }
        more.setOnClickListener {
            if (!expanded.remove(id)) expanded.add(id)
            // The text being read stays where it is.
            revealed = null
            atEnd = false
            render()
        }
        view.findViewById<TextView>(R.id.text_state).text = state
        view.findViewById<Button>(R.id.text_remove).apply {
            contentDescription = activity.getString(R.string.push_text_remove_label, text.trim())
            setOnClickListener {
                isEnabled = false
                change(R.string.push_text_remove_failed) {
                    try {
                        remove()
                    } finally {
                        isEnabled = true
                    }
                }
            }
        }
        return view
    }

    private companion object {
        const val COLLAPSED_LINES = 6
    }
}
