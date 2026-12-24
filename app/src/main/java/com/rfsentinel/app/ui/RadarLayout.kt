package com.rfsentinel.app.ui

import android.graphics.RectF
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Where the radar puts what it draws: distances, made-up angles that keep dots apart, and labels that don't collide. */
object RadarLayout {
    /** Two dots closer than this (of the radius) read as one. */
    private const val APART = 0.09f
    private const val STEP_DEG = 11f

    /** Maps RSSI (-30 strong ... -100 weak) to 0.08..0.96 of the radius. */
    fun fraction(rssi: Int): Float = 0.08f + (((-30 - rssi).coerceIn(0, 70)) / 70f) * 0.88f

    /** The address's own angle, degrees: the same device starts from the same place each time. */
    fun startAngle(mac: String): Float = ((mac.hashCode() and 0x7fffffff) % 3600) / 10f

    /**
     * A made-up angle for a dot at [r] (of the radius): [start], or the first one turned from it that stays clear of
     * [taken] (angle and radius each); in a full radar, the one with the most room.
     */
    fun freeAngle(start: Float, r: Float, taken: List<FloatArray>): Float {
        val xs = FloatArray(taken.size) { taken[it][1] * cos(Math.toRadians(taken[it][0].toDouble())).toFloat() }
        val ys = FloatArray(taken.size) { taken[it][1] * sin(Math.toRadians(taken[it][0].toDouble())).toFloat() }
        var best = start; var bestGap = -1f
        for (i in 0 until (360 / STEP_DEG).toInt()) {
            val a = (start + i * STEP_DEG) % 360f
            val x = r * cos(Math.toRadians(a.toDouble())).toFloat(); val y = r * sin(Math.toRadians(a.toDouble())).toFloat()
            var gap = Float.MAX_VALUE
            for (j in xs.indices) gap = minOf(gap, hypot(xs[j] - x, ys[j] - y))
            if (gap >= APART) return a
            if (gap > bestGap) { bestGap = gap; best = a }
        }
        return best
    }

    /**
     * Puts a [w] x [h] label right of, left of, below or above the dot at [x], [y] ([gap] away), [first] tried first so a
     * label keeps its side: inside [room] and off the first [used] of [placed]. The side it took with its box in [into], or -1.
     */
    fun label(x: Float, y: Float, w: Float, h: Float, gap: Float, first: Int, room: RectF, placed: List<RectF>, used: Int, into: RectF): Int {
        for (i in 0 until 4) {
            val side = (first + i) % 4
            val left = when (side) { 0 -> x + gap; 1 -> x - gap - w; else -> (x - w / 2).coerceIn(room.left, (room.right - w).coerceAtLeast(room.left)) }
            // Clear of a label beside a dot at the same spot, half a label high.
            val off = maxOf(gap, h / 2) + gap / 2
            val top = when (side) { 2 -> y + off; 3 -> y - off - h; else -> y - h / 2 }
            into.set(left, top, left + w, top + h)
            if (room.contains(into) && (0 until used).none { RectF.intersects(placed[it], into) }) return side
        }
        return -1
    }
}
