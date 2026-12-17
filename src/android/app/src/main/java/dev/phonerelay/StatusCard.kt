package dev.phonerelay

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.text.format.DateFormat
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.card.MaterialCardView
import java.util.Date

/** How much a status needs the owner. Each tone has its own icon shape, so none relies on colour alone. */
enum class StatusTone(
    @ColorRes val color: Int,
    @DrawableRes val icon: Int,
    @StringRes val label: Int,
) {
    OK(R.color.tone_ok, R.drawable.ic_tone_ok, R.string.status_tone_ok),
    WAITING(R.color.tone_waiting, R.drawable.ic_tone_waiting, R.string.status_tone_waiting),
    ACTION(R.color.tone_action, R.drawable.ic_tone_action, R.string.status_tone_action),
    FAILED(R.color.tone_failed, R.drawable.ic_tone_failed, R.string.status_tone_failed),
    OFF(R.color.tone_off, R.drawable.ic_tone_off, R.string.status_tone_off),
}

/** The one thing the owner can do about a status, such as opening a settings screen. */
class StatusAction(val label: String, val run: () -> Unit)

/** The reason, the fix if there is one, and a way to the section's settings screen when that is not the fix. */
class StatusDetails(val reason: String, val action: StatusAction? = null, val settings: StatusAction? = null)

/** A headline of at most 40 characters and a subtitle of at most 80; longer text belongs in [details]. */
class StatusContent(
    val headline: String,
    val tone: StatusTone,
    val subtitle: String? = null,
    val details: StatusDetails? = null,
)

/**
 * One prominent status: a tone icon, a headline in the tone's colour (fine is the text colour), and one small
 * meta line with the optional subtitle and the time the status last changed. A changed headline is announced
 * politely to screen readers. With details, a tap opens [StatusDetailsSheet].
 */
class StatusCard
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
        defStyleAttr: Int = R.attr.statusCardStyle,
    ) : MaterialCardView(context, attrs, defStyleAttr) {
        /** Replaced in tests. */
        internal var clock: () -> Long = System::currentTimeMillis

        private val icon: ImageView
        private val headline: TextView
        private val meta: TextView
        private val affordance: ImageView
        private var shown: StatusContent? = null
        private var changedAt = 0L

        init {
            LayoutInflater.from(context).inflate(R.layout.view_status_card, this, true)
            icon = findViewById(R.id.status_icon)
            headline = findViewById(R.id.status_headline)
            meta = findViewById(R.id.status_meta)
            affordance = findViewById(R.id.status_details_affordance)
            affordance.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.relay_faint))
        }

        fun show(content: StatusContent) {
            val previous = shown
            if (previous == null || previous.headline != content.headline || previous.tone != content.tone) changedAt = clock()
            shown = content
            val color = ContextCompat.getColor(context, content.tone.color)
            icon.setImageResource(content.tone.icon)
            icon.imageTintList = ColorStateList.valueOf(color)
            headline.text = content.headline
            headline.setTextColor(color)
            // The live region speaks the tone too, because the icon is not announced on its own.
            headline.contentDescription = context.getString(R.string.status_spoken, context.getString(content.tone.label), content.headline)
            val since = context.getString(R.string.status_since, DateFormat.getTimeFormat(context).format(Date(changedAt)))
            meta.text = content.subtitle?.takeIf { it.isNotEmpty() }?.let { context.getString(R.string.status_meta, it, since) } ?: since
            val details = content.details
            affordance.visibility = if (details == null) View.GONE else View.VISIBLE
            if (details == null) {
                setOnClickListener(null)
                isClickable = false
                isFocusable = false
                ViewCompat.replaceAccessibilityAction(this, AccessibilityActionCompat.ACTION_CLICK, null, null)
            } else {
                setOnClickListener { StatusDetailsSheet.show(context, content.headline, details) }
                // Screen readers say "Double-tap to show details" instead of a bare "activate".
                ViewCompat.replaceAccessibilityAction(
                    this,
                    AccessibilityActionCompat.ACTION_CLICK,
                    context.getString(R.string.status_details),
                    null,
                )
            }
            ViewCompat.setStateDescription(this, context.getString(content.tone.label))
        }
    }

/** The reason behind a status and at most one action, in a bottom sheet over the current screen. */
internal object StatusDetailsSheet {
    // A dialog's content has no parent view to inflate against.
    @SuppressLint("InflateParams")
    fun show(
        context: Context,
        headline: String,
        details: StatusDetails,
    ): BottomSheetDialog {
        val dialog = BottomSheetDialog(context)
        val view = LayoutInflater.from(dialog.context).inflate(R.layout.sheet_status_details, null)
        view.findViewById<TextView>(R.id.status_details_title).apply {
            text = headline
            ViewCompat.setAccessibilityHeading(this, true)
        }
        view.findViewById<TextView>(R.id.status_details_reason).text = details.reason
        for ((id, action) in listOf(R.id.status_details_action to details.action, R.id.status_details_settings to details.settings)) {
            view.findViewById<Button>(id).apply {
                visibility = if (action == null) View.GONE else View.VISIBLE
                text = action?.label
                setOnClickListener {
                    dialog.dismiss()
                    action?.run?.invoke()
                }
            }
        }
        dialog.setContentView(view)
        // A dialog has its own window: keep a secure screen's protection over its details too.
        val secure = context.activity()?.window?.attributes?.flags?.and(WindowManager.LayoutParams.FLAG_SECURE) ?: 0
        if (secure != 0) dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
        return dialog
    }

    private tailrec fun Context.activity(): Activity? =
        when (this) {
            is Activity -> this
            is ContextWrapper -> baseContext.activity()
            else -> null
        }
}
