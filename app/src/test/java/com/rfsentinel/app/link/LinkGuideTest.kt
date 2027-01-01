package com.rfsentinel.app.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test fun aWorkingRelayDoesNotCountSeconds() {
        assertEquals(LinkGuide.sent(3_000), LinkGuide.sent(50_000))
        assertEquals(" · last sent 2 min ago", LinkGuide.sent(130_000))
    }

    @Test fun aBoardOnItsOwnSaysWhetherItGetsHere() {
        fun t(alone: Boolean = true, ready: Boolean = true, ago: Long? = null, every: Int = 300) =
            com.rfsentinel.app.ui.BoardNetOffer.apartText(alone, ready, ago, every).removePrefix("RFS-32 board: ")
        assertEquals("it sends nothing by itself, Keep watching without the phone is off", t(alone = false))
        assertEquals("waiting for this phone's internet relay to connect", t(ready = false))
        assertEquals("waiting for its first send over WiFi, it can take 5 min or more", t())
        assertEquals("waiting for its first send over WiFi, it can take 1 min or more", t(every = 10))
        assertEquals("on its own, heard over the internet 3 min ago", t(ago = 200_000))
        val old = com.rfsentinel.app.ui.BoardNetOffer.apartText(true, true, 168 * 60_000L, 60, name = "Phone board 2")
        assertTrue(old, old.startsWith("Phone board 2: waiting, nothing from it over the internet for 2 h 48 min."))
        assertEquals("silent for hours isn't green", com.rfsentinel.app.ui.StatusPanel.State.WAIT, com.rfsentinel.app.ui.StatusPanel.stateOf(old))
        fun p(ago: Long?, phoneAgo: Long, every: Int = 60) = com.rfsentinel.app.ui.BoardNetOffer.apartText(true, true, ago, every, "x", phone = "Phone 2" to phoneAgo)
        assertTrue(p(12 * 60_000L, 20_000), "last sent by itself 12 min ago. Phone 2 is sending" in p(12 * 60_000L, 20_000))
        assertTrue("why its last try failed matters less than who sends", "waiting for its first send by itself. Phone 2" in p(null, 20_000))
        assertEquals(com.rfsentinel.app.ui.StatusPanel.State.LIVE, com.rfsentinel.app.ui.StatusPanel.stateOf(p(12 * 60_000L, 20_000)))
        assertEquals(com.rfsentinel.app.ui.StatusPanel.State.WAIT, com.rfsentinel.app.ui.StatusPanel.stateOf(p(50 * 60_000L, 20_000)))
        assertTrue("the phone stopped too", "Phone 2" !in p(12 * 60_000L, 10 * 60_000L))
        assertTrue("the board sends by itself", "Phone 2" !in p(60_000, 20_000))
        assertTrue("its next one isn't due yet", "Phone 2" !in p(50 * 60_000L, 20_000, 3600))
        assertTrue("a slow one isn't late", "ago" in t(ago = 60 * 60_000L, every = 3600))
    }

    @Test fun relayShowsOnlyWhenOn() {
        assertNull(LinkGuide.relay(false, true, "x"))
        assertEquals("Internet relay: starts when you scan", LinkGuide.relay(true, false, "x"))
    }
}
