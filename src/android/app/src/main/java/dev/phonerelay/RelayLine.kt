package dev.phonerelay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * The relay row: this phone, the receiver and the browsers as three labelled dots joined by two lines. A fine
 * part is a filled neutral dot and a fine link a solid line. A part that is waiting, needs the owner, failed or
 * is off is a dot in its tone, and a broken link is dashed in its tone. A part this phone cannot see is a hollow
 * ring beside a faint dashed line. Screen readers hear the row as one sentence. When the labels do not fit
 * beside the dots, they move under them. The row shows only on a break: while every part and link is fine it is
 * gone, and the statuses beside it carry the state.
 */
class RelayLine
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
    ) : View(context, attrs) {
        private val density = resources.displayMetrics.density
        internal val dotRadius = 4 * density
        internal val ringWidth = 1.5f * density
        private val labelGap = 7 * density
        private val spacing = 10 * density
        private val rowGap = 6 * density
        private val minimumLink = 16 * density
        private val dash = 4 * density
        private val dashGap = 3 * density
        private val labels = listOf(R.string.relay_phone, R.string.relay_receiver, R.string.relay_browsers).map(context::getString)
        private val text =
            TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = Typeface.SANS_SERIF
                textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
                color = ContextCompat.getColor(context, R.color.relay_muted)
            }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.BUTT }

        // The text never changes size while the view lives, so measure it once.
        private val labelWidths = FloatArray(3) { text.measureText(labels[it]) }
        private val metrics = text.fontMetrics

        /** The width the dots and labels need on one line, without the links. */
        private val hopsWidth = labelWidths.sum() + 3 * (2 * dotRadius + labelGap) + 4 * spacing
        private val textHeight = metrics.descent - metrics.ascent
        private var hops = RelayHops(HopState.UNKNOWN, HopState.UNKNOWN, HopState.UNKNOWN, HopState.UNKNOWN, HopState.UNKNOWN)

        // Where the last layout put each dot and link, in view coordinates; read by tests.
        internal val hopCentres = FloatArray(3)
        internal val linkStarts = FloatArray(2)
        internal val linkEnds = FloatArray(2)
        internal var lineY = 0f
            private set
        private val labelStarts = FloatArray(3)
        private var baseline = 0f

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            show(hops)
        }

        fun show(hops: RelayHops) {
            this.hops = hops
            visibility =
                if (listOf(hops.phone, hops.phoneLink, hops.receiver, hops.browserLink, hops.browsers).all {
                        it == HopState.OK
                    }
                ) {
                    GONE
                } else {
                    VISIBLE
                }
            contentDescription = spoken()
            invalidate()
        }

        private fun word(state: HopState) = context.getString(state.word)

        // The link to the receiver is said only when it differs from the phone, such as a failed upload.
        private fun spoken(): String =
            if (hops.phoneLink == hops.phone) {
                context.getString(R.string.relay_spoken, word(hops.phone), word(hops.receiver), word(hops.browsers))
            } else {
                context.getString(
                    R.string.relay_spoken_link,
                    word(hops.phone),
                    word(hops.phoneLink),
                    word(hops.receiver),
                    word(hops.browsers),
                )
            }

        private fun fitsOnOneLine(width: Int) = width - paddingLeft - paddingRight - hopsWidth >= 2 * minimumLink

        override fun onMeasure(
            widthMeasureSpec: Int,
            heightMeasureSpec: Int,
        ) {
            val natural = ceil(hopsWidth + 2 * minimumLink).toInt() + paddingLeft + paddingRight
            val width = resolveSize(natural, widthMeasureSpec)
            val content = if (fitsOnOneLine(width)) max(2 * dotRadius, textHeight) else 2 * dotRadius + rowGap + textHeight
            setMeasuredDimension(width, resolveSize(ceil(content).toInt() + paddingTop + paddingBottom, heightMeasureSpec))
        }

        override fun onLayout(
            changed: Boolean,
            left: Int,
            top: Int,
            right: Int,
            bottom: Int,
        ) {
            val start = paddingLeft.toFloat()
            val end = (width - paddingRight).toFloat()
            if (fitsOnOneLine(width)) {
                lineY = paddingTop + (height - paddingTop - paddingBottom) / 2f
                baseline = lineY - (metrics.ascent + metrics.descent) / 2
                val link = (end - start - hopsWidth) / 2
                var x = start
                for (hop in 0..2) {
                    hopCentres[hop] = x + dotRadius
                    labelStarts[hop] = x + 2 * dotRadius + labelGap
                    x = labelStarts[hop] + labelWidths[hop]
                    if (hop < 2) {
                        linkStarts[hop] = x + spacing
                        linkEnds[hop] = x + spacing + link
                        x = linkEnds[hop] + spacing
                    }
                }
            } else {
                // Dots at the start, middle and end, each label under its dot.
                lineY = paddingTop + dotRadius
                baseline = lineY + dotRadius + rowGap - metrics.ascent
                hopCentres[0] = start + dotRadius
                hopCentres[1] = (start + end) / 2
                hopCentres[2] = end - dotRadius
                labelStarts[0] = start
                labelStarts[1] = hopCentres[1] - labelWidths[1] / 2
                labelStarts[2] = end - labelWidths[2]
                for (link in 0..1) {
                    linkStarts[link] = hopCentres[link] + dotRadius + spacing
                    linkEnds[link] = hopCentres[link + 1] - dotRadius - spacing
                }
            }
            if (layoutDirection == LAYOUT_DIRECTION_RTL) {
                for (hop in 0..2) {
                    hopCentres[hop] = width - hopCentres[hop]
                    labelStarts[hop] = width - labelStarts[hop] - labelWidths[hop]
                }
                for (link in 0..1) {
                    val mirroredStart = width - linkEnds[link]
                    linkEnds[link] = width - linkStarts[link]
                    linkStarts[link] = mirroredStart
                }
            }
        }

        override fun onDraw(canvas: Canvas) {
            drawLink(canvas, linkStarts[0], linkEnds[0], hops.phoneLink)
            drawLink(canvas, linkStarts[1], linkEnds[1], hops.browserLink)
            drawDot(canvas, hopCentres[0], hops.phone)
            drawDot(canvas, hopCentres[1], hops.receiver)
            drawDot(canvas, hopCentres[2], hops.browsers)
            for (hop in 0..2) canvas.drawText(labels[hop], labelStarts[hop], baseline, text)
        }

        private fun colour(state: HopState) = ContextCompat.getColor(context, state.tone?.color ?: R.color.relay_unknown)

        private fun drawDot(
            canvas: Canvas,
            x: Float,
            state: HopState,
        ) {
            paint.color = colour(state)
            if (state == HopState.UNKNOWN) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = ringWidth
                canvas.drawCircle(x, lineY, dotRadius - ringWidth / 2, paint)
            } else {
                paint.style = Paint.Style.FILL
                canvas.drawCircle(x, lineY, dotRadius, paint)
            }
        }

        // Solid where the link works, dashed in the tone where it breaks, faintly dashed where it cannot be seen.
        private fun drawLink(
            canvas: Canvas,
            start: Float,
            end: Float,
            state: HopState,
        ) {
            val neutral = state == HopState.OK || state == HopState.UNKNOWN
            paint.style = Paint.Style.STROKE
            paint.color = if (neutral) ContextCompat.getColor(context, R.color.relay_line) else colour(state)
            paint.strokeWidth = if (neutral) density else 2 * density
            if (state == HopState.OK) {
                canvas.drawLine(start, lineY, end, lineY, paint)
                return
            }
            var x = start
            while (x < end) {
                canvas.drawLine(x, lineY, min(x + dash, end), lineY, paint)
                x += dash + dashGap
            }
        }
    }
