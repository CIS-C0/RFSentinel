package com.rfsentinel.app.sdr

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.log10

/**
 * Pager messages, first stage: the SDR's raw I/Q to pages. Picks the channel [offsetHz] from the tuned centre (mixed and
 * cut to 48 kS/s as for P25), FM-demodulates it and hands it to POCSAG at its three speeds and to FLEX at once: a
 * channel doesn't say which it is. Pure (no Android): unit-tested on a synthetic signal.
 */
class PagerDemod(offsetHz: Long, speeds: Set<Int> = SPEEDS, onPage: (PagerLog.Page) -> Unit) {

    private class PocsagRx(baud: Int, onPage: (PagerLog.Page) -> Unit) {
        val decoder = Pocsag(baud, onPage)
        private val clock = SymbolClock(RATE, baud)
        private var sum = 0.0
        fun sample(x: Double) {
            if (clock.mid) sum += x
            clock.crossed(x, CLOCK_RATE)
            if (clock.advance()) { decoder.bit(sum > 0); sum = 0.0 }
        }
    }

    private val pocsag = speeds.map { PocsagRx(it, onPage) }
    private val flex = Flex(RATE, onPage)
    private val baseband = P25Record.Baseband(offsetHz, onSample = ::channelSample)

    /** POCSAG batches and FLEX frames that checked out: the channel really carries pages. */
    val frames get() = flex.frames + pocsag.sumOf { it.decoder.batches }

    /** Frame syncs, good page or not: a channel with these is paging, whatever became of the pages. */
    val syncs get() = flex.syncs + pocsag.sumOf { it.decoder.syncs }

    /** How far the channel's loudest 50 ms stood above its quietest, in dB: high when a transmitter came on. */
    val riseDb get() = if (quietest > 0 && loudest > 0) 10 * log10(loudest / quietest) else 0.0
    private var blockSum = 0.0; private var blockN = 0; private var blocks = 0
    private var quietest = 0.0; private var loudest = 0.0

    private val firR = DoubleArray(TAPS.size); private val firI = DoubleArray(TAPS.size); private var firAt = 0
    private var lastR = 0.0; private var lastI = 0.0
    private val box = DoubleArray(BOX); private var boxAt = 0; private var boxSum = 0.0
    private var dc = 0.0

    /** Unsigned 8-bit I/Q as the dongle delivers it: [count] complex samples from [buf]. */
    fun feed(buf: ByteArray, count: Int) = baseband.feed(buf, count)

    /** One channel sample, as [P25Record] saves them. */
    internal fun feedChannel(r: Double, i: Double) = channelSample(r, i)

    private fun channelSample(r: Double, i: Double) {
        firR[firAt] = r; firI[firAt] = i
        var yr = 0.0; var yi = 0.0; var j = firAt
        for (t in TAPS) { yr += t * firR[j]; yi += t * firI[j]; if (--j < 0) j = TAPS.size - 1 }
        if (++firAt == TAPS.size) firAt = 0
        blockSum += yr * yr + yi * yi
        if (++blockN == BLOCK) {
            if (blocks++ > 0) { // the first still holds the filter's empty start
                quietest = if (quietest == 0.0) blockSum else minOf(quietest, blockSum)
                loudest = maxOf(loudest, blockSum)
            }
            blockSum = 0.0; blockN = 0
        }
        val hz = atan2(yi * lastR - yr * lastI, yr * lastR + yi * lastI) * RATE / (2 * PI)
        lastR = yr; lastI = yi
        // Smoothed, or noise on the discriminator makes false zero crossings for the symbol clocks.
        boxSum += hz - box[boxAt]; box[boxAt] = hz; if (++boxAt == BOX) boxAt = 0
        val x = boxSum / BOX
        // The carrier is only about on the channel's centre (crystal error): the slow average is where zero is.
        dc += (x - dc) / DC_SAMPLES
        for (p in pocsag) p.sample(x - dc)
        flex.sample(x)
    }

    companion object {
        /** The POCSAG speeds in use around the world. */
        val SPEEDS = setOf(512, 1200, 2400)
        private const val RATE = P25Demod.CHANNEL_RATE
        private const val CLOCK_RATE = 0.05
        private const val BOX = 6
        private const val DC_SAMPLES = 2_400.0    // 50 ms
        private const val BLOCK = 2_400           // 50 ms
        /** Up to ±4.8 kHz deviation, plus the signal's own width. */
        private val TAPS = P25Demod.lowPass(8_000.0)
    }
}
