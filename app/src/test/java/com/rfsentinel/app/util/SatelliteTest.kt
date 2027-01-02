package com.rfsentinel.app.util

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SatelliteTest {
    @After fun reset() { Satellite.setForTest(false); Online.setForTest(emptySet()) }

    @Test fun onlyAndroidVersionsThatKnowTheFlagsCanSaySatellite() {
        assertFalse("Android 14 has no such flag", Satellite.narrow(34, satellite = true, notConstrained = false))
        assertFalse("Android 15 doesn't know 'constrained'", Satellite.narrow(35, satellite = false, notConstrained = false))
        assertTrue(Satellite.narrow(35, satellite = true, notConstrained = false))
        assertTrue(Satellite.narrow(36, satellite = false, notConstrained = false))
        assertFalse("a VPN without the flag is not a satellite", Satellite.narrow(36, satellite = false, notConstrained = false, vpnOrWifi = true))
        assertTrue("a VPN over one is", Satellite.narrow(36, satellite = true, notConstrained = false, vpnOrWifi = true))
        assertFalse("WiFi and normal mobile data", Satellite.narrow(36, satellite = false, notConstrained = true))
    }

    @Test fun onSatelliteAllowedServicesWaitButStayAllowed() {
        val s = Online.Service.CAMERAS
        Online.setForTest(setOf(s))
        assertTrue(Online.ready(s)); Online.require(s)
        Satellite.setForTest(true)
        assertTrue("the setting itself doesn't change", Online.allowed(s))
        assertFalse(Online.ready(s))
        assertEquals(Satellite.Waiting::class.java, assertThrows(java.io.IOException::class.java) { Online.require(s) }.javaClass)
    }
}
