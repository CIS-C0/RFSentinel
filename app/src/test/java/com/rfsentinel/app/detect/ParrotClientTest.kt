package com.rfsentinel.app.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A Parrot address that joins networks is more often a car system than a drone: listed, but no alert by default. */
class ParrotClientTest {
    private fun hit(mac: String, client: Boolean, name: String? = null) = SignatureEngine.classify(
        Advert(mac, Advert.Source.WIFI, -65, name, wifi = Advert.WifiInfo(2452, "", null, emptyList(), client), addressType = AddressType.PUBLIC)
    ).single { it.category == Category.DRONE }

    @Test fun aClientStaysBelowTheAlertThreshold() {
        val h = hit("90:3A:E6:00:00:01", client = true)
        assertTrue(h.confidence < 50)
        assertTrue(h.label.startsWith("Parrot device looking for WiFi"))
    }

    /** Parrot sells car kits and DJI cameras, microphones and batteries: the address alone is listed, a drone's name alerts. */
    @Test fun makersOfOtherGadgetsNeedADronesName() {
        for (mac in listOf("90:3A:E6:00:00:01", "60:60:1F:00:00:01")) assertEquals(mac, 45, hit(mac, client = false).confidence)
        for (name in listOf("ANAFI-J000001", "Bebop2-000001", "ardrone2_000001", "SkyController3-000001")) assertEquals(name, 60, hit("90:3A:E6:00:00:01", false, name).confidence)
        for (name in listOf("DJI-MAVIC3-0001", "TELLO-000001", "DJI-AIR3S-0001", "DJI-MINI4PRO-0001", "Spark-RC-0001", "DJI Neo")) assertEquals(name, 60, hit("60:60:1F:00:00:01", false, name).confidence)
        for (name in listOf("PWR-0001", "DJI Power 1000", "RoboMaster-0001")) assertEquals(name, 45, hit("60:60:1F:00:00:01", false, name).confidence)
    }
}
