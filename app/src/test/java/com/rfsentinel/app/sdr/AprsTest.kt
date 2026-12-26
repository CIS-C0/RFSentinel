package com.rfsentinel.app.sdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AprsTest {
    private fun address(call: String, ssid: Int, last: Boolean) =
        call.padEnd(6).map { it.code shl 1 } + (0x60 or (ssid shl 1) or (if (last) 1 else 0))

    private fun frame(dest: String, info: String) =
        (address(dest, 0, false) + address("N0CALL", 9, true) + 0x03 + 0xF0 + info.map { it.code }).map { it.toByte() }.toByteArray()

    /** AX.25 on air: flags, bytes low bit first with their checksum, stuffing, a change of tone for every 0. */
    private fun tones(f: ByteArray): DoubleArray {
        var crc = 0xffff
        for (x in f) for (k in 0 until 8) { val mix = (crc xor (x.toInt() shr k)) and 1; crc = crc shr 1; if (mix == 1) crc = crc xor 0x8408 }
        crc = crc xor 0xffff
        val raw = (f.map { it.toInt() and 0xff } + (crc and 0xff) + (crc shr 8)).flatMap { x -> (0 until 8).map { x shr it and 1 } }
        val flag = listOf(0, 1, 1, 1, 1, 1, 1, 0)
        val out = ArrayList<Int>(); repeat(30) { out += flag }
        var ones = 0
        for (b in raw) { out += b; if (b == 1) { if (++ones == 5) { out += 0; ones = 0 } } else ones = 0 }
        repeat(3) { out += flag }
        var mark = true
        return DoubleArray(out.size) { if (out[it] == 0) mark = !mark; if (mark) 1200.0 else 2200.0 }
    }

    @Test fun positionsComeThroughWithNoiseAndTheCrystalOff() {
        val radio = TestRadio(P25Demod.SAMPLE_RATE)
        val f = frame("APRS", "!0130.00S/00215.00E>test")
        repeat(10) {
            radio.add(20_000, 0.0, 0.0, 14.0)
            radio.tones(tones(f), 1200.0, 50_000 + if (it % 2 == 0) 3_000.0 else -3_000.0, 20.0, 14.0, 3_000.0)
        }
        radio.add(20_000, 0.0, 0.0, 14.0)
        val got = ArrayList<Aprs.Position>()
        val demod = Aprs.Demod(50_000L) { got += it }
        radio.play("APRS", demod::feed)
        assertTrue("${got.size} of 10", got.size in 9..10)
        assertEquals("N0CALL-9", got[0].call)
        assertEquals(-1.5, got[0].lat, 1e-6); assertEquals(2.25, got[0].lon, 1e-6)
    }

    @Test fun compressedAndMicE() {
        // The specification's own examples (chapters 9 and 10).
        Aprs.parse(frame("APRS", "!/5L!!<*e7>7P["))!!.let { assertEquals(49.5, it.lat, 1e-3); assertEquals(-72.75, it.lon, 1e-3) }
        Aprs.parse(frame("S32U6T", "`(_fn\"Oj/"))!!.let { assertEquals(33.4273, it.lat, 1e-3); assertEquals(-12.129, it.lon, 1e-3) }
        assertNull(Aprs.parse(frame("APRS", ">status text")))
        assertNull(Aprs.parse(ByteArray(10)))
        assertEquals(Aprs.EUROPE_HZ, Aprs.frequency(emptySet(), "FR"))
        assertEquals(Aprs.NORTH_AMERICA_HZ, Aprs.frequency(setOf("us"), "FR"))
    }

    @Test fun noiseGivesNothing() {
        val got = ArrayList<Aprs.Position>()
        val demod = Aprs.Demod(50_000L) { got += it }
        TestRadio(P25Demod.SAMPLE_RATE, 6).apply { add(20 * P25Demod.SAMPLE_RATE, 0.0, 0.0, 20.0) }.play("APRS on noise", demod::feed)
        assertEquals(0, demod.frames)
    }
}
