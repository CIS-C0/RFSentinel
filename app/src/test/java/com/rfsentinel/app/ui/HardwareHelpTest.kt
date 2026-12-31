package com.rfsentinel.app.ui

import com.rfsentinel.app.link.PairWords
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HardwareHelpTest {
    @Test fun eachDeadEndHasItsButton() {
        assertEquals(HardwareHelp.REGION, HardwareHelp.of("Meshtastic node: no LoRa region set - tap to choose yours"))
        assertEquals(HardwareHelp.SILENT, HardwareHelp.of("Meshtastic node: ${PairWords.UNREACHED} - tap here to try again"))
        assertEquals(HardwareHelp.PAIR, HardwareHelp.of("Meshtastic node: not paired - tap here to pair"))
        assertEquals(HardwareHelp.PAIR, HardwareHelp.of("Meshtastic node: ${PairWords.FORGOT}"))
        assertEquals(HardwareHelp.ALLOW, HardwareHelp.of("OUI-SPY: allow \"Nearby devices\" to connect to the board"))
        assertEquals(HardwareHelp.SCANS, HardwareHelp.of("RTL-SDR · idle: no scan ticked in Settings › Hardware › RTL-SDR radio"))
    }

    @Test fun workingOrStillTryingHardwareAsksNothing() {
        for (s in listOf("RTL-SDR · live", "Meshtastic node: pairing - connecting, try 2 of 4", "Meshtastic node · channel 1, encrypted",
            "OUI-SPY: out of reach - reconnecting…")) assertNull(s, HardwareHelp.of(s))
    }

    @Test fun bluetoothOffIsNoProblemWhileTheRelayLinks() {
        val link = "Sentinel Link: Bluetooth is off, turn it on to link"
        for (s in listOf(link, "Meshtastic node: Bluetooth is off", "Meshtastic node: Bluetooth is off - retrying")) {
            assertEquals(s, HardwareHelp.overRelay(s, false))
            assertEquals(HardwareHelp.BLUETOOTH, HardwareHelp.of(s))
            assertEquals(StatusPanel.State.ERROR, StatusPanel.stateOf(s))
            assertNull(HardwareHelp.of(HardwareHelp.overRelay(s, true)))
        }
        assertEquals(StatusPanel.State.LIVE, StatusPanel.stateOf(HardwareHelp.overRelay(link, true)))
        assertEquals(StatusPanel.State.WAIT, StatusPanel.stateOf(HardwareHelp.overRelay("Meshtastic node: Bluetooth is off", true)))
        assertEquals("Meshtastic node · channel 1, encrypted", HardwareHelp.overRelay("Meshtastic node · channel 1, encrypted", true))
    }

    @Test fun theButtonReplacesTapHere() =
        assertEquals("Meshtastic node: not paired", HardwareHelp.words("Meshtastic node: not paired - tap here to pair"))
}
