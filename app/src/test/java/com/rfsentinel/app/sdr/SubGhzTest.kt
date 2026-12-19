package com.rfsentinel.app.sdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubGhzTest {
    private val h = ArrayList<Int>(); private val l = ArrayList<Int>()
    private fun pulse(hi: Int, lo: Int) { h += hi; l += lo }
    private fun decode() = SubGhz.decode(h.toIntArray(), l.toIntArray())

    /** PWM bits at TE [te]: a 0 is short high / long low, a 1 long high / short low (Princeton); [sync] after each frame. */
    private fun pwm(bits: String, te: Int, oneIsShortHigh: Boolean, sync: Int) {
        bits.forEachIndexed { i, c ->
            val short = (c == '1') == oneIsShortHigh
            val lo = if (i == bits.length - 1) sync else if (short) 3 * te else te
            pulse(if (short) te else 3 * te, lo)
        }
    }

    @Test fun princetonNeedsTwoAgreeingFrames() {
        val bits = "101100111000101011010010"
        pwm(bits, 350, false, 11_000)
        assertTrue(decode().isEmpty())
        pwm(bits, 350, false, 11_000)
        val m = decode().single()
        assertEquals(SubGhz.Kind.REMOTE, m.kind)
        assertEquals("B38AD", m.id)
        assertEquals(0b0010, m.button)
    }

    @Test fun keeloqSerialFromLsbFirstFrame() {
        val serial = 0x1A2B3C4L; val buttons = 0b0100
        val bits = StringBuilder()
        repeat(32) { bits.append(if (it % 3 == 0) '1' else '0') }            // encrypted part
        for (i in 0 until 28) bits.append(((serial shr i) and 1).toString())
        for (i in 0 until 4) bits.append(((buttons shr i) and 1).toString())
        bits.append("00")
        pwm(bits.toString(), 400, true, 15_000)
        val m = decode().single { it.kind == SubGhz.Kind.KEY_FOB }
        assertEquals("1A2B3C4", m.id)
    }

    @Test fun acuriteChecksumAndTemperature() {
        val raw = 1000 + 215 // 21.5 °C
        val by = intArrayOf(0x12, 0x34, 0x44, 55, (raw shr 7) and 0x0F, raw and 0x7F, 0)
        by[6] = by.take(6).sum() and 0xFF
        repeat(2) {
            repeat(4) { pulse(600, 600) }
            for (b in by) for (i in 7 downTo 0) { if ((b shr i) and 1 == 1) pulse(200, 400) else pulse(400, 200) }
            l[l.size - 1] = 2_000
        }
        val m = decode().first { it.kind == SubGhz.Kind.SENSOR }
        assertEquals(21.5, m.tempC!!, 0.01)
        assertEquals(55, m.humidity)
        // A wrong checksum: nothing.
        h.clear(); l.clear(); by[6] = (by[6] + 1) and 0xFF
        repeat(4) { pulse(600, 600) }
        for (b in by) for (i in 7 downTo 0) { if ((b shr i) and 1 == 1) pulse(200, 400) else pulse(400, 200) }
        assertTrue(decode().none { it.kind == SubGhz.Kind.SENSOR })
    }

    @Test fun nexusTwoFrames() {
        val t = -35 // -3.5 °C
        val v = (0xA5L shl 28) or (1L shl 27) or (1L shl 24) or ((t and 0xFFF).toLong() shl 12) or (0xFL shl 8) or 60L
        repeat(2) { for (i in 35 downTo 0) pulse(500, if ((v shr i) and 1L == 1L) 2000 else 1000); pulse(500, 4000) }
        val m = decode().single()
        assertEquals("A5-2", m.id)
        assertEquals(-3.5, m.tempC!!, 0.01)
        assertEquals(60, m.humidity)
    }

    @Test fun pulsesCollectsATrain() {
        var got: IntArray? = null
        val p = SubGhz.Pulses(1_000_000) { hi, _ -> got = hi }
        repeat(20) { repeat(300) { p.sample(true) }; repeat(900) { p.sample(false) } }
        repeat(25_000) { p.sample(false) }
        assertEquals(20, got!!.size)
        assertEquals(300, got!![3])
    }
}
