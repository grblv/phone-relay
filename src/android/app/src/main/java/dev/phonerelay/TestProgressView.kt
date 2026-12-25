package dev.phonerelay

import android.content.Context
import android.content.res.ColorStateList
import android.util.AttributeSet
import android.util.TypedValue
import android.view.LayoutInflater
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.widget.TextViewCompat

/**
 * **Send test notification** progress: posted, observed and uploaded, each done, in progress, stopped or not
 * reached, and a one-line reason. A tap opens the full explanation.
 */
class TestProgressView
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
    ) : LinearLayout(context, attrs) {
        private val steps: List<TextView>
        private val reason: TextView

        init {
            orientation = VERTICAL
            LayoutInflater.from(context).inflate(R.layout.view_test_progress, this, true)
            steps = listOf(R.id.test_step_posted, R.id.test_step_observed, R.id.test_step_uploaded).map { findViewById(it) }
            reason = findViewById(R.id.test_reason)
            findViewById<ImageView>(R.id.test_details_affordance).imageTintList =
                ColorStateList.valueOf(ContextCompat.getColor(context, R.color.relay_muted))
            val ripple = TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
            setBackgroundResource(ripple.resourceId)
            isClickable = true
            isFocusable = true
            ViewCompat.replaceAccessibilityAction(
                this,
                AccessibilityActionCompat.ACTION_CLICK,
                context.getString(R.string.status_details),
                null,
            )
        }

        internal fun show(progress: TestProgress) {
            val states = steps.zip(progress.steps).map { (step, state) -> showStep(step, state) }
            val text = progress.reason(context)
            reason.text = text
            contentDescription =
                context.getString(
                    R.string.test_steps_spoken,
                    steps[0].text,
                    states[0],
                    steps[1].text,
                    states[1],
                    steps[2].text,
                    states[2],
                    text,
                )
            setOnClickListener {
                StatusDetailsSheet.show(context, context.getString(R.string.mirroring_test), StatusDetails(progress.details(context)))
            }
        }
    }

/** Draws one step's icon in its tone above its label and returns the state's spoken label. */
internal fun showStep(
    step: TextView,
    state: StepState,
): String {
    val icon = state.tone.icon(loading = state == StepState.IN_PROGRESS)
    if (step.needsIcon(icon)) {
        step.setCompoundDrawablesRelativeWithIntrinsicBounds(0, icon, 0, 0)
        step.compoundDrawablesRelative[1].startMoving()
    }
    TextViewCompat.setCompoundDrawableTintList(step, ColorStateList.valueOf(ContextCompat.getColor(step.context, state.tone.color)))
    return step.context.getString(state.label).also { ViewCompat.setStateDescription(step, it) }
}
