package com.rfsentinel.app.sdr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Two-way radio activity on the North American public-safety bands, from an RTL-SDR's
 * power spectrum only: how much energy each 12.5 kHz channel carries. Nothing is
 * demodulated, decoded, recorded or decrypted - it can't tell what is said or who says
 * it, only that a radio is transmitting, and roughly how close.
 *
 * Towers, repeaters and trunking control channels are on the air all the time and
 * everywhere; a handheld or car radio is only strong close by. So it learns which
 * channels are busy most of the time and ignores them, and reports a strong burst on
 * a quiet channel. The 700 / 800 MHz bands it watches are where public-safety radios
 * (not towers) transmit; on the shared VHF / UHF bands businesses, schools and transit
 * use the same kind of radios, so those count as weak signs unless very strong.
 *
 * In Europe (and much of the world) emergency services use TETRA, encrypted digital radio, with
 * handsets transmitting on 380-385 MHz. A TETRA handset sends in time slots: a ~14 ms burst every
 * ~57 ms frame. On that band the power is also kept in 2 ms steps ([Bursts]) and a burst rhythm
 * marks the signal as a TETRA radio. Still energy only - TETRA can't and won't be decoded here.
 *
 * A DMR handset does the same in its own rhythm: a 27.5 ms burst every 60 ms frame, so with [Config.dmr] the
 * shared bands get that check too. A repeater fills both slots and stays on, so only handsets show it; P25
 * Phase 2 keeps the same time. NXDN has no time slots, so it stays a plain transmission.
 */
class RadioWatch(
    /** A channel's busy / quiet history takes one step this often at most (0: every look). A watch that looks many times a
     *  second ([TetraWatch]) would otherwise learn a radio's own call as an always-busy channel within a second or two. */
    private val learnEveryMs: Long = 0
) {

    enum class Kind { PUBLIC_SAFETY_MOBILE, SHARED, CUSTOM, TARGET, CELLULAR_UPLINK, TETRA, FIRSTNET }

    data class Band(val label: String, val startHz: Long, val endHz: Long, val kind: Kind)

    /** A frequency the user asked to watch (Settings > RTL-SDR radio): reported whenever it's active. */
    data class Target(val freqHz: Long, val label: String)

    /** What to watch and how sensitive (Settings > RTL-SDR radio); read at the start of every sweep. */
    data class Config(
        val bands: List<Band> = BANDS,
        /** The user's own excluded ranges (e.g. a business band), on top of the built-in ones. */
        val excluded: List<LongRange> = emptyList(),
        val targets: List<Target> = emptyList(),
        /** A transmission counts from this many dB above the noise (lower = more sensitive). */
        val minSnrDb: Int = DEFAULT_MIN_SNR,
        /** Also look for DMR time slots on the shared bands (each chunk then takes twice as long). */
        val dmr: Boolean = false,
        /** TETRA City mode: only stronger bursts count, so far-off radios in town stay quiet (off: Highway, the most sensitive). */
        val tetraCity: Boolean = false
    ) {
        /** Whether [band] gets the time-slot check. */
        fun slotted(band: Band) = band.kind == Kind.TETRA || (dmr && band.kind == Kind.SHARED)
    }

    /**
     * A strong transmission on a normally quiet channel. [repeat]: the same channel again within
     * [REPEAT_MS] - not a new alert, but it keeps the live list and the closer / farther trend current.
     * [tdma]: it came in time-slot bursts, named by [slots].
     */
    data class Event(val freqHz: Long, val snrDb: Int, val band: Band, val confidence: Int,
                     val target: Target? = null, val repeat: Boolean = false, val tdma: Boolean = false,
                     /** It decoded as P25 (a frame header with this network access code): a P25 radio, not just energy. */
                     val p25Nac: Int? = null,
                     /** On a walkie-talkie channel ([walkies]): only to play, never reported. */
                     val walkie: Boolean = false) {
        val mhz: String get() = "%.4f".format(java.util.Locale.US, freqHz / 1e6)
        /** The radio system its time slots point to; null without them. */
        val slots: String? get() = if (!tdma) null else if (band.kind == Kind.TETRA) "TETRA" else "DMR"
    }

    @Volatile var config = Config()
    /**
     * Play voice transmissions: the walkie-talkie channels (FRS / GMRS / MURS), left out of the watch, are looked at too, their
     * transmissions marked [Event.walkie]. Without this a walkie-talkie next to you is skipped and the ghosts its strong signal
     * makes on the channels around it are played instead: noise.
     */
    @Volatile var walkies = false

    private class Channel {
        var visits = 0
        /** The last 32 visits, 1 = energy on the channel. */
        var recent = 0L
        var lastEvent = Long.MIN_VALUE / 2 // never reported
        var learnedAt = Long.MIN_VALUE / 2
        /** Energy seen since the last learning step ([learnEveryMs]). */
        var pending = false
        fun busyRatio(): Double {
            val n = minOf(visits, 32)
            return if (n == 0) 0.0 else java.lang.Long.bitCount(recent and ((1L shl n) - 1)).toDouble() / n
        }
    }

    private val channels = HashMap<Long, Channel>()
    var sweeps = 0; private set

    val learnedChannels: Int get() = channels.size
    /** Channels busy most of the time (towers, control channels, pagers): never reported. */
    val busyChannels: Int get() = channels.values.count { it.visits >= MIN_VISITS_BUSY && it.busyRatio() >= BUSY_RATIO }

    fun sweepDone() { sweeps++ }

    /**
     * The power spectrum in short steps over one chunk ([burstSpectrum]): [psd] the average,
     * [groups] one spectrum per [groupMs] slice of time, all FFT-shifted like [powerSpectrum].
     */
    class Bursts(val psd: FloatArray, val groups: Array<FloatArray>, val groupMs: Double)

    /**
     * One tuned chunk: [psdDb] is the averaged power spectrum (FFT-shifted, DC in the middle)
     * at [centerHz] and [sampleRate]. Returns the transmissions worth reporting. [bursts]: the
     * same samples in time steps, for the time-slot check. [usableHz]: the flat middle of the spectrum each side of the centre.
     */
    fun analyze(centerHz: Long, psdDb: FloatArray, sampleRate: Int, now: Long, bursts: Bursts? = null,
                usableHz: Double = USABLE_HZ): List<Event> {
        val n = psdDb.size
        val binHz = sampleRate.toDouble() / n
        val usableBins = (usableHz / binHz).toInt()
        val floor = median(FloatArray(2 * usableBins) { psdDb[(n / 2 - usableBins + it).coerceIn(0, n - 1)] })
        val half = maxOf(1, (CHANNEL_HALF_HZ / binHz).roundToInt())
        val found = ArrayList<Event>()
        val cfg = config
        for (band in cfg.bands) {
            if (band.kind == Kind.CELLULAR_UPLINK || band.kind == Kind.FIRSTNET) { widebandScan(band, centerHz, psdDb, sampleRate, now, cfg, found); continue }
            var f = ((maxOf(band.startHz, centerHz - usableHz.toLong()) + STEP_HZ - 1) / STEP_HZ) * STEP_HZ
            val last = minOf(band.endHz, centerHz + usableHz.toLong())
            while (f <= last) {
                val off = f - centerHz
                val walkie = walkies && WALKIES.any { f in it } && cfg.excluded.none { f in it }
                if (kotlin.math.abs(off) > DC_GUARD_HZ && (walkie || !excluded(f, cfg))) {
                    val mid = n / 2 + (off / binHz).roundToInt()
                    var p = -200f
                    for (k in mid - half..mid + half) if (k in 0 until n && psdDb[k] > p) p = psdDb[k]
                    var snr = (p - floor).roundToInt()
                    if (crystalSpur(f, psdDb, mid, half, p)) { f += STEP_HZ; continue }
                    var tdma = false
                    if (cfg.slotted(band) && bursts != null && bursts.groups.isNotEmpty()) {
                        // A burst is only on part of the time: its own level, not the average, is the signal.
                        val levels = FloatArray(bursts.groups.size) { g ->
                            var q = -200f
                            for (k in mid - half..mid + half) if (k in 0 until n && bursts.groups[g][k] > q) q = bursts.groups[g][k]
                            q - floor
                        }
                        snr = maxOf(snr, levels.max().roundToInt())
                        val active = activeDb(cfg.minSnrDb)
                        tdma = if (band.kind == Kind.TETRA) isTdma(levels, bursts.groupMs, active)
                               else isTdma(levels, bursts.groupMs, active, DMR_BURST_MS, DMR_FRAME_MS, slots = 1)
                    }
                    val ch = channels.getOrPut(f) { Channel() }
                    val active = snr >= ACTIVE_DB
                    if (learnEveryMs <= 0 || now - ch.learnedAt >= learnEveryMs) {
                        ch.recent = (ch.recent shl 1) or (if (active || ch.pending) 1L else 0L)
                        ch.visits++; ch.learnedAt = now; ch.pending = false
                    } else if (active) ch.pending = true
                    // The busy-channel learning keeps the fixed level; a low sensitivity setting only reports weaker radios.
                    if (snr >= activeDb(cfg.minSnrDb)) eventFor(f, snr, band, ch, now, cfg.minSnrDb, tdma, cfg.tetraCity)?.let { found += it.copy(walkie = walkie) }
                }
                f += STEP_HZ
            }
        }
        // Watched frequencies: any burst counts (no learning, no busy filter - the user asked for them).
        for (t in cfg.targets) {
            val off = t.freqHz - centerHz
            if (kotlin.math.abs(off) > usableHz || kotlin.math.abs(off) <= DC_GUARD_HZ) continue
            val mid = n / 2 + (off / binHz).roundToInt()
            var p = -200f
            for (k in mid - half..mid + half) if (k in 0 until n && psdDb[k] > p) p = psdDb[k]
            val snr = (p - floor).roundToInt()
            val st = targetState.getOrPut(t.freqHz) { Channel() }
            if (snr < maxOf(activeDb(cfg.minSnrDb), cfg.minSnrDb - 10)) continue
            found += Event(t.freqHz, snr, Band(t.label, t.freqHz, t.freqHz, Kind.TARGET), TARGET_CONFIDENCE, t,
                repeat = now - st.lastEvent < REPEAT_MS)
        }
        // A strong signal spills into the channels next to it: keep the strongest of a cluster
        // (a watched frequency wins a tie).
        val kept = found.sortedWith(compareByDescending<Event> { it.snrDb }.thenByDescending { it.target != null })
            .fold(ArrayList<Event>()) { acc, e ->
                if (acc.none { kotlin.math.abs(it.freqHz - e.freqHz) <= SPLATTER_HZ }) acc += e
                acc
            }
        for (e in kept) if (!e.repeat) {
            (if (e.target != null) targetState else channels)[e.freqHz]?.lastEvent = now
            cells[e.freqHz]?.lastEvent = now
        }
        return kept
    }

    private val targetState = HashMap<Long, Channel>()
    private val cells = HashMap<Long, Cell>()

    private class Cell {
        var visits = 0
        /** Slowly-learned quiet level of this slice (dB); a transmitter shows as a rise above it. */
        var baseline = Float.NaN
        var lastEvent = Long.MIN_VALUE / 2
    }

    /** Cellular uplink slices learned so far (for the log). */
    val cellSlices: Int get() = cells.size

    /**
     * Wideband energy in one ~1.6 MHz slice of a cellular UPLINK band - the side the phone, modem or
     * router transmits on, not the tower. A device transmitting nearby lifts the whole slice above its
     * learned quiet level. Signal strength only: nothing is demodulated, and it can't tell one device
     * or carrier from another - only that something cellular is transmitting close by, and roughly how
     * close. Towers transmit on the downlink bands, which this never looks at, so a steady uplink rise
     * that travels with you is a device travelling with you.
     */
    private fun widebandScan(band: Band, centerHz: Long, psdDb: FloatArray, sampleRate: Int, now: Long,
                             cfg: Config, found: ArrayList<Event>) {
        val nn = psdDb.size
        val binHz = sampleRate.toDouble() / nn
        val usableBins = (USABLE_HZ / binHz).toInt()
        val vals = ArrayList<Float>(2 * usableBins)
        for (i in nn / 2 - usableBins..nn / 2 + usableBins) {
            if (i !in 0 until nn) continue
            val f = centerHz + (((i - nn / 2) * binHz).roundToInt()).toLong()
            if (kotlin.math.abs(f - centerHz) <= DC_GUARD_HZ) continue
            if (f < band.startHz || f > band.endHz || excluded(f, cfg)) continue
            vals += psdDb[i]
        }
        if (vals.size < 16) return
        vals.sort()
        val floor = vals[vals.size / 2]                 // slice noise floor (median)
        val level = vals[(vals.size * 7) / 10]          // how high the busier 30 % of the slice sits
        val cell = cells.getOrPut(centerHz) { Cell() }
        cell.visits++
        @Suppress("UNUSED_VARIABLE") val slice = floor  // in-slice noise floor, kept for the log/debug
        if (cell.baseline.isNaN()) cell.baseline = level
        val rise = (level - cell.baseline).roundToInt()
        val active = rise >= CELL_RISE_DB
        // Learn the quiet level only while nothing is transmitting, so a passing device isn't learned away.
        if (!active) cell.baseline = cell.baseline * (1 - CELL_ALPHA) + level * CELL_ALPHA
        if (cell.visits < LEARN_SWEEPS || !active) return
        val firstNet = band.kind == Kind.FIRSTNET
        val confidence = if (rise >= CELL_RISE_DB * 3) (if (firstNet) 65 else 45) else (if (firstNet) 45 else 40)
        found += Event(centerHz, rise, band, confidence, repeat = now - cell.lastEvent < REPEAT_MS)
    }

    /** [min]: the sensitivity setting; at the default (30 dB) the thresholds are the original ones. */
    private fun eventFor(f: Long, snr: Int, band: Band, ch: Channel, now: Long, min: Int = DEFAULT_MIN_SNR,
                         tdma: Boolean = false, city: Boolean = false): Event? {
        if (sweeps < LEARN_SWEEPS) return null                                   // still learning what's always there
        if (ch.visits >= MIN_VISITS_BUSY && ch.busyRatio() >= BUSY_RATIO) return null // tower / control channel / pager
        val confidence = when {
            band.kind == Kind.PUBLIC_SAFETY_MOBILE -> when { snr >= min + 10 -> 75; snr >= min -> 60; else -> return null }
            // TETRA time slots on the handset band: an emergency-services radio, and a strong sign even when weaker.
            band.kind == Kind.TETRA && tdma -> tetraMinDb(min, city).let { t -> when { snr >= t + 10 -> 80; snr >= t -> 65; else -> return null } }
            // Taxis, builders and security guards talk here too: loud means close, not police. Yours (custom) still alert.
            else -> when { snr >= min + 15 -> if (band.kind == Kind.CUSTOM) 55 else 45; snr >= min + 5 -> 35; else -> return null }
        }
        return Event(f, snr, band, confidence, repeat = now - ch.lastEvent < REPEAT_MS, tdma = tdma)
    }

    companion object {
        const val STEP_HZ = 12_500L
        /** RTL-SDR reference crystal: its harmonics show as steady carriers (n × 28.8 MHz, e.g. 806.4 MHz). */
        private const val XTAL_HZ = 28_800_000L
        /** How far a harmonic lands from n × 28.8 MHz: the crystal's error (~50 ppm at 1.7 GHz). */
        private const val XTAL_SLACK_HZ = 90_000L

        /**
         * The dongle's own crystal harmonic, not a radio: near n × 28.8 MHz and one FFT bin wide (a radio's modulation
         * spreads over several). Two replayed sweep recordings at 806.39 MHz were only this carrier.
         */
        internal fun crystalSpur(f: Long, psd: FloatArray, mid: Int, half: Int, peak: Float): Boolean {
            val r = f % XTAL_HZ
            if (minOf(r, XTAL_HZ - r) > XTAL_SLACK_HZ) return false
            var near = 0
            for (k in mid - half - 1..mid + half + 1) if (k in psd.indices && psd[k] >= peak - SPUR_SPREAD_DB) near++
            return near <= 2
        }
        private const val SPUR_SPREAD_DB = 10f
        private const val CHANNEL_HALF_HZ = 5_000.0
        /** Only the flat middle of the spectrum is used; the edges roll off. */
        const val USABLE_HZ = 800_000.0
        /** Around a chunk's centre the receiver's own DC spike hides everything. */
        const val DC_GUARD_HZ = 15_000L
        private const val ACTIVE_DB = 12
        /** The lowest sensitivity setting: weaker than this is lost in the noise's own flicker. */
        const val MIN_SNR_SETTING = 6
        const val MAX_SNR_SETTING = 50
        /** Above the noise a signal must be to count as on: lower only when the sensitivity setting is below 15 dB. */
        fun activeDb(minSnr: Int) = minOf(ACTIVE_DB, minSnr - 3).coerceAtLeast(MIN_SNR_SETTING - 3)
        private const val SPLATTER_HZ = 37_500L
        private const val BUSY_RATIO = 0.4
        private const val MIN_VISITS_BUSY = 6
        private const val LEARN_SWEEPS = 6 // = MIN_VISITS_BUSY: no alert before always-on channels are known
        private const val REPEAT_MS = 120_000L
        /** Default sensitivity: 30 dB above the noise (the original public-safety threshold). */
        const val DEFAULT_MIN_SNR = 30
        /** TETRA's burst rhythm is its own false-alarm filter: the sensitivity setting never asks more of it than this. */
        const val TETRA_CAP_DB = 20
        /** City mode: this much more for TETRA, so radios streets away stay quiet. */
        const val CITY_EXTRA_DB = 8

        /** dB above the noise a TETRA burst needs at sensitivity [min]: capped, so turning sensitivity down never makes TETRA deaf. */
        fun tetraMinDb(min: Int, city: Boolean) = minOf(min - 5, TETRA_CAP_DB) + if (city) CITY_EXTRA_DB else 0

        /** How near a radio [snr] dB above the noise is: "Far", "Closer" or "Very close". */
        fun proximity(snr: Int) = when { snr >= VERY_CLOSE_DB -> "Very close"; snr >= CLOSER_DB -> "Closer"; else -> "Far" }
        const val CLOSER_DB = 30
        const val VERY_CLOSE_DB = 40
        private const val TARGET_CONFIDENCE = 70
        /** A cellular uplink slice must rise this many dB above its learned quiet level to count. */
        private const val CELL_RISE_DB = 8
        /** How fast the learned quiet level follows a slow ambient drift (a gentle rise is not a transmitter). */
        private const val CELL_ALPHA = 0.1f

        /**
         * North-American LTE/5G FDD UPLINK bands within the RTL-SDR's tuning range (~24-1766 MHz) - the
         * frequencies a handset, modem or router TRANSMITS on (towers use the paired downlink bands, which
         * are left out on purpose, so a tower never looks like a device). The 1850-1915 MHz PCS uplink and
         * the 5G mid-band are above the dongle's range and can't be watched. Receive-only, energy only.
         */
        val LTE_UPLINK_BANDS = listOf(
            Band("Cellular uplink - 600 MHz (Band 71)", 663_000_000L, 698_000_000L, Kind.CELLULAR_UPLINK),
            Band("Cellular uplink - 700 MHz lower (Band 12/17)", 698_000_000L, 716_000_000L, Kind.CELLULAR_UPLINK),
            Band("Cellular uplink - 700 MHz upper (Band 13)", 776_000_000L, 788_000_000L, Kind.CELLULAR_UPLINK),
            Band("Cellular uplink - 850 MHz (Band 5/26)", 814_000_000L, 849_000_000L, Kind.CELLULAR_UPLINK),
            Band("Cellular uplink - AWS 1700 MHz (Band 4/66, partial)", 1_710_000_000L, 1_766_000_000L, Kind.CELLULAR_UPLINK)
        )

        /**
         * The TETRA handset (uplink) band used by emergency services across Europe and beyond; the
         * base stations send on 390-395 MHz, left out so a mast never looks like a radio.
         */
        /** Band 14 uplink: the public-safety LTE block (FirstNet in the US; AT&T phones may use spare capacity). On by default. */
        val FIRSTNET_BAND = Band("FirstNet public-safety LTE uplink (Band 14)", 788_000_000L, 798_000_000L, Kind.FIRSTNET)
        val TETRA_BAND = Band("TETRA emergency-services radio band", 380_000_000L, 385_000_000L, Kind.TETRA)
        /** Where a TETRA band to watch can start, in MHz (Settings): Europe's emergency services first, then the other 400 and 800 MHz ones. */
        val TETRA_STARTS = listOf(380, 385, 410, 415, 420, 425, 450, 455, 806, 811, 816, 870)
        /** The 5 MHz from [startMhz]: what two dongles cover at once ([TetraWatch]). */
        fun tetraBand(startMhz: Int) = if (startMhz * 1_000_000L == TETRA_BAND.startHz) TETRA_BAND
            else Band("TETRA radio band", startMhz * 1_000_000L, startMhz * 1_000_000L + 5_000_000L, Kind.TETRA)

        /** A TETRA slot: ~14.2 ms on air in a ~56.7 ms frame. */
        private const val SLOT_MS = 14.17
        private const val FRAME_MS = 56.67
        /** A DMR handset: 27.5 ms on air in a 60 ms frame. */
        private const val DMR_BURST_MS = 27.5
        private const val DMR_FRAME_MS = 60.0
        /** Time step of [burstSpectrum]: short enough to see a slot's edges. */
        private const val GROUP_MS = 2.0

        /**
         * Time-slot bursts in one channel's level over time ([levels], dB above the noise, one per
         * [groupMs]): on for about one TETRA slot at a time, and truly off in between - not a carrier
         * that stays on, and not noise. Also true for up to [slots] slots of a frame, as a TETRA data call may use.
         * shortcut: one window holds one burst, so a short data burst can pass too; compare windows if that shows up.
         */
        fun isTdma(levels: FloatArray, groupMs: Double, active: Int = ACTIVE_DB, slotMs: Double = SLOT_MS,
                   frameMs: Double = FRAME_MS, slots: Int = 2): Boolean {
            if (levels.size * groupMs < frameMs * 0.9) return false
            val peak = levels.max()
            if (peak < active + 6) return false
            val on = BooleanArray(levels.size) { levels[it] >= peak - 10 && levels[it] >= active }
            val quiet = levels.count { it <= minOf(6, active + 2) }
            var run = 0; var longest = 0; var runs = 0
            for (i in on.indices) {
                if (on[i]) { run++; if (run == 1) runs++; longest = maxOf(longest, run) } else run = 0
            }
            val longestMs = longest * groupMs
            return runs >= 1 && quiet >= levels.size / 3 &&
                longestMs >= slotMs * 0.5 && longestMs <= slots * slotMs + 2 * groupMs &&
                on.count { it } <= levels.size * 0.6
        }

        /** Whether the tuned chunk at [centerHz] sees part of [band]. */
        fun covers(band: Band, centerHz: Long) =
            band.startHz <= centerHz + USABLE_HZ.toLong() && band.endHz >= centerHz - USABLE_HZ.toLong()

        /** North American (FCC) public-safety land-mobile bands. */
        val BANDS = listOf(
            Band("700 MHz public-safety radio band", 799_000_000L, 805_000_000L, Kind.PUBLIC_SAFETY_MOBILE),
            // 806-814 MHz: public-safety radios after the 800 MHz rebanding; LTE phones start at 814.
            Band("800 MHz public-safety radio band", 806_000_000L, 813_900_000L, Kind.PUBLIC_SAFETY_MOBILE),
            Band("VHF land-mobile band", 150_800_000L, 174_000_000L, Kind.SHARED),
            Band("UHF land-mobile band", 450_000_000L, 470_000_000L, Kind.SHARED)
        )

        /** Walkie-talkie channels: MURS, FRS / GMRS. */
        private val WALKIES = listOf(
            151_815_000L..151_945_000L, 154_565_000L..154_605_000L,  // MURS
            462_537_500L..462_737_500L, 467_537_500L..467_737_500L    // FRS / GMRS
        )

        /** The walkie-talkie channels themselves: FRS / GMRS every 12.5 kHz, the five MURS ones. */
        private val WALKIE_CHANNELS = (0..14).flatMap { listOf(462_550_000L + it * STEP_HZ, 467_550_000L + it * STEP_HZ) } +
            listOf(151_820_000L, 151_880_000L, 151_940_000L, 154_570_000L, 154_600_000L)

        /**
         * The walkie-talkie channel a transmission found at [f] is on: the centre of its power within 15 kHz in [psd] (tuned
         * to [center]), on the nearest channel. A wide-deviation FM voice spills into the next channel and its strongest
         * moment can sit there; tuned that 12.5 kHz off, all that's played is noise.
         */
        fun walkieHz(f: Long, center: Long, psd: FloatArray, rate: Int): Long {
            val binHz = rate.toDouble() / psd.size
            val mid = psd.size / 2 + ((f - center) / binHz).roundToInt()
            val span = (15_000 / binHz).roundToInt()
            var sum = 0.0; var at = 0.0
            for (k in mid - span..mid + span) if (k in psd.indices) {
                val p = Math.pow(10.0, psd[k] / 10.0); sum += p; at += p * (center + (k - psd.size / 2) * binHz)
            }
            val c = if (sum > 0) at / sum else f.toDouble()
            return WALKIE_CHANNELS.minBy { kotlin.math.abs(it - c) }
        }

        /** The walkie-talkie channel within 5 kHz of [f], unless the user excluded it; null when there is none. */
        fun walkieChannel(f: Long, cfg: Config): Long? = WALKIE_CHANNELS.minBy { kotlin.math.abs(it - f) }
            .takeIf { kotlin.math.abs(it - f) <= 5_000L && cfg.excluded.none { r -> it in r } }

        /** Consumer, marine, railroad, weather and paging channels - never police radios. */
        private val EXCLUDED = WALKIES + listOf(
            156_000_000L..157_450_000L, 160_600_000L..162_025_000L,  // marine VHF
            159_810_000L..161_565_000L,                               // railroad
            162_400_000L..162_550_000L                                // NOAA weather radio
        ) + listOf(152_007_500L, 152_240_000L, 152_480_000L, 157_740_000L, 158_100_000L, 158_700_000L) // paging
            .map { it - 6_250L..it + 6_250L }

        fun excluded(hz: Long, cfg: Config = Config()) = EXCLUDED.any { hz in it } || cfg.excluded.any { hz in it }

        /**
         * Tuning plan: chunk centres covering every band with the usable middle of the spectrum,
         * plus a chunk for each watched frequency outside them.
         */
        fun plan(cfg: Config = Config()): List<Long> {
            val step = (2 * USABLE_HZ).toLong()
            val chunks = cfg.bands.flatMap { b ->
                generateSequence(b.startHz + step / 2) { it + step }.takeWhile { it - step / 2 < b.endHz }.toList()
            }.toMutableList()
            for (t in cfg.targets) {
                // Inside a chunk's usable middle but clear of its centre (DC): nothing to add.
                if (chunks.none { kotlin.math.abs(t.freqHz - it) in (DC_GUARD_HZ + 1)..USABLE_HZ.toLong() }) chunks += t.freqHz + step / 4
            }
            return chunks
        }

        private fun median(a: FloatArray): Float { a.sort(); return if (a.isEmpty()) 0f else a[a.size / 2] }

        /** The noise level of a spectrum: its median (a primitive sort; boxing 1024 values took a third as long as their FFTs). */
        fun noiseDb(psd: FloatArray) = median(psd.copyOf())

        /** dB above the noise (the spectrum's median) of the strongest bin within [widthHz] around [offsetHz] from the centre. */
        fun channelSnrDb(psd: FloatArray, sampleRate: Int, offsetHz: Long, widthHz: Long = STEP_HZ): Int {
            val binHz = sampleRate.toDouble() / psd.size
            val mid = psd.size / 2 + (offsetHz / binHz).roundToInt()
            val half = maxOf(1, (widthHz / 2 / binHz).roundToInt())
            val peak = (mid - half..mid + half).filter { it in psd.indices }.maxOfOrNull { psd[it] } ?: return 0
            return (peak - noiseDb(psd)).roundToInt()
        }

        /**
         * The strongest [widthHz]-wide stretch of the usable middle of [psd]: its offset from the centre in Hz and its
         * level, then the quiet level (the lower quartile), all averaged over [widthHz] in dB. A broadcast station fills
         * the width; a one-bin spur of the receiver's own is averaged away.
         */
        fun widePeak(spectrum: FloatArray, sampleRate: Int, widthHz: Long): Triple<Long, Float, Float> {
            val binHz = sampleRate.toDouble() / spectrum.size
            // The receiver's own spike at the centre levelled to the noise beside it, as the waterfall does.
            val psd = spectrum.copyOf()
            val mid = psd.size / 2
            val guard = maxOf(1, (DC_GUARD_HZ / binHz).toInt())
            if (mid - guard - 1 >= 0 && mid + guard + 1 < psd.size) {
                val level = minOf(psd[mid - guard - 1], psd[mid + guard + 1])
                for (k in mid - guard..mid + guard) psd[k] = level
            }
            val w = maxOf(1, (widthHz / binHz).roundToInt())
            val from = (psd.size / 2 - (USABLE_HZ / binHz).toInt()).coerceAtLeast(0)
            val to = (psd.size / 2 + (USABLE_HZ / binHz).toInt()).coerceAtMost(psd.size - 1)
            var sum = 0f
            val means = FloatArray((to - from + 2 - w).coerceAtLeast(0)) { i ->
                if (i == 0) for (k in from until from + w) sum += psd[k] else sum += psd[from + i + w - 1] - psd[from + i - 1]
                sum / w
            }
            if (means.isEmpty()) return Triple(0L, 0f, 0f)
            val best = means.indices.maxBy { means[it] }
            val offset = ((from + best + (w - 1) / 2.0 - psd.size / 2) * binHz).toLong()
            return Triple(offset, means[best], means.sorted()[means.size / 4])
        }

        /**
         * Averaged power spectrum in dB of [count] unsigned 8-bit I/Q pairs from [iq], in
         * [n]-point Hann-windowed FFTs, FFT-shifted so DC sits at index n/2.
         */
        fun powerSpectrum(iq: ByteArray, count: Int, n: Int = 1024): FloatArray =
            Spectrum(n).apply { add(iq, count) }.result().psd

        /** The I/Q pairs of [iq] from pair [s] on, unsigned 8-bit to -1..1, Hann-windowed into [re] and [im]. */
        internal fun window(iq: ByteArray, s: Int, re: DoubleArray, im: DoubleArray) {
            val win = tables(re.size).win
            var b = 2 * s
            for (k in re.indices) {
                re[k] = ((iq[b++].toInt() and 0xff) - 127.5) * win[k]
                im[k] = ((iq[b++].toInt() and 0xff) - 127.5) * win[k]
            }
        }

        /**
         * [powerSpectrum], also kept in ~[GROUP_MS] steps of time ([Bursts.groups]) to see a
         * time-slot radio's bursts.
         */
        fun burstSpectrum(iq: ByteArray, count: Int, sampleRate: Int, n: Int = 1024): Bursts =
            Spectrum(n, sampleRate).apply { add(iq, count) }.result()

        /** [burstSpectrum] (without [sampleRate], [powerSpectrum]) worked out while the samples still come in: [add] after each read, then [result]. */
        internal class Spectrum(private val n: Int = 1024, private val sampleRate: Int = 0) {
            private val per = maxOf(1, (GROUP_MS / 1000 * sampleRate / n).roundToInt())
            private val acc = DoubleArray(n); private val part = DoubleArray(n)
            private val re = DoubleArray(n); private val im = DoubleArray(n)
            private val groups = ArrayList<FloatArray>()
            private var frames = 0; private var inGroup = 0
            private var s = 0

            private fun db(a: DoubleArray, frames: Int) = FloatArray(n) { k -> (10 * log10(a[(k + n / 2) % n] / maxOf(1, frames) + 1e-20)).toFloat() }

            /** Takes the whole frames not taken yet among the first [count] pairs of [iq]. */
            fun add(iq: ByteArray, count: Int) {
                while (s + n <= count) {
                    window(iq, s, re, im)
                    fft(re, im)
                    if (sampleRate == 0) for (k in 0 until n) acc[k] += re[k] * re[k] + im[k] * im[k]
                    else {
                        for (k in 0 until n) { val p = re[k] * re[k] + im[k] * im[k]; acc[k] += p; part[k] += p }
                        if (++inGroup == per) { groups += db(part, per); part.fill(0.0); inGroup = 0 }
                    }
                    frames++; s += n
                }
            }

            /** No groups without a sample rate. */
            fun result() = Bursts(db(acc, frames), groups.toTypedArray(), if (sampleRate == 0) 0.0 else per * n * 1000.0 / sampleRate)
        }

        /** What an [n]-point FFT needs, worked out once per size: twiddles, bit-reversed order, Hann window scaled for 8-bit samples. */
        private class Tables(n: Int) {
            val cos = DoubleArray(n / 2) { cos(-2 * PI * it / n) }
            val sin = DoubleArray(n / 2) { sin(-2 * PI * it / n) }
            val rev = IntArray(n) { if (it == 0) 0 else Integer.reverse(it) ushr (Integer.numberOfLeadingZeros(n) + 1) }
            val win = DoubleArray(n) { (0.5 - 0.5 * cos(2 * PI * it / (n - 1))) / 127.5 }
        }
        private val tables = java.util.concurrent.ConcurrentHashMap<Int, Tables>()
        private fun tables(n: Int) = tables.getOrPut(n) { Tables(n) }

        /** In-place FFT of a power of two, 4 or more: radix-4 passes, and a radix-2 one at the end when the size isn't a power of 4. */
        internal fun fft(re: DoubleArray, im: DoubleArray) {
            val n = re.size
            val t = tables(n); val cos = t.cos; val sin = t.sin; val rev = t.rev
            for (i in 1 until n) {
                val j = rev[i]
                if (i < j) { var x = re[i]; re[i] = re[j]; re[j] = x; x = im[i]; im[i] = im[j]; im[j] = x }
            }
            // The first pass turns by quarters only: nothing to multiply.
            for (i in 0 until n step 4) {
                val ar = re[i] + re[i + 1]; val br = re[i] - re[i + 1]; val cr = re[i + 2] + re[i + 3]; val dr = re[i + 2] - re[i + 3]
                val ai = im[i] + im[i + 1]; val bi = im[i] - im[i + 1]; val ci = im[i + 2] + im[i + 3]; val di = im[i + 2] - im[i + 3]
                re[i] = ar + cr; im[i] = ai + ci; re[i + 2] = ar - cr; im[i + 2] = ai - ci
                re[i + 1] = br + di; im[i + 1] = bi - dr; re[i + 3] = br - di; im[i + 3] = bi + dr
            }
            var q = 4
            while (4 * q <= n) {
                for (k in 0 until q) {
                    val s = k * (n / (4 * q))
                    val w1r = cos[2 * s]; val w1i = sin[2 * s]; val w2r = cos[s]; val w2i = sin[s]
                    val w3r = w1r * w2r - w1i * w2i; val w3i = w1r * w2i + w1i * w2r
                    for (a in k until n step 4 * q) {
                        val b = a + q; val c = b + q; val d = c + q
                        val br = re[b] * w1r - im[b] * w1i; val bi = re[b] * w1i + im[b] * w1r
                        val cr = re[c] * w2r - im[c] * w2i; val ci = re[c] * w2i + im[c] * w2r
                        val dr = re[d] * w3r - im[d] * w3i; val di = re[d] * w3i + im[d] * w3r
                        val pr = re[a] + br; val pi = im[a] + bi; val mr = re[a] - br; val mi = im[a] - bi
                        val sr = cr + dr; val si = ci + di; val tr = cr - dr; val ti = ci - di
                        re[a] = pr + sr; im[a] = pi + si; re[c] = pr - sr; im[c] = pi - si
                        re[b] = mr + ti; im[b] = mi - tr; re[d] = mr - ti; im[d] = mi + tr
                    }
                }
                q *= 4
            }
            if (q < n) for (a in 0 until q) {
                val b = a + q
                val br = re[b] * cos[a] - im[b] * sin[a]; val bi = re[b] * sin[a] + im[b] * cos[a]
                re[b] = re[a] - br; im[b] = im[a] - bi; re[a] += br; im[a] += bi
            }
        }
    }
}
