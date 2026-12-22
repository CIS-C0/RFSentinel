package com.rfsentinel.app.sdr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A 4-level FM radio on the air as the dongle hears it: shaped symbols, FM, noise, 8-bit I/Q at 2.048 MS/s through the real
 * [AudioDemod], so [Dmr] and [Nxdn] get the same samples as in the app's sweep.
 */
object DigitalAir {
    const val RATE = 2_048_000
    private const val OFFSET = 250_000L
    private const val GRID = 64_000
    private val NOISE = java.util.Random(77).let { r -> FloatArray(1 shl 18) { r.nextGaussian().toFloat() } }

    fun symbol(dibit: Int) = when (dibit) { 0 -> 1; 1 -> 3; 2 -> -1; else -> -3 }

    /** The transmit filter's response at [t] symbols: a root raised cosine (0.2), narrowed by a sinc for NXDN. */
    private fun pulse(t: Double, sinc: Boolean): Double {
        var sum = 0.0
        for (k in 0 until 60) { // its spectrum, summed up
            val f = (k + 0.5) * 0.01
            val h = if (f <= 0.4) 1.0 else cos(PI / 0.4 * (f - 0.4))
            sum += h * (if (sinc) sin(PI * f) / (PI * f) else 1.0) * cos(2 * PI * f * t)
        }
        return sum * 0.02
    }

    /**
     * [sym] (±1, ±3; 0: transmitter off) at [baud], [hz] of deviation a unit, heard [cn] dB over the noise in 12.5 kHz,
     * [offHz] off tune, its clock [ppm] fast; every sample of the receiver's tap goes to [tap].
     */
    fun hear(sym: IntArray, baud: Int, hz: Double, cn: Double, offHz: Double = 0.0, ppm: Double = 0.0, seed: Int = 1, sign: Int = 1, tap: (Double) -> Unit) {
        val perSym = GRID / (baud * (1 + ppm * 1e-6))
        val freq = DoubleArray((sym.size * perSym).toInt() + 2)
        val span = 8; val step = 64
        val table = DoubleArray(2 * span * step + 1) { pulse((it - span * step) / step.toDouble(), baud != Dmr.BAUD || hz > 700) }
        for (i in freq.indices) {
            val t = i / perSym - 0.5
            var v = 0.0
            for (k in maxOf(0, (t - span).toInt() + 1)..minOf(sym.size - 1, (t + span).toInt())) if (sym[k] != 0) v += sym[k] * table[((t - k + span) * step).toInt().coerceIn(0, table.size - 1)]
            freq[i] = v * hz * sign + offHz
        }
        // Total size kept near a third of the converter's range.
        val noise = 10.0.pow(-cn / 20) * sqrt(RATE / 12_500.0) // over the carrier's size, both axes together
        val amp = 40.0 / sqrt(1 + noise * noise); val nAmp = (amp * noise / sqrt(2.0)).toFloat()
        val rnd = java.util.Random(seed.toLong())
        val demod = AudioDemod(AudioDemod.Mode.NFM, OFFSET, RATE) { _, _ -> }
        demod.tap = tap
        val up = RATE / GRID; val total = (freq.size - 2) * up
        val buf = ByteArray(2 * 8192); var phase = 0.0; var at = 0
        while (at < total) {
            val n = minOf(8192, total - at)
            var q = rnd.nextInt(NOISE.size)
            for (s in 0 until n) {
                val x = at + s; val g = x / up; val f = (x % up).toDouble() / up
                phase += 2 * PI * (OFFSET + freq[g] * (1 - f) + freq[g + 1] * f) / RATE
                val on = sym[minOf(sym.size - 1, (g / perSym).toInt())] != 0
                val a = if (on) amp else 0.0
                buf[2 * s] = (127.5 + a * cos(phase) + nAmp * NOISE[q]).toInt().coerceIn(0, 255).toByte()
                buf[2 * s + 1] = (127.5 + a * sin(phase) + nAmp * NOISE[(q + 1) and (NOISE.size - 1)]).toInt().coerceIn(0, 255).toByte()
                q = (q + 2) and (NOISE.size - 1)
                if (s and 1023 == 1023) q = rnd.nextInt(NOISE.size)
            }
            if (phase > 1e6) phase %= 2 * PI
            demod.feed(buf, n); at += n
        }
    }
}
