package com.rfsentinel.app.ui

import com.rfsentinel.app.detect.AddressType
import com.rfsentinel.app.detect.Advert
import com.rfsentinel.app.detect.DeviceIntel
import com.rfsentinel.app.detect.EvidenceFusion
import com.rfsentinel.app.detect.RemoteId
import com.rfsentinel.app.detect.SignatureEngine
import com.rfsentinel.app.detect.VendorDb
import com.rfsentinel.app.oui.OuiWatchlist
import com.rfsentinel.app.service.DeviceRegistry
import kotlin.math.sin

/**
 * DEBUG BUILDS ONLY: fills the live list with made-up devices so screenshots
 * show what real detections look like. Every address suffix and name is
 * invented, there is no location data, and the adverts go through the real
 * detection pipeline (signatures, watchlist, fusion, patrol-cluster).
 * Started with: am start -n com.rfsentinel.app/.MainActivity --ez demo true
 */
object DemoData {

    private const val DEMO_DRONE = "60:60:1F:A2:44:18"

    /**
     * A made-up position passed when the demo starts (`--ef lat .. --ef lon ..`): the car
     * screens use it instead of the phone's, so screenshots never show where the phone is.
     */
    @Volatile var fakeLocation: android.location.Location? = null

    /** DEBUG: a made-up Uniden R8 on a drive, over and over: clear, a door opener, police radar getting closer then behind, muted, a laser. */
    suspend fun radarDrive() {
        fun a(band: String, ghz: Double?, arrow: com.rfsentinel.app.esp.V1Protocol.Arrow?, bars: Int, muted: Boolean = false) =
            com.rfsentinel.app.esp.RadarAlert(band, ghz, setOfNotNull(arrow), bars, muted)
        val front = com.rfsentinel.app.esp.V1Protocol.Arrow.FRONT; val side = com.rfsentinel.app.esp.V1Protocol.Arrow.SIDE; val rear = com.rfsentinel.app.esp.V1Protocol.Arrow.REAR
        val door = a("K", 24.150, side, 2)
        val drive = List(6) { emptyList<com.rfsentinel.app.esp.RadarAlert>() } + List(8) { listOf(door) } +
            (1..8).flatMap { n -> List(2) { listOf(a("Ka", 34.700, front, n)) + if (n < 4) listOf(door) else emptyList() } } +
            List(6) { listOf(a("Ka", 34.700, rear, 6 - it)) } + List(6) { listOf(a("Ka", 35.500, front, 3, muted = true)) } +
            List(6) { listOf(a("Laser", null, front, 8)) } + List(12) { emptyList() }
        while (true) for (heard in drive) { com.rfsentinel.app.esp.RadarDetector.show("Uniden R8", heard); kotlinx.coroutines.delay(1_000L) }
    }

    private var sampleAlertNo = 0

    /** DEBUG: one made-up alert for the full screen map's alert card, in turn: a device, a camera ahead, something following you. */
    fun publishSampleAlert(anchor: Pair<Double, Double>?) {
        val n = sampleAlertNo++ % 3
        val card = when (n) {
            0 -> com.rfsentinel.app.ui.AlertCards.Card("demo:0", "60:60:1F:00:00:01", "Axon body camera", "BWCDEVICE tag in advert payload",
                com.rfsentinel.app.detect.Category.BODY_CAM, 92, false, -58, null, null, System.currentTimeMillis())
            1 -> com.rfsentinel.app.ui.AlertCards.Card("demo:1", null, "Speed camera (${com.rfsentinel.app.util.Units.limit(50)}) ahead", "Mapped · OSM · limit ${com.rfsentinel.app.util.Units.limit(50)}",
                com.rfsentinel.app.detect.Category.ALPR, 70, false, null,
                anchor?.let { it.first + 0.0043 }, anchor?.second, System.currentTimeMillis())
            else -> com.rfsentinel.app.ui.AlertCards.Card("demo:2", "60:60:1F:00:00:02", "Item tracker", "Seen with you for 9 minutes",
                com.rfsentinel.app.detect.Category.TRACKER, 85, true, -70, null, null, System.currentTimeMillis())
        }
        com.rfsentinel.app.ui.AlertCards.publish(card)
    }

    /** A drone circling ~120 m from [anchor], with its operator ~80 m the other way. */
    private fun demoRemoteId(anchor: Pair<Double, Double>, secondsAgo: Int): RemoteId.Info {
        val angle = Math.toRadians(135.0 + secondsAgo * 2.0)
        val dLat = 0.00108 * kotlin.math.cos(angle)   // ~120 m
        val dLon = 0.00108 * kotlin.math.sin(angle) / kotlin.math.cos(Math.toRadians(anchor.first))
        return RemoteId.Info(
            uasId = "1581F5FJDEMO00042", idType = "Serial number (ANSI/CTA-2063-A)",
            uaType = "Helicopter / multirotor", status = "Airborne",
            latitude = anchor.first + dLat, longitude = anchor.second + dLon,
            heightM = 62.0, altitudeGeoM = 95.0, speedMs = 7.5, verticalSpeedMs = 0.0,
            directionDeg = ((Math.toDegrees(angle) + 90) % 360).toInt(),
            operatorLatitude = anchor.first - 0.0007, operatorLongitude = anchor.second - 0.0004,
            operatorId = "DEMO-OP-0001"
        )
    }

    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private fun ble(mac: String, name: String? = null, mfg: Map<Int, ByteArray> = emptyMap(), uuids: List<Int> = emptyList(),
                    data: Map<Int, ByteArray> = emptyMap(), type: AddressType = AddressType.PUBLIC) = { rssi: Int, t: Long ->
        Advert(mac, Advert.Source.BLE, rssi, name, mfg, uuids.map { Advert.uuid16(it) },
            data.mapKeys { Advert.uuid16(it.key) }, null, null, type, true, "LE 1M (legacy)", null, t)
    }

    private fun wifi(mac: String, ssid: String?, mhz: Int = 5180) = { rssi: Int, t: Long ->
        Advert(mac, Advert.Source.WIFI, rssi, ssid, addressType = AddressType.ofWifi(mac),
            wifi = Advert.WifiInfo(mhz, "[WPA2-PSK-CCMP][ESS]", "WiFi 6 (802.11ax)", emptyList()), timestamp = t)
    }

    /** (advert factory, base RSSI, moves with the "patrol car" group). */
    private val devices: List<Triple<(Int, Long) -> Advert, Int, Boolean>> = listOf(
        Triple(ble("00:25:DF:4A:19:C2", mfg = mapOf(0x034D to "AXJANUSBWCDEVICE".reversed().toByteArray())), -61, true),
        Triple(ble("F4:60:77:5B:21:9E", "XXRBJ224511452", uuids = listOf(0xFE79)), -66, true),
        Triple(ble("4C:CC:34:12:7F:03", mfg = mapOf(0x04EC to b(1, 0, 3))), -72, true),
        Triple(wifi("00:30:44:4F:21:A0", "IBR900-21A"), -69, true),
        Triple(wifi("B4:1E:52:3C:88:10", "Flock-3C8810", 2437), -77, false),
        Triple(ble("60:60:1F:A2:44:18"), -80, false),
        Triple(ble("7A:31:C4:0B:9E:22", mfg = mapOf(0x004C to (b(0x12, 0x19) + ByteArray(25))), type = AddressType.NON_RESOLVABLE), -63, false),
        Triple(ble("D2:5E:91:3A:07:BC", mfg = mapOf(0x0D53 to b(1, 2, 3)), type = AddressType.RANDOM_STATIC), -75, false),
        Triple(ble("5C:1B:2E:88:40:11", mfg = mapOf(0x004C to (b(0x07, 0x19, 0x01, 0x14, 0x20) + ByteArray(22))), type = AddressType.RESOLVABLE_PRIVATE), -55, false),
        Triple(ble("6E:0A:77:12:C3:95", "Pixel 9", mfg = mapOf(0x00E0 to b(0, 1)), type = AddressType.RESOLVABLE_PRIVATE), -68, false),
        Triple(ble("C8:3F:26:77:10:04", "Forerunner 265", uuids = listOf(0x180D)), -79, false),
        Triple(ble("D8:E0:E1:5A:61:2F", "JBL Flip 6"), -84, false),
        Triple(wifi("9C:3D:CF:61:0A:44", "NETGEAR-5G"), -73, false),
        Triple(wifi("9E:3D:CF:61:0A:45", null), -74, false),
        Triple(wifi("E4:5F:01:2B:3C:4D", "Cafe_Guest", 2437), -86, false)
    )

    /** Debug, `--ez crowd true`: alike cameras, most of them from a linked phone, and a crowd of dots, for the folded row and a full radar. */
    @Volatile var crowd = false

    private fun hearCrowd(t: Long) {
        val peer = com.rfsentinel.app.esp.HeardBy.peer
        val made = List(13) { wifi("7C:78:B2:00:00:%02X".format(it), null)(-54 - it * 3, t) } +
            List(60) { ble("5A:00:00:00:01:%02X".format(it), "Demo ${it + 1}", type = AddressType.RESOLVABLE_PRIVATE)(-48 - it * 7 % 50, t) }
        made.forEachIndexed { i, a ->
            if (i < 9) peer.mark(a.mac, "Pixel 7 · internet", t) else com.rfsentinel.app.esp.HeardBy.phone.mark(a.mac, t)
            val vendor = VendorDb.macVendor(a.mac)
            DeviceRegistry.report(a, EvidenceFusion.fuse(emptyList()), DeviceIntel.identify(a, vendor), vendor, null, null, t)
        }
    }

    /**
     * @param anchor your phone's current position, if known: the demo drone's
     * Remote ID position is placed relative to it at runtime, so no coordinates
     * are stored in the code.
     */
    /**
     * Two weeks of made-up match history around [anchor] (only if the log is
     * empty), so the history map and timeline have something to show. Weighted
     * toward weekday rush hours like a real commute would be.
     */
    suspend fun seedHistory(context: android.content.Context, anchor: Pair<Double, Double>) {
        val dao = com.rfsentinel.app.data.AppDatabase.getInstance(context).detectionDao()
        if (dao.count() > 0) return
        val rnd = kotlin.random.Random(42)
        val kinds = listOf(
            Triple("B4:1E:52:3C:88:10", "Flock Safety camera", "ALPR"),
            Triple("00:25:DF:4A:19:C2", "Axon body camera", "BODY_CAM"),
            Triple("4C:CC:34:12:7F:03", "Motorola Solutions equipment", "PUBLIC_SAFETY"),
            Triple("60:60:1F:A2:44:18", "DJI equipment (drone or controller)", "DRONE")
        )
        // A few "hot spots" (e.g. a camera on a commute route) plus scattered encounters.
        val spots = List(4) { anchor.first + rnd.nextDouble(-0.02, 0.02) to anchor.second + rnd.nextDouble(-0.03, 0.03) }
        val now = System.currentTimeMillis()
        repeat(90) { i ->
            val day = rnd.nextInt(14)
            val hour = if (rnd.nextFloat() < 0.6f) listOf(7, 8, 16, 17).random(rnd) else rnd.nextInt(6, 23)
            val cal = java.util.Calendar.getInstance().apply {
                timeInMillis = now - day * 86_400_000L
                set(java.util.Calendar.HOUR_OF_DAY, hour); set(java.util.Calendar.MINUTE, rnd.nextInt(60))
            }
            val (mac, label, cat) = if (i % 3 == 0) kinds[0] else kinds.random(rnd)
            val base = if (rnd.nextFloat() < 0.7f) spots.random(rnd) else
                anchor.first + rnd.nextDouble(-0.04, 0.04) to anchor.second + rnd.nextDouble(-0.06, 0.06)
            dao.insert(com.rfsentinel.app.data.DetectionEntity(
                mac = mac.dropLast(2) + String.format("%02X", i % 256), label = label, source = "BLE", rssi = -70,
                timestamp = cal.timeInMillis,
                latitude = base.first + rnd.nextDouble(-0.0015, 0.0015),
                longitude = base.second + rnd.nextDouble(-0.002, 0.002),
                category = cat, confidence = 80, evidence = "Demo data"
            ))
        }
    }

    fun populate(anchor: Pair<Double, Double>? = null) {
        if (!VendorDb.loaded) Thread.sleep(1500)
        DeviceRegistry.startSession()
        val now = System.currentTimeMillis()
        // 45 s of history so the signal graphs, radar and co-location analysis have data.
        for (s in 45 downTo 0) hear(anchor, s, now - s * 1000L)
    }

    /** Keeps the demo devices heard, so they stay in the list while the demo is open. */
    suspend fun stayHeard(anchor: Pair<Double, Double>?) {
        var s = 0
        while (true) {
            kotlinx.coroutines.delay(2_000L)
            s -= 2
            hear(anchor, s, System.currentTimeMillis())
        }
    }

    /** One sighting of every demo device at time [t]; [s]: seconds before the demo's start. */
    private fun hear(anchor: Pair<Double, Double>?, s: Int, t: Long) {
        if (crowd) hearCrowd(t)
        devices.forEachIndexed { i, (make, base, group) ->
            // The group rises and falls together; everything else moves out of step with it.
            val wobble = if (group) 7 * sin(s / 4.0) else -6 * sin(s / 4.0 + i * 0.3)
            val a = make(base + wobble.toInt(), t)
            val vendor = VendorDb.macVendor(a.mac) ?: a.manufacturerData.keys.firstNotNullOfOrNull { VendorDb.company(it) }
            val raw = SignatureEngine.classify(a) +
                OuiWatchlist.hits(a.mac, a.name, listOfNotNull(vendor)) + OuiWatchlist.advertHits(a) +
                listOfNotNull(DeviceRegistry.clusterHit(a.mac, t))
            val rid = if (a.mac == DEMO_DRONE && anchor != null) demoRemoteId(anchor, maxOf(s, 0)) else null
            // Made-up spots around you within real Bluetooth / WiFi range (5-60 m),
            // so the map shows the devices too.
            val spot = anchor?.let {
                val angle = Math.toRadians(i * 137.5)
                val m = 5.0 + (i * 17 % 56)
                DeviceRegistry.GeoSample(t, it.first + m / 111_000.0 * kotlin.math.cos(angle),
                    it.second + m / (111_000.0 * kotlin.math.cos(Math.toRadians(it.first))) * kotlin.math.sin(angle))
            }
            DeviceRegistry.report(a, EvidenceFusion.fuse(raw), DeviceIntel.identify(a, VendorDb.macVendor(a.mac)), vendor, rid, spot, t)
        }
    }

    /**
     * A few made-up recent alerts (the flagged demo devices and a camera), so the
     * Android Auto "Recent alerts" screen has something to show. Positions are
     * placed relative to [anchor] at runtime, like the rest of the demo.
     */
    fun seedAlerts(context: android.content.Context, anchor: Pair<Double, Double>?) {
        val log = com.rfsentinel.app.data.AlertLog
        val now = System.currentTimeMillis()
        val flagged = DeviceRegistry.snapshot().filter { it.best != null }
            .sortedByDescending { it.best!!.confidence }.take(4)
        val minutesAgo = listOf(2L, 6L, 14L, 31L)
        val entries = flagged.mapIndexed { i, s ->
            minutesAgo[i] to {
                log.add(context, s.mac, s.mac, s.best!!, s.rssi, following = false,
                    lat = anchor?.first?.plus(0.0004 * (i + 1)), lon = anchor?.second,
                    now = now - minutesAgo[i] * 60_000L)
            }
        } + (9L to {
            log.add(context, "alpr:demo", null,
                com.rfsentinel.app.detect.Hit(com.rfsentinel.app.detect.Category.ALPR, "Known plate camera ahead", 80,
                    "Plate reader, ~300 m away. Mapped in OpenStreetMap - it may not broadcast any signal.", "Demo data"),
                null, following = false, lat = anchor?.first?.plus(0.0027), lon = anchor?.second,
                now = now - 9 * 60_000L)
        })
        // Oldest first: each new entry goes on top, so the newest ends up first.
        entries.sortedByDescending { it.first }.forEach { it.second() }
    }

    /** Debug builds' demo: a few made-up aircraft around [me], drifting along their headings. */
    fun aircraft(me: Pair<Double, Double>): List<com.rfsentinel.app.online.PoliceAircraft.Seen> {
        val t = (System.currentTimeMillis() / 1000 % 600) / 3600.0
        fun plane(hex: String, call: String, km: Double, brg: Double, trk: Double, ft: Int, kt: Double, police: Boolean): com.rfsentinel.app.online.PoliceAircraft.Seen {
            val moved = km + kt * 1.852 * t * kotlin.math.cos(Math.toRadians(trk - brg))
            val lat = me.first + moved / 111.0 * kotlin.math.cos(Math.toRadians(brg))
            val lon = me.second + moved / (111.0 * kotlin.math.cos(Math.toRadians(me.first)).coerceAtLeast(0.1)) * kotlin.math.sin(Math.toRadians(brg))
            val p = com.rfsentinel.app.online.PoliceAircraft.Plane(hex, call, null, if (police) "Helicopter" else "Airliner", if (police) "Demo police air unit" else null,
                lat, lon, ft, kt, trk, false)
            val hit = if (police) com.rfsentinel.app.detect.Hit(com.rfsentinel.app.detect.Category.AIRCRAFT, "Police helicopter", 85,
                "Demo data", "Demo") else null
            return com.rfsentinel.app.online.PoliceAircraft.Seen(p, hit)
        }
        return listOf(
            plane("demo01", "POLICE1", 6.0, 40.0, 120.0, 1500, 90.0, true),
            plane("demo02", "DEMO123", 28.0, 200.0, 20.0, 31000, 450.0, false),
            plane("demo03", "DEMO456", 15.0, 300.0, 250.0, 12000, 280.0, false),
            plane("demo04", "DEMO789", 40.0, 110.0, 300.0, 36000, 470.0, false)
        )
    }
}
