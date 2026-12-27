package com.rfsentinel.app.esp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CobraIradarTest {

    private fun packet(type: Char, code: Char = '0', bars: Int = 0, mhz: Int = 0): ByteArray {
        val p = ByteArray(32)
        p[0] = 0x24
        p[4] = type.code.toByte()
        p[5] = code.code.toByte()
        p[6] = ('0'.code + bars).toByte()
        p[8] = (mhz shr 16).toByte()
        p[9] = (mhz shr 8).toByte()
        p[10] = mhz.toByte()
        p[30] = (1..29).fold(0) { s, i -> s xor p[i].toInt() }.toByte()
        p[31] = 0x8D.toByte()
        return p
    }

    private fun one(b: ByteArray) = CobraIradar.Reader().feed(b).single().single()

    @Test fun `each radar band with its frequency and bars`() {
        for ((code, band, mhz) in listOf(Triple('X', "X", 10525), Triple('K', "K", 24150), Triple('A', "Ka", 34700),
                Triple('U', "Ku", 13450), Triple('P', "POP", 33800))) {
            val a = one(packet('A', code, 5, mhz))
            assertEquals(band, a.band)
            assertEquals(mhz / 1000.0, a.ghz!!, 0.0)
            assertEquals(8, a.strength)
        }
        assertEquals(2, one(packet('A', 'K', 1, 24150)).strength)
    }

    @Test fun `every laser code is laser with no frequency`() {
        for (code in "IBJGQLkMS") {
            val a = one(packet('A', code, 5))
            assertTrue(a.laser)
            assertNull(a.ghz)
        }
    }

    @Test fun `all clear is an empty list, other messages are nothing`() {
        assertEquals(listOf(emptyList<RadarAlert>()), CobraIradar.Reader().feed(packet('N', '1')))
        for (p in listOf(packet('R', 'I'), packet('A', 'v', 3), packet('A', 'O', 3), packet('A', 'V', 3)))
            assertTrue(CobraIradar.Reader().feed(p).isEmpty())
    }

    @Test fun `packets split and joined across reads`() {
        val all = packet('A', 'A', 3, 34700) + packet('N')
        for (step in listOf(1, 7, 31, 33, 64)) {
            val r = CobraIradar.Reader()
            val got = all.toList().chunked(step).flatMap { r.feed(it.toByteArray()) }
            assertEquals(listOf(1, 0), got.map { it.size })
        }
    }

    @Test fun `resyncs after garbage, a false start and a cut packet`() {
        val good = packet('A', 'K', 2, 24150)
        for (junk in listOf(ByteArray(500) { 0x55 }, ByteArray(100) { 0x24 }, byteArrayOf(0x24, 1, 2), good.copyOf(20)))
            assertEquals("K", CobraIradar.Reader().feed(junk + good).single().single().band)
    }

    @Test fun `bad checksum or end byte is dropped and the next one reads`() {
        for (i in listOf(30, 31)) {
            val bad = packet('A', 'X', 1, 10525).also { it[i] = (it[i] + 1).toByte() }
            assertEquals("Ka", one(bad + packet('A', 'A', 1, 34700)).band)
        }
    }

    @Test fun `known by name`() {
        for (n in listOf("iRadar", "iRadar 200", "S125", "7800")) assertTrue(CobraIradar.isDetector(n))
        for (n in listOf(null, "iRAD 900", "DualPro 360", "Car Kit 7800")) assertFalse(CobraIradar.isDetector(n))
    }
}
