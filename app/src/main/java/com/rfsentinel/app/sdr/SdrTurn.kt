package com.rfsentinel.app.sdr

/**
 * What a receive mode kept in its own file needs from [SdrRadio] while it is its turn: the dongle, when to stop, and
 * where its status line and log lines go. [tune] and [stream] carry the hardware care every mode needs (samples settling
 * after a retune, reads that stall, an overloaded tuner), so a decoder only sees samples. Pure (no Android).
 */
class SdrTurn(
    val sdr: SdrDevice,
    /** Settings › "Log everything the RTL-SDR hears": frequencies and IDs in the log too. */
    val logAll: () -> Boolean,
    val stop: () -> Boolean,
    private val show: (String) -> Unit,
    private val logLine: (String) -> Unit,
    private val xfer: Int = 16_384,
) {
    private var shown = ""

    fun status(text: String) { shown = text; show(text) }
    fun log(text: String) = logLine(text)

    /** Sleeps up to [ms], or until the turn ends. */
    fun pause(ms: Long) {
        val until = System.nanoTime() + ms * 1_000_000
        while (!stop() && System.nanoTime() < until) Thread.sleep(minOf(100L, ms))
    }

    /** Tunes to [centerHz] and throws away what the last frequency left behind; false (and logged) when it didn't take. */
    fun tune(centerHz: Long, what: String): Boolean {
        if (!sdr.tune(centerHz)) { log("$what: the tuner didn't lock"); return false }
        sdr.resetBuffer()
        val buf = ByteArray(SETTLE)
        repeat(sdr.settleReads) { sdr.read(buf) }
        return true
    }

    /**
     * Hands each read's samples (buffer, complex samples) to [onSamples] until it says false, [stop] or the stream dies.
     * [gain] (tenths of a dB): lowered while a transmitter close by overloads the tuner; null leaves the gain alone.
     */
    fun stream(what: String, gain: Int? = null, onSamples: (ByteArray, Int) -> Boolean) {
        val buf = ByteArray(xfer)
        var now = gain ?: 0
        var fails = 0; var clipped = 0L; var bytes = 0L; var got = 0L
        val began = System.nanoTime()
        ReadAhead(sdr, xfer).use { ahead ->
            while (!stop() && !sdr.lost) {
                val n = ahead.read(buf)
                if (n <= 0) {
                    if (++fails % STALL_READS == 0) {
                        if (fails <= STALL_READS * 3) log("$what: no samples for $fails reads in a row - restarting the stream")
                        show("$what · no samples from the SDR · restarting it")
                        sdr.resetBuffer()
                    }
                    if (fails >= STALL_READS * 4) break
                    continue
                }
                if (fails >= STALL_READS) show(shown)
                fails = 0; got += n / 2
                if (gain != null) {
                    clipped += P25Hunt.clips(buf, n); bytes += n
                    if (bytes >= 2L * sdr.sampleRate) {
                        val lower = P25Hunt.lowerGain(now)
                        if (clipped > bytes * CLIP_LIMIT && lower != now) {
                            now = lower; sdr.setGain(now)
                            log("$what: the tuner clipped, gain down to ${now / 10.0} dB")
                        }
                        clipped = 0; bytes = 0
                    }
                }
                if (!onSamples(buf, n / 2)) break
            }
        }
        val secs = (System.nanoTime() - began) / 1e9
        if (secs >= 10 && sdr.sampleRate > 0) log("$what: listened %.0f s, %.0f%% of the samples".format(java.util.Locale.US, secs, got * 100 / (secs * sdr.sampleRate)))
    }

    private companion object {
        const val SETTLE = 16_384
        const val STALL_READS = 8
        const val CLIP_LIMIT = 0.01
    }
}

/**
 * Two-level FSK in one narrow channel to bits: the channel [offsetHz] from the tuned centre is cut to 48 kS/s,
 * filtered, FM-demodulated and sliced at [baud] halfway between the two tones as heard, so a crystal error or a long
 * run of one value doesn't move the decision. Pure: unit-tested through the decoders that use it.
 */
class FskBits(offsetHz: Long, inputRate: Int, baud: Int, private val deviationHz: Double, cutHz: Double,
              box: Int, private val onBit: (Boolean) -> Unit) {
    private val taps = P25Demod.lowPass(cutHz)
    private val firR = DoubleArray(taps.size); private val firI = DoubleArray(taps.size); private var firAt = 0
    private var lastR = 0.0; private var lastI = 0.0
    private val ring = DoubleArray(box); private var ringAt = 0; private var ringSum = 0.0
    private val baseband = P25Record.Baseband(offsetHz, inputRate, onSample = ::channelSample)
    private val rate = baseband.rate
    private val clock = SymbolClock(rate, baud)
    private var sum = 0.0; private var n = 0
    private var high = deviationHz; private var low = -deviationHz

    /** Halfway between the tones: how far the carrier is from where it was expected. */
    val centreHz get() = (high + low) / 2

    /** Unsigned 8-bit I/Q as the dongle delivers it: [count] complex samples from [buf]. */
    fun feed(buf: ByteArray, count: Int) = baseband.feed(buf, count)

    private fun channelSample(r: Double, i: Double) {
        firR[firAt] = r; firI[firAt] = i
        var yr = 0.0; var yi = 0.0; var j = firAt
        for (t in taps) { yr += t * firR[j]; yi += t * firI[j]; if (--j < 0) j = taps.size - 1 }
        if (++firAt == taps.size) firAt = 0
        val hz = kotlin.math.atan2(yi * lastR - yr * lastI, yr * lastR + yi * lastI) * rate / (2 * Math.PI)
        lastR = yr; lastI = yi
        ringSum += hz - ring[ringAt]; ring[ringAt] = hz; if (++ringAt == ring.size) ringAt = 0
        val x = ringSum / ring.size - centreHz
        if (clock.mid) { sum += x; n++ }
        clock.crossed(x, CLOCK_RATE)
        if (!clock.advance()) return
        val v = if (n > 0) sum / n else 0.0
        sum = 0.0; n = 0
        // Each tone's own average, in Hz; never closer together or farther out than a real signal's.
        val at = v + centreHz
        if (v > 0) high += (at - high) * LEVEL_RATE else low += (at - low) * LEVEL_RATE
        if (high - low < deviationHz) { val c = centreHz; high = c + deviationHz / 2; low = c - deviationHz / 2 }
        if (kotlin.math.abs(centreHz) > MAX_CENTRE * deviationHz) { high = deviationHz; low = -deviationHz }
        onBit(v > 0)
    }

    private companion object {
        const val CLOCK_RATE = 0.05
        const val LEVEL_RATE = 1 / 40.0
        const val MAX_CENTRE = 1.2
    }
}
