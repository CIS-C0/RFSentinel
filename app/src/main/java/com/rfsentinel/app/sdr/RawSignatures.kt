package com.rfsentinel.app.sdr

/**
 * Non-Wi-Fi, non-Bluetooth signal shapes in raw 2.2-2.5 GHz and 4.9 GHz spectrum (HackRF 2.4 GHz view, ESP32 raw radio).
 * Each sweep brings two spectra per frequency: [peak] (max over the short captures: anything that keyed up) and [steady]
 * (min over them: only what stayed on through every capture). The difference sorts the shapes:
 *  - steady, wide and flat (2.2-11 MHz): a COFDM video sender (drone, aircraft, van, robot): it never stops.
 *  - wide and flat in bursts at one frequency: a tactical mesh radio (time-slotted OFDM, no Wi-Fi beacon).
 *  - steady, narrow, same frequency sweep after sweep: a continuous narrow transmitter (body-worn audio, wireless mic).
 *  - steady, narrow, a new frequency each time: a slow hopper (traffic-light preemption radio, in-car wireless mic).
 *    Bluetooth hops every 0.6 ms and Wi-Fi sends ms bursts, so neither survives the min. A source that times its
 *    signals (USB WiFi adapter) also gives the narrow ones that held a channel for 5 ms or more: a hopper too quick for the min.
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
        HOPPER("Possible bus or fire truck priority radio", 50, alerts = false)
    }

    /** [source]: what heard it, for the list and the alert ("HackRF", "ESP32 raw radio", "USB WiFi adapter (MT7921AU)"). */
    data class Found(val kind: Kind, val centerHz: Long, val widthHz: Long, val snrDb: Int, val source: String = "")

    /** Set by the scan service; called on the radio's thread. */
    @Volatile var onFound: ((Found) -> Unit)? = null

    internal class Run(val startHz: Long, val endHz: Long, val db: List<Float>, val noise: Float) {
        val width get() = endHz - startHz
        val center get() = (startHz + endHz) / 2
        val peak get() = db.max()
        val snr get() = (peak - noise).toInt()
        /** Share of the run within 6 dB of its peak: OFDM is a flat block, a DSSS or FM hump is not. */
        val flat get() = db.count { it >= peak - 6 }.toFloat() / db.size
    }

    private const val ABOVE_DB = 10f
    private const val WINDOW = 12
    private const val BASELINE_ROWS = 3
    private const val HOP_WINDOW_MS = 30_000L
    /** The hops span at least this: a microwave oven's or one device's drifting carrier wanders over less. */
    private const val HOP_SPAN_MHZ = 12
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
                val r = Run(s.startHz + (from * binHz).toLong(), s.startHz + ((i - 1) * binHz).toLong(), s.db.slice(from until i), noise)
                val last = out.lastOrNull()
                // Same signal over two segments' shared edge (or a pilot notch / DC dip of a couple of bins).
                if (last != null && r.startHz - last.endHz <= 3 * binHz) out[out.size - 1] = Run(last.startHz, r.endHz, last.db + r.db, minOf(last.noise, r.noise))
                else out += r
            }
        }
        return out
    }

    /**
     * One source's sweep history (an ESP32, a HackRF, a USB WiFi adapter): each keeps its own, so two sources running at once
     * neither wipe nor mix each other's rows.
     */
    class Watch(private val source: String = "") {
        private var rows = 0
        private val baseline = HashSet<Long>()
        private val carrierSeen = HashMap<Long, ArrayDeque<Int>>()
        private val meshSeen = HashMap<Long, ArrayDeque<Int>>()
        private val cofdmSeen = HashMap<Long, ArrayDeque<Int>>()
        private val burstBaseline = HashSet<Long>() // MHz with a long narrow burst in the first sweeps
        private val hops = ArrayDeque<Pair<Long, Long>>() // (time, MHz) of steady narrow signals that moved

        fun reset() = synchronized(this) { rows = 0; baseline.clear(); burstBaseline.clear(); carrierSeen.clear(); meshSeen.clear(); cofdmSeen.clear(); hops.clear() }

        private fun seen(map: HashMap<Long, ArrayDeque<Int>>, key: Long): Int {
            val q = map.getOrPut(key) { ArrayDeque() }
            if (q.lastOrNull() != rows) q.addLast(rows)
            while (q.isNotEmpty() && q.first() <= rows - WINDOW) q.removeFirst()
            return q.size
        }

        private fun prune(map: HashMap<Long, ArrayDeque<Int>>) {
            map.values.forEach { q -> while (q.isNotEmpty() && q.first() <= rows - WINDOW) q.removeFirst() }
            map.values.removeAll { it.isEmpty() }
        }

        /**
         * One sweep: [peak] and [steady] cover the same frequencies ([steady] null when only one capture was taken).
         * [bursts]: (Hz, ms) of the narrow signals that held a channel for a while, from a source that times them.
         */
        fun feed(peak: List<SdrWaterfall.Segment>, steady: List<SdrWaterfall.Segment>?, now: Long,
                 bursts: List<Pair<Long, Int>> = emptyList()): List<Found> = synchronized(this) {
            rows++
            val found = ArrayList<Found>()
            val wide = { r: Run -> r.width in 2_200_000L..11_000_000L && r.flat >= 0.7f }
            val steadyRuns = steady?.let(::runs).orEmpty()
            for (r in runs(peak)) {
                if (r.center in PS49_BAND) { found += Found(Kind.PS49, r.center, r.width, r.snr); continue }
                if (!(wide(r) || (r.center in MESH_ONLY && r.width >= 1_000_000L))) continue
                val key = r.center / 1_000_000
                val alsoSteady = steadyRuns.any { s -> wide(s) && kotlin.math.abs(s.center - r.center) < 1_000_000L }
                if (alsoSteady) { if (seen(cofdmSeen, key) >= WINDOW / 2) found += Found(Kind.COFDM, r.center, r.width, r.snr) }
                else if (seen(meshSeen, key) >= 3) found += Found(Kind.MESH, r.center, r.width, r.snr)
            }
            for (r in steadyRuns) {
                if (r.width >= 1_500_000L || r.center in PS49_BAND) continue
                val key = r.center / 100_000
                if (rows <= BASELINE_ROWS) { baseline += key; baseline += key - 1; baseline += key + 1; continue }
                if (key in baseline) continue
                val n = seen(carrierSeen, key)
                if (n >= 8) found += Found(Kind.CARRIER, r.center, r.width, r.snr)
                else if (n == 1) hops.addLast(now to r.center / 1_000_000)
            }
            for ((hz, _) in bursts) {
                val mhz = hz / 1_000_000
                if (rows <= BASELINE_ROWS) burstBaseline += mhz
                else if (mhz !in burstBaseline) hops.addLast(now to mhz)
            }
            while (hops.isNotEmpty() && now - hops.first().first > HOP_WINDOW_MS) hops.removeFirst()
            val channels = hops.map { it.second }.toSet()
            if (channels.size >= 6 && channels.max() - channels.min() >= HOP_SPAN_MHZ) {
                found += Found(Kind.HOPPER, channels.sorted()[channels.size / 2] * 1_000_000, 1_000_000L, 0)
                hops.clear()
            }
            if (rows % WINDOW == 0) { prune(carrierSeen); prune(meshSeen); prune(cofdmSeen) }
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
                "(tactical teams, robots, command posts). Some industrial links look alike."
            Kind.CARRIER -> "A narrow signal that never stops, at one frequency: the shape of a body-worn audio transmitter, a wireless " +
                "microphone or an analog audio/video sender. Baby monitors and some toys look alike."
            Kind.HOPPER -> "A narrow signal that stays on each channel for a while then moves (6+ channels within 30 s): the shape of a " +
                "radio that asks traffic lights for a green. Fire trucks carry it, and so do whole bus fleets in some cities; the traffic " +
                "lights answer on the same radio. An in-car wireless microphone looks alike. Listed only, it never alerts. Bluetooth " +
                "hops too fast to look like this. Experimental: not yet checked against recordings."
        } + " Energy shape only, nothing decoded; not proof of who it is."
    }
}
