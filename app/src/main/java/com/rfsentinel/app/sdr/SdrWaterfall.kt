package com.rfsentinel.app.sdr

/**
 * Live rows for the radio waterfall screen, handed over from the SDR thread, and built only while
 * that screen listens. Sweeping, a row is one sweep of every watched band (the usable middle of each
 * tuned chunk, side by side); zoomed in ([SdrRadio.tuneHz]), a row is a few milliseconds of the
 * ~2 MHz around one frequency.
 */
object SdrWaterfall {

    /** A stretch of spectrum: [db] evenly spaced from [startHz] to [endHz], in the band named [band]. */
    class Segment(val startHz: Long, val endHz: Long, val db: FloatArray, val band: String?)

    /**
     * One line of the waterfall, segments in frequency order. [tuned]: the fast single-frequency view.
     * [sweep]: the sweep it belongs to; a row with the same number as the last one redraws that line (drawn chunk by chunk).
     */
    class Row(val segments: List<Segment>, val tuned: Boolean, val at: Long, val sweep: Long = -1)

    /** Called on the SDR thread with each new row; null while no screen shows it. */
    @Volatile var listener: ((Row) -> Unit)? = null
    val listening: Boolean get() = listener != null

    /**
     * A row from a background sweep (raw-signal checks of an ESP32, HackRF or USB WiFi adapter): to the screen when it
     * listens, and kept in [SignalLog] either way (the screen's listener keeps what it shows itself).
     */
    fun background(row: Row) {
        val l = listener
        if (l == null) SignalLog.add(row) else l(row)
    }

    /**
     * The middle [halfSpanHz] either side of [centerHz] from one chunk's spectrum [psd] (FFT-shifted,
     * DC at n/2), with the receiver's own spike at the centre levelled to the noise beside it.
     */
    fun segment(centerHz: Long, psd: FloatArray, sampleRate: Int, halfSpanHz: Double, band: String?): Segment {
        val n = psd.size
        val binHz = sampleRate.toDouble() / n
        val half = half(n, sampleRate, halfSpanHz)
        val out = psd.copyOfRange(n / 2 - half, n / 2 + half + 1)
        val guard = maxOf(1, (RadioWatch.DC_GUARD_HZ / binHz).toInt()).coerceAtMost(half - 1)
        val level = minOf(out[half - guard - 1], out[half + guard + 1])
        for (k in half - guard..half + guard) out[k] = level
        val edge = (half * binHz).toLong()
        return Segment(centerHz - edge, centerHz + edge, out, band)
    }

    /** A value that isn't a reading: drawn black and left out of the noise floor. */
    const val NO_DATA = -200f

    /**
     * The same stretch as [segment] for a chunk that gave nothing (didn't tune, or the stream stalled), so every
     * sweep's row keeps the same layout: a row missing a chunk made the screen start over, and looked stuck.
     */
    fun blank(centerHz: Long, sampleRate: Int, halfSpanHz: Double, band: String?, n: Int = 1024): Segment {
        val half = half(n, sampleRate, halfSpanHz)
        val edge = (half * sampleRate.toDouble() / n).toLong()
        return Segment(centerHz - edge, centerHz + edge, FloatArray(2 * half + 1) { NO_DATA }, band)
    }

    private fun half(n: Int, sampleRate: Int, halfSpanHz: Double) = (halfSpanHz / (sampleRate.toDouble() / n)).toInt().coerceIn(1, n / 2 - 1)
}
