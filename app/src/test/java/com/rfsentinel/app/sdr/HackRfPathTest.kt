package com.rfsentinel.app.sdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The same transmitter through three receivers into the same hunts and decoders: an RTL-SDR, the HackRF as the app drove it up to
 * 2.57 (the RTL-SDR's 29.7 dB as LNA 16 + VGA 12, fixed, pairs averaged), and the HackRF through [HackRfRx].
 *
 * Levels are a model, not a measurement: full scale at the antenna is -60 dBm for the RTL-SDR at 29.7 dB (R820T gain plus its fixed
 * 16.3 dB) and 10 dBm less LNA + VGA for the HackRF (MAX2837 and MAX5864 datasheets, some loss before them); noise figures 7 and
 * 12 dB. Being 10 dB wrong moves the old HackRF's limit by 10 dB; the gap this shows is far larger.
 */
class HackRfPathTest {

    /** [LOW]: the new path held at the old gain, to tell the gain from the rest. */
    private enum class Kind { RTL, OLD, LOW, NEW }

    /** [deviation]: the transmitter's frequency offset in Hz at a time in seconds. */
    private class Radio(val kind: Kind, val dbm: Double, val carrierHz: Long, val deviation: (Double) -> Double) : SdrDevice {
        override val label = kind.name
        override val sampleRate = P25Demod.SAMPLE_RATE
        override val ctlErrors = 0
        override val lost = false
        override val tunerWriteFails = 0
        override val settleReads = if (kind == Kind.RTL) 2 else if (kind == Kind.OLD) 3 else 5
        private val raw = if (kind == Kind.RTL) sampleRate else 2 * sampleRate
        private var tuned = 0L; private var phase = 0.0; private var k = 0; private var wide = ByteArray(0)
        @Volatile var samples = 0L
        /** The antenna level that reaches full scale; a change takes effect after what the HackRF has buffered. */
        private var fullScale = 0.0; private var nextScale = 0.0; private var changeAt = 0L; private var at = 0L
        val rx = HackRfRx({}, { if (kind == Kind.LOW) HackRfRx.Gains(16, 12) else null }) { scale(10.0 - it.db); true }.apply { halved = true; rawRate = 4 * sampleRate }
        private fun scale(dbm: Double) { nextScale = dbm; changeAt = at + (if (kind == Kind.RTL) 0 else 32_768) }
        override fun open() = true
        override fun close() {}
        override fun setSampleRate(rate: Int) {}
        override fun tune(hz: Long): Boolean { tuned = hz; if (kind == Kind.NEW || kind == Kind.LOW) rx.tuned(hz); return true }
        override fun setGain(tenthsDb: Int) = when (kind) {
            Kind.RTL -> scale(-60 + (297 - tenthsDb) / 10.0)
            Kind.OLD -> { // what HackRf.setGain did
                val db = tenthsDb / 10; val lna = ((db - 10) / 8 * 8).coerceIn(0, 40); val vga = ((db - lna) / 2 * 2).coerceIn(0, 62)
                scale(10.0 - lna - vga)
            }
            Kind.LOW, Kind.NEW -> rx.request(tenthsDb)
        }
        override fun resetBuffer() {}

        /** Signed samples, [n] bytes at the radio's own rate. */
        private fun air(out: ByteArray, n: Int, zero: Double) {
            val off = (carrierHz - tuned).toDouble()
            val heard = abs(off) < 875_000 // the baseband filter
            val noiseDbm = if (kind == Kind.RTL) -104.2 else -99.6
            var b = 0
            while (b < n) {
                if (at++ >= changeAt) fullScale = nextScale
                val unit = 128 * 10.0.pow(-fullScale / 20)
                val sigma = unit * NOISE_SCALE[(-noiseDbm * 10).toInt() - 900]
                var i = zero + dcI + NOISE[k++ and MASK] * sigma; var q = zero + dcQ + NOISE[k++ and MASK] * sigma
                if (heard) {
                    phase += 2 * PI * (off + deviation(samples.toDouble() / raw)) / raw
                    if (phase > PI) phase -= 2 * PI
                    val a = unit * amp
                    i += a * cos(phase); q += a * sin(phase)
                }
                samples++
                out[b++] = Math.floor(i + 0.5).coerceIn(-128.0, 127.0).toInt().toByte()
                out[b++] = Math.floor(q + 0.5).coerceIn(-128.0, 127.0).toInt().toByte()
            }
            k += 7 // the noise table never lines up with itself
        }
        private val amp = 10.0.pow(dbm / 20)
        private val dcI = if (kind == Kind.RTL) 0.0 else 5.2; private val dcQ = if (kind == Kind.RTL) 0.0 else -3.7

        @Synchronized override fun read(buf: ByteArray, len: Int): Int {
            if (kind == Kind.RTL) { air(buf, len, -0.5); for (b in 0 until len) buf[b] = (buf[b].toInt() xor 0x80).toByte(); return len }
            if (wide.size < 2 * len) wide = ByteArray(2 * len)
            air(wide, 2 * len, 0.0)
            if (kind != Kind.OLD) return rx.process(wide, 2 * len, buf)
            for (o in 0 until len step 2) for (c in 0..1) buf[o + c] = (((wide[2 * o + c] + wide[2 * o + c + 2]) shr 1) xor 0x80).toByte()
            return len
        }
    }

    private companion object {
        const val MASK = (1 shl 20) - 1
        val NOISE = java.util.Random(11).let { r -> DoubleArray(MASK + 1) { r.nextGaussian() } }
        /** By tenths of a dBm under -90: each of I and Q gets half the noise power, against a carrier's amplitude. */
        val NOISE_SCALE = DoubleArray(200) { 10.0.pow(-(900 + it) / 200.0) / sqrt(2.0) }
        const val P25_HZ = 851_306_250L
        const val PAGER_HZ = 929_612_500L
    }

    private val control = P25TestSignal.SYNC + P25TestSignal.frame(0x293, P25Frame.DUID_TSDU,
        P25TestSignal.block(byteArrayOf(0x3B, 0x00, 0x01, 0xBE.toByte(), 0xE0.toByte(), 0x03, 0xA1.toByte(), 0x10, 0x40, 0x70)),
        P25TestSignal.block(byteArrayOf(0x80.toByte(), 0x00, 0x00, 0x10, 0x05, 0x01, 0x23, 0x0A, 0x0B, 0x0C)))
    private val c4fm = { t: Double -> P25TestSignal.hz(control[(t * P25Demod.SYMBOL_RATE).toLong().mod(control.size)]) }

    private val batches = List(64) { it % 2 } + List(3) { listOf(Pocsag.SYNC) + List(16) { Pocsag.IDLE } }.flatten().flatMap { w -> (31 downTo 0).map { (w ushr it) and 1 } }
    private val pocsag = { t: Double -> if (batches[(t * 1200).toLong().mod(batches.size)] == 1) 4500.0 else -4500.0 }

    /** The whole hunt, scan included: does it end on the control channel? */
    private fun findsP25(kind: Kind, dbm: Int): Boolean {
        val r = Radio(kind, dbm.toDouble(), P25_HZ, c4fm)
        val band = P25Hunt.Band("t", "test", 851_000_000L..853_000_000L)
        return P25Hunt(r, bands = { listOf(band) }).hunt { false }?.let { it.nac == 0x293 && abs(it.hz - P25_HZ) < 1_500 } == true
    }

    private fun findsPager(kind: Kind, dbm: Int): Boolean =
        PagerHunt(Radio(kind, dbm.toDouble(), PAGER_HZ, pocsag)).hunt({ false }) { _, _ -> }?.let { abs(it - PAGER_HZ) < 4_000 } == true

    private fun levels(finds: (Kind, Int) -> Boolean) = Kind.entries.associateWith { k -> (-40 downTo -115 step 5).filter { finds(k, it) } }

    private fun check(what: String, found: Map<Kind, List<Int>>) {
        val table = "$what found at (dBm): $found"
        println(table)
        val weakest = found.mapValues { it.value.minOrNull() ?: 0 }
        assertTrue(table, weakest.getValue(Kind.RTL) <= -105)
        for (k in listOf(Kind.OLD, Kind.LOW)) assertTrue(table, weakest.getValue(k) in -80..-50) // it does hear strong ones
        assertTrue(table, weakest.getValue(Kind.NEW) <= weakest.getValue(Kind.RTL) + 5)
        assertEquals(table, (-40 downTo weakest.getValue(Kind.NEW) step 5).toList(), found[Kind.NEW]) // no hole, strong ones included
    }

    @Test fun `P25 control channel`() = check("P25", levels(::findsP25))
    @Test fun `POCSAG pager`() = check("POCSAG", levels(::findsPager))
}
