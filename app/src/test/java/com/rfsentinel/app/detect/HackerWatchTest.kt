package com.rfsentinel.app.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HackerWatchTest {
    @Before fun reset() = HackerWatch.reset()

    private fun ble(mac: String, name: String? = null, uuids: List<Int> = emptyList(), mfr: Map<Int, ByteArray> = emptyMap(), rssi: Int = -60) =
        Advert(mac = mac, source = Advert.Source.BLE, rssi = rssi, name = name,
            serviceUuids = uuids.map { Advert.uuid16(it) }, manufacturerData = mfr, timestamp = 0L)

    private fun ap(mac: String, ssid: String, caps: String, ies: List<Pair<Int, ByteArray>> = emptyList()) =
        Advert(mac = mac, source = Advert.Source.WIFI, rssi = -60, name = ssid,
            wifi = Advert.WifiInfo(2437, caps, null, ies), timestamp = 0L)

    @Test
    fun skimmerAndFlipperSignatures() {
        assertEquals(Category.SKIMMER, SignatureEngine.classify(ble("AA:00:00:00:00:01", "HC-05")).first().category)
        assertEquals(90, SignatureEngine.classify(ble("AA:00:00:00:00:02", uuids = listOf(0x3082))).first().confidence)
        assertEquals("Flipper Zero", SignatureEngine.classify(ble("AA:00:00:00:00:03", mfr = mapOf(0x0E29 to ByteArray(2)))).first().label)
        assertTrue(SignatureEngine.classify(ble("AA:00:00:00:00:04", mfr = mapOf(0x0FBA to ByteArray(2)))).none { it.category == Category.HACKER })
    }

    @Test
    fun squachWatchSpyCamsAndWardrivers() {
        assertEquals("Hidden / spy camera (LookCam / HDWifiCam type)", SignatureEngine.classify(ap("12:34:56:78:9A:D0", "ACCQ-123456-ABCDE", "[ESS]")).first().label)
        assertEquals("Hidden / spy camera (Yoosee type)", SignatureEngine.classify(ap("12:34:56:78:9A:D1", "GW_IPC_12AB", "[ESS]")).first().label)
        assertTrue(SignatureEngine.classify(ap("12:34:56:78:9A:D2", "Home-123456-abcde", "[ESS]")).none { it.category == Category.OTHER_CAMERA })
        val bridge = Advert(mac = "AA:00:00:00:00:10", source = Advert.Source.BLE, rssi = -60, name = null,
            serviceUuids = listOf(java.util.UUID.fromString("47686f73-7445-5350-4272-696467655376")), timestamp = 0L)
        assertEquals(85, SignatureEngine.classify(bridge).first { it.category == Category.HACKER }.confidence)
        val esp = java.util.UUID.fromString("4fafc201-1fb5-459e-8fcc-c5c9c331914b")
        fun biscuit(name: String) = Advert(mac = "AA:00:00:00:00:11", source = Advert.Source.BLE, rssi = -60, name = name, serviceUuids = listOf(esp), timestamp = 0L)
        assertEquals("Wardriving board (Biscuit)", SignatureEngine.classify(biscuit("Biscuit")).first { it.category == Category.HACKER }.label)
        assertTrue(SignatureEngine.classify(biscuit("MyGadget")).none { it.category == Category.HACKER })
    }

    @Test
    fun pwnagotchiAndPineapple() {
        val ie = 221 to "{\"name\":\"pwny\",\"pwnd_tot\":12}".toByteArray()
        val h = SignatureEngine.classify(ap("DE:AD:BE:EF:00:01", "x", "[ESS]", listOf(ie))).first()
        assertEquals("Pwnagotchi (WiFi handshake grabber): pwny", h.label)
        assertTrue(SignatureEngine.classify(ap("00:11:22:33:44:55", "Pineapple_1A2B", "[ESS]")).any { it.label == "WiFi Pineapple" })
    }

    @Test
    fun evilTwinNeedsDifferentMakerAndSecurity() {
        assertNull(HackerWatch.evilTwin(ap("00:11:22:00:00:01", "CoffeeShop", "[WPA2-PSK-CCMP][ESS]")))
        assertNull(HackerWatch.evilTwin(ap("00:11:22:00:00:02", "CoffeeShop", "[ESS]"))) // same maker: second band / mesh
        assertNotNull(HackerWatch.evilTwin(ap("66:77:88:00:00:03", "CoffeeShop", "[ESS]")))
        // A box's protected network and its open guest one: only the ends of the address differ.
        assertNull(HackerWatch.evilTwin(ap("00:55:66:00:01:18", "BoxGuest", "[WPA2-PSK-CCMP][ESS]")))
        assertNull(HackerWatch.evilTwin(ap("02:55:66:00:01:10", "BoxGuest", "[ESS]")))
        assertNull(HackerWatch.evilTwin(ap("99:88:77:00:00:04", "Home", "[WPA2-PSK-CCMP][ESS]")))
        assertNull(HackerWatch.evilTwin(ap("12:34:56:00:00:05", "Home", "[WPA2-PSK-CCMP][ESS]"))) // both protected
        // Two phones' hotspots on the same default name, both private addresses: no maker to compare.
        assertNull(HackerWatch.evilTwin(ap("46:1C:CB:0F:98:B2", "HONOR X7d 5G", "[WPA2-PSK-CCMP][ESS]")))
        assertNull(HackerWatch.evilTwin(ap("B2:3D:EF:76:0D:A4", "HONOR X7d 5G", "[ESS]")))
    }

    @Test
    fun extenderSetupNetworkIsAWeakTwin() {
        assertNull(HackerWatch.evilTwin(ap("00:11:22:00:00:11", "TP-Link_Extender", "[WPA2-PSK-CCMP][ESS]")))
        assertEquals(30, HackerWatch.evilTwin(ap("66:77:88:00:00:13", "TP-Link_Extender", "[ESS]"))!!.confidence)
        assertNull(HackerWatch.evilTwin(ap("00:11:22:00:00:12", "TextNext", "[WPA2-PSK-CCMP][ESS]")))
        assertEquals(45, HackerWatch.evilTwin(ap("66:77:88:00:00:14", "TextNext", "[ESS]"))!!.confidence)
    }

    @Test
    fun aTwinAlertsWhenPhonesAreThrownOffTheRealNetwork() {
        assertNull(HackerWatch.evilTwin(ap("00:11:22:00:00:12", "TextNext", "[WPA2-PSK-CCMP][ESS]")))
        HackerWatch.noteDeauth("00:11:22:00:00:12", 0L)
        assertEquals(80, HackerWatch.evilTwin(ap("66:77:88:00:00:14", "TextNext", "[ESS]"))!!.confidence)
        // Someone else's network under attack says nothing about this one.
        assertNull(HackerWatch.evilTwin(ap("00:11:22:00:00:15", "Bakery", "[WPA2-PSK-CCMP][ESS]")))
        assertEquals(45, HackerWatch.evilTwin(ap("66:77:88:00:00:16", "Bakery", "[ESS]"))!!.confidence)
        // The attack starts after the copy was listed: it alerts then, once.
        assertNull(HackerWatch.evilTwin(ap("66:77:88:00:00:16", "Bakery", "[ESS]")))
        HackerWatch.noteDeauth("00:11:22:00:00:15", 0L)
        assertEquals(80, HackerWatch.evilTwin(ap("66:77:88:00:00:16", "Bakery", "[ESS]"))!!.confidence)
        assertNull(HackerWatch.evilTwin(ap("66:77:88:00:00:16", "Bakery", "[ESS]")))
    }

    @Test
    fun aCrowdOfPhonesNearAndFarIsNotAFlood() {
        val popup = mapOf(0x004C to byteArrayOf(0x0F, 0x05))
        for (i in 0 until HackerWatch.SPAM_THRESHOLD * 2)
            assertNull(HackerWatch.bleSpam(ble("AA:BB:CE:00:00:%02X".format(i), mfr = popup, rssi = -45 - i % 50), 1_000L + i * 100))
    }

    @Test
    fun theSerialServiceAloneIsNotASkimmerAlert() {
        val a = ble("AA:BB:CC:00:02:00", uuids = listOf(0x1101))
        assertTrue(HackerWatch.signatures(a).filter { it.category == Category.SKIMMER }.all { it.confidence < 50 })
        assertTrue(HackerWatch.signatures(ble("AA:BB:CC:00:02:01", name = "HC-05")).any { it.category == Category.SKIMMER && it.confidence >= 50 })
    }

    @Test
    fun spamFloodAfterManyNewPopups() {
        val popup = mapOf(0x004C to byteArrayOf(0x0F, 0x05))
        var hit: Hit? = null
        for (i in 0 until HackerWatch.SPAM_THRESHOLD) hit = HackerWatch.bleSpam(ble("AA:BB:CC:00:00:%02X".format(i), mfr = popup), 1_000L + i * 100)
        assertNotNull(hit)
        assertNull(HackerWatch.bleSpam(ble("AA:BB:CC:00:01:00", mfr = popup), 10_000L)) // one alert, then quiet
        assertNull(HackerWatch.bleSpam(ble("AA:BB:CC:00:01:01"), 10_000L))              // not a pop-up
    }

    @Test
    fun oneAddressHeardAgainIsNotASpamFlood() {
        // Its classification cache cleared (watchlist edit, new evidence): the same phones look "new" again.
        val popup = mapOf(0x004C to byteArrayOf(0x07, 0x19))
        val t0 = 50_000_000L
        for (round in 0 until 3) for (i in 0 until HackerWatch.SPAM_THRESHOLD / 2)
            assertNull(HackerWatch.bleSpam(ble("AA:BB:CD:00:00:%02X".format(i), mfr = popup), t0 + round * 1_000L + i))
    }

    @Test
    fun actionCamerasAndTrafficSystems() {
        assertEquals("GoPro camera", SignatureEngine.classify(ble("AA:00:00:00:00:10", mfr = mapOf(0x02F2 to ByteArray(2)))).first().label)
        assertEquals("GoPro camera", SignatureEngine.classify(ble("AA:00:00:00:00:11", uuids = listOf(0xFEA6))).first().label)
        assertEquals("Insta360 camera", SignatureEngine.classify(ble("AA:00:00:00:00:12", mfr = mapOf(0x10D7 to ByteArray(2)))).first().label)
        assertEquals("DJI Osmo camera", SignatureEngine.classify(ap("20:1F:55:11:22:33", "x", "[ESS]")).first { it.category == Category.OTHER_CAMERA }.label)
        assertEquals("SJCAM camera", SignatureEngine.classify(ap("12:34:56:78:9A:BC", "SJ4000WIFI", "[WPA2-PSK-CCMP][ESS]")).first().label)
        assertEquals("GoPro camera", SignatureEngine.classify(ap("12:34:56:78:9A:BD", "HERO12 Black", "[WPA2-PSK-CCMP][ESS]")).first().label)
        assertEquals("Ricoh THETA 360 camera", SignatureEngine.classify(ap("12:34:56:78:9A:BE", "THETAYL12345678", "[WPA2-PSK-CCMP][ESS]")).first().label)
        assertTrue(SignatureEngine.classify(ap("12:34:56:78:9A:BF", "Heroes Cafe", "[ESS]")).none { it.category == Category.OTHER_CAMERA })
        assertEquals("Hidden / spy camera (V380 type)", SignatureEngine.classify(ap("12:34:56:78:9A:C0", "MV12345678", "[ESS]")).first().label)
        assertEquals("Hidden / spy camera (LookCam Pro type)", SignatureEngine.classify(ap("12:34:56:78:9A:C1", "DGK-123456-ABCDE", "[ESS]")).first().label)
        assertTrue(SignatureEngine.classify(ap("12:34:56:78:9A:C2", "MV Office", "[ESS]")).none { it.category == Category.OTHER_CAMERA })
        assertEquals("Redflex traffic / plate-camera hardware", SignatureEngine.classify(ap("00:30:7E:11:22:33", "x", "[ESS]")).first().label)
        assertTrue(SignatureEngine.classify(ap("00:17:3D:11:22:33", "x", "[ESS]")).none { it.category == Category.OTHER_CAMERA })
    }
}
