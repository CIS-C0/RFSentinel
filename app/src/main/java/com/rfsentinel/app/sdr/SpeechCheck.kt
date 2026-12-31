package com.rfsentinel.app.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Settings › Radio sweep › Skip transmissions without speech: is someone talking in this audio (16-bit, at [rate])?
 * Voiced speech repeats itself 80 to 400 times a second and that pitch glides; static and data don't repeat, a tone or
 * hum doesn't glide. Whatever the language, with no model to download. It leans towards speech: a doubt keeps playing.
 */
class SpeechCheck(rate: Int) {
    private val step = (rate / 8_000.0).roundToInt().coerceAtLeast(1)
    private val r = rate.toDouble() / step
    private val lo = (r / 400).toInt(); private val hi = (r / 80).toInt()
    private val size = (r * 0.04).toInt(); private val hop = size / 2
    // Kept to 250-900 Hz: over most squelch tones, under most of FM's hiss.
    private val hpA = exp(-2 * PI * 250 / r); private val lpA = exp(-2 * PI * 900 / r)
    private val hp = DoubleArray(3); private var l1 = 0.0; private var l2 = 0.0

    private val buf = DoubleArray(size + hi); private var have = 0
    private var sum = 0L; private var summed = 0
    private var last = 0; private var before = 0; private var run = 0; private var min = 0.0; private var max = 0.0
    private var quiet = 0L; private var openFor = 0L

    /** Speech was heard at least once. */
    var heard = false; private set
    /** Time since the last speech (or the start), in seconds. */
    val quietS get() = quiet / r

    /** Nobody is talking: no speech at the start, or none for a while after some. */
    val nobody get() = quietS >= (if (heard) AFTER_S else START_S) && (openFor == 0L || openFor >= r) // one just opened gets a second to talk

    /** A digital radio's decoded voice: speech for sure. */
    fun voice() { heard = true; quiet = 0 }

    /** The silence of a shut squelch ([open] false) counts too: bursts of data would take half a minute to add up to seconds. */
    fun feed(pcm: ShortArray, n: Int, open: Boolean = true) {
        openFor = if (open) openFor + n / step else 0
        for (i in 0 until n) {
            sum += pcm[i]
            if (++summed == step) { sample(sum.toDouble() / step); sum = 0; summed = 0 }
        }
    }

    private fun sample(v: Double) {
        var x = v
        for (k in 0 until 2) { val y = hpA * (hp[k + 1] + x - hp[k]); hp[k] = x; x = y }
        hp[2] = x
        l1 += (1 - lpA) * (x - l1); l2 += (1 - lpA) * (l1 - l2)
        buf[have++] = l2; quiet++
        if (have == buf.size) { frame(); buf.copyInto(buf, 0, hop); have -= hop }
    }

    /** One 40 ms look at the pitch: speech once it held for [RUN] looks, gliding. */
    private fun frame() {
        val lag = pitch()
        if (lag == 0 || run > 0 && abs(lag - last) > maxOf(2.0, last * 0.12)) run = 0
        if (lag > 0 && ++run >= 3) {
            // Over three looks: noise makes a steady tone's pitch jump about, not move.
            val smooth = (lag + last + before) / 3.0
            if (run == 3) { min = smooth; max = smooth } else { min = minOf(min, smooth); max = maxOf(max, smooth) }
            if (run >= RUN && max - min >= 1 && max >= min * GLIDE) voice()
        }
        before = last; last = lag
    }

    /** The shortest lag the sound repeats at, 0 when it doesn't. */
    private fun pitch(): Int {
        var e0 = 0.0
        for (i in 0 until size) e0 += buf[i] * buf[i]
        if (e0 < size) return 0 // silence
        val c = DoubleArray(hi + 1); var top = lo
        for (l in lo..hi) {
            var x = 0.0; var e = 0.0
            for (i in 0 until size) { val w = buf[i + l]; x += buf[i] * w; e += w * w }
            c[l] = x / sqrt(e0 * e + 1e-9); if (c[l] > c[top]) top = l
        }
        if (c[top] < REPEATS) return 0
        // Two or three turns look like one: the shortest that repeats nearly as well.
        for (k in 3 downTo 2) {
            val near = (top / k - 1..top / k + 1).filter { it >= lo }.maxByOrNull { c[it] } ?: continue
            if (c[near] >= c[top] * 0.9) return near
        }
        return top
    }

    companion object {
        const val START_S = 3.0
        const val AFTER_S = 6.0
        private const val REPEATS = 0.6
        private const val RUN = 5
        private const val GLIDE = 1.05 // 1.08 lets fewer noisy squelch tones by, but misses a quarter of weak voices
    }
}
