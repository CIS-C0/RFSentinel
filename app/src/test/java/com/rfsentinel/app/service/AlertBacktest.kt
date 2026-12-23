package com.rfsentinel.app.service

import android.Manifest
import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.rfsentinel.app.detect.AddressType
import com.rfsentinel.app.detect.Advert
import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.detect.FixedRouter
import com.rfsentinel.app.detect.Hit
import com.rfsentinel.app.detect.VendorDb
import com.rfsentinel.app.service.AlertDrive.Companion.ble
import com.rfsentinel.app.service.AlertDrive.Companion.wifi
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.Random

/** Whole drives through the real alert path: a made-up one with known answers, and (local only) a phone's own history. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AlertBacktest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before fun setUp() { AlertDrive.quiet(app); FixedRouter.load(emptyList()); VendorDb.load { app.assets.open(it) } }
    @After fun tearDown() { DeviceRegistry.clear(); FixedRouter.load(emptyList()) }

    /**
     * An hour at 15 m/s past 3,000 ordinary devices and 60 patrol cars, each in range for 25 s: a third say what they are
     * in every packet, a third only in one packet of eight, a third change their address while in range.
     */
    @Test
    fun aBusyHourAlertsEveryPatrolCarOnceWithoutDelay() {
        val rnd = Random(7)
        val t0 = System.currentTimeMillis()
        DeviceRegistry.startSession(t0)
        class Heard(val car: Int, val a: Advert)
        val heard = ArrayList<Heard>()
        for (i in 0 until 3_000) {
            val from = t0 + rnd.nextInt(3_600_000)
            val mac = "00:00:5E:10:%02X:%02X".format(i shr 8, i and 255)
            for (k in 0 until 30) heard += Heard(-1, if (i % 3 == 0) wifi(mac, from + k * 2_000L, "Home $i") else ble(mac, from + k * 700L, "Tag $i", maker = 0x0059))
        }
        val firstProof = LongArray(60)
        for (c in 0 until 60) {
            val from = t0 + 5_000 + c * 59_000L
            firstProof[c] = if (c % 3 == 1) from + 3 * 211 else from
            for (k in 0 until 118) {
                val t = from + k * 211L
                val half = if (k < 59) 0 else 1
                heard += Heard(c, when (c % 3) {
                    0 -> ble("00:00:5E:20:00:%02X".format(c), t, maker = 0x034D)
                    1 -> ble("00:00:5E:20:00:%02X".format(c), t, maker = 0x04EC, tag = if (k % 8 == 3) "BWCDEVICE" else null)
                    // Its own name, so each car is its own fingerprint; quiet 2 s around the change.
                    else -> if (k in 50..59) continue else ble("4A:00:00:00:%02X:%02X".format(half, c), t, "Unit $c", service = 0xFC81, type = AddressType.RESOLVABLE_PRIVATE)
                })
            }
        }
        heard.sortBy { it.a.timestamp }
        val d = AlertDrive()
        val at = HashMap<Int, MutableList<Long>>()
        var ticked = t0
        val began = System.nanoTime()
        for (h in heard) {
            while (h.a.timestamp - ticked >= 10_000) { ticked += 10_000; d.tick(ticked) }
            d.at(10.0 + (h.a.timestamp - t0) * 0.015 / 111_000, 20.0)
            val before = d.alerts.size
            d.hear(h.a)
            // Two different cars' signs within 2 minutes also give one "Emergency vehicle nearby", as they should: not a repeat.
            if (d.alerts.drop(before).any { !it.title.startsWith("Emergency vehicle") }) at.getOrPut(h.car) { ArrayList() } += h.a.timestamp
        }
        val ms = (System.nanoTime() - began) / 1_000_000
        d.destroy()
        val delays = at.filterKeys { it >= 0 }.map { (c, t) -> t.first() - firstProof[c] }.sorted()
        val summary = "cars 60, alerted ${delays.size}, repeats ${at.filterKeys { it >= 0 }.values.sumOf { it.size - 1 }}, false ${at[-1]?.size ?: 0}, " +
            "delay median ${delays[delays.size / 2]} ms, worst ${delays.last()} ms; ${heard.size} adverts in $ms ms"
        report("synthetic", summary)
        assertEquals(summary, 60, delays.size)
        assertTrue(summary, at.values.all { it.size == 1 } && at[-1] == null && delays.last() <= 0)
    }

    /**
     * Local only: skipped unless RFS_HISTORY names a folder with a phone's rfsentinel.db. Counts only, never names or places.
     * What the history can't show: a match is logged once per 30 s, other devices keep only their first and last time in a
     * trace and their best signal, and the packets themselves are gone (a match is fed back as evidence, as a board reports it).
     * So a delay under 30 s, and evidence that came and went between two rows, are not visible here.
     */
    @Test
    fun replayHistory() {
        val db = System.getenv("RFS_HISTORY")?.let { File(it, "rfsentinel.db") }
        assumeTrue(db != null && db.isFile)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val q = SQLiteDatabase.openDatabase(db!!.path, null, SQLiteDatabase.OPEN_READONLY)
        class Event(val at: Long, val mac: String, val wifi: Boolean, val rssi: Int, val name: String?, val caps: String?, val hit: Hit?, val lat: Double = 0.0, val lon: Double = 0.0)
        val events = ArrayList<Event>()
        fun hit(cat: String?, label: String, conf: Int) = cat?.let { c -> Category.entries.firstOrNull { it.name == c } }?.let { Hit(it, label, conf, "", "history") }
        val logged = HashSet<String>()
        q.rawQuery("SELECT timestamp, mac, source, rssi, deviceName, category, label, confidence FROM detections WHERE source IN ('BLE','WIFI')", null).use { c ->
            while (c.moveToNext()) {
                logged += c.getString(1)
                events += Event(c.getLong(0), c.getString(1), c.getString(2) == "WIFI", c.getInt(3), c.getString(4), null, hit(c.getString(5), c.getString(6), c.getInt(7)))
            }
        }
        q.rawQuery("SELECT firstSeen, lastSeen, mac, source, bestRssi, name, wifi, category, label, confidence FROM trip_devices", null).use { c ->
            while (c.moveToNext()) {
                val wifi = c.getString(3) == "WIFI"
                if (c.getString(3) != "BLE" && !wifi) continue
                // The match's own time isn't in the trace (only that there was one by the end): its rows above say when.
                val h = if (c.getString(2) in logged) null else hit(c.getString(7), c.getString(8), c.getInt(9))
                for (t in setOf(c.getLong(0), c.getLong(1)))
                    events += Event(t, c.getString(2), wifi, c.getInt(4), c.getString(5), c.getString(6)?.substringAfter('|'), if (t == c.getLong(1)) h else null)
            }
        }
        q.rawQuery("SELECT time, lat, lon FROM trip_points", null).use { c ->
            while (c.moveToNext()) events += Event(c.getLong(0), "", false, 0, null, null, null, c.getDouble(1), c.getDouble(2))
        }
        q.close()
        events.sortBy { it.at }

        class Visit(val firstHeard: Long) { var proof: Long? = null; var why = ""; val alerts = ArrayList<Long>() }
        var d: AlertDrive? = null
        var last = 0L; var ticked = 0L; var sessions = 0
        val visits = ArrayList<Pair<String, Visit>>()
        var now = HashMap<String, Visit>()
        var following = 0; var fused = 0
        val kinds = java.util.TreeMap<String, Int>()
        val began = System.nanoTime()
        for (e in events) {
            if (e.at - last > 10 * 60_000) { // another scan
                d?.destroy(); DeviceRegistry.startSession(e.at); d = AlertDrive(); sessions++; ticked = e.at; now = HashMap()
            }
            last = e.at
            if (e.at - ticked >= 10_000) { ticked = e.at; d!!.tick(e.at) }
            if (e.mac.isEmpty()) { d!!.at(e.lat, e.lon); continue }
            val v = now.getOrPut(e.mac) { Visit(e.at).also { visits += e.mac to it } }
            if (e.hit != null) {
                d!!.evidence(e.mac, listOf(e.hit), e.at)
                if (v.proof == null && e.hit.category != Category.TRACKER && e.hit.confidence >= 50) v.proof = e.at
                v.why = "${e.hit.category} ${e.hit.confidence}${if (e.wifi) " wifi" else ""}"
            }
            val type = if ((e.mac.take(2).toIntOrNull(16) ?: 0) and 2 != 0) AddressType.RESOLVABLE_PRIVATE else AddressType.PUBLIC
            val before = d!!.alerts.size
            d.hear(if (e.wifi) Advert(e.mac, Advert.Source.WIFI, e.rssi, e.name, wifi = Advert.WifiInfo(2437, e.caps.orEmpty(), null, emptyList()),
                addressType = AddressType.ofWifi(e.mac), timestamp = e.at) else Advert(e.mac, Advert.Source.BLE, e.rssi, e.name, addressType = type, timestamp = e.at))
            for (a in d.alerts.drop(before)) when {
                a.title.startsWith("Emergency") -> fused++
                a.following -> following++
                else -> { v.alerts += a.at; kinds.merge(e.hit?.category?.name ?: "by name", 1, Int::plus) }
            }
        }
        d?.destroy()
        val seen = visits.map { it.second }
        val due = seen.filter { it.proof != null }
        val delays = due.filter { it.alerts.isNotEmpty() }.map { it.alerts.first() - it.proof!! }.sorted()
        val heardFirst = due.filter { it.alerts.isNotEmpty() }.map { (it.alerts.first() - it.firstHeard) / 1000 }.sorted()
        report("history", "scans $sessions, device visits ${seen.size}, due an alert ${due.size}, missed ${due.count { it.alerts.isEmpty() }}, " +
            "alerts ${seen.sumOf { it.alerts.size }} $kinds, repeats ${seen.sumOf { (it.alerts.size - 1).coerceAtLeast(0) }} " +
            "(inside 5 min ${seen.sumOf { v -> v.alerts.zipWithNext().count { (a, b) -> b - a <= AlertDrive.WINDOW_MS } }}, most for one device ${seen.maxOf { it.alerts.size }}), " +
            "not due but alerted ${seen.count { it.proof == null && it.alerts.isNotEmpty() }}, " +
            "missed by ${seen.filter { it.proof != null && it.alerts.isEmpty() }.groupingBy { it.why }.eachCount()}, " +
            "not due by ${seen.filter { it.proof == null && it.alerts.isNotEmpty() }.groupingBy { it.why }.eachCount()}, following $following, fused $fused; " +
            "delay from the first match logged: median ${delays.getOrNull(delays.size / 2)} ms, worst ${delays.lastOrNull()} ms; " +
            "from first heard: median ${heardFirst.getOrNull(heardFirst.size / 2)} s, p90 ${heardFirst.getOrNull(heardFirst.size * 9 / 10)} s; " +
            "${events.size} events in ${(System.nanoTime() - began) / 1_000_000} ms")
    }

    /** build/alert-backtest.txt, one line per run. */
    private fun report(what: String, line: String) = File("build").apply { mkdirs() }.resolve("alert-backtest.txt").appendText("$what: $line\n")
}
