package com.rfsentinel.app.detect

import com.rfsentinel.app.service.DeviceRegistry
import com.rfsentinel.app.ui.DeviceFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/** The shortcuts of the per-advert path say the same as the long way. */
class HotPathTest {
    @Test
    fun shortUuidsMatchTheBaseUuidText() {
        for (s in listOf(0, 1, 0x180F, 0xFEAA, 0xFFFA, 0xFFFF, 0x1FEAA)) {
            val text = "%08x-0000-1000-8000-00805f9b34fb".format(s and 0xFFFF)
            assertEquals(UUID.fromString(text), Advert.uuid16(s))
            assertEquals(s and 0xFFFF, Advert.shortOf(UUID.fromString(text)))
        }
        // 32-bit short, and one digit off in each part of the base.
        for (t in listOf("1000feaa-0000-1000-8000-00805f9b34fb", "8000feaa-0000-1000-8000-00805f9b34fb", "0000feaa-0001-1000-8000-00805f9b34fb",
            "0000feaa-0000-1001-8000-00805f9b34fb", "0000feaa-0000-1000-8000-00805f9b34fc", "7905fff0-b5ce-4e99-a40f-4b1e122d00d0"))
            assertNull(t, Advert.shortOf(UUID.fromString(t)))
    }

    @Test
    fun memoAsksOncePerTextAndRemembersNothingFound() {
        var asked = 0
        val m = Memo<String?>(max = 3) { asked++; if (it == "none") null else it.uppercase() }
        repeat(5) { assertEquals("A", m("a")); assertNull(m("none")) }
        assertEquals(2, asked)
        repeat(10) { assertEquals("X$it", m("x$it")) } // past max: starts over, still right
        assertNull(m("none"))
    }

    @Test
    fun aHiddenNetworkTakesItsRoutersTypeInTheLightSnapshotToo() {
        val now = 1_000_000L
        DeviceRegistry.startSession(now)
        fun ap(mac: String, ssid: String?) = Advert(mac, Advert.Source.WIFI, -50, ssid, wifi = Advert.WifiInfo(2437, "[WPA2][ESS]", null, emptyList()), timestamp = now)
        fun report(a: Advert, type: String) = DeviceRegistry.report(a, emptyList(), DeviceIntel.Identity(type, emptyList()), null, null, null, now)
        report(ap("04:11:22:33:44:50", "Home"), "Home router - Sagemcom")
        report(ap("06:11:22:33:44:51", null), "Hidden WiFi network")
        report(ap("06:11:22:33:55:51", null), "Hidden WiFi network")
        val types = DeviceRegistry.snapshot(now).associate { it.mac to it.deviceType }
        assertEquals("Home router - Sagemcom (hidden network)", types["06:11:22:33:44:51"])
        assertEquals("Hidden WiFi network", types["06:11:22:33:55:51"])
        assertEquals(types["06:11:22:33:44:51"], DeviceRegistry.get("06:11:22:33:44:51")!!.deviceType)
        // Silent past the limit: dropped; just heard: kept.
        report(ap("04:11:22:33:44:50", "Home"), "Home router - Sagemcom")
        assertTrue(DeviceRegistry.snapshot(now + DeviceRegistry.PRUNE_AFTER_MS + 1).isEmpty())
        DeviceRegistry.clear()
    }

    @Test
    fun filtersSortTheSameTypesOnASharedSeen() {
        fun seen(type: String, name: String? = null) = DeviceFilter.Seen("04:00:00:00:00:01", type, name, emptyList(), setOf(Advert.Source.BLE), false)
        val car = seen("Vehicle WiFi - Kia"); val pc = seen("Bluetooth device", "DESKTOP-1A2B3C4"); val plain = seen("Bluetooth device")
        repeat(2) {
            assertEquals(listOf(DeviceFilter.VEHICLES), DeviceFilter.KINDS.filter { it.matches(car) })
            assertEquals(listOf(DeviceFilter.COMPUTERS), DeviceFilter.KINDS.filter { it.matches(pc) })
            assertTrue(DeviceFilter.OTHER.matches(plain))
        }
    }
}
