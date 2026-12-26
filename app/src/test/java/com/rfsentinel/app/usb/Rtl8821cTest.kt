package com.rfsentinel.app.usb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The RTL8821C's register writes and report parsing against Linux rtw88 (rtw8821c.c); no adapter involved. */
class Rtl8821cTest {

    /** Registers as a byte array; RF writes land in the read window, as on the chip. */
    private class FakeRegs : JaguarRegs {
        val mem = HashMap<Int, Int>()
        val log = ArrayList<Triple<Int, Int, Int>>() // address, value, bytes
        private fun get(a: Int, n: Int) = (0 until n).fold(0) { v, i -> v or ((mem[a + i] ?: 0) shl (8 * i)) }
        private fun put(a: Int, v: Int, n: Int) {
            log += Triple(a, v, n)
            for (i in 0 until n) mem[a + i] = (v ushr (8 * i)) and 0xff
            if (a == 0x0C90 && n == 4) for (i in 0 until 4) mem[0x2800 + (((v ushr 20) and 0xff) shl 2) + i] = ((v and 0xfffff) ushr (8 * i)) and 0xff
        }
        override fun r8(a: Int) = get(a, 1)
        override fun r16(a: Int) = get(a, 2)
        override fun r32(a: Int) = get(a, 4)
        override fun w8(a: Int, v: Int) = put(a, v, 1)
        override fun w16(a: Int, v: Int) = put(a, v, 2)
        override fun w32(a: Int, v: Int) = put(a, v, 4)
        fun bits(a: Int, mask: Int) = (r32(a) and mask) ushr Integer.numberOfTrailingZeros(mask)
    }

    private fun board(vararg efuse: Pair<Int, Int>) = efuse.toMap().let { m -> Rtl8821c.Board { m[it] ?: 0xFF } }
    private fun words(name: String) = Rtl8822bTables.parseTable(File("src/main/assets/usbwifi/rtl8821c_$name.txt").readText(), name)
    private fun tables() = Rtl8822bTables.Data(ByteArray(0), words("phy_reg"), words("agc_tab"), words("radioa"), IntArray(0), words("mac"), words("agc_btg2"))

    @Test
    fun theEfuseIsReadAsLinuxDoes() {
        val blank = board()
        assertEquals(0, blank.rfe); assertEquals(15, blank.pkg); assertEquals(0, blank.crystal); assertFalse(blank.btg)
        assertEquals(0x200, blank.swing(6))
        val b = board(0xCA to 0x24, 0xB9 to 0x5A, 0xC6 to 3, 0xC7 to 9)
        assertEquals(4, b.rfe); assertEquals(1, b.pkg); assertEquals(0x1A, b.crystal); assertTrue(b.btg)
        assertEquals(0x16a, b.swing(6)); assertEquals(0x0b6, b.swing(36))
    }

    /** rtw8821c_coex_cfg_rfe_type and rtw8821c_coex_cfg_ant_switch, by front-end type. */
    @Test
    fun theAntennaGoesToWifi() {
        fun pos(rfe: Int) = board(0xCA to rfe).let { it.antenna(false) to it.antenna(true) }
        assertEquals(2 to 1, pos(0)); assertEquals(2 to 1, pos(1)); assertEquals(2 to 1, pos(9))
        assertEquals(1 to 2, pos(3)); assertEquals(1 to 2, pos(11)) // auxiliary antenna: the other way round
        assertEquals(2 to 2, pos(2)); assertEquals(2 to 2, pos(4)); assertEquals(3 to 3, pos(7)); assertEquals(3 to 3, pos(10))
        assertEquals(null to null, pos(5)); assertEquals(null to null, pos(14)) // no switch
    }

    /** rtw8821c_set_channel_bb / _rf / _rxdfir on 2.4 GHz. */
    @Test
    fun channel6() {
        val r = FakeRegs()
        r.w32(0x0a24, 0x11223344); r.w32(0x0a28, 0x5566); r.w32(0x0aac, 0x778899)
        val c = Rtl8821c(r, 1, board(0xCA to 0))
        c.setParam(Rtl8822bTables.Data(ByteArray(0), IntArray(0), IntArray(0), IntArray(0), IntArray(0)))
        c.setChannel(14)
        assertEquals(0x0000b81c, r.r32(0x0a24)); assertEquals(0x3667, r.r32(0x0aac)); assertEquals(0, r.r16(0x0a28))
        c.setChannel(6)
        assertEquals(0x11223344, r.r32(0x0a24)); assertEquals(0x5566, r.r16(0x0a28)); assertEquals(0x778899, r.r32(0x0aac))
        assertEquals(1, r.bits(0x0808, 1 shl 28)); assertEquals(0, r.bits(0x0454, 1 shl 7)); assertEquals(15, r.bits(0x0814, 0xFC00))
        assertEquals(0x96a, r.bits(0x0860, 0x1ffe0000)); assertEquals(0x200, r.bits(0x0c1c, 0xffe00000.toInt()))
        assertEquals(0x7532, r.r16(0x0a80)); assertEquals(0x12, r.r8(0x0a86))
        assertEquals((1 shl 20) or (1 shl 21) or (1 shl 22), r.r32(0x0cb8))
        assertEquals(0xC06, r.rfRead(0, 0x18)); assertEquals(1 shl 6, r.rfRead(0, 0xdf)); assertEquals(0xf, r.rfRead(0, 0x64))
        assertEquals(0x10010000, r.r32(0x08ac)); assertEquals(1, r.bits(0x08c4, 1 shl 30))
        assertEquals(1, r.bits(0x0c20, 1 shl 31)); assertEquals(0, r.bits(0x08f0, 1 shl 31))
        assertEquals("the second path's registers aren't touched", 0, r.log.count { it.first in 0x0e00..0x0eff })
    }

    @Test
    fun aSharedInputUsesTheBluetoothAmplifier() {
        val r = FakeRegs()
        Rtl8821c(r, 1, board(0xCA to 2)).setChannel(1)
        assertEquals(0xfc84, r.r16(0x0a80)); assertEquals(0x0e, r.r8(0x0a86)); assertEquals(1 shl 16, r.r32(0x0cb8))
    }

    @Test
    fun fiveGigahertzChannels() {
        val r = FakeRegs(); val c = Rtl8821c(r, 1, board(0xCA to 0))
        c.setChannel(6)
        for ((ch, agc, fc) in listOf(Triple(36, 1, 0x494), Triple(64, 1, 0x453), Triple(100, 2, 0x452), Triple(144, 2, 0x412), Triple(165, 3, 0x412))) {
            c.setChannel(ch)
            assertEquals("ch $ch", agc, r.bits(0x0c1c, 0xf00)); assertEquals("ch $ch", fc, r.bits(0x0860, 0x1ffe0000))
        }
        assertEquals(0, r.bits(0x0808, 1 shl 28)); assertEquals(1, r.bits(0x0a80, 1 shl 18)); assertEquals(1, r.bits(0x0454, 1 shl 7))
        assertEquals((1 shl 20) or (1 shl 22) or (1 shl 23), r.r32(0x0cb8)); assertEquals(0, r.rfRead(0, 0xdf))
        // Band bits 16 and 8, sub-band 17 (100-140) or 18 (above 140), 20 MHz = bits 11 and 10; old fields cleared.
        assertEquals(0x10D24, Rtl8821c.rf18For(0x70FFF, 36))
        assertEquals(0x30D64, Rtl8821c.rf18For(0, 100)); assertEquals(0x30D8C, Rtl8821c.rf18For(0, 140))
        assertEquals(0x50D90, Rtl8821c.rf18For(0, 144)); assertEquals(0x50DA5, Rtl8821c.rf18For(0, 165))
        assertEquals(0x00300380, Rtl8821c.clock10(0x10010000))
    }

    /** rtw8821c_phy_set_param with Linux's own tables. */
    @Test
    fun setParamLoadsEveryTable() {
        fun load(option: Int) = FakeRegs().also { r -> Rtl8821c(r, 1, board(0xCA to option, 0xB9 to 0x2B)).setParam(tables()) }
        val r = load(0)
        assertEquals("baseband reset: on, off, on", listOf(0x40, 0x43, 0x40, 0x43), r.log.filter { it.first == 0x0002 }.map { it.second })
        assertEquals(7, r.r8(0x001F)); assertEquals(7, r.r8(0x00EF))
        assertTrue("MAC table is bytes", Triple(0x0010, 0x43, 1) in r.log && Triple(0x0025, 0x1D, 1) in r.log)
        assertEquals(0x2B, r.bits(0x0024, 0x7e000000)); assertEquals(0x2B, r.bits(0x0028, 0x7e))
        assertEquals(3, r.bits(0x0808, 0x30000000)); assertEquals(0xAFFFAFFF.toInt(), r.r32(0x1C94))
        val agc = r.log.count { it.first == 0x081c }
        assertTrue("gain table written ($agc)", agc > 100)
        assertTrue("boards 2 and 4 get the second gain table too", load(2).log.count { it.first == 0x081c } > agc)
        assertTrue(r.log.count { it.first == 0x0C90 } > 500)
    }

    /** The tables' package condition: rfe_option bit 5 selects other rows (rtw_phy_setup_phy_cond). */
    @Test
    fun thePackageTypeSelectsItsRows() {
        val t = intArrayOf(0x80001004.toInt(), 0, 0x40000000, 0, 0x100, 1, 0xA0000000.toInt(), 0, 0x100, 2, 0xB0000000.toInt(), 0)
        fun rows(pkg: Int) = ArrayList<Int>().also { l -> Rtl8822bTables.walk(t, 1, 4, pkg) { _, v -> l += v } }
        assertEquals(listOf(1), rows(1)); assertEquals(listOf(2), rows(15))
    }

    /** rqpn_table_8821c and page_table_8821c, by number of bulk-OUT endpoints. */
    @Test
    fun queuesFollowTheEndpoints() {
        assertEquals(0xFEA0, Rtl8821c.queueMap(2)); assertEquals(0xF5A0, Rtl8821c.queueMap(3)); assertEquals(0xC5A0, Rtl8821c.queueMap(4))
        assertArrayEquals(intArrayOf(16, 0, 16, 0), Rtl8821c.queuePages(2)); assertArrayEquals(intArrayOf(16, 16, 16, 14), Rtl8821c.queuePages(4))
    }

    /** query_phy_status_page0 / _page1. */
    @Test
    fun signalReports() {
        val cck = ByteArray(32).also { it[13] = ((2 shl 5) or 10).toByte() } // step 2, fine gain 10
        assertArrayEquals(intArrayOf(-26), Rtl8821c.rxPower(cck, 0, 0))
        assertArrayEquals(intArrayOf(-18), Rtl8821c.rxPower(cck, 0, 2))
        cck[14] = 0x80.toByte() // step 10
        assertArrayEquals(intArrayOf(-48), Rtl8821c.rxPower(cck, 0, 2))
        assertArrayEquals("type 0 has 8 steps", intArrayOf(Rtl8822buMonitor.NO_SIGNAL), Rtl8821c.rxPower(cck, 0, 0))
        assertArrayEquals(intArrayOf(-60), Rtl8821c.rxPower(ByteArray(32).also { it[0] = 1; it[1] = 50 }, 0, 0))
        assertNull(Rtl8821c.rxPower(ByteArray(32).also { it[0] = 2 }, 0, 0))
    }

    @Test
    fun itsAdaptersAndFirmware() {
        for ((v, p) in listOf(0x0bda to 0xc811, 0x0bda to 0xc820, 0x2001 to 0x331d, 0x7392 to 0xd811, 0x2c4e to 0x0105))
            assertEquals(UsbWifi.Driver.RTL8821CU, UsbWifi.chipOf(v, p)?.driver)
        assertNotNull(WifiProbe.realtek(Rtl8821c.CHIP_ID)!!.chip)
        val fw = Firmware.needed(UsbWifi.Driver.RTL8821CU).single()
        assertTrue(fw in Firmware.DOWNLOAD_ONLY && fw !in Firmware.ALL)
        assertTrue(Firmware.url(fw).contains("/rtw88/rtw8821c_fw.bin?id="))
        assertFalse(File("src/full/assets/usbwifi/${fw.name}").exists())
    }
}
