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
        val fused = f.add(hit(Category.PUBLIC_SAFETY, "Fleet car network", 55), 1_000, "b")!!
        assertEquals(Category.PUBLIC_SAFETY, fused.category)
        assertEquals("as sure as both signs: 1 - 0.35 * 0.45", 84, fused.confidence)
    }

    /** A store: its router, its stock printer, its guard's radio, a bus asking for green. */
    @Test fun gearAShopHasTooIsNoEmergencyVehicleHoweverManyKinds() {
        val f = EmergencyFusion()
        assertNull(f.add(hit(Category.MOBILE_PRINTER, "Zebra printer", 65), 0, "a"))
        assertNull(f.add(hit(Category.PUBLIC_SAFETY, "Cradlepoint vehicle router", 45), 1_000, "b"))
        assertNull(f.add(hit(Category.RADIO, "DMR radio 300 m away", 85), 2_000, "c"))
        assertNull(f.add(hit(Category.V2X, "Traffic light priority requested", 55), 3_000, "d"))
        assertNotNull("with an Axon camera it is", f.add(hit(Category.BODY_CAM, "Axon body camera", 60), 4_000, "e"))
    }

    @Test fun matchesWorkedOutFromTheNeighboursDontCountTwice() {
        val f = EmergencyFusion()
        f.add(hit(Category.BODY_CAM, "Axon body camera", 75), 0, "a")
        for (s in listOf(PatrolCluster.SOURCE, com.rfsentinel.app.sdr.P25Link.SOURCE, com.rfsentinel.app.sdr.P25Link.SENSOR_SOURCE))
            assertNull(f.add(Hit(Category.PUBLIC_SAFETY, "Moves with other police gear", 70, "", s), 1_000, "b"))
    }

    @Test fun signsFromDifferentPlacesAreNotOneVehicle() {
        val camera = hit(Category.BODY_CAM, "Axon body camera", 75)
        val router = hit(Category.PUBLIC_SAFETY, "Fleet car network", 55)
        // 90 s and about 2.2 km apart: two places on a highway.
        assertNull(EmergencyFusion().apply { add(camera, 0, "a", 10.0, 10.0) }.add(router, 90_000, "b", 10.02, 10.0))
        assertNotNull("the same stretch", EmergencyFusion().apply { add(camera, 0, "a", 10.0, 10.0) }.add(router, 90_000, "b", 10.005, 10.0))
        assertNotNull("the same moment", EmergencyFusion().apply { add(camera, 0, "a", 10.0, 10.0) }.add(router, 20_000, "b", 10.02, 10.0))
        assertNotNull("no position", EmergencyFusion().apply { add(camera, 0, "a", 10.0, 10.0) }.add(router, 90_000, "b"))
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
