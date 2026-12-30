package com.rfsentinel.app.usb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

/** RTL8832AU / RTL8852AU (rtw89) driver: tables, firmware and receive parsing checked against the Linux driver's rules. */
class Rtl8852auDriverTest {

    private fun table(n: String) = Rtl8822bTables.parseTable(File("src/main/assets/usbwifi/rtl8852a_$n.txt").readText(), n)
    private fun rows(t: IntArray, rfe: Int, cv: Int): Int? { var n = 0; return if (Rtl8852aTables.walk(t, rfe, cv) { _, _ -> n++ }) n else null }
    private fun le32(b: ByteArray, at: Int, v: Int) = Rtl8852auMonitor.putLe32(b, at, v)

    @Test
    fun adaptersRouteToTheDriver() {
        assertEquals(UsbWifi.Driver.RTL8852AU, UsbWifi.chipOf(0x0bda, 0x8832)?.driver) // EDUP EP-AX1696GS
        assertEquals(UsbWifi.Driver.RTL8852AU, UsbWifi.chipOf(0x2357, 0x013f)?.driver) // TP-Link
        assertEquals(Rtl8852aTables.FW_NAME, Firmware.needed(UsbWifi.Driver.RTL8852AU).single().name)
    }

    /** Row counts from an independent walk of the same tables (Linux rtw89_phy_init_reg rules), board type 1. */
    @Test
    fun tablesPickTheBoardsBranch() {
        for (cv in 1..2) {
            assertEquals(933, rows(table("bb"), 1, cv))
            assertEquals(1412, rows(table("radioa"), 1, cv))
            assertEquals(1417, rows(table("radiob"), 1, cv))
            assertEquals(1036, rows(table("nctl"), 1, cv))
        }
        assertNull("no branch for an unknown board type: Linux skips the table", rows(table("radioa"), 99, 1))
        assertEquals("a table without headlines applies to every board", 933, rows(table("bb"), 99, 1))
    }

    @Test
    fun headlinesFallBackLikeLinux() {
        fun hl(rfe: Int, cv: Int) = (0xf shl 28) or (rfe shl 16) or cv
        val t = intArrayOf(hl(1, 1), 0, hl(1, 0xff), 0, hl(2, 3), 0, hl(0xff, 2), 0, 0x100, 1)
        assertEquals(0, Rtl8852aTables.selectHeadline(t, 1, 1))
        assertEquals("same board, any cut", 1, Rtl8852aTables.selectHeadline(t, 1, 2))
        assertEquals("same board, highest cut", 2, Rtl8852aTables.selectHeadline(t, 2, 1))
        assertEquals("any board, highest cut", 3, Rtl8852aTables.selectHeadline(t, 7, 1))
        assertEquals(4, Rtl8852aTables.headlines(t))
    }

    @Test
    fun firmwareForEachCut() {
        val b = File("src/full/assets/usbwifi/${Rtl8852aTables.FW_NAME}").readBytes()
        val b1 = Rtl8852aTables.selectFw(b, 1)
        assertEquals(1, b1.cv); assertEquals("0.13.36.2", b1.version)
        assertEquals(listOf(359184, 26912, 960), b1.sections.map { it[1] })
        assertEquals(80, b1.header.size)
        assertEquals("sections follow the header", 0x50 + 80, b1.sections[0][0])
        assertEquals("cut D runs the newest older firmware", 2, Rtl8852aTables.selectFw(b, 3).cv)
        assertEquals(listOf(358368, 26896, 960), Rtl8852aTables.selectFw(b, 2).sections.map { it[1] })
        assertTrue(runCatching { Rtl8852aTables.selectFw(b, 0) }.exceptionOrNull() is IOException)
        val cut = b.copyOf(0x5e890 + 1000)
        assertTrue("a cut-off file is refused", runCatching { Rtl8852aTables.selectFw(cut, 2) }.isFailure)
    }

    @Test
    fun logicalEfuseFromBlocks() {
        val phy = IntArray(Rtl8852aTables.EFUSE_PHYSICAL_SIZE) { 0xff }
        // Block 0x5b (logical 0x2d8), words 0 and 3 present (word enable bits clear = present).
        val blk = 0x5b
        phy[4] = 0x30 or (blk ushr 4); phy[5] = ((blk and 0xf) shl 4) or 0b0110
        phy[6] = 0x11; phy[7] = 0x22; phy[8] = 0x01; phy[9] = 0x44
        val log = Rtl8852aTables.logicalEfuse { phy[it] }
        assertEquals(0x11, log[0x2d8].toInt() and 0xff); assertEquals(0x22, log[0x2d9].toInt() and 0xff)
        assertEquals("board type byte", 0x01, log[Rtl8852aTables.EFUSE_RFE_TYPE].toInt() and 0xff)
        assertEquals(0xff, log[0x2da].toInt() and 0xff)
        // A block running past the end of the physical map is reported, not read out of range.
        val bad = IntArray(Rtl8852aTables.EFUSE_PHYSICAL_SIZE) { 0 }
        assertTrue(runCatching { Rtl8852aTables.logicalEfuse { bad[it] } }.exceptionOrNull() is IOException)
    }

    // --- receive ---

    private val probe = ByteArray(24).also {
        it[0] = 0x40
        byteArrayOf(0x24, 0xB2.toByte(), 0xB9.toByte(), 0x33, 0x44, 0x55).copyInto(it, 10)
    } + byteArrayOf(0, 0, 1, 4, 0x82.toByte(), 0x84.toByte(), 0x8B.toByte(), 0x96.toByte())

    /** Long RX descriptor + management frame + FCS, padded to 8 bytes. */
    private fun wifi(frame: ByteArray, cnt: Int, rate: Int, crcErr: Boolean = false): ByteArray {
        val len = frame.size + 4
        val b = ByteArray((32 + len + 7) and 7.inv())
        le32(b, 0, len or (1 shl 31))
        le32(b, 4, (cnt shl 4) or (rate shl 16))
        le32(b, 12, if (crcErr) 1 shl 9 else 0)
        le32(b, 16, 0) // management
        frame.copyInto(b, 32)
        return b
    }

    /** Short descriptor + PHY status header (no MAC info) with path A / B raw RSSI. */
    private fun ppdu(cnt: Int, rate: Int, a: Int, bRaw: Int): ByteArray {
        val b = ByteArray(16 + 8)
        le32(b, 0, 8 or (1 shl 24))
        le32(b, 4, (cnt shl 4) or (rate shl 16))
        le32(b, 16, (1 shl 7) or (1 shl 8) or (maxOf(a, bRaw) shl 24))
        le32(b, 20, a or (bRaw shl 8))
        return b
    }

    private fun parse(b: ByteArray): Pair<MonitorFrames, List<MonitorSighting>> {
        val frames = MonitorFrames(); val q = Rtl8852auMonitor.PpduQueue()
        Rtl8852auMonitor.parseRxBuf(b, b.size, 6, frames, q)
        q.flush(frames, 6)
        return frames to frames.drain(System.currentTimeMillis(), 60_000)
    }

    @Test
    fun framesTakeTheSignalOfTheirPpdu() {
        val (_, s) = parse(wifi(probe, 3, 0x10) + ppdu(3, 0x10, 120, 100))
        assertEquals("(raw >> 1) - 110 of the stronger path", -50, s.single().rssi)
        val d = Rtl8852auMonitor.rxDesc(wifi(probe, 3, 0x10), 0)
        assertEquals(32, d.dataAt); assertEquals(probe.size + 4, d.pktLen); assertEquals(0, d.frameType); assertTrue(d.long)
    }

    @Test
    fun badOrCutFramesAreDropped() {
        assertEquals(0, parse(wifi(probe, 3, 0x10, crcErr = true) + ppdu(3, 0x10, 120, 100)).first.tracked)
        val whole = wifi(probe, 3, 0x10)
        assertEquals("a frame cut at the end of the transfer", 0, parse(whole.copyOf(whole.size - 8)).first.tracked)
        // A report for another PPDU leaves the frame without a reading instead of a wrong one.
        val (f, _) = parse(wifi(probe, 3, 0x10) + ppdu(4, 0x10, 120, 100))
        assertEquals(1, f.tracked)
    }

    @Test
    fun ppduReportLayout() {
        // MAC info: 1 user (+4 padding), RX counters (96 B), 1 PLCP block (8 B) before the PHY status.
        val at = 8 + 4 + 4 + 96 + 8
        val b = ByteArray(at + 8)
        le32(b, 0, 1 or (1 shl 29)); le32(b, 4, 1 shl 16)
        le32(b, at, (1 shl 7) or (1 shl 8)); le32(b, at + 4, 140 or (0 shl 8))
        assertArrayEquals(intArrayOf(-40, -40, Rtl8852auMonitor.NO_SIGNAL), Rtl8852auMonitor.ppduRssi(b, 0, b.size, macInfo = true))
        le32(b, at, (1 shl 7) or (2 shl 8))
        assertNull("length must match the report", Rtl8852auMonitor.ppduRssi(b, 0, b.size, macInfo = true))
        le32(b, at, 1 shl 8)
        assertNull("not valid", Rtl8852auMonitor.ppduRssi(b, 0, b.size, macInfo = true))
    }

    /** rtw89_mac_cfg_gnt bits (reg.h R_AX_LTE_SW_CFG_1), for path A (S0) and path B (S1, 16 bits up). */
    @Test
    fun antennaGrantIsWifiOnly() {
        val g = Rtl8852auMonitor.GNT_WIFI_ONLY
        for (s in intArrayOf(0, 16)) {
            for (ctrl in intArrayOf(8, 10, 12, 14)) assertTrue("forced, bit ${ctrl + s}", g ushr (ctrl + s) and 1 == 1)
            for (wifi in intArrayOf(9, 13)) assertTrue("WiFi on, bit ${wifi + s}", g ushr (wifi + s) and 1 == 1)
            for (bt in intArrayOf(11, 15)) assertTrue("Bluetooth off, bit ${bt + s}", g ushr (bt + s) and 1 == 0)
        }
    }

    @Test
    fun channelSettings() {
        assertEquals(109, Rtl8852auMonitor.scoMapping(1)); assertEquals(106, Rtl8852auMonitor.scoMapping(14))
        assertEquals(51, Rtl8852auMonitor.scoMapping(36)); assertEquals(45, Rtl8852auMonitor.scoMapping(165))
        assertEquals(0, Rtl8852auMonitor.scoMapping(15))
        for (k in 0..8) {
            val c = Rtl8852auMonitor.hopCycle(k)
            assertTrue(c.all { it in 1..14 || Rtl8852auMonitor.scoMapping(it) != 0 })
        }
        assertFalse(Rtl8852auMonitor.hopCycle(0).contentEquals(Rtl8852auMonitor.hopCycle(1)))
    }
}
