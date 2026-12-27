package com.rfsentinel.app.ui

import android.graphics.RectF
import com.rfsentinel.app.esp.V1Protocol.Arrow
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Where the radar puts what it draws: distances, made-up angles that keep dots apart, and labels that don't collide. */
object RadarLayout {
    private const val STEP_DEG = 11f
    private val FAN = floatArrayOf(0f, 25f, -25f)

    /** Maps RSSI (-30 strong ... -100 weak) to 0.08..0.96 of the radius. */
    fun fraction(rssi: Int): Float = 0.08f + (((-30 - rssi).coerceIn(0, 70)) / 70f) * 0.88f

    /**
     * Where a radar detector's [arrows] go, degrees clockwise from the car's front: "to the side" is both sides, the detector
     * can't tell which. [nth]: how many are already on that side; the next ones fan out so their names don't cover each other.
     */
    fun sideAngles(arrows: Set<Arrow>, nth: Int): List<Float> {
        val fan = FAN[nth % FAN.size]
        return Arrow.entries.filter { it in arrows }.flatMap { when (it) {
            Arrow.FRONT -> listOf(fan)
            Arrow.SIDE -> listOf(90f + fan, -90f - fan)
            Arrow.REAR -> listOf(180f + fan)
        } }
    }

    /** The address's own angle, degrees: the same device starts from the same place each time. */
    fun startAngle(mac: String): Float = ((mac.hashCode() and 0x7fffffff) % 3600) / 10f

    /**
     * A made-up angle for a dot at [r] (of the radius): [start] when it's alone, else the one with the most room from
     * [taken] (angle and radius each), so the dots fill the circle evenly. Addresses that look alike start from nearly
     * the same angle: the first free spot from there bunched them all on one side.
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
            if (gap > bestGap) { bestGap = gap; best = a }
        }
        return best
    }

    /**
     * Puts a [w] x [h] label right of, left of, below or above the dot at [x], [y] ([gap] away), or
     * beside it but lower or higher; [first] tried first so a label keeps its side: inside [room] and off the first [used] of [placed]. The side it took with its box in [into], or -1.
     */
    fun label(x: Float, y: Float, w: Float, h: Float, gap: Float, first: Int, room: RectF, placed: List<RectF>, used: Int, into: RectF): Int {
        for (i in 0 until 8) {
            val side = (first + i) % 8
            val left = when (side) { 0, 4, 6 -> x + gap; 1, 5, 7 -> x - gap - w; else -> (x - w / 2).coerceIn(room.left, (room.right - w).coerceAtLeast(room.left)) }
            // Clear of a label beside a dot at the same spot, half a label high.
            val off = maxOf(gap, h / 2) + gap / 2
            val top = when (side) { 2 -> y + off; 3 -> y - off - h; 4, 5 -> y; 6, 7 -> y - h; else -> y - h / 2 }
            into.set(left, top, left + w, top + h)
            if (room.contains(into) && (0 until used).none { RectF.intersects(placed[it], into) }) return side
        }
        return -1
    }
}
