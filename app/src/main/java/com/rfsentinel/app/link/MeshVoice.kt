package com.rfsentinel.app.link

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A voice small enough for LoRa: 1,400 bit/s, a tenth of what Android's smallest codec needs. Every 40 ms it keeps only the
 * shape of the mouth (ten line spectral frequencies), the pitch, how voiced it is and two loudnesses, 7 bytes in all; the
 * other end rebuilds a voice from them as a sum of harmonics. The words are clear, the voice sounds like a robot's.
 * The scheme is the usual one of low rate speech coders (LPC-10, and David Rowe's Codec2 at 1300 bit/s); the code is ours,
 * and the two can't play each other. Each frame stands alone, so a lost packet costs one second and nothing after it.
 *
 * Plain JVM, 16-bit little-endian samples at [TalkCodec.RATE] in and out.
 */
object MeshVoice {
    const val FRAME = 7
    const val FRAME_MS = 40

    private const val RATE = 8_000
    private const val N = RATE / 1000 * FRAME_MS          // samples in a frame
    private const val SUB = N / 4                         // the decoder's step, 10 ms
    private const val ORDER = 10
    private const val PRE = 0.85                          // pre-emphasis before the spectrum is fitted, undone when it's drawn
    private const val MIN_LAG = 20; private const val MAX_LAG = 147 // 400 to 54 Hz
    private const val GAIN_MIN_DB = 6.0; private const val GAIN_STEP_DB = 2.4

    /** The first line frequency, then each one's distance above the one before (Hz): from, to, bits. */
    private val LSF = arrayOf(
        Triple(180.0, 640.0, 4), Triple(40.0, 460.0, 4), Triple(70.0, 900.0, 4), Triple(80.0, 900.0, 4), Triple(80.0, 800.0, 4),
        Triple(80.0, 800.0, 4), Triple(80.0, 700.0, 4), Triple(80.0, 650.0, 3), Triple(80.0, 600.0, 3), Triple(80.0, 550.0, 2))
    /** Voiced up to here (Hz), noise above, by the two voicing bits. */
    private val VOICED_TO = doubleArrayOf(0.0, 1_000.0, 2_300.0, 4_000.0)

    // ---------------------------------------------------------------- to bytes

    fun encode(pcm16k: ByteArray): ByteArray {
        val x = level(highPass(halve(samples(pcm16k))))
        val frames = x.size / N
        val out = ByteArray(frames * FRAME)
        val low = smooth(x)
        var lastLag = 0
        for (f in 0 until frames) {
            val at = f * N
            val w = Bits(out, f * FRAME)
            val lsf = toLsf(lpc(x, at + N / 2)) ?: DoubleArray(ORDER) { (it + 1) * RATE / 2.0 / (ORDER + 1) }
            var below = 0.0
            for ((i, q) in LSF.withIndex()) {
                val (from, to, bits) = q
                val top = (1 shl bits) - 1
                // Steps grow with the distance: the ear hears a close pair move, not a wide one.
                val k = (ln(((lsf[i] - below) / from).coerceAtLeast(1.0)) / ln(to / from) * top).roundToInt().coerceIn(0, top)
                w.put(k, bits)
                below += from * (to / from).pow(k.toDouble() / top)
            }
            val (lag, strength) = pitch(low, at + N / 2, lastLag)
            lastLag = if (strength > 0.5) lag else 0
            w.put((ln(lag.toDouble() / MIN_LAG) / ln(MAX_LAG.toDouble() / MIN_LAG) * 127).roundToInt().coerceIn(0, 127), 7)
            w.put(when { strength < 0.45 -> 0; strength < 0.62 -> 1; strength < 0.82 -> 2; else -> 3 }, 2)
            for (h in 0..1) {
                var e = 0.0
                for (i in at + h * N / 2 until at + (h + 1) * N / 2) e += x[i] * x[i]
                val db = 10 * log10(e / (N / 2) + 1e-9)
                w.put(((db - GAIN_MIN_DB) / GAIN_STEP_DB).roundToInt().coerceIn(0, 31), 5)
            }
        }
        return out
    }

    // ---------------------------------------------------------------- and back

    private class Frame(val lsf: DoubleArray, val w0: Double, val voiced: Int, val db: DoubleArray)

    private fun read(b: ByteArray, at: Int): Frame {
        val r = Bits(b, at)
        val lsf = DoubleArray(ORDER)
        var below = 0.0
        for ((i, q) in LSF.withIndex()) {
            val (from, to, bits) = q
            below += from * (to / from).pow(r.get(bits).toDouble() / ((1 shl bits) - 1))
            lsf[i] = below
        }
        // Noise on the air can't get here (the packet is sealed), but a set that runs past the band still needs room.
        val top = RATE / 2.0 - 40
        if (lsf.last() > top) { val k = top / lsf.last(); for (i in lsf.indices) lsf[i] *= k }
        val lag = MIN_LAG * (MAX_LAG.toDouble() / MIN_LAG).pow(r.get(7) / 127.0)
        val voiced = r.get(2)
        return Frame(lsf, 2 * PI / lag, voiced, DoubleArray(2) { r.get(5).let { g -> if (g == 0) -40.0 else GAIN_MIN_DB + g * GAIN_STEP_DB } })
    }

    fun decode(bytes: ByteArray): ByteArray {
        val frames = bytes.size / FRAME
        val out = DoubleArray(frames * N + SUB)
        val rnd = java.util.Random(1)
        var last: Frame? = null
        var phase = 0.0
        for (f in 0 until frames) {
            val now = read(bytes, f * FRAME)
            val old = last ?: now
            for (s in 0 until 4) {
                // The numbers describe the middle of a frame: the first two steps lie between the last frame's and this one's.
                val mix = if (s < 2) 0.5 + (s + 0.5) / 4 else 1.0
                val lsf = DoubleArray(ORDER) { old.lsf[it] + (now.lsf[it] - old.lsf[it]) * mix }
                val db = if (s < 2) now.db[0] else now.db[1]
                val voiced = if (s == 0 && old.voiced == 0) min(now.voiced, 1) else now.voiced
                // Hiss has no pitch: tones 50 Hz apart at random phases sound like it.
                val w0 = if (voiced == 0) 2 * PI * 50 / RATE else if (old.voiced == 0 || abs(ln(old.w0 / now.w0)) > 0.25) now.w0 else old.w0 + (now.w0 - old.w0) * mix
                phase = (phase + w0 * SUB) % (2 * PI)
                draw(out, f * N + s * SUB, lsf, w0, phase, VOICED_TO[voiced], db, rnd)
            }
            last = now
        }
        return bytes(double(out.copyOf(frames * N)))
    }

    /** One 20 ms piece around [at] + 5 ms, faded in and out so that it adds up with its neighbours. */
    private fun draw(out: DoubleArray, at: Int, lsf: DoubleArray, w0: Double, phase: Double, voicedTo: Double, db: Double, rnd: java.util.Random) {
        val a = fromLsf(lsf)
        val count = (PI * 0.95 / w0).toInt().coerceAtLeast(1)
        val amp = DoubleArray(count); val ang = DoubleArray(count)
        var power = 0.0
        for (m in 1..count) {
            val w = m * w0
            val (re, im) = response(a, w, 1.0)
            // Peaks a little higher, valleys a little lower: hides the noise of so few bits.
            val (r1, i1) = response(a, w, 0.55); val (r2, i2) = response(a, w, 0.85)
            val shape = sqrt((r1 * r1 + i1 * i1) / (r2 * r2 + i2 * i2)).pow(0.3)
            val flat = sqrt(1 + PRE * PRE - 2 * PRE * cos(w)) // the pre-emphasis, undone
            val v = shape / (sqrt(re * re + im * im) + 1e-6) / flat
            amp[m - 1] = v
            ang[m - 1] = if (w * RATE / (2 * PI) <= voicedTo) m * phase - kotlin.math.atan2(im, re) else rnd.nextDouble() * 2 * PI
            power += v * v / 2
        }
        val g = 10.0.pow(db / 20) / sqrt(power + 1e-12)
        for (m in 1..count) {
            // cos by recurrence: a phone draws 5 s in a blink.
            val w = m * w0
            val start = ang[m - 1] - w * SUB
            var c = cos(start); var s = sin(start)
            val cw = cos(w); val sw = sin(w)
            for (n in 0 until 2 * SUB) {
                val i = at - SUB / 2 + n
                if (i in out.indices) {
                    val fade = if (n < SUB) (n + 0.5) / SUB else (2 * SUB - n - 0.5) / SUB
                    out[i] += g * amp[m - 1] * c * fade
                }
                val t = c * cw - s * sw; s = s * cw + c * sw; c = t
            }
        }
    }

    /** A(z / [g]) at the angle [w]. */
    private fun response(a: DoubleArray, w: Double, g: Double): Pair<Double, Double> {
        var re = 0.0; var im = 0.0; var k = 1.0
        for (i in a.indices) { re += k * a[i] * cos(w * i); im -= k * a[i] * sin(w * i); k *= g }
        return re to im
    }

    // ---------------------------------------------------------------- the analysis

    /** The all-pole fit around [mid]: a[0] = 1. */
    private fun lpc(x: DoubleArray, mid: Int): DoubleArray {
        val n = 280
        val w = DoubleArray(n) { i ->
            val p = mid - n / 2 + i
            val v = (x.getOrElse(p) { 0.0 }) - PRE * (x.getOrElse(p - 1) { 0.0 })
            v * (0.54 - 0.46 * cos(2 * PI * i / (n - 1)))
        }
        val r = DoubleArray(ORDER + 1) { k ->
            var s = 0.0
            for (i in k until n) s += w[i] * w[i - k]
            s * exp(-0.5 * (2 * PI * 50 * k / RATE).pow(2)) // widens needle-sharp peaks
        }
        r[0] = r[0] * 1.0005 + 1.0
        val a = DoubleArray(ORDER + 1); a[0] = 1.0
        var err = r[0]
        for (i in 1..ORDER) {
            var acc = r[i]
            for (j in 1 until i) acc += a[j] * r[i - j]
            val k = -acc / err
            val b = a.copyOf()
            for (j in 1 until i) a[j] = b[j] + k * b[i - j]
            a[i] = k
            err *= 1 - k * k
        }
        return a
    }

    /** Line spectral frequencies in Hz, rising; null when the search missed one. */
    internal fun toLsf(a: DoubleArray): DoubleArray? {
        // The sum and difference polynomials with their fixed roots divided out, as cosine series.
        val h = ORDER / 2
        val p = DoubleArray(h + 1); val q = DoubleArray(h + 1)
        p[0] = 1.0; q[0] = 1.0
        for (i in 1..h) {
            p[i] = a[i] + a[ORDER + 1 - i] - p[i - 1]
            q[i] = a[i] - a[ORDER + 1 - i] + q[i - 1]
        }
        fun value(c: DoubleArray, x: Double): Double {
            val t = acos(x.coerceIn(-1.0, 1.0))
            var s = c[h] / 2
            for (i in 0 until h) s += c[i] * cos((h - i) * t)
            return s
        }
        val out = DoubleArray(ORDER)
        var found = 0
        val steps = 400
        var before = 0.0
        var vp = value(p, 1.0); var vq = value(q, 1.0)
        for (i in 1..steps) {
            val w = PI * i / steps
            for ((c, isP) in listOf(p to true, q to false)) {
                val v = value(c, cos(w)); val old = if (isP) vp else vq
                if (old * v < 0 && found < ORDER) {
                    var lo = before; var hi = w
                    repeat(12) { val m = (lo + hi) / 2; if (value(c, cos(m)) * old < 0) hi = m else lo = m }
                    out[found++] = (lo + hi) / 2 * RATE / (2 * PI)
                }
                if (isP) vp = v else vq = v
            }
            before = w
        }
        if (found < ORDER) return null
        out.sort()
        return out
    }

    internal fun fromLsf(lsf: DoubleArray): DoubleArray {
        fun poly(first: Int): DoubleArray {
            var c = doubleArrayOf(1.0)
            for (i in first until ORDER step 2) {
                val b = -2 * cos(lsf[i] * 2 * PI / RATE)
                val d = DoubleArray(c.size + 2)
                for (j in c.indices) { d[j] += c[j]; d[j + 1] += b * c[j]; d[j + 2] += c[j] }
                c = d
            }
            return c
        }
        val p = poly(0); val q = poly(1) // the fixed roots go back in: times (1 + z), times (1 - z)
        return DoubleArray(ORDER + 1) { i ->
            val pi = p[i] + (if (i > 0) p[i - 1] else 0.0)
            val qi = q[i] - (if (i > 0) q[i - 1] else 0.0)
            (pi + qi) / 2
        }
    }

    /** The pitch period in samples around [mid], and how alike two periods are (0 to 1). */
    private fun pitch(x: DoubleArray, mid: Int, last: Int): Pair<Int, Double> {
        val n = 240
        var energy = 0.0
        val score = DoubleArray(MAX_LAG + 1)
        for (lag in MIN_LAG..MAX_LAG) {
            var xy = 0.0; var xx = 1.0; var yy = 1.0
            val from = mid - (n + lag) / 2
            for (i in from until from + n) {
                val a = x.getOrElse(i) { 0.0 }; val b = x.getOrElse(i + lag) { 0.0 }
                xy += a * b; xx += a * a; yy += b * b
            }
            score[lag] = xy / sqrt(xx * yy)
            energy = max(energy, xx)
        }
        if (energy / n < 30.0) return (MAX_LAG + MIN_LAG) / 2 to 0.0
        // Twice the period fits as well as the period: the shortest one nearly as good wins, and the last one has a head start.
        fun liked(l: Int) = score[l] + (if (last > 0 && abs(l - last) < last * 0.15) 0.08 else 0.0)
        val best = (MIN_LAG..MAX_LAG).maxBy(::liked)
        val pick = (4 downTo 2).firstNotNullOfOrNull { d ->
            val c = best / d
            if (c < MIN_LAG) null else (max(MIN_LAG, c - 2)..min(MAX_LAG, c + 2)).maxBy { score[it] }.takeIf { score[it] > 0.88 * score[best] }
        } ?: best
        return pick to score[pick].coerceIn(0.0, 1.0)
    }

    // ---------------------------------------------------------------- samples

    private fun samples(b: ByteArray) = DoubleArray(b.size / 2) { ((b[2 * it].toInt() and 0xFF) or (b[2 * it + 1].toInt() shl 8)).toDouble() }
    private fun bytes(x: DoubleArray) = ByteArray(x.size * 2).also { o ->
        for (i in x.indices) { val v = x[i].roundToInt().coerceIn(-32768, 32767); o[2 * i] = v.toByte(); o[2 * i + 1] = (v shr 8).toByte() }
    }

    /** Below 3.7 kHz of a 16 kHz signal. */
    private val HALF = DoubleArray(47) { i ->
        val t = i - 23
        (if (t == 0) 0.46 else sin(PI * 0.46 * t) / (PI * t)) * (0.54 - 0.46 * cos(2 * PI * i / 46))
    }
    private fun halve(x: DoubleArray) = DoubleArray(x.size / 2) { i ->
        var s = 0.0
        for (k in HALF.indices) s += HALF[k] * x.getOrElse(2 * i + k - 23) { 0.0 }
        s
    }
    private fun double(x: DoubleArray) = DoubleArray(x.size * 2) { i ->
        var s = 0.0
        for (k in HALF.indices) { val j = i + k - 23; if (j and 1 == 0) s += HALF[k] * x.getOrElse(j / 2) { 0.0 } }
        2 * s
    }

    /** Without the rumble below about 100 Hz. */
    private fun highPass(x: DoubleArray): DoubleArray {
        var px = 0.0; var y = 0.0
        return DoubleArray(x.size) { y = 0.93 * (y + x[it] - px); px = x[it]; y }
    }

    /** The voice brought to one loudness: phones' microphones differ by 20 dB. */
    private fun level(x: DoubleArray): DoubleArray {
        val loud = (0 until x.size / 160).map { b -> var e = 0.0; for (i in b * 160 until (b + 1) * 160) e += x[i] * x[i]; sqrt(e / 160) }.sorted()
        val top = loud.getOrNull(loud.size * 9 / 10) ?: return x
        val g = (4_000.0 / (top + 1)).coerceIn(0.2, 12.0)
        return DoubleArray(x.size) { x[it] * g }
    }

    /** Below about 900 Hz, where the pitch shows best. */
    private fun smooth(x: DoubleArray) = DoubleArray(x.size) { i -> var s = 0.0; for (k in -4..4) s += (5 - abs(k)) * x.getOrElse(i + k) { 0.0 }; s / 25 }

    private class Bits(val b: ByteArray, at: Int) {
        private var p = at * 8
        fun put(v: Int, n: Int) { for (i in n - 1 downTo 0) { if (v shr i and 1 != 0) b[p / 8] = (b[p / 8].toInt() or (0x80 shr p % 8)).toByte(); p++ } }
        fun get(n: Int): Int { var v = 0; repeat(n) { v = v shl 1 or (b[p / 8].toInt() shr (7 - p % 8) and 1); p++ }; return v }
    }
}
