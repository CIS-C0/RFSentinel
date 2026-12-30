package com.rfsentinel.app.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LinkGuideTest {
    @Test fun aBoardSendingOverWifiNeedsThisPhonesRelay() {
        assertEquals(true, com.rfsentinel.app.ui.BoardNetOffer.missing(on = true, relayOn = false, grouped = true))
        assertEquals(false, com.rfsentinel.app.ui.BoardNetOffer.missing(on = true, relayOn = true, grouped = true))
        assertEquals(false, com.rfsentinel.app.ui.BoardNetOffer.missing(on = false, relayOn = false, grouped = true))
    }

    @Test fun phonesCountsOnlyTheOthers() {
        assertEquals("Phones: no other phone in the group yet", LinkGuide.phones(0, 0))
        assertEquals("Phones: 2 linked with this one, 1 close by now", LinkGuide.phones(2, 1))
        assertEquals("Phones: 1 linked with this one", LinkGuide.phones(1, 0))
    }

    @Test fun meshSaysTheNextMissingStep() {
        fun m(on: Boolean = true, node: Boolean = true, scan: Boolean = true, region: Boolean = false, s: String = "") =
            LinkGuide.mesh(on, node, scan, region, s).removePrefix("Mesh, long range: ")
        assertEquals("off. Each phone needs its own LoRa board, set up below", m(on = false, node = false))
        assertEquals("choose this phone's LoRa board below", m(node = false, scan = false))
        assertEquals("starts when you scan", m(scan = false, region = true))
        assertEquals("the board needs its LoRa region, tap its status below", m(region = true, s = "Meshtastic node: x"))
        assertEquals("starting…", m())
        assertEquals("reading its settings…", m(s = "Meshtastic node: reading its settings…"))
        assertEquals("channel 1, encrypted", m(s = "Meshtastic node · channel 1, encrypted"))
    }

    @Test fun bluetoothDropsTheRepeatedName() =
        assertEquals("Bluetooth, close range: waiting for Sentinels", LinkGuide.bluetooth(true, true, "Sentinel Link · waiting for Sentinels"))

    @Test fun relayShowsOnlyWhenOn() {
        assertNull(LinkGuide.relay(false, true, "x"))
        assertEquals("Internet relay: starts when you scan", LinkGuide.relay(true, false, "x"))
    }
}
