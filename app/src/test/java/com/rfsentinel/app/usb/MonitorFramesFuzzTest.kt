package com.rfsentinel.app.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Hostile input: whatever is on the air or in a USB transfer, a parser never throws and never reads past the data. */
class MonitorFramesFuzzTest {

    private val r = Random(20)

    /** A random body whose first bytes often look like a real 802.11 frame, with plausible and broken elements. */
    private fun frame(): ByteArray {
        val b = r.nextBytes(r.nextInt(0, 400))
        if (b.size > 24 && r.nextInt(4) != 0) {
            b[0] = (listOf(0x80, 0x50, 0x40, 0x00, 0x20, 0xB0, 0xC0, 0xA0, 0x08, 0x88, 0xD4)[r.nextInt(11)]).toByte()
            for (at in intArrayOf(4, 10, 16)) b[at] = (b[at].toInt() and 0xFE).toByte()
            var i = if (b[0].toInt() and 0xff in setOf(0x80, 0x50)) 36 else 24
            while (i + 2 < b.size) { // elements the parsers look into, mostly with a length that fits
                b[i] = (listOf(0, 1, 3, 45, 48, 61, 127, 191, 221, 255)[r.nextInt(10)]).toByte()
                val len = r.nextInt(0, 40)
                b[i + 1] = (if (r.nextInt(20) == 0) 255 else len).toByte()
                if (b[i].toInt() and 0xff == 221 && i + 6 < b.size) byteArrayOf(0, 0x50, 0xF2.toByte(), if (r.nextBoolean()) 4 else 1).copyInto(b, i + 2)
                i += 2 + len
            }
        }
        return b
    }

    @Test
    fun randomFramesNeverThrow() {
        val m = MonitorFrames()
        repeat(60_000) { n ->
            val f = frame()
            // The frame sits inside a larger USB buffer, and its announced end can be wrong.
            val d = r.nextInt(0, 40)
            val b = ByteArray(d + f.size + r.nextInt(0, 8)).also { f.copyInto(it, d) }
            val end = d + f.size + (if (r.nextInt(10) == 0) r.nextInt(-30, 30) else 0)
            m.frame(b, d, end, r.nextInt(0, 200), if (r.nextBoolean()) r.nextInt(-110, 10) else null, now = n * 5L)
            if (n % 5000 == 0) m.drain(n * 5L, 10_000)
        }
        assertTrue(m.tracked > 0)
    }

    @Test
    fun randomTransfersNeverThrow() {
        val sink = MonitorFrames(); val ppdu = Rtl8852auMonitor.PpduQueue()
        repeat(40_000) {
            val b = r.nextBytes(r.nextInt(0, 600))
            // Lengths that fit, so the parsers get past their first check.
            if (b.size > 40) { b[1] = (r.nextInt(0, 3)).toByte(); if (r.nextBoolean()) { b[0] = (b.size - 8).toByte(); b[1] = ((b.size - 8) shr 8).toByte() } }
            val n = if (r.nextInt(4) == 0) r.nextInt(0, b.size + 1) else b.size
            fun inside(s: Int, e: Int) = assertTrue("$s..$e of $n", s in 0..e && e <= n)
            Mt7612uMonitor.parseRx(b.copyOf(), n)?.let { inside(it.start, it.end) }
            Rt3070Monitor.forEachFrame(b, n, 0, 0) { s, e, _ -> inside(s, e) }
            Rtl8187Monitor.parseRx(b, n, r.nextBoolean())?.let { inside(it.start, it.end) }
            Rtl8814auMonitor.forEachFrame(b, n) { s, e, _, _, _ -> inside(s, e) }
            Rtl8822buMonitor.parseRxBuf(b, n, 6, true, sink)
            Rtl8852auMonitor.parseRxBuf(b, n, 6, sink, ppdu)
            if (b.size > 4) { b[2] = 0; b[3] = 0x4e }
            Ar9271Monitor.forEachFrame(b, n, -95) { s, e, _ -> inside(s, e) }
        }
    }

    @Test
    fun aFloodOfRandomAddressesStaysBounded() {
        val m = MonitorFrames()
        val probe = ByteArray(40).also { it[0] = 0x40; it[24] = 0; it[25] = 5 }
        repeat(30_000) { n ->
            for (k in 0 until 4) probe[11 + k] = (n shr (8 * k)).toByte()
            probe[10] = 0x02
            m.frame(probe, 0, probe.size, 6, -60, now = 1_000L + n / 10)
        }
        assertTrue("${m.tracked} tracked", m.tracked in 1_000..10_000)
        // The newest are the ones kept.
        assertTrue(m.drain(4_000L, 10_000).any { it.mac == "02:2f:75:00:00:00" })
        assertEquals(m.tracked, m.drain(4_000L, 10_000).size)
    }
}
