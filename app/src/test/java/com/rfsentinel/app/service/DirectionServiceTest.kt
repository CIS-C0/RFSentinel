package com.rfsentinel.app.service

import android.app.Application
import android.location.Location
import android.os.SystemClock
import com.rfsentinel.app.detect.Direction
import com.rfsentinel.app.usb.MonitorFrames
import com.rfsentinel.app.usb.MonitorSighting
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** From a raw beacon to a direction, through the scan service itself: the hit is recognised, followed, and moves on with the GPS fixes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DirectionServiceTest {
    private lateinit var service: ScanForegroundService
    private val frames = MonitorFrames()

    @Before fun setUp() {
        Direction.reset(); Direction.enabled = true
        service = Robolectric.buildService(ScanForegroundService::class.java).create().get()
    }
    @After fun tearDown() { runCatching { service.onDestroy() }; Direction.reset() }

    private fun call(name: String, vararg args: Any?) {
        val m = ScanForegroundService::class.java.declaredMethods.first { it.name == name && it.parameterCount == args.size }
        m.isAccessible = true; m.invoke(service, *args)
    }

    private fun fix(metresNorth: Double) = call("onFix", Location("gps").apply {
        latitude = 10.0 + metresNorth / 110_540.0; longitude = 20.0; speed = 27f; bearing = 0f; accuracy = 4f
        time = System.currentTimeMillis(); elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
    })

    /** A beacon on channel 157 from [bssid] naming [ssid], as the driver hands it over; then the list it reports every half second. */
    private fun beacon(bssid: String, ssid: String, rssi: Int, times: Int = 1): List<MonitorSighting> {
        val m = bssid.split(':').map { it.toInt(16).toByte() }.toByteArray()
        val h = ByteArray(36); h[0] = 0x80.toByte(); for (i in 4..9) h[i] = 0xFF.toByte(); m.copyInto(h, 10); m.copyInto(h, 16)
        h[24] = 64 // up for a moment
        val b = h + byteArrayOf(0, ssid.length.toByte()) + ssid.toByteArray() + byteArrayOf(3, 1, 157.toByte())
        repeat(times) { frames.frame(b, 0, b.size, 157, rssi, System.currentTimeMillis(), rssi, rssi - 6) }
        return frames.drain(System.currentTimeMillis(), 3_000L)
    }

    @Test fun aRouterHitIsFollowedFromItsFirstBeacon() {
        call("startDirection")
        val router = "00:14:3E:12:34:56" // an in-car network by its name
        val home = "3C:37:86:12:34:56"   // a home router
        fix(0.0); Thread.sleep(300); fix(8.0)
        beacon(home, "home", -60); beacon(router, "Axon12-5g", -80).forEach { call("processUsbWifi", it, false) }
        assertTrue(Direction.follows(router, Direction.Heard.USB))
        assertFalse(Direction.follows(home, Direction.Heard.USB))
        // Its beacons now go straight from the driver; the service's clock moves it on every second.
        val until = System.currentTimeMillis() + 6_000; var y = 8.0
        while (System.currentTimeMillis() < until && Direction.read(router) == null) { Thread.sleep(200); y += 5.4; fix(y); beacon(router, "Axon12-5g", -79, times = 2) }
        assertNotNull(Direction.read(router))
        assertEquals(Direction.Where.AHEAD, Direction.read(router)?.where)
    }

    @Test fun axonBluetoothIsFollowedOnlyWhileDriving() {
        fun advert(rssi: Int) = com.rfsentinel.app.detect.Advert("02:11:22:33:44:55", com.rfsentinel.app.detect.Advert.Source.BLE, rssi,
            serviceUuids = listOf(com.rfsentinel.app.detect.Advert.uuid16(0xFC81)), timestamp = System.currentTimeMillis())
        // Parked: heard and listed, but no direction is worked out for it.
        call("onFix", Location("gps").apply { latitude = 10.0; longitude = 20.0; speed = 0f; accuracy = 4f; elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() })
        call("processPhone", advert(-70))
        assertFalse(Direction.follows("02:11:22:33:44:55", Direction.Heard.BLUETOOTH))
        Thread.sleep(1_100); fix(30.0)
        call("processPhone", advert(-85))
        assertTrue(Direction.follows("02:11:22:33:44:55", Direction.Heard.BLUETOOTH))
    }

    /** What is followed and locked on: a police car's network, not a bus's, a hotspot, one of yours, or a site that never moves. */
    @Test fun onlyPoliceTypeRoutersAreFollowedAndLockedOn() {
        call("startDirection"); fix(0.0); Thread.sleep(20); fix(8.0)
        fun heard(mac: String, ssid: String) {
            com.rfsentinel.app.usb.LockOn.reset()
            beacon(mac, ssid, -70).filter { it.mac.equals(mac, true) }.forEach { call("processUsbWifi", it, false) }
        }
        fun locked() = com.rfsentinel.app.usb.LockOn.target?.mac
        val router = "00:30:44:12:34:"
        heard(router + "01", "Transit-Bus-12")
        assertFalse(Direction.follows(router + "01", Direction.Heard.USB)); assertEquals(null, locked())
        heard(router + "02", "MiFi8800L-12")
        assertFalse(Direction.follows(router + "02", Direction.Heard.USB)); assertEquals(null, locked())
        heard(router + "03", "Police-Unit-12")
        assertTrue(Direction.follows(router + "03", Direction.Heard.USB)); assertEquals((router + "03").lowercase(), locked())
        com.rfsentinel.app.data.WhitelistCache::class.java.getDeclaredField("macs").apply { isAccessible = true }
            .set(com.rfsentinel.app.data.WhitelistCache, setOf(router + "04"))
        heard(router + "04", "Police-Unit-13")
        assertEquals(null, locked())
        com.rfsentinel.app.data.WhitelistCache::class.java.getDeclaredField("macs").apply { isAccessible = true }
            .set(com.rfsentinel.app.data.WhitelistCache, emptySet<String>())
        // A board's hits are followed too, with their own track; there is no channel of ours to hold for them.
        com.rfsentinel.app.usb.LockOn.reset()
        beacon(router + "05", "Police-Unit-14", -70).filter { it.mac.endsWith("05") }.forEach { call("processUsbWifi", it, true) }
        assertTrue(Direction.follows(router + "05", Direction.Heard.BOARD)); assertEquals(null, locked())
    }

    /** With every location feature off, the position is only asked for while a hit is being followed. */
    @Test fun gpsOnlyWhileThereIsSomethingToFollow() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.ACCESS_FINE_LOCATION)
        com.rfsentinel.app.util.Prefs.setGpsTaggingEnabled(app, false); com.rfsentinel.app.util.Prefs.setFollowerAlerts(app, false)
        val on = ScanForegroundService::class.java.getDeclaredField("locationListening").apply { isAccessible = true }
        val want = ScanForegroundService::class.java.getDeclaredField("directionGps").apply { isAccessible = true }
        service.updateLocationUpdates()
        assertFalse("nothing followed: no GPS", on.getBoolean(service))
        want.setBoolean(service, true); service.updateLocationUpdates()
        assertTrue(on.getBoolean(service))
        want.setBoolean(service, false); service.updateLocationUpdates()
        assertFalse("off again after", on.getBoolean(service))
    }
}
