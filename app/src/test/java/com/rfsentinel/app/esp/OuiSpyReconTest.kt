package com.rfsentinel.app.esp

import com.rfsentinel.app.detect.Category
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Lines shaped like the firmware's own format strings (OUI SPY for the app, Dec 2026 build), with made-up values. */
class OuiSpyReconTest {

    private fun sighting(line: String) = (OuiSpyRecon.parse(line) as OuiSpyRecon.Line.Sighting).s

    @Test fun aCatchBecomesASightingWithTheBoardsVerdict() {
        val s = sighting("""DET {"mac":"aa:bb:cc:00:11:22","alias":"","rssi":-61,"type":"BLE_CID","match":"0A8C","desc":"Axon body cam","node":"1A2B3C","dom":"ble"}""")
        assertEquals("AA:BB:CC:00:11:22", s.mac)
        assertEquals(-61, s.rssi)
        assertTrue(s.ble)
        assertEquals(0x0A8C, s.companyId)
        assertEquals(Category.BODY_CAM, s.hits.single().category)
        assertEquals("Axon body cam", s.hits.single().label)
    }

    @Test fun oldReplayedCatchesAndBrokenAddressesAreDropped() {
        assertTrue(OuiSpyRecon.parse("""DET {"mac":"AA:BB:CC:00:11:22","rssi":-61,"type":"BLE_MAC","match":"AABBCC","desc":"x","node":"1","dom":"","age":600}""") is OuiSpyRecon.Line.Other)
        assertTrue(OuiSpyRecon.parse("""DET {"mac":"not-a-mac","rssi":-61}""") is OuiSpyRecon.Line.Other)
        assertTrue(OuiSpyRecon.parse("""DET {broken""") is OuiSpyRecon.Line.Other)
        assertTrue(OuiSpyRecon.parse("BLEDIAG {\"air\":\"x\"}") is OuiSpyRecon.Line.Other)
    }

    @Test fun trackersAreLeftToRfSentinelsOwnCheckAndUnknownCatchesGoToTheWatchlist() {
        assertNull(OuiSpyRecon.categoryOf("AirTag (Find My) BLE_CID 004C"))
        assertEquals(Category.GLASSES, OuiSpyRecon.categoryOf("Meta glasses BLE_CID 01AB"))
        assertEquals(Category.CUSTOM, OuiSpyRecon.categoryOf("Seen during the walk BLE_MAC 112233")) // "during" is not "ring"
        assertEquals(Category.NETWORK_CAMERA, OuiSpyRecon.categoryOf("Ring doorbell"))
    }

    @Test fun aDroneKeepsItsPositionAndPilot() {
        val s = sighting("""RID {"mac":"60:60:1F:00:00:01","node":"1A2B3C","rssi":-70,"src":"ble","id":"1581F000TEST","idt":1,"uat":2,"lat":10.0000000,"lon":20.0000000,"alt":120,"altb":118,"hagl":80,"spd":3.50,"vspd":0.00,"hdg":90.0,"st":2,"plat":10.0010000,"plon":20.0010000,"palt":5,"ploc":1}""")
        val rid = s.remoteId!!
        assertEquals("1581F000TEST", rid.uasId)
        assertEquals(10.0, rid.latitude!!, 1e-9)
        assertEquals(20.001, rid.operatorLongitude!!, 1e-9)
        assertEquals(Category.DRONE, s.hits.single().category)
    }

    @Test fun wardriveLinesComeInAsPlainDevices() {
        val w = sighting("""WD {"t":"wifi","mac":"AA:BB:CC:00:11:33","ssid":"Cafe","ch":6,"rssi":-55,"sec":"WPA2","hidden":0,"wps":0,"new":1,"node":"1A2B3C"}""")
        assertEquals(2437, w.frequencyMhz)
        assertEquals("[WPA2]", w.capabilities)
        assertEquals("Cafe", w.name)
        assertTrue(w.hits.isEmpty())
        val b = sighting("""WD {"t":"ble","mac":"AA:BB:CC:00:11:44","name":"Watch","rssi":-80,"rnd":1,"new":0,"node":"1A2B3C"}""")
        assertTrue(b.ble)
        assertEquals("Watch", b.name)
    }

    @Test fun theRunningModeIsRead() {
        assertNull((OuiSpyRecon.parse("[OUI-SPY] no mode running (pick one in the app, or blue <mode>)") as OuiSpyRecon.Line.Mode).running)
        assertEquals("detector", (OuiSpyRecon.parse("OK mode detector live") as OuiSpyRecon.Line.Mode).running)
    }

    @Test fun linesSplitOverNotificationsAreJoined() {
        val lines = OuiSpyRecon.Lines()
        assertTrue(lines.feed("DET {\"mac\":\"AA:BB".toByteArray()).isEmpty())
        assertEquals(listOf("DET {\"mac\":\"AA:BB:CC\"}", "OK"), lines.feed(":CC\"}\r\nOK\nWD {".toByteArray()))
        assertEquals(listOf("WD {}"), lines.feed("}\n".toByteArray()))
        // A stream with no line end never grows without bound.
        lines.feed(ByteArray(5000) { 'x'.code.toByte() })
        assertEquals(listOf("y"), lines.feed("y\n".toByteArray()))
    }
}
