package com.rfsentinel.app.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * P25 Phase 1 control channel, first stage: the RTL-SDR's raw I/Q to dibits.
 *
 * Picks the 12.5 kHz channel [offsetHz] from the tuned centre (mix, integrate-and-dump to 48 kS/s) and turns it into
 * symbols two ways ([mod]):
 * - C4FM: low-pass, FM discriminator, a symbol-long average (the integrate-and-dump C4FM's transmit filter is built for).
 * - LSM / CQPSK (simulcast sites): a filter matched to the pulse those sites send ([PULSE]), then each sample times the
 *   conjugate of the one a symbol before. The same ±45° / ±135° steps C4FM makes by frequency, but taken from two points
 *   a symbol apart, so the amplitude dips between LSM symbols (where an FM discriminator's phase jumps) don't break it.
 *   Kept as a complex product, not an angle: a symbol caught in a fade then weighs little in the soft decoding, and
 *   noise can't wrap ±135° round to the other side.
 * Each finds the frame sync (0x5575F5FF77FF, 24 symbols of ±3); the sync gives the symbol timing, the level of ±3
 * and how far off centre the channel is, and the [FRAME_DIBITS] dibits after it are sliced and handed to [onFrame]
 * (status symbols still in: the frame decoder takes them out). While [onFrame] runs, [soft] holds that frame's bits for
 * soft decoding and [lsmFrame] says which path found it.
 * A slow frequency loop keeps the channel centred while the dongle's crystal drifts.
 *
 * [frameDibits] longer than the default takes in a whole voice frame ([P25Voice]). With [onPdu] set, a frame whose NID
 * says data packet goes on being collected to [P25Pdu.PDU_DIBITS] and is handed there too (after [onFrame] had its start). Pure (no Android): unit-tested on
 * a synthetic signal.
 */
class P25Demod(offsetHz: Double, private val frameDibits: Int = FRAME_DIBITS, val mod: Mod = Mod.C4FM,
               private val onFrame: (IntArray) -> Unit) {

    /** Which demodulator(s) run: [BOTH] while it isn't known yet (a frame then comes from one path, or once from each). */
    enum class Mod { C4FM, LSM, BOTH }

    /** Where the channel is, from the tuned centre; the frequency loop moves it while it tracks. */
    var offsetHz = offsetHz; private set
    /** Frame syncs found so far (both paths). */
    val syncs get() = (fm?.syncs ?: 0) + (lsm?.syncs ?: 0)
    /** During [onFrame]: two values a dibit, its high bit then its low one: above 0 for a 0 bit, further from 0 the surer. */
    var soft = DoubleArray(0); private set
    /** During [onFrame]: true when the LSM path found it. */
    var lsmFrame = false; private set

    // Mixer: a phasor turned each input sample.
    private var pr = 1.0; private var pi = 0.0
    private var stepR = 1.0; private var stepI = 0.0
    private fun setStep() { val w = -2 * PI * offsetHz / SAMPLE_RATE; stepR = cos(w); stepI = sin(w) }
    init { setStep() }

    // Integrate-and-dump to 48 kS/s.
    private var accR = 0.0; private var accI = 0.0; private var accN = 0

    // Channel low-pass at 48 kS/s (C4FM).
    private val firR = DoubleArray(TAPS.size); private val firI = DoubleArray(TAPS.size); private var firAt = 0

    // Discriminator and frequency loop: C4FM's when it runs, else LSM's.
    private var lastR = 0.0; private var lastI = 0.0
    private var afcSum = 0.0; private var afcR = 0.0; private var afcI = 0.0; private var afcN = 0

    // C4FM symbol filter: a symbol-long moving average.
    private val box = DoubleArray(SPS); private var boxAt = 0; private var boxSum = 0.0

    // LSM: matched filter and the last symbol's worth of its output.
    private val pulseR = DoubleArray(PULSE.size); private val pulseI = DoubleArray(PULSE.size); private var pulseAt = 0
    private val backR = DoubleArray(SPS); private val backI = DoubleArray(SPS); private var backAt = 0

    private val fm = if (mod != Mod.LSM) Symbols(false) else null
    private val lsm = if (mod != Mod.C4FM) Symbols(true) else null

    /** Unsigned 8-bit I/Q as the dongle delivers it: [count] complex samples from [buf]. */
    fun feed(buf: ByteArray, count: Int) {
        var k = 0
        for (s in 0 until count) {
            val i = (buf[k++].toInt() and 0xff) - 127.5
            val q = (buf[k++].toInt() and 0xff) - 127.5
            accR += i * pr - q * pi
            accI += i * pi + q * pr
            val nr = pr * stepR - pi * stepI
            pi = pr * stepI + pi * stepR; pr = nr
            if (++accN == DECIM) {
                accN = 0
                channelSample(accR, accI)
                accR = 0.0; accI = 0.0
                // Keeps the phasor on the unit circle (rounding drifts it).
                val m = 1.5 - 0.5 * (pr * pr + pi * pi); pr *= m; pi *= m
            }
        }
    }

    /** One sample of the channel already mixed down and at [CHANNEL_RATE], as [P25Record] saves it. */
    fun feedChannel(r: Double, i: Double) = channelSample(r, i)

    private fun channelSample(r: Double, i: Double) {
        if (fm != null) {
            firR[firAt] = r; firI[firAt] = i
            var yr = 0.0; var yi = 0.0; var j = firAt
            for (t in TAPS) { yr += t * firR[j]; yi += t * firI[j]; if (--j < 0) j = TAPS.size - 1 }
            if (++firAt == TAPS.size) firAt = 0
            // FM discriminator: the phase step between samples, in Hz.
            val hz = atan2(yi * lastR - yr * lastI, yr * lastR + yi * lastI) * CHANNEL_RATE / (2 * PI)
            lastR = yr; lastI = yi
            afcSum += hz.coerceIn(-3000.0, 3000.0)
            if (++afcN == AFC_SAMPLES) centre(afcSum / afcN)
            boxSum += hz - box[boxAt]; box[boxAt] = hz; if (++boxAt == SPS) boxAt = 0
            fm.add(boxSum / SPS, 0.0)
        }
        if (lsm != null) {
            pulseR[pulseAt] = r; pulseI[pulseAt] = i
            var zr = 0.0; var zi = 0.0; var j = pulseAt
            for (t in PULSE) { zr += t * pulseR[j]; zi += t * pulseI[j]; if (--j < 0) j = PULSE.size - 1 }
            if (++pulseAt == PULSE.size) pulseAt = 0
            val br = backR[backAt]; val bi = backI[backAt]
            if (fm == null) {
                // The mean step between samples, each by its strength: fades don't pull the loop, and one angle a turn.
                afcR += zr * lastR + zi * lastI; afcI += zi * lastR - zr * lastI
                lastR = zr; lastI = zi
                if (++afcN == AFC_SAMPLES) centre(atan2(afcI, afcR) * CHANNEL_RATE / (2 * PI))
            }
            backR[backAt] = zr; backI[backAt] = zi; if (++backAt == SPS) backAt = 0
            lsm.add(zr * br + zi * bi, zi * br - zr * bi)
        }
    }

    /** C4FM and LSM both average to zero over random data: what's left, [hz], is the channel being off centre. */
    private fun centre(hz: Double) {
        offsetHz += AFC_GAIN * hz
        afcSum = 0.0; afcR = 0.0; afcI = 0.0; afcN = 0
        setStep()
    }

    /** Data packets ([P25Pdu]): the whole frame and its symbol values, from the demodulator's thread. */
    var onPdu: ((IntArray, DoubleArray) -> Unit)? = null

    /**
     * A frame being collected. C4FM: a symbol is (value - [x]) / [y], the DC offset and the level of ±3. LSM: its product
     * is turned back by the sync's own turn, ([x], [y]) that turn's conjugate over the sync's strength.
     */
    private class Collect(val start: Long, val isLsm: Boolean, val x: Double, val y: Double, size: Int) {
        val dibits = IntArray(size); val soft = DoubleArray(2 * size); var got = 0; var handed = false
        fun put(a: Double, b: Double) {
            val high: Double; val low: Double
            if (isLsm) { high = a * y + b * x; low = a * x - b * y } // ±45°, ±135°: a bit on each axis
            else { val v = (a - x) / y; high = v.coerceIn(-SURE, SURE); low = (2.0 / 3 - abs(v)).coerceIn(-SURE, SURE) }
            soft[2 * got] = high; soft[2 * got + 1] = low
            dibits[got++] = (if (high < 0) 2 else 0) or (if (low < 0) 1 else 0)
        }
    }

    /** One demodulator's symbols at [CHANNEL_RATE]: sync search, timing and slicing. */
    private inner class Symbols(private val isLsm: Boolean) {
        var syncs = 0
        // C4FM: the frequency, in Hz, in [a]. LSM: the product ([a], [b]) and its size [m].
        private val a = DoubleArray(HIST); private val b = DoubleArray(HIST); private val m = DoubleArray(HIST); private var n = 0L
        private val collecting = ArrayList<Collect>()
        private var lastSync = Long.MIN_VALUE / 2
        private var best = 0.0; private var bestAt = -1L

        private fun slot(at: Long) = (at and (HIST - 1L)).toInt()
        private fun put(c: Collect, at: Long) { val k = slot(at); c.put(a[k], b[k]) }

        fun add(x: Double, y: Double) {
            val now = slot(n)
            a[now] = x; b[now] = y; if (isLsm) m[now] = sqrt(x * x + y * y)
            // Dibits for the frames being collected: one every SPS samples after their sync.
            if (collecting.isNotEmpty()) {
                val it = collecting.iterator()
                while (it.hasNext()) {
                    val c = it.next()
                    if ((n - c.start) % SPS != 0L) continue
                    c.put(x, y)
                    if (c.got == frameDibits && !c.handed) {
                        c.handed = true; hand(c)
                        if (c.dibits.size == frameDibits || !P25Pdu.isPdu(c.dibits)) { it.remove(); continue }
                    }
                    if (c.got == c.dibits.size) { it.remove(); onPdu?.invoke(c.dibits, c.soft) }
                }
            }
            // Sync search: the last 24 symbols against the pattern, normalized.
            if (n >= SYNC.size * SPS) {
                val corr = if (isLsm) lsmSync(n) else fmSync(n)
                if (corr > best) { best = corr; bestAt = n }
                // The peak is past: that sample is the sync's last symbol.
                if (bestAt >= 0 && n - bestAt >= PEAK) {
                    if (bestAt - lastSync > SYNC.size * SPS) found(bestAt)
                    best = 0.0; bestAt = -1
                }
                if (due.isNotEmpty() && n >= due.first() + PEAK + COAST) coast(due.removeFirst())
            }
            n++
        }

        /** Where the sync after each voice frame should end: they come back to back. */
        private val due = ArrayDeque<Long>()
        /** No sync was found near [at], where one should end: a weaker one there will do, the NID after it is checked anyway. */
        private fun coast(at: Long) {
            if (lastSync >= at - 2 * COAST) return
            var most = 0.0; var where = -1L
            for (t in at - COAST..at + COAST) { val c = lsmSync(t, COAST_SYNC); if (c > most) { most = c; where = t } }
            if (where >= 0) found(where)
        }

        /** How well the 24 symbols ending at [end] match the sync, 0 when not enough. */
        private fun fmSync(end: Long): Double {
            var dot = 0.0; var energy = 0.0; var k = slot(end - (SYNC.size - 1) * SPS)
            for (s in SYNC) { val x = a[k]; dot += x * s; energy += x * x; k = (k + SPS) and (HIST - 1) }
            val corr = if (energy > 0) dot / sqrt(energy * SYNC_ENERGY) else 0.0
            return if (corr > SYNC_CORR) corr else 0.0
        }

        private var turnR = 0.0; private var turnI = 0.0; private var size = 0.0
        /**
         * The same for LSM, whatever the turn the channel being off centre adds to each symbol: the products with the sync's
         * own steps taken off add up ([turnR], [turnI]) to nearly the sum of their sizes ([size]). A turn past ±90°
         * (±1200 Hz) isn't one: a bare carrier would pass for a sync there.
         */
        private fun lsmSync(end: Long, least: Double = LSM_SYNC): Double {
            var pr = 0.0; var pi = 0.0; var mr = 0.0; var mi = 0.0; size = 0.0
            var k = slot(end - (SYNC.size - 1) * SPS)
            for (s in SYNC) { if (s > 0) { pr += a[k]; pi += b[k] } else { mr += a[k]; mi += b[k] }; size += m[k]; k = (k + SPS) and (HIST - 1) }
            // The +135° ones turned by -135° and the -135° ones by +135°.
            turnR = HALF_ROOT * (pi - pr - mr - mi); turnI = HALF_ROOT * (mr - mi - pr - pi)
            if (turnR <= 0) return 0.0
            val sum = turnR * turnR + turnI * turnI
            return if (sum > least * least * size * size) sqrt(sum) / size else 0.0
        }

        private fun hand(c: Collect) {
            val long = c.dibits.size > frameDibits
            soft = if (long) c.soft.copyOf(2 * frameDibits) else c.soft; lsmFrame = isLsm
            onFrame(if (long) c.dibits.copyOf(frameDibits) else c.dibits)
        }

        private fun found(end: Long) {
            lastSync = end
            if (isLsm && frameDibits == P25Voice.LDU_DIBITS) due.addLast(end + (SYNC.size + frameDibits) * SPS)
            val x: Double; val y: Double
            if (isLsm) {
                lsmSync(end, 0.0)
                val scale = SYNC.size / (hypot(turnR, turnI) * size)
                x = turnR * scale; y = -turnI * scale
            } else {
                var plus = 0.0; var minus = 0.0; var np = 0; var nm = 0
                for (s in SYNC.indices) {
                    val v = a[slot(end - (SYNC.size - 1 - s) * SPS)]
                    if (SYNC[s] > 0) { plus += v; np++ } else { minus += v; nm++ }
                }
                val hi = plus / np; val lo = minus / nm
                x = (hi + lo) / 2; y = (hi - lo) / 2
                if (y <= 0) return
            }
            syncs++
            val c = Collect(end, isLsm, x, y, if (onPdu != null) maxOf(frameDibits, P25Pdu.PDU_DIBITS) else frameDibits)
            // Samples already past since the sync's end: catch up those dibits from the history.
            var t = end + SPS
            while (t <= n && c.got < frameDibits) { put(c, t); t += SPS }
            collecting += c
        }
    }

    companion object {
        /** RTL-SDR sample rate for P25: 40 × 48 kS/s, so 10 samples a symbol after decimation. */
        const val SAMPLE_RATE = 1_920_000
        const val DECIM = 40
        const val CHANNEL_RATE = SAMPLE_RATE / DECIM
        const val SYMBOL_RATE = 4_800
        const val SPS = CHANNEL_RATE / SYMBOL_RATE
        /** Dibits kept after a sync: NID and up to three trellis blocks, status symbols included. */
        const val FRAME_DIBITS = 340
        /** Samples of symbols kept: a power of two, past a sync's 240. */
        private const val HIST = 512
        /** Low enough for frames at the edge of range: a false sync is thrown out by the NID's BCH check after it. */
        private const val SYNC_CORR = 0.75
        private const val LSM_SYNC = 0.7
        /** The same where a voice frame's sync is due, give or take [COAST] samples. */
        private const val COAST_SYNC = 0.5
        private const val COAST = 5
        /** Samples a sync waits for a better one: half a sync, so noise just before a faded one doesn't take its place. */
        private const val PEAK = 120
        /** A C4FM bit counts for no more than a clean ±1's: past that a value is a discriminator click, not a surer bit. */
        private const val SURE = 1.0 / 3
        private val HALF_ROOT = sqrt(0.5)
        private const val AFC_SAMPLES = 4_800      // 0.1 s
        private const val AFC_GAIN = 0.3

        /** Frame sync 0x5575F5FF77FF as symbols: dibit 01 is +3, 11 is -3. */
        val SYNC: IntArray = run {
            val bits = 0x5575F5FF77FFL
            IntArray(24) { k -> if (((bits shr (46 - 2 * k)) and 3L) == 1L) 3 else -3 }
        }
        private val SYNC_ENERGY = SYNC.sumOf { it * it }.toDouble()

        /** Symbol (scaled so ±3 is ±1) to dibit: +3 → 01, +1 → 00, -1 → 10, -3 → 11. */
        fun slice(x: Double): Int = when {
            x >= 2.0 / 3 -> 1
            x >= 0 -> 0
            x >= -2.0 / 3 -> 2
            else -> 3
        }

        /** Channel low-pass at 48 kS/s: windowed sinc, cut at [cutHz]. */
        internal fun lowPass(cutHz: Double): DoubleArray {
            val len = 31; val fc = cutHz / CHANNEL_RATE
            val t = DoubleArray(len) { k ->
                val x = k - (len - 1) / 2.0
                val sinc = if (x == 0.0) 2 * fc else sin(2 * PI * fc * x) / (PI * x)
                sinc * (0.54 - 0.46 * cos(2 * PI * k / (len - 1)))
            }
            val sum = t.sum(); return DoubleArray(len) { t[it] / sum }
        }
        private val TAPS = lowPass(6_250.0)

        /**
         * LSM's receive filter at 48 kS/s: a raised cosine in time, 1.4 symbols wide, matched to the pulse measured on real
         * simulcast sites (0.65 of its peak 0.3 symbols out, 0.3 at 0.5, nothing past 0.8). The narrow root-raised-cosine a
         * textbook CQPSK receiver has cut their sides off: a third more bit errors, for six times the work.
         */
        internal val PULSE = DoubleArray(13) { 0.5 + 0.5 * cos(PI * (it - 6) / 7) }.let { p -> val sum = p.sum(); DoubleArray(p.size) { p[it] / sum } }
    }
}
