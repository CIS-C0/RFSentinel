package com.rfsentinel.app.detect

import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * Ahead, behind or moving with you (Settings › USB WiFi: direction of police hits): follows every police-type hit you drive
 * past - in-car WiFi, vehicle routers (AirLink, Cradlepoint...), Axon Bluetooth - with one [AheadBehind] each, fed with its
 * readings as they come and with your GPS track, and keeps what to show ([read]).
 *
 * Which hits: the scan service calls [follow] for each one it hears. Readings: raw frames from the USB WiFi adapter
 * ([sample], on the driver's thread) and what the phone's own WiFi and Bluetooth heard ([reading]). Your position: every
 * fix ([fix]). [tick] runs once a second. Thread-safe; no Android here, so it is unit-tested as it is.
 *
 * Bluetooth is worn as well as built into cars: it is only followed while you drive ([WEARABLE_MIN_MS] or faster), and only
 * ever as these three words, never a place or a distance.
 */
object Direction {
    /** Settings › USB WiFi: direction of police hits. */
    @Volatile var enabled = true
    /** Settings › USB WiFi: the adapter's two antennas point ahead (path A) and back (path B). */
    @Volatile var frontRear = false

    /** How much of a second's silence from a hit the USB adapter isn't holding means anything: less, the longer its round of channels. */
    @Volatile var listening = 0.4

    enum class Where { AHEAD, BEHIND, WITH }
    /** The radio that hears it: each has its own idea of loud and weak, so each gets its own track. */
    enum class Heard { USB, PHONE_WIFI, BLUETOOTH, USB_BLUETOOTH, BOARD }

    /**
     * What to show: the likeliest of the three, and how likely that is, [sure] out of 100 (it was right that often on the
     * drives it was checked on). [side]: for one moving with you that you passed or that passed you before, whether it is ahead
     * of or behind you now; else null, one antenna can't tell. [heard]: it is being heard; if not, this comes from how you moved
     * since, and from the silence. [since]: when it became so.
     */
    class Read(val where: Where, val sure: Int, val side: Where?, val since: Long, val heard: Boolean, val odds: AheadBehind.Odds) {
        /** Not clear yet: worth showing with its number, not worth saying out loud. */
        val likely: Boolean get() = sure < SURE
        /** "Ahead", "Behind you", "Moving with you, behind". */
        val text: String get() = when (where) {
            Where.AHEAD -> "Ahead"
            Where.BEHIND -> "Behind you"
            Where.WITH -> "Moving with you" + when (side) { Where.AHEAD -> ", ahead"; Where.BEHIND -> ", behind"; else -> "" }
        }
        val arrow: String get() = when (where) { Where.AHEAD -> "▲"; Where.BEHIND -> "▼"; Where.WITH -> "◆" }
        private val short: String get() = if (side == null) text else "With you, " + (if (side == Where.AHEAD) "ahead" else "behind")
        /** "▲ Ahead 82%", "◆ With you, behind 91%": one line on a card or the device's page. */
        val line: String get() = "$arrow $short $sure%"
        /** The same in steps of five, for a car's screen: it may only change now and then. */
        val carLine: String get() = "$arrow $short ${((sure + 2) / 5 * 5).coerceIn(5, 95)}%"
        /** For a small box on a list row: "▲ AHEAD 82%", "◆ WITH YOU ▼ 91%". */
        val badge: String get() = arrow + " " + when (where) { Where.AHEAD -> "AHEAD"; Where.BEHIND -> "BEHIND"; Where.WITH -> "WITH YOU" } +
            when (side) { Where.AHEAD -> " ▲"; Where.BEHIND -> " ▼"; else -> "" } + " $sure%"
        /** On a dark card, and as a box under white text; paler while it isn't being heard. */
        val colorArgb: Int get() = if (!heard) 0xFF9AA5AD.toInt() else when (where) {
            Where.AHEAD -> 0xFFFFB74D.toInt(); Where.BEHIND -> 0xFFB0BEC5.toInt(); Where.WITH -> 0xFFFF7B72.toInt()
        }
        val boxArgb: Int get() = when (where) {
            Where.AHEAD -> if (heard) 0xFFA85B00.toInt() else 0xFF6E5638.toInt()
            Where.BEHIND -> if (heard) 0xFF546E7A.toInt() else 0xFF4A545A.toInt()
            Where.WITH -> if (heard) 0xFFB3261E.toInt() else 0xFF744441.toInt()
        }
        /** Where it goes on a radar with the way you drive at the top: degrees clockwise; null when it is with you on no clear side. */
        val lean: Int? get() = when (if (where == Where.WITH) side else where) { Where.AHEAD -> 0; Where.BEHIND -> 180; else -> null }
    }

    /** First shown from here on (percent), so it starts with more than a coin toss; from then on it stays, whatever the number. */
    private const val START = 55
    /** Said out loud from here on. */
    private const val SURE = 80
    /** Another of the three has to be this much likelier to take over, so two that are about as likely don't take turns. */
    private const val MARGIN = 0.16
    /** A second's odds count half, the ones before it the other half: one odd reading doesn't turn the word around. */
    private const val CALM = 0.5
    /** The side of one moving with you: only after a real pass, this much quieter than the loudest second. */
    private const val PASS_DB = 10.0
    /** As steady as this along this many stretches of this many metres is something that moves with you ([steady]). */
    private const val STEADY_BINS = 10
    private const val STEADY_M = 50.0
    private const val STEADY_DB = 12.0
    /** Near the limit of what is heard, the weak readings are lost and anything looks level. */
    private const val STEADY_LOUD = -82.0
    /** How much less often something that does not move with you is that steady. */
    private const val NOT_STEADY = 0.08
    private const val SIDE = 0.8
    /** Unheard this long, what is shown comes from your own movement and the silence alone ([Read.heard]). */
    const val FRESH_MS = 12_000L
    /** Unheard this long it is forgotten: long after its row left the list, so one that comes back is remembered. */
    const val FORGET_MS = 600_000L
    /** The position is asked for every second until this long after something was heard; later the usual fixes do. */
    private const val CLOSE_MS = 60_000L
    /** Bluetooth: slower than 15 mph its signal isn't used, only how you move; this long under it the track ends. */
    const val WEARABLE_MIN_MS = 6.7
    private const val SLOW_MS = 180_000L
    /** Your last fix can be this old; then nothing moves on until the next. */
    private const val FIX_MAX_MS = 3_000L
    /** A break in your track (a tunnel, GPS off) is bridged up to this long; a longer one starts every track over. */
    private const val GAP_MS = 300_000L
    /** Followed at once, at most. On the drives 15 were remembered at once over three minutes, 25 over ten. */
    private const val MAX_TRACKS = 24

    private class Track(val mac: String, val label: String, val heard: Heard, val strong: Boolean, val wearable: Boolean, val fixedKind: Boolean,
                        seed: Long, radio: AheadBehind.Radio) {
        val filter = AheadBehind(radio, seed)
        // Since the last tick: power sum, count, summed age, and front minus rear.
        var sum = 0.0; var count = 0; var age = 0.0; var diff = 0.0; var diffs = 0
        /** When it was last heard, and when the newest reading was taken (a scan's results come some seconds late). */
        var lastAt = 0L; var takenAt = 0L; var slowSince = 0L
        var where: Where? = null; var sure = 0.0; var side: Where? = null; var since = 0L; var odds: AheadBehind.Odds? = null
        /** The three chances, evened out ([CALM]): on its own ahead of you, behind you, with you; and how much of the last is in front. */
        var ahead = -1.0; var behind = 0.0; var with = 0.0; var front = 0.5
        var said: Where? = null
        var level: Double? = null; var readings = 0
        /** The loudest second so far, and metres driven then. */
        var peak = -200.0; var peakM = 0.0
        /** Mean level of each of the last [STEADY_BINS] stretches of [STEADY_M] metres you drove, newest last; the sum and count of the one going on. */
        val stretch = ArrayDeque<Double?>(); var stretchSum = 0.0; var stretchCount = 0; var stretchAt = 0
        /** It went by: loud and near, then clearly quieter with its side known. */
        var passed = false
    }

    private val tracks = LinkedHashMap<String, Track>()
    /** Addresses the adapter's driver should hand over, lower case as it writes them ([sample]). */
    @Volatile private var wanted: Set<String> = emptySet()

    // Your track: a flat map in metres round the first fix.
    private var lat0 = Double.NaN; private var lon0 = 0.0
    private var fixAt = 0L; private var fx = 0.0; private var fy = 0.0
    private var speed = 0.0; private var ux = 0.0; private var uy = 1.0; private var headed = false
    private var tickAt = 0L; private var tx = Double.NaN; private var ty = 0.0
    private var lastSaidAt = 0L

    /** Your fix taken at [at] (ms, the clock everything here uses). [speedMs] / [bearing]: null when the fix has none. */
    @Synchronized
    fun fix(at: Long, lat: Double, lon: Double, speedMs: Double?, bearing: Double?, accuracyM: Double?) {
        if (accuracyM != null && accuracyM > 60) return
        if (lat0.isNaN() || (tracks.isEmpty() && (kotlin.math.abs(lat - lat0) > 0.5 || kotlin.math.abs(lon - lon0) > 0.5))) { lat0 = lat; lon0 = lon; fixAt = 0L }
        val x = (lon - lon0) * 111_320.0 * cos(Math.toRadians(lat0)); val y = (lat - lat0) * 110_540.0
        if (fixAt - at > 60_000L) fixAt = 0L // the phone's clock was set back
        if (at <= fixAt) return
        val gap = (at - fixAt) / 1000.0
        val moved = hypot(x - fx, y - fy)
        speed = speedMs ?: if (fixAt > 0 && gap in 0.2..6.0) moved / gap else speed
        if (speed > 2) {
            if (bearing != null) { val b = Math.toRadians(bearing); ux = sin(b); uy = cos(b); headed = true }
            else if (fixAt > 0 && moved > 4) { ux = (x - fx) / moved; uy = (y - fy) / moved; headed = true }
        }
        fx = x; fy = y; fixAt = at
    }

    /** Your speed at the last fix (m/s), 0 without a fresh one. */
    @Synchronized
    fun speedMs(now: Long): Double = if (now - fixAt <= FIX_MAX_MS * 3) speed else 0.0

    /**
     * [mac] is a hit worth a direction ([wants]), heard now by [heard]: starts following it, or keeps it alive.
     * [strong]: police gear for sure (Axon, AirLink...) goes before a router anyone can own when there are too many.
     * [wearable]: gear people wear too (Bluetooth, a body camera's network). [fixedKind]: it can't move (a plate camera).
     */
    @Synchronized
    fun follow(mac: String, label: String, heard: Heard, strong: Boolean, wearable: Boolean, fixedKind: Boolean, channel: Int, rssi: Int, now: Long) {
        if (!enabled) return
        val key = key(mac, heard)
        if (tracks.containsKey(key)) return
        if (wearable && speedMs(now) < WEARABLE_MIN_MS) return
        if (tracks.size >= MAX_TRACKS) {
            // The one unheard longest makes room, unless all are being heard; for a strong hit a weaker one does anyway.
            val old = tracks.values.minByOrNull { it.lastAt }?.takeIf { now - it.lastAt >= FRESH_MS }
                ?: tracks.values.filter { strong && !it.strong }.minByOrNull { it.lastAt } ?: return
            tracks.remove(key(old.mac, old.heard))
        }
        val radio = when (heard) {
            Heard.USB -> if (channel in 1..14) AheadBehind.USB_24 else if (frontRear) AheadBehind.USB_5_BOTH else AheadBehind.USB_5
            Heard.PHONE_WIFI -> AheadBehind.PHONE_WIFI
            Heard.BLUETOOTH, Heard.USB_BLUETOOTH -> AheadBehind.BLUETOOTH
            // An ESP32 board: an antenna like a phone's, and its channels aren't known here, so silence says nothing either.
            Heard.BOARD -> if (channel > 0) AheadBehind.PHONE_WIFI else AheadBehind.BLUETOOTH
        }
        // The first one after a while: time starts with it, not with the last thing followed.
        if (tracks.isEmpty()) tickAt = 0L
        val t = Track(mac.uppercase(), label, heard, strong, wearable, fixedKind, mac.uppercase().hashCode().toLong() * 31 + heard.ordinal + 1, radio)
        tracks[key] = t
        add(t, rssi, now, now, null, null)
        renew()
    }

    /** [heard] already follows [mac]. */
    @Synchronized
    fun follows(mac: String, heard: Heard): Boolean = tracks.containsKey(key(mac, heard))

    /** One frame from [mac] (lower case) as the USB adapter's driver heard it, with each antenna's level when it has two. */
    fun sample(mac: String, rssi: Int, now: Long, pathA: Int?, pathB: Int?) {
        if (mac !in wanted) return
        synchronized(this) { tracks[key(mac, Heard.USB)]?.let { add(it, rssi, now, now, pathA, pathB) } }
    }

    /** A reading by the phone's own WiFi or Bluetooth (or a USB Bluetooth adapter), taken at [at]. */
    @Synchronized
    fun reading(mac: String, rssi: Int, heard: Heard, at: Long, now: Long) {
        val t = tracks[key(mac, heard)] ?: return
        // A scan's results come in together, some seconds late: old ones say where it was, not where it is.
        if (now - at > 4_000L || at <= t.takenAt) return
        add(t, rssi, at, now, null, null)
    }

    private fun add(t: Track, rssi: Int, at: Long, now: Long, a: Int?, b: Int?) {
        t.sum += 10.0.pow(rssi / 10.0); t.count++; t.age += (now - at) / 1000.0
        if (a != null && b != null) { t.diff += a - b; t.diffs++ }
        t.lastAt = now; t.takenAt = at
    }

    /** One tick at a time; the lock of everything else is only held for moments, so neither the screen nor the driver waits for the sums. */
    private val ticking = Any()

    /**
     * Moves every track on to [now]; call it about once a second. [holding]: the address the adapter holds the channel of
     * ([com.rfsentinel.app.usb.LockOn]), so silence from it counts, for the [share] of the time it is there; [locked]: it
     * holds some channel. Returns lines for the log.
     */
    fun tick(now: Long, holding: String? = null, locked: Boolean = holding != null, share: Double = 1.0): List<String> = synchronized(ticking) {
        val lines = ArrayList<String>()
        for ((t, steps) in seconds(now, holding, locked, share)) {
            var odds: AheadBehind.Odds? = null
            for (s in steps) odds = t.filter.step(s)
            val o = odds ?: continue
            synchronized(this) {
                if (tracks[key(t.mac, t.heard)] === t) {
                    val was = t.where
                    settle(t, o, steps.last(), now)
                    if (now - t.lastAt <= FRESH_MS || t.where != was) lines += line(t, o)
                }
            }
        }
        lines
    }

    /** What each track heard up to [now], second by second; empty while your position isn't known. */
    @Synchronized
    private fun seconds(now: Long, holding: String?, locked: Boolean, share: Double): List<Pair<Track, List<AheadBehind.Second>>> {
        if (now < tickAt) { forgetAll(); tickAt = 0L } // the phone's clock was set back
        val dt = (now - tickAt) / 1000.0
        if (tickAt != 0L && dt < 0.4) return emptyList()
        val fresh = headed && now - fixAt in 0..FIX_MAX_MS
        if (tracks.isNotEmpty() && tickAt != 0L && now - tickAt > GAP_MS) forgetAll()
        tracks.values.removeAll { now - it.lastAt > FORGET_MS }
        if (tracks.isEmpty()) { tickAt = if (fresh) now else tickAt; renew(); return emptyList() }
        if (!fresh) return emptyList() // [tickAt] stays: the break is bridged once the position is back
        // Where you are now: the last fix, moved on for the time since.
        val late = (now - fixAt) / 1000.0
        val x = fx + ux * speed * late; val y = fy + uy * speed * late
        val step = if (tickAt == 0L) 1.0 else dt
        // After a break: the way in between in steps of about two seconds, with nothing known to be heard on it.
        val parts = if (step > 2.5 && !tx.isNaN()) ceil(step / 2.0).toInt().coerceAtMost(60) else 1
        val between = ArrayList<AheadBehind.Second>()
        if (parts > 1) {
            val far = hypot(x - tx, y - ty); val v = far / step
            val wx = if (far > 10) (x - tx) / far else ux; val wy = if (far > 10) (y - ty) / far else uy
            for (k in 1 until parts) { val f = k.toDouble() / parts; between += AheadBehind.Second(step / parts, tx + (x - tx) * f, ty + (y - ty) * f, wx, wy, v, listening = 0.0) }
        }
        tickAt = now; tx = x; ty = y
        val slow = speed < WEARABLE_MIN_MS
        val work = ArrayList<Pair<Track, List<AheadBehind.Second>>>()
        val each = tracks.values.iterator()
        while (each.hasNext()) {
            val t = each.next()
            if (t.wearable) {
                if (!slow) t.slowSince = 0L
                else if (t.slowSince == 0L) t.slowSince = now
                else if (now - t.slowSince > SLOW_MS) { each.remove(); continue }
            }
            // Gear people wear: at walking pace its signal says nothing here. And readings from somewhere in a break have no place.
            val deaf = t.wearable && slow
            val n = if (deaf || step > 5) 0 else t.count
            val listening = when {
                deaf -> 0.0
                t.heard != Heard.USB -> 1.0
                holding != null && holding.equals(t.mac, ignoreCase = true) -> share
                else -> if (locked) 0.1 else listening
            }
            work += t to between + AheadBehind.Second(step / parts, x, y, ux, uy, speed, if (n > 0) 10 * log10(t.sum / n) else null, n.coerceAtLeast(1),
                if (n > 0) (t.age / n + max(step - 1, 0.0) / 2).coerceIn(0.0, 4.0) else 0.0, listening,
                if (frontRear && t.heard == Heard.USB && n > 0 && t.diffs > 0) t.diff / t.diffs else null)
            t.readings = n; t.sum = 0.0; t.count = 0; t.age = 0.0; t.diff = 0.0; t.diffs = 0
        }
        renew()
        return work
    }

    /** What [t] shows from now on, given [o] after [s]: always the likeliest of the three, as soon as there is one. */
    private fun settle(t: Track, o: AheadBehind.Odds, s: AheadBehind.Second, now: Long) {
        t.odds = o; t.level = s.level
        // Only a clearly louder second moves the mark: one that stays with you beats its best by a hair now and then.
        if (s.level != null && s.level > t.peak + 2) { t.peak = s.level; t.peakM = t.filter.driven }
        if (s.level != null && t.peak - s.level >= PASS_DB && max(o.ahead, o.behind) >= 0.9) t.passed = true
        steadier(t)
        // The Bluetooth and phone radios hear too little to be too quick with it.
        var with = if (t.fixedKind) 0.0 else if (t.heard == Heard.USB) withYou(o, t.filter.driven, t.filter.driven - t.peakM) else o.with
        if (t.heard == Heard.USB && steady(t)) with /= with + (1 - with) * NOT_STEADY
        val rest = (1 - with) / (1 - o.with).coerceAtLeast(1e-6)
        val front = o.withAhead / o.with.coerceAtLeast(1e-9)
        val old = if (t.ahead < 0) 0.0 else CALM.pow(s.dt)
        t.ahead = old * t.ahead + (1 - old) * o.aheadAlone * rest; t.behind = old * t.behind + (1 - old) * o.behindAlone * rest
        t.with = old * t.with + (1 - old) * with; t.front = old * t.front + (1 - old) * front
        fun chance(w: Where) = when (w) { Where.AHEAD -> t.ahead; Where.BEHIND -> t.behind; Where.WITH -> t.with }
        val was = t.where
        var w = Where.entries.maxBy { chance(it) }
        if (was != null && w != was && chance(w) < chance(was) + MARGIN) w = was
        // "Ahead" is right for one that leads you, too. What moves with you counts half for each side: which one it is, is a guess.
        val sure = 100 * when (w) { Where.AHEAD -> t.ahead + t.with / 2; Where.BEHIND -> t.behind + t.with / 2; Where.WITH -> t.with }
        if (was == null && sure < START) return
        t.sure = sure
        if (w != was) { t.where = w; t.since = now }
        t.side = if (w != Where.WITH || !t.passed) null else if (t.front >= SIDE) Where.AHEAD else if (1 - t.front >= SIDE) Where.BEHIND else null
    }

    /** Keeps the mean level of the stretches you drove, for [steady]. */
    private fun steadier(t: Track) {
        val at = (t.filter.driven / STEADY_M).toInt()
        while (t.stretchAt < at) {
            t.stretch.addLast(if (t.stretchCount > 0) t.stretchSum / t.stretchCount else null); if (t.stretch.size > STEADY_BINS) t.stretch.removeFirst()
            t.stretchSum = 0.0; t.stretchCount = 0; t.stretchAt++
        }
        t.level?.let { t.stretchSum += it; t.stretchCount++ }
    }

    /**
     * Much as loud all along the last half a kilometre you drove: nothing parked or oncoming can be. It would have been far
     * louder somewhere on that way, or far weaker at an end of it.
     */
    private fun steady(t: Track): Boolean {
        val l = t.stretch.filterNotNull()
        return t.stretch.size == STEADY_BINS && l.size >= STEADY_BINS - 2 && l.max() - l.min() <= STEADY_DB && l.average() >= STEADY_LOUD
    }

    /**
     * How likely it really moves with you, given the tracker's odds, [driven] metres since it was first heard and [sincePeak]
     * since it was loudest. The tracker alone is too quick with it: something you close on slowly, or pass at a distance, also
     * stays much the same for a while. Fitted to real passes, real ride-alongs and simulated encounters; on drives left out of
     * the fit, 55 / 65 / 75 / 86 / 95 % turned out right 54 / 64 / 72 / 84 / 93 % of the time.
     */
    internal fun withYou(o: AheadBehind.Odds, driven: Double, sincePeak: Double): Double {
        val p = o.with.coerceIn(1e-4, 1 - 1e-4)
        return 1 / (1 + exp(1.44 - 0.785 * ln(p / (1 - p)) - 0.626 * ln(1 + driven / 300) + 0.214 * ln(1 + sincePeak / 100)))
    }

    private fun shown(t: Track, now: Long): Read? {
        val w = t.where ?: return null; val o = t.odds ?: return null
        val heard = now - t.lastAt <= FRESH_MS && !(t.wearable && speedMs(now) < WEARABLE_MIN_MS)
        return Read(w, Math.round(t.sure).toInt().coerceIn(1, 99), t.side, t.since, heard, o)
    }

    /**
     * What to show for [mac] (any case): once there is a direction it stays, and changes with everything that is heard and
     * with every metre you drive, until the hit itself is long gone. Null before that, and when it isn't followed.
     */
    @Synchronized
    fun read(mac: String, now: Long = System.currentTimeMillis()): Read? {
        if (!enabled) return null
        // The adapter's word first: it hears a hit many times a second, the phone's WiFi every half minute.
        val all = Heard.entries.mapNotNull { h -> tracks[key(mac, h)]?.let { shown(it, now) } }
        return all.firstOrNull { it.heard } ?: all.maxByOrNull { it.sure }
    }

    /** The tracker's own odds, before they are turned into a word and a number (for replays and tests). */
    @Synchronized
    internal fun odds(mac: String, heard: Heard): AheadBehind.Odds? = tracks[key(mac, heard)]?.odds

    /** [mac] is being heard while you drive, but there is no direction yet: worth a "working it out". */
    @Synchronized
    fun workingOn(mac: String, now: Long = System.currentTimeMillis()): Boolean =
        enabled && headed && now - fixAt <= FIX_MAX_MS && speed >= 3 && read(mac, now) == null &&
            Heard.entries.any { h -> tracks[key(mac, h)]?.let { now - it.lastAt <= FRESH_MS } == true }

    /** Something followed was heard lately: the position is needed every second. */
    @Synchronized
    fun active(now: Long = System.currentTimeMillis()): Boolean = enabled && tracks.values.any { now - it.lastAt <= CLOSE_MS }

    /** A state to say out loud. */
    class Callout(val mac: String, val label: String, val read: Read)

    /**
     * The next state worth saying: a hit that turned out ahead, that you passed, or that moves with you, and again when that
     * changes. Only while it is heard and when sure, at most one every [gapMs]; [same] tells whether two addresses are one
     * device (a router's two radios).
     */
    @Synchronized
    fun callout(now: Long, gapMs: Long = 3_000L, same: (String, String) -> Boolean = { a, b -> a == b }): Callout? {
        if (!enabled || now - lastSaidAt < gapMs) return null
        for (t in tracks.values) {
            val r = shown(t, now) ?: continue
            if (!r.heard || r.likely || t.said == r.where) continue
            val twin = tracks.values.any { it !== t && it.said == r.where && now - it.lastAt <= FRESH_MS && same(it.mac, t.mac) }
            t.said = r.where
            if (twin) continue
            lastSaidAt = now
            return Callout(t.mac, t.label, r)
        }
        return null
    }

    /** The scan stopped or the setting went off: nothing is followed, your track is forgotten. */
    @Synchronized
    fun reset() { forgetAll(); tickAt = 0L; tx = Double.NaN; lastSaidAt = 0L; lat0 = Double.NaN; fixAt = 0L; headed = false; speed = 0.0 }

    private fun forgetAll() { tracks.clear(); renew() }

    private fun renew() {
        val now = HashSet<String>()
        for (t in tracks.values) if (t.heard == Heard.USB) now += t.mac.lowercase()
        if (now != wanted) wanted = now
    }

    private fun key(mac: String, heard: Heard) = "${heard.ordinal}${mac.uppercase()}"

    /** One line a second per track for the adapter's log (no address): the odds, what is shown, the reading, your speed. */
    private fun line(t: Track, o: AheadBehind.Odds): String {
        val radio = when (t.heard) { Heard.USB -> "USB"; Heard.PHONE_WIFI -> "phone WiFi"; Heard.BLUETOOTH -> "Bluetooth"; Heard.USB_BLUETOOTH -> "USB Bluetooth"; Heard.BOARD -> "ESP32 board" }
        val state = t.where?.let { w -> w.name.lowercase() + (t.side?.let { "/" + it.name.lowercase() } ?: "") + " " + Math.round(t.sure) } ?: "-"
        return "direction: ${t.label.take(28)} ($radio): $state | ahead %.2f behind %.2f with %.2f | ".format(java.util.Locale.US, o.ahead, o.behind, o.with) +
            (t.level?.let { "%.0f dBm x%d".format(java.util.Locale.US, it, t.readings) } ?: "not heard") +
            " | %.0f m/s, %.0f m since first heard".format(java.util.Locale.US, speed, t.filter.driven)
    }

    /**
     * Police-type hits get a direction: in-car and worn gear, vehicle routers, plate cameras. Not your watchlist, not
     * trackers, and not a bus's, a shop's or a pocket router ([VehicleRouter.ORDINARY_SCORE]).
     */
    fun wants(hits: List<Hit>): Hit? = hits.firstOrNull {
        !it.listOnly && (it.category == Category.BODY_CAM || it.category == Category.ALPR) ||
            it.category == Category.PUBLIC_SAFETY && it.confidence > VehicleRouter.ORDINARY_SCORE
    }

    /** More likely police than not: followed and locked on before a router any fleet can own. */
    fun strong(hit: Hit): Boolean = hit.category == Category.BODY_CAM || hit.confidence >= 40
}
