package com.rfsentinel.app.sdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HackRfStreamTest {

    /** Firmware 2026.01.3: a mode request only takes effect later, and a setting sent while it starts ruins the clock. Time is in ms. */
    private class Firmware(val reports: Boolean = true) {
        var asked = false; var running = false; var count = 0L; var left = 0; var clockBad = false; var time = 0L
        val log = ArrayList<String>()
        fun request(on: Boolean) { asked = on; left = if (on) 12 else 3 }
        fun setting() { if (left > 0 && asked) clockBad = true }
        fun pass(ms: Long) = repeat(ms.toInt()) {
            time++
            if (left > 0 && --left == 0) { running = asked; if (asked) count = 0 } else if (running) count += 8_192
        }
        val mode = HackRfMode(::request, { if (reports) HackRfMode.State(if (running) 2 else 0, count) else null }, ::pass) { log += it }
    }

    @Test fun `a rate set right after a restart no longer meets the firmware starting`() {
        // As up to 2.57: off, on, rate.
        val old = Firmware().apply { request(false); request(true); setting() }
        assertTrue(old.clockBad)
        for (reports in listOf(true, false)) {
            val f = Firmware(reports)
            f.mode.stop(); f.setting(); f.mode.start()
            repeat(5) {
                f.mode.stop(); f.mode.start(); f.setting() // resetBuffer, then a gain or a retune
                f.mode.whileOff { f.setting() }
                f.setting()
                assertTrue(f.running)
            }
            assertFalse("reports $reports", f.clockBad)
            assertTrue(f.log.isEmpty())
        }
    }

    @Test fun `settings before the first start don't start it, and a stuck firmware isn't waited on for long`() {
        val f = Firmware()
        f.mode.whileOff { f.setting() }
        assertFalse(f.asked)
        val stuck = HackRfMode({}, { HackRfMode.State(0, 0) }, f::pass) { f.log += it }
        stuck.start(); stuck.start()
        assertTrue("${f.time}", f.time in 200..500)
        assertEquals(1, f.log.size)
    }

    private val due = 7_680_000
    private fun pulse(held: Int = 0) = HackRfPulse({ due }, { held })
    /** Reads of [n] bytes every [ms], for [seconds]: the first fault, and when (ms). */
    private fun HackRfPulse.run(n: Int, ms: Double, seconds: Double, from: Double = 0.0): Pair<HackRfPulse.Fault, Double>? {
        var t = from
        while (t < from + seconds * 1000) { t += ms; read(n, (t * 1e6).toLong() + 1)?.let { return it to t } }
        return null
    }

    @Test fun `samples coming two or three times too fast are a wrong clock`() {
        val ms = 32_768 * 1000.0 / due
        for (times in listOf(1.9, 3.0)) {
            val (fault, at) = pulse().run(32_768, ms / times, 5.0)!!
            assertEquals(HackRfPulse.Fault.FAST, fault); assertTrue("$times: $at", at < 1_000)
        }
        // Right on time, slower, and slow with pauses for work: nothing to say.
        for (times in listOf(1.0, 1.02, 0.4, 0.126)) assertNull(pulse().run(32_768, ms / times, 60.0))
    }

    @Test fun `what waited in the queue during a pause isn't a wrong clock`() {
        val held = 8 * 131_072
        val p = pulse(held); val ms = 131_072 * 1000.0 / due
        var t = 0.0
        repeat(20) {
            assertNull(p.run(131_072, ms, 1.0, t)); t += 1_250
            assertNull(p.run(131_072, 0.1, 0.0008, t)); t += 1
        }
    }

    @Test fun `a silent stream is restarted once, then given up`() {
        val p = pulse()
        assertNull(p.read(32_768, 1))
        val said = (1..12).map { p.read(-1, 1_000_000_000L * it) }
        assertEquals(listOf(3, 10), listOf(said.indexOf(HackRfPulse.Fault.SILENT), said.indexOf(HackRfPulse.Fault.DEAD)))
        assertEquals(1, said.count { it == HackRfPulse.Fault.SILENT })
        assertNull(p.read(32_768, 13_000_000_000L)) // back: counted from the start again
        assertNull(p.read(0, 14_000_000_000L)); assertNull(p.read(0, 15_000_000_000L))
    }
}
