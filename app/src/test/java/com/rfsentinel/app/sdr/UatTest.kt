package com.rfsentinel.app.sdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UatTest {

    /** dump978's published sample, a long message, with its address, position and call sign blanked. */
    private val sample = "08000001000000000000" + "04f9117c2ba0" + "3f" + "000000000000" + "0bbaa4c0a0000590000000"
    private fun hex(s: String) = ByteArray(34) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    // The sender's side of the Reed-Solomon code: division by the product of (x - a^120...), with its own field arithmetic.
    private fun times(a: Int, b: Int): Int { var x = a; var y = b; var r = 0; while (y != 0) { if (y and 1 == 1) r = r xor x; x = x shl 1; if (x and 256 != 0) x = x xor 0x187; y = y shr 1 }; return r }
    private fun encode(data: ByteArray, check: Int): ByteArray {
        var root = 1; repeat(120) { root = times(root, 2) }
        var g = intArrayOf(1)
        repeat(check) { val r = root; g = IntArray(g.size + 1) { k -> (if (k < g.size) g[k] else 0) xor (if (k > 0) times(g[k - 1], r) else 0) }; root = times(root, 2) }
        val rest = IntArray(check)
        for (b in data) {
            val f = (b.toInt() and 0xff) xor rest[0]
            for (k in 0 until check) rest[k] = (if (k + 1 < check) rest[k + 1] else 0) xor times(f, g[k + 1])
        }
        return data + ByteArray(check) { rest[it].toByte() }
    }

    private fun send(r: TestRadio, data: ByteArray, offsetHz: Double, amp: Double, noise: Double, late: Double) {
        val code = encode(data, if (data.size == 34) 14 else 12)
        val bits = (35 downTo 0).map { (0xEACDDA4E2L shr it and 1).toInt() } + code.flatMap { b -> (7 downTo 0).map { b.toInt() shr it and 1 } }
        r.add(3_000, 0.0, 0.0, noise)
        r.add(bits.size * 2 + 1, offsetHz, amp, noise) { k -> if (bits[((k - late) / 2).toInt().coerceIn(0, bits.size - 1)] == 1) 312_500.0 else -312_500.0 }
    }

    @Test fun messagesComeThroughWithNoiseAndTheCrystalOff() {
        val long = hex(sample); val short = ByteArray(18) { long[it] }.also { it[0] = 0 }
        val radio = TestRadio(Uat.SAMPLE_RATE)
        repeat(100) { send(radio, if (it % 2 == 0) long else short, 20_000.0, 40.0, 7.0, late = it % 4 * 0.25) }
        val got = ArrayList<Uat.Frame>()
        val demod = Uat.Demod { got += it }
        radio.play("UAT, busy", demod::feed)
        assertTrue("${got.size} of 100", got.size >= 85)
        assertTrue(got.all { it.data.contentEquals(long) || it.data.contentEquals(short) })
        assertTrue(got.any { it.data.size == 34 } && got.any { it.data.size == 18 })
    }

    @Test fun correctsSevenBytesAndRefusesMore() {
        val code = encode(hex(sample), 14)
        val rnd = java.util.Random(4)
        repeat(200) { n ->
            val b = IntArray(48) { code[it].toInt() and 0xff }
            for (k in (0 until 48).shuffled(rnd).take(n % 8)) b[k] = b[k] xor (1 + rnd.nextInt(255))
            val f = Uat.correct(b)!!
            assertEquals(n % 8, f.fixed); assertTrue(f.data.contentEquals(hex(sample)))
        }
        val wrong = (0 until 2_000).count { Uat.correct(IntArray(48) { rnd.nextInt(256) }) != null }
        assertTrue("$wrong of 2000 random blocks accepted", wrong <= 5)
    }

    @Test fun fields() {
        val r = Uat.decode(Uat.Frame(hex(sample), 0))
        assertEquals(1, r.address); assertTrue(r.icao)
        assertEquals(0.0, r.lat!!, 1e-9); assertEquals(0.0, r.lon!!, 1e-9)
        assertEquals(950, r.altitudeFt)
        // 94 knots south, 86 east.
        assertEquals(127.4, r.speedKt!!, 0.1); assertEquals(137.5, r.trackDeg!!, 0.1)
        // South and west, a made-up address, and the call sign "TEST 12" in base 40.
        val b = hex(sample); b[0] = 0x09
        val lat = ((180 - 1.5) * (1 shl 24) / 360).toInt(); val lon = ((360 - 2.25) * (1 shl 24) / 360).toInt()
        b[4] = (lat shr 15).toByte(); b[5] = (lat shr 7).toByte(); b[6] = (lat shl 1 or (lon shr 23)).toByte()
        b[7] = (lon shr 15).toByte(); b[8] = (lon shr 7).toByte(); b[9] = (lon shl 1).toByte()
        val c = "TEST 12 ".map { if (it == ' ') 36 else if (it.isDigit()) it - '0' else it - 'A' + 10 }
        for ((k, v) in listOf((7 * 40 + c[0]) * 40 + c[1], (c[2] * 40 + c[3]) * 40 + c[4], (c[5] * 40 + c[6]) * 40 + c[7]).withIndex()) {
            b[17 + 2 * k] = (v shr 8).toByte(); b[18 + 2 * k] = v.toByte()
        }
        b[26] = 2
        val s = Uat.decode(Uat.Frame(b, 0))
        assertFalse(s.icao); assertEquals("TEST 12", s.callsign)
        assertEquals(-1.5, s.lat!!, 1e-4); assertEquals(-2.25, s.lon!!, 1e-4)
        b[26] = 0; assertNull("a squawk code is no call sign", Uat.decode(Uat.Frame(b, 0)).callsign)
        val t = Uat.Tracker(); t.add(s, 1_000, null, null); t.add(r, 1_000, 60.0, 60.0)
        assertEquals(listOf("~000001"), t.located(2_000).map { it.hex })
        assertEquals("too far to be true", listOf("000001"), t.unlocated(2_000))
        t.prune(100_000); assertTrue(t.located(100_000).isEmpty() && t.unlocated(100_000).isEmpty())
    }

    @Test fun noiseGivesNothing() {
        val got = ArrayList<Uat.Frame>()
        val demod = Uat.Demod { got += it }
        TestRadio(Uat.SAMPLE_RATE, 5).apply { add(10 * Uat.SAMPLE_RATE, 0.0, 0.0, 20.0) }.play("UAT on noise", demod::feed)
        assertEquals(0, got.size)
    }
}
