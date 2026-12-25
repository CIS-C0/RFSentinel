package com.rfsentinel.app.nav

import android.location.Location
import com.rfsentinel.app.alpr.KnownCamera
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The road's limit for a speed camera that has none: only for your road, only from what is already known. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class RoadLimitTest {

    @After fun reset() { SpeedLimits.fetcher = null; SpeedLimits.Live.reset() }

    private fun cam(lat: Double, lon: Double, limit: Int? = null, kind: KnownCamera.Kind = KnownCamera.Kind.SPEED) =
        KnownCamera("c", lat, lon, null, null, null, kind, limit)

    private fun me(lat: Double, bearing: Float) = Location("t").apply {
        latitude = lat; longitude = 20.0; speed = 15f; this.bearing = bearing
    }

    private fun driveNorth() {
        SpeedLimits.fetcher = { IntArray(it.size) { 80 } }
        for (i in 0 until 3) SpeedLimits.Live.onFix(10.0 + i * 0.0003, 20.0, 15f)
        val end = System.currentTimeMillis() + 3_000
        while (SpeedLimits.Live.now(10.0006, 20.0) == null) {
            assertTrue("an answer", System.currentTimeMillis() < end); Thread.sleep(10)
        }
    }

    @Test
    fun onlyACameraJustAheadOnYourRoadTakesItsLimit() {
        driveNorth()
        val here = me(10.0006, 0f)
        assertEquals(80, RoadLimit.fill(cam(10.003, 20.0), here).maxspeed)
        assertNull("beside another road", RoadLimit.fill(cam(10.003, 20.001), here).maxspeed)
        assertNull("behind", RoadLimit.fill(cam(9.998, 20.0), here).maxspeed)
        assertNull("too far to be sure", RoadLimit.fill(cam(10.02, 20.0), here).maxspeed)
        assertNull("not a speed camera", RoadLimit.fill(cam(10.003, 20.0, kind = KnownCamera.Kind.ALPR), here).maxspeed)
        assertEquals("its own limit wins", 50, RoadLimit.fill(cam(10.003, 20.0, 50), here).maxspeed)
        assertNull("turned since the answer", RoadLimit.fill(cam(10.0006, 20.003), me(10.0006, 90f)).maxspeed)
    }

    @Test
    fun nothingKnownSaysNothing() {
        assertNull(RoadLimit.fill(cam(10.003, 20.0), me(10.0006, 0f)).maxspeed)
        assertEquals("Police ahead", RoadLimit.said("Police ahead", null))
    }

    @Test
    fun alongARouteOnlyBesideItAndAhead() {
        val lats = DoubleArray(300) { 10.0 + it * 0.00009 }
        val along = DoubleArray(300) { it * 10.0 }
        val r = Route(lats, DoubleArray(300) { 20.0 }, along, along.last(), 100.0, emptyList(), "", lats.last() to 20.0)
        assertTrue(RoadLimit.alongAhead(r, 100.0, 10.009, 20.0) != null)
        assertNull("off the road", RoadLimit.alongAhead(r, 100.0, 10.009, 20.001))
        assertNull("passed", RoadLimit.alongAhead(r, 2_000.0, 10.009, 20.0))
        assertFalse(RoadLimit.straightAhead(10.0, 20.0, 180.0, 10.003, 20.0))
    }

    @Test
    fun theWazeLabelAndVoiceCarryTheLimit() {
        assertEquals("Police reported on Waze (mobile speed camera, 50 km/h)",
            RoadLimit.labelled("Police reported on Waze (mobile speed camera)", 50))
        assertEquals("Police ahead, speed limit 50", RoadLimit.said("Police ahead", 50))
    }
}
