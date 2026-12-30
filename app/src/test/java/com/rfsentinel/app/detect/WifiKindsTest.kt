package com.rfsentinel.app.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File

/** What a network is when its maker makes several things: the network's own shape decides, not the maker alone. */
class WifiKindsTest {
    companion object {
        @BeforeClass @JvmStatic fun load() = VendorDb.load { File("src/main/assets", it).inputStream() }
    }

    private fun ap(mac: String, name: String?, caps: String = "[WPA2-PSK-CCMP][ESS]", client: Boolean = false) = Advert(
        mac, Advert.Source.WIFI, -70, name, wifi = Advert.WifiInfo(2437, caps, null, emptyList(), client = client))
    private fun type(a: Advert, vendor: String? = VendorDb.macVendor(a.mac)) = DeviceIntel.identify(a, vendor).type

    @Test fun cameraMakersNetworks() {
        val eufy = "8C:85:80:11:22:33"
        assertEquals("Camera hub or recorder - Eufy (Anker)", type(ap(eufy, null)))
        assertEquals("Camera hub or recorder - Eufy (Anker)", type(ap(eufy, "plain name")))
        assertEquals("Security camera / doorbell (WiFi)", type(ap(eufy, "plain name", "[ESS]")))
        assertEquals(DeviceIntel.WIFI_CLIENT_TYPE, type(ap(eufy, null, client = true)))
        assertEquals("saved before", "Camera hub or recorder - Eufy (Anker)", DeviceIntel.savedType("Hidden WiFi network - Smart Innovation", null, eufy))
        assertEquals("a random address says no maker", "Hidden WiFi network", type(ap("8E:85:80:11:22:33", null)))
    }

    @Test fun googlesPlainNetworkIsARouter() {
        val google = "Google, Inc."
        assertEquals("Home router - Google / Nest Wifi", type(ap("02:00:00:11:22:33", "plain name"), google))
        assertEquals("Home router - Google / Nest Wifi", DeviceIntel.savedType("Smart-home / camera device (WiFi)", google, "02:00:00:11:22:33"))
        assertEquals("Smart-home / camera device (WiFi)", DeviceIntel.savedType("Smart-home / camera device (WiFi)", "Amazon Technologies Inc.", "02:00:00:11:22:33"))
        assertTrue(DeviceIntel.isRouter(type(ap("02:00:00:11:22:33", "plain name"), google)))
    }

    @Test fun wifiDirectIsNotAlwaysAPrinter() {
        for ((name, kind) in listOf(
            "DIRECT-1A-HP OfficeJet Pro" to "Printer (WiFi)", "HP-Print-1A-LaserJet" to "Printer (WiFi)",
            "DIRECT-1AEPSON-Series" to "Printer (WiFi)", "DIRECT-roku-123-456789" to "Smart TV / streaming device",
            "DIRECT-aB-Car_1234" to "Vehicle WiFi", "CARLINK-1234" to "Vehicle WiFi", "DIRECT-aBcDeF" to "WiFi Direct device",
            "Dash-Cam-1234" to "Dashcam", "SkyBell_123" to "Security camera / doorbell"
        )) assertEquals(name, kind, type(ap("06:00:00:11:22:33", name)))
    }

    @Test fun aCarPlayAdapterIsNoCamera() {
        fun cameras(name: String?) = SignatureEngine.classify(ap("BC:FD:0C:11:22:33", name)).count { it.category == Category.NETWORK_CAMERA }
        assertEquals(1, cameras("V1234"))
        assertEquals(0, cameras("CARLINK-1234"))
        assertEquals("Dashcam", type(ap("BC:FD:0C:11:22:33", "V1234")))
    }
}
