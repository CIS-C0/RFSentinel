package com.rfsentinel.app.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A Parrot address that joins networks is more often a car system than a drone: listed, but no alert by default. */
class ParrotClientTest {
    private fun hit(mac: String, client: Boolean) = SignatureEngine.classify(
        Advert(mac, Advert.Source.WIFI, -65, null, wifi = Advert.WifiInfo(2452, "", null, emptyList(), client), addressType = AddressType.PUBLIC)
    ).single { it.category == Category.DRONE }

    @Test fun aClientStaysBelowTheAlertThreshold() {
        val h = hit("90:3A:E6:00:00:01", client = true)
        assertTrue(h.confidence < 50)
        assertTrue(h.label.startsWith("Parrot device looking for WiFi"))
    }

    @Test fun aNetworkOfItsOwnIsStillADrone() = assertEquals(60, hit("90:3A:E6:00:00:01", client = false).confidence)

    @Test fun otherMakersAreUnchanged() = assertEquals(60, hit("60:60:1F:00:00:01", client = true).confidence)
}
