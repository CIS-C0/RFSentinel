package com.rfsentinel.app.sdr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** A signal as a dongle hands it over: 8-bit I/Q with noise, [offsetHz] from the tuned centre (the crystal's error included). */
internal class TestRadio(private val rate: Int, seed: Long = 1) {
    private val rnd = java.util.Random(seed)
    val iq = java.io.ByteArrayOutputStream()
    private var phase = 0.0

    /** [n] samples of [amp] whose frequency at sample k is [hz] (k), its strength times [envelope] (k). */
    fun add(n: Int, offsetHz: Double, amp: Double, noise: Double, envelope: (Int) -> Double = { 1.0 }, hz: (Int) -> Double = { 0.0 }) {
        for (k in 0 until n) {
            phase = (phase + 2 * PI * (offsetHz + hz(k)) / rate) % (2 * PI)
            val a = amp * envelope(k)
            iq.write((127.5 + a * cos(phase) + rnd.nextGaussian() * noise).roundToInt().coerceIn(0, 255))
            iq.write((127.5 + a * sin(phase) + rnd.nextGaussian() * noise).roundToInt().coerceIn(0, 255))
        }
    }

    /** Hands it to [feed] a read at a time; prints and returns the CPU milliseconds per second of signal. */
    fun play(what: String, feed: (ByteArray, Int) -> Unit): Double {
        val b = iq.toByteArray(); val xfer = 131_072
        val t0 = System.nanoTime()
        for (at in b.indices step xfer) { val p = b.copyOfRange(at, minOf(b.size, at + xfer)); feed(p, p.size / 2) }
        val ms = (System.nanoTime() - t0) / 1e6 / (b.size / 2.0 / rate)
        println("CPU $what: %.0f ms per second of signal".format(java.util.Locale.US, ms))
        return ms
    }
}

/** A dongle that plays [source] (tuned Hz, sample number, noise source) to I and Q. */
internal class SignalDongle(private val source: (Long, Long) -> Pair<Double, Double>, private val noise: Double = 3.0) : SdrDevice {
    override val label = "fake"
    private var rate = P25Demod.SAMPLE_RATE
    override val sampleRate get() = rate
    override val ctlErrors = 0
    override val lost = false
    override val tunerWriteFails = 0
    override val settleReads = 1
    private val rnd = java.util.Random(3)
    @Volatile private var tuned = 0L
    @Volatile var t = 0L
    override fun open() = true
    override fun close() {}
    override fun setSampleRate(rate: Int) { this.rate = rate }
    override fun tune(hz: Long): Boolean { tuned = hz; return true }
    override fun setGain(tenthsDb: Int) {}
    override fun resetBuffer() {}
    override fun read(buf: ByteArray, len: Int): Int {
        for (k in 0 until len / 2) {
            val (i, q) = source(tuned, t++)
            buf[2 * k] = (127.5 + i + rnd.nextGaussian() * noise).roundToInt().coerceIn(0, 255).toByte()
            buf[2 * k + 1] = (127.5 + q + rnd.nextGaussian() * noise).roundToInt().coerceIn(0, 255).toByte()
        }
        return len
    }
}
