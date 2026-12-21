package com.rfsentinel.app.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** MT7610U: USB IDs, the tables taken from the Linux driver, and the EEPROM maths. */
class Mt7610uDriverTest {

    @Test
    fun usbIds() {
        assertEquals(UsbWifi.Driver.MT7610U, UsbWifi.chipOf(0x0e8d, 0x7610)?.driver)
        assertEquals(UsbWifi.Driver.MT7610U, UsbWifi.chipOf(0x2357, 0x0105)?.driver) // Archer T1U
        assertEquals("Linux lists it for both chips; it stays on the MT7612U", UsbWifi.Driver.MT7612U, UsbWifi.chipOf(0x7392, 0xb711)?.driver)
        assertEquals("mt7610u.bin", Firmware.needed(UsbWifi.Driver.MT7610U).single().name)
    }

    @Test
    fun autoResponderStaysOff() {
        val mac = Mt7610uTables.MAC
        val i = (mac.indices step 2).single { mac[it] == 0x1404 }
        assertEquals(0, mac[i + 1] and 1)
    }

    @Test
    fun everyHopChannelHasARow() {
        val have = Mt7610uTables.CHANNELS.associateBy { it[0] }
        val hop = (1..14) + listOf(36, 40, 44, 48, 52, 56, 60, 64, 100, 104, 108, 112, 116, 120, 124, 128, 132, 136, 140, 144, 149, 153, 157, 161, 165)
        for (ch in hop) assertEquals("channel $ch", 21, have[ch]?.size)
        assertTrue(have.values.all { it[1] and (if (it[0] <= 14) 0x100 else 0x200) != 0 })
    }

    @Test
    fun freqOffset() {
        assertEquals(0x1b, Mt7612uMonitor.x0FreqOffset(0x20, 0x85)) // top bit set: positive, subtracted
        assertEquals(0x25, Mt7612uMonitor.x0FreqOffset(0x20, 0x05))
        assertEquals(0, Mt7612uMonitor.x0FreqOffset(0xff, 0xff)) // unwritten
    }

    @Test
    fun agcGainLoweredByTwiceTheLna() {
        assertEquals(0x12341a78, Mt7612uMonitor.x0AgcGain(0x12341e78, 2))
        assertEquals(0x12347f78, Mt7612uMonitor.x0AgcGain(0x12340178, 1)) // wraps within the 7-bit field, as Linux does
    }

    @Test
    fun mt7612uGainPerBandAndChain() {
        val ee = ByteArray(512)
        fun put(at: Int, v: Int) { ee[at] = v.toByte() }
        put(0x44, 0x8c); put(0x45, 0x0a) // LNA 2.4 GHz +12, 5 GHz -10 (top bit clear: minus)
        put(0x49, 0x86); put(0x4d, 0xff) // up to channel 128 +6; above: blank, the first one
        put(0x46, 0xc3); put(0x47, 0x83) // offsets 2.4 GHz: +3 and -3
        put(0x4a, 0xff); put(0x4b, 0x43) // 5 GHz: blank, and not enabled
        assertEquals(Mt7612uMonitor.Companion.RxGain(3, -3, 12), Mt7612uMonitor.rxGain(ee, 6))
        assertEquals(Mt7612uMonitor.Companion.RxGain(0, 0, -10), Mt7612uMonitor.rxGain(ee, 36))
        assertEquals(6, Mt7612uMonitor.rxGain(ee, 100).lna)
        assertEquals(-10, Mt7612uMonitor.rxGain(ee, 149).lna)
        assertEquals(0x0a860a8c, Mt7612uMonitor.mcuGain(ee))
        put(0x36, 0x04) // the board has its own 2.4 GHz LNA
        assertEquals(0, Mt7612uMonitor.rxGain(ee, 6).lna)
        assertEquals(-10, Mt7612uMonitor.rxGain(ee, 36).lna)
    }
}
