package com.rfsentinel.app.sdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Tire sensors: frames built the way the sensors send them, through the radio path (I/Q in, readings out). */
class TpmsTest {

    private val rate = 2_048_000
    private val offset = 512_000.0

    /** [chips] (1 high tone / on) at [chipS] each, between 10 ms of noise on each side, as the dongle's 8-bit I/Q. */
    private fun iq(chips: IntArray, chipS: Double, fsk: Boolean, seed: Long = 1): ByteArray {
        val pad = (0.010 * rate).toInt()
        val n = pad * 2 + (chips.size * chipS * rate).toInt()
        val out = ByteArray(n * 2)
        val rnd = java.util.Random(seed)
        var phase = 0.0
        for (s in 0 until n) {
            val k = ((s - pad) / (chipS * rate)).toInt()
            val inside = s >= pad && k < chips.size
            val on = inside && (fsk || chips[k] == 1)
            phase += 2 * PI * (offset + if (fsk && inside) (if (chips[k] == 1) 30_000.0 else -30_000.0) else 0.0) / rate
            val amp = if (on) 40.0 else 0.0
            out[2 * s] = (127.5 + amp * cos(phase) + rnd.nextGaussian() * 2).roundToInt().coerceIn(0, 255).toByte()
            out[2 * s + 1] = (127.5 + amp * sin(phase) + rnd.nextGaussian() * 2).roundToInt().coerceIn(0, 255).toByte()
        }
        return out
    }

    private fun decode(iq: ByteArray): List<Tpms.Reading> {
        val out = ArrayList<Tpms.Reading>()
        val d = Tpms.Demod(rate, offset) { out += it }
        var at = 0
        while (at < iq.size) { val len = minOf(32_768, iq.size - at); d.feed(iq.copyOfRange(at, at + len), len / 2); at += len }
        return out
    }

    private fun bitsOf(bytes: IntArray) = bytes.flatMap { b -> (7 downTo 0).map { (b shr it) and 1 } }

    @Test
    fun crc8MatchesTheStandardCheck() {
        assertEquals(0xF4, Tpms.crc8("123456789".map { it.code }.toIntArray(), 9, 0x07, 0x00))
    }

    private fun fordChips(b: IntArray): IntArray {
        // Sent: preamble 55 55 55 56 and Manchester; decoded inverted (rtl_433's ford.c), so this is the inverse.
        val decoded = bitsOf(intArrayOf(0xaa, 0xaa, 0xaa, 0xa9)) + bitsOf(b).flatMap { listOf(1 - it, it) }
        return decoded.map { 1 - it }.toIntArray()
    }

    private fun ford(): IntArray {
        val b = intArrayOf(0x12, 0x34, 0x56, 0x78, 0x80, 56 + 20, 0x08, 0)
        b[7] = b.take(7).sum() and 0xff
        return b
    }

    @Test
    fun fordSensor() {
        val r = decode(iq(fordChips(ford()), 52e-6, fsk = true)).single()
        assertEquals("Ford", r.protocol)
        assertEquals("12345678", r.id)
        assertEquals(32 * 6.894757, r.kpa!!, 0.01)
        assertEquals(20.0, r.tempC!!, 0.01)
    }

    @Test
    fun aBadChecksumIsNothing() {
        val b = ford(); b[2] = b[2] xor 0x01
        assertEquals(emptyList<Tpms.Reading>(), decode(iq(fordChips(b), 52e-6, fsk = true)))
    }

    @Test
    fun toyotaSensor() {
        val p1 = 0x9C; val temp = 60
        val b = intArrayOf(0x0A, 0x1B, 0x2C, 0x3D, p1 shr 1, ((p1 and 1) shl 7) or (temp shr 1), (temp and 1) shl 7, p1 xor 0xff, 0)
        b[8] = Tpms.crc8(b, 8, 0x07, 0x80)
        // Differential Manchester: a level change at every bit's start, and another mid-bit for a 0. 8 bits of 1 after.
        val chips = ArrayList<Int>()
        "0101010101010101001111".forEach { chips += it - '0' }
        var level = 1
        for (bit in bitsOf(b) + List(8) { 1 }) {
            val first = 1 - level
            val second = if (bit == 1) first else 1 - first
            chips += first; chips += second; level = second
        }
        val r = decode(iq(chips.toIntArray(), 52e-6, fsk = true)).single()
        assertEquals("Toyota", r.protocol)
        assertEquals("0A1B2C3D", r.id)
        assertEquals((0x9C * 0.25 - 7) * 6.894757, r.kpa!!, 0.01)
        assertEquals(20.0, r.tempC!!, 0.01)
    }

    @Test
    fun schraderSensor() {
        // 68 bits: a sync nibble (starting with 0: the first rise), then 8 bytes, CRC-8 last.
        val b = intArrayOf(0x31, 0x23, 0x45, 0x67, 0x89, 0x50, 70, 0)
        b[7] = Tpms.crc8(b, 7, 0x07, 0xf0)
        val bits = listOf(0, 1, 1, 1) + bitsOf(b)
        // OOK Manchester: a 0 is off then on, a 1 on then off; the row starts on its first "on".
        val chips = bits.flatMap { if (it == 0) listOf(0, 1) else listOf(1, 0) }.drop(1).toIntArray()
        val r = decode(iq(chips, 122e-6, fsk = false)).single()
        assertEquals("Schrader", r.protocol)
        assertEquals("3456789", r.id)
        assertEquals(0x50 * 2.5, r.kpa!!, 0.01)
        assertEquals(20.0, r.tempC!!, 0.01)
    }

    /** rtl_433's two example packets, 120 and 113 bits. */
    @Test
    fun schraderGmSensors() {
        fun row(hex: String, len: Int) = bitsOf(hex.chunked(2).map { it.toInt(16) }.toIntArray()).take(len).toIntArray()
        val a = Tpms.schraderEg53(row("00000000004c900073a2913401530a", 120)).single()
        assertEquals("73A29134", a.id); assertEquals(2.75, a.kpa!!, 0.01); assertEquals(23.0, a.tempC!!, 0.01)
        val b = Tpms.schraderEg53(row("000000004c9000314c1a1c0053e28", 113)).single()
        assertEquals("314C1A1C", b.id); assertEquals(0.0, b.kpa!!, 0.01)
        assertEquals("a wrong sum", emptyList<Tpms.Reading>(), Tpms.schraderEg53(row("00000000004c900073a2913402530a", 120)))
    }

    /** A message of [data] and [trailer] after the 55 55 55 56 preamble, as sent (the decoder inverts it). */
    private fun vdoChips(data: IntArray, trailer: List<Int>) =
        (bitsOf(intArrayOf(0xaa, 0xaa, 0xaa, 0xa9)) + bitsOf(data).flatMap { listOf(1 - it, it) } + trailer).map { 1 - it }.toIntArray()

    @Test
    fun citroenEndsWithItsTrailer() {
        val b = intArrayOf(0x12, 0x34, 0x56, 0x78, 0x9a, 0x01, 150, 70, 0x20, 0)
        b[9] = (1..8).fold(0) { x, k -> x xor b[k] }
        val trailer = listOf(0, 1, 1, 1, 1, 1, 1, 0)
        val r = decode(iq(vdoChips(b, trailer), 52e-6, fsk = true)).single { it.protocol == "Citroen" }
        assertEquals("3456789A", r.id); assertEquals(20.0, r.tempC!!, 0.01)
        // The same bytes with the code running on: another protocol's message.
        assertTrue(Tpms.citroen(vdoChips(b, List(12) { it % 2 })).isEmpty())
    }

    @Test
    fun hyundaiHotterThanItsRatingIsNoise() {
        fun msg(temp: Int) = intArrayOf(0x12, 0x34, 0x56, 0x78, 0x9a, 0x01, 150, temp, 0x20, 0).also { it[9] = Tpms.crc8(it, 9, 0x07, 0xaa) }
        assertEquals("3456789A", Tpms.hyundaiVdo(vdoChips(msg(175), emptyList())).single().id)
        assertTrue(Tpms.hyundaiVdo(vdoChips(msg(176), emptyList())).isEmpty())
    }

    @Test
    fun careudTruckAndMotorcycle() {
        assertEquals(0xFEE8, Tpms.crc16("123456789".map { it.code }.toIntArray()))
        fun chips(clear: IntArray, plainIdBytes: Int): IntArray {
            val key = 0x5c
            val body = clear.mapIndexed { i, v -> if (i < plainIdBytes) v else v xor key }.toIntArray() + key
            val crc = Tpms.crc16(body)
            // Preamble, the sync word, then Manchester with 1 as "10".
            val sent = bitsOf(intArrayOf(0x55, 0x55, 0x56, 0x96, 0xa5, 0xaa)) +
                bitsOf(body + intArrayOf(crc shr 8, crc and 0xff)).flatMap { listOf(it, 1 - it) }
            return sent.toIntArray()
        }
        val bike = decode(iq(chips(intArrayOf(0x12, 0x34, 75, 130), 0), 52e-6, fsk = true)).single()
        assertEquals("Careud", bike.protocol); assertEquals("1234", bike.id)
        assertEquals(20.0, bike.tempC!!, 0.01); assertEquals(130 * 1.576 - 3, bike.kpa!!, 0.01)
        val truck = decode(iq(chips(intArrayOf(0xab, 0xcd, 0x12, 0x34, 75, 130), 2), 52e-6, fsk = true)).single()
        assertEquals("Careud truck", truck.protocol); assertEquals("ABCD1234", truck.id)
        assertEquals(null, truck.kpa)
    }

    @Test
    fun noiseAloneIsNothing() {
        // 2 s of noise only, and a steady carrier for 200 ms: no bursts decode to a sensor.
        val quiet = iq(IntArray(0), 52e-6, fsk = true, seed = 3)
        val carrier = iq(IntArray(1600) { 1 }, 125e-6, fsk = false, seed = 4)
        val all = java.io.ByteArrayOutputStream().apply { repeat(100) { write(quiet) }; write(carrier) }.toByteArray()
        assertEquals(emptyList<Tpms.Reading>(), decode(all))
    }

    @Test
    fun diffManchesterIsRtl433s() {
        // 0 1 0 0 1: a change at each bit start, a 0 also changes mid-bit.
        val (bits, _) = Tpms.diffManchester(intArrayOf(0, 1, 0, 0, 1, 0, 1, 0, 1, 1, 1), 0, 10)
        assertTrue(bits.contentToString(), bits.take(5) == listOf(0, 1, 0, 0, 1))
    }
}
