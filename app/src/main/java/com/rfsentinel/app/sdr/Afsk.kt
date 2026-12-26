package com.rfsentinel.app.sdr

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * One channel [offsetHz] from the tuned centre to its audio at 48 kS/s: filtered, then FM-demodulated, or with [am] the
 * envelope without its DC. A crystal error only shifts the FM level, which the tone detectors after it ignore. Pure.
 */
class AudioTap(offsetHz: Long, inputRate: Int, cutHz: Double, private val am: Boolean, private val onAudio: (Double) -> Unit) {
    private val taps = P25Demod.lowPass(cutHz)
    private val fr = DoubleArray(taps.size); private val fi = DoubleArray(taps.size); private var at = 0
    private var lr = 0.0; private var li = 0.0
    private var dc = 0.0
    private val baseband = P25Record.Baseband(offsetHz, inputRate, onSample = ::sample)
    val rate = baseband.rate

    fun feed(buf: ByteArray, count: Int) = baseband.feed(buf, count)

    private fun sample(r: Double, i: Double) {
        fr[at] = r; fi[at] = i
        var yr = 0.0; var yi = 0.0; var j = at
        for (t in taps) { yr += t * fr[j]; yi += t * fi[j]; if (--j < 0) j = taps.size - 1 }
        if (++at == taps.size) at = 0
        if (am) { val e = sqrt(yr * yr + yi * yi); dc += (e - dc) / 200; onAudio(e - dc) }
        else { onAudio(atan2(yi * lr - yr * li, yr * lr + yi * li)); lr = yr; li = yi }
    }
}

/**
 * Two audio tones to bits: each tone's strength over the last bit, compared. [gains] weigh the space tone against the
 * mark, one slicer each with its own clock, since radios boost the higher tone more or less. [onBit] says which slicer
 * and whether it was the mark tone. Pure: unit-tested through the decoders.
 */
class Afsk(private val rate: Int, baud: Double, markHz: Double, spaceHz: Double, private val gains: DoubleArray = doubleArrayOf(1.0),
           private val onBit: (Int, Boolean) -> Unit) {
    private class Tone(hz: Double, rate: Int, window: Int) {
        private val step = 2 * PI * hz / rate
        private val re = DoubleArray(window); private val im = DoubleArray(window)
        private var sr = 0.0; private var si = 0.0; private var phase = 0.0; private var at = 0
        fun add(x: Double): Double {
            val r = x * cos(phase); val i = x * sin(phase)
            phase += step; if (phase > 2 * PI) phase -= 2 * PI
            sr += r - re[at]; si += i - im[at]; re[at] = r; im[at] = i
            if (++at == re.size) at = 0
            return sqrt(sr * sr + si * si)
        }
    }

    private val window = Math.round(rate / baud).toInt()
    private val mark = Tone(markHz, rate, window); private val space = Tone(spaceHz, rate, window)
    private val step = baud / rate
    private val phase = DoubleArray(gains.size); private val last = DoubleArray(gains.size); private val sum = DoubleArray(gains.size)

    fun add(x: Double) {
        val m = mark.add(x); val s = space.add(x)
        for (k in gains.indices) {
            val d = m - s * gains[k]
            // A change of tone pulls the bit edge to it.
            if (d >= 0 != last[k] >= 0) phase[k] -= (if (phase[k] < 0.5) phase[k] else phase[k] - 1) * PULL
            last[k] = d
            if (phase[k] > 0.2 && phase[k] < 0.8) sum[k] += d
            phase[k] += step
            if (phase[k] > 1) { phase[k] -= 1.0; onBit(k, sum[k] > 0); sum[k] = 0.0 }
        }
    }

    private companion object { const val PULL = 0.15 }
}
