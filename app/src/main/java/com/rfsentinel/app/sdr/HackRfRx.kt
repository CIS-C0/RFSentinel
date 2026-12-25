package com.rfsentinel.app.sdr

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * What sits between a HackRF's raw samples and the decoders, apart from USB ([HackRf]): the gain, and signed 8-bit I/Q
 * (at twice the rate when [halved]) turned into the RTL-SDR's unsigned I/Q.
 *
 * The app's gains are an RTL-SDR's: 29.7 dB there comes on top of a fixed 16 dB and lifts the band's noise to about one ADC
 * step. The same number on a HackRF leaves everything under some -65 dBm inside one step of its 8-bit ADC: nothing to decode. So
 * the gain is steered by what the ADC sees: up until the noise covers a few steps, down when the band is near full
 * scale or clips. In between nothing moves, so it settles. Each [BAND_HZ] keeps its own gain: when a strong channel set it for
 * 25 MHz around, the quiet stretch after it was heard 7 dB worse (beside one 55 dB over the noise), on every scan.
 *
 * The RF amplifier is never turned on here: it takes the antenna's full power before any filter, so a strong transmitter
 * nearby overloads it, and one next to the antenna can destroy it, faster than samples could show it. [manual] only.
 */
internal class HackRfRx(private val log: (String) -> Unit, private val manual: () -> Gains? = { null }, private val now: () -> Long = System::nanoTime,
                        private val set: (Gains) -> Boolean) {

    /** [lna] 0-40 dB in steps of 8, [vga] 0-62 dB in steps of 2, [amp] the RF amplifier (about 11 dB). */
    data class Gains(val lna: Int, val vga: Int, val amp: Boolean = false) {
        val db get() = lna + vga + if (amp) 11 else 0
        override fun toString() = "LNA $lna, VGA $vga, RF amp ${if (amp) "on" else "off"}"
    }

    /** [base]: LNA + VGA at the app's usual gain request. After clipping it stays at or under [ceiling] for [ceilingLeft] more bytes, or until
     *  [ceilingEnd]: a scan measures so little of each band that the bytes alone took the better part of an hour. */
    private class Band(val name: String) { var base = START_DB; var ceiling = Int.MAX_VALUE; var ceilingLeft = 0L; var ceilingEnd = 0L }

    /** The radio runs at twice the wanted rate. */
    @Volatile var halved = false
    /** Raw bytes a second. */
    @Volatile var rawRate = 0
    /** Raw bytes queued in USB reads: they still hold the old gain after a change. */
    @Volatile var queued = 0
    /** The gain in the radio; null before the first, or when it wasn't taken. */
    var gains: Gains? = null; private set

    private val bands = java.util.TreeMap<Long, Band>()
    private var band = Band("no band")
    /** The caller's wish against the usual gain, in dB: less when it saw clipping, more for faint signals. */
    private var wish = 0
    private var skip = 0L
    private var first = true
    private var deafLogged = false
    private var changes = 0
    // The window being measured.
    private var sumI = 0L; private var sumQ = 0L; private var squares = 0L; private var clips = 0L; private var top = 0; private var count = 0L
    /** The last window, for the log. */
    private var level = "not measured yet"

    @Synchronized fun request(tenthsDb: Int) {
        wish = ((tenthsDb - USUAL_TENTHS) / 10.0).roundToInt().coerceIn(-20, 10)
        apply()
    }

    @Synchronized fun tuned(hz: Long) {
        val key = hz / BAND_HZ
        band = bands.getOrPut(key) {
            // New: from the nearest known gain, a scan's start as good as any.
            val near = listOfNotNull(bands.floorEntry(key), bands.ceilingEntry(key)).minByOrNull { abs(it.key - key) }?.takeIf { abs(it.key - key) <= NEAR }
            Band("${hz / 100_000_000}xx MHz").apply { if (near != null) base = near.value.base }
        }
        apply(quiet = true) // a sweep changes bands all the time
        restart()
    }

    /** What is on its way was sampled before: don't measure it. */
    @Synchronized fun restart() { skip = SETTLE + queued.toLong(); first = true; clear() }

    private fun clear() { sumI = 0; sumQ = 0; squares = 0; clips = 0; top = 0; count = 0 }

    private fun apply(quiet: Boolean = false) {
        val g = manual() ?: split(band.base + wish)
        if (g == gains) return
        val ok = set(g)
        gains = if (ok) g else null
        if (!ok || !quiet && ++changes <= MAX_LOGGED) log("HackRF gain: ${band.name}, $g${if (manual() != null) " (manual)" else ""}, ADC $level${if (ok) "" else " - not taken"}")
        skip = SETTLE + queued.toLong(); clear()
    }

    /** [n] raw bytes into [dst] from [at], as unsigned I/Q at the wanted rate; the bytes written. */
    fun process(raw: ByteArray, n: Int, dst: ByteArray, at: Int = 0): Int {
        measure(raw, n)
        if (halved) return halve(raw, n, dst, at)
        for (k in 0 until n) dst[at + k] = (raw[k].toInt() xor 0x80).toByte()
        return n
    }

    @Synchronized private fun measure(raw: ByteArray, n: Int) {
        if (skip > 0) { skip -= n; return }
        var i = 0L; var q = 0L; var sq = 0L; var c = 0; var t = top
        for (k in 0 until n / 2 * 2 step 2) {
            val x = raw[k].toInt(); val y = raw[k + 1].toInt()
            i += x; q += y; sq += x * x + y * y
            if (x == 127 || x == -128) c++
            if (y == 127 || y == -128) c++
            t = maxOf(t, abs(x), abs(y))
        }
        sumI += i; sumQ += q; squares += sq; clips += c; top = t; count += n / 2
        // After a retune at once, so a short look runs at one gain; then every [WINDOW_S], too slow to disturb a decoder.
        if (first || count * 2 >= rawRate * WINDOW_S) { first = false; steer() }
    }

    private fun steer() {
        if (count == 0L) return
        val dcI = sumI.toDouble() / count; val dcQ = sumQ.toDouble() / count
        val rms = sqrt(((squares.toDouble() / count - dcI * dcI - dcQ * dcQ) / 2).coerceAtLeast(0.0))
        val clipped = clips / (2.0 * count)
        level = "level %.1f of 128, peak %d, %.2f%% clipped, DC %.0f/%.0f".format(java.util.Locale.US, rms, top, clipped * 100, dcI, dcQ)
        if (band.ceilingLeft > 0 && now() < band.ceilingEnd) band.ceilingLeft -= count * 2 else band.ceiling = Int.MAX_VALUE
        clear()
        val k = 10.0.pow(wish / 20.0)
        val high = minOf(HIGH, HIGH * k)
        val change = when {
            rms > high -> -ceil(20 * log10(rms / (high * DOWN_TO))).toInt()
            clipped > CLIP_LIMIT -> { band.ceiling = band.base - CLIP_STEP_DB; band.ceilingLeft = (rawRate * CEILING_S).toLong(); band.ceilingEnd = now() + CEILING_NS; -CLIP_STEP_DB }
            rms < LOW * k -> minOf(MAX_UP_DB, ceil(20 * log10(AIM * k / rms.coerceAtLeast(ADC_DEAD))).toInt().coerceAtLeast(0))
            else -> 0
        }
        band.base = minOf(band.base + change, band.ceiling).coerceIn(-wish, MAX_DB - wish)
        if (change > 0 && band.base + wish >= MAX_DB && gains?.let { it.lna + it.vga >= MAX_DB } == true && !deafLogged) {
            deafLogged = true
            log("HackRF: next to nothing reaches the ADC at full gain (${band.name}, $level): antenna, cable, or a damaged input")
        }
        apply()
    }

    /** For the log, now and then: levels and gains only. */
    @Synchronized fun summary() = "${band.name}, ${gains ?: "gain not taken"}${if (manual() != null) " (manual)" else ""}, ADC $level, $changes gain changes"

    /** The last [TAPS] - 1 raw samples of the read before. */
    private val tail = ByteArray(2 * (TAPS - 1))
    private var work = ByteArray(0)

    /**
     * Half the rate through an 11-tap half-band filter. The average of two samples it replaces let a signal 1.67 MHz off
     * the centre onto a channel 250 kHz off it only 14 dB down; this takes it 60 dB down.
     */
    private fun halve(raw: ByteArray, n: Int, dst: ByteArray, at: Int): Int {
        val len = n / 4 * 4
        if (work.size < tail.size + len) work = ByteArray(tail.size + len)
        val w = work
        System.arraycopy(tail, 0, w, 0, tail.size)
        System.arraycopy(raw, 0, w, tail.size, len)
        var o = at
        for (p in 0 until len step 4) {
            for (b in p..p + 1) {
                val v = (3 * (w[b] + w[b + 20]) - 25 * (w[b + 4] + w[b + 16]) + 150 * (w[b + 8] + w[b + 12]) + 256 * w[b + 10] + 256) shr 9
                dst[o++] = (v.coerceIn(-128, 127) xor 0x80).toByte()
            }
        }
        System.arraycopy(w, len, tail, 0, tail.size)
        return len / 2
    }

    companion object {
        /** The gain the app asks for by default ([P25Hunt.DEFAULT_GAIN]), in tenths of a dB. */
        private const val USUAL_TENTHS = P25Hunt.DEFAULT_GAIN
        private const val BAND_HZ = 500_000L
        /** 25 MHz, in bands. */
        private const val NEAR = 50L
        private const val START_DB = 56
        const val MAX_DB = 102
        /** RMS of I and of Q, in ADC steps: under [LOW] the gain goes up to [AIM], over [HIGH] it comes down to [DOWN_TO] of it. */
        private const val LOW = 2.0
        private const val AIM = 4.0
        private const val HIGH = 32.0
        /** No further than needed: beside a strong signal, each dB of gain is one less of the ADC's own noise. */
        private const val DOWN_TO = 0.7
        /** An RMS under this is mostly the ADC's own steps, not a level to work from. */
        private const val ADC_DEAD = 0.3
        private const val MAX_UP_DB = 20
        private const val CLIP_LIMIT = 0.002
        private const val CLIP_STEP_DB = 6
        /** After clipping, the gain isn't raised again for this many seconds of samples. */
        private const val CEILING_S = 3.0
        private const val CEILING_NS = 30_000_000_000L
        /** Longer than a 2.4 GHz look, so its gain stays put. */
        private const val WINDOW_S = 0.15
        /** Raw bytes the HackRF itself still holds after a change (its two 32 KB buffers). */
        private const val SETTLE = 65_536L
        private const val MAX_LOGGED = 60
        private const val TAPS = 11

        /** [db] over the two stages: more in the LNA, which keeps the receiver's own noise down. */
        internal fun split(db: Int): Gains {
            val t = db.coerceIn(0, MAX_DB) / 2 * 2
            val lna = (t * 5 / 8 / 8 * 8).coerceAtMost(40)
            return Gains(lna, (t - lna).coerceAtMost(62))
        }
    }
}
