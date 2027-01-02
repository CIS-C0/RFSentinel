package com.rfsentinel.app.usb

import kotlin.math.log10
import kotlin.math.pow

/**
 * Lock-on (Settings › USB WiFi: lock on to police hits): once the USB WiFi adapter hears a police-type access point
 * (Axon, Sierra AirLink, a possible police vehicle...), the driver holds that access point's channel and takes every
 * beacon it sends, about ten a second, instead of one reading every couple of seconds while hopping. A quick look
 * round the other channels every [HOLD_MS] keeps new hits coming. The readings give the signal's slope: getting
 * closer, steady, moving away, or past it ([Read]).
 *
 * Fed by the scan service ([offer]), read by the driver ([heldChannel], [sample]) and by the live read card
 * ([read]). Thread-safe.
 */
object LockOn {
    /** Settings › USB WiFi: lock on to police hits. */
    @Volatile var enabled = true

    /** The followed access point: [mac] lower case as the driver writes it, its [channel], what it is ([label]). */
    class Target(val mac: String, val channel: Int, val label: String, val priority: Int, val since: Long)

    /**
     * What the readings say. [level]: dBm over the last second (power mean); [perSecond]: readings a second;
     * [slope]: dB per second over the last [SLOPE_MS] (null until there are enough); [direction] 1 closer,
     * -1 moving away, 0 steady (with hysteresis); [peak]: the strongest second of this lock; [passed]: it peaked
     * and is now well below that while not getting closer.
     */
    data class Read(val mac: String, val channel: Int, val label: String, val level: Int?, val perSecond: Double,
                    val slope: Double?, val direction: Int, val peak: Int?, val passed: Boolean, val heldMs: Long)

    // Timings.
    /** Hold the channel this long between looks round. */
    const val HOLD_MS = 1_200L
    /** Channels visited on each look round (one dwell each). */
    const val LOOK_SLOTS = 2
    /** Unheard this long: it's gone, back to hopping (and not locked again for [LOST_REST_MS], while the list still has it). */
    const val LOST_MS = 8_000L
    const val LOST_REST_MS = 10_000L
    /** One lock lasts at most this long (a car parked next to one), then [REST_MS] of plain hopping before it may lock again. */
    const val MAX_LOCK_MS = 180_000L
    const val REST_MS = 60_000L
    /** Dismissed on the card: not locked again for this long. */
    const val DISMISS_MS = 5 * 60_000L
    /** Readings kept. */
    private const val KEEP_MS = 30_000L
    /** The slope's window: 6 s of ~9 readings a second puts its spread at about ±0.4 dB/s in deep fading. */
    const val SLOPE_MS = 6_000L
    const val BIN_MS = 500L
    /** Slope that counts as getting closer / moving away, and the one it must fall back past to stop counting. */
    const val ON_DB_S = 0.7
    const val OFF_DB_S = 0.3
    /** dB under the peak that counts as past it. */
    const val PASSED_DB = 6
    /** Past it this long: the channel is let go, so the next one ahead is heard as soon as ever; then a rest. */
    const val PASSED_MS = 10_000L
    const val PASSED_REST_MS = 30_000L
    /** An adapter that hasn't asked for this long (unplugged, hung) no longer holds the channel. */
    private const val HOLDER_MS = 3_000L

    @Volatile var target: Target? = null; private set
    @Volatile private var lastHeard = 0L
    private val cooling = HashMap<String, Long>()
    private const val CAP = 1024
    private val times = LongArray(CAP)
    private val levels = IntArray(CAP)
    private var head = 0; private var count = 0
    /** Readings this lock (the ring keeps the last [CAP]). */
    private var total = 0
    private var direction = 0
    private var peak: Int? = null
    /** Status for the adapter's log, read by [logLine]. */
    private var loggedAt = 0L
    /** When it was first past it, 0 when it isn't ([tick]). */
    private var passedAt = 0L
    /** The adapter that holds the channel ([holdFor]), and when it last asked. */
    private var holder: Any? = null
    private var holderAt = 0L
    /** How much of the time the holder is on the channel; the rest it looks round. */
    @Volatile var share = 1.0

    /** The driver's quick check, per frame: the followed address, lower case, or null. */
    @Volatile var mac: String? = null; private set

    /**
     * A police-type access point [mac] (any case) was heard on [channel] by the USB adapter at [rssi]. Locks on unless
     * off, resting, dismissed, or already following one at least as important ([priority]) that is still heard.
     * True when it is (now or still) the followed one.
     */
    @Synchronized
    fun offer(mac: String, channel: Int, label: String, priority: Int, now: Long = System.currentTimeMillis()): Boolean {
        if (!enabled || channel <= 0) return false
        val m = mac.lowercase()
        val cur = target
        if (cur != null && cur.mac == m) return true
        cooling.entries.removeIf { now > it.value }
        if (cooling.containsKey(m) || cooling.containsKey(ANY)) return false
        if (cur != null && now - lastHeard < LOST_MS && cur.priority >= priority) return false
        if (cur != null) release(if (now - lastHeard < LOST_MS) "a stronger lead" else "not heard", 0L, now)
        start(Target(m, channel, label, priority, now), now)
        return true
    }

    private fun start(t: Target, now: Long) {
        target = t; mac = t.mac; lastHeard = now
        head = 0; count = 0; total = 0; direction = 0; peak = null; loggedAt = 0L; passedAt = 0L; holder = null
        log("lock-on: ${t.label.take(40)} on ch ${t.channel} - holding the channel")
    }

    /** Ends the lock. [coolMs]: this address isn't locked again for that long (0: may lock again at once). */
    @Synchronized
    fun release(reason: String, coolMs: Long = 0L, now: Long = System.currentTimeMillis()) {
        val t = target ?: return
        if (coolMs > 0) cooling[t.mac] = now + coolMs
        log("lock-on released ($reason) after ${(now - t.since) / 1000} s, " +
            "$total readings, peak ${peak ?: "-"} dBm")
        target = null; mac = null
    }

    /** The scan stopped or the adapter went: no lock, nothing cooling. */
    @Synchronized
    fun reset() { target = null; mac = null; cooling.clear(); count = 0 }

    /**
     * The channel the driver should hold now (0: hop as usual). Ends a lock that went unheard for [LOST_MS] or
     * lasted [MAX_LOCK_MS] (then rests [REST_MS] before any new lock). Called by the driver on its RX thread.
     */
    @Synchronized
    fun heldChannel(now: Long = System.currentTimeMillis()): Int {
        val t = target ?: return 0
        when {
            now - lastHeard > LOST_MS -> { release("not heard for ${LOST_MS / 1000} s", LOST_REST_MS, now); return 0 }
            now - t.since > MAX_LOCK_MS -> {
                release("held ${MAX_LOCK_MS / 1000} s, resting ${REST_MS / 1000} s", REST_MS, now)
                cooling[ANY] = now + REST_MS
                return 0
            }
        }
        return t.channel
    }

    /**
     * The channel adapter [me] should hold now, 0 to hop as usual: one adapter holds it, the others go on scanning. The
     * one with the channel in its plan ([planned]: it heard it) goes first, then any that can tune it ([can]).
     */
    @Synchronized
    fun holdFor(me: Any, planned: (Int) -> Boolean, can: (Int) -> Boolean, now: Long = System.currentTimeMillis()): Int {
        val ch = heldChannel(now)
        if (ch == 0) { holder = null; return 0 }
        if (holder != null && holder !== me && now - holderAt <= HOLDER_MS) return 0
        if (holder !== me && !planned(ch) && (now - target!!.since < 1_000L || !can(ch))) return 0
        holder = me; holderAt = now
        return ch
    }

    /**
     * Once a second, whatever the adapters do: ends a lock that is over ([heldChannel]) or that was driven past
     * [PASSED_MS] ago. Returns a line for the adapter's log while locked.
     */
    fun tick(now: Long = System.currentTimeMillis()): String? {
        if (heldChannel(now) == 0) return null
        val r = read(now) ?: return null
        synchronized(this) {
            if (!r.passed) passedAt = 0L
            else if (passedAt == 0L) passedAt = now
            else if (now - passedAt >= PASSED_MS && target?.mac == r.mac) { release("past it", PASSED_REST_MS, now); return null }
        }
        return logLine(now)
    }

    /** One frame from the followed device at [rssi] dBm (driver RX thread). */
    @Synchronized
    fun sample(rssi: Int, now: Long = System.currentTimeMillis()) {
        if (target == null) return
        times[head] = now; levels[head] = rssi
        head = (head + 1) % CAP; if (count < CAP) count++; total++
        lastHeard = now
    }

    /** The live read for the card and the log, null when not locked. */
    @Synchronized
    fun read(now: Long = System.currentTimeMillis()): Read? {
        val t = target ?: return null
        val n = count
        val ts = LongArray(n); val ls = IntArray(n)
        for (i in 0 until n) { val j = (head - n + i + CAP) % CAP; ts[i] = times[j]; ls[i] = levels[j] }
        val r = analyse(ts, ls, now, direction, spanMs = (now - t.since).coerceIn(1_000L, SLOPE_MS))
        direction = r.direction
        if (r.level != null && (peak == null || r.level > peak!!)) peak = r.level
        return Read(t.mac, t.channel, t.label, r.level, r.perSecond, r.slope, r.direction, peak,
            r.level != null && peak != null && peak!! - r.level >= PASSED_DB && r.direction <= 0, now - t.since)
    }

    /** A line for the adapter's log about once a second while locked (null otherwise): readings, level, slope. */
    fun logLine(now: Long): String? {
        if (target == null || now - loggedAt < 1_000L) return null
        loggedAt = now
        val r = read(now) ?: return null
        val dir = when { r.passed -> "past it"; r.direction > 0 -> "closer"; r.direction < 0 -> "farther"; else -> "steady" }
        return "lock-on ch ${r.channel}: ${"%.1f".format(r.perSecond)}/s, ${r.level ?: "-"} dBm, " +
            (r.slope?.let { "%+.1f dB/s".format(it) } ?: "slope -") + ", $dir"
    }

    /** What [analyse] found. */
    data class Analysis(val level: Int?, val perSecond: Double, val slope: Double?, val direction: Int)

    /**
     * Readings [ts] / [ls] (oldest first) as at [now]: the last second's power-mean level, readings a second over the
     * last [SLOPE_MS] (or the [spanMs] the lock has lasted), and the least-squares slope through [BIN_MS] power-mean bins of that window (at least 4 bins
     * with readings, spanning 2 s or more). [was]: the last direction, for the hysteresis.
     */
    fun analyse(ts: LongArray, ls: IntArray, now: Long, was: Int = 0, spanMs: Long = SLOPE_MS): Analysis {
        fun mw(dbm: Int) = 10.0.pow(dbm / 10.0)
        var sum1 = 0.0; var n1 = 0; var nWin = 0
        val bins = (SLOPE_MS / BIN_MS).toInt()
        val binSum = DoubleArray(bins); val binN = IntArray(bins)
        for (i in ts.indices) {
            val age = now - ts[i]
            if (age < 0 || age >= SLOPE_MS) continue
            nWin++
            if (age < 1_000L) { sum1 += mw(ls[i]); n1++ }
            val b = bins - 1 - (age / BIN_MS).toInt()
            binSum[b] += mw(ls[i]); binN[b]++
        }
        val level = if (n1 > 0) Math.round(10 * log10(sum1 / n1)).toInt() else null
        val xs = ArrayList<Double>(); val ys = ArrayList<Double>()
        for (b in 0 until bins) if (binN[b] > 0) { xs += (b + 0.5) * BIN_MS / 1000.0; ys += 10 * log10(binSum[b] / binN[b]) }
        val slope = if (xs.size >= 4 && xs.last() - xs.first() >= 2.0) {
            val mx = xs.average(); val my = ys.average()
            var sxy = 0.0; var sxx = 0.0
            for (i in xs.indices) { sxy += (xs[i] - mx) * (ys[i] - my); sxx += (xs[i] - mx) * (xs[i] - mx) }
            if (sxx > 0) sxy / sxx else null
        } else null
        val dir = when {
            slope == null -> 0
            slope >= ON_DB_S -> 1
            slope <= -ON_DB_S -> -1
            was == 1 && slope > OFF_DB_S -> 1
            was == -1 && slope < -OFF_DB_S -> -1
            else -> 0
        }
        return Analysis(level, nWin * 1000.0 / spanMs.coerceIn(1L, SLOPE_MS), slope, dir)
    }

    private const val ANY = "*"

    private fun log(line: String) { runCatching { UsbWifi.log("${UsbWifi.label}: $line") } }
}
