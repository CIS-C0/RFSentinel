package com.rfsentinel.app.sdr

import com.rfsentinel.app.usb.Mt7921Iq
import kotlin.math.abs
import kotlin.math.log10

/**
 * One look of the HackRF at 16 MHz of the 2.4 GHz band ([RATE], [ms] long). [peak] is the strongest read of each frequency,
 * [steady] what never went away: Wi-Fi at full load leaves gaps of only 0.1 ms between its packets, so that one works on
 * single FFTs (51 us). [bursts] times each narrow signal, by the rules of the USB WiFi adapter's raw sweep ([Mt7921Iq]): a
 * look of a few ms can't tell a cordless phone that hops every 10 ms from a radio that stays 333 ms.
 */
internal class RawLook(private val centerHz: Long) {
    private val top = DoubleArray(N)
    private val total = DoubleArray(N); private val cellTotal = DoubleArray(CELLS)
    private val low = DoubleArray(N) { Double.MAX_VALUE }
    /** Per cell, the quietest read's mean and the quietest single FFT. */
    private val readLow = DoubleArray(CELLS) { Double.MAX_VALUE }
    private val frameLow = DoubleArray(CELLS) { Double.MAX_VALUE }
    /** Each read's level per cell (its quietest FFT), in dB over that read's noise. */
    private val levels = ArrayList<FloatArray>()
    private val re = DoubleArray(N); private val im = DoubleArray(N)
    val reads get() = levels.size

    /** One read: [count] I/Q pairs, unsigned 8-bit; [FRAMES] FFTs spread over it. */
    fun add(iq: ByteArray, count: Int) {
        val step = count / FRAMES
        if (step < N) return
        val sum = DoubleArray(N); val all = DoubleArray(CELLS); val quiet = DoubleArray(CELLS) { Double.MAX_VALUE }
        for (f in 0 until FRAMES) {
            RadioWatch.window(iq, f * step, re, im)
            RadioWatch.fft(re, im)
            val cell = DoubleArray(CELLS)
            for (k in 0 until N) {
                val j = (k + N / 2) % N
                val p = (re[j] * re[j] + im[j] * im[j]) / FRAMES
                sum[k] += p
                if (k / CELL < CELLS) cell[k / CELL] += p
            }
            for (c in 0 until CELLS) { all[c] += cell[c]; quiet[c] = minOf(quiet[c], cell[c] * FRAMES) }
        }
        for (k in 0 until N) { total[k] += sum[k]; top[k] = maxOf(top[k], sum[k]); low[k] = minOf(low[k], sum[k]) }
        for (c in 0 until CELLS) { cellTotal[c] += all[c]; readLow[c] = minOf(readLow[c], all[c]); frameLow[c] = minOf(frameLow[c], quiet[c]) }
        // The noise is that of the 16 MHz in use: the filter's edges are quieter.
        val inside = (0 until CELLS).filter { used(it) }.map { quiet[it] }.sorted()
        val noise = inside[inside.size / 5]
        levels += FloatArray(CELLS) { if (used(it)) db(quiet[it] / noise) else OUTSIDE }
    }

    private fun used(cell: Int) = abs((cell + 0.5) * CELL - N / 2) * RATE / N <= HALF_HZ

    fun peak(): FloatArray = FloatArray(N) { db(top[it]) }
    /**
     * The mean, lowered in each cell by how far its quietest FFT fell under its mean: to the noise for anything that paused. The mean is
     * smooth where a minimum is ragged, which broke a video block 12 dB over the noise to pieces. The minimum still caps it, for a
     * passing signal much narrower than its cell.
     */
    fun steady(): FloatArray = FloatArray(N) { k ->
        val c = minOf(k / CELL, CELLS - 1)
        db(minOf(total[k] / (cellTotal[c] + 1e-20), LOW_LIFT * low[k] / (readLow[c] + 1e-20)) * frameLow[c])
    }

    /** (Hz, ms) each narrow signal held its channel in this look of [ms], as [RawSignatures.Watch.feed] takes them. */
    fun bursts(ms: Long): List<Pair<Long, Int>> = Mt7921Iq.bursts(levels, look(), ms, RATE, ON_DB)
        // Two Bluetooth packets on neighbouring channels are 7 ms with a pause inside: only an unbroken stretch counts, unless it stayed.
        .map { it.centerHz to if (it.heldMs >= RawSignatures.HELD_MS) it.heldMs else it.solidMs }

    /** Centres (Hz) of what was 2 to 11 MHz wide at one instant. */
    fun wide(): List<Long> = Mt7921Iq.wide(levels, look(), RATE)

    private fun look() = (centerHz / 1e6).let { Mt7921Iq.Look(it.toInt(), it - HALF_HZ / 1e6, it + HALF_HZ / 1e6) }
    private fun db(p: Double) = (10 * log10(p + 1e-20)).toFloat()

    companion object {
        const val RATE = 20_000_000
        /** Used either side of the centre: the edges roll off. */
        const val HALF_HZ = 8_000_000.0
        private const val N = 1024
        private const val FRAMES = 4
        /** Bins per cell: [Mt7921Iq.CELL]'s 0.5 MHz at this rate. */
        private const val CELL = 2 * Mt7921Iq.CELL
        private const val CELLS = N / CELL
        private const val ON_DB = 8f
        private const val OUTSIDE = -99f
        /** A bin's quietest read of noise is some 6 dB further under its mean than a whole cell's; and 4 dB of margin. */
        private const val LOW_LIFT = 10
    }
}
