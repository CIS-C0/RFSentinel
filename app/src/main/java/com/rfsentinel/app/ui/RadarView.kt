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
import com.rfsentinel.app.esp.RadarAlert
import com.rfsentinel.app.esp.V1Protocol.Arrow
import com.rfsentinel.app.service.DeviceRegistry
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Radar-style view of nearby devices, for a glance: is something flagged, how close, which way it's going.
 * Distance from the centre = signal strength (a stronger signal plots closer), in three bands. A single phone antenna
 * can't measure direction: an ordinary dot sits at a made-up angle, kept clear of the others and then kept, and an alert
 * without a known side looks the same, with a line under the radar saying so. An alert whose position is known
 * ([Blip.bearing]) plots in its real direction instead, with a line from you and its distance. Heading-up from the phone's
 * compass (set right by the GPS course while driving, [HeadingFusion]), else north-up. A radar detector's signal
 * ([Blip.sides]) lights the side of the car it comes from.
 */
class RadarView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    /** What heard it: a colour, the list's own, and a shape, with its name under the radar. */
    enum class Source(val label: String, val color: Int) {
        BLUETOOTH("Bluetooth", DeviceRows.BLUETOOTH_TAG_COLOR),
        WIFI("WiFi", DeviceRows.WIFI_TAG_COLOR),
        RADIO("Radio", com.rfsentinel.app.detect.Category.RADIO.colorArgb),
        CAMERA("Camera", com.rfsentinel.app.detect.Category.ALPR.colorArgb),
        DETECTOR("Radar detector", com.rfsentinel.app.detect.Category.ALPR.colorArgb)
    }

    /**
     * [color]: an alert's own; an ordinary dot takes its [source]'s. [bearing]: compass degrees from you to the device and
     * [distanceM] how far, when its position is known. [ageMs]: since it was last heard (the blip fades). [facing]: the way
     * a camera faces, compass degrees; null when not mapped. [trend]: 1 getting closer, -1 moving away ([DeviceRows.trend]).
     * [radar]: a radar detector's signal, placed on the side of the car it gives. [direction]: no position, but which side
     * of you it is on, from how its signal changes as you drive.
     */
    data class Blip(val mac: String, val rssi: Int, val color: Int, val flagged: Boolean, val label: String?,
                    val bearing: Float? = null, val distanceM: Float? = null, val ageMs: Long = 0L,
                    val source: Source = Source.BLUETOOTH, val facing: Float? = null, val trend: Int = 0,
                    val radar: RadarAlert? = null, val direction: com.rfsentinel.app.detect.Direction.Read? = null) {
        val sides get() = radar?.arrows ?: direction?.takeIf { bearing == null }?.lean?.let { setOf(if (it == 0) Arrow.FRONT else Arrow.REAR) }.orEmpty()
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
    private class Item(val b: Blip, val title: String?, val detail: String?, val angles: List<Float>)
    private var items: List<Item> = emptyList()
    /** What gets a name, in order: alerts, strongest first, then the nearest cameras. The first ones keep theirs when room runs out. */
    private var labelled: List<IndexedValue<Item>> = emptyList()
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
    /** The car's front on screen, degrees from up. Null [facing]: not known, up stands for it. */
    private var front = 0f
    private var facing: Float? = null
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
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val youPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = you }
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
        val onSide = HashMap<Arrow, Int>()
        val sided = list.filter { it.sides.isNotEmpty() }.associate { b ->
            b.mac to RadarLayout.sideAngles(b.sides, onSide.merge(b.sides.min(), 1, Int::plus)!! - 1)
        }
        items = list.sortedBy { it.flagged }.map { b ->
            // How close, its side when known, and which way it's going: what a driver acts on.
            val detail = b.radar?.let { a -> listOfNotNull(a.level, a.where).joinToString(" · ") } ?: listOfNotNull(
                listOfNotNull(b.distanceM?.let { DeviceIntel.formatDistance(it.toDouble()) } ?: com.rfsentinel.app.util.ProximityUtil.band(b.rssi),
                    b.bearing?.let { Sweep.compassPoint(it) }).joinToString(" "),
                b.direction?.takeIf { b.bearing == null }?.line,
                when { b.trend > 0 -> "getting closer"; b.trend < 0 -> "moving away"; else -> null }).joinToString(" · ")
            Item(b, b.label, detail.takeIf { it.isNotEmpty() && (b.flagged || b.camera) }, sided[b.mac].orEmpty())
        }
        moving = !still && (sweepLine || items.any { it.b.flagged })
        val named = items.withIndex().filter { it.value.title != null }.sortedByDescending { if (it.value.b.radar != null) 0 else it.value.b.rssi } // a radar signal keeps its name first
        val alerts = named.filter { it.value.b.flagged }
        labelled = alerts + named.filter { it.value.b.camera && !it.value.b.flagged }.take(NAMED_CAMERAS)
        legend = Source.entries.filter { s -> items.any { it.b.source == s } }
        sides.keys.retainAll(labelled.mapTo(HashSet()) { it.value.b.mac })
        spread()
        if (xs.size < items.size) { xs = FloatArray(items.size); ys = FloatArray(items.size) }
        directional = list.any { it.bearing != null && !it.camera }
        // Turning finds a Bluetooth or WiFi alert's side, not an SDR's or a radar detector's. Driving finds one being followed.
        unplaced = list.any { it.flagged && it.bearing == null && it.direction == null && it.source != Source.RADIO && it.source != Source.DETECTOR }
        contentDescription = "Radar: ${list.size} devices, ${list.count { it.flagged }} alerts" +
            alerts.joinToString("") { ", ${it.value.title} ${it.value.detail.orEmpty()}" }
        invalidate()
    }

    /** Gives each new dot without a direction its angle, alerts first, clear of the ones already there. */
    private fun spread() {
        val loose = items.filter { it.b.bearing == null && it.angles.isEmpty() }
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

    /** Screen angle of [deg] from the car's front, which is up, or where the car points on a north-up radar. */
    private fun carAngle(deg: Float) = Math.toRadians((deg + front - 90f).toDouble())

    /** Where each blip goes now, into [xs] / [ys] (the heading turns the located ones). */
    private fun place() {
        val cx = cx(); val cy = cy(); val rad = radius()
        for ((i, it) in items.withIndex()) {
            val r = rad * RadarLayout.fraction(it.b.rssi)
            // A made-up angle: still on screen, or turned with north as if it were a bearing (same place facing north).
            val a = it.b.bearing?.let { screenAngle(it) } ?: it.angles.firstOrNull()?.let(::carAngle)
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
        this.facing = facing
        heading = if (northUp) null else facing
        front = if (heading != null) 0f else facing ?: 0f

        // Signal bands: Near (>= -60), Nearby (>= -80), Far.
        val near = rad * RadarLayout.fraction(-60)
        val nearby = rad * RadarLayout.fraction(-80)
        canvas.drawCircle(cx, cy, near, ringPaint)
        canvas.drawCircle(cx, cy, nearby, ringPaint)
        canvas.drawCircle(cx, cy, rad, ringPaint)
        canvas.drawText("Near", cx + 8 * density, cy - near + textPaint.textSize + 2 * density, textPaint)
        canvas.drawText("Nearby", cx + 8 * density, cy - nearby + textPaint.textSize + 2 * density, textPaint)
        canvas.drawText("Far", cx + 8 * density, cy - rad + textPaint.textSize + 2 * density, textPaint)

        if (sweepLine && !still) {
            canvas.save()
            canvas.rotate(LiveWindow.sweepAngle(now), cx, cy)
            canvas.drawCircle(cx, cy, rad, sweepPaint)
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
        // A crowd steps back so an alert in it still stands out.
        val crowd = items.size > CROWD
        // Ordinary devices first so flagged ones draw on top.
        for ((i, it) in items.withIndex()) {
            val b = it.b
            val x = xs[i]; val y = ys[i]
            val own = sourceColors[b.source.ordinal]
            val color = fade(if (b.flagged || b.camera) DeviceRows.legible(context, b.color, 0.3f) else if (crowd) alpha(own, 0xB0) else own, b.ageMs)
            if (b.camera) { drawCamera(canvas, b, x, y, color); continue }
            if (it.angles.isNotEmpty()) { drawSides(canvas, it, cx, cy, rad, color, t); continue }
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
            drawAlert(canvas, x, y, color, fade(own, b.ageMs), t)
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

    /** An alert's dot, with its beat [t] (0 to 1) and the source's colour around it. */
    private fun drawAlert(canvas: Canvas, x: Float, y: Float, color: Int, ring: Int, t: Float) {
        val dot = 7 * density
        pulsePaint.color = alpha(color, ((1f - t) * 200 * (color ushr 24) / 255).toInt())
        canvas.drawCircle(x, y, dot + 14 * t * density, pulsePaint)
        blipPaint.color = color
        canvas.drawCircle(x, y, dot, blipPaint)
        sourcePaint.color = ring
        canvas.drawCircle(x, y, dot + 1.5f * density, sourcePaint)
    }

    /** A radar detector's signal, or a hit ahead or behind: its whole side shaded, as only the side is known, and a dot closer the stronger it is. */
    private fun drawSides(canvas: Canvas, it: Item, cx: Float, cy: Float, rad: Float, color: Int, t: Float) {
        val r = rad * RadarLayout.fraction(it.b.rssi)
        for (deg in it.angles) {
            // The side itself, without the fanning out of several dots on it.
            val side = Math.round(deg / 90f) * 90f
            drawSector(canvas, cx, cy, rad, Math.toDegrees(carAngle(side)).toFloat(), 40f, alpha(color, if (it.b.flagged) 0x66 - (0x30 * t).toInt() else 0x1C))
            val a = carAngle(deg)
            val x = cx + (r * cos(a)).toFloat(); val y = cy + (r * sin(a)).toFloat()
            if (it.b.flagged) drawAlert(canvas, x, y, color, color, t) else drawDot(canvas, it.b.source, x, y, 5 * density, color)
        }
    }

    /** A slice of [half] degrees each side of the screen angle [mid]. */
    private fun drawSector(canvas: Canvas, x: Float, y: Float, r: Float, mid: Float, half: Float, color: Int) {
        coneBox.set(x - r, y - r, x + r, y + r)
        cone.reset(); cone.moveTo(x, y)
        cone.arcTo(coneBox, mid - half, 2 * half)
        cone.close()
        conePaint.color = color
        canvas.drawPath(cone, conePaint)
    }

    /** The source's shape: Bluetooth and WiFi a dot, told apart by colour, radio a diamond, a camera a square, a radar detector a triangle. */
    private fun drawDot(canvas: Canvas, source: Source, x: Float, y: Float, r: Float, color: Int) {
        blipPaint.color = color
        when (source) {
            Source.BLUETOOTH, Source.WIFI -> canvas.drawCircle(x, y, r, blipPaint)
            Source.CAMERA -> canvas.drawRect(x - r, y - r, x + r, y + r, blipPaint)
            Source.DETECTOR -> {
                cone.reset(); cone.moveTo(x, y - r); cone.lineTo(x + r, y + r); cone.lineTo(x - r, y + r); cone.close()
                canvas.drawPath(cone, blipPaint)
            }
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
            drawSector(canvas, x, y, 22 * density, Math.toDegrees(screenAngle(f)).toFloat(), 30f, alpha(color, 0x44 * (color ushr 24) / 255))
        }
        val s = 4.5f * density
        blipPaint.color = color
        canvas.drawRect(x - s, y - s, x + s, y + s, blipPaint)
        sourcePaint.color = alpha(ThemeManager.onSolid(context), 0xCC)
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
            val radar = it.b.radar
            val plate = platePaint.color
            if (radar != null) platePaint.color = RadarDisplayView.SCREEN
            canvas.drawRoundRect(at, 6 * density, 6 * density, platePaint)
            platePaint.color = plate
            val y = at.top + pad + labelPaint.textSize * 0.9f
            labelPaint.color = if (radar != null) RadarDisplayView.FREQUENCY else fade(ink, it.b.ageMs)
            canvas.drawText(title, 0, title.length, at.left + pad, y, labelPaint)
            if (radar != null) {
                // The band over it in its own colour, as on the detector.
                labelPaint.color = RadarDisplayView.bandColor(radar)
                canvas.drawText(title, 0, min(radar.band.length, title.length), at.left + pad, y, labelPaint)
                labelPaint.color = Color.WHITE
            }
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
            unplaced && compass.degrees != null -> pick("Alert side unknown: turn around slowly to find it", "Turn slowly to find its side")
            items.any { it.b.flagged && it.b.bearing == null && it.angles.isEmpty() && it.b.direction == null } -> pick("Alert side unknown: only its distance is real", "Alert side unknown")
            items.any { it.angles.isNotEmpty() } -> if (facing == null) pick("No compass: for the shaded side, up is ahead of your car", "No compass: up is ahead of your car")
                else if (items.any { it.b.direction != null && it.angles.isNotEmpty() }) pick("Shaded: the side of your car it is on · closer = stronger", "Shaded: the side it is on")
                else pick("Shaded: the side your radar detector gives · closer = stronger", "Shaded: your radar detector's side")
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
                var d = hypot(xs[i] - event.x, ys[i] - event.y)
                // One "to the side" has a dot on each side.
                val r = radius() * RadarLayout.fraction(items[i].b.rssi)
                for (deg in items[i].angles.drop(1)) carAngle(deg).let { a ->
                    d = min(d, hypot(cx() + (r * cos(a)).toFloat() - event.x, cy() + (r * sin(a)).toFloat() - event.y))
                }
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
        const val NAMED_CAMERAS = 2
        const val SAMPLE_MS = 50L
        const val FRAME_MS = 33L
        /** Faster than a brisk walk (m/s): driving. */
        const val WALK_MS = 3f
    }
}
