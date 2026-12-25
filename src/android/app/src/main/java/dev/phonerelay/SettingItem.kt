package dev.phonerelay

import android.content.Context
import android.content.res.ColorStateList
import android.util.AttributeSet
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.Checkable
import android.widget.CompoundButton
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import androidx.core.content.ContextCompat

/**
 * One settings row: a one-line title, at most a one-line subtitle, and an optional details button that opens
 * the full explanation in [StatusDetailsSheet]. A toggle row changes its switch when tapped; a link row shows
 * a chevron. Screen readers hear a toggle row as one switch with its title and subtitle.
 */
class SettingItem
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
        defStyleAttr: Int = 0,
    ) : LinearLayout(context, attrs, defStyleAttr) {
        private val title: TextView
        private val subtitle: TextView
        private val info: ImageButton
        private val switch: CompoundButton
        private val toggle: Boolean
        private var onToggle: ((Boolean) -> Unit)? = null

        init {
            orientation = HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = (56 * resources.displayMetrics.density).toInt()
            LayoutInflater.from(context).inflate(R.layout.view_setting_item, this, true)
            title = findViewById(R.id.setting_title)
            subtitle = findViewById(R.id.setting_subtitle)
            info = findViewById(R.id.setting_info)
            switch = findViewById(R.id.setting_switch)
            val kind: Int
            context.obtainStyledAttributes(attrs, R.styleable.SettingItem).apply {
                title.text = getString(R.styleable.SettingItem_settingTitle)
                setSubtitle(getString(R.styleable.SettingItem_settingSubtitle))
                kind = getInt(R.styleable.SettingItem_settingKind, KIND_LINK)
                recycle()
            }
            toggle = kind == KIND_TOGGLE
            switch.visibility = if (toggle) View.VISIBLE else View.GONE
            findViewById<ImageView>(R.id.setting_chevron).apply {
                visibility = if (kind == KIND_LINK) View.VISIBLE else View.GONE
                imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.relay_muted))
            }
            info.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.relay_muted))
            info.contentDescription = context.getString(R.string.setting_about, title.text)
            val ripple = TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
            setBackgroundResource(ripple.resourceId)
            isClickable = true
            isFocusable = true
            if (toggle) {
                switch.setOnCheckedChangeListener { _, checked -> onToggle?.invoke(checked) }
                super.setOnClickListener { if (isEnabled) switch.toggle() }
            }
            // android:enabled="false" sets the flag without calling setEnabled, so dim the children here.
            if (!isEnabled) isEnabled = false
        }

        val isChecked: Boolean get() = switch.isChecked

        /** [spoken]: the text answers a tap on this row, so screen readers read it out. [loading]: what was asked for is under way. */
        fun setSubtitle(
            text: String?,
            spoken: Boolean = false,
            loading: Boolean = false,
        ) {
            subtitle.showIcon(if (loading) StatusTone.WAITING.icon(loading = true) else null)
            subtitle.accessibilityLiveRegion = if (spoken) ACCESSIBILITY_LIVE_REGION_POLITE else ACCESSIBILITY_LIVE_REGION_NONE
            subtitle.setTextIfChanged(text)
            subtitle.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
        }

        fun setSubtitle(resource: Int) = setSubtitle(context.getString(resource))

        /** Shows a details button that opens [details] under this row's title. */
        fun setDetails(details: StatusDetails) {
            info.visibility = View.VISIBLE
            info.setOnClickListener { StatusDetailsSheet.show(context, title.text.toString(), details) }
        }

        /** Called when the owner changes the switch, never by [setChecked]. */
        fun setOnToggle(listener: (Boolean) -> Unit) {
            onToggle = listener
        }

        fun setChecked(checked: Boolean) {
            val listener = onToggle
            onToggle = null
            switch.isChecked = checked
            onToggle = listener
        }

        /** The details button stays usable so a fixed setting can still say why. */
        override fun setEnabled(enabled: Boolean) {
            super.setEnabled(enabled)
            title.isEnabled = enabled
            subtitle.isEnabled = enabled
            switch.isEnabled = enabled
            title.alpha = if (enabled) 1f else DISABLED_ALPHA
            subtitle.alpha = if (enabled) 1f else DISABLED_ALPHA
            switch.alpha = if (enabled) 1f else DISABLED_ALPHA
        }

        override fun getAccessibilityClassName(): CharSequence = if (toggle) Switch::class.java.name else Button::class.java.name

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            if (toggle) {
                info.isCheckable = true
                info.isChecked = switch.isChecked
            }
        }

        private companion object {
            const val KIND_TOGGLE = 0
            const val KIND_LINK = 1
            const val DISABLED_ALPHA = 0.5f
        }
    }

/** A list row whose switch shows the list's checked state, heard as one switch by screen readers. */
class CheckableSettingRow
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
    ) : LinearLayout(context, attrs),
        Checkable {
        private val switch: CompoundButton by lazy { findViewById(R.id.setting_switch) }

        override fun isChecked(): Boolean = switch.isChecked

        override fun setChecked(checked: Boolean) {
            switch.isChecked = checked
        }

        override fun toggle() = switch.toggle()

        override fun getAccessibilityClassName(): CharSequence = Switch::class.java.name

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.isCheckable = true
            info.isChecked = isChecked
        }
    }
