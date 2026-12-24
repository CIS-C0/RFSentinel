package com.rfsentinel.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The list holds still: under a finger, while it scrolls, and for a device on the edge of a distance band. */
class ListCalmTest {
    @Test fun rowsWaitForTheFingerAndTheScroll() {
        val shown = ArrayList<Int>()
        val hold = RowHold<Int> { shown += it }
        hold.submit(1)
        hold.touched = true
        hold.submit(2); hold.submit(3)
        assertEquals(listOf(1), shown)
        hold.scrolling = true; hold.touched = false // a fling goes on
        assertEquals(listOf(1), shown)
        hold.scrolling = false
        assertEquals("only the latest", listOf(1, 3), shown)
        hold.touched = true; hold.touched = false
        assertEquals("a tap alone redraws nothing", listOf(1, 3), shown)
    }

    @Test fun aDeviceOnTheEdgeKeepsItsBand() {
        var band: String? = null
        val seen = listOf(-59, -61, -60, -63, -58, -64).map { DeviceOrder.steadyBand(band, it).also { b -> band = b } }
        assertEquals(setOf("Near"), seen.toSet())
        assertEquals("Nearby", DeviceOrder.steadyBand("Near", -65))
        assertEquals("Nearby", DeviceOrder.steadyBand("Nearby", -57))
        assertEquals("Near", DeviceOrder.steadyBand("Nearby", -56))
        assertEquals("Far", DeviceOrder.steadyBand("Near", -95))
    }

    @Test fun theNameIsNeverCut() {
        assertTrue(BarFit.of(300f, 150f, 120f).beside)
        assertFalse(BarFit.of(200f, 150f, 120f).beside)
        assertEquals(1f, BarFit.of(200f, 150f, 120f).nameScale, 0f)
        assertEquals(0.8f, BarFit.of(120f, 150f, 120f).nameScale, 0.001f)
    }
}
