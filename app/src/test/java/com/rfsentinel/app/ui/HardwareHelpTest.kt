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

    @Test fun theButtonReplacesTapHere() =
        assertEquals("Meshtastic node: not paired", HardwareHelp.words("Meshtastic node: not paired - tap here to pair"))
}
