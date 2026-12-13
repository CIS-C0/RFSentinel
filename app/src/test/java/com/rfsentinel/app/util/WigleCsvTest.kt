package com.rfsentinel.app.util

import com.rfsentinel.app.data.TripDeviceEntity
import com.rfsentinel.app.data.TripPingEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Trace › Export › WiGLE CSV ([TripExport.wigleCsv]). */
class WigleCsvTest {
    private fun dev(mac: String, source: String, wifi: String?, lat: Double? = 10.0) = TripDeviceEntity(
        tripId = 1, mac = mac, label = "x", name = "Net, \"A\"", vendor = null, deviceType = null, source = source,
        category = null, confidence = 0, evidence = null, firstSeen = 0L, lastSeen = 0L, bestRssi = -60,
        lat = lat, lon = lat?.let { 20.0 }, wifi = wifi)

    @Test
    fun accessPointsAndBleOnlyWithPositions() {
        val csv = TripExport.wigleCsv("WigleWifi-1.6,appRelease=t", listOf(
            dev("aa:bb:cc:dd:ee:ff", "WIFI", "5180|[WPA2-PSK-CCMP][ESS]"),
            dev("11:22:33:44:55:66", "BLE", null),
            dev("22:22:33:44:55:66", "WIFI", null), // a client: left out
            dev("33:22:33:44:55:66", "BLE", null, lat = null) // no position: left out
        ), emptyList()).lines().filter { it.isNotEmpty() }
        assertEquals(4, csv.size)
        assertTrue(csv[1].startsWith("MAC,SSID,AuthMode,FirstSeen,Channel,Frequency,RSSI"))
        assertEquals("AA:BB:CC:DD:EE:FF,\"Net, \"\"A\"\"\",[WPA2-PSK-CCMP][ESS],1970-01-01 00:00:00,36,5180,-60,10.0000000,20.0000000,0,0,,,WIFI", csv[2])
        assertTrue(csv[3].endsWith(",BLE") && csv[3].contains("Misc [LE]"))
    }

    @Test
    fun oneRowPerSightingWhenLogged() {
        val d = dev("11:22:33:44:55:66", "BLE", null)
        val pings = listOf(TripPingEntity(tripId = 1, mac = d.mac, time = 1000L, rssi = -70, lat = 1.0, lon = 2.0),
            TripPingEntity(tripId = 1, mac = d.mac, time = 2000L, rssi = -50, lat = 1.1, lon = 2.1))
        assertEquals(4, TripExport.wigleCsv("p", listOf(d), pings).lines().count { it.isNotEmpty() })
        assertEquals(1, TripExport.wifiChannel(2412)); assertEquals(14, TripExport.wifiChannel(2484)); assertEquals(1, TripExport.wifiChannel(5955))
    }
}
