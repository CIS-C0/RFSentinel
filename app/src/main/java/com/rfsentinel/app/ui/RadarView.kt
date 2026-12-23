package com.rfsentinel.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SweepGradient
import android.location.Location
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.google.android.material.color.MaterialColors
import com.rfsentinel.app.R
import com.rfsentinel.app.detect.DeviceIntel
import com.rfsentinel.app.service.DeviceRegistry
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Radar-style view of nearby devices. Distance from the centre = signal
 * strength (a stronger signal plots closer). The ANGLE is a stable position
 * derived from the address so blips don't jump around - a single phone
 * antenna cannot measure direction, and the view says so. An alert whose
 * position is known ([Blip.bearing]) plots in its real direction instead,
 * with a line from you and its distance. Heading-up from the phone's compass
 * (set right by the GPS course while driving, [HeadingFusion]), else north-up.
 */
class RadarView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    /** [bearing]: compass degrees from you to the device and [distanceM] how far, when its position is known.
     *  [ageMs]: since it was last heard (the blip fades). */
    /**
     * [ring]: the source's colour around the dot (Bluetooth, WiFi, SDR), null for none. [camera]: a known camera,
     * drawn as a small square with a cone the way it faces ([facing], compass degrees; null when not mapped).
     */
    data class Blip(val mac: String, val rssi: Int, val color: Int, val flagged: Boolean, val label: String?,
                    val bearing: Float? = null, val distanceM: Float? = null, val ageMs: Long = 0L,
                    val ring: Int? = null, val camera: Boolean = false, val facing: Float? = null)

    var onBlipClick: ((Blip) -> Unit)? = null
    /** Pinpoint is off in Settings: located alerts can't show, and the footer says how to turn it on. */
    var pinpointOff = false

    // Settings › Radar, read again with each [setBlips].
    private var northUp = false
    private var spinDots = false
    private var names = true
    private var sweepLine = true

    /** Drawing order (ordinary first, flagged on top) with each blip's label lines, built once per [setBlips]. */
    private class Item(val b: Blip, val title: String?, val detail: String?)
    private var items: List<Item> = emptyList()
    /** Flagged ones with a label, strongest first: the closest keeps its label when two would overlap. */
    private var labelled: List<Item> = emptyList()
    private var xs = FloatArray(0)
    private var ys = FloatArray(0)
    private val placed = ArrayList<RectF>()
    private var directional = false
    private var unplaced = false

    private val compass = Compass(context)
    private val fusion = HeadingFusion()
    private var fixTime = 0L
    private var lastFix: Location? = null
    private var tickAt = 0L
    private var tickHeading: Float? = null
    /** The sampler and [Motion] run (counted once per radar). */
    private var tracking = false

    /**
     * Twenty times a second while on screen: each alert's new raw reading with the way you faced when it was heard,
     * so [RadarTrack] finds its side as you turn and keeps it placed as you walk ([Motion] tracks your steps).
     */
    private val sampler = object : Runnable {
        override fun run() {
            postDelayed(this, SAMPLE_MS)
            val h = compass.degrees ?: return
            val now = System.currentTimeMillis()
            val t0 = tickAt; val h0 = tickHeading ?: h
            tickAt = now; tickHeading = h
            val fix = lastFix
            // In a car its metal, not your body, shapes the signal.
            if (fix != null && fix.hasSpeed() && fix.speed > WALK_MS) return
            for (it in items) if (it.b.flagged) {
                RadarTrack.face(it.b.mac, now, h)
                val (seen, a) = DeviceRegistry.lastHeard(it.b.mac) ?: continue
                RadarTrack.feed(it.b.mac, seen, Sweep.headingAt(seen, t0, h0, now, h), a)
            }
        }
    }
    /** Compass degrees at the top, null for north-up. */
    private var heading: Float? = null

    private val density = resources.displayMetrics.density
    private val scope = MaterialColors.getColor(context, R.attr.rfScopeColor, 0xFF0B5C63.toInt())
    private val scopeText = MaterialColors.getColor(context, R.attr.rfScopeTextColor, 0xAA0B5C63.toInt())
    private val you = MaterialColors.getColor(context, R.attr.rfTraceColor, 0xFFE0622D.toInt())
    private fun alpha(c: Int, a: Int) = (c and 0x00FFFFFF) or (a shl 24)

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
        color = alpha(scope, 0x55)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11f * density
        color = scopeText
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11f * density
        isFakeBoldText = true
    }
    private val detailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 10f * density }
    private val northPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 12f * density
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
        color = scopeText
    }
    private val blipPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sourcePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.6f * density }
    private val conePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cone = android.graphics.Path()
    private val coneBox = RectF()
    private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f * density }
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val youPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = you }
    private val ordinaryColor = scope
    private val sweepColor = alpha(scope, 0x55)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        sweepPaint.shader = SweepGradient(
            cx(), cy(), intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, sweepColor), floatArrayOf(0f, 0.75f, 1f)
        )
    }

    // The compass runs only while the radar is on screen.
    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible == tracking) { if (isVisible) compass.start(); return }
        tracking = isVisible
        removeCallbacks(sampler)
        if (isVisible) { compass.start(); Motion.start(context); post(sampler) } else { compass.stop(); Motion.stop() }
    }

    override fun onDetachedFromWindow() {
        compass.stop()
        removeCallbacks(sampler)
        if (tracking) { tracking = false; Motion.stop() }
        super.onDetachedFromWindow()
    }

    fun ordinaryColor() = ordinaryColor

    fun setBlips(list: List<Blip>) {
        northUp = com.rfsentinel.app.util.Prefs.radarNorthUp(context)
        spinDots = com.rfsentinel.app.util.Prefs.radarSpinDots(context)
        names = com.rfsentinel.app.util.Prefs.radarNames(context)
        sweepLine = com.rfsentinel.app.util.Prefs.radarSweepLine(context)
        items = list.sortedBy { it.flagged }.map { b ->
            val title = b.label?.take(22)
            Item(b, title, if (b.flagged && b.distanceM != null && b.bearing != null)
                DeviceIntel.formatDistance(b.distanceM.toDouble()) + " " + Sweep.compassPoint(b.bearing) else null)
        }
        labelled = items.filter { it.b.flagged && it.title != null }.sortedByDescending { it.b.rssi }
        if (xs.size < items.size) { xs = FloatArray(items.size); ys = FloatArray(items.size) }
        directional = list.any { it.bearing != null }
        unplaced = list.any { it.flagged && it.bearing == null }
        val alerts = list.count { it.flagged }
        contentDescription = "Radar: ${list.size} devices, $alerts alerts" + labelled.filter { it.detail != null }
            .joinToString("") { ", ${it.title} ${it.detail}" }
        invalidate()
    }

    /** The latest GPS fix: the course while driving and true north for the compass. */
    fun setFix(fix: Location?) {
        if (fix == null || fix.time == fixTime) return
        fixTime = fix.time
        lastFix = fix
        compass.setLocation(fix.latitude, fix.longitude, fix.altitude)
        val course = fix.bearing.takeIf { fix.hasBearing() && (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O || !fix.hasBearingAccuracy() || fix.bearingAccuracyDegrees <= 30f) }
        fusion.fix(System.currentTimeMillis(), course, if (fix.hasSpeed()) fix.speed else 0f)
    }

    // The circle fills the box down to just above the footer hint (its text tops out ~18 dp from the bottom).
    private fun roomTop() = 3 * density
    private fun roomHeight() = height - 21 * density - roomTop()
    private fun cx() = width / 2f
    private fun cy() = roomTop() + roomHeight() / 2f
    private fun radius() = (min(width - 16 * density, roomHeight()) / 2f).coerceAtLeast(1f)

    /** Maps RSSI (-30 strong ... -100 weak) to 0.08..0.96 of the radius. */
    private fun rssiToFraction(rssi: Int): Float =
        (0.08f + (((-30 - rssi).coerceIn(0, 70)) / 70f) * 0.88f)

    private fun angleOf(mac: String): Double {
        val h = mac.hashCode()
        return ((h and 0x7fffffff) % 3600) / 3600.0 * 2 * Math.PI
    }

    /** Screen angle (0 = right, clockwise) of a compass bearing, with up = [heading] or north. */
    private fun screenAngle(bearing: Float) = Math.toRadians((bearing - (heading ?: 0f) - 90f).toDouble())

    /** Where each blip goes now, into [xs] / [ys] (the heading turns the located ones). */
    private fun place() {
        val cx = cx(); val cy = cy(); val rad = radius()
        for ((i, it) in items.withIndex()) {
            val r = rad * rssiToFraction(it.b.rssi)
            // A made-up angle: still on screen, or turned with north as if it were a bearing (same place facing north).
            val a = it.b.bearing?.let { screenAngle(it) }
                ?: if (spinDots) screenAngle(Math.toDegrees(angleOf(it.b.mac)).toFloat() + 90f) else angleOf(it.b.mac)
            xs[i] = cx + (r * cos(a)).toFloat()
            ys[i] = cy + (r * sin(a)).toFloat()
        }
    }

    /** Full until 5 s unheard, down to a third at a minute. */
    private fun fade(c: Int, ageMs: Long): Int {
        val f = 1f - 0.65f * ((ageMs - 5_000L).coerceIn(0L, 55_000L) / 55_000f)
        return alpha(c, ((c ushr 24) * f).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = cx(); val cy = cy()
        val rad = radius()
        if (rad <= 0) return
        val now = System.currentTimeMillis()
        fusion.compass(compass.degrees)
        heading = if (northUp) null else fusion.heading(now)

        // Signal bands: Near (>= -60), Nearby (>= -80), Far.
        val near = rad * rssiToFraction(-60)
        val nearby = rad * rssiToFraction(-80)
        canvas.drawCircle(cx, cy, near, ringPaint)
        canvas.drawCircle(cx, cy, nearby, ringPaint)
        canvas.drawCircle(cx, cy, rad, ringPaint)
        canvas.drawLine(cx - rad, cy, cx + rad, cy, ringPaint)
        canvas.drawLine(cx, cy - rad, cx, cy + rad, ringPaint)
        canvas.drawText("Near", cx + 8 * density, cy - near + 12 * density, textPaint)
        canvas.drawText("Nearby", cx + 8 * density, cy - nearby + 12 * density, textPaint)
        canvas.drawText("Far", cx + 8 * density, cy - rad + 12 * density, textPaint)

        if (sweepLine) {
            canvas.save()
            canvas.rotate(LiveWindow.sweepAngle(now), cx, cy)
            canvas.drawCircle(cx, cy, rad, sweepPaint)
            canvas.restore()
        }

        // North on the outer ring (it turns with the heading), and which way the radar is turned.
        val n = screenAngle(0f)
        canvas.drawText("N", cx + ((rad - 12 * density) * cos(n)).toFloat(),
            cy + ((rad - 12 * density) * sin(n)).toFloat() + 4 * density, northPaint)
        canvas.drawText(if (heading != null) "Heading up" else "North up", 8 * density, 14 * density, textPaint)

        val t = (now % 1000L) / 1000f
        place()
        // Ordinary devices first so flagged ones draw on top.
        for ((i, it) in items.withIndex()) {
            val b = it.b
            val x = xs[i]; val y = ys[i]
            val color = fade(b.color, b.ageMs)
            blipPaint.color = color
            if (b.camera) { drawCamera(canvas, b, x, y, color); continue }
            if (b.bearing != null) {
                pulsePaint.color = fade(alpha(b.color, 0x99), b.ageMs)
                canvas.drawLine(cx, cy, x, y, pulsePaint)
            }
            val dot = (if (b.flagged) 7 else 4) * density
            // Alerts pulse, and so does anything very close.
            if (b.flagged || b.rssi >= CLOSE_RSSI) {
                pulsePaint.color = alpha(color, ((1f - t) * 200 * (color ushr 24) / 255).toInt())
                canvas.drawCircle(x, y, dot + 14 * t * density, pulsePaint)
            }
            canvas.drawCircle(x, y, dot, blipPaint)
            b.ring?.let { sourcePaint.color = fade(it, b.ageMs); canvas.drawCircle(x, y, dot + 1.5f * density, sourcePaint) }
        }
        canvas.drawCircle(cx, cy, 5 * density, youPaint)
        if (names) drawLabels(canvas)

        val footer = footer(width - 16 * density, now)
        canvas.drawText(footer, 8 * density, height - 8 * density, textPaint)

        // About 30 frames a second: the sweep looks the same, and a 120 Hz screen draws a quarter as often.
        if (isShown) postInvalidateDelayed(FRAME_MS)
    }

    /** A known camera: a small square, with a 60° cone the way it faces when that's mapped. */
    private fun drawCamera(canvas: Canvas, b: Blip, x: Float, y: Float, color: Int) {
        b.facing?.let { f ->
            val r = 22 * density
            coneBox.set(x - r, y - r, x + r, y + r)
            cone.reset(); cone.moveTo(x, y)
            cone.arcTo(coneBox, Math.toDegrees(screenAngle(f)).toFloat() - 30f, 60f)
            cone.close()
            conePaint.color = alpha(color, 0x44 * (color ushr 24) / 255)
            canvas.drawPath(cone, conePaint)
        }
        val s = 4.5f * density
        blipPaint.color = color
        canvas.drawRect(x - s, y - s, x + s, y + s, blipPaint)
        sourcePaint.color = alpha(Color.WHITE, 0xCC)
        canvas.drawCircle(x, y, 1.8f * density, sourcePaint)
    }

    /** Alert names (and distance + direction when located) beside their blip, flipped left near the right edge;
     *  one that would overlap a label already drawn is left out (tap the blip for it). */
    private fun drawLabels(canvas: Canvas) {
        var used = 0
        val edge = 4 * density
        for (it in labelled) {
            val i = items.indexOf(it)
            val x = xs[i]; val y = ys[i]
            val title = it.title ?: continue
            val w = maxOf(labelPaint.measureText(title), it.detail?.let { d -> detailPaint.measureText(d) } ?: 0f)
            val gap = 10 * density
            var lx = if (x + gap + w > width - edge) x - gap - w else x + gap
            lx = lx.coerceIn(edge, (width - edge - w).coerceAtLeast(edge))
            if (used == placed.size) placed += RectF()
            val box = placed[used]
            box.set(lx, y - 9 * density, lx + w, y + (if (it.detail != null) 15 else 4) * density)
            if ((0 until used).any { j -> RectF.intersects(placed[j], box) }) continue
            used++
            val color = fade(it.b.color, it.b.ageMs)
            labelPaint.color = color
            canvas.drawText(title, lx, y + 4 * density, labelPaint)
            it.detail?.let { d ->
                detailPaint.color = color
                canvas.drawText(d, lx, y + 15 * density, detailPaint)
            }
        }
    }

    /** The hint under the radar, the long form when it fits the width, else the short one. */
    private fun footer(room: Float, now: Long): String {
        fun pick(long: String, short: String) = if (textPaint.measureText(long) <= room) long else short
        return when {
            directional && heading != null && compass.unreliable && !fusion.gpsSet(now) ->
                pick("Compass needs calibrating: wave the phone in a figure 8", "Calibrate: wave phone in a figure 8")
            pinpointOff && unplaced -> pick("Pinpoint is off: Settings › Data & privacy shows where alerts are", "Pinpoint off: Settings › Data & privacy")
            unplaced && compass.degrees != null -> pick("Turn around slowly, phone in front of you, to place alerts", "Turn around slowly to place alerts")
            directional -> pick("Closer = stronger signal · lines point to located alerts", "Lines point to located alerts")
            else -> pick("Closer to centre = stronger signal · angle is not direction", "Closer = stronger · angle isn't direction")
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_DOWN) return true
        if (event.action == MotionEvent.ACTION_UP) {
            place()
            // Within reach, an alert beats an ordinary device next to it; then the nearest.
            val reach = 28 * density
            var hit = -1; var hitD = 0f
            for (i in items.indices) {
                val d = hypot(xs[i] - event.x, ys[i] - event.y)
                if (d > reach) continue
                val better = hit < 0 || (items[i].b.flagged && !items[hit].b.flagged) ||
                    (items[i].b.flagged == items[hit].b.flagged && d < hitD)
                if (better) { hit = i; hitD = d }
            }
            if (hit >= 0) {
                performClick()
                onBlipClick?.invoke(items[hit].b)
            }
            return true
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    private companion object {
        /** At or above this, a dot is very close: it pulses like an alert. */
        private const val CLOSE_RSSI = -45
        const val SAMPLE_MS = 50L
        const val FRAME_MS = 33L
        /** Faster than a brisk walk (m/s): driving. */
        const val WALK_MS = 3f
    }
}
