package com.rfsentinel.app.usb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Raw I/Q on MT7921AU: firmware patch, command payloads, IQB2 blocks and the spectrum. */
class Mt7921IqTest {

    @Test
    fun patchesTheShippedFirmwareToTheIqBuild() {
        val f = File("src/full/assets/usbwifi/WIFI_RAM_CODE_MT7961_1.bin")
        assertTrue(f.isFile)
        val stock = f.readBytes()
        val iq = Mt7921Iq.patch(stock)
        assertNotNull(iq)
        assertEquals(Mt7921Iq.IQ_SHA256, Firmware.sha256(iq!!))
        assertEquals(Mt7921Iq.STOCK_SHA256, Firmware.sha256(stock)) // the input is untouched
        assertEquals(1600, stock.indices.count { stock[it] != iq[it] } + countSame(stock, iq))
        // Any other file: refused, never half-patched.
        assertNull(Mt7921Iq.patch(stock.copyOf().also { it[100] = (it[100] + 1).toByte() }))
    }

    /** Patch bytes that happen to equal the stock byte (the patch writes 1,600 bytes, some unchanged). */
    private fun countSame(stock: ByteArray, iq: ByteArray): Int {
        val runs = listOf(0x0017a0 to 4, 0x00bdc2 to 4, 0x0476be to 10, 0x047866 to 2, 0x057770 to 14, 0x057fbc to 1552,
            0x058c0c to 4, 0x0c15c7 to 10)
        return runs.sumOf { (o, n) -> (o until o + n).count { stock[it] == iq[it] } }
    }

    @Test
    fun spectrumControlLayout() {
        val arm = Mt7921Iq.spectrumCtrl(Mt7921Iq.CTRL_SET_PARAM, true)
        assertEquals(4 + 0x50 + 0x30, arm.size)
        assertEquals(0, Mt7921Iq.le32(arm, 0))
        assertEquals(1, Mt7921Iq.le32(arm, 4))          // trigger
        assertEquals(1, Mt7921Iq.le32(arm, 8))          // ring capture
        assertEquals(-1, Mt7921Iq.le32(arm, 12))        // no trigger event
        assertEquals(0x17141006, Mt7921Iq.le32(arm, 16))
        assertEquals(0x4000, Mt7921Iq.le32(arm, 20))
        assertEquals(1024, Mt7921Iq.le32(arm, 24))
        assertEquals(0, Mt7921Iq.le32(arm, 4 + 0x28))   // bw 0: 40 MS/s tap
        val stop = Mt7921Iq.spectrumCtrl(Mt7921Iq.CTRL_SET_PARAM, false)
        assertEquals(0, Mt7921Iq.le32(stop, 4))
        assertEquals(2, Mt7921Iq.le32(Mt7921Iq.spectrumCtrl(Mt7921Iq.CTRL_DUMP, false), 0))
        assertEquals(0xED or (0x56 shl 8), Mt7921uMonitor.extCmd(Mt7921Iq.EXT_SPECTRUM_CTRL))
    }

    @Test
    fun controlBlockAndRegisters() {
        val ctl = Mt7921Iq.ctlBlock(12345)
        assertEquals(8, ctl.size)
        assertEquals(0x36445149, ctl[0]); assertEquals(0xe0200000.toInt(), ctl[1]); assertEquals(0x10000, ctl[2])
        assertEquals(8192, ctl[3]); assertEquals(1 or (2 shl 1) or (5 shl 4), ctl[4]); assertEquals(12345, ctl[6])
        assertEquals(0x3ffc, Mt7921Iq.RING_END)
        assertEquals(0x80000013.toInt() or 0x1200, Mt7921Iq.denseMode(0x12ff))
        assertEquals(0x30000000 or (1 shl 23) or (3 shl 18) or (12 shl 8), Mt7921Iq.denseMux(0x3fffffff))
    }

    @Test
    fun fortyMegahertzTuning() {
        assertEquals(1 to 3, Mt7921Iq.channels(2422))
        assertEquals(5 to 7, Mt7921Iq.channels(2442))
        assertEquals(9 to 11, Mt7921Iq.channels(2462))
        val sn = Mt7921uMonitor.snifferConfigPayload(0, 5, 7)
        assertEquals(1, sn[10].toInt()); assertEquals(0, sn[11].toInt()); assertEquals(5, sn[12].toInt())
        assertEquals(1, sn[13].toInt()); assertEquals(7, sn[14].toInt()); assertEquals(1, sn[16].toInt())
        assertEquals(0, Mt7921uMonitor.snifferConfigPayload(0, 6)[13].toInt()) // 20 MHz unchanged
        val ci = Mt7921uMonitor.chanInfoPayload(0, 5, center = 7, bw = 1)
        assertArrayEquals(byteArrayOf(5, 7, 1, 2, 2), ci.copyOfRange(0, 5))
    }

    @Test
    fun parsesIqb2Blocks() {
        val n = 36 + 32 + 8192
        val b = block(n, payload = 8192, gen = 77)
        val blk = Mt7921Iq.block(b, n)!!
        assertEquals(68, blk.from); assertEquals(8192, blk.len); assertEquals(77, blk.generation)
        assertEquals(-1, Mt7921Iq.block(b, n - 1)!!.len)                       // payload past the transfer: malformed
        assertNull(Mt7921Iq.block(b.copyOf().also { it[36] = 0 }, n))          // not IQB2
        assertNull(Mt7921Iq.block(b.copyOf().also { it[32] = 0x51 }, n))       // other ext event
    }

    @Test
    fun toneLandsAtItsFrequency() {
        // A tone 6 MHz above the 2442 MHz centre: the peak at 2448 MHz, 30 dB or more above the rest of the slice.
        val look = Mt7921Iq.LOOKS[1]
        val n = 36 + 32 + 8192
        val b = block(n, payload = 8192, gen = 1)
        for (k in 0 until 2048) {
            val ph = 2 * PI * 6e6 * k / Mt7921Iq.RATE
            val i = (cos(ph) * 4000).roundToInt() and 0x3fff; val q = (sin(ph) * 4000).roundToInt() and 0x3fff
            val w = (i shl 16) or q
            val o = 68 + 4 * k
            b[o] = w.toByte(); b[o + 1] = (w ushr 8).toByte(); b[o + 2] = (w ushr 16).toByte(); b[o + 3] = (w ushr 24).toByte()
        }
        val d = Mt7921Iq.Dwell(look, 0, 120)
        for (t in 0 until 120 step 10) d.add(b, 68, 8192, t.toLong())
        val (peak, steady) = d.finish()!!
        assertNotNull(steady)
        assertTrue(peak.startHz >= 2_428_900_000L && peak.endHz <= 2_455_100_000L)
        val top = peak.db.indices.maxByOrNull { peak.db[it] }!!
        val hz = peak.startHz + (top + 0.5) * (peak.endHz - peak.startHz) / peak.db.size
        assertEquals(2_448_000_000.0, hz, 80_000.0)
        val median = peak.db.sorted()[peak.db.size / 2]
        assertTrue(peak.db[top] - median > 30)
        assertEquals(0, d.garbage)
    }

    /** [count] blocks over 120 ms, a narrow signal in cell [cell] of the blocks [on]. */
    private fun blocks(count: Int, vararg signals: Pair<Int, IntRange>) = List(count) { i ->
        FloatArray(78) { c -> if (signals.any { (cell, on) -> c == cell && i in on }) 25f else (c * 7 + i) % 5 - 2f }
    }

    @Test
    fun slowHopsAreTimedAndBluetoothIsNot() {
        // 240 blocks in 120 ms: half a millisecond each.
        val found = Mt7921Iq.longBursts(blocks(240, 10 to (0..24), 40 to (30..59), 60 to (100..105)), 120)
        assertEquals(listOf(10 to 12, 40 to 15), found.map { it.cell to it.ms }) // 12.5 and 15 ms; the 3 ms packet is out
        // One block that misses doesn't cut a signal in two; a longer gap does.
        assertEquals(1, Mt7921Iq.longBursts(blocks(240, 10 to (0..10), 10 to (12..24)), 120).size)
        assertTrue(Mt7921Iq.longBursts(blocks(240, 10 to (0..8), 10 to (12..20)), 120).isEmpty())
        // Too few blocks for a time axis.
        assertTrue(Mt7921Iq.longBursts(blocks(10, 10 to (0..9)), 120).isEmpty())
    }

    @Test
    fun timeSlotsOnOneChannelAreHeld() {
        // 12 ms of every 48 on one channel: 12 ms bursts, held 108 ms. Two on a channel can be chance: not held.
        assertEquals(listOf(12 to 108), Mt7921Iq.longBursts(blocks(240, 10 to (0..23), 10 to (96..119), 10 to (192..215)), 120).map { it.ms to it.held })
        assertEquals(listOf(12 to 12), Mt7921Iq.longBursts(blocks(240, 10 to (0..23), 10 to (192..215)), 120).map { it.ms to it.held })
    }

    @Test
    fun wideSignalIsNoNarrowBurst() {
        val wifi = List(240) { FloatArray(78) { c -> if (c in 20..52) 25f else 0f } }
        assertTrue(Mt7921Iq.longBursts(wifi, 120).isEmpty())
    }

    @Test
    fun burstLandsAtItsFrequency() {
        val look = Mt7921Iq.LOOKS[1]
        val n = 36 + 32 + 8192
        val tone = block(n, payload = 8192, gen = 1); val quiet = tone.copyOf()
        val rnd = java.util.Random(1)
        for (k in 0 until 2048) {
            val ph = 2 * PI * 6e6 * k / Mt7921Iq.RATE
            fun put(b: ByteArray, i: Int, q: Int) {
                val w = ((i and 0x3fff) shl 16) or (q and 0x3fff); val o = 68 + 4 * k
                b[o] = w.toByte(); b[o + 1] = (w ushr 8).toByte(); b[o + 2] = (w ushr 16).toByte(); b[o + 3] = (w ushr 24).toByte()
            }
            val ni = (rnd.nextGaussian() * 20).roundToInt(); val nq = (rnd.nextGaussian() * 20).roundToInt()
            put(quiet, ni, nq); put(tone, (cos(ph) * 2000).roundToInt() + ni, (sin(ph) * 2000).roundToInt() + nq)
        }
        val store = ByteArray(20_000)
        val d = Mt7921Iq.Dwell(look, 0, 120, store)
        for (i in 0 until 240) d.add(if (i in 50..89) tone else quiet, 68, 8192, i / 2L)
        assertEquals(16_384, d.stored) // whole blocks only, as they came
        assertEquals(quiet.copyOfRange(68, 68 + 8192).toList(), store.copyOfRange(8192, 16_384).toList())
        val b = d.bursts(120).single()
        assertEquals(2_448_000_000.0, b.centerHz.toDouble(), 400_000.0)
        assertEquals(20, b.ms)
    }

    private fun block(n: Int, payload: Int, gen: Int): ByteArray {
        val b = ByteArray(n)
        b[28] = 0xED.toByte(); b[32] = 0x50
        fun put(i: Int, v: Int) { b[i] = v.toByte(); b[i + 1] = (v ushr 8).toByte(); b[i + 2] = (v ushr 16).toByte(); b[i + 3] = (v ushr 24).toByte() }
        put(36, 0x32425149); b[40] = 1; b[42] = 32; put(44, payload); put(48, 1); put(60, gen)
        return b
    }
}
