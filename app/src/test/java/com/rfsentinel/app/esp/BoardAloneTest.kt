package com.rfsentinel.app.esp

import com.rfsentinel.app.link.MeshCodec
import com.rfsentinel.app.oui.OuiEntry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * The setup as firmware/src/RfsAlone.cpp reads it. Conscrypt off: once another Robolectric test has installed it, the
 * JVM's own Cipher can't start in the same test run.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class BoardAloneTest {
    private val key = ByteArray(32) { it.toByte() }

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xff

    @Test fun setupLayoutMatchesTheFirmware() {
        val entries = listOf(
            OuiEntry("00:25:DF", "Axon", category = "BODY_CAM", score = 75),
            OuiEntry("fp:12345678", "Fingerprint only the phone matches"),
            OuiEntry("name:Flock", "Flock camera", category = "ALPR", score = 90),
            OuiEntry("AA:BB:CC:DD:EE:FF", "My own", confidence = "custom"),
        )
        val b = BoardAlone.setup(key, "Pixel board", entries)
        assertEquals(1, u8(b, 0)); assertEquals(1, u8(b, 1))
        val mk = MeshCodec.messageKey(key)
        assertArrayEquals(mk, b.copyOfRange(2, 34))
        assertArrayEquals(MeshCodec.groupTag(mk), b.copyOfRange(34, 38))
        assertArrayEquals(MeshCodec.channelKey(key), b.copyOfRange(38, 70))
        var p = 70
        val nl = u8(b, p++); assertEquals("Pixel board", String(b, p, nl)); p += nl
        val cats = (0 until u8(b, p++)).map { val n = u8(b, p); String(b, p + 1, n).also { p += 1 + n } }
        val count = u8(b, p) or (u8(b, p + 1) shl 8); p += 2
        assertEquals(3, count) // the fingerprint rule stays on the phone
        val rules = (0 until count).map {
            val kind = u8(b, p); val conf = u8(b, p + 1); val cat = cats[u8(b, p + 2)]; val pl = u8(b, p + 3)
            val pat = String(b, p + 4, pl); p += 4 + pl
            val ll = u8(b, p); val label = String(b, p + 1, ll); p += 1 + ll
            listOf(kind, conf, cat, pat, label)
        }
        // What the firmware reads from 0.4.0 on: 2 bytes, the app reads short packets, hops.
        assertArrayEquals(byteArrayOf(2, 1, 1), b.copyOfRange(p, b.size))
        assertEquals(listOf(1, 100, "CUSTOM", "AABBCCDDEEFF", "My own"), rules[0]) // your own entries first
        assertEquals(listOf(2, 90, "ALPR", "Flock", "Flock camera"), rules[1])
        assertEquals(listOf(1, 75, "BODY_CAM", "0025DF", "Axon"), rules[2])
    }

    @Test fun whitelistGoesFirstAndIsNeverLeftOut() {
        val many = (0 until 2000).map { OuiEntry("name:" + "x".repeat(40) + it, "label".repeat(10)) }
        val ignore = listOf(BoardAlone.Ignore(1, "AABBCCDDEEFF"), BoardAlone.Ignore(5, "Home WiFi"))
        val b = BoardAlone.setup(key, "n", many, ignore)
        assertTrue(b.size <= BoardAlone.MAX_SETUP)
        var p = 70
        p += 1 + u8(b, p)
        repeat(u8(b, p++)) { p += 1 + u8(b, p) }
        p += 2
        assertEquals(0x81, u8(b, p)); assertEquals("AABBCCDDEEFF", String(b, p + 4, u8(b, p + 3))); p += 4 + u8(b, p + 3)
        assertEquals(0, u8(b, p)); p++ // no label
        assertEquals(0x85, u8(b, p)); assertEquals("Home WiFi", String(b, p + 4, u8(b, p + 3)))
    }

    @Test fun staysUnderTheSizeTheBoardTakes() {
        val many = (0 until 5000).map { OuiEntry("name:" + "x".repeat(40) + it, "label".repeat(10), score = it % 100) }
        val b = BoardAlone.setup(key, "n", many)
        assertTrue(b.size <= BoardAlone.MAX_SETUP)
    }

    @Test fun hashAndChunksMatchTheFirmware() {
        assertEquals("0", BoardAlone.hash(BoardAlone.OFF))
        assertEquals("ec741ef7", BoardAlone.hash(byteArrayOf(1, 1))) // FNV-1a of 01 01
        val setup = ByteArray(1000) { it.toByte() }
        val chunks = BoardAlone.chunks(setup)
        assertEquals(3, chunks.size)
        assertTrue(chunks.all { it[0].toInt() == 0x05 && it.size <= 512 - 4 })
        val back = chunks.flatMap { c ->
            val off = u8(c, 1) or (u8(c, 2) shl 8); assertEquals(1000, u8(c, 3) or (u8(c, 4) shl 8))
            c.copyOfRange(5, c.size).withIndex().map { (i, v) -> off + i to v }
        }.sortedBy { it.first }.map { it.second }
        assertArrayEquals(setup, back.toByteArray())
    }

    @Test fun onlyRulesTheBoardCanMatch() {
        assertNull(BoardAlone.rule(OuiEntry("vendor:Axon", "x")))
        assertNull(BoardAlone.rule(OuiEntry("adv:12345678", "x")))
        assertEquals(4 to "PoliceNet", BoardAlone.rule(OuiEntry("probe:PoliceNet", "x")))
        assertEquals(3 to "Flock-", BoardAlone.rule(OuiEntry("starts:Flock-", "x")))
    }

    @Test fun offersAConnectedBoardWithoutARegion() {
        assertTrue(BoardAlone.noRegion(mapOf("state" to "noregion")))
        assertEquals(false, BoardAlone.noRegion(mapOf("state" to "sending")))
        val a = "AA:BB:CC:00:00:01"; val b = "AA:BB:CC:00:00:02"
        assertEquals(a, BoardAlone.offerAsNode(listOf(a), listOf(a), null))              // no node chosen
        assertEquals(a, BoardAlone.offerAsNode(listOf(a), listOf(a), b))                 // another node, out of reach
        assertEquals(null, BoardAlone.offerAsNode(listOf(a), listOf(a), a.lowercase()))  // its own card asks
        assertEquals(null, BoardAlone.offerAsNode(emptyList(), listOf(a), null))
        assertEquals(b, BoardAlone.offerAsNode(listOf(b), listOf(a, b), null))
        assertEquals(null, BoardAlone.offerAsNode(listOf(b), listOf(a, b), a))           // one of them sends already
    }

    @Test fun saysWhatTheBoardDidAlone() {
        assertEquals("", BoardAlone.stateText(mapOf("alone" to "0"))) // 0.3.0 doesn't say
        assertEquals("sending · 1 packet since power-on · 1 start since erased", BoardAlone.stateText(mapOf("state" to "sending", "sent" to "1", "boots" to "1")))
        assertTrue(BoardAlone.stateText(mapOf("state" to "noregion", "sent" to "0", "boots" to "4")).startsWith("can't send: no LoRa region set"))
    }
}
