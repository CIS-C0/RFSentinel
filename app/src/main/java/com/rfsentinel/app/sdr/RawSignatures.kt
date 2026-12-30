package com.rfsentinel.app.sdr

/**
 * Non-Wi-Fi, non-Bluetooth signal shapes in raw 2.2-2.5 GHz and 4.9 GHz spectrum (HackRF 2.4 GHz view, ESP32 raw radio).
 * Each sweep brings two spectra per frequency: [peak] (max over the short captures: anything that keyed up) and [steady]
 * (min over them: only what stayed on through every capture). The difference sorts the shapes:
 *  - steady, wide and flat (2.2-11 MHz): a COFDM video sender (drone, aircraft, van, robot): it never stops.
 *  - wide and flat in bursts at one frequency: a tactical mesh radio (time-slotted OFDM, no Wi-Fi beacon).
 *  - steady, narrow, same frequency sweep after sweep: a continuous narrow transmitter (body-worn audio, wireless mic).
 *  - steady, narrow, a new frequency each time: a slow hopper (traffic-light preemption radio, in-car wireless mic).
 *    A source that times its signals (USB WiFi adapter) gives how long each held its channel instead: Bluetooth, drone ID,
 *    cordless phones and RC links all leave within [HELD_MS], a hopper that stays 333 ms doesn't. The HackRF ([RawLook])
 *    lists those as an unknown hopping radio.
 *  Only a signal seen whole counts for these shapes: with quiet spectrum on both sides, not the piece of a Wi-Fi channel
 *  left by a segment's edge or by fading.
 *  - anything at 4940-4990 MHz: licensed to public safety, consumer gear doesn't use it.
 * Receive-only, energy shape only, nothing decoded. Narrow signals already on in the first sweeps are the receiver's own
 * spurs (or something that was there before the scan started) and are left out.
 */
object RawSignatures {
    /** [alerts]: false for what is only listed, whatever the alert level. */
    enum class Kind(val label: String, val confidence: Int, val alerts: Boolean = true) {
        PS49("4.9 GHz public-safety transmitter", 80),
        COFDM("Video transmitter (COFDM)", 70),
        MESH("Tactical mesh radio", 60),
        CARRIER("Continuous narrow transmitter", 55),
        /** Mostly buses where they carry the same radio as fire trucks: listed, never alerted (user, 2026-12-21). */
        HOPPER("Possible bus or fire truck priority radio", 50, alerts = false),
        /** It hops, too slowly for Bluetooth and too fast for [HOPPER]: no telling what it is. */
        UNKNOWN("Unknown hopping radio", 30, alerts = false)
    }

    /** [source]: what heard it, for the list and the alert ("HackRF", "ESP32 raw radio", "USB WiFi adapter (MT7921AU)"). */
    data class Found(val kind: Kind, val centerHz: Long, val widthHz: Long, val snrDb: Int, val source: String = "")

    /** Set by the scan service; called on the radio's thread. */
    @Volatile var onFound: ((Found) -> Unit)? = null

    /** [openLeft], [openRight]: it runs into the segment's edge there, or into something weaker: its real width is unknown. */
    internal class Run(val startHz: Long, val endHz: Long, val db: List<Float>, val noise: Float, val openLeft: Boolean = false, val openRight: Boolean = false) {
        val whole get() = !openLeft && !openRight
        val width get() = endHz - startHz
        val center get() = (startHz + endHz) / 2
        val peak get() = db.max()
        val snr get() = (peak - noise).toInt()
        /** Highest in the middle, falling away to both ends: Zigbee, FM video. OFDM has steep sides. */
        val hump: Boolean get() {
            val q = db.size / 4
            if (q == 0) return false
            return db.subList(q, db.size - q).average() - (db.subList(0, q) + db.subList(db.size - q, db.size)).average() >= HUMP_DB
        }
        /** Share of the run within 6 dB of its peak: OFDM is a flat block, a DSSS or FM hump is not. */
        val flat get() = db.count { it >= peak - 6 }.toFloat() / db.size
    }

    private const val ABOVE_DB = 10f
    private const val HUMP_DB = 3.5
    private const val WINDOW = 12
    private const val BASELINE_ROWS = 3
    private const val HOP_WINDOW_MS = 30_000L
    /** The hops span at least this: one device's drifting carrier wanders over less. */
    private const val HOP_SPAN_MHZ = 12
    /** Timed sources: held this long on a channel, on this many channels this far apart (a microwave oven drifts over ~20 MHz). */
    internal const val HELD_MS = 90
    private const val HELD_CHANNELS = 4
    /** Without a pause for this long: longer than any Wi-Fi (5.5 ms) or Bluetooth (3.1 ms) packet. */
    private const val SOLID_MS = 8
    private const val HELD_SPAN_MHZ = 25
    private const val HELD_WINDOW_MS = 90_000L
    /**
     * This many short stays for each held one: a quick hopper (cordless phone) that came back to a channel by chance, not a slow one.
     * Simulated, a priority radio stays under 6 (its stays cut by a look's edge, and the short looks), a phone on 20 to 75 channels over 45.
     */
    private const val BRIEF_PER_HELD = 15
    /** After a new held signal, a shared radio looks more often for this long, once per gap at most: it's a matter of seconds when driving by. */
    private const val FOLLOW_MS = 30_000L
    private const val FOLLOW_GAP_MS = 120_000L
    /** A 4.9 GHz signal narrower than this has to come back: one bin over the noise once is no transmitter. */
    private const val PS49_WIDE_HZ = 700_000L
    private val PS49_BAND = 4_940_000_000L..4_990_000_000L
    private val MESH_ONLY = 2_200_000_000L..2_390_000_000L // government / aeronautical: no consumer Wi-Fi

    /** Strong stretches of a row's spectrum, joined across the segments' edges. */
    internal fun runs(segments: List<SdrWaterfall.Segment>): List<Run> {
        val out = ArrayList<Run>()
        for (s in segments) {
            val ok = s.db.filter { it > SdrWaterfall.NO_DATA }
            if (ok.size < 8) continue
            // 20th percentile, not the median: a wide video block can fill half a segment.
            val noise = ok.sorted()[ok.size / 5]
            val binHz = (s.endHz - s.startHz).toDouble() / (s.db.size - 1).coerceAtLeast(1)
            var i = 0
            while (i < s.db.size) {
                if (s.db[i] < noise + ABOVE_DB) { i++; continue }
                val from = i
                while (i < s.db.size && s.db[i] >= noise + ABOVE_DB) i++
                // Quiet 0.3 to 0.8 MHz beyond each end, or the run is a piece of something wider.
                val gap = (300_000 / binHz).toInt(); val span = (500_000 / binHz).toInt().coerceAtLeast(1)
                fun open(a: Int, b: Int): Boolean {
                    val side = (a.coerceAtLeast(0)..b.coerceAtMost(s.db.size - 1)).map { s.db[it] }.filter { it > SdrWaterfall.NO_DATA }
                    return side.isNotEmpty() && side.average() > noise + ABOVE_DB / 2
                }
                val r = Run(s.startHz + (from * binHz).toLong(), s.startHz + ((i - 1) * binHz).toLong(), s.db.slice(from until i), noise,
                    from <= 2 || open(from - gap - span, from - gap - 1), i >= s.db.size - 2 || open(i + gap, i + gap + span - 1))
                val last = out.lastOrNull()
                // Same signal over two segments' shared edge (or a pilot notch / DC dip of a couple of bins).
                if (last != null && r.startHz - last.endHz <= 3 * binHz) out[out.size - 1] = Run(last.startHz, r.endHz, last.db + r.db, minOf(last.noise, r.noise), last.openLeft, r.openRight)
                else out += r
            }
        }
        return out
    }

    /**
     * One source's sweep history (an ESP32, a HackRF, a USB WiFi adapter): each keeps its own, so two sources running at once
     * neither wipe nor mix each other's rows. [longLooks]: each row comes from [RawLook]s, whose steady spectrum has no gaps in
     * it, so a steady signal counts by itself, whatever else the peaks caught around it.
     */
    class Watch(private val source: String = "", private val longLooks: Boolean = false) {
        private var rows = 0
        private val baseline = HashMap<Long, Int>() // sweeps of the first ones it was in
        private val carrierSeen = HashMap<Long, ArrayDeque<Int>>()
        private val meshSeen = HashMap<Long, ArrayDeque<Int>>()
        private val cofdmSeen = HashMap<Long, ArrayDeque<Int>>()
        private val ps49Seen = HashMap<Long, ArrayDeque<Int>>()
        private val burstBaseline = HashMap<Long, Int>() // MHz with a long narrow burst in the first sweeps
        private val hops = ArrayDeque<Pair<Long, Long>>() // (time, MHz) of steady narrow signals that moved

        private val moves = ArrayDeque<Pair<Long, Long>>() // (time, MHz) of every timed burst, however short
        private val quick = ArrayDeque<Pair<Long, Long>>() // (time, MHz) of those of [SOLID_MS] or more that left within [HELD_MS]
        private val brief = ArrayDeque<Long>() // times of the same as [quick], kept when an unknown hopper is named
        private var hopperAt = -HELD_WINDOW_MS
        private var followFrom = -FOLLOW_GAP_MS

        /** A signal that may be a slow hopper turned up a moment ago: worth looking more often. */
        fun follow(now: Long): Boolean = synchronized(this) { now - followFrom in 0 until FOLLOW_MS }

        /** Narrow signals moved like a hopper but didn't stay [HELD_MS]: no match, worth a recording. True once per move. */
        @Volatile var moved = false; private set

        /** Not there from the start ([bursts] of [feed]). */
        fun fresh(hz: Long): Boolean = synchronized(this) { rows >= BASELINE_ROWS && !own(burstBaseline, hz / 1_000_000) }

        fun reset() = synchronized(this) { rows = 0; moves.clear(); quick.clear(); brief.clear(); hopperAt = -HELD_WINDOW_MS; moved = false; followFrom = -FOLLOW_GAP_MS; baseline.clear(); burstBaseline.clear(); carrierSeen.clear(); ps49Seen.clear(); meshSeen.clear(); cofdmSeen.clear(); hops.clear() }

        private fun seen(map: HashMap<Long, ArrayDeque<Int>>, key: Long, near: Int = 1): Int {
            val q = map.getOrPut(key) { ArrayDeque() }
            if (q.lastOrNull() != rows) q.addLast(rows)
            while (q.isNotEmpty() && q.first() <= rows - WINDOW) q.removeFirst()
            // A wide signal can straddle two keys.
            return (key - near..key + near).flatMapTo(HashSet()) { map[it].orEmpty() }.count { it > rows - WINDOW }
        }

        private fun lately(map: HashMap<Long, ArrayDeque<Int>>, key: Long) = (key - 1..key + 1).any { k -> map[k].orEmpty().any { it > rows - WINDOW } }

        /** The channels of [hops], 2 MHz apart or more: a carrier that drifts a little isn't on a new one. */
        private fun channels(hops: Collection<Pair<Long, Long>>): List<Long> {
            val out = ArrayList<Long>()
            hops.map { it.second }.sorted().forEach { if (out.isEmpty() || it - out.last() >= 2) out += it }
            return out
        }
        private fun spread(channels: List<Long>, count: Int, span: Int) = channels.size >= count && channels.last() - channels.first() >= span

        /** Counts [keys] (and their neighbours) once each into [map] while the first sweeps last. */
        private fun learn(map: HashMap<Long, Int>, keys: List<Long>) =
            keys.flatMapTo(HashSet()) { listOf(it - 1, it, it + 1) }.forEach { map.merge(it, 1, Int::plus) }
        /** There from the start: in two of the first sweeps, so a hopper passing through once isn't taken for a spur. */
        private fun own(map: HashMap<Long, Int>, key: Long) = (map[key] ?: 0) >= 2

        private fun prune(map: HashMap<Long, ArrayDeque<Int>>) {
            map.values.forEach { q -> while (q.isNotEmpty() && q.first() <= rows - WINDOW) q.removeFirst() }
            map.values.removeAll { it.isEmpty() }
        }

        /**
         * One sweep: [peak] and [steady] cover the same frequencies ([steady] null when only one capture was taken).
         * [bursts]: (Hz, ms) each narrow signal held its channel, from a source that times them (then only they make a hopper);
         * null from one that doesn't. [blocks]: centre (Hz) of what was 2 to 11 MHz wide at one instant, from the same sources:
         * Bluetooth's channels add up to a flat block in a peak hold, a mesh radio's block is one.
         */
        fun feed(peak: List<SdrWaterfall.Segment>, steady: List<SdrWaterfall.Segment>?, now: Long,
                 bursts: List<Pair<Long, Int>>? = null, blocks: List<Long>? = null): List<Found> = synchronized(this) {
            rows++; moved = false
            val found = ArrayList<Found>()
            val wide = { r: Run -> r.whole && r.width in 2_200_000L..11_000_000L && r.flat >= 0.7f && !(longLooks && r.hump) }
            val steadyRuns = steady?.let(::runs).orEmpty()
            if (longLooks) for (r in steadyRuns) {
                if (r.center !in PS49_BAND && wide(r) && seen(cofdmSeen, r.center / 1_000_000) >= WINDOW / 2) found += Found(Kind.COFDM, r.center, r.width, r.snr)
            }
            for (r in runs(peak)) {
                if (r.center in PS49_BAND) {
                    if (r.width < PS49_WIDE_HZ && seen(ps49Seen, r.center / 100_000) < 3) continue
                    found += Found(Kind.PS49, r.center, r.width, r.snr); continue
                }
                if (!(wide(r) || (r.center in MESH_ONLY && r.width >= 1_000_000L))) continue
                val key = r.center / 1_000_000
                val alsoSteady = steadyRuns.any { s -> wide(s) && kotlin.math.abs(s.center - r.center) < 1_000_000L }
                if (longLooks && (alsoSteady || lately(cofdmSeen, key))) continue // a video sender, counted above
                if (alsoSteady) { if (seen(cofdmSeen, key) >= WINDOW / 2) found += Found(Kind.COFDM, r.center, r.width, r.snr) }
                else if ((blocks == null || blocks.any { kotlin.math.abs(it - r.center) < 1_500_000L }) && seen(meshSeen, key) >= 3) found += Found(Kind.MESH, r.center, r.width, r.snr)
            }
            val narrow = steadyRuns.filter { it.width < 1_500_000L && it.center !in PS49_BAND }
            // Analog video: one steady hump, no line in it to find.
            val humps = if (longLooks) steadyRuns.filter { it.width in 2_200_000L..30_000_000L && it.center !in PS49_BAND && !wide(it) } else emptyList()
            /** 100 kHz steps; a hump's centre is less exact: 1 MHz steps, under zero to keep them apart. */
            fun keyOf(r: Run) = if (r in humps) -r.center / 1_000_000 else r.center / 100_000
            if (rows <= BASELINE_ROWS) {
                learn(baseline, (narrow + humps).map(::keyOf))
                learn(burstBaseline, bursts.orEmpty().map { it.first / 1_000_000 })
            } else {
                var carriers = emptyList<Run>() // one per transmitter: the strongest line of an analog video hump, not each of them
                for (r in (narrow + humps).sortedByDescending { it.snr }) {
                    val key = keyOf(r)
                    if (own(baseline, key)) continue
                    val n = seen(carrierSeen, key, near = if (key < 0) 1 else 0)
                    if (n >= 8) {
                        if (carriers.any { kotlin.math.abs(it.center - r.center) < 5_000_000L }) continue
                        carriers = carriers + r
                        found += Found(Kind.CARRIER, r.center, r.width, r.snr)
                    }
                    else if (n == 1 && bursts == null && r.whole) hops.addLast(now to r.center / 1_000_000)
                }
                for ((hz, ms) in bursts.orEmpty()) {
                    val mhz = hz / 1_000_000
                    if (own(burstBaseline, mhz)) continue
                    moves.addLast(now to mhz)
                    if (ms in SOLID_MS until HELD_MS) { quick.addLast(now to mhz); brief.addLast(now) }
                    if (ms < HELD_MS) continue
                    hops.addLast(now to mhz)
                    if (now - followFrom >= FOLLOW_GAP_MS) followFrom = now
                }
            }
            val timed = bursts != null
            while (hops.isNotEmpty() && now - hops.first().first > (if (timed) HELD_WINDOW_MS else HOP_WINDOW_MS)) hops.removeFirst()
            while (moves.isNotEmpty() && now - moves.first().first > HELD_WINDOW_MS) moves.removeFirst()
            while (quick.isNotEmpty() && now - quick.first().first > HELD_WINDOW_MS) quick.removeFirst()
            while (brief.isNotEmpty() && now - brief.first() > HELD_WINDOW_MS) brief.removeFirst()
            val channels = channels(hops)
            val quickHopper = longLooks && brief.size > BRIEF_PER_HELD * hops.size
            if (!quickHopper && if (timed) spread(channels, HELD_CHANNELS, HELD_SPAN_MHZ) else spread(channels, 6, HOP_SPAN_MHZ)) {
                found += Found(Kind.HOPPER, channels[channels.size / 2] * 1_000_000, 1_000_000L, 0)
                hops.clear(); moves.clear(); quick.clear(); brief.clear(); hopperAt = now
            } else if (spread(channels(moves), HELD_CHANNELS, HELD_SPAN_MHZ)) {
                moved = true; moves.clear()
                // Not while it may still turn out to be a slow hopper, seen at the end of its stay.
                val at = channels(quick)
                if (longLooks && (quickHopper || channels.size < 2) && now - hopperAt >= HELD_WINDOW_MS && spread(at, HELD_CHANNELS, HELD_SPAN_MHZ)) {
                    found += Found(Kind.UNKNOWN, at[at.size / 2] * 1_000_000, 1_000_000L, 0); quick.clear()
                }
            }
            if (rows % WINDOW == 0) { prune(carrierSeen); prune(ps49Seen); prune(meshSeen); prune(cofdmSeen) }
            if (source.isEmpty()) found else found.map { it.copy(source = source) }
        }
    }

    /** The tests' history. */
    private val shared = Watch()
    fun reset() = shared.reset()
    fun feed(peak: List<SdrWaterfall.Segment>, steady: List<SdrWaterfall.Segment>?, now: Long) = shared.feed(peak, steady, now)

    /** Plain-language explanation for the detail screen. */
    fun detail(f: Found): String {
        val at = "%.1f MHz, about %.1f MHz wide".format(java.util.Locale.US, f.centerHz / 1e6, f.widthHz / 1e6)
        val strength = if (f.snrDb > 0) ", ${f.snrDb} dB above the noise" else ""
        return "$at$strength. " + when (f.kind) {
            Kind.PS49 -> "4940-4990 MHz is licensed to public safety: police in-car video offload, mesh networks and point-to-point " +
                "links. Consumer Wi-Fi doesn't use it, so a signal here is almost always public-safety or utility gear."
            Kind.COFDM -> "A flat block that stayed on through every capture: the shape of a COFDM video sender, as used by police " +
                "drones, aircraft downlinks, surveillance vans, bomb robots and body-worn cameras. Broadcast crews and hobby FPV use it too."
            Kind.MESH -> "A flat block in bursts at one frequency, with no Wi-Fi network behind it: the shape of a tactical mesh radio " +
                "(tactical teams, robots, command posts). Drone video links and some industrial links look alike."
            Kind.CARRIER -> "A narrow signal that never stops, at one frequency: the shape of a body-worn audio transmitter, a wireless " +
                "microphone or an analog audio/video sender. Baby monitors and some toys look alike."
            Kind.HOPPER -> "A narrow signal that stays on each channel for a while then moves across several channels: the shape of a " +
                "radio that asks traffic lights for a green. Fire trucks carry it, and so do whole bus fleets in some cities; the traffic " +
                "lights answer on the same radio. An in-car wireless microphone looks alike. Listed only, it never alerts. Bluetooth " +
                "hops too fast to look like this. Experimental: not yet checked against recordings."
            Kind.UNKNOWN -> "A narrow signal that hops across the band, staying on each channel for 8 to 90 ms: too long for Bluetooth, too " +
                "short for a traffic-light priority radio. Cordless phones, remote-control links, baby monitors and some drones do " +
                "this; the shape doesn't tell which. Listed only, it never alerts."
        } + " Energy shape only, nothing decoded; not proof of who it is."
    }
}
