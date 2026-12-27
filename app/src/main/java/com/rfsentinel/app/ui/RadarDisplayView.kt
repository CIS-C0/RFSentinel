package com.rfsentinel.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import com.rfsentinel.app.esp.RadarAlert
import com.rfsentinel.app.esp.V1Protocol.Arrow
import kotlin.math.ceil
import kotlin.math.min

/**
 * One signal as a Uniden R8 shows it, in its factory colours: a red arrow, the band in the colour of the strength, the
 * frequency in amber and 8 strength bars, grey when muted. On black in every theme: the colours are made for it.
 */
class RadarDisplayView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private var alert: RadarAlert? = null
    private var small = false
    private val dp = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
    private val path = Path()

    fun set(a: RadarAlert, small: Boolean) {
        if (a == alert && small == this.small) return
        alert = a; this.small = small
        requestLayout(); invalidate()
    }

    private fun band(a: RadarAlert) = if (a.laser) "LASER" else a.band
    private fun ghz(a: RadarAlert) = a.ghz?.takeIf { !a.laser }?.let { String.format(java.util.Locale.US, "%.3f", it) }

    /** Where the text starts at [size]: the arrow comes first. */
    private fun textStart(a: RadarAlert, size: Float) = PAD * dp + when (arrow(a)) { null -> 0f; Arrow.SIDE -> size * 1.5f + GAP * dp; else -> size * 0.95f + GAP * dp }
    private fun textWidth(a: RadarAlert, size: Float): Float {
        text.textSize = size
        var w = text.measureText(band(a))
        ghz(a)?.let { w += size * 0.35f + text.measureText(it); text.textSize = size * 0.55f; w += size * 0.12f + text.measureText("GHz") }
        return w
    }
    private fun widthAt(a: RadarAlert, size: Float) = textStart(a, size) + maxOf(textWidth(a, size), size * 4) + PAD * dp

    private var size = 0f

    override fun onMeasure(w: Int, h: Int) {
        val a = alert ?: return setMeasuredDimension(0, 0)
        size = (if (small) 16f else 21f) * resources.displayMetrics.scaledDensity
        // Large text on a narrow screen: smaller, never cut off.
        val room = if (MeasureSpec.getMode(w) == MeasureSpec.UNSPECIFIED) Float.MAX_VALUE else MeasureSpec.getSize(w).toFloat()
        while (size > 8 * dp && widthAt(a, size) > room) size *= 0.95f
        setMeasuredDimension(ceil(min(widthAt(a, size), room)).toInt(), ceil(size * 1.22f + 2 * PAD_V * dp).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        val a = alert ?: return
        paint.color = SCREEN
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 6 * dp, 6 * dp, paint)
        val top = PAD_V * dp; val bottom = height - PAD_V * dp
        val start = textStart(a, size)
        arrow(a)?.let { drawArrow(canvas, it, PAD * dp, top, start - GAP * dp, bottom) }

        val base = top + size * 0.78f
        text.textSize = size
        text.color = bandColor(a)
        canvas.drawText(band(a), start, base, text)
        ghz(a)?.let {
            var x = start + text.measureText(band(a)) + size * 0.35f
            text.color = FREQUENCY
            canvas.drawText(it, x, base, text)
            x += text.measureText(it) + size * 0.12f
            text.textSize = size * 0.55f
            canvas.drawText("GHz", x, base, text)
        }

        // The bars, slanted, under the text.
        val w = maxOf(textWidth(a, size), size * 4); val h = size * 0.24f
        val step = (w - h / 2) / BARS; val lit = if (a.laser) BARS else a.strength
        for (i in 0 until BARS) {
            val x = start + i * step
            paint.color = when { i >= lit -> UNLIT; a.muted -> MUTED; else -> levelColor(i + 1) }
            path.reset(); path.moveTo(x + h / 2, bottom - h); path.lineTo(x + step * 0.8f + h / 2, bottom - h)
            path.lineTo(x + step * 0.8f, bottom); path.lineTo(x, bottom); path.close()
            canvas.drawPath(path, paint)
        }
    }

    private fun drawArrow(canvas: Canvas, arrow: Arrow, l: Float, t: Float, r: Float, b: Float) {
        val points = if (arrow == Arrow.SIDE) BOTH_WAYS else UP
        // The two-way one is as tall as the one-way one is wide.
        val inset = if (arrow == Arrow.SIDE) (b - t) * 0.16f else 0f
        path.reset()
        for (i in points.indices step 2) {
            val y = if (arrow == Arrow.REAR) 1 - points[i + 1] else points[i + 1]
            val px = l + points[i] * (r - l); val py = t + inset + y * (b - t - 2 * inset)
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        path.close()
        paint.color = ARROW
        canvas.drawPath(path, paint)
    }

    companion object {
        const val SCREEN = 0xFF0A0A0A.toInt()
        const val FREQUENCY = 0xFFF5C04A.toInt()
        private const val ARROW = 0xFFF23A20.toInt()
        private const val MUTED = 0xFF9E9E9E.toInt()
        private const val UNLIT = 0x2EFFFFFF
        private const val BARS = 8
        private const val PAD = 8f
        private const val PAD_V = 5f
        private const val GAP = 8f
        private val UP = floatArrayOf(0.5f, 0f, 1f, 0.45f, 0.68f, 0.45f, 0.68f, 1f, 0.32f, 1f, 0.32f, 0.45f, 0f, 0.45f)
        private val BOTH_WAYS = floatArrayOf(0f, 0.5f, 0.32f, 0f, 0.32f, 0.32f, 0.68f, 0.32f, 0.68f, 0f, 1f, 0.5f,
            0.68f, 1f, 0.68f, 0.68f, 0.32f, 0.68f, 0.32f, 1f)

        /** The colour of a strength, 1 to 8. */
        fun levelColor(level: Int) = when {
            level <= 2 -> 0xFF8FD694.toInt()
            level <= 4 -> 0xFFF5DC4A.toInt()
            level <= 6 -> 0xFFF7941E.toInt()
            else -> ARROW
        }

        /** The band's: its strength's; red for a laser, and when the detector doesn't say how strong. */
        fun bandColor(a: RadarAlert) = when { a.muted -> MUTED; a.laser || a.strength <= 0 -> ARROW; else -> levelColor(a.strength) }

        /** One arrow only: ahead comes first when the detector gives several sides (the words name them all). */
        fun arrow(a: RadarAlert): Arrow? = a.arrows.minOrNull()
    }
}
