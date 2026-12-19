package com.rfsentinel.app.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleGraphTest {
    private val min = 60_000L
    /** ~1 km further east each step (at 45° N). */
    private fun lon(step: Int) = -73.0 + step * 0.0127

    /** Parked 10 min with your own watch, then a drive where two devices of one car join you after 5 km. */
    private fun drive(g: VehicleGraph, followers: List<String>, steps: Int = 30) {
        var t = 0L
        repeat(10) { g.moved(t, 45.0, lon(0)); g.heard("watch", null, t, 45.0, lon(0)); t += min }
        for (s in 1..steps) {
            g.moved(t, 45.0, lon(s))
            g.heard("watch", null, t, 45.0, lon(s))
            g.heard("passer$s", null, t, 45.0, lon(s)) // heard once, at one place
            if (s >= 5) followers.forEach { g.heard(it, null, t, 45.0, lon(s)) }
            t += 2 * min
        }
    }

    @Test fun twoDevicesTravellingTogetherAreOneVehicle() {
        val g = VehicleGraph()
        drive(g, listOf("phone", "tpms:abc"))
        val v = g.vehicles(70 * min, 3, 10 * min, 1_000.0)
        assertEquals(1, v.size)
        assertEquals(listOf("phone", "tpms:abc"), v[0].members)
        assertTrue(v[0].places >= 3)
    }

    @Test fun whatWasWithYouBeforeLeavingIsYours() {
        val g = VehicleGraph()
        drive(g, listOf("phone"))
        // "watch" travels the whole way with "phone", but was with you while parked: no vehicle.
        assertEquals(0, g.vehicles(70 * min, 3, 10 * min, 1_000.0).size)
    }

    @Test fun aBusIsNotACar() {
        val g = VehicleGraph()
        drive(g, (1..12).map { "rider$it" })
        assertEquals(0, g.vehicles(70 * min, 3, 10 * min, 1_000.0).size)
    }

    @Test fun yoursAreLeftOut() {
        val g = VehicleGraph()
        drive(g, listOf("phone", "tpms:mine"))
        assertEquals(0, g.vehicles(70 * min, 3, 10 * min, 1_000.0) { it == "tpms:mine" }.size)
    }

    @Test fun rotatedAddressKeepsItsPlaces() {
        val g = VehicleGraph()
        var t = 0L
        repeat(10) { g.moved(t, 45.0, lon(0)); t += min }
        for (s in 1..10) {
            g.moved(t, 45.0, lon(s))
            g.heard("tpms:x", null, t, 45.0, lon(s))
            // The phone rotates its address halfway.
            if (s <= 5) g.heard("old", null, t, 45.0, lon(s)) else g.heard("new", if (s == 6) "old" else null, t, 45.0, lon(s))
            t += 2 * min
        }
        val v = g.vehicles(t, 3, 10 * min, 1_000.0)
        assertEquals(listOf("new", "tpms:x"), v.single().members)
    }
}
