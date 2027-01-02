package com.rfsentinel.app.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import com.rfsentinel.app.R
import com.rfsentinel.app.data.DeviceNames
import com.rfsentinel.app.databinding.ViewLiveReadBinding
import com.rfsentinel.app.detect.DeviceIntel
import com.rfsentinel.app.service.DeviceRegistry
import com.rfsentinel.app.util.AlertPlayer
import com.rfsentinel.app.util.Beeper
import com.rfsentinel.app.util.Prefs
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The live read of the device being followed - by Locate (the device screen's beeps) or by pinpointing a flagged
 * device - for the card over the map and under the floating map ([LiveReadCard]): what it is, how strong, how far.
 * Locate keeps beeping when you leave the device screen to look at the map, until Stop, the card's ✕, the scan
 * stopping or the device going out of range.
 */
object LiveRead {

    enum class Mode(val label: String) { LOCATE("LOCATING"), PINPOINT("PINPOINTING"), LOCKED("LOCKED ON"), LAST("LAST HIT") }

    /**
     * [rssi] and [distanceM] are null while it isn't heard; [trend] 1 getting closer, -1 moving away, 0 steady.
     * [sweep]: the on-foot sweep's hint while locating on a phone with a compass.
     */
    data class Read(
        val mode: Mode, val mac: String, val title: String, val tag: String?, val color: Int,
        val rssi: Int?, val distanceM: Double?, val trend: Int, val sweep: String? = null,
        /** Locating on foot: metres back to where it was heard strongest, once you walked past it ([HotCold]). */
        val passedM: Int? = null,
        /** Locked on ([com.rfsentinel.app.usb.LockOn]): channel, readings a second and slope, e.g. "ch 157 · 9/s · +1.8 dB/s". */
        val lock: String? = null,
        /** Locked on and the signal peaked well above where it is now: you passed it. */
        val passed: Boolean = false,
        /** Ahead, behind or moving with you ([com.rfsentinel.app.detect.Direction]), null while that isn't clear; [directionPending]: being worked out. */
        val direction: com.rfsentinel.app.detect.Direction.Read? = null,
        val directionPending: Boolean = false
    )

    private const val TICK_MS = 1_000L
    /** While locked on: the card follows the fast readings. */
    private const val LOCK_TICK_MS = 250L
    /** Lock-on sound cues: no closer than this. */
    private const val CUE_GAP_MS = 4_000L
    /** Quick enough to catch nearly every packet of a fast-advertising device during a brisk turn. */
    private const val SAMPLE_MS = 50L
    /** Walked this far since the lock: the direction is old, sweep again. */
    const val SWEEP_STALE_M = 25f
    /** Walked this far before it locked: the sweep starts over where you are. */
    private const val SWEEP_MOVE_M = 5.0
    /** Heard within this: its signal is live. */
    private const val HEARD_MS = 10_000L
    /** A pinpointed device unheard this long gives way to another flagged one. */
    private const val PINPOINT_SWITCH_MS = 15_000L
    /** The pinpointing card hides after this on one device (pinpointing goes on), so a parked one doesn't keep it up. */
    private const val PINPOINT_CARD_MS = 60_000L
    /** After a lock-on its card stays as long as the hit does in the list, but no longer than this. */
    private const val LAST_CARD_S = 60
    private const val NO_FLAG_COLOR = 0xFF9AA5AD.toInt()

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<(Read?) -> Unit>()

    // ---- Locate (main thread) ----
    /** The address Locate was started on, null when off. */
    @Volatile var locating: String? = null
        private set
    /** The address it is heard under now (it changes when the device rotates its address). */
    private var followed: String? = null
    private var appContext: Context? = null

    // ---- Sweep (main thread): compass heading + each new signal reading while locating ----
    private val sweep = Sweep()
    /** The way the phone faces (true north, flat or upright), shared with the radar. */
    private var compass: Compass? = null
    /** Compass degrees the phone faces, null without a compass or before its first reading. */
    val heading get() = compass?.degrees
    private var sweepFed = 0L
    private var tickAt = 0L
    private var tickHeading: Float? = null
    /** Where this sweep's readings started: walking off starts it over. */
    private var sweepFrom: Motion.Pos? = null
    /** The direction the sweep locked on (kept until Sweep again or Locate stops), and where you stood then. */
    private var lock: Sweep.Estimate? = null
    private var lockedAt: android.location.Location? = null

    // ---- Hot and cold (main thread): each new raw reading while locating ----
    /** The newest raw reading: when, how strong, and how long after the one before (for [Beeper.tickFreshMs]). */
    private var heardAt = 0L
    private var heardRssi = 0
    private var heardGap = Long.MAX_VALUE
    /** The strongest it was heard on this hunt and where you stood ([HotCold]); [hotFrame]: the step tracker's frame then. */
    private var hot = com.rfsentinel.app.detect.HotCold()
    private var hotFrame = 0
    private var warmerAt = 0L
    /** "Warmer" pings come no closer together than this: walking straight at it would ping at every step. */
    private const val WARMER_GAP_MS = 700L

    /** The sweep as the Locate guide draws it. [moved]: metres walked since it locked. */
    class SweepState(val heading: Float?, val sectors: Array<Float?>, val covered: Int,
                     val estimate: Sweep.Estimate?, val locked: Sweep.Estimate?, val moved: Float?, val upright: Boolean)

    // ---- Pinpoint (the scan's pipeline thread) ----
    private var pinMac: String? = null
    private var pinHeard = 0L
    /** When [pinMac] became the one read. */
    @Volatile private var pinSince = 0L
    @Volatile private var pinUntil = 0L
    /** The pinpointed device whose card was dismissed (it comes back for another device or the next pinpointing). */
    @Volatile private var dismissedPin: String? = null

    /** Starts Locate on [mac]: beeps that speed up as the signal gets stronger. Main thread. */
    fun startLocate(context: Context, mac: String) {
        stopLocate()
        appContext = context.applicationContext
        locating = mac
        followed = null
        sweep.clear(); sweepFed = 0L; lock = null; lockedAt = null; sweepFrom = null
        heardAt = 0L; heardGap = Long.MAX_VALUE; hot = com.rfsentinel.app.detect.HotCold(); warmerAt = 0L
        compass = Compass(context).also { c ->
            com.rfsentinel.app.service.ScanForegroundService.lastFix?.let { c.setLocation(it.latitude, it.longitude, it.altitude) }
            c.start()
        }
        Motion.start(context)
        main.post(beep)
        main.post(sample)
        tick()
    }

    /** Forgets the sweep and its lock, for a fresh turn (somewhere new, or a lock that looks wrong). Main thread. */
    fun sweepAgain() {
        sweep.clear(); sweepFed = 0L; lock = null; lockedAt = null; sweepFrom = null
        tick()
    }

    /** What the Locate guide shows, null when not locating. Main thread. */
    fun sweepState(now: Long = System.currentTimeMillis()): SweepState? {
        if (locating == null) return null
        val mac = locating ?: return null
        // Placed (it stays put as you walk): no need to sweep again.
        val moved = if (RadarTrack.place(mac, now) != null) null
            else lockedAt?.let { a -> com.rfsentinel.app.service.ScanForegroundService.lastFix?.distanceTo(a) }
        return SweepState(heading, sweep.sectors(now), sweep.covered(now), sweep.estimate(now), held(now), moved, compass?.upright == true)
    }

    /** The lock, turned to where the device is from where you stand now once [RadarTrack] placed it. */
    private fun held(now: Long): Sweep.Estimate? {
        val l = lock ?: return null
        val mac = locating ?: return l
        return RadarTrack.place(mac, now)?.let { l.copy(bearing = it.bearing) } ?: l
    }

    /** The locked direction (compass degrees) of [mac] while it is being located, for the radar. Main thread. */
    fun sweptBearing(mac: String): Float? {
        val m = locating ?: return null
        return held(System.currentTimeMillis())?.bearing?.takeIf { mac == m || mac == followed }
    }

    /** Main thread. */
    fun stopLocate() {
        main.removeCallbacks(beep)
        main.removeCallbacks(sample)
        val was = locating != null
        locating = null; followed = null
        compass?.stop(); compass = null
        if (was) { Motion.stop(); tick() }
    }

    private val beep = object : Runnable {
        override fun run() {
            val mac = locating ?: return
            val ctx = appContext ?: return
            // Keeps following it when it changes its address (a tag rotating its random address).
            val liveMac = DeviceRegistry.currentAddress(mac)
            if (liveMac != followed) {
                if (followed != null) Toast.makeText(ctx, "It changed its address: still following it", Toast.LENGTH_SHORT).show()
                followed = liveMac
            }
            // Out of range (gone from the list): Locate ends, as on the device screen.
            DeviceRegistry.get(liveMac) ?: DeviceRegistry.get(mac) ?: run { stopLocate(); return }
            // Only while it is being heard ([sample] notes each packet): beeps that go on after it went quiet say
            // nothing about where it is. A slow advertiser (a tag every 2 s) still beeps without a break.
            if (heardAt == 0L || System.currentTimeMillis() - heardAt > Beeper.tickFreshMs(heardGap)) { main.postDelayed(this, 100L); return }
            AlertPlayer.locateTick(ctx, heardRssi)
            // Faster as the signal gets stronger, by the newest raw reading: the smoothed one is a second or two behind your steps.
            main.postDelayed(this, Beeper.tickIntervalMs(heardRssi))
        }
    }

    /**
     * Twenty times a second: each new raw signal reading with the way the phone faced when it was heard. Locks the
     * direction once the turn makes it clear and it holds, with a short buzz.
     */
    private val sample = object : Runnable {
        override fun run() {
            val mac = locating ?: return
            main.postDelayed(this, SAMPLE_MS)
            hotCold(mac)
            val h = heading ?: return
            val now = System.currentTimeMillis()
            val t0 = tickAt; val h0 = tickHeading ?: h
            tickAt = now; tickHeading = h
            // Only on your chest: held flat it isn't the sweep the guide shows.
            if (compass?.upright != true) return
            val pos = Motion.position
            val from = sweepFrom
            if (lock == null && pos != null && from != null && kotlin.math.hypot(pos.x - from.x, pos.y - from.y) > SWEEP_MOVE_M) {
                sweep.clear(); sweepFrom = null
            }
            sweep.face(now, h)
            val (seen, a) = DeviceRegistry.lastHeard(followed ?: mac) ?: return
            if (seen == sweepFed) return
            sweepFed = seen
            val facing = Sweep.headingAt(seen, t0, h0, now, h)
            sweep.add(seen, facing, a.rssi)
            if (sweepFrom == null) sweepFrom = pos
            RadarTrack.reading(mac, seen, facing, a)
            if (lock != null) return
            val e = sweep.settled(seen) ?: return
            lock = e
            lockedAt = com.rfsentinel.app.service.ScanForegroundService.lastFix
            RadarTrack.line(mac, e.bearing, e.confidence, seen)
            appContext?.let { AlertPlayer.vibrate(it, longArrayOf(0, 60, 90, 60)) }
            tick()
        }
    }

    /**
     * Each new raw reading of the located device, compass or not: the beeps' rate and freshness, and the hunt's
     * strongest reading with where you stood. A new strongest is "warmer": a rising chirp and a tap.
     */
    private fun hotCold(mac: String) {
        val (seen, a) = DeviceRegistry.lastHeard(followed ?: mac) ?: return
        if (seen == heardAt) return
        heardGap = if (heardAt == 0L) Long.MAX_VALUE else seen - heardAt
        heardAt = seen; heardRssi = a.rssi
        if (Motion.generation != hotFrame) { hotFrame = Motion.generation; hot.lostPlace() }
        val pos = Motion.position
        val now = System.currentTimeMillis()
        if (hot.add(a.rssi, pos?.x, pos?.y) && now - warmerAt >= WARMER_GAP_MS) {
            warmerAt = now
            appContext?.let { AlertPlayer.locateWarmer(it) }
        }
    }

    /**
     * A flagged device was heard while pinpointing is on (any thread): it becomes the one read, unless the one
     * already read was heard in the last [PINPOINT_SWITCH_MS]. [until]: when pinpointing ends unless heard again.
     */
    @Synchronized
    fun pinpoint(mac: String, now: Long, until: Long) {
        val cur = pinMac
        if (now > pinUntil) dismissedPin = null // a new round of pinpointing
        if (cur == null || cur == mac || now > pinUntil || now - pinHeard > PINPOINT_SWITCH_MS) {
            if (cur != mac || now > pinUntil) pinSince = now
            pinMac = mac; pinHeard = now
        }
        val starting = now > pinUntil
        pinUntil = until
        if (starting) main.post { tick() }
    }

    /** The scan stopped: no Locate, no pinpointing. */
    fun reset() = main.post {
        stopLocate()
        RadarTrack.clear()
        lastLock = null
        synchronized(this) { pinMac = null; pinUntil = 0L; dismissedPin = null }
        tick()
    }

    /** The card's ✕: ends Locate, or hides the card for the device being pinpointed. Main thread. */
    fun dismiss() {
        if (locating != null) { stopLocate(); return }
        if (com.rfsentinel.app.usb.LockOn.target != null) {
            com.rfsentinel.app.usb.LockOn.release("dismissed on the card", com.rfsentinel.app.usb.LockOn.DISMISS_MS)
        }
        lastLock = null
        dismissedPin = synchronized(this) { pinMac }
        tick()
    }

    /** What to show now, or null for no card. */
    fun current(now: Long = System.currentTimeMillis()): Read? {
        locating?.let { m -> return read(Mode.LOCATE, m, now).copy(sweep = sweepText(now), passedM = Motion.position?.let { hot.passedM(it.x, it.y) }) }
        lockRead(now)?.let { lastLock = it.mac; lastLockAt = now; return it }
        val p = synchronized(this) { pinMac }
        val pin = if (p == null || now > pinUntil || p == dismissedPin || now - pinSince > PINPOINT_CARD_MS) null else read(Mode.PINPOINT, p, now)
        // One that is heard now comes before the last one that was.
        return pin?.takeIf { it.rssi != null } ?: lastRead(now) ?: pin
    }

    /** The hit last locked on (null once its card was closed), and until when the lock-on held. Main thread. */
    private var lastLock: String? = null
    private var lastLockAt = 0L

    /**
     * The lock-on is over (usually because the signal is gone): its card stays while there is a direction to show, which goes on
     * being worked out from how you move, for as long as the hit stays in the list (Settings › Scanning).
     */
    private fun lastRead(now: Long): Read? {
        val mac = lastLock ?: return null
        val holdMs = (cueContext?.let { Prefs.liveExternalSec(it) } ?: LAST_CARD_S).coerceAtMost(LAST_CARD_S) * 1000L
        if (now - lastLockAt !in 0..holdMs || com.rfsentinel.app.data.WhitelistCache.contains(mac)) { lastLock = null; return null }
        val r = read(Mode.LAST, mac, now)
        if (r.direction == null) return null
        val s = DeviceRegistry.get(r.mac) ?: DeviceRegistry.get(mac)
        return r.copy(lock = "heard " + DeviceRows.ago((now - (s?.lastSeen ?: lastLockAt)).coerceAtLeast(0L) / 1000))
    }

    /** The lock-on read ([com.rfsentinel.app.usb.LockOn]): its fast readings, not the list's once-a-sweep ones. */
    private fun lockRead(now: Long): Read? {
        val l = com.rfsentinel.app.usb.LockOn.read(now) ?: return null
        val mac = l.mac.uppercase()
        val base = read(Mode.LOCKED, mac, now)
        val slope = l.slope?.let { " · %+.1f dB/s".format(it) }.orEmpty()
        return base.copy(
            rssi = l.level, trend = l.direction, passed = l.passed,
            lock = "ch ${l.channel} · ${Math.round(l.perSecond)}/s$slope"
        )
    }

    // ---- Lock-on cues (main thread): a sound when the followed hit's signal turns ----
    private var cueContext: Context? = null
    private var cueDir = 0
    private var cueAt = 0L
    private var steadySince = 0L
    private val lockWatch = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val l = com.rfsentinel.app.usb.LockOn.read(now)
            if (l == null) { cueDir = 0; tick(); return }
            val dir = if (l.passed) 2 else l.direction
            if (dir != 0 && dir != cueDir && now - cueAt >= CUE_GAP_MS) {
                cueAt = now
                // While its direction is worked out, "Behind you" says the passing.
                val spoken = dir == 2 && (com.rfsentinel.app.detect.Direction.read(l.mac, now) != null || com.rfsentinel.app.detect.Direction.workingOn(l.mac, now))
                cueContext?.let { AlertPlayer.lockTrend(it, dir, voice = !spoken) }
            }
            // A turn is cued once; steady for a while, the next turn is news again.
            if (dir != 0) { cueDir = dir; steadySince = 0L }
            else if (steadySince == 0L) steadySince = now
            else if (now - steadySince > CUE_GAP_MS + 2_000L) cueDir = 0
            main.postDelayed(this, 500L)
        }
    }

    /** A lock-on started or goes on (any thread): sound cues as its signal turns, and the card follows it. */
    fun lockOn(context: Context) {
        val app = context.applicationContext
        main.post {
            cueContext = app
            main.removeCallbacks(lockWatch)
            main.post(lockWatch)
            tick()
        }
    }

    private fun read(mode: Mode, mac: String, now: Long): Read {
        val liveMac = DeviceRegistry.currentAddress(mac)
        val s = DeviceRegistry.get(liveMac) ?: DeviceRegistry.get(mac)
        val hit = s?.best
        val heard = s != null && now - s.lastSeen <= HEARD_MS
        return Read(
            mode, liveMac,
            title = DeviceNames.of(mac) ?: hit?.label ?: s?.name ?: s?.deviceType ?: mac,
            tag = hit?.category?.shortTag,
            color = hit?.category?.colorArgb ?: NO_FLAG_COLOR,
            rssi = s?.rssi?.takeIf { heard },
            distanceM = s?.distanceM?.takeIf { heard && it > 0 },
            trend = if (heard) trend(s!!) else 0,
            direction = if (mode == Mode.LOCATE) null else com.rfsentinel.app.detect.Direction.read(liveMac, now),
            directionPending = mode != Mode.LOCATE && com.rfsentinel.app.detect.Direction.workingOn(liveMac, now)
        )
    }

    /** The sweep's hint while locating: how to turn, then the locked direction. Null without a compass. Main thread. */
    fun sweepText(now: Long = System.currentTimeMillis()): String? {
        val h = heading ?: return null
        val l = held(now) ?: return if (compass?.upright != true) "Hold the phone upright on your chest"
            else "Phone on your chest, turn round: ${sweep.covered(now) * 360 / Sweep.SECTORS}° of 360°"
        val moved = sweepState(now)?.moved?.takeIf { it > SWEEP_STALE_M }
        val far = locating?.let { RadarTrack.place(it, now) }?.let { " · ~" + DeviceIntel.formatDistance(it.distanceM.toDouble()) }.orEmpty()
        return "${Sweep.compassPoint(l.bearing)}$far · ${turnText(Sweep.turn(h, l.bearing))} · " +
            if (moved != null) "you moved, sweep again" else "${(l.confidence * 100).toInt()}% sure"
    }

    /** "Strongest 6 m back: you walked past it" while locating on foot, once that is so; else null. Main thread. */
    fun passedText(): String? = if (locating == null) null else Motion.position?.let { hot.passedM(it.x, it.y) }
        ?.let { "Strongest ${DeviceIntel.formatDistance(it.toDouble())} back: you walked past it" }

    /** "ahead", "turn right 40°" or "turn left 40°". */
    fun turnText(turn: Int) = when {
        kotlin.math.abs(turn) <= 20 -> "ahead"
        turn > 0 -> "turn right $turn°"
        else -> "turn left ${-turn}°"
    }

    /** 1 getting closer, -1 moving away, 0 steady: the newest reading against the few before it. */
    fun trend(s: DeviceRegistry.Snapshot): Int {
        val recent = s.history.takeLast(6).dropLast(1)
        if (recent.isEmpty()) return 0
        val avg = recent.map { it.rssi }.average()
        return when {
            s.rssi > avg + 3 -> 1
            s.rssi < avg - 3 -> -1
            else -> 0
        }
    }

    /** Calls [onRead] now and about once a second while there is something to read (null once it ends). Main thread. */
    fun addListener(onRead: (Read?) -> Unit): () -> Unit {
        listeners.add(onRead)
        tick()
        return { listeners.remove(onRead) }
    }

    private val ticker = Runnable { tick() }

    private fun tick() {
        main.removeCallbacks(ticker)
        if (listeners.isEmpty()) return
        val r = current()
        listeners.forEach { runCatching { it(r) } }
        val locked = com.rfsentinel.app.usb.LockOn.target != null
        if (r != null || locating != null || locked || System.currentTimeMillis() <= pinUntil) main.postDelayed(ticker, if (locked) LOCK_TICK_MS else TICK_MS)
    }
}

/**
 * The live read card: a rounded dark card like the map's alert card, with what is being followed, a signal bar
 * and the rough distance, and a ✕ ([LiveRead.dismiss]). Respects Discreet mode (no name, no flag).
 */
internal class LiveReadCard(private val b: ViewLiveReadBinding) {
    private val ctx = b.root.context

    init {
        b.liveClose.imageTintList = ColorStateList.valueOf(0xFFB0BAC1.toInt())
        b.liveClose.setOnClickListener { LiveRead.dismiss() }
        b.liveBar.track = 0x33FFFFFF
    }

    fun show(r: LiveRead.Read?) {
        if (r == null) { b.root.visibility = View.GONE; return }
        val discreet = Prefs.discreetMode(ctx)
        b.liveContext.text = if (r.lock != null) "${r.mode.label} · ${r.lock}" else r.mode.label
        b.liveTag.text = if (discreet) "" else r.tag.orEmpty()
        b.liveTag.setTextColor(r.color)
        b.liveTitle.text = if (discreet) "Live read" else r.title
        val move = // Walked past it: where it was strongest says more than "farther".
            r.passedM?.let { "▼ strongest ${DeviceIntel.formatDistance(it.toDouble())} back" }
                ?: (if (r.passed && r.direction == null) "▼ past it, moving away" else null)
                // Under a direction line, whose arrows mean ahead and behind: words only.
                ?: if (r.direction != null || r.directionPending) when (r.trend) { 1 -> "getting closer"; -1 -> "getting farther"; else -> null }
                else when (r.trend) { 1 -> "▲ closer"; -1 -> "▼ farther"; else -> if (r.lock != null) "● steady" else null }
        val numbers = listOfNotNull("${r.rssi} dBm", r.distanceM?.let { DeviceIntel.formatDistance(it) + " (rough)" })
        // While driving, how it moves comes first: never at an end that is cut off.
        val moving = r.lock != null || r.direction != null || r.directionPending
        b.liveDetail.text = if (r.rssi == null) "Not heard right now"
            else (if (moving) listOfNotNull(move?.replaceFirstChar(Char::uppercase)) + numbers else numbers + listOfNotNull(move)).joinToString(" · ")
        b.liveDirection.text = r.direction?.line ?: "Finding its direction"
        b.liveDirection.setTextColor(r.direction?.colorArgb ?: 0xFF9AA5AD.toInt())
        b.liveDirection.visibility = if (r.direction != null || r.directionPending) View.VISIBLE else View.GONE
        b.liveSweep.text = r.sweep
        b.liveSweep.visibility = if (r.sweep == null) View.GONE else View.VISIBLE
        val level = VisualMode.dbmLevel(r.rssi)
        b.liveBar.set(level, VisualMode.heat(level))
        b.liveClose.contentDescription = when (r.mode) { LiveRead.Mode.LOCATE -> "Stop locating"; LiveRead.Mode.LOCKED -> "Stop the lock-on"; else -> "Hide the live read" }
        b.root.visibility = View.VISIBLE
    }
}

/**
 * The live read card in a small window of its own over other apps (under the floating map, beside the threat
 * bubble), shown while there is a read. [place] sets the window's gravity, x, y and width for a card [height]
 * tall; call [replace] when what it sits by moves. [wanted]: false while another overlay shows the card.
 */
internal class LiveReadOverlay(
    private val context: Context,
    private val wanted: () -> Boolean = { true },
    private val place: (lp: WindowManager.LayoutParams, height: Int) -> Unit
) {
    private var b: ViewLiveReadBinding? = null
    private var lp: WindowManager.LayoutParams? = null
    private var card: LiveReadCard? = null
    private var stopListening: (() -> Unit)? = null
    private val wm get() = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    fun start() { if (stopListening == null) stopListening = LiveRead.addListener { show(it) } }

    fun stop() {
        stopListening?.invoke(); stopListening = null
        remove()
    }

    fun replace() {
        val b = b ?: return; val lp = lp ?: return
        place(lp, b.root.height.takeIf { it > 0 } ?: (84 * context.resources.displayMetrics.density).toInt())
        runCatching { wm.updateViewLayout(b.root, lp) }
    }

    private fun show(r: LiveRead.Read?) {
        if (r == null || !wanted()) { remove(); return }
        if (b == null) {
            val nb = ViewLiveReadBinding.inflate(LayoutInflater.from(ContextThemeWrapper(context, R.style.Theme_RFSentinel)))
            // A little smaller than on the full map: it sits beside another app.
            nb.liveTitle.textSize = 14f; nb.liveDetail.textSize = 12f; nb.liveSweep.textSize = 12f
            nb.root.elevation = 6f * context.resources.displayMetrics.density
            val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
            val nlp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
            )
            if (runCatching { wm.addView(nb.root, nlp) }.isFailure) return
            b = nb; lp = nlp; card = LiveReadCard(nb)
            // Placed again once its height is known (it may go above what it sits by when there's no room below).
            nb.root.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                if (bottom - top != oldBottom - oldTop) replace()
            }
        }
        card?.show(r)
        replace()
    }

    private fun remove() {
        val v = b ?: return
        runCatching { wm.removeView(v.root) }
        b = null; lp = null; card = null
    }
}
