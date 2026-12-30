package com.rfsentinel.app.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Unlisted USB WiFi adapters: each chip id maps to the driver the listed IDs of that chip use. */
class WifiProbeTest {

    @Test
    fun chipIdsPickTheListedDriver() {
        assertEquals(UsbWifi.chipOf(0x0bda, 0x8812)!!.driver, WifiProbe.realtek(0x04)!!.chip!!.driver)
        assertEquals(UsbWifi.chipOf(0x0bda, 0x0811)!!.driver, WifiProbe.realtek(0x05)!!.chip!!.driver)
        assertEquals(UsbWifi.chipOf(0x0bda, 0x8813)!!.driver, WifiProbe.realtek(0x08)!!.chip!!.driver)
        assertEquals(UsbWifi.chipOf(0x0bda, 0xb812)!!.driver, WifiProbe.realtek(0x0A)!!.chip!!.driver)
        assertEquals(UsbWifi.chipOf(0x0bda, 0x8179)!!.driver, WifiProbe.realtek(0x02)!!.chip!!.driver)
        assertEquals(UsbWifi.chipOf(0x0bda, 0x818b)!!.driver, WifiProbe.realtek(0x07)!!.chip!!.driver)
        assertEquals(UsbWifi.chipOf(0x0bda, 0xf179)!!.driver, WifiProbe.realtek(0x0C)!!.chip!!.driver)
        assertEquals(UsbWifi.chipOf(0x0bda, 0x8832)!!.driver, WifiProbe.realtek(0x50)!!.chip!!.driver)
        assertEquals(UsbWifi.chipOf(0x0e8d, 0x7612)!!.driver, WifiProbe.mediatek(0x76120044)!!.chip!!.driver)
        assertEquals(UsbWifi.chipOf(0x148f, 0x7610)!!.driver, WifiProbe.mediatek(0x76100044)!!.chip!!.driver)
        assertEquals(UsbWifi.chipOf(0x148f, 0x7601)!!.driver, WifiProbe.mediatek(0x76010500)!!.chip!!.driver)
        assertEquals(UsbWifi.chipOf(0x148f, 0x3070)!!.driver, WifiProbe.ralink(0x30700201)!!.chip!!.driver)
        assertEquals(UsbWifi.chipOf(0x148f, 0x5370)!!.driver, WifiProbe.ralink(0x53920242)!!.chip!!.driver)
        assertEquals(UsbWifi.chipOf(0x0e8d, 0x7961)!!.driver, WifiProbe.mt7921(0x00007961)!!.chip!!.driver)
        assertEquals(UsbWifi.chipOf(0x0e8d, 0x7925)!!.driver, WifiProbe.mt7921(0x00007925)!!.chip!!.driver)
    }

    /** Android offers to open RF Sentinel for every listed adapter: usb_device_filter.xml has them all. */
    @Test
    fun everyListedAdapterIsInTheUsbFilter() {
        val inFilter = Regex("vendor-id=\"(\\d+)\" product-id=\"(\\d+)\"")
            .findAll(java.io.File("src/main/res/xml/usb_device_filter.xml").readText())
            .map { it.groupValues[1].toInt() to it.groupValues[2].toInt() }.toSet()
        assertEquals(emptySet<Pair<Int, Int>>(), UsbWifi.SUPPORTED.keys - inFilter)
    }

    @Test
    fun knownChipsWithoutADriverAreNamedOnly() {
        assertEquals("RTL8192FU", WifiProbe.realtek(0x0D)!!.name)
        assertNull(WifiProbe.realtek(0x0D)!!.chip)
        assertNull(WifiProbe.ralink(0x35720000)!!.chip)
        assertNull(WifiProbe.mt7921(0x6639)!!.chip) // MT7927
    }

    @Test
    fun unknownAnswersAreNotGuessed() {
        assertNull(WifiProbe.realtek(0x00))
        assertNull(WifiProbe.realtek(0xEA)) // halmac's "powered down" marker
        assertNull(WifiProbe.mediatek(0))
        assertNull(WifiProbe.ralink(-1))
        assertNull(WifiProbe.mt7921(0x7902))
    }
}
