package com.rfsentinel.app.sdr

import org.junit.Assume.assumeTrue
import org.junit.Test

/** Decode rates of [Dmr] and [Nxdn] on noisy, off-tune and off-clock signals. Off by default: DIGITAL_BENCH=1. */
class DigitalBenchTest {

    private fun speech(seed: Int): IntArray { val r = java.util.Random(seed.toLong()); return IntArray(49) { r.nextInt(2) }.also { for (i in intArrayOf(0, 1, 2, 3, 37, 38, 39)) it[i] = 0; it[2] = 1; it[39] = 1 } }

    private class Score { var sent = 0; var right = 0; var played = 0; var wrong = 0; var ids = 0; var badIds = 0; var calls = 0
        override fun toString() = "%5.1f%% voice right, %5.1f%% played, %4.1f%% bits wrong, IDs %d/%d, wrong IDs %d".format(100.0 * right / sent, 100.0 * played / sent, 100.0 * wrong / maxOf(1, played * 49), ids, calls, badIds) }

    private fun Score.voice(got: IntArray, sent: IntArray) { played++; val e = got.indices.count { got[it] != sent[it] }; wrong += e; if (e == 0) right++ }

    private val cases = listOf(20.0, 14.0, 12.0, 10.0, 9.0, 8.0, 7.0, 6.0).map { Triple(it, 0.0, 0.0) } +
        listOf(Triple(11.0, 500.0, 0.0), Triple(11.0, 1500.0, 0.0), Triple(11.0, -1500.0, 0.0), Triple(11.0, 0.0, 100.0), Triple(11.0, 0.0, -100.0))

    private fun dmr(cn: Double, off: Double, ppm: Double): Score {
        val s = Score()
        for (seed in 1..CALLS) {
            val sp = speech(seed); val lc = DmrTest.embeddedLc(0, 1234, 567)
            val sym = ArrayList<Int>(); repeat(400) { sym += 0 }
            for (b in (0 until 4).flatMap { DmrTest.superframe(sp, 0, lc) }) { for (x in b) sym += DigitalAir.symbol(x); repeat(Dmr.FRAME - Dmr.BURST) { sym += 0 } }
            repeat(500) { sym += 0 }
            lateinit var d: Dmr
            d = Dmr(32_000) { s.voice(d.ambe.bits, sp) }
            DigitalAir.hear(sym.toIntArray(), Dmr.BAUD, 648.0, cn, off, ppm, seed) { d.sample(it) }
            s.sent += 72; s.calls++
            if (d.source == 567 && d.destination == 1234) s.ids++ else if (d.source >= 0) s.badIds++
        }
        return s
    }

    private fun nxdn(baud: Int, hz: Double, cn: Double, off: Double, ppm: Double): Score {
        val s = Score()
        for (seed in 1..CALLS) {
            val sp = speech(seed); val msg = NxdnTest.vcall(0)
            val sym = NxdnTest.symbols(List(16) { NxdnTest.voiceFrame(it % 4, msg, sp) }).toIntArray()
            lateinit var d: Nxdn
            d = Nxdn(32_000) { s.voice(d.ambe.bits, sp) }
            DigitalAir.hear(sym, baud, hz, cn, off, ppm, seed) { d.sample(it) }
            s.sent += 64; s.calls++
            if (d.source == 1 && d.destination == 0) s.ids++ else if (d.source >= 0) s.badIds++
        }
        return s
    }

    @Test
    fun decodeRates() {
        assumeTrue(System.getenv("DIGITAL_BENCH") != null)
        for ((cn, off, ppm) in cases) println("DMR    C/N %4.1f dB, %5.0f Hz, %4.0f ppm: %s".format(cn, off, ppm, dmr(cn, off, ppm)))
        if (System.getenv("DIGITAL_BENCH") == "dmr") return
        for ((cn, off, ppm) in cases) (cn - 3).let { c -> println("NXDN48 C/N %4.1f dB, %5.0f Hz, %4.0f ppm: %s".format(c, off, ppm, nxdn(2400, 350.0, c, off, ppm))) }
        for ((cn, off, ppm) in cases) println("NXDN96 C/N %4.1f dB, %5.0f Hz, %4.0f ppm: %s".format(cn, off, ppm, nxdn(4800, 800.0, cn, off, ppm)))
    }

    private companion object { const val CALLS = 6 }
}
