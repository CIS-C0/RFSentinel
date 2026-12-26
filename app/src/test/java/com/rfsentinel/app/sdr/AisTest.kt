package com.rfsentinel.app.sdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.exp

class AisTest {

    private class Bits { val b = ArrayList<Int>()
        fun num(v: Int, len: Int) = apply { for (k in len - 1 downTo 0) b += v shr k and 1 }
        fun text(s: String, chars: Int) = apply { for (c in s.padEnd(chars, '@')) num(if (c >= '@') c - '@' else c.code, 6) } }

    private fun position(mmsi: Int, lat: Double, lon: Double) = Bits().num(1, 6).num(0, 2).num(mmsi, 30).num(0, 12).num(123, 10).num(1, 1)
        .num((lon * 600_000).toInt(), 28).num((lat * 600_000).toInt(), 27).num(900, 12).num(90, 9).num(0, 31).b
    private fun static(mmsi: Int, name: String, type: Int) = Bits().num(5, 6).num(0, 2).num(mmsi, 30).num(0, 32).text("CALL", 7).text(name, 20)
        .num(type, 8).num(0, 184).b

    /** A burst as M.1371 has it: preamble, flag, the bytes low bit first with their checksum, stuffing, flag, then a change for every 0. */
    private fun burst(message: List<Int>): IntArray {
        val bytes = message.chunked(8).map { c -> c.fold(0) { v, b -> v shl 1 or b } }
        var crc = 0xffff
        for (x in bytes) for (k in 0 until 8) { val mix = (crc xor (x shr k)) and 1; crc = crc shr 1; if (mix == 1) crc = crc xor 0x8408 }
        crc = crc xor 0xffff
        val raw = (bytes + (crc and 0xff) + (crc shr 8)).flatMap { x -> (0 until 8).map { x shr it and 1 } }
        val out = ArrayList<Int>(); repeat(12) { out += 0; out += 1 }
        val flag = listOf(0, 1, 1, 1, 1, 1, 1, 0)
        out += flag; var ones = 0
        for (b in raw) { out += b; if (b == 1) { if (++ones == 5) { out += 0; ones = 0 } } else ones = 0 }
        out += flag; out += listOf(0, 0, 0, 0)
        var level = 0
        return IntArray(out.size) { if (out[it] == 0) level = 1 - level; level }
    }

    /** GMSK, BT 0.4: the frequency is the bits smoothed by a Gaussian. */
    private fun send(r: TestRadio, levels: IntArray, offsetHz: Double, amp: Double, noise: Double) {
        val per = P25Demod.SAMPLE_RATE / 9_600
        val sigma = per * Math.sqrt(Math.log(2.0)) / (2 * PI * 0.4)
        val g = DoubleArray(2 * per + 1) { val x = (it - per) / sigma; exp(-x * x / 2) }.let { a -> val s = a.sum(); DoubleArray(a.size) { k -> a[k] / s } }
        val sums = DoubleArray(g.size + 1); for (k in g.indices) sums[k + 1] = sums[k] + g[k]
        r.add(40_000, 0.0, 0.0, noise)
        r.add(levels.size * per, offsetHz, amp, noise) { k ->
            // The smoothed level: how much of the bell lies over each of the three bits around.
            var v = 0.0; val bit = k / per
            for (j in bit - 1..bit + 1) {
                val from = (j * per - k + per).coerceIn(0, g.size); val to = ((j + 1) * per - k + per).coerceIn(0, g.size)
                v += (sums[to] - sums[from]) * if (levels[j.coerceIn(0, levels.size - 1)] == 1) 1 else -1
            }
            v * 2_400
        }
    }

    @Test fun shipsComeThroughWithNoiseAndTheCrystalOff() {
        val radio = TestRadio(P25Demod.SAMPLE_RATE)
        repeat(20) {
            send(radio, burst(position(200_000_001, -1.5, 2.25)), 225_000 + 3_000.0, 20.0, 14.0)
            send(radio, burst(static(200_000_001, "PATROL 1", 55)), 225_000 - 3_000.0, 20.0, 14.0)
        }
        val got = ArrayList<Ais.Message>()
        val demod = Ais.Demod(225_000L) { got += it }
        radio.play("AIS, one channel", demod::feed)
        assertTrue("${got.size} of 40", got.size in 34..40)
        val tracker = Ais.Tracker(); val ship = got.mapNotNull(tracker::add).last()
        assertEquals("PATROL 1", ship.name); assertEquals(Ais.Kind.POLICE, ship.kind)
        assertEquals(-1.5, ship.lat!!, 1e-5); assertEquals(2.25, ship.lon!!, 1e-5); assertEquals(12.3, ship.speedKt!!, 1e-9)
        assertEquals(1, tracker.count)
    }

    @Test fun fieldsAndKinds() {
        fun bytes(b: List<Int>) = b.chunked(8).filter { it.size == 8 }.map { c -> c.fold(0) { v, x -> v shl 1 or x }.toByte() }.toByteArray()
        assertNull("no position known", Ais.parse(bytes(position(200_000_001, 91.0, 181.0)))!!.lat)
        val part = Bits().num(24, 6).num(0, 2).num(200_000_002, 30).num(1, 2).num(51, 8).num(0, 120).b
        assertEquals(51, Ais.parse(bytes(part))!!.shipType)
        val classB = Bits().num(18, 6).num(0, 2).num(200_000_003, 30).num(0, 8).num(1023, 10).num(0, 1).num(600_000, 28).num(-600_000, 27).num(0, 56).b
        Ais.parse(bytes(classB))!!.let { assertEquals(1.0, it.lon!!, 1e-6); assertEquals(-1.0, it.lat!!, 1e-6); assertNull(it.speedKt) }
        assertEquals(Ais.Kind.RESCUE_AIRCRAFT, Ais.kind(111_000_001, null))
        assertEquals(Ais.Kind.DISTRESS, Ais.kind(970_000_001, null))
        assertEquals(Ais.Kind.OTHER, Ais.kind(200_000_001, 70))
        assertNull(Ais.parse(ByteArray(12)))
    }

    @Test fun noiseGivesNothing() {
        val got = ArrayList<Ais.Message>()
        val demod = Ais.Demod(225_000L) { got += it }
        TestRadio(P25Demod.SAMPLE_RATE, 6).apply { add(20 * P25Demod.SAMPLE_RATE, 0.0, 0.0, 20.0) }.play("AIS on noise, one channel", demod::feed)
        assertEquals(emptyList<Ais.Message>(), got)
    }
}
