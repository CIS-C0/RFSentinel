package com.rfsentinel.app.esp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RadarDetectorTest {
    private val ahead = setOf(V1Protocol.Arrow.FRONT)

    @Test
    fun detectorsAreToldApartByName() {
        assertEquals(RadarDetector.Kind.V1, RadarDetector.kind("V1connection LE"))
        assertEquals(RadarDetector.Kind.V1, RadarDetector.kind(null, v1Service = true))
        assertEquals(RadarDetector.Kind.UNIDEN, RadarDetector.kind("R8@1A"))
        assertEquals(RadarDetector.Kind.RADENSO, RadarDetector.kind("DS1@0F"))
        assertEquals(RadarDetector.Kind.COBRA, RadarDetector.kind("iRadar 200"))
        assertNull(RadarDetector.kind("R8"))
        assertNull(RadarDetector.kind(null))
        assertEquals("Uniden R8", RadarDetector.label(RadarDetector.Kind.UNIDEN, "R8@1A"))
        assertEquals("Valentine One", RadarDetector.label(RadarDetector.Kind.V1, "V1connection LE"))
    }

    @Test
    fun theHeadlineIsTheMostUrgentSignal() {
        val ka = RadarAlert("Ka", 34.7, ahead, 3); val k = RadarAlert("K", 24.15, emptySet(), 8)
        assertEquals("Radar detector: K 24.150 GHz", RadarAlert.headline(listOf(ka, k))!!.second)
        assertEquals("a muted one gives way", "Radar detector: Ka 34.700 GHz, ahead", RadarAlert.headline(listOf(k.copy(muted = true), ka))!!.second)
        assertEquals(95 to "Radar detector: Laser", RadarAlert.headline(listOf(k, RadarAlert("Laser", null, emptySet(), 1))))
        assertNull("kept quiet by the detector", RadarAlert.headline(listOf(k.copy(quiet = true))))
    }

    @Test
    fun aSignalKeepsItsRowWhileItDrifts() {
        val s = RadarSignals()
        s.feed(listOf(RadarAlert("Ka", null, ahead, 2)), 0)          // a V1's display, before its table
        s.feed(listOf(RadarAlert("Ka", 34.700, ahead, 3)), 1_000)
        s.feed(listOf(RadarAlert("Ka", 34.706, ahead, 5), RadarAlert("Ka", 35.500, ahead, 1), RadarAlert("K", 24.150, ahead, 1, quiet = true)), 2_000)
        val rows = s.recent(2_000)
        assertEquals(listOf(34.706, 35.500), rows.map { it.alert.ghz })
        assertEquals(0L, rows[0].since)
        assertEquals(2, rows.map { it.key }.toSet().size)
        s.feed(emptyList(), 8_000)
        assertFalse(s.recent(8_000)[0].live(8_000))
        assertTrue(s.recent(2_000 + RadarSignals.KEEP_MS + 1).isEmpty())
    }

    @Test
    fun theMostUrgentSignalIsFirstAndGoneOnesLast() {
        val s = RadarSignals()
        s.feed(listOf(RadarAlert("X", 10.525, ahead, 8)), 0)
        val k = RadarAlert("K", 24.150, ahead, 3); val ka = RadarAlert("Ka", 34.700, ahead, 4)
        s.feed(listOf(k, ka), 10_000)
        assertEquals("the same level: they keep their places", listOf("K", "Ka", "X"), s.recent(10_000).map { it.alert.band })
        s.feed(listOf(k, ka.copy(strength = 7)), 11_000)
        assertEquals(listOf("Ka", "K", "X"), s.recent(11_000).map { it.alert.band })
        s.feed(listOf(k, ka.copy(strength = 7), RadarAlert("Laser", null, ahead, 1)), 12_000)
        assertEquals("Laser", s.recent(12_000)[0].alert.band)
    }
}
