package com.rfsentinel.app.usb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** AR9271 spectral scan against Linux ath9k: register writes, report layouts and a dwell's bursts. No real adapter was used. */
class Ar9271SpectralTest {

    private val S = Ar9271Spectral

    /** 56 bins, their summary and 3 bytes of radar info, as struct fft_sample_ht20 / ath_ht20_mag_info lay them out. */
    private fun report(bins: IntArray, exp: Int = 1, max: Int = bins.max() shl exp, where: Int = bins.indexOf(bins.max()), last: Int = 0x10): ByteArray {
        val at = (where - 28) and 0x3f
        val info = intArrayOf((max and 3) shl 6, (max shr 2) and 0xff, ((max shr 10) and 3) or (at shl 2), exp, 0, 0, last)
        return (bins + info).map { it.toByte() }.toByteArray()
    }

    private fun bins(peak: Int = 40, level: Int = 100) = IntArray(56) { if (it == peak) level else 3 + it % 2 }
    private fun read(b: ByteArray) = mutableListOf<FloatArray>().also { l -> S.samples(b, 0, b.size) { l += it } }

    @Test
    fun startAndStopWriteWhatLinuxWrites() {
        val regs = HashMap<Int, Int>().apply { put(S.SCAN, 0x0ABCDEF0); put(S.RADAR_0, 0x1234); put(S.PHY_ERR, 0x4); put(S.RXCFG, 0x8) }
        val before = HashMap(regs); val order = mutableListOf<Int>()
        val rmw = { a: Int, set: Int, clr: Int -> order += a; regs[a] = (regs.getValue(a) and clr.inv()) or set }
        S.start(rmw)
        assertEquals("the scan starts last", S.SCAN, order.last())
        assertTrue(regs.getValue(S.RADAR_0) < 0) // AR_PHY_RADAR_0_FFT_ENA
        // Enabled, active, FFT period 2 (bits 4-7), period 0x40 (8-15), count 0 = no end (16-27), short repeat (28), as PHY errors (30).
        assertEquals(0x50004023, regs.getValue(S.SCAN))
        assertEquals(0x4 or 0x20 or 0x20000 or 0x2000000, regs.getValue(S.PHY_ERR))
        S.stop(rmw)
        assertEquals("not running", 0, regs.getValue(S.SCAN) and 3)
        for (a in listOf(S.RADAR_0, S.PHY_ERR, S.RXCFG)) assertEquals("0x%x as before".format(a), before[a], regs[a])
    }

    @Test
    fun onlySpectralPhyErrorsAreReports() {
        for (e in listOf(5, 36, 38)) assertTrue(S.isReport(0x02, e, 63))
        assertFalse("another PHY error", S.isReport(0x02, 17, 63))
        assertTrue("a bad checksum at a report's length", S.isReport(0x01, 0, 63))
        assertFalse(S.isReport(0x01, 0, 200))
        assertFalse("a good frame", S.isReport(0, 5, 63))
    }

    @Test
    fun aReportGivesItsBinsScaledByTheExponent() {
        val b = report(bins())
        assertEquals(63, b.size)
        val s = read(b).single()
        assertEquals(200f, s[40], 0f); assertEquals(6f, s[0], 0f)
        assertEquals("the blind centre is filled in", (s[27] + s[29]) / 2, s[28], 0f)
    }

    @Test
    fun theFourLengthsOfTheMacBugReadTheSame() {
        val good = report(bins())
        val want = read(good).single()
        fun same(b: ByteArray, from: Int = 0) = assertArrayEquals("length ${b.size}", want.copyOfRange(from, 56), read(b).single().copyOfRange(from, 56), 0f)
        // One added after bin 30 and one after 31; the first byte lost; both (ath_cmn_copy_fft_frame).
        val extra = good.copyOfRange(0, 30) + byteArrayOf(77, good[30], 77) + good.copyOfRange(31, good.size)
        assertEquals(65, extra.size); same(extra)
        assertEquals(62, good.copyOfRange(1, 63).size); same(good.copyOfRange(1, 63), from = 1)
        val both = good.copyOfRange(1, 31) + byteArrayOf(77, good[31], 77) + good.copyOfRange(32, good.size)
        assertEquals(64, both.size); same(both, from = 1)
    }

    @Test
    fun brokenReportsAreRefused() {
        assertTrue("not marked spectral", read(report(bins(), last = 0)).isEmpty())
        assertTrue("wrong maximum", read(report(bins(), max = 40)).isEmpty())
        assertTrue("wrong place", read(report(bins(), where = 10)).isEmpty())
        assertTrue("too short", read(ByteArray(20) { 0x10 }).isEmpty())
        assertTrue("all zero", read(report(IntArray(56))).isEmpty())
    }

    @Test
    fun severalSamplesInOneReportAreAllRead() {
        val a = report(bins(peak = 10)).copyOf(60); val b = report(bins(peak = 45))
        val got = read(a + b)
        assertEquals(2, got.size)
        assertEquals(200f, got[0][10], 0f); assertEquals(200f, got[1][45], 0f)
        // Junk in front of the second one: found again byte by byte.
        for (junk in 1..11) assertEquals("$junk bytes", 200f, read(a + ByteArray(junk) { 0x7f } + b)[1][45], 0f)
    }

    @Test
    fun aSignalHoldingOneChannelIsABurstAtItsFrequency() {
        val (ch, look) = S.LOOKS[2]
        assertEquals(7, ch); assertEquals(2442, look.centerMhz)
        val d = Ar9271Spectral.Dwell(look, 0L, S.DWELL_MS)
        val quiet = FloatArray(56) { 3f }; val on = quiet.copyOf().also { it[40] = 100f }
        for (i in 0 until 240) d.add(if (i in 100 until 140) on else quiet, -60, i / 2L) // 20 ms of 120
        assertEquals(240, d.samples)
        val b = d.bursts(S.DWELL_MS).single()
        assertEquals("bin 40 is 12 bins over the centre", 2_442_000_000.0 + 12 * S.BIN_HZ, b.centerHz.toDouble(), S.BIN_HZ)
        assertTrue("${b.ms} ms", b.ms in 18..22)
        assertTrue(d.wide().isEmpty())
        val (peak, steady) = d.finish()!!
        assertEquals(48, peak.db.size)
        assertEquals("the same bin in the spectrum", 40 - 4, peak.db.indices.maxBy { peak.db[it] })
        assertNotNull(steady)
        assertNull(Ar9271Spectral.Dwell(look, 0L, S.DWELL_MS).finish())
    }

    @Test
    fun theReceiveStreamHandsReportsOverOnlyDuringADwell() {
        val rep = report(bins())
        val rs = ByteArray(40); rs[9] = rep.size.toByte(); rs[10] = 0x02; rs[11] = 38; rs[12] = 20
        val pay = rs + rep
        val pkt = byteArrayOf(3, 0, 0, pay.size.toByte(), 0, 0, 0, 0) + pay
        val s = byteArrayOf(pkt.size.toByte(), 0, 0x00, 0x4e) + pkt + ByteArray((4 - pkt.size % 4) % 4)
        var bad = 0; var frames = 0; val got = mutableListOf<Triple<Int, Int, Int?>>()
        Ar9271Monitor.forEachFrame(s, s.size, -95, { bad++ }) { _, _, _ -> frames++ }
        assertEquals("a PHY error the rest of the time", 1, bad)
        Ar9271Monitor.forEachFrame(s, s.size, -95, { bad++ }, { a, n, r -> got += Triple(a, n, r) }) { _, _, _ -> frames++ }
        assertEquals(1, bad); assertEquals(0, frames)
        val (at, len, dbm) = got.single()
        assertEquals(63, len); assertEquals(-75, dbm)
        assertEquals(1, S.samples(s, at, len) {})
    }
}
