package com.rfsentinel.app.alpr

import com.rfsentinel.app.alpr.AverageSpeed.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AverageSpeedTest {
    // Synthetic road going north along a meridian; 0.001 deg of latitude ~ 111 m.
    private val lon = -20.5
    private fun cam(id: String, lat: Double, s: KnownCamera.Section, limit: Int? = 100) =
        KnownCamera(id, lat, lon, null, null, null, KnownCamera.Kind.SPEED, limit, section = s)

    private val start = cam("s", 10.0, KnownCamera.Section.START)
    private val end = cam("e", 10.03, KnownCamera.Section.END) // ~3.3 km later
    private val otherEnd = cam("oe", 10.0002, KnownCamera.Section.END) // opposite carriageway, next to the start
    private val otherStart = cam("os", 10.0302, KnownCamera.Section.START)
    private val cams = listOf(start, end, otherEnd, otherStart)

    /** Drives from lat 9.999 to [toLat] at [kmh], one fix a second; returns every event. */
    private fun drive(a: AverageSpeed, kmh: Double, toLat: Double, from: Double = 9.999, t0: Long = 0): Pair<List<Event>, Long> {
        val events = ArrayList<Event>()
        val step = kmh / 3.6 / 111_000.0
        var lat = from
        var t = t0
        while (lat <= toLat) {
            val near = KnownCameras.near(cams, lat, lon, 100.0)
            events += a.update(lat, lon, t, near)
            lat += step
            t += 1000
        }
        return events to t
    }

    @Test
    fun withinTheLimitTheSectionEndsQuietlyWithItsAverage() {
        val a = AverageSpeed()
        val (events, _) = drive(a, 90.0, 10.031)
        assertEquals(Event.Started(100), events.first())
        assertTrue(events.none { it is Event.Over })
        val ended = events.filterIsInstance<Event.Ended>().single()
        assertTrue("average ${ended.averageKmh}", ended.averageKmh in 88..92)
        assertFalse(a.active) // the other carriageway's start, next to the end, opened nothing
        assertEquals(1, events.count { it is Event.Started })
    }

    @Test
    fun overTheLimitWarnsOncePerMinute() {
        val a = AverageSpeed()
        val (events, _) = drive(a, 120.0, 10.031) // ~100 s in the section
        val over = events.filterIsInstance<Event.Over>()
        assertEquals(2, over.size) // after 20 s, then a minute later
        assertTrue(over.all { it.averageKmh in 117..123 && it.limit == 100 })
        assertTrue(events.last() is Event.Ended)
    }

    @Test
    fun aMiddleCameraEndsOneSectionAndStartsTheNext() {
        val a = AverageSpeed()
        val mid = cam("m", 10.03, KnownCamera.Section.MIDDLE, 80)
        val events = ArrayList<Event>()
        var t = 0L
        var lat = 9.999
        while (lat <= 10.032) {
            events += a.update(lat, lon, t, KnownCameras.near(listOf(start, mid), lat, lon, 100.0))
            lat += 25 / 111_000.0; t += 1000
        }
        assertTrue(events.any { it is Event.Ended })
        assertEquals(Event.Started(80), events.last { it is Event.Started })
        assertTrue(a.active)
    }

    @Test
    fun losingGpsOrNeverMeetingAnEndDropsTheSection() {
        val a = AverageSpeed()
        assertEquals(listOf<Event>(Event.Started(100)), a.update(10.0, lon, 0, listOf(start to 0.0)))
        assertEquals(listOf<Event>(Event.Lost), a.update(10.01, lon, 5 * 60_000L, emptyList()))
        assertFalse(a.active)
    }

    @Test
    fun standingStillAddsNoDistance() {
        val a = AverageSpeed()
        a.update(10.0, lon, 0, listOf(start to 0.0))
        // GPS wandering ~5 m around one spot for 10 minutes.
        for (i in 1..600) a.update(10.0 + (if (i % 2 == 0) 0.00004 else -0.00004), lon, i * 1000L, emptyList())
        assertEquals(null, a.averageKmh(600_000)) // under 300 m driven: no average yet
    }
}
