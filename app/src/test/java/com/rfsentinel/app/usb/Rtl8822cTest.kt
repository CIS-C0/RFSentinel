package com.rfsentinel.app.usb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Rtl8822cTest {

    @Test
    fun channelRegister() {
        assertEquals(0x3006, Rtl8822c.rf18For(0, 6))
        assertEquals(0x13d24, Rtl8822c.rf18For(0x13cff, 36))
        assertEquals(0x33164, Rtl8822c.rf18For(0, 100))
        assertEquals(0x53195, Rtl8822c.rf18For(0, 149))
        assertEquals(0x494, Rtl8822c.scoTracking(36))
        assertEquals(0x453, Rtl8822c.scoTracking(100))
        assertEquals(0x412, Rtl8822c.scoTracking(149))
    }

    @Test
    fun dacArithmetic() {
        assertEquals(-1, Rtl8822c.signed(0x3ff))
        assertTrue(Rtl8822c.inRange(0x3ff - 99))
        val v = IntArray(100) { if (it % 2 == 0) 0x3fe else 4 } // -2 and 4
        assertEquals(6, Rtl8822c.spread(v))
        Rtl8822c.sortSigned(v)
        assertEquals(0x3fe, v[0])
        assertEquals(1, Rtl8822c.offset(v))
        assertEquals(0x3fe, Rtl8822c.offset(IntArray(100) { 0x3fe }))
        assertEquals(0x80, Rtl8822c.vector(0))
        assertEquals(0x80 + 24, Rtl8822c.vector(0x400 - 10))
        assertEquals(0x7f - 24, Rtl8822c.vector(10))
    }

    @Test
    fun signalReport() {
        val cck = ByteArray(32).also { it[1] = 60; it[2] = 20; it[16] = 50; it[19] = 40 }
        // Path A's gain step is inside the bounds, path B's 10 above the upper one: 20 dB down.
        assertArrayEquals(intArrayOf(-50, -80), Rtl8822c.rxPower(cck, 0, 10, 30))
        val ofdm = ByteArray(32).also { it[0] = 1; it[1] = 70; it[2] = 0 }
        assertArrayEquals(intArrayOf(-40, Rtl8822buMonitor.NO_SIGNAL), Rtl8822c.rxPower(ofdm, 0, 0, 0))
        assertNull(Rtl8822c.rxPower(ByteArray(32).also { it[0] = 5 }, 0, 0, 0))
    }

    @Test
    fun tablesLoadAndApply() {
        for (name in listOf("agc_tab", "phy_reg", "radioa", "radiob")) {
            val file = "rtl8822c_$name.txt"
            val table = Rtl8822bTables.parseTable(File("src/main/assets/usbwifi/$file").readText(), file)
            var writes = 0
            Rtl8822bTables.walk(table, 3, 0) { _, _ -> writes++ }
            assertTrue(file, writes > 100)
        }
    }

    @Test
    fun idsAndFirmware() {
        assertEquals(UsbWifi.Driver.RTL8822CU, WifiProbe.realtek(Rtl8822c.CHIP_ID)?.chip?.driver)
        val fw = Firmware.needed(UsbWifi.Driver.RTL8822CU).single()
        assertTrue(fw in Firmware.DOWNLOAD_ONLY && fw !in Firmware.ALL)
    }
}
