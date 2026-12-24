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
 * Radar-style view of nearby devices, for a glance: is something flagged, how close, which way it's going.
 * Distance from the centre = signal strength (a stronger signal plots closer), in three bands. A single phone antenna
 * can't measure direction: an ordinary dot sits at a made-up angle, kept clear of the others and then kept, and an alert
 * without a known side has a dashed circle through it: it can be anywhere on it. An alert whose position is known
 * ([Blip.bearing]) plots in its real direction instead, with a line from you and its distance. Heading-up from the phone's
 * compass (set right by the GPS course while driving, [HeadingFusion]), else north-up.
 */
class RadarView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    /** What heard it: a colour, the list's own, and a shape, with its name under the radar. */
    enum class Source(val label: String, val color: Int) {
        BLUETOOTH("Bluetooth", DeviceRows.BLUETOOTH_TAG_COLOR),
        WIFI("WiFi", DeviceRows.WIFI_TAG_COLOR),
        RADIO("Radio", com.rfsentinel.app.detect.Category.RADIO.colorArgb),
        CAMERA("Camera", com.rfsentinel.app.detect.Category.ALPR.colorArgb)
    }

    /**
     * [color]: an alert's own; an ordinary dot takes its [source]'s. [bearing]: compass degrees from you to the device and
     * [distanceM] how far, when its position is known. [ageMs]: since it was last heard (the blip fades). [facing]: the way
     * a camera faces, compass degrees; null when not mapped. [trend]: 1 getting closer, -1 moving away ([DeviceRows.trend]).
     */
    data class Blip(val mac: String, val rssi: Int, val color: Int, val flagged: Boolean, val label: String?,
                    val bearing: Float? = null, val distanceM: Float? = null, val ageMs: Long = 0L,
                    val source: Source = Source.BLUETOOTH, val facing: Float? = null, val trend: Int = 0) {
        val camera get() = source == Source.CAMERA
    }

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
    /** What gets a name, in order: alerts, strongest first, then the nearest cameras. The first ones keep theirs when room runs out. */
    private var labelled: List<IndexedValue<Item>> = emptyList()
    /** Alerts without a known side, strongest first: the dashed circles. */
    private var anywhere: List<Item> = emptyList()
    /** The made-up angles, degrees, kept while a device is on the radar. */
    private val angles = HashMap<String, Float>()
    private var legend: List<Source> = emptyList()
    /** Android's "Remove animations": no turning line, no pulses. */
    private var still = false
    private var moving = false
    private var xs = FloatArray(0)
    private var ys = FloatArray(0)
    /** The alerts' dots, then the labels, this frame; [owners]: whose label each is (null: a dot). */
    private val placed = ArrayList<RectF>()
    private val owners = ArrayList<Item?>()
    /** The side each label took, so it stays there. */
    private val sides = HashMap<String, Int>()
    private val room = RectF()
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
    /** Text follows the phone's text size, up to half as big again: past that the names cover the radar. */
    private val sp = resources.displayMetrics.scaledDensity.coerceAtMost(density * 1.5f)
    private val scope = MaterialColors.getColor(context, R.attr.rfScopeColor, 0xFF0B5C63.toInt())
    private val scopeText = MaterialColors.getColor(context, R.attr.rfScopeTextColor, 0xAA0B5C63.toInt())
    private val you = MaterialColors.getColor(context, R.attr.rfTraceColor, 0xFFE0622D.toInt())
    private val ink = ChipStyle.onSurface(context)
    private val sourceColors = Source.entries.map { DeviceRows.legible(context, it.color, 0.2f) }
    private fun alpha(c: Int, a: Int) = (c and 0x00FFFFFF) or (a shl 24)

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
        color = alpha(scope, 0x55)
    }
    private val nearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = alpha(scope, 0x16) }
    private val anywherePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(6 * density, 6 * density), 0f)
    }
    private val platePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = alpha(MaterialColors.getColor(context, com.google.android.material.R.attr.colorSurface, 0xFF202020.toInt()), 0xD9)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11f * sp
        color = scopeText
    }
    private val labelPaint = android.text.TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 12f * sp
        isFakeBoldText = true
    }
    private val detailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11f * sp }
    private val northPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 12f * sp
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
        color = scopeText
    }
    private val blipPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sourcePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.6f * density }
    private val conePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cone = android.graphics.Path()
    private val coneBox = RectF()
    private val arrow = android.graphics.Path()
    private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f * density }
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val sweepBox = RectF()
    private val youPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = you }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        sweepPaint.shader = SweepGradient(
            cx(), cy(), IntArray(SWEEP_AT.size) { alpha(scope, SWEEP_ALPHA[it]) }, SWEEP_AT
        )
        val glow = GLOW_DP * density
        glowPaint.shader = android.graphics.LinearGradient(0f, cy() - glow, 0f, cy() + glow,
            intArrayOf(alpha(scope, 0), alpha(scope, 0x28), alpha(scope, 0x90), alpha(scope, 0x28), alpha(scope, 0)),
            floatArrayOf(0f, 0.3f, 0.5f, 0.7f, 1f), android.graphics.Shader.TileMode.CLAMP)
    }

    // The compass runs only while the radar is on screen.
    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible == tracking) { if (isVisible) compass.start(); return }
        tracking = isVisible
        removeCallbacks(sampler)
        if (isVisible) { compass.start(); Motion.start(context); post(sampler) } else { compass.stop(); Motion.stop() }
    }

    private val frame = Runnable { invalidate() }

    override fun onDetachedFromWindow() {
        compass.stop()
        removeCallbacks(sampler)
        removeCallbacks(frame)
        if (tracking) { tracking = false; Motion.stop() }
        super.onDetachedFromWindow()
    }

    fun setBlips(list: List<Blip>) {
        northUp = com.rfsentinel.app.util.Prefs.radarNorthUp(context)
        spinDots = com.rfsentinel.app.util.Prefs.radarSpinDots(context)
        names = com.rfsentinel.app.util.Prefs.radarNames(context)
        sweepLine = com.rfsentinel.app.util.Prefs.radarSweepLine(context)
        still = android.os.Build.VERSION.SDK_INT >= 26 && !android.animation.ValueAnimator.areAnimatorsEnabled()
        items = list.sortedBy { it.flagged }.map { b ->
            // How close, its side when known, and which way it's going: what a driver acts on.
            val detail = listOfNotNull(
                listOfNotNull(b.distanceM?.let { DeviceIntel.formatDistance(it.toDouble()) } ?: com.rfsentinel.app.util.ProximityUtil.band(b.rssi),
                    b.bearing?.let { Sweep.compassPoint(it) }).joinToString(" "),
                when { b.trend > 0 -> "getting closer"; b.trend < 0 -> "moving away"; else -> null }).joinToString(" · ")
            Item(b, b.label, detail.takeIf { b.flagged || b.camera })
        }
        moving = !still && (sweepLine || items.any { it.b.flagged })
        val named = items.withIndex().filter { it.value.title != null }.sortedByDescending { it.value.b.rssi }
        val alerts = named.filter { it.value.b.flagged }
        labelled = alerts + named.filter { it.value.b.camera && !it.value.b.flagged }.take(NAMED_CAMERAS)
        anywhere = items.filter { it.b.flagged && it.b.bearing == null }.sortedByDescending { it.b.rssi }.take(CIRCLES)
        legend = Source.entries.filter { s -> items.any { it.b.source == s } }
        sides.keys.retainAll(labelled.mapTo(HashSet()) { it.value.b.mac })
        spread()
        if (xs.size < items.size) { xs = FloatArray(items.size); ys = FloatArray(items.size) }
        directional = list.any { it.bearing != null && !it.camera }
        // Turning finds a Bluetooth or WiFi alert's side, not an SDR's.
        unplaced = list.any { it.flagged && it.bearing == null && it.source != Source.RADIO }
        contentDescription = "Radar: ${list.size} devices, ${list.count { it.flagged }} alerts" +
            alerts.joinToString("") { ", ${it.value.title} ${it.value.detail}" }
        invalidate()
    }

    /** Gives each new dot without a direction its angle, alerts first, clear of the ones already there. */
    private fun spread() {
        val loose = items.filter { it.b.bearing == null }
        angles.keys.retainAll(loose.mapTo(HashSet()) { it.b.mac })
        val (known, new) = loose.partition { it.b.mac in angles }
        if (new.isEmpty()) return
        val taken = known.mapTo(ArrayList()) { floatArrayOf(angles.getValue(it.b.mac), RadarLayout.fraction(it.b.rssi)) }
        for (it in new.asReversed()) {
            val r = RadarLayout.fraction(it.b.rssi)
            val a = RadarLayout.freeAngle(RadarLayout.startAngle(it.b.mac), r, taken)
            angles[it.b.mac] = a
            taken += floatArrayOf(a, r)
        }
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

    // The circle fills the box down to the two lines under it: the sources, and the hint.
    private fun footerHeight() = textPaint.textSize + 10 * density
    private fun legendHeight() = if (height < 200 * density) 0f else textPaint.textSize + 6 * density
    private fun roomTop() = 3 * density
    private fun roomHeight() = height - footerHeight() - legendHeight() - roomTop()
    private fun cx() = width / 2f
    private fun cy() = roomTop() + roomHeight() / 2f
    private fun radius() = (min(width - 16 * density, roomHeight()) / 2f).coerceAtLeast(1f)

    /** Screen angle (0 = right, clockwise) of a compass bearing, with up = [heading] or north. */
    private fun screenAngle(bearing: Float) = Math.toRadians((bearing - (heading ?: 0f) - 90f).toDouble())

    /** Where each blip goes now, into [xs] / [ys] (the heading turns the located ones). */
    private fun place() {
        val cx = cx(); val cy = cy(); val rad = radius()
        for ((i, it) in items.withIndex()) {
            val r = rad * RadarLayout.fraction(it.b.rssi)
            // A made-up angle: still on screen, or turned with north as if it were a bearing (same place facing north).
            val a = it.b.bearing?.let { screenAngle(it) }
                ?: angles.getValue(it.b.mac).let { m -> if (spinDots) screenAngle(m + 90f) else Math.toRadians(m.toDouble()) }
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
        val facing = fusion.heading(now)
        heading = if (northUp) null else facing

        // Signal bands: Near (>= -60), Nearby (>= -80), Far.
        val near = rad * RadarLayout.fraction(-60)
        val nearby = rad * RadarLayout.fraction(-80)
        canvas.drawCircle(cx, cy, near, nearPaint)
        canvas.drawCircle(cx, cy, near, ringPaint)
        canvas.drawCircle(cx, cy, nearby, ringPaint)
        canvas.drawCircle(cx, cy, rad, ringPaint)
        canvas.drawText("Near", cx + 8 * density, cy - near + textPaint.textSize + 2 * density, textPaint)
        canvas.drawText("Nearby", cx + 8 * density, cy - nearby + textPaint.textSize + 2 * density, textPaint)
        canvas.drawText("Far", cx + 8 * density, cy - rad + textPaint.textSize + 2 * density, textPaint)

        if (sweepLine && !still) {
            canvas.save()
            canvas.rotate(LiveWindow.sweepAngle(now), cx, cy)
            canvas.save()
            canvas.rotate(-SWEEP_FRONT, cx, cy)
            sweepBox.set(cx - rad, cy - rad, cx + rad, cy + rad)
            canvas.drawArc(sweepBox, SWEEP_FRONT - SWEEP_TAIL, SWEEP_TAIL, true, sweepPaint)
            canvas.restore()
            canvas.drawRect(cx, cy - GLOW_DP * density, cx + rad, cy + GLOW_DP * density, glowPaint)
            canvas.restore()
        }

        // North on the outer ring (it turns with the heading), and which way the radar is turned.
        val n = screenAngle(0f)
        canvas.drawText("N", cx + ((rad - 12 * density) * cos(n)).toFloat(),
            cy + ((rad - 12 * density) * sin(n)).toFloat() + 4 * density, northPaint)
        canvas.drawText(if (heading != null) "Heading up" else "North up", 8 * density, textPaint.textSize + 3 * density, textPaint)

        // One beat for every alert; held still without animations.
        val t = if (still) 0.4f else (now % 1000L) / 1000f
        place()
        for (it in anywhere) {
            anywherePaint.color = fade(alpha(it.b.color, 0xAA), it.b.ageMs)
            canvas.drawCircle(cx, cy, rad * RadarLayout.fraction(it.b.rssi), anywherePaint)
        }
        // A crowd steps back so an alert in it still stands out.
        val crowd = items.size > CROWD
        // Ordinary devices first so flagged ones draw on top.
        for ((i, it) in items.withIndex()) {
            val b = it.b
            val x = xs[i]; val y = ys[i]
            val own = sourceColors[b.source.ordinal]
            val color = fade(if (b.flagged || b.camera) b.color else if (crowd) alpha(own, 0xB0) else own, b.ageMs)
            if (b.camera) { drawCamera(canvas, b, x, y, color); continue }
            if (!b.flagged) {
                // Very close: a steady halo. Only alerts pulse.
                if (b.rssi >= CLOSE_RSSI) { blipPaint.color = alpha(color, 0x33); canvas.drawCircle(x, y, 10 * density, blipPaint) }
                drawDot(canvas, b.source, x, y, (if (crowd) 3 else 4) * density, color)
                continue
            }
            if (b.bearing != null) {
                pulsePaint.color = fade(alpha(b.color, 0x99), b.ageMs)
                canvas.drawLine(cx, cy, x, y, pulsePaint)
            }
            val dot = 7 * density
            pulsePaint.color = alpha(color, ((1f - t) * 200 * (color ushr 24) / 255).toInt())
            canvas.drawCircle(x, y, dot + 14 * t * density, pulsePaint)
            blipPaint.color = color
            canvas.drawCircle(x, y, dot, blipPaint)
            sourcePaint.color = fade(own, b.ageMs)
            canvas.drawCircle(x, y, dot + 1.5f * density, sourcePaint)
        }
        drawYou(canvas, cx, cy, if (heading != null) 0f else facing)
        placeDots()
        if (names) drawLabels(canvas)
        if (legendHeight() > 0) drawLegend(canvas, height - footerHeight() - 3 * density)

        val room = width - 16 * density
        val footer = footer(room, now)
        canvas.drawText(footer, 0, textPaint.breakText(footer, true, room, null), 8 * density, height - 7 * density, textPaint)

        // About 30 frames a second: the sweep looks the same, and a 120 Hz screen draws a quarter as often. Nothing moving
        // by itself: just enough to follow a turn of the phone.
        // One pending frame at a time: every new list redraws too, and each used to start a chain of its own.
        removeCallbacks(frame)
        if (isShown) postDelayed(frame, if (moving) FRAME_MS else 3 * FRAME_MS)
    }

    /** The source's shape: Bluetooth and WiFi a dot, told apart by colour, radio a diamond, a camera a square. */
    private fun drawDot(canvas: Canvas, source: Source, x: Float, y: Float, r: Float, color: Int) {
        blipPaint.color = color
        when (source) {
            Source.BLUETOOTH, Source.WIFI -> canvas.drawCircle(x, y, r, blipPaint)
            Source.CAMERA -> canvas.drawRect(x - r, y - r, x + r, y + r, blipPaint)
            Source.RADIO -> {
                canvas.save(); canvas.rotate(45f, x, y)
                canvas.drawRect(x - r, y - r, x + r, y + r, blipPaint)
                canvas.restore()
            }
        }
    }

    /** You: an arrow the way you face ([facing] on screen, 0 = up), a dot when that isn't known. */
    private fun drawYou(canvas: Canvas, x: Float, y: Float, facing: Float?) {
        if (facing == null) { canvas.drawCircle(x, y, 5 * density, youPaint); return }
        arrow.reset()
        arrow.moveTo(x, y - 9 * density); arrow.lineTo(x + 6 * density, y + 6 * density)
        arrow.lineTo(x, y + 3 * density); arrow.lineTo(x - 6 * density, y + 6 * density); arrow.close()
        canvas.save(); canvas.rotate(facing, x, y); canvas.drawPath(arrow, youPaint); canvas.restore()
    }

    /** What the shapes and colours are, on one line, only those on screen now; smaller when large text wouldn't fit. */
    private fun drawLegend(canvas: Canvas, y: Float) {
        val size = textPaint.textSize
        val gap = 14 * density; val dot = 12 * density
        val words = legend.fold(0f) { w, s -> w + textPaint.measureText(s.label) }
        val fixed = legend.size * dot + (legend.size - 1) * gap
        textPaint.textSize = size * ((width - 16 * density - fixed) / words.coerceAtLeast(1f)).coerceIn(0.5f, 1f)
        var x = (width - fixed - legend.fold(0f) { w, s -> w + textPaint.measureText(s.label) }) / 2
        for (s in legend) {
            drawDot(canvas, s, x + 4 * density, y - size * 0.35f, 3.5f * density, sourceColors[s.ordinal])
            canvas.drawText(s.label, x + dot, y, textPaint)
            x += dot + textPaint.measureText(s.label) + gap
        }
        textPaint.textSize = size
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

    private var used = 0

    /** The next free box of [placed], for [owner]'s label or a dot (null). */
    private fun box(owner: Item?): RectF {
        if (used == placed.size) { placed += RectF(); owners += null }
        owners[used] = owner
        return placed[used++]
    }

    /** You and the alerts' dots: no label covers them. */
    private fun placeDots() {
        used = 0
        val r = 9 * density
        box(null).set(cx() - r, cy() - r, cx() + r, cy() + r)
        for ((i, it) in items.withIndex()) if (it.b.flagged) box(null).set(xs[i] - r, ys[i] - r, xs[i] + r, ys[i] + r)
    }

    /** Names beside their dots on a plate, with how close under them; one with no free side is left out (tap the dot for it). */
    private fun drawLabels(canvas: Canvas) {
        val pad = 4 * density
        room.set(pad, pad, width - pad, height - footerHeight() - legendHeight())
        for ((i, it) in labelled) {
            val title = android.text.TextUtils.ellipsize(it.title ?: continue, labelPaint, width * 0.45f, android.text.TextUtils.TruncateAt.END)
            val w = maxOf(labelPaint.measureText(title, 0, title.length), it.detail?.let { d -> detailPaint.measureText(d) } ?: 0f) + 2 * pad
            val h = labelPaint.textSize + (if (it.detail != null) detailPaint.textSize + 2 * density else 0f) + 2 * pad
            val at = box(it)
            val side = RadarLayout.label(xs[i], ys[i], w, h, 11 * density, sides[it.b.mac] ?: 0, room, placed, used - 1, at)
            if (side < 0) { used--; continue }
            sides[it.b.mac] = side
            canvas.drawRoundRect(at, 6 * density, 6 * density, platePaint)
            labelPaint.color = fade(ink, it.b.ageMs)
            canvas.drawText(title, 0, title.length, at.left + pad, at.top + pad + labelPaint.textSize * 0.9f, labelPaint)
            it.detail?.let { d ->
                detailPaint.color = labelPaint.color
                canvas.drawText(d, at.left + pad, at.bottom - pad - detailPaint.textSize * 0.1f, detailPaint)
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
            unplaced && compass.degrees != null -> pick("Dashed circle: side unknown · turn around slowly to find it", "Turn slowly to find its side")
            anywhere.isNotEmpty() -> pick("Dashed circle: could be anywhere on it", "Dashed = side unknown")
            directional -> pick("Closer = stronger signal · lines point to located alerts", "Lines point to located alerts")
            else -> pick("Closer to centre = stronger signal · angle is not direction", "Closer = stronger · angle isn't direction")
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_DOWN) return true
        if (event.action == MotionEvent.ACTION_UP) {
            place()
            // A name opens its device.
            val named = (0 until used).firstOrNull { owners[it] != null && placed[it].contains(event.x, event.y) }?.let { owners[it] }
            if (named != null && names) { performClick(); onBlipClick?.invoke(named.b); return true }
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
        /** At or above this, a dot is very close: it has a halo. */
        const val CLOSE_RSSI = -45
        /** Past this many dots the ordinary ones shrink and pale. */
        const val CROWD = 40
        /** Dashed circles for the strongest few alerts only: more would be a target, not a radar. */
        const val CIRCLES = 2
        const val NAMED_CAMERAS = 2
        const val SAMPLE_MS = 50L
        /** The next frame after this: a 60 Hz screen then draws every second one (33 ms waited for the third: 20 a second). */
        const val FRAME_MS = 25L
        /**
         * The sweep is a slice of the circle, so its front edge is anti-aliased: a gradient that just stops there shows
         * every pixel, most of all near the centre. Degrees: where the front is in the gradient, and how long the tail is.
         */
        const val SWEEP_FRONT = 324f
        const val SWEEP_TAIL = 130f
        val SWEEP_AT = floatArrayOf(0f, 0.54f, 0.64f, 0.74f, 0.83f, 0.9f, 1f)
        val SWEEP_ALPHA = intArrayOf(0, 0, 0x08, 0x18, 0x2E, 0x48, 0x48)
        /** Half the width of the soft line on the sweep's front, the same from the centre to the edge. */
        const val GLOW_DP = 4f
        /** Faster than a brisk walk (m/s): driving. */
        const val WALK_MS = 3f
    }
}
