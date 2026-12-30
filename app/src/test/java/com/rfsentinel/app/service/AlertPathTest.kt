package com.rfsentinel.app.service

import android.Manifest
import android.app.Application
import android.location.LocationManager
import androidx.test.core.app.ApplicationProvider
import com.rfsentinel.app.data.AlertMutes
import com.rfsentinel.app.data.AppDatabase
import com.rfsentinel.app.data.KnownDeviceEntity
import com.rfsentinel.app.data.WhitelistEntity
import com.rfsentinel.app.detect.AddressType
import com.rfsentinel.app.detect.FixedRouter
import com.rfsentinel.app.link.AirNote
import com.rfsentinel.app.link.LinkStore
import com.rfsentinel.app.link.MeshCodec
import com.rfsentinel.app.link.PhoneLink.Path
import com.rfsentinel.app.oui.OuiWatchlist
import com.rfsentinel.app.service.AlertDrive.Companion.ble
import com.rfsentinel.app.service.AlertDrive.Companion.wifi
import com.rfsentinel.app.util.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** From an advert heard to the alert posted, through the real service: none missed, late, repeated or false. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AlertPathTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val t0 = System.currentTimeMillis()
    private val rpa = AddressType.RESOLVABLE_PRIVATE
    private var drive: AlertDrive? = null

    private fun drive() = AlertDrive().also { drive = it }

    @Before fun setUp() { AlertDrive.quiet(app); DeviceRegistry.startSession(t0); FixedRouter.load(emptyList()) }
    @After fun tearDown() { drive?.destroy(); DeviceRegistry.clear(); FixedRouter.load(emptyList()) }

    /** A body camera changing its address every [every] ms, heard twice a second from [from] to [to]. */
    private fun AlertDrive.rotating(from: Long, to: Long, every: Long) {
        var t = from
        while (t < to) {
            val n = ((t - from) / every).toInt()
            // Silent for 2 s around each change, like a real one.
            if ((t - from) % every >= 2_000 || n == 0) hear(ble("4A:00:00:00:00:%02X".format(n), t, service = 0xFC81, type = rpa))
            t += 500
        }
    }

    @Test fun onePassingDeviceAlertsOnceAndAtOnce() {
        val d = drive()
        for (i in 0 until 60) d.hear(ble("00:00:5E:00:00:01", t0 + i * 500L, maker = 0x034D))
        assertEquals(listOf(t0), d.alerts.map { it.at })
    }

    @Test fun aNewAddressOfTheSameDeviceDoesNotAlertAgain() {
        val d = drive()
        d.rotating(t0, t0 + 4 * 60_000, every = 60_000)
        assertEquals(1, d.alerts.size)
    }

    @Test fun aMuteHoldsThroughSeveralAddressChanges() {
        val d = drive()
        AlertMutes.mute(app, "4A:00:00:00:00:00", AlertMutes.FOREVER)
        try {
            d.rotating(t0, t0 + 20 * 60_000, every = 4 * 60_000)
            assertEquals(0, d.alerts.size)
        } finally { AlertMutes.unmute(app, "4A:00:00:00:00:00") }
    }

    @Test fun strongEvidenceInOnePacketOfAWeakMatchAlertsRightThen() {
        val d = drive()
        val mac = "00:00:5E:00:00:02"
        var t = t0
        // One packet in ten carries the tag, never the one the 2 s check falls on.
        for (i in 0 until 40) { d.hear(ble(mac, t, maker = 0x04EC, tag = if (i % 10 == 3) "BWCDEVICE" else null)); t += 200 }
        assertEquals(listOf(t0 + 600), d.alerts.map { it.at })
    }

    @Test fun theHistoryKeepsTheStrongMatchThatAlerted() {
        val d = drive()
        val mac = "00:00:5E:00:00:03"
        d.hear(ble(mac, t0, maker = 0x04EC))
        d.hear(ble(mac, t0 + 3_000, maker = 0x04EC, tag = "BWCDEVICE"))
        assertEquals(1, d.alerts.size)
        assertTrue("strong match logged", waitFor { rows(mac).any { it >= 80 } })
    }

    @Test fun rowsHeardJustBeforeTheStopAreSaved() {
        val d = drive()
        for (i in 0 until 200) d.hear(ble("00:00:5E:00:01:%02X".format(i), t0 + i, maker = 0x034D))
        d.destroy(); drive = null
        assertTrue("saved ${saved("00:00:5E:00:01:")} of 200", waitFor { saved("00:00:5E:00:01:") == 200 })
    }

    @Test fun aWatchlistChangeDoesNotRepeatAnAlert() {
        val d = drive()
        val mac = "00:00:5E:00:00:04"
        fun named(t: Long) = ble(mac, t, name = "BodyWorn Remote 7")
        d.hear(named(t0))
        d.hear(ble(mac, t0 + 100)) // the packet without its name comes last
        OuiWatchlist.load(app)
        d.hear(named(t0 + 3_000)); d.hear(named(t0 + 6_000))
        assertEquals(1, d.alerts.size)
    }

    @Test fun aDeviceMutedWhileItFollowsAlertsWhenTheMuteEnds() {
        val d = drive()
        val mac = "00:00:5E:00:00:05"
        AlertMutes.mute(app, mac, t0 + 15 * 60_000)
        for (s in 0 until 20 * 60 step 5) {
            d.at(10.0 + s * 10.0 / 111_000, 20.0) // 10 m/s
            d.hear(ble(mac, t0 + s * 1000L, maker = 0x034D))
        }
        val follow = d.alerts.filter { it.following }
        assertEquals(1, follow.size)
        assertTrue(follow.single().at - (t0 + 15 * 60_000) in 0..10_000)
    }

    @Test fun newAtTheWatchedPlaceIsNoFollower() {
        val d = drive()
        val mac = "00:00:5E:00:00:06"
        val new = com.rfsentinel.app.detect.Hit(com.rfsentinel.app.detect.Category.CUSTOM, "New device: phone", 70, "", "${PlaceWatch.SOURCE} on Pixel")
        for (s in 0 until 20 * 60 step 5) {
            d.at(10.0 + s * 10.0 / 111_000, 20.0)
            if (s % 60 == 0) d.evidence(mac, listOf(new), t0 + s * 1000L)
            d.hear(ble(mac, t0 + s * 1000L))
        }
        assertTrue(d.alerts.any { it.title.contains("New device") })
        assertEquals(emptyList<String>(), d.alerts.filter { it.following }.map { it.title })
    }

    @Test fun shopGearYouPassEveryDayIsNoEmergencyVehicle() {
        val d = drive()
        // The service's own lists load first: they would replace the ones below.
        val loaded = CountDownLatch(1)
        d.service.pipeline.post { loaded.countDown() }
        assertTrue(loaded.await(20, TimeUnit.SECONDS))
        FixedRouter.load(listOf("00:07:4D:00:00:01", "00:30:44:00:00:01"))
        d.hear(ble("00:07:4D:00:00:01", t0, name = "XXRBJ000000001", service = 0xFE79))
        d.hear(wifi("00:30:44:00:00:01", t0 + 5_000, "IBR900-0a1"))
        assertEquals(emptyList<String>(), d.alerts.map { it.title })
        FixedRouter.load(emptyList())
        d.hear(ble("00:07:4D:00:00:02", t0 + 60_000, name = "XXRBJ000000002", service = 0xFE79))
        d.hear(wifi("00:30:44:00:00:02", t0 + 65_000, "IBR900-0a2"))
        assertTrue("away from its shop it counts", d.alerts.any { it.title.startsWith("Emergency vehicle") })
    }

    @Test fun nothingIsJudgedBeforeTheListsAreLoaded() {
        val db = AppDatabase.getInstance(app)
        val day = 86_400_000L
        val shop = "00:30:44:00:00:0"
        runBlocking {
            db.whitelistDao().add(WhitelistEntity("00:00:5E:00:00:06", "mine"))
            db.knownDeviceDao().upsertAll((0..9).map {
                KnownDeviceEntity("$shop$it", t0 - 5 * day, t0 - day, 9, 9, "IBR900", "Cradlepoint Inc.", "Router") })
        }
        val scope = CoroutineScope(Dispatchers.IO)
        Prefs.setAlertThreshold(app, 40)
        try {
            com.rfsentinel.app.data.WhitelistCache.start(app, scope) // as the app does on its start
            val d = drive()
            val done = CountDownLatch(1)
            d.service.pipeline.post {
                d.hear(ble("00:00:5E:00:00:06", t0, maker = 0x034D))
                (0..9).forEach { d.hear(wifi("$shop$it", t0 + it, "IBR900-0a$it")) }
                done.countDown()
            }
            assertTrue(done.await(20, TimeUnit.SECONDS))
            assertEquals(emptyList<String>(), d.alerts.map { it.mac })
        } finally {
            Prefs.setAlertThreshold(app, 50)
            scope.cancel()
            runBlocking { db.whitelistDao().clear() }
        }
    }

    @Test fun aStoppedScanDoesNotTurnTheGpsBackOn() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        Prefs.setGpsTaggingEnabled(app, true)
        val d = drive()
        d.destroy(); drive = null
        d.service.updateLocationUpdates() // posted by the pipeline just before the stop
        val lm = app.getSystemService(LocationManager::class.java)
        assertEquals(0, lm.allProviders.sumOf { shadowOf(lm).getLocationRequests(it).size })
    }

    @Test fun wifiIsNeverDeafForLongUnderAndroidsLimit() {
        // Android's rule: 4 accepted scans in any 2 minutes, the rest refused.
        fun longestGap(interval: Long): Long {
            val ok = ArrayList<Long>()
            for (t in 0L until 20 * 60_000 step interval) if (ok.count { t - it < 120_000 } < 4) ok += t
            return ok.zipWithNext().maxOf { (a, b) -> b - a }
        }
        assertEquals(105_000, longestGap(5_000))
        assertEquals(30_000, longestGap(WifiScanEngine.pollMs(5_000, throttled = true)))
        assertEquals(60_000, WifiScanEngine.pollMs(60_000, throttled = true))
        assertEquals(5_000, WifiScanEngine.pollMs(5_000, throttled = false))
    }

    @Test fun aDeafScanSaysSo() {
        val note = { type: Boolean?, ok: Boolean, heard: Boolean -> ScanForegroundService.blindNote(type, ok, heard, wanted = true) }
        assertEquals("Phone scan blocked: open the app", note(false, true, false))
        assertEquals("Phone scan blocked: allow location", note(false, false, false))
        assertEquals(null, note(true, true, false))
        assertEquals(null, note(false, true, true))
        assertEquals(null, ScanForegroundService.blindNote(false, true, heard = false, wanted = false))
    }

    @Test fun openingTheAppGivesABackgroundScanItsLocationBack() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val d = drive()
        fun set(owner: Any?, type: Class<*>, name: String, v: Any) = type.getDeclaredField(name).apply { isAccessible = true }.set(owner, v)
        fun visible(n: Int) = set(null, com.rfsentinel.app.RFSentinelApp::class.java, "visibleActivities", n)
        set(d.service, ScanForegroundService::class.java, "fgsLocation", false)
        while (shadowOf(app).nextStartedService != null) { /* drain */ }
        try {
            d.service.regainLocation(t0)
            assertEquals("not from the background", null, shadowOf(app).nextStartedService)
            visible(1)
            d.service.regainLocation(t0 + 10_000)
            assertEquals(ScanForegroundService::class.java.name, shadowOf(app).nextStartedService?.component?.className)
            d.service.regainLocation(t0 + 20_000)
            assertEquals("once a minute at most", null, shadowOf(app).nextStartedService)
            ScanForegroundService.isRunning = true
            ScanForegroundService.appShown(app)
            assertEquals("it has location", null, shadowOf(app).nextStartedService)
            d.service.javaClass.getDeclaredMethod("onForegroundType", Boolean::class.java, Boolean::class.java)
                .apply { isAccessible = true }.invoke(d.service, false, true)
            ScanForegroundService.appShown(app)
            assertEquals("at once when the app shows", ScanForegroundService::class.java.name, shadowOf(app).nextStartedService?.component?.className)
        } finally { visible(0) }
    }

    private fun rows(mac: String) = runBlocking { AppDatabase.getInstance(app).detectionDao().forMac(mac).map { it.confidence } }
    private fun saved(start: String) = runBlocking { AppDatabase.getInstance(app).detectionDao().since(0).count { it.mac.startsWith(start) } }
    private fun waitFor(what: () -> Boolean): Boolean {
        repeat(100) { if (what()) return true; Thread.sleep(50) }
        return false
    }

    @Test fun anotherSentinelsRadarAlertIsToldOnceWhateverWayItComes() {
        val nm = app.getSystemService(android.app.NotificationManager::class.java)
        val service = drive().service
        fun hear(band: String, ghz: Double, path: Path): Int {
            val note = AirNote(AirNote.DETECTOR, 0, 7, 90, Math.round(ghz * 1e9), band)
            service.airIn(MeshCodec.Message(5L, 1, t0, Double.NaN, Double.NaN, null, emptyList(), air = listOf(note)), "Other", path)
            return shadowOf(nm).allNotifications.size.also { nm.cancelAll() }
        }
        LinkStore.setAlerts(app, Path.NET, false)
        assertEquals("the relay's alerts are off", 0, hear("Ka", 34.7, Path.NET))
        assertEquals(1, hear("Ka", 34.7, Path.MESH))
        assertEquals(0, hear("Ka", 34.7, Path.BLUETOOTH))
        assertEquals("K: mostly doors and other cars", 0, hear("K", 24.15, Path.MESH))
        assertEquals(1, hear("Laser", 0.0, Path.BLUETOOTH))
        LinkStore.setAlerts(app, Path.NET, true)
    }
}
