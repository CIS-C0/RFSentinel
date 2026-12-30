package com.rfsentinel.app.sdr

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class AcarsTest {
    private val rate = P25Demod.SAMPLE_RATE

    private fun odd(c: Int) = if (Integer.bitCount(c) % 2 == 0) c or 0x80 else c

    /** Mode to end of text, no parity: a made-up aircraft, its message number, flight and [text]. */
    private fun body(text: String) = "2.N12345\u0015H15\u0002M01AXX0123$text\u0003"

    /** The bytes on the air, from the lead-in of ones to the closing DEL; [flip] damages that byte's lowest two bits (parity still right). */
    private fun onAir(body: String, flip: Int = -1): List<Int> {
        val b = body.map { odd(it.code) }
        val crc = Acars.crc(ByteArray(b.size) { b[it].toByte() })
        return List(16) { 0xff } + listOf(odd('+'.code), odd('*'.code), 0x16, 0x16, 0x01) +
            b.mapIndexed { i, c -> if (i == flip) c xor 3 else c } + listOf(crc and 0xff, crc shr 8, 0x7f)
    }

    /** AM: a whole 2400 Hz cycle for a bit like the one before, half a 1200 Hz one for a change, rising at the end of a 1. */
    private fun TestRadio.send(bytes: List<Int>, offsetHz: Double, amp: Double, noise: Double, baud: Double = 2_400.0) {
        val bits = bytes.flatMap { b -> (0 until 8).map { b shr it and 1 } }
        add((bits.size * (rate / baud)).toInt(), offsetHz, amp, noise, envelope = { k ->
            val t = k * baud / rate; val i = t.toInt().coerceAtMost(bits.size - 1)
            val before = if (i == 0) 1 else bits[i - 1]
            1 + 0.8 * (if (before == 1) 1 else -1) * sin(2 * PI * (if (bits[i] == before) 1.0 else 0.5) * (t - i))
        })
    }

    private val long = "TEST MESSAGE ".repeat(16).take(205)

    @Test fun messagesComeThroughNoise() {
        val radio = TestRadio(rate)
        // Carrier 3 kHz off; the sender's clock right, then 0.02 % fast and slow, as allowed.
        for (baud in listOf(2_400.0, 2_400.48, 2_399.52)) repeat(3) {
            radio.add(rate / 7 + it * 31, 0.0, 0.0, 20.0)
            radio.send(onAir(body(long)), 253_000.0, 12.0, 20.0, baud)
        }
        radio.add(rate / 10, 0.0, 0.0, 20.0)
        val got = ArrayList<Acars.Message>()
        val demod = Acars.Demod(250_000L) { got += it }
        radio.play("ACARS, one channel", demod::feed)
        assertEquals(List(9) { Acars.Message("N12345", "XX0123", "H1", long.trim(), true) }, got)
        assertEquals(9, demod.frames)
    }

    @Test fun damagedMessageIsDropped() {
        val radio = TestRadio(rate)
        radio.add(rate / 10, 0.0, 0.0, 3.0)
        radio.send(onAir(body("HELLO"), flip = 24), 50_000.0, 30.0, 3.0)
        radio.add(rate / 10, 0.0, 0.0, 3.0)
        radio.send(onAir(body("HELLO")), 50_000.0, 30.0, 3.0)
        radio.add(rate / 10, 0.0, 0.0, 3.0)
        val got = ArrayList<Acars.Message>()
        val demod = Acars.Demod(50_000L) { got += it }
        radio.play("ACARS, damaged", demod::feed)
        assertEquals(listOf("HELLO"), got.map { it.text })
    }

    @Test fun noiseIsNoMessage() {
        val demod = Acars.Demod(50_000L) { }
        TestRadio(rate, 6).apply { add(10 * rate, 0.0, 0.0, 20.0) }.play("ACARS on noise", demod::feed)
        assertEquals(0, demod.frames)
    }

    @Test fun fieldsOfAMessage() {
        fun parse(s: String) = Acars.parse(s.toByteArray(Charsets.ISO_8859_1))
        // From the ground: a letter for the block, and the text starts right away.
        assertEquals(Acars.Message("N12345", null, "RA", "CALL OPS\nTHANKS", false), parse("2.N12345\u0015RAB\u0002CALL OPS\r\nTHANKS\u0017"))
        // To everyone, no text.
        val squitter = parse("2\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0015SQB\u0003")!!
        assertEquals(Acars.Message(null, null, "SQ", "", false), squitter)
        assertEquals("Ground station", squitter.page().title); assertTrue(squitter.page().text.isNotEmpty())
        assertEquals("_d", parse("2.N12345\u0015_\u007f1\u0003")!!.label)
        assertEquals("XX0123 · N12345", parse(body("HI"))!!.page().title)
        assertNull(parse("2.N12345\u0015H1")); assertNull(parse("2.N12345\u0015H15HELLO\u0003"))
    }

    @Test fun registrationGivesTheAircraftAddress() {
        assertEquals("a00001", Acars.icao("N1")); assertEquals("a00002", Acars.icao("N1A"))
        assertEquals("a061d9", Acars.icao("N12345")); assertEquals("adf7c7", Acars.icao("N99999"))
        assertEquals("c00001", Acars.icao("CFAAA")); assertEquals("c044a9", Acars.icao("CGAAA"))
        assertNull(Acars.icao("N0")); assertNull(Acars.icao("N1I")); assertNull(Acars.icao("DAAAA"))
        assertEquals(listOf("CFAAA", "c00001"), Acars.keys("C-FAAA"))
    }

    @Test fun channelsFollowTheRegionAndFitOneTuning() {
        assertArrayEquals(Acars.NORTH_AMERICA, Acars.channels(setOf("us"), "FR"))
        assertArrayEquals(Acars.EUROPE, Acars.channels(emptySet(), "FR"))
        for (c in listOf(Acars.NORTH_AMERICA, Acars.EUROPE)) {
            val centre = AcarsWatch.centre(c)
            assertTrue(c.all { abs(it - centre) in 30_000L..850_000L })
        }
    }
}
