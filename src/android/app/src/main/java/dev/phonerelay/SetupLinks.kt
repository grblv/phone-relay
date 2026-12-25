package dev.phonerelay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** The phone, receiver and browser joining up as setup connects them. Decorative, and hidden from screen readers. */
internal class SetupLinks
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
    ) : View(context, attrs) {
        private val icons =
            listOf(
                R.drawable.ic_phone,
                R.drawable.ic_receiver,
                R.drawable.ic_browser,
            ).map { context.getDrawable(it)!!.mutate() }
        private val labels =
            listOf(R.string.setup_link_phone, R.string.setup_link_receiver, R.string.setup_link_browser).map(context::getString)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ring =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = dp(2f)
                color = context.getColor(R.color.relay_muted)
                pathEffect = DashPathEffect(floatArrayOf(dp(6f), dp(5f)), 0f)
            }
        private val label =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textAlign = Paint.Align.CENTER
                textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13.5f, resources.displayMetrics)
                color = context.getColor(R.color.relay_muted)
            }
        private val flow =
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 700
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener { invalidate() }
            }
        private var shown = 2
        private var connected = 1
        internal var moving = false
            private set
        private var seen = false

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        /** Shows the first [shown] of the three with [connected] of them joined; [moving] while something is on its way. */
        fun show(
            shown: Int,
            connected: Int,
            moving: Boolean,
        ) {
            if (shown == this.shown && connected == this.connected && moving == this.moving) return
            this.shown = shown
            this.connected = connected
            this.moving = moving
            animateFlow()
            requestLayout()
            invalidate()
        }

        /** Also called as the screen leaves the foreground, where the dots would move unseen. */
        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            seen = isVisible
            animateFlow()
        }

        private fun animateFlow() = if (moving && seen) flow.start() else flow.cancel()

        private fun dp(value: Float) = value * resources.displayMetrics.density

        /** Room at each end for a label wider than its circle. */
        private fun margin() = max(0f, (labels.take(shown).maxOf(label::measureText) - dp(CIRCLE)) / 2)

        private fun fullWidth() = shown * dp(CIRCLE) + (shown - 1) * dp(GAP)

        override fun onMeasure(
            widthMeasureSpec: Int,
            heightMeasureSpec: Int,
        ) {
            val height = dp(CIRCLE) + dp(8f) + label.fontSpacing
            val width = ceil(fullWidth() + 2 * margin()).toInt()
            setMeasuredDimension(resolveSize(width, widthMeasureSpec), resolveSize(height.toInt(), heightMeasureSpec))
        }

        override fun onDraw(canvas: Canvas) {
            // Narrow screens shrink the circles, not the labels.
            val scale = min(1f, (width - 2 * margin()) / fullWidth())
            val radius = dp(CIRCLE) / 2 * scale
            val step = (dp(CIRCLE) + dp(GAP)) * scale
            for (index in 0 until shown) {
                val x = margin() + radius + index * step
                val joined = index < connected
                if (joined) {
                    paint.color = context.getColor(R.color.relay_soft)
                    canvas.drawCircle(x, radius, radius, paint)
                } else {
                    canvas.drawCircle(x, radius, radius - ring.strokeWidth, ring)
                }
                val half = dp(16f) * scale
                icons[index].setTint(context.getColor(if (joined) R.color.relay_on_soft else R.color.relay_muted))
                icons[index].setBounds((x - half).toInt(), (radius - half).toInt(), (x + half).toInt(), (radius + half).toInt())
                icons[index].draw(canvas)
                canvas.drawText(labels[index], x, 2 * radius + dp(8f) - label.fontMetrics.ascent, label)
                if (index > 0) drawDots(canvas, x - step + radius, x - radius, radius, joined)
            }
        }

        private fun drawDots(
            canvas: Canvas,
            start: Float,
            end: Float,
            y: Float,
            joined: Boolean,
        ) {
            paint.color = context.getColor(if (joined) R.color.relay_accent else R.color.relay_muted)
            val space = (end - start) / DOTS
            val offset = if (moving) flow.animatedValue as Float else 0.5f
            for (dot in 0 until DOTS) canvas.drawCircle(start + (dot + offset) * space, y, dp(if (joined) 2.6f else 2f), paint)
        }

        private companion object {
            const val CIRCLE = 74f
            const val GAP = 44f
            const val DOTS = 3
        }
    }
