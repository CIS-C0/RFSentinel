package com.rfsentinel.app.usb

import com.rfsentinel.app.sdr.RawSignatures
import com.rfsentinel.app.sdr.SdrWaterfall
import kotlin.math.log10

/*
 * Raw 2.4 GHz spectrum from an AR9271: the chip's own spectral scan (an FFT of the air every few microseconds, whatever
 * is sending), as Linux ath9k reads it. Receive only. The pure parts - registers, report parsing, one dwell's spectrum;
 * [Ar9271Monitor] does the USB. After ath9k's common-spectral.c / common-spectral.h, ar9002_phy.c
 * (ar9002_hw_spectral_scan_config, _trigger) and hw.c (ath9k_hw_enable_rxfilter), ISC licence.
 */
internal object Ar9271Spectral {

    // ---- registers ----

    const val RADAR_0 = 0x9954; const val FFT_ENA = 0x80000000.toInt()
    const val SCAN = 0x9910; const val ENABLE = 0x1; const val ACTIVE = 0x2
    /** FFT period (bits 4-7), period (8-15), count (16-27, 0 = until stopped). */
    const val CONFIG_MASK = 0x0FFFFFF0
    /**
     * FFT period 2 as ath9k_htc, short repeat, reports as PHY errors. Period 0x40 where ath9k_htc has 0x12: it sends 8
     * reports and stops, this runs for a whole dwell, and every report is a USB packet.
     */
    const val CONFIG = 0x40000000 or 0x10000000 or (0x40 shl 8) or (0x02 shl 4)
    const val PHY_ERR = 0x810c; const val PHY_ERR_BITS = 0x20 or 0x00020000 or 0x02000000 // radar, OFDM timing, CCK timing
    const val RXCFG = 0x0034; const val RXCFG_ZLFDMA = 0x10

    /** On, in Linux's order: let the reports through, set the scan up, start it. [rmw]: (register, set, clear). */
    fun start(rmw: (Int, Int, Int) -> Unit) {
        rmw(PHY_ERR, PHY_ERR_BITS, 0); rmw(RXCFG, RXCFG_ZLFDMA, 0)
        rmw(RADAR_0, FFT_ENA, 0)
        rmw(SCAN, ENABLE, 0)
        rmw(SCAN, CONFIG, CONFIG_MASK and CONFIG.inv())
        rmw(SCAN, ACTIVE, 0)
    }

    /** Off. Linux clears only ENABLE and resets the chip at the next channel; the hops here don't, so all of it is undone. */
    fun stop(rmw: (Int, Int, Int) -> Unit) {
        rmw(SCAN, 0, ENABLE or ACTIVE)
        rmw(RADAR_0, 0, FFT_ENA)
        rmw(PHY_ERR, 0, PHY_ERR_BITS); rmw(RXCFG, 0, RXCFG_ZLFDMA)
    }

    // ---- reports: | 56 bins | max magnitude, max index, weight (3) | exponent (1) | radar info (3) | ----

    const val BINS = 56
    private const val SAMPLE = BINS + 4
    private const val RADAR_INFO = 3
    private const val REPORT = SAMPLE + RADAR_INFO
    private const val SPECTRAL_BIT = 0x10
    private const val DC = BINS / 2
    const val BIN_HZ = 312_500.0

    /** RX status says a spectral report: radar, false radar or spectral PHY error, or a bad checksum at a report's length. */
    fun isReport(status: Int, phyErr: Int, len: Int) =
        if (status and 0x02 != 0) phyErr == 5 || phyErr == 36 || phyErr == 38
        else status and 0x01 != 0 && len in REPORT - 1..REPORT + 2

    /** Each good FFT in the report at [from] (ath_cmn_process_fft): magnitudes in [out], lowest frequency first. Returns how many. */
    fun samples(b: ByteArray, from: Int, len: Int, out: (FloatArray) -> Unit): Int {
        if (len < REPORT - 1 || b[from + len - 1].toInt() and SPECTRAL_BIT == 0) return 0
        val n = len - RADAR_INFO
        if (len <= REPORT + 2) {
            val s = ByteArray(SAMPLE)
            // The MAC can lose the first byte and add one after bins 30 and 31 (ath_cmn_copy_fft_frame).
            when (n - SAMPLE) {
                -1 -> b.copyInto(s, 1, from, from + SAMPLE - 1)
                0 -> b.copyInto(s, 0, from, from + SAMPLE)
                1 -> { b.copyInto(s, 1, from, from + 30); s[31] = b[from + 31]; b.copyInto(s, 32, from + 33, from + 33 + SAMPLE - 32) }
                else -> { b.copyInto(s, 0, from, from + 30); s[30] = b[from + 31]; b.copyInto(s, 31, from + 33, from + 33 + SAMPLE - 31) }
            }
            return if (sample(s, 0)?.also(out) != null) 1 else 0
        }
        // Several in one report: step over the good ones, look byte by byte after a broken one.
        var i = from; var found = 0
        while (i + SAMPLE <= from + n) {
            val s = sample(b, i)
            if (s != null) { out(s); found++; i += SAMPLE } else i++
        }
        return found
    }

    /** One FFT, or null when its own summary (largest bin, where) doesn't match its bins. */
    private fun sample(b: ByteArray, at: Int): FloatArray? {
        fun u8(i: Int) = b[at + i].toInt() and 0xff
        val max = (u8(BINS) shr 6) or (u8(BINS + 1) shl 2) or ((u8(BINS + 2) and 0x03) shl 10)
        // 6-bit two's complement, counted from the middle.
        val where = (((u8(BINS + 2) shr 2) shl 26 shr 26) + DC).let { if (it in 0 until BINS) it else 0 }
        val exp = u8(BINS + 3) and 0x0f
        if (u8(where) and 0xf8 != (max shr exp) and 0xf8) return null
        // Also when the largest is the centre, where Linux skips this: else a search through junk stops 2 bytes too early.
        if ((0 until BINS).any { it != DC && u8(it) > max shr exp }) return null
        val out = FloatArray(BINS) { (u8(it) shl exp).toFloat() }
        out[DC] = (out[DC - 1] + out[DC + 1]) / 2 // blind at the centre
        return if (out.all { it == 0f }) null else out
    }

    // ---- a dwell ----

    /** 2404.5 to 2479.5 MHz in five 15 MHz slices, away from the channel filter's edges: (WiFi channel, slice). */
    val LOOKS = listOf(1, 4, 7, 10, 13).map { it to (2407 + 5 * it).let { mhz -> Mt7921Iq.Look(mhz, mhz - 7.5, mhz + 7.5) } }

    /** Two bins a cell, what [Mt7921Iq]'s burst checks are made for (about half a MHz). */
    private const val CELL_HZ = 2 * BIN_HZ
    /** Span of the cells: bin 28 is the centre frequency. */
    private const val SPAN_HZ = 57 * BIN_HZ
    private const val ON_DB = 12f
    private const val MAX_SAMPLES = 4000

    /** One dwell on a channel: FFTs in; peak and steady spectrum, bursts and wide blocks out, as [Mt7921Iq.Dwell]. */
    class Dwell(val look: Mt7921Iq.Look, private val startMs: Long, private val lengthMs: Long) {
        private val acc = Array(Mt7921Iq.SLICES) { DoubleArray(BINS) }
        private val logs = Array(Mt7921Iq.SLICES) { DoubleArray(BINS) }
        private val counts = IntArray(Mt7921Iq.SLICES)
        private val cells = ArrayList<FloatArray>()
        val samples get() = cells.size

        /** One FFT's magnitudes; [dbm]: the signal reading that came with it, for all its bins together. */
        fun add(mag: FloatArray, dbm: Int, now: Long) {
            if (cells.size >= MAX_SAMPLES) return
            val pw = DoubleArray(BINS) { maxOf(mag[it], 0.5f).toDouble().let { m -> m * m } }
            val total = pw.sum()
            val slice = (((now - startMs) * Mt7921Iq.SLICES) / lengthMs).toInt().coerceIn(0, Mt7921Iq.SLICES - 1)
            for (k in 0 until BINS) {
                val p = pw[k] / total
                val db = dbm + 10 * log10(p)
                acc[slice][k] += Math.pow(10.0, db / 10); logs[slice][k] += db
            }
            counts[slice]++
            val c = FloatArray(BINS / 2) { (10 * log10((pw[2 * it] + pw[2 * it + 1]) / 2)).toFloat() }
            val noise = c.sorted()[c.size / 5]
            cells += FloatArray(c.size) { c[it] - noise }
        }

        // shortcut: samples are taken as evenly spaced, though the chip skips some during a WiFi frame. Use the reports' own
        // timestamps if real recordings show holds that are too long or short.
        fun bursts(ms: Long) = Mt7921Iq.bursts(cells, look, ms, SPAN_HZ.toInt(), ON_DB, CELL_HZ)
        fun wide() = Mt7921Iq.wide(cells, look, SPAN_HZ.toInt(), CELL_HZ)

        /** Peak and steady slices, or null with nothing received. */
        fun finish(): Pair<SdrWaterfall.Segment, SdrWaterfall.Segment?>? {
            val got = counts.indices.filter { counts[it] > 0 }
            if (got.isEmpty()) return null
            fun seg(v: (Int) -> Float): SdrWaterfall.Segment {
                val from = DC - 24; val start = (look.fromMhz * 1e6).toLong()
                return SdrWaterfall.Segment(start, start + (48 * BIN_HZ).toLong(), FloatArray(48) { v(from + it) }, "2.4 GHz")
            }
            return seg { k -> got.maxOf { 10 * log10(acc[it][k] / counts[it]) }.toFloat() } to
                if (got.size < 2) null else seg { k -> got.minOf { logs[it][k] / counts[it] }.toFloat() }
        }
    }

    /** One adapter's raw-signal schedule and sweep in progress. */
    class Sweep {
        val watch = RawSignatures.Watch("USB WiFi adapter (AR9271)")
        var on = true
        var dwell: Dwell? = null; var since = 0L; var look = 0; var hops = 0
        val peaks = ArrayList<SdrWaterfall.Segment>(); val steadies = ArrayList<SdrWaterfall.Segment>()
        val bursts = ArrayList<Mt7921Iq.Burst>(); val wide = ArrayList<Long>()
        var dwells = 0; var sweeps = 0L; var found = 0; var reports = 0L; var bad = 0L; var emptyRun = 0; var samples = 0L
        fun summary() = if (dwells == 0) "" else ", raw: $sweeps sweeps, $dwells dwells, $samples samples from $reports reports, $bad unreadable, $found matches"
    }
    const val DWELL_MS = 120L
    /** One dwell every so many WiFi hops: a sweep in about 12 s, a sixth of the time; quicker after a possible slow hopper. */
    const val EVERY_HOPS = 4
    const val FOLLOW_HOPS = 1
    /** Fewer FFTs than this in a dwell is no spectrum; this many such dwells in a row and raw signals go off for the session. */
    const val MIN_SAMPLES = 20
    const val MAX_EMPTY = 5
}
