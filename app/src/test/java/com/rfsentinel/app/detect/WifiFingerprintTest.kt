package com.rfsentinel.app.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File

class WifiFingerprintTest {

    companion object {
        @BeforeClass
        @JvmStatic
        fun loadVendors() {
            VendorDb.load { File("src/main/assets", it).inputStream() }
        }
    }

    private fun tlv(type: Int, value: ByteArray) =
        byteArrayOf((type shr 8).toByte(), type.toByte(), (value.size shr 8).toByte(), value.size.toByte()) + value

    private fun wps(vararg attrs: ByteArray) =
        221 to (byteArrayOf(0x00, 0x50, 0xF2.toByte(), 0x04) + attrs.fold(ByteArray(0)) { a, b -> a + b })

    private val routerType = tlv(0x1054, byteArrayOf(0, 6, 0x00, 0x50, 0xF2.toByte(), 0x04, 0, 2))

    private fun wifi(mac: String, ssid: String?, ies: List<Pair<Int, ByteArray>>) =
        Advert(mac, Advert.Source.WIFI, -60, ssid, wifi = Advert.WifiInfo(2437, "[WPA2-PSK-CCMP]", "WiFi 6 (802.11ax)", ies))

    @Test
    fun wpsGivesMakeAndModel() {
        val ies = listOf(wps(
            tlv(0x1021, "NETGEAR, Inc.".toByteArray()),
            tlv(0x1023, "R7000".toByteArray()),
            tlv(0x1024, "R7000".toByteArray()),
            tlv(0x1011, "Nighthawk".toByteArray()),
            routerType
        ))
        val info = WifiFingerprint.parse(ies)
        assertEquals("NETGEAR R7000", info.model)
        assertEquals("Router", info.deviceKind)
        assertEquals("Nighthawk", info.deviceName)

        val id = DeviceIntel.identify(wifi("02:11:22:33:44:55", null, ies))
        assertEquals("Home router - NETGEAR R7000", id.type)
        assertTrue(id.facts.contains("Identified by" to "home router maker (address or WPS)"))
        assertTrue(id.facts.contains("Network name" to "Hidden (not broadcast)"))
    }

    @Test
    fun wpsSplitOverTwoElementsAndPlaceholdersIgnored() {
        val whole = tlv(0x1021, "TP-Link".toByteArray()) + tlv(0x1023, "Archer AX55".toByteArray())
        val ies = listOf(
            221 to (byteArrayOf(0x00, 0x50, 0xF2.toByte(), 0x04) + whole.copyOfRange(0, 6)),
            221 to (byteArrayOf(0x00, 0x50, 0xF2.toByte(), 0x04) + whole.copyOfRange(6, whole.size))
        )
        assertEquals("TP-Link Archer AX55", WifiFingerprint.parse(ies).model)
        val junk = listOf(wps(tlv(0x1021, "0000".toByteArray()), tlv(0x1023, "Wireless Router".toByteArray())))
        assertNull(WifiFingerprint.parse(junk).model)
    }

    @Test
    fun ciscoApNameAndVendorElements() {
        val cisco = 133 to (ByteArray(10) + "LOBBY-AP-02".toByteArray() + ByteArray(5) + ByteArray(4))
        val broadcom = 221 to byteArrayOf(0x00, 0x10, 0x18, 0x02, 0x00)
        val apple = 221 to byteArrayOf(0x00, 0x17, 0xF2.toByte(), 0x0A, 0x00)
        val wmm = 221 to byteArrayOf(0x00, 0x50, 0xF2.toByte(), 0x02, 0x01)
        val info = WifiFingerprint.parse(listOf(cisco, broadcom, apple, wmm))
        assertEquals("LOBBY-AP-02", info.ciscoApName)
        assertTrue(info.chipsetVendors.single().contains("Broadcom", true))
        assertTrue(info.equipmentVendors.single().contains("Apple", true))

        // Locally administered BSSID (no registrant): the equipment vendor IE names the maker.
        val id = DeviceIntel.identify(wifi("06:11:22:33:44:55", null, listOf(broadcom, apple)))
        assertEquals("Hidden WiFi network - Apple", id.type)
    }

    @Test
    fun hiddenNetworkFallsBackToBssidRegistrant() {
        val mac = "00:30:44:12:34:56" // Cradlepoint: a vehicle router kind wins
        val id = DeviceIntel.identify(wifi(mac, null, emptyList()), VendorDb.macVendor(mac))
        assertEquals("Vehicle / cellular router (WiFi)", id.type)
        assertEquals("NETGEAR", DeviceIntel.shortVendor("NETGEAR, Inc."))
        assertEquals("Cisco", DeviceIntel.shortVendor("Cisco Systems, Inc"))
        assertEquals("Samsung Electronics Co.,Ltd".let { DeviceIntel.shortVendor(it) }, "Samsung")
    }

    @Test
    fun sameAccessPointHeuristic() {
        assertTrue(WifiFingerprint.sameAccessPoint("A4:2B:B0:11:22:30", "A6:2B:B0:11:22:31"))  // virtual BSSID
        assertTrue(WifiFingerprint.sameAccessPoint("A4:2B:B0:11:22:30", "A4:2B:B0:11:22:38"))  // other band
        assertFalse(WifiFingerprint.sameAccessPoint("A4:2B:B0:11:22:30", "A4:2B:B0:11:23:30")) // other device
        assertFalse(WifiFingerprint.sameAccessPoint("A4:2B:B0:11:22:30", "B8:2B:B0:11:22:30")) // different maker
        assertFalse(WifiFingerprint.sameAccessPoint("A4:2B:B0:11:22:30", "A4:2B:B0:11:22:30"))
    }

    /** The fast comparison answers as the plain one did, for addresses that differ in every way that matters. */
    @Test
    fun sameAccessPointMatchesThePlainWay() {
        fun plain(a: String, b: String): Boolean {
            val x = a.split(':').mapNotNull { it.toIntOrNull(16) }
            val y = b.split(':').mapNotNull { it.toIntOrNull(16) }
            if (x.size != 6 || y.size != 6 || a.equals(b, ignoreCase = true)) return false
            if ((1..4).any { x[it] != y[it] }) return false
            if (kotlin.math.abs(x[5] - y[5]) > 16) return false
            return x[0] == y[0] || (x[0] and 0x02) != 0 || (y[0] and 0x02) != 0
        }
        val r = java.util.Random(3)
        var same = 0
        repeat(200_000) {
            val m = IntArray(6) { r.nextInt(256) }
            val n = m.clone().also { it[5] = (m[5] + r.nextInt(41) - 20) and 255 }
            if (r.nextInt(3) > 0) n[0] = r.nextInt(256)
            if (r.nextInt(4) == 0) n[1 + r.nextInt(4)] = r.nextInt(256)
            val a = m.joinToString(":") { "%02X".format(it) }
            var b = n.joinToString(":") { "%02x".format(it) }
            if (r.nextInt(20) == 0) b = b.replaceRange(r.nextInt(17).let { it..it }, "g")
            assertEquals("$a $b", plain(a, b), WifiFingerprint.sameAccessPoint(a, b))
            if (plain(a, b)) same++
        }
        assertTrue("$same", same > 10_000)
    }

    /** Protected Management Frames: from the RSN element's capabilities, past the lists before them. */
    @Test
    fun deauthProtectionFromTheBeacon() {
        fun hex(h: String) = h.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        fun of(caps: String, vararg ies: Pair<Int, String>, client: Boolean = false) =
            WifiFingerprint.deauthProtection(Advert.WifiInfo(2437, caps, null, ies.map { it.first to hex(it.second) }, client = client))?.name
        val head = "0100 000FAC04 0100 000FAC04"
        val psk = "0100 000FAC02"
        val both = "0200 000FAC02 000FAC08"
        assertEquals("NONE", of("", 48 to "$head $psk 0000"))
        assertEquals("PARTIAL", of("", 48 to "$head $both 8000"))
        assertEquals("FULL", of("", 48 to "$head 0100 000FAC08 C000"))
        // Two pairwise ciphers move the capabilities; an element that stops early has none.
        assertEquals("FULL", of("", 48 to "0100 000FAC02 0200 000FAC04 000FAC02 $psk CC00"))
        assertEquals("NONE", of("", 48 to "$head $psk"))
        assertEquals("NONE", of("", 48 to "0100"))
        assertEquals("NONE", of("", 48 to "0100 000FAC04 FFFF 000FAC04"))
        // WPA3 Compatibility Mode: only newer devices are protected.
        assertEquals("PARTIAL", of("", 48 to "$head $psk 0000", 221 to "506F9A29 $head 0100 000FAC08 C000"))
        assertEquals("NONE", of("", 48 to "$head $psk 0000", 221 to "506F9A10 $head 0100 000FAC08 C000"))
        // The phone's own words when it gives no elements; no guess without either.
        assertEquals("FULL", of("[RSN-SAE-CCMP][ESS][MFPR][MFPC]"))
        assertEquals("PARTIAL", of("[RSN-PSK+SAE-CCMP][ESS][MFPC]"))
        assertEquals(null, of("[WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS]"))
        assertEquals(null, of("[ESS]"))
        assertEquals("NONE", of("[ESS]", 0 to "61"))
        assertEquals(null, of("", 48 to "$head $psk 0000", client = true))
    }
}
