package com.rfsentinel.app.util

import com.rfsentinel.app.alpr.KnownCamera
import com.rfsentinel.app.alpr.KnownCameras
import org.junit.Assert.assertEquals
import org.junit.Test

class TripUnitsTest {
    @Test
    fun tripLengthFollowsTheUnits() {
        assertEquals("0.00 km", Units.trip(0.0, feet = false))
        assertEquals("12.35 km", Units.trip(12_345.0, feet = false))
        assertEquals("0.00 mi", Units.trip(0.0, feet = true))
        assertEquals("1.00 mi", Units.trip(1609.344, feet = true))
    }

    @Test
    fun aircraftAltitudeFollowsTheUnits() {
        assertEquals("1,200 ft", Units.altitude(1200, feet = true))
        assertEquals("365 m", Units.altitude(1200, feet = false))
    }

    /** Limits are kept in km/h: every mph sign has to come back as what it says, on the label and in the voice. */
    @Test
    fun postedLimitsComeBackAsSigned() {
        for (mph in 5..85 step 5) assertEquals("$mph mph", Units.limit(KnownCameras.parseMaxspeed("$mph mph")!!, feet = true))
        assertEquals("50 km/h", Units.limit(50, feet = false))
        val cam = KnownCamera("node/1", 10.0, 20.0, null, null, null, maxspeed = KnownCameras.parseMaxspeed("30 mph"), kind = KnownCamera.Kind.SPEED)
        val was = Units.imperial
        try {
            Units.imperial = true
            assertEquals("Speed camera (30 mph)", cam.label)
            assertEquals("Speed camera ahead, 30", cam.spoken)
        } finally { Units.imperial = was }
    }
}
