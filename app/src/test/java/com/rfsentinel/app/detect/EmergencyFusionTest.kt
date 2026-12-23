package com.rfsentinel.app.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmergencyFusionTest {
    private fun hit(c: Category, label: String, conf: Int = 60) = Hit(c, label, conf, "", "")

    @Test fun twoKindsOfRadioWithinTwoMinutesMakeOneRow() {
        val f = EmergencyFusion()
        assertNull(f.add(hit(Category.V2X, "Traffic light preempted", 90), 0))
        assertNull(f.add(hit(Category.V2X, "Emergency vehicle alert", 97), 1_000)) // same family
        val fused = f.add(hit(Category.RADIO, "P25 radio position 400 m away", 85), 60_000)
        assertNotNull(fused)
        assertEquals("Emergency vehicle nearby - 2 signs", fused!!.label)
        assertEquals(Category.V2X, fused.category)
        assertTrue(fused.evidence, fused.evidence.contains("two-way radio - P25 radio position"))
        // Not again for five minutes, and not fed by itself.
        assertNull(f.add(hit(Category.BODY_CAM, "Axon body camera"), 90_000))
        assertNull(EmergencyFusion.family(fused))
    }

    @Test fun oneDeviceIsOneSign() {
        val f = EmergencyFusion()
        assertNull(f.add(hit(Category.PUBLIC_SAFETY, "Police radio maker"), 0, "a"))
        assertNull(f.add(hit(Category.BODY_CAM, "Axon body camera"), 1_000, "a"))
        assertNotNull(f.add(hit(Category.PUBLIC_SAFETY, "Police radio maker"), 2_000, "b"))
    }

    /** A printer's own alerts are off at first: a fused alert of that kind would make no sound. */
    @Test fun aPrinterDoesNotSilenceTheFusedAlert() {
        val f = EmergencyFusion()
        f.add(hit(Category.MOBILE_PRINTER, "Zebra printer", 65), 0, "a")
        assertEquals(Category.PUBLIC_SAFETY, f.add(hit(Category.PUBLIC_SAFETY, "Vehicle router", 40), 1_000, "b")!!.category)
    }

    @Test fun oldSignsAndNonSignsDontCount() {
        val f = EmergencyFusion()
        f.add(hit(Category.V2X, "Traffic light preempted", 90), 0)
        assertNull(f.add(hit(Category.BODY_CAM, "Axon body camera"), EmergencyFusion.WINDOW_MS + 1))
        assertNull(EmergencyFusion.family(hit(Category.RADIO, "Talkgroup active: dispatch", 90)))
        assertNull(EmergencyFusion.family(hit(Category.V2X, "Bus asking a light for green", 35)))
        assertNull(EmergencyFusion.family(hit(Category.TRACKER, "AirTag", 90)))
    }
}
