package com.rfsentinel.app.sdr

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin

class HackRfTest {
    private val sent = ArrayList<HackRfRx.Gains>()
    private fun rx(manual: () -> HackRfRx.Gains? = { null }) = HackRfRx({}, manual) { sent += it; true }.apply { halved = true; rawRate = 7_680_000 }

    /** [count] raw samples: noise of [rms] steps on I and on Q, and a carrier of [amp] steps, [hz] off the centre at 3.84 MS/s. */
    private fun raw(count: Int, rms: Double, amp: Double = 0.0, hz: Double = 250_000.0): ByteArray {
        val rnd = java.util.Random(3)
        return ByteArray(count * 2) { b ->
            val p = 2 * PI * hz * (b / 2) / 3_840_000
            (rnd.nextGaussian() * rms + amp * (if (b % 2 == 0) cos(p) else sin(p))).roundToInt().coerceIn(-128, 127).toByte()
        }
    }

    @Test fun `half the samples come out unsigned, whatever the read sizes`() {
        val src = raw(4_096, 20.0, 60.0)
        val whole = ByteArray(8_192); val parts = ByteArray(8_192)
        assertEquals(4_096, rx().process(src, src.size, whole))
        val r = rx(); var at = 0
        for (k in 0 until 8) at += r.process(src.copyOfRange(k * 1_024, (k + 1) * 1_024), 1_024, parts, at)
        assertEquals(4_096, at)
        assertArrayEquals(whole, parts)
        // Full scale stays full scale, and silence is the RTL-SDR's middle.
        val dst = ByteArray(64)
        rx().process(ByteArray(128) { 127 }, 128, dst); assertEquals(255, dst[60].toInt() and 0xff)
        rx().process(ByteArray(128) { -128 }, 128, dst); assertEquals(0, dst[60].toInt() and 0xff)
        rx().process(ByteArray(128), 128, dst); assertEquals(128, dst[60].toInt() and 0xff)
    }

    @Test fun `at the full rate only the sign bit changes`() {
        val dst = ByteArray(4)
        assertEquals(4, rx().apply { halved = false }.process(byteArrayOf(0, -128, 127, -1), 4, dst))
        assertArrayEquals(byteArrayOf(-128, 0, -1, 127), dst)
    }

    @Test fun `a signal that would fold onto a channel is filtered out, one in the band is not`() {
        fun out(hz: Double): Double {
            val dst = ByteArray(16_384)
            val src = raw(16_384, 0.0, 100.0, hz)
            val n = rx().process(src, src.size, dst)
            return 10 * log10((64 until n).sumOf { k -> ((dst[k].toInt() and 0xff) - 128.0).let { it * it } } / (n - 64) * 2 / 10_000)
        }
        assertTrue("250 kHz: ${out(250e3)}", out(250e3) > -0.3)
        assertTrue("800 kHz: ${out(800e3)}", out(800e3) > -4.0)
        assertTrue("1.67 MHz: ${out(1.67e6)}", out(1.67e6) < -40.0) // folds onto 250 kHz
    }

    /** Feeds windows of the ADC's view at the gain in use until it settles; the totals it went through. */
    private fun settle(r: HackRfRx, windows: Int = 40, view: (Double) -> ByteArray): List<Int> = List(windows) {
        var g = r.gains!!.db
        var b = view(10.0.pow20(g))
        repeat(12) {
            if (r.gains!!.db != g) { g = r.gains!!.db; b = view(10.0.pow20(g)) } // the samples follow the gain
            r.process(b, b.size, ByteArray(b.size))
        }
        r.gains!!.db
    }
    private fun Double.pow20(db: Int) = Math.pow(this, db / 20.0)

    @Test fun `the gain rises until the noise covers a few steps, then stays`() {
        val r = rx(); r.request(297); r.tuned(850_000_000L)
        val noise = 4.0 / 10.0.pow20(78)
        val path = settle(r) { raw(65_536, noise * it) }
        assertTrue("$path", path.last() in 72..84)
        assertEquals("settled: $path", 1, path.takeLast(20).toSet().size)
        assertTrue("amp never on by itself", sent.none { it.amp })
    }

    @Test fun `a strong transmitter brings the gain down and it comes back after`() {
        val r = rx(); r.request(297); r.tuned(850_000_000L)
        val noise = 4.0 / 10.0.pow20(78)
        val quiet = settle(r) { raw(65_536, noise * it) }.last()
        val loud = settle(r) { raw(65_536, noise * it, 2_000 * noise * it) }
        assertTrue("$loud", loud.last() <= quiet - 20)
        assertEquals("no hunting up and down: $loud", 1, loud.takeLast(20).toSet().size)
        assertTrue(settle(r) { raw(65_536, noise * it) }.last() >= quiet - 6)
        // Another band has its own gain.
        settle(r) { raw(65_536, noise * it, 2_000 * noise * it) }
        r.tuned(155_000_000L); assertEquals(56, r.gains!!.db)
        r.tuned(850_000_000L); assertTrue(r.gains!!.db < quiet)
    }

    @Test fun `a strong channel leaves the quiet stretches of a scan at their own gain`() {
        val r = rx(); r.request(297)
        val noise = 4.0 / 10.0.pow20(78)
        fun visit(hz: Long, loud: Boolean) { // what a scan step reads
            r.tuned(hz)
            val b = raw(16_384, noise * 10.0.pow20(r.gains!!.db), if (loud) 800 * noise * 10.0.pow20(r.gains!!.db) else 0.0)
            repeat(8) { r.process(b, b.size, ByteArray(b.size)) }
        }
        repeat(3) { visit(852_000_000L, true); visit(852_750_000L, false); visit(853_500_000L, false) }
        r.tuned(852_000_000L); val strong = r.gains!!.db
        r.tuned(852_750_000L); val quiet = r.gains!!.db // at once, before a sample is measured
        assertTrue("$strong $quiet", quiet in 72..84 && strong <= quiet - 20)
        r.tuned(854_250_000L); assertTrue("a new stretch starts from its neighbour's", r.gains!!.db in 72..84)
    }

    @Test fun `beside a strong signal the gain comes down no further than needed`() {
        val r = rx(); r.request(297); r.tuned(850_000_000L)
        val noise = 4.0 / 10.0.pow20(78)
        val g = settle(r) { raw(65_536, noise * it, 300 * noise * it) }.last()
        val rms = 300 * noise * 10.0.pow20(g) / Math.sqrt(2.0)
        assertTrue("$g dB, $rms steps", rms in 16.0..32.0)
    }

    @Test fun `after an overload a scan has its gain back within a minute`() {
        var clock = 0L
        val r = HackRfRx({}, now = { clock }) { true }.apply { halved = true; rawRate = 7_680_000 }
        r.request(297); r.tuned(850_000_000L)
        val noise = raw(16_384, 1.5)
        val hit = raw(16_384, 1.5).also { for (k in 0 until 400) it[k] = 127 } // over the clipping limit, but not loud on average
        fun visit(b: ByteArray) { r.tuned(850_000_000L); repeat(4) { r.process(b, b.size, ByteArray(b.size)) }; clock += 4_000_000_000L }
        visit(hit); val low = r.gains!!.db
        assertEquals(50, low)
        visit(noise); assertEquals("held at first", low, r.gains!!.db)
        repeat(10) { visit(noise) }
        assertTrue("${r.gains}", r.gains!!.db > low + 6)
    }

    @Test fun `the caller's lower gain is that much lower, and a dead antenna ends at full gain`() {
        val r = rx(); r.request(297); r.tuned(850_000_000L)
        assertEquals(56, r.gains!!.db)
        r.request(197); assertEquals(46, r.gains!!.db)
        r.request(297)
        assertEquals(HackRfRx.MAX_DB, settle(r) { ByteArray(131_072) }.last())
    }

    @Test fun `gains the radio has, all the way up`() {
        var last = -1
        for (db in 0..HackRfRx.MAX_DB step 2) {
            val g = HackRfRx.split(db)
            assertTrue("$g", g.lna in 0..40 && g.lna % 8 == 0 && g.vga in 0..62 && g.vga % 2 == 0 && !g.amp)
            assertEquals(db, g.db); assertTrue(g.db > last); last = g.db
        }
    }

    @Test fun `manual gain is used as set, and picked up while listening`() {
        var m: HackRfRx.Gains? = HackRfRx.Gains(24, 10, true)
        val r = rx { m }; r.request(496); r.tuned(850_000_000L)
        assertEquals(m, r.gains)
        settle(r) { ByteArray(131_072) }; assertEquals(m, r.gains)
        m = HackRfRx.Gains(8, 4)
        settle(r) { ByteArray(131_072) }; assertEquals(m, r.gains)
        m = null
        settle(r) { ByteArray(131_072) }; assertFalse(r.gains!!.amp)
    }

    @Test fun `a gain the radio refused is tried again`() {
        var ok = false
        val r = HackRfRx({}) { ok }.apply { halved = true; rawRate = 7_680_000 }
        r.request(297); r.tuned(850_000_000L); assertNull(r.gains)
        ok = true
        r.tuned(850_000_000L); assertEquals(56, r.gains!!.db)
    }

    @Test fun `a PortaPack in its menu is told from one in HackRF mode`() {
        assertTrue(HackRf.isPortaPackMenu(0x1d50, 0x6018)); assertFalse(HackRf.isHackRf(0x1d50, 0x6018))
        assertFalse(HackRf.isPortaPackMenu(0x1d50, 0x6089)); assertTrue(HackRf.isHackRf(0x1d50, 0x6089))
    }
}
