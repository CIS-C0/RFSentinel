package com.rfsentinel.app.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import androidx.core.location.LocationListenerCompat
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.PowerManager
import android.service.quicksettings.TileService
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.rfsentinel.app.RFSentinelApp
import com.rfsentinel.app.alpr.AlprStore
import com.rfsentinel.app.alpr.KnownCameras
import com.rfsentinel.app.data.AlertKind
import com.rfsentinel.app.data.AppDatabase
import com.rfsentinel.app.data.DetectionEntity
import com.rfsentinel.app.data.DeviceDetailsEntity
import com.rfsentinel.app.data.KnownDeviceEntity
import com.rfsentinel.app.data.LastHeard
import com.rfsentinel.app.data.WhitelistCache
import com.rfsentinel.app.detect.EmergencyFusion
import com.rfsentinel.app.detect.Advert
import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.detect.DeviceIntel
import com.rfsentinel.app.detect.Direction
import com.rfsentinel.app.detect.DroneProximity
import com.rfsentinel.app.detect.EvidenceFusion
import com.rfsentinel.app.detect.Hit
import com.rfsentinel.app.detect.RemoteId
import com.rfsentinel.app.detect.SignatureEngine
import com.rfsentinel.app.detect.VendorDb
import com.rfsentinel.app.link.AirNote
import com.rfsentinel.app.link.LinkCodec
import com.rfsentinel.app.link.LinkHardware
import com.rfsentinel.app.link.LinkOutbox
import com.rfsentinel.app.link.NoteOutbox
import com.rfsentinel.app.oui.OuiWatchlist
import com.rfsentinel.app.ui.StatusWidget
import com.rfsentinel.app.util.AlertPlayer
import com.rfsentinel.app.util.NotificationHelper
import com.rfsentinel.app.util.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Passive, receive-only scanning service. Does not transmit, connect to,
 * jam, or interact with any detected device beyond reading its publicly
 * broadcast advertisement/beacon (BLE) or access-point announcement (WiFi).
 */
class ScanForegroundService : Service() {

    companion object {
        /** Lock-on: Axon, AirLink, possible police vehicles (as against the routers shops and buses have too). */
        private val LOCK_STRONG = Regex("AirLink|possible police|Police network|PoliceUnit", RegexOption.IGNORE_CASE)
        /** Lock-on: up longer than this (hours, from its beacon clock) is taken as fixed. */
        private const val LOCK_MAX_UP_H = 48L
        private const val LOCK_MAX_UP_H_WEAK = 24L
        /** Hits on gear a person wears, not a car: a direction only while you drive ([Direction]). */
        private val WORN = Regex("body camera", RegexOption.IGNORE_CASE)
        /** From this speed (m/s) you are driving, and for this long after. */
        private const val DRIVING_MS = 5f
        private const val DRIVING_HOLD_MS = 5 * 60_000L

        /** Radar beeps: start after the alert's own beeps, last up to 2 min, only while the device is being heard ([radarHeard]). */
        private const val RADAR_QUIET_MS = 2_500L
        private const val OWNER_CHECK_MS = 30_000L
        private const val RADAR_HOLD_MS = 120_000L
        /** A watched talkgroup's call: the user asked for it, like a watched frequency. */
        const val P25_CONFIDENCE = 70
        private const val PAGER_ALERT_GAP_MS = 60_000L
        /** A talkgroup's radio heard on the site's input, [snr] dB above the noise ([min]: the radio threshold): near you. */
        fun p25InputConfidence(snr: Int, min: Int) = if (snr >= min + 10) 75 else 60
        /** A P25 radio's own GPS position: alert within 1 km, listed farther out or when your position isn't known. */
        fun p25GpsConfidence(metres: Double?) = when { metres == null -> 40; metres <= 1_000 -> 85; metres <= 3_000 -> 60; else -> 35 }
        /** A P25 radio heard checking in with the site, nobody talking: one report per radio this often. */
        private const val P25_NEARBY_GAP_MS = 2 * 60_000L
        /** A port holds hundreds of ships. */
        private const val SHIPS_LISTED = 20
        /** A weather radio test or storm warning: in the history, never an alert. */
        private const val SAME_ROUTINE_CONFIDENCE = 10
        /** Tire sensors that follow you within this of the first one are your own car's, learned instead of alerted. */
        private const val TPMS_LEARN_MS = 60 * 60_000L
        /** One tire-sensor follow alert this often: a car has four sensors. */
        private const val TPMS_ALERT_GAP_MS = 10 * 60_000L
        /** How often to look for vehicles travelling with you. */
        private const val VEHICLE_CHECK_MS = 60_000L
        private const val TPMS_CONFIDENCE = 60
        private const val JAMMER_CONFIDENCE = 60
        /** Same vehicle as a flagged Bluetooth device: likely, two sightings apart can still be two cars that keep your hours. */
        private const val TPMS_BT_CONFIDENCE = 65
        private const val TPMS_BT_CHECK_MS = 30_000L
        private const val TPMS_BT_SAVE_MS = 2 * 60_000L
        private const val TPMS_BT_ALERT_GAP_MS = 6 * 3_600_000L
        private const val TPMS_PAIRS_FILE = "tpms_pairs.tsv"
        /** A linked phone's adapter counts for sharing the WiFi channels while its summaries keep coming (Bluetooth: 1 min, internet: 2 min). */
        private const val WIFI_SHARE_FRESH_MS = 5 * 60_000L
        /** A talkgroup much busier than usual: probable, not certain (an event, a shift change, a drill). */
        private const val P25_UNUSUAL_CONFIDENCE = 55
        private const val P25_UNUSUAL_CHECK_MS = 5 * 60_000L
        /** One unusual-activity alert per talkgroup this often. */
        private const val P25_UNUSUAL_AGAIN_MS = 2 * 60 * 60_000L
        /** "GPS connected" again only after the fix was lost this long. */
        private const val GPS_RECONNECT_MS = 120_000L
        /** The latest position's time and accuracy, for the GPS dot (null: none while scanning). */
        @Volatile var gpsAt = 0L; private set
        @Volatile var gpsAccuracyM: Float? = null; private set
        /** How old the latest position may get before the GPS dot calls it lost: fixes come every ~20 s on balanced. */
        @Volatile var gpsStaleMs = 10_000L; private set
        /** No fused fix this long after asking (precise / balanced): raw GPS and network fill in. */
        private const val FUSED_SILENT_FAST_MS = 15_000L
        private const val FUSED_SILENT_MS = 30_000L

        internal fun blindNote(locationType: Boolean?, permitted: Boolean, heard: Boolean, wanted: Boolean): String? = when {
            locationType != false || heard || !wanted -> null
            permitted -> "Phone scan blocked: open the app"
            else -> "Phone scan blocked: allow location"
        }

        private const val TAG = "ScanForegroundService"
        const val ACTION_STOP = "com.rfsentinel.app.action.STOP"
        /** Re-evaluates location updates, e.g. after trace recording starts or stops. */
        const val ACTION_REFRESH_LOCATION = "com.rfsentinel.app.action.REFRESH_LOCATION"
        /** Re-applies Sentinel Link (joined, left, sharing switched) to a running scan. */
        const val ACTION_REFRESH_LINK = "com.rfsentinel.app.action.REFRESH_LINK"
        const val ACTION_RESCAN = "com.rfsentinel.app.action.RESCAN"
        /** Saves a snapshot of the device list now, without opening the app (the notification's button, the car). */
        const val ACTION_SNAPSHOT = "com.rfsentinel.app.action.SNAPSHOT"

        /** [ACTION_SNAPSHOT] from anywhere; [said] gets the line to show ("Snapshot saved: 42 devices"). */
        fun snapshotNow(context: Context, said: (String) -> Unit) {
            val app = context.applicationContext
            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                val n = runCatching { com.rfsentinel.app.data.Snapshots.saveNow(app) }.getOrDefault(-1)
                val msg = when {
                    n < 0 -> "Couldn't save the snapshot"
                    n == 0 -> "The list is empty: nothing to save"
                    else -> "Snapshot saved: $n device${if (n == 1) "" else "s"}"
                }
                android.os.Handler(Looper.getMainLooper()).post { said(msg) }
            }
        }

        /**
         * Android downgrades a long BLE scan (unfiltered to opportunistic, filtered to a low duty cycle) after its scan
         * timeout: ~30 min before Android 14, 10 min from it, and phones can lower it (5 min seen). Restart before.
         */
        internal fun bleRestartIntervalMs(sdk: Int = Build.VERSION.SDK_INT) =
            if (sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) 4 * 60 * 1000L else 25 * 60 * 1000L
        /** Bluetooth back on this soon after it went off: Android restarting it after a crash, not you turning it off. */
        private const val BT_RESTART_MS = 15_000L
        /** Watchdog: a scanner silent this long is restarted. */
        private const val BLE_SILENCE_MS = 2 * 60_000L
        /** After the screen comes on, the unfiltered BLE scan should be delivering again within this long. */
        private const val SCREEN_ON_CHECK_MS = 10_000L
        private const val WIFI_SILENCE_MS = 3 * 60_000L
        private const val MAX_SILENCE_MS = 16 * 60_000L

        /** At most one logged row per device per this interval (BLE repeats many times a second). */
        private const val LOG_THROTTLE_MS = 30_000L

        /** Re-run identification/signatures per device at most this often; RSSI still updates every advert. */
        private const val CLASSIFY_INTERVAL_MS = 2_000L

        /** The first results wait at most this long for the whitelist and the maker lists. */
        private const val LISTS_WAIT_MS = 5_000L
        private const val STATUS_INTERVAL_MS = 10_000L
        private const val REGAIN_GAP_MS = 60_000L
        /** Watch this place: heard this recently by a radio here counts; its "New device" match lasts this long. */
        private const val PLACE_HEARD_MS = 60_000L
        private const val PLACE_HIT_MS = 5 * 60_000L
        private const val PLACE_SAVE_MS = 60_000L
        private const val PLACE_NAMES_MAX = 2_000
        /** Each periodic job holds a short wake lock only while it runs. */
        private const val WAKE_SLICE_MS = 10_000L
        private const val HISTORY_FLUSH_MS = 60_000L
        /** A device page's details are saved at least this often while it's heard (and whenever its matches change). */
        private const val DETAILS_SAVE_MS = 5 * 60_000L
        /** Saved device pages kept (newest first, plus every favourite / named / noted device): a few KB each. */
        private const val DETAILS_KEEP = 10_000
        private const val DRONE_OVERHEAD_REPEAT_MS = 5 * 60_000L
        private const val KNOWN_ALPR_REPEAT_MS = 30 * 60_000L
        private const val CELL_CHECK_MS = 15_000L
        private const val CELL_REPEAT_MS = 30 * 60_000L
        private const val PLACING_MAX_AGE_MS = 30_000L
        private const val ESP_HIT_TTL_MS = 5 * 60_000L
        /** Sentinel Link: what this phone gathers goes out about this often. */
        private const val LINK_FLUSH_MS = 1_000L
        /** A device this phone (or its hardware) heard this recently isn't taken from another Sentinel. */
        private const val HEARD_HERE_MS = 10_000L
        /** Mesh: how often the send queue is checked, the shortest gap for a watchlist match, a presence packet, the name. */
        private const val MESH_TICK_MS = 5_000L
        /** "Not sent yet" on the elapsedRealtime clock, which starts at 0 at boot. */
        private const val NEVER = Long.MIN_VALUE / 2
        private const val MESH_MIN_GAP_MS = 15_000L
        /** Between two packets of radio transmissions over the mesh. */
        private const val MESH_AIR_MS = 60_000L
        /** A linked phone sends its aircraft again well before this. */
        private const val LINKED_PLANE_MS = 60_000L
        /** The node's own telemetry older than this is not used for the automatic pace. */
        private const val OWN_STATS_MS = 2 * 3_600_000L
        private const val MESH_PRESENCE_MS = 10 * 60_000L
        private const val MESH_NAME_MS = 10 * 60_000L
        private const val MQTT_TICK_MS = 5_000L
        /** A hardware change goes over Bluetooth and the internet relay at once, but not more often than this. */
        private const val HW_NET_GAP_MS = 10_000L
        private const val MQTT_PRESENCE_MS = 60_000L
        /** Packets per tick at most: a burst of new devices goes out over a few ticks. */
        private const val MQTT_MAX_PACKETS = 8
        private const val MQTT_PLANES_MS = 10_000L
        private const val MQTT_PLANE_PACKETS = 4
        private const val LINK_PLANES_MS = 5_000L
        /** A network fix this soon after a raw GPS fix is ignored. */
        private const val RAW_GPS_PREFERRED_MS = 10_000L
        private const val PLACING_MAX_ACCURACY_M = 50f
        /** Pinpointing: precise 1 s fixes for this long after a flagged device was last heard. */
        private const val LOCATING_HOLD_MS = 120_000L

        /**
         * Maps on screen (phone or car). While any is, location switches to precise
         * GPS so the devices they show are placed where they really were heard.
         */
        private val mapViewers = java.util.concurrent.atomic.AtomicInteger(0)
        val mapVisible: Boolean get() = mapViewers.get() > 0

        fun mapShown(context: Context) { mapViewers.incrementAndGet(); refreshLocation(context) }
        fun mapHidden(context: Context) { mapViewers.updateAndGet { (it - 1).coerceAtLeast(0) }; refreshLocation(context) }

        /** Re-applies the location mode of a running scan (never starts one). */
        private fun refreshLocation(context: Context) {
            // The debug demo pretends to scan: never start real location updates for it.
            if (!isRunning || com.rfsentinel.app.ui.DemoData.fakeLocation != null) return
            runCatching {
                context.startService(Intent(context, ScanForegroundService::class.java).setAction(ACTION_REFRESH_LOCATION))
            }
        }

        /** Latest location fix while scanning (for the car map), or null. */
        @Volatile
        var lastFix: Location? = null
            private set

        /** Settings › Location › Fixed position's stand-in fixes. */
        private const val FIXED_START_MS = 20_000L
        private const val FIXED_GAP_MS = 10 * 60_000L
        private const val FIXED_EVERY_MS = 30_000L
        const val FIXED_PROVIDER = "fixed"

        /** Tests only: pretend the scanner has this fix. */
        @androidx.annotation.VisibleForTesting
        fun setLastFixForTest(l: Location?) { lastFix = l }

        /** Last watchdog restart (time, which scanner), for the status line. */
        @Volatile
        var lastWatchdogRestart: Pair<Long, String>? = null
            private set

        /** The restarted-scan note was hidden by the user. */
        fun forgetWatchdogRestart() { lastWatchdogRestart = null }

        /** True while an instance is alive in this process. Source of truth for the UI. */
        @Volatile
        var isRunning = false
            @VisibleForTesting internal set

        /** A running scan Android gives no location, though it's allowed while the app shows ([onForegroundType]). */
        @Volatile private var blind = false

        /** The app is on screen: a scan started without location gets it at once, not at the next status update. */
        fun appShown(context: Context) {
            if (isRunning && blind) runCatching { start(context) }.onFailure { Log.w(TAG, "Couldn't restart with location access", it) }
        }

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, ScanForegroundService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScanForegroundService::class.java))
        }

        /** The list's pull-down: a running scan starts over right now, Bluetooth, WiFi and the cells (never starts a scan). */
        fun rescan(context: Context) {
            if (!isRunning) return
            runCatching { context.startService(Intent(context, ScanForegroundService::class.java).setAction(ACTION_RESCAN)) }
        }

        /** Sentinel Link changed: a running scan starts or stops linking (never starts a scan). */
        fun refreshLink(context: Context) {
            if (!isRunning) return
            runCatching { context.startService(Intent(context, ScanForegroundService::class.java).setAction(ACTION_REFRESH_LINK)) }
        }
    }

    private class Classified(val time: Long, val hits: List<Hit>, val identity: DeviceIntel.Identity, val vendor: String?,
                             val contents: com.rfsentinel.app.detect.AdvertContents,
                             /** The last packet that matched something: the newest one may be a kind that says nothing. */
                             val matched: Advert?)

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wakeLock: PowerManager.WakeLock? = null

    /**
     * Scan results arrive on the main thread (BLE callbacks, the WiFi broadcast).
     * Detection runs here instead, one result at a time in arrival order, so a
     * busy street never stalls the UI.
     */
    private lateinit var pipelineThread: HandlerThread
    @VisibleForTesting internal lateinit var pipeline: Handler

    private lateinit var bleEngine: BleScanEngine
    private lateinit var wifiEngine: WifiScanEngine
    /** Flagged devices that keep turning up at places along your way (pipeline thread only). */
    private val placeFollow = PlaceFollow()
    /** Settings › Watch this place (housekeeping loop only); [placeLearnedLogged]: its end of learning was logged. */
    private val placeWatch = PlaceWatch()
    private var placeLearnedLogged = false
    private var placeSavedAt = 0L
    /** The last name heard for each device near the watched place (housekeeping loop). */
    private val placeNames = HashMap<String, String?>()
    /** Place reports waiting to go to linked Sentinels; [placeSeen]: other Sentinels' place packets already read. */
    private val placeOutbox = com.rfsentinel.app.link.PlaceOutbox()
    private val placeSeen = LinkedHashSet<Pair<Long, Int>>()
    /** This phone's alerts that aren't about a device, waiting to go to them; [airOnce]: those already told here. */
    private val airOutbox = NoteOutbox<AirNote>(AirNote.KEEP_MS) { com.rfsentinel.app.link.MeshCodec.size(it) }
    private val airOnce = com.rfsentinel.app.link.AirOnce()
    private var meshAirAt = NEVER
    /** The watch running: when it was turned on ([Prefs.placeWatchSince]). */
    private var placeSince = 0L
    private val placeFile by lazy { java.io.File(filesDir, "place_watch.txt") }
    /**
     * Watch this place's "New device" match per address, and when it was made: added to the device's matches for a while
     * ([placeHit]) so it alerts, logs and is shared (Sentinel Link, the mesh) like any other match.
     */
    private val placeHits = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Hit>>()
    /** Drone Remote ID over Wi-Fi Aware, on phones that have it. */
    private var nanRemoteId: NanRemoteId? = null

    private val classified = ConcurrentHashMap<String, Classified>()
    private val lastAlerted = ConcurrentHashMap<String, Long>()
    /** How sure the last alert for each was: a match that becomes strong alerts again inside the repeat window. */
    private val alertedTier = ConcurrentHashMap<String, com.rfsentinel.app.detect.Tier>()
    /** When each was last logged, and how sure that match was. */
    private val lastLogged = ConcurrentHashMap<String, Pair<Long, com.rfsentinel.app.detect.Tier>>()
    private val lastDroneOverhead = ConcurrentHashMap<String, Long>()
    /** Devices found following you while muted: said when the mute ends, if they still are (pipeline thread). */
    private val followMuted = HashSet<String>()
    private var wifiPollJob: Job? = null
    private var bleRestartJob: Job? = null
    private var housekeepingJob: Job? = null
    private var cellJob: Job? = null
    private var bubbleJob: Job? = null
    private var radarJob: Job? = null
    private var cellMonitor: CellMonitor? = null
    private val lastCellAlert = HashMap<String, Long>()
    private var btStateReceiverRegistered = false
    private var lastHistoryFlush = 0L

    @VisibleForTesting @Volatile internal var lastLocation: Location? = null
    private var locationListening = false
    /** 0 = balanced, 1 = precise every 3 s, 2 = precise every second (pinpointing a flagged device). */
    private var locationMode = 0
    /** A flagged device was heard recently: GPS runs precise and fast so it can be pinpointed. */
    @Volatile private var locatingUntil = 0L
    /** This round of [locatingUntil] pinpoints (the setting is on and precise location allowed). */
    @Volatile private var pinpointing = false
    private val locatingHandler = android.os.Handler(Looper.getMainLooper())
    private val locatingCheck = object : Runnable {
        override fun run() {
            val left = locatingUntil - System.currentTimeMillis()
            if (left > 0) locatingHandler.postDelayed(this, left + 1_000) else updateLocationUpdates()
        }
    }
    /** Radar-detector sound style: last good GPS fix, to say "GPS connected" when it locks or comes back. */
    private var lastGoodGpsAt = 0L

    /**
     * Fused location can stay silent on a phone without Google's location services: if it hasn't
     * given a single fix by [backstopCheck], raw GPS / network fill in until it does.
     */
    private var fusedEverFixed = false
    private var backstopOn = false
    private val backstopListener = LocationListenerCompat { onFix(it) }
    private val backstopCheck = Runnable { engageBackstop() }

    private val locationListener = LocationListenerCompat {
        if (it.provider == LocationManager.FUSED_PROVIDER && !fusedEverFixed) {
            fusedEverFixed = true
            locatingHandler.removeCallbacks(backstopCheck)
            if (backstopOn) {
                Log.i(TAG, "Fused location is giving fixes: raw GPS backstop off")
                runCatching { (getSystemService(LOCATION_SERVICE) as LocationManager).removeUpdates(backstopListener) }
                backstopOn = false
            }
        }
        onFix(it)
    }

    /** When a real fix (not [FIXED_PROVIDER]) last came; 0: none since the service started. */
    @Volatile private var lastRealFixAt = 0L
    private val createdAt = System.currentTimeMillis()
    private var lastFixedAt = 0L

    /**
     * Settings › Location › Fixed position: stands in for GPS while there's none (no GPS chip, indoors). A real fix always
     * wins: none since the start (after [FIXED_START_MS]) or none for [FIXED_GAP_MS] (a stationary phone's GPS goes quiet).
     */
    private fun fixedPosition(now: Long) {
        val (lat, lon) = Prefs.fixedPosition(this) ?: return
        val noGps = if (lastRealFixAt == 0L) now - createdAt >= FIXED_START_MS else now - lastRealFixAt >= FIXED_GAP_MS
        if (!noGps || now - lastFixedAt < FIXED_EVERY_MS) return
        lastFixedAt = now
        val l = Location(FIXED_PROVIDER).apply {
            latitude = lat; longitude = lon; accuracy = 10f; time = now
            elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos()
        }
        android.os.Handler(Looper.getMainLooper()).post { onFix(l) }
    }

    /** When raw GPS last gave a fix (backstop, or a phone without fused location). */
    private var lastRawGpsAt = 0L

    private fun onFix(it: Location) {
        // Raw GPS and network run side by side: while GPS gives fixes, the coarser network ones would make the
        // position (and a recorded trace) jump back and forth between the two.
        if (it.provider == LocationManager.GPS_PROVIDER) lastRawGpsAt = System.currentTimeMillis()
        else if (it.provider == LocationManager.NETWORK_PROVIDER && System.currentTimeMillis() - lastRawGpsAt < RAW_GPS_PREFERRED_MS) return
        if (it.provider == LocationManager.GPS_PROVIDER && it.hasAccuracy() && it.accuracy <= 50f) {
            val now = System.currentTimeMillis()
            if (now - lastGoodGpsAt > GPS_RECONNECT_MS) AlertPlayer.gpsConnected(this)
            lastGoodGpsAt = now
        }
        if (it.provider != FIXED_PROVIDER) lastRealFixAt = System.currentTimeMillis()
        lastLocation = it
        lastFix = it
        if (it.hasAccuracy() && it.provider != FIXED_PROVIDER) { gpsAt = System.currentTimeMillis(); gpsAccuracyM = it.accuracy }
        com.rfsentinel.app.ui.MapGps.offer(it)
        directionFix(it)
        TripRecorder.onLocation(it)
        checkKnownAlpr(it)
        cellMonitor?.onLocation(it)
    }

    /** Known plate cameras: distance at the previous fix, and when each last alerted. */
    private val alprLastDistance = HashMap<String, Double>()
    private val alprLastAlert = HashMap<String, Long>()
    private val averageSpeed = com.rfsentinel.app.alpr.AverageSpeed()

    /** When Bluetooth went off during an extended scan; 0 when it didn't. */
    private var btDroppedAt = 0L

    /** Starts BLE scanning if the user turns Bluetooth on after the service started. */
    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_ON -> {
                    // Off and straight back on during an extended scan: Android restarting its crashed Bluetooth.
                    if (System.currentTimeMillis() - btDroppedAt < BT_RESTART_MS) BleScanEngine.strike(context, "Bluetooth restarted")
                    btDroppedAt = 0L
                    if (bleWanted()) startBle()
                }
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    if (bleEngine.extended) btDroppedAt = System.currentTimeMillis()
                    stopBle() // its periodic restart too
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.createChannels(this)
        OuiWatchlist.load(this)
        val lists = serviceScope.launch(Dispatchers.IO) {
            // What the first packets are judged by. The app loads these too, but a scan started with it (boot, the car) can be
            // faster: your own whitelisted device would alert, and a maker's match wait for the next WiFi scan.
            runCatching {
                com.rfsentinel.app.data.TrackerMutes.load(this@ScanForegroundService)
                com.rfsentinel.app.data.TrustedNetworks.load(this@ScanForegroundService)
                com.rfsentinel.app.data.TrustRules.load(this@ScanForegroundService)
                VendorDb.load { assets.open(it) }
            }.onFailure { Log.w(TAG, "Lists not loaded before the scan", it) }
            val today = java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0); set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
            }.timeInMillis
            runCatching {
                val db = AppDatabase.getInstance(this@ScanForegroundService)
                val macs = db.knownDeviceDao().familiarFixed(com.rfsentinel.app.detect.FixedRouter.MIN_SESSIONS, today)
                // In chunks: older Androids' SQLite takes at most 999 values in one query.
                com.rfsentinel.app.detect.FixedRouter.load(macs, macs.chunked(500).flatMap { db.detectionDao().spots(it) })
                // The whitelist's mirror fills from the database on its own: until it has what the table holds.
                val mine = db.whitelistDao().list().map { it.mac }
                kotlinx.coroutines.withTimeoutOrNull(LISTS_WAIT_MS) { while (!WhitelistCache.macs().containsAll(mine)) delay(20) }
            }
        }

        pipelineThread = HandlerThread("rf-pipeline").apply { start() }
        pipeline = Handler(pipelineThread.looper)
        // Results queue behind this (each keeps the time it was heard); a slow phone starts without the lists after a while.
        pipeline.post {
            if (kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(LISTS_WAIT_MS) { lists.join() } } == null)
                com.rfsentinel.app.util.HwLogs.phone.log("Whitelist and maker lists still loading after ${LISTS_WAIT_MS / 1000} s: scan goes on without them")
        }
        bleEngine = BleScanEngine(this) { r ->
            val t = System.currentTimeMillis()
            lastBleResultAt = t
            bleResults.incrementAndGet()
            bleWatchdogRestartAt?.let { onRecovered("Bluetooth", it, t); bleWatchdogRestartAt = null; bleSilenceMs = BLE_SILENCE_MS }
            // Another Sentinel's link advert: handled by Sentinel Link, not a device to list.
            if (com.rfsentinel.app.link.PhoneLink.onScanResult(r)) return@BleScanEngine
            pipeline.post { AdvertFactory.fromBle(r)?.let(::processPhone) }
        }
        wifiEngine = WifiScanEngine(this) { results ->
            val t = System.currentTimeMillis()
            lastWifiResultAt = t
            com.rfsentinel.app.ui.LiveWindow.wifiResultAt = t
            wifiWatchdogRestartAt?.let { onRecovered("WiFi", it, t); wifiWatchdogRestartAt = null; wifiSilenceMs = WIFI_SILENCE_MS }
            pipeline.post { results.forEach { r -> AdvertFactory.fromWifi(r)?.let(::processPhone) } }
        }

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RFSentinel::ScanWakeLock")
        wakeLock?.setReferenceCounted(false)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_REFRESH_LOCATION) {
            // A settings refresh must never start a scan by itself.
            if (!isRunning) { stopSelf(); return START_NOT_STICKY }
            updateLocationUpdates()
            return START_STICKY
        }
        if (intent?.action == ACTION_SNAPSHOT) {
            if (!isRunning) { stopSelf(); return START_NOT_STICKY }
            snapshotNow(this) { android.widget.Toast.makeText(applicationContext, it, android.widget.Toast.LENGTH_SHORT).show() }
            return START_STICKY
        }
        if (intent?.action == ACTION_RESCAN) {
            if (!isRunning) { stopSelf(); return START_NOT_STICKY }
            // Android allows 5 Bluetooth starts in 30 s and one here takes two: not again right after the last one.
            if (bleEngine.isScanning() && System.currentTimeMillis() - bleStartedAt >= 30_000L) keepBleFresh(now = true)
            // Taken: the next scan is a full interval away. Refused (Android's limit): the one already planned stays.
            if (wifiPollJob?.isActive == true && wifiEngine.requestScan()) pollWifi(scanned = true)
            if (cellJob?.isActive == true) startCellChecks()
            return START_STICKY
        }
        if (intent?.action == ACTION_REFRESH_LINK) {
            if (!isRunning) { stopSelf(); return START_NOT_STICKY }
            updateLink()
            return START_STICKY
        }
        if (!enterForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (!btStateReceiverRegistered) {
            ContextCompat.registerReceiver(
                this, btStateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            btStateReceiverRegistered = true
        }

        if (!isRunning) {
            if (Prefs.autoRecordTrace(this) && !TripRecorder.isRecording && hasFineLocation()) {
                serviceScope.launch { TripRecorder.start(this@ScanForegroundService); updateLocationOnMain() }
            }
            DeviceRegistry.startSession()
            classified.clear()
            lastGoodGpsAt = 0L
            gpsAt = 0L; gpsAccuracyM = null
            AlertPlayer.preload(this)
            AlertPlayer.startup(this)
            serviceScope.launch { pruneOldData() }
        }

        // Re-evaluated on every start command, so Settings changes apply live - but the scan is only restarted when
        // its settings changed: Android silently stops delivering to an app that starts more than 5 scans in 30 s
        // (each start here is two), and a car start, Android Auto and Record trace can each send a start command.
        applyBle()
        if (wifiWanted()) startWifiPolling() else stopWifiPolling()
        if (ownOn() && Prefs.categoryEnabled(this, Category.DRONE) && NanRemoteId.supported(this) && nearbyWifiAllowed()) {
            if (nanRemoteId == null) nanRemoteId = NanRemoteId(this) { a -> pipeline.post { processPhone(a) } }.also { it.start() }
        } else { nanRemoteId?.stop(); nanRemoteId = null }
        // ESP32 boards on USB (OUI-Spy / GhostESP / Marauder): their reports join the same pipeline.
        com.rfsentinel.app.sdr.Uniden.wants = { n -> com.rfsentinel.app.sdr.Uniden.wanted(n, Prefs.scannerAlerts(this)) }
        com.rfsentinel.app.sdr.Uniden.onCall = { c -> pipeline.post { onScannerCall(c) } }
        com.rfsentinel.app.sdr.Uniden.position = { if (Prefs.scannerPosition(this)) (lastLocation ?: lastFix)?.let { it.latitude to it.longitude } else null }
        com.rfsentinel.app.esp.RadarDetector.onNew = { a -> if (!a.muted) pipeline.post { shareDetector(a) } }
        com.rfsentinel.app.esp.EspBoards.start(this) { list -> pipeline.post { list.forEach(::processEsp) } }
        // A USB WiFi adapter in monitor mode (e.g. AWUS036ACS): access points and client devices.
        com.rfsentinel.app.usb.UsbWifi.onV2x = { list -> pipeline.post { list.forEach { processEsp(it, usbWifi = true) } } }
        com.rfsentinel.app.usb.UsbWifi.start(this) { list -> pipeline.post { list.forEach(::processUsbWifi) } }
        // A USB Bluetooth adapter (dongle or combo adapter), next to the phone's own Bluetooth (Settings › External hardware).
        com.rfsentinel.app.usb.UsbBluetooth.start(this) { list -> pipeline.post { list.forEach(::processUsbBt) } }
        com.rfsentinel.app.usb.DeauthWatch.onAttack = { a -> pipeline.post { onDeauth(a) } }
        com.rfsentinel.app.usb.KarmaWatch.onAttack = { a -> pipeline.post { onKarma(a) } }
        // What the SDR does (Settings > RTL-SDR radio): any mix, in turns.
        val radioOn = Prefs.categoryEnabled(this, Category.RADIO)
        val sdrModes = listOfNotNull(
            com.rfsentinel.app.sdr.SdrRadio.Mode.SWEEP.takeIf { radioOn && Prefs.sdrSweep(this) },
            com.rfsentinel.app.sdr.SdrRadio.Mode.ADSB.takeIf { Prefs.sdrAdsb(this) && Prefs.categoryEnabled(this, Category.AIRCRAFT) },
            com.rfsentinel.app.sdr.SdrRadio.Mode.P25.takeIf { radioOn && Prefs.sdrP25(this) },
            com.rfsentinel.app.sdr.SdrRadio.Mode.PAGER.takeIf { radioOn && Prefs.sdrPager(this) },
            com.rfsentinel.app.sdr.SdrRadio.Mode.TPMS.takeIf { radioOn && Prefs.sdrTpms(this) },
            com.rfsentinel.app.sdr.SdrRadio.Mode.SMARTNET.takeIf { radioOn && Prefs.sdrSmartNet(this) },
            com.rfsentinel.app.sdr.SdrRadio.Mode.UAT.takeIf { Prefs.sdrUat(this) && Prefs.categoryEnabled(this, Category.AIRCRAFT) },
            com.rfsentinel.app.sdr.SdrRadio.Mode.AIS.takeIf { radioOn && Prefs.sdrAis(this) },
            com.rfsentinel.app.sdr.SdrRadio.Mode.AIRBAND.takeIf { radioOn && Prefs.sdrAirband(this) },
            com.rfsentinel.app.sdr.SdrRadio.Mode.WEATHER.takeIf { radioOn && Prefs.sdrWeather(this) },
            com.rfsentinel.app.sdr.SdrRadio.Mode.APRS.takeIf { radioOn && Prefs.sdrAprs(this) },
            com.rfsentinel.app.sdr.SdrRadio.Mode.ACARS.takeIf { radioOn && Prefs.sdrAcars(this) }
        ).toSet()
        com.rfsentinel.app.sdr.SdrRadio.modes = sdrModes
        com.rfsentinel.app.sdr.SdrRadio.turnMs = com.rfsentinel.app.sdr.SdrRadio.Mode.entries.associateWith { Prefs.sdrTurnS(this, it) * 1000L }
        com.rfsentinel.app.sdr.SdrRadio.stayOnActivity = Prefs.sdrStay(this)
        com.rfsentinel.app.sdr.SdrRadio.onP25Call = { tg -> val log = com.rfsentinel.app.sdr.SdrRadio.p25Log; val net = p25Net(log); pipeline.post { onP25Call(tg, log, net) } }
        com.rfsentinel.app.sdr.SdrRadio.p25Inputs = Prefs.p25Inputs(this)
        com.rfsentinel.app.sdr.SdrRadio.p25Record = Prefs.p25Record(this)
        com.rfsentinel.app.sdr.SdrRadio.saveCalls = Prefs.p25SaveCalls(this)
        com.rfsentinel.app.sdr.P25Transcribe.enabled = Prefs.p25Transcribe(this)
        com.rfsentinel.app.sdr.SdrRadio.p25Listen = com.rfsentinel.app.sdr.SdrRadio.Listen.entries[Prefs.p25Listen(this)]
        com.rfsentinel.app.sdr.SdrRadio.voiceSettingsChanged()
        com.rfsentinel.app.sdr.SdrRadio.sweepListen = Prefs.radioListen(this)
        com.rfsentinel.app.sdr.SdrRadio.sweepRecord = Prefs.radioRecord(this)
        com.rfsentinel.app.sdr.SdrRadio.sweepSpeechOnly = Prefs.radioSpeechOnly(this)
        com.rfsentinel.app.sdr.SdrRadio.p25Watched = com.rfsentinel.app.sdr.P25Log.watched(Prefs.p25Talkgroups(this))
        com.rfsentinel.app.sdr.SdrRadio.p25Mute = Prefs.p25Mute(this)
        com.rfsentinel.app.sdr.SdrRadio.p25Priority = Prefs.p25Priority(this)
        com.rfsentinel.app.sdr.SdrRadio.p25Lockout = Prefs.p25Lockout(this)
        com.rfsentinel.app.sdr.SdrRadio.pagerChannel = Prefs.pagerChannel(this)
        com.rfsentinel.app.sdr.SdrRadio.onPagerPage = { page -> pipeline.post { onPagerPage(page) } }
        com.rfsentinel.app.sdr.SdrRadio.onP25Input = { call, hz, snr -> val net = p25Net(); pipeline.post { onP25Input(call, hz, snr, net) } }
        com.rfsentinel.app.sdr.SdrRadio.onP25Nearby = { msg, snr, tg -> val net = p25Net(); pipeline.post { onP25Nearby(msg, snr, tg, net) } }
        com.rfsentinel.app.sdr.SdrRadio.onRadioPosition = { p -> pipeline.post { onRadioPosition(p) } }
        com.rfsentinel.app.sdr.SdrRadio.onShip = { s -> pipeline.post { onShip(s) } }
        com.rfsentinel.app.sdr.SdrRadio.onWeather = { a -> pipeline.post { onWeather(a) } }
        com.rfsentinel.app.sdr.SdrRadio.onAprs = { p -> pipeline.post { onAprs(p) } }
        com.rfsentinel.app.sdr.SdrRadio.aprsHz = com.rfsentinel.app.sdr.Aprs.frequency(
            com.rfsentinel.app.oui.OuiWatchlist.getEnabledPresets(this), java.util.Locale.getDefault().country)
        com.rfsentinel.app.sdr.SdrRadio.acarsHz = com.rfsentinel.app.sdr.Acars.channels(
            com.rfsentinel.app.oui.OuiWatchlist.getEnabledPresets(this), java.util.Locale.getDefault().country)
        com.rfsentinel.app.sdr.SdrRadio.onTpms = { r -> pipeline.post { onTpms(r) } }
        com.rfsentinel.app.sdr.SdrRadio.onSubGhz = { m -> pipeline.post { onSubGhz(m) } }
        com.rfsentinel.app.sdr.SdrRadio.onJammer = { mhz, db -> pipeline.post { onJammer(mhz, db) } }
        com.rfsentinel.app.sdr.RawSignatures.onFound = { f -> com.rfsentinel.app.util.PreemptionLog.raw(f); pipeline.post { onRawSignal(f) } }
        com.rfsentinel.app.esp.CellScan.listener = { cells -> pipeline.post {
            CellTowerStore.record(this, cells, lastFix, live = false)
            cellScanWatch.check(cells).forEach(::onCellAnomaly)
        } }
        com.rfsentinel.app.usb.UsbWifi.linkShare = linkShare@{
            val link = com.rfsentinel.app.link.LinkStore
            if (!Prefs.linkWifiShare(this) || !sharing() || !link.hasGroup(this)) return@linkShare null
            val now = System.currentTimeMillis()
            val me = link.myId(this)
            val peers = LinkHardware.remote.filter { (id, r) ->
                id != me && now - r.heardAt < WIFI_SHARE_FRESH_MS &&
                    r.items.any { it.kind == LinkHardware.Kind.WIFI && it.state == com.rfsentinel.app.ui.StatusPanel.State.LIVE }
            }.mapValues { (_, r) -> r.items.first { it.kind == LinkHardware.Kind.WIFI }.wide }
            com.rfsentinel.app.usb.UsbWifi.LinkShare(me, peers)
        }
        com.rfsentinel.app.sdr.SdrRadio.location = { (lastLocation ?: lastFix)?.let { it.latitude to it.longitude } }
        com.rfsentinel.app.sdr.SdrRadio.onAircraft = { planes, unlocated ->
            if (onlineWatch.localAircraft(planes, unlocated)) com.rfsentinel.app.sdr.SdrRadio.activity(com.rfsentinel.app.sdr.SdrRadio.mode ?: com.rfsentinel.app.sdr.SdrRadio.Mode.ADSB)
        }
        if (sdrModes.isNotEmpty() || radioOn) {
            // Settings > RTL-SDR radio: bands, excluded ranges, watched frequencies, sensitivity (re-read on every refresh).
            com.rfsentinel.app.sdr.SdrRadio.config = com.rfsentinel.app.sdr.RadioSettings.config(this)
            com.rfsentinel.app.sdr.FreqNames.load(this)
            com.rfsentinel.app.sdr.SdrRadio.start(this) { e -> pipeline.post { onRadio(e) } }
        }
        else com.rfsentinel.app.sdr.SdrRadio.stop(this)
        // OUI-SPY boards paired over Bluetooth (App-Controlled firmware).
        val ouiSpy = Prefs.ouiSpyBoards(this)
        if (ouiSpy.isNotEmpty()) {
            // On the main thread, like every other start / stop of the phone's scan.
            com.rfsentinel.app.esp.OuiSpyBle.onLiveChanged = { locatingHandler.post { if (isRunning) applyBle() } }
            com.rfsentinel.app.esp.OuiSpyBle.start(this, ouiSpy, Prefs.ouiSpyRelayAll(this), Prefs.ouiSpyEngines(this)) { list ->
                pipeline.post { list.forEach(::processEsp) }
            }
        } else com.rfsentinel.app.esp.OuiSpyBle.stop()
        // A board running RFS-32 firmware relays the WiFi and Bluetooth it hears (SentinelBoard), over Bluetooth
        // (MeshBle) or USB (EspBoards).
        com.rfsentinel.app.esp.SentinelBoard.onWifi = { list -> pipeline.post { list.forEach { processUsbWifi(it, board = true) } } }
        com.rfsentinel.app.esp.SentinelBoard.onV2x = { list -> pipeline.post { list.forEach(::processEsp) } }
        com.rfsentinel.app.esp.SentinelBoard.onBle = { r -> pipeline.post { processUsbBt(r, board = true) } }
        com.rfsentinel.app.esp.RadarDetector.start(this)
        if (Prefs.watchApp(this)) com.rfsentinel.app.link.WatchLink.start(this)
        updateLink()
        updateLocationUpdates()
        startHousekeeping()
        startCellChecks()
        startGnssChecks()
        onlineWatch.sync()
        startBubble()
        startRadarBeep()
        startDirection()

        isRunning = true
        refreshTile()
        StatusWidget.updateAll(this)
        return START_STICKY
    }

    /**
     * Promotes the service to the foreground. The `location` type is what lets
     * WiFi scan results (and GPS tagging / follower detection) keep working in
     * the background, but Android only allows it when location permission is
     * granted AND the start came from a foreground context. When started from
     * boot it can be refused, so fall back to `connectedDevice` alone.
     */
    private fun enterForeground(): Boolean {
        val notification = NotificationHelper.buildServiceNotification(this, "Listening for nearby devices...")
        val hasLocation = hasFineLocation()
        val types = mutableListOf<Int>()
        if (hasLocation) {
            types += ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        }
        types += ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE

        for (type in types) {
            try {
                ServiceCompat.startForeground(this, NotificationHelper.SERVICE_NOTIFICATION_ID, notification, type)
                onForegroundType(type and ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION != 0, hasLocation)
                return true
            } catch (e: Exception) {
                // SecurityException / ForegroundServiceStartNotAllowedException / InvalidForegroundServiceTypeException
                Log.w(TAG, "startForeground refused for type $type", e)
            }
        }
        return false
    }

    /** Whether the service runs with the `location` type; null before its first start. */
    private var fgsLocation: Boolean? = null

    /**
     * Without the `location` type (a start from boot or the car, location not allowed all the time) Bluetooth scans
     * register but deliver nothing, and WiFi results are empty. Logged, so the cause shows in the phone log. Once the
     * type comes (the app opened), scans registered before it stay empty until registered again: restarted at once,
     * with the watchdog's backoff from the empty spell cleared.
     */
    private fun onForegroundType(location: Boolean, permitted: Boolean) {
        if (!location && fgsLocation != false) com.rfsentinel.app.util.HwLogs.phone.log(
            if (permitted) "Started without location access (from the background, location not allowed all the time): " +
                "Bluetooth and WiFi find nothing until the app is opened"
            else "Started without location permission: Bluetooth and WiFi find nothing")
        if (location && fgsLocation == false) {
            com.rfsentinel.app.util.HwLogs.phone.log("Location access now allowed: Bluetooth and WiFi scans restarted")
            bleStartedWith = "" // applyBle() restarts the scan; WiFi polling restarts on every start command
            bleSilenceMs = BLE_SILENCE_MS; wifiSilenceMs = WIFI_SILENCE_MS
            bleWatchdogRestartAt = null; wifiWatchdogRestartAt = null
        }
        fgsLocation = location
        blind = !location && permitted
    }

    private var regainAt = 0L

    /**
     * The scan runs without location access and the app is open: only a new start command from here gives the service the
     * `location` type ([onForegroundType]). Without it the phone hears devices while the app shows and goes deaf again
     * as soon as you switch to the maps.
     */
    @VisibleForTesting
    internal fun regainLocation(now: Long) {
        if (fgsLocation != false || !RFSentinelApp.inForeground || !hasFineLocation() || now - regainAt < REGAIN_GAP_MS) return
        regainAt = now
        runCatching { start(this) }.onFailure { Log.w(TAG, "Couldn't restart with location access", it) }
    }

    /** For the scan notification: the phone's own scans hear nothing (see [onForegroundType]), which looks the same as a quiet road. */
    private fun blindNote(): String? = blindNote(fgsLocation, hasFineLocation(),
        (bleWanted() && lastBleResultAt >= bleStartedAt) || (wifiWanted() && lastWifiResultAt >= wifiStartedAt), bleWanted() || wifiWanted())

    private fun hasFineLocation() = ContextCompat.checkSelfPermission(
        this, Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED

    /**
     * Where you are now: the last fix moved on by your speed and course for the second or two
     * since it came, so readings taken between fixes aren't placed behind you.
     */
    private fun placeNow(l: Location, now: Long): DeviceRegistry.GeoSample {
        val ageS = (android.os.SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos) / 1e9
        val (lat, lon) = if (l.hasSpeed() && l.hasBearing())
            com.rfsentinel.app.detect.Locator.ahead(l.latitude, l.longitude, l.speed.toDouble(), l.bearing.toDouble(), ageS)
        else l.latitude to l.longitude
        return DeviceRegistry.GeoSample(now, lat, lon)
    }

    /**
     * A flagged device ([mac]) was heard: keep precise, fast GPS on for a while so it can be pinpointed, and show
     * its live read on the map ([com.rfsentinel.app.ui.LiveRead]).
     */
    private fun noteLocating(mac: String) {
        val now = System.currentTimeMillis()
        if (Prefs.pinpointAlertsOnly(this) && now - (lastAlerted[mac] ?: 0L) > LOCATING_HOLD_MS) return
        val was = now < locatingUntil
        locatingUntil = now + LOCATING_HOLD_MS
        // Called for every packet of a flagged device: only the switch-on does the setting / permission checks.
        if (!was) {
            pinpointing = Prefs.pinpointFlagged(this) && hasFineLocation()
            if (pinpointing) {
                updateLocationOnMain()
                locatingHandler.removeCallbacks(locatingCheck)
                locatingHandler.postDelayed(locatingCheck, LOCATING_HOLD_MS + 1_000)
            }
        }
        if (pinpointing) com.rfsentinel.app.ui.LiveRead.pinpoint(mac, now, locatingUntil)
    }

    /** A fix good enough to pin a device on the map: under 30 s old and within ~50 m. */
    private fun usableForPlacing(l: Location): Boolean {
        val ageMs = (android.os.SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos) / 1_000_000
        return ageMs in 0..PLACING_MAX_AGE_MS && (!l.hasAccuracy() || l.accuracy <= PLACING_MAX_ACCURACY_M)
    }

    // ---- Scanning -----------------------------------------------------------

    // Exact addresses only: a name rule can be 17 characters long too.
    private fun bleWatched() = OuiWatchlist.allEntries().filter { it.isCustom && com.rfsentinel.app.util.MacUtil.isValidMac(it.prefix) }.map { it.prefix }
    private fun bleSettingsKey() = "${bleMode()}|${bleEased()}|${bleWatched()}|${Prefs.blePassive(this)}|${Prefs.bleScreenOffAll(this)}"

    /** Settings › Ease off for Bluetooth audio, with headphones, a car or a speaker connected. Wireless Android Auto needs it too. */
    private fun bleEased(): Boolean {
        if (!Prefs.bleEaseForAudio(this)) return false
        val am = getSystemService(AUDIO_SERVICE) as? android.media.AudioManager ?: return false
        val bt = setOf(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            android.media.AudioDeviceInfo.TYPE_HEARING_AID, android.media.AudioDeviceInfo.TYPE_BLE_HEADSET,
            android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER, android.media.AudioDeviceInfo.TYPE_BLE_BROADCAST)
        return am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).any { it.type in bt }
    }

    /** Maximum drops to Balanced while eased; Balanced and Battery saver stay as they are. */
    private fun bleMode(): Int = Prefs.bleScanMode(this).let {
        if (it == android.bluetooth.le.ScanSettings.SCAN_MODE_LOW_LATENCY && bleEased()) android.bluetooth.le.ScanSettings.SCAN_MODE_BALANCED else it
    }

    /** Long range (LE Coded) left to a USB Bluetooth adapter that hears it: the phone's whole scan goes to ordinary Bluetooth. */
    private fun bleOnlyOrdinary() = bleEased() || com.rfsentinel.app.usb.UsbBluetooth.hearsCoded

    /** Bluetooth audio coming and going re-checks the scan (restarted only when easing changes it). */
    private val audioDevices = object : android.media.AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out android.media.AudioDeviceInfo>) { if (isRunning) applyBle() }
        override fun onAudioDevicesRemoved(removed: Array<out android.media.AudioDeviceInfo>) { if (isRunning) applyBle() }
    }
    private var audioDevicesWatched = false
    /** [bleSettingsKey] of the running scan. */
    private var bleStartedWith = ""

    /**
     * The phone's Bluetooth scan on or off as Settings say. With "Phone Bluetooth scan with OUI-SPY" off it pauses
     * while the OUI-SPY board is live (the board hears farther) and comes back as soon as the board drops out.
     */
    // Sentinel Link's "Show only the other Sentinels" turns the phone's own scans off without touching Settings.
    private fun ownOn() = !com.rfsentinel.app.link.LinkStore.ownSensorsOff(this)
    private fun bleWanted() = Prefs.bleEnabled(this) && ownOn()
    private fun wifiWanted() = Prefs.wifiEnabled(this) && ownOn()
    // ...and makes it send nothing either, so its own node's LoRa neighbours and plugged-in hardware stay off the others' lists.
    private fun sharing() = ownOn()

    private fun applyBle() {
        val toBoard = !Prefs.ouiSpyPhoneBle(this) && Prefs.ouiSpyBoards(this).isNotEmpty() && com.rfsentinel.app.esp.OuiSpyBle.live
        if (Prefs.bleEaseForAudio(this) != audioDevicesWatched) {
            val am = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
            if (audioDevicesWatched) am.unregisterAudioDeviceCallback(audioDevices)
            else am.registerAudioDeviceCallback(audioDevices, android.os.Handler(Looper.getMainLooper()))
            audioDevicesWatched = !audioDevicesWatched
        }
        if (bleWanted() && !toBoard) {
            if (!bleEngine.isScanning() || bleSettingsKey() != bleStartedWith) { bleEngine.stop(); startBle() }
        } else stopBle()
    }

    private fun startBle() {
        if (!serviceScope.isActive) return // a watchdog restart posted just before the scan stopped
        bleStartedAt = System.currentTimeMillis()
        bleStartedWith = bleSettingsKey()
        bleEngine.start(bleMode(), bleWatched(), bleOnlyOrdinary())
        keepBleFresh()
    }

    /** Starts the Bluetooth scan over from time to time, the first time right [now] when asked. */
    private fun keepBleFresh(now: Boolean = false) {
        val watched = bleWatched()
        bleRestartJob?.cancel()
        bleRestartJob = serviceScope.launch {
            var wait = !now
            while (isActive) {
                if (wait) delay(bleRestartIntervalMs())
                wait = true
                bleEngine.stop(forget = false)
                delay(1_000)
                bleStartedAt = System.currentTimeMillis()
                bleEngine.start(bleMode(), watched, bleOnlyOrdinary())
            }
        }
    }

    private fun stopBle() {
        bleRestartJob?.cancel()
        bleEngine.stop()
    }

    private fun startWifiPolling() {
        if (!serviceScope.isActive) return
        wifiStartedAt = System.currentTimeMillis()
        wifiEngine.start()
        pollWifi()
    }

    /** Asks for a WiFi scan at every interval; [scanned]: the first one was just asked for. */
    private fun pollWifi(scanned: Boolean = false) {
        wifiPollJob?.cancel()
        wifiPollJob = serviceScope.launch {
            var ask = !scanned
            while (isActive) {
                holdAwake()
                val interval = WifiScanEngine.pollMs(Prefs.scanIntervalMs(this@ScanForegroundService),
                    Prefs.wifiScanThrottled(this@ScanForegroundService))
                com.rfsentinel.app.ui.LiveWindow.wifiScanMs = interval
                com.rfsentinel.app.ui.LiveWindow.usbQuickClear = Prefs.usbQuickClear(this@ScanForegroundService)
                com.rfsentinel.app.ui.LiveWindow.wifiScanAt = System.currentTimeMillis()
                if (ask) wifiEngine.requestScan()
                ask = true
                delay(interval)
            }
        }
    }

    /** Wi-Fi Aware needs location, and the nearby-WiFi permission from Android 13. */
    private fun nearbyWifiAllowed() = hasFineLocation() && (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(this, android.Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED)

    private fun stopWifiPolling() {
        wifiPollJob?.cancel()
        wifiEngine.stop()
    }

    /**
     * Location is needed for GPS tagging, follower alerts, trace recording and
     * known-camera warnings. While recording or watching for cameras, GPS fixes
     * come every ~3 s / 5 m; otherwise balanced fixes every ~20 s / 25 m to save battery.
     * While a flagged device is in range (pinpointing on), and all the time you drive with directions on, every second:
     * your place, speed and course are what a hit's direction is worked out from ([Direction]).
     */
    @SuppressLint("MissingPermission") // checked by hasFineLocation()
    fun updateLocationUpdates() {
        if (!serviceScope.isActive) return // posted just before the scan stopped: GPS would stay on for good
        val now = System.currentTimeMillis()
        val locating = Prefs.pinpointFlagged(this) && now < locatingUntil || Direction.enabled && (directionGps || now < drivingUntil)
        val wanted = hasFineLocation() &&
            (Direction.enabled || Prefs.gpsTaggingEnabled(this) || Prefs.followerAlerts(this) || TripRecorder.isRecording || knownAlprActive() ||
                mapVisible || onlineActive() || locating)
        // Frequent fixes while recording a trace or watching for known cameras
        // (at highway speed a 20 s interval could skip right past one).
        val fast = TripRecorder.isRecording || knownAlprActive() || mapVisible || locating
        val mode = when { locating -> 2; fast -> 1; else -> 0 }
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        if (locationListening && (!wanted || mode != locationMode)) {
            stopLocationUpdates(lm)
        }
        if (wanted && !locationListening) {
            locationMode = mode
            val fused = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && lm.hasProvider(LocationManager.FUSED_PROVIDER)
            if (fused) {
                requestFixes(lm, listOf(LocationManager.FUSED_PROVIDER), locationListener)
                when {
                    backstopOn -> requestFixes(lm, rawProviders(lm), backstopListener)
                    // The first fused fix can take a while on a balanced, 20 s request.
                    !fusedEverFixed -> locatingHandler.postDelayed(backstopCheck, if (fast) FUSED_SILENT_FAST_MS else FUSED_SILENT_MS)
                }
            } else requestFixes(lm, rawProviders(lm), locationListener)
            requestDotFixes(lm)
            locationListening = true
        }
    }

    private fun rawProviders(lm: LocationManager) =
        listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).filter { lm.isProviderEnabled(it) }

    @SuppressLint("MissingPermission") // only called from updateLocationUpdates(), which checks it
    private fun requestFixes(lm: LocationManager, providers: List<String>, listener: LocationListenerCompat) {
        val locating = locationMode == 2
        val fast = locationMode >= 1
        val intervalMs = if (locating) 1_000L else 3_000L
        providers.forEach { p ->
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    // Fused location defaults to "balanced" (often WiFi/cell, ~100 m, and
                    // paused while it thinks you're stationary): too coarse to warn about a
                    // camera a few hundred metres ahead. Fast mode asks for real GPS.
                    val request = android.location.LocationRequest.Builder(if (fast) intervalMs else 20_000L)
                        .setQuality(
                            if (fast) android.location.LocationRequest.QUALITY_HIGH_ACCURACY
                            else android.location.LocationRequest.QUALITY_BALANCED_POWER_ACCURACY
                        )
                        .setMinUpdateDistanceMeters(if (locating) 0f else if (fast) 5f else 25f)
                        .build()
                    lm.requestLocationUpdates(p, request, mainExecutor, listener)
                } else if (fast) lm.requestLocationUpdates(p, intervalMs, if (locating) 0f else 5f, listener, Looper.getMainLooper())
                else lm.requestLocationUpdates(p, 20_000L, 25f, listener, Looper.getMainLooper())
                lm.getLastKnownLocation(p)?.let { if (lastLocation == null) lastLocation = it }
            } catch (e: Exception) {
                Log.w(TAG, "Location provider $p unavailable", e)
            }
        }
    }

    /** No fused fix yet: GPS and network join in (fused stays on, and takes over at its first fix). */
    private fun engageBackstop() {
        if (!locationListening || fusedEverFixed || backstopOn || !hasFineLocation()) return
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        val raw = rawProviders(lm)
        if (raw.isEmpty()) { Log.w(TAG, "No fused fix yet, and GPS and network location are both off: nothing to fall back on"); return }
        Log.i(TAG, "No fused fix yet: raw ${raw.joinToString("+")} location on as a backstop")
        backstopOn = true
        requestFixes(lm, raw, backstopListener)
    }

    /**
     * Every fix the phone computes, with no distance filter: the requests above skip fixes until you move 5-25 m,
     * so standing still would leave the GPS dot red. Only refreshes the dot; the scan still uses [onFix].
     */
    private val dotListener = LocationListenerCompat {
        if (!it.hasAccuracy()) return@LocationListenerCompat
        if (it.provider == LocationManager.NETWORK_PROVIDER && System.currentTimeMillis() - lastRawGpsAt < RAW_GPS_PREFERRED_MS) return@LocationListenerCompat
        gpsAt = System.currentTimeMillis(); gpsAccuracyM = it.accuracy
    }

    @SuppressLint("MissingPermission") // only called from updateLocationUpdates(), which checks it
    private fun requestDotFixes(lm: LocationManager) {
        gpsStaleMs = if (locationMode >= 1) 10_000L else 60_000L
        if (!lm.allProviders.contains(LocationManager.PASSIVE_PROVIDER)) return
        runCatching { lm.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, 1_000L, 0f, dotListener, Looper.getMainLooper()) }
            .onFailure { Log.w(TAG, "Passive location unavailable", it) }
    }

    private fun stopLocationUpdates(lm: LocationManager) {
        locatingHandler.removeCallbacks(backstopCheck)
        runCatching { lm.removeUpdates(dotListener) }
        runCatching { lm.removeUpdates(locationListener) }
        runCatching { lm.removeUpdates(backstopListener) } // backstopOn stays: re-requested with the next mode
        locationListening = false
    }

    /** [mac]'s Watch this place match while it's fresh: at most one alert ([PLACE_HIT_MS], or the alert repeat time if shorter). */
    private fun placeHit(mac: String, now: Long): Hit? {
        if (placeHits.isEmpty()) return null
        val (at, hit) = placeHits[mac] ?: return null
        if (now - at < minOf(PLACE_HIT_MS, Prefs.dedupeWindowMs(this))) return hit
        placeHits.remove(mac)
        return null
    }

    // ---- Pipeline -------------------------------------------------------------

    /** Something the phone's own Bluetooth or Wi-Fi chip heard. */
    private fun processPhone(a: Advert) {
        com.rfsentinel.app.esp.HeardBy.phone.mark(a.mac)
        if (sharing()) linkOutbox?.add(LinkCodec.Sighting(LinkCodec.KIND_PHONE, a, hits = listOfNotNull(placeHit(a.mac, a.timestamp))))
        process(a, heard = if (a.isBle) Direction.Heard.BLUETOOTH else Direction.Heard.PHONE_WIFI)
    }

    /**
     * @param via the linked Sentinel that heard it (Sentinel Link), with [peerAt] where that Sentinel was;
     * null for what this phone and its hardware heard. [quiet]: listed and logged, no alert (Sentinel Link screen).
     * [heard]: this phone's radio that heard it, for the ones a direction can be worked out from ([Direction]).
     */
    @VisibleForTesting
    internal fun process(a: Advert, reportedRemoteId: RemoteId.Info? = null, broadcast: DeviceRegistry.GeoSample? = null,
                        via: String? = null, peerAt: Location? = null, toMesh: Boolean = via == null, quiet: Boolean = false,
                         heard: Direction.Heard? = null) {
        val now = a.timestamp
        val mac = a.mac
        if (OuiWatchlist.version != watchlistVersion) recheckWatchlist(now)
        if (a.isWifi) com.rfsentinel.app.data.TrustedNetworks.onSeen(mac, a.name) // before anything asks whether it's whitelisted

        // Remote ID messages arrive one type at a time; merge every packet.
        var remoteId: RemoteId.Info? = reportedRemoteId
        if (a.isBle) {
            a.serviceData[Advert.uuid16(0xFFFA)]?.let { remoteId = RemoteId.decodeBle(it, DeviceRegistry.remoteIdOf(mac)) }
        } else {
            a.wifi?.infoElements?.firstOrNull { it.first == 221 && RemoteId.isWifiIe(it.second) }
                ?.let { remoteId = RemoteId.decodeWifiIe(it.second, DeviceRegistry.remoteIdOf(mac)) }
        }

        // Every tracker advert counts toward a fake-tracker flood (HackerWatch).
        if (a.isBle) com.rfsentinel.app.detect.HackerWatch.tagFlood(a, now)?.let { onTagFlood(it) }
        // A Find My tag hopping addresses while it travels with you (FindMyChain).
        if (a.isBle && via == null) com.rfsentinel.app.detect.FindMyChain.status(a)?.let { st ->
            lastLocation?.takeIf { usableForPlacing(it) }?.let { l ->
                findMyChain.heard(mac, st, a.rssi, now, l.latitude, l.longitude)?.let { onFindMyClone(it, a) }
            }
        }

        val prev = classified[mac]
        // A newly heard address counts toward a Bluetooth spam flood (HackerWatch).
        val spam = if (prev == null) com.rfsentinel.app.detect.HackerWatch.bleSpam(a, now) else null
        // No strong match yet and this packet says something its last ones didn't (its name came late): looked at now, not
        // in 2 s, which a passing car may not leave, and when another kind of packet may be the one looked at.
        val news = prev != null && prev.hits.firstOrNull()?.tier != com.rfsentinel.app.detect.Tier.STRONG && prev.contents.isNew(a)
        val c = if (prev == null || news || now - prev.time >= CLASSIFY_INTERVAL_MS) {
            classify(a, now, listOfNotNull(spam, com.rfsentinel.app.detect.HackerWatch.evilTwin(a)), prev)
                .also { it.contents.isNew(a); classified[mac] = it }
        } else {
            prev
        }
        // Whitelist rules (Ignore all like this...) look at its matches: before anything asks whether it's whitelisted.
        if (com.rfsentinel.app.data.TrustRules.rules.isNotEmpty())
            com.rfsentinel.app.data.TrustRules.onSeen(com.rfsentinel.app.data.TrustRules.factsOf(mac, a.name, c.vendor, c.hits, a))

        // Place devices only with a fresh, precise fix: a stale or WiFi/cell-based one
        // (often 100 m+ off) would put the dot far from where the device really was.
        val lora = com.rfsentinel.app.esp.isLoRaNode(mac, a.name)
        // A LoRa node can be kilometres away: never placed where this phone (or the Sentinel that heard it) was.
        val loc = if (lora) null else if (via != null) peerAt else lastLocation?.takeIf { usableForPlacing(it) }
        // Heard by another Sentinel: placed where that Sentinel was.
        val geo = if (via != null) loc?.let { DeviceRegistry.GeoSample(now, it.latitude, it.longitude) } else loc?.let { placeNow(it, now) }
        val here = lastLocation?.let { DeviceRegistry.GeoSample(now, it.latitude, it.longitude) }
        val isFirst = DeviceRegistry.report(a, c.hits, c.identity, c.vendor, remoteId, geo, now, broadcast, here, lora, via != null)
        if (isFirst) { carryAlert(mac, now); serviceScope.launch { loadHistory(mac) } }
        // Over the mesh too (Meshtastic node): not the user's own whitelisted devices.
        if (toMesh && sharing() && !WhitelistCache.contains(mac)) { val tick = SystemClock.elapsedRealtime(); meshOutbox?.add(a, c.hits, tick); mqttOutbox?.add(a, c.hits, tick) }
        if (TripRecorder.isRecording) {
            TripRecorder.onDevice(
                mac, a.rssi, a.source.name,
                if (WhitelistCache.contains(mac)) null else c.hits.firstOrNull(),
                a.name, c.vendor, c.identity.type, loc, now,
                com.rfsentinel.app.usb.ProbeIntel.of(mac)?.probed.orEmpty(),
                a.wifi?.takeUnless { it.client }?.let { "${it.frequencyMhz}|${it.capabilities}" }
            )
        }

        if (via == null) remoteId?.let { info -> if (loc != null) maybeAlertDroneOverhead(a, info, loc, now) }
        if (via == null && loc != null) vehicleHeard(mac, DeviceRegistry.linkedFrom(mac), now, loc.latitude, loc.longitude)

        val best = c.hits.firstOrNull() ?: return
        // Ignored trackers (their address changes, so they can't be whitelisted); this is
        // also where an ignored "it's mine" tag carries its mute over to a new address.
        // Any tracker match counts, not just the top one.
        val trackerHit = c.hits.firstOrNull { it.category == Category.TRACKER }
        if (trackerHit != null && com.rfsentinel.app.data.TrackerMutes.onSeen(
                this, mac, trackerHit.label, a.rssi, now, DeviceRegistry.linkedFrom(mac))
        ) return
        if (WhitelistCache.contains(mac)) return
        // Where it's heard from: this phone, or the linked Sentinel that heard it.
        val from = if (via != null) peerAt else lastLocation
        // A shop's router or printer you pass every day, near its usual spot, or a router on open or branch-router WiFi: listed and logged, no alert.
        val shop = com.rfsentinel.app.detect.FixedRouter.quiet(mac, c.hits, a.name, a.wifi?.capabilities, from?.latitude, from?.longitude)
        if (!shop) { noteLocating(mac); if (heard != null) followDirection(a, c.hits, heard) }

        maybeLog(a, c.hits, c.vendor, loc, now, via, shop)
        if (!quiet && !shop) maybeAlert(a, best, c.hits, now, via)
        if (!quiet) radarHeard(mac, a.rssi)
        // Following is about this phone: a device near another Sentinel isn't following it. New at the watched place isn't either:
        // back home with a phone that was in the car, every address of it would "follow you".
        if (via != null || c.hits.all { it.listOnly || PlaceWatch.isMatch(it) }) return

        val trackerPaused = best.category == Category.TRACKER && now < Prefs.trackerFollowPausedUntil(this)
        val followMs = Prefs.followMinMinutes(this) * 60_000L
        val followM = Prefs.followMinMeters(this).toDouble()
        // Followers that stay in range, and ones that keep turning up at places along your way.
        if (loc != null && !best.listOnly) placeFollow.heard(mac, DeviceRegistry.linkedFrom(mac), now, loc.latitude, loc.longitude)
        // A tag that can't say it's with its owner (Tile, SmartTag, Chipolo...) and never leaves a phone's
        // side is that phone owner's, like an AirTag near its iPhone: no follow alert while that holds.
        val withOwner = loc != null && best.category == Category.TRACKER && !SignatureEngine.reportsOwnerState(best) &&
            ownerPhone(mac, now) != null
        val may = Prefs.followerAlerts(this) && !trackerPaused && !best.listOnly && !withOwner
        val found = may && loc != null &&
            (DeviceRegistry.checkFollowing(mac, followMs, followM).also { if (it) placeFollow.alertedNow(mac, now) } ||
                placeFollow.follower(mac, now, followMs, followM).also { if (it) DeviceRegistry.markFollowing(mac) })
        if (found) followMuted += mac
        if (may && mac in followMuted && !com.rfsentinel.app.data.AlertMutes.isMuted(this, mac, now)) {
            followMuted -= mac
            if (!found && DeviceRegistry.get(mac)?.following != true) return // left and came back since
            val off = alertsOff(best.category, mac, c.hits)
            AlertPlayer.play(this, best.tier, com.rfsentinel.app.util.Spoken.device(this, best, following = true), following = true, off = off)
            NotificationHelper.sendAlert(this, mac, best, a.rssi, following = true, banner = AlertKind.BANNER !in off)
        }
    }

    /** [DeviceRegistry.ownerPhone] per tracker, rechecked every [OWNER_CHECK_MS]. */
    private val ownerChecks = HashMap<String, Pair<Long, String?>>()

    private fun ownerPhone(mac: String, now: Long): String? = synchronized(ownerChecks) {
        ownerChecks[mac]?.takeIf { now - it.first < OWNER_CHECK_MS }?.let { return it.second }
        if (ownerChecks.size > 200) ownerChecks.entries.removeIf { now - it.value.first >= OWNER_CHECK_MS }
        DeviceRegistry.ownerPhone(mac).also { ownerChecks[mac] = now to it }
    }

    /** Matches an ESP32 board reported, kept a few minutes so re-classification keeps them. */
    private val espHits = HashMap<String, Pair<Long, List<Hit>>>()

    /** Watchlist matches from what external hardware heard in a device's frames, kept like [espHits]. */
    private val probeHits = HashMap<String, Pair<Long, List<Hit>>>()

    /**
     * What a USB adapter or a Marauder board heard from [mac] beyond its address: the
     * network names it asked for (kept in the requested-networks list when that's on),
     * its WPS maker / model / name and its probe fingerprint. All checked against the watchlist.
     */
    private fun noteProbes(mac: String, ssids: List<String>, rssi: Int, now: Long,
                           wps: com.rfsentinel.app.usb.ProbeIntel.Wps? = null, fingerprint: String? = null, hidden: Boolean = false,
                           skeleton: Long? = null, traits: String? = null, previous: String? = null) {
        com.rfsentinel.app.usb.ProbeIntel.note(mac, wps, fingerprint, ssids, hidden, skeleton, traits, previous)
        // Kept in the requested-networks list when that's on, and always while a trace records.
        // Where it was asked for: this phone's position, when the fix is fresh and good enough to place devices.
        val at = lastFix?.takeIf { usableForPlacing(it) }
            ?.let { it.latitude to it.longitude }
        com.rfsentinel.app.data.ProbeLog.record(this, mac, ssids, rssi, now, force = TripRecorder.isRecording,
            wps = wps, fingerprint = fingerprint, at = at, traits = traits, previous = previous)
        val hits = OuiWatchlist.probeHits(ssids) + OuiWatchlist.fingerprintHits(fingerprint) + OuiWatchlist.wpsHits(wps) +
            OuiWatchlist.fingerprintHits(skeleton?.let { com.rfsentinel.app.usb.ProbeIntel.shapeKey(it) }) +
            OuiWatchlist.fingerprintHits(wps?.uuid?.let { com.rfsentinel.app.usb.ProbeIntel.uuidKey(it) }) +
            listOfNotNull(com.rfsentinel.app.detect.VehicleRouter.seeking(mac, ssids))
        if (hits.isEmpty()) return
        val before = probeHits[mac]
        probeHits[mac] = now to hits
        if (before == null || before.second != hits || now - before.first >= ESP_HIT_TTL_MS) classified.remove(mac)
    }

    /** One device a USB WiFi adapter heard, or a mesh radio's RFS-32 firmware relayed ([board]). */
    private fun processUsbWifi(m: com.rfsentinel.app.usb.MonitorSighting, board: Boolean = false) {
        val now = System.currentTimeMillis()
        val mac = com.rfsentinel.app.util.MacUtil.normalize(m.mac)
        (if (board) com.rfsentinel.app.esp.HeardBy.esp else com.rfsentinel.app.esp.HeardBy.usb).mark(mac, now)
        if (!m.levelOnly) noteProbes(mac, m.probedSsids, m.rssi, now, m.wps, m.fingerprint, m.hiddenNetwork, m.probeSkeleton, m.probeTraits,
            m.previousMac?.let { com.rfsentinel.app.util.MacUtil.normalize(it) })
        val a = Advert(
            // A client has no network name; its WPS device name or model says what it is.
            mac = mac, source = Advert.Source.WIFI, rssi = m.rssi, name = m.ssid ?: m.wps?.label,
            addressType = com.rfsentinel.app.detect.AddressType.ofWifi(mac),
            wifi = Advert.WifiInfo(m.frequencyMhz, m.capabilities, m.standard, m.infoElements, client = !m.isAccessPoint,
                wildcardProbe = m.wildcardProbe, flockProbeIe = m.flockProbeIe, probeSkeleton = m.probeSkeleton,
                probeRun = m.probeRun,
                bssid = m.bssid?.takeIf { !m.isAccessPoint }?.let { com.rfsentinel.app.util.MacUtil.normalize(it) }?.takeIf { it != mac },
                upSince = m.upSince, dataBytes = m.dataBytes),
            timestamp = now
        )
        if (sharing()) linkOutbox?.add(LinkCodec.Sighting(if (board) LinkCodec.KIND_ESP else LinkCodec.KIND_USB, a, hits = listOfNotNull(placeHit(mac, now)),
            probed = m.probedSsids, fingerprint = m.fingerprint, hidden = m.hiddenNetwork))
        process(a, null, heard = Direction.Heard.USB.takeUnless { board })
        if (!board) lockOnCheck(mac, m, a, now)
    }

    /**
     * Lock-on ([com.rfsentinel.app.usb.LockOn]): a police-type access point the USB adapter hears makes its channel
     * "hot" (one more visit a hop cycle for a while) and, unless it looks fixed, the driver holds that channel and
     * reads it about ten times a second. Vehicle gear restarts with the car, so one up for days is a fixed site.
     */
    private fun lockOnCheck(mac: String, m: com.rfsentinel.app.usb.MonitorSighting, a: Advert, now: Long) {
        if (!m.isAccessPoint || m.frequencyMhz >= 5900) return
        val hits = classified[mac]?.hits ?: return
        val best = hits.firstOrNull { (it.category == Category.BODY_CAM || it.category == Category.PUBLIC_SAFETY) && !it.listOnly } ?: return
        if (WhitelistCache.contains(mac)) return
        val ch = DeviceIntel.channelOf(m.frequencyMhz).takeIf { it > 0 } ?: return
        val strong = best.category == Category.BODY_CAM || LOCK_STRONG.containsMatchIn(best.label)
        val upH = m.upSince?.let { (now - it) / 3_600_000L }
        if (upH != null && upH > if (strong) LOCK_MAX_UP_H else LOCK_MAX_UP_H_WEAK) return
        if (!strong && upH == null) return
        val from = lastLocation
        if (com.rfsentinel.app.detect.FixedRouter.quiet(mac, hits, a.name, a.wifi?.capabilities, from?.latitude, from?.longitude)) return
        com.rfsentinel.app.usb.HopPlan.markHot(ch, now)
        val before = com.rfsentinel.app.usb.LockOn.target
        if (com.rfsentinel.app.usb.LockOn.offer(mac, ch, best.label, if (strong) 2 else 1, now) &&
            com.rfsentinel.app.usb.LockOn.target !== before) com.rfsentinel.app.ui.LiveRead.lockOn(this)
    }

    // ---- Ahead, behind or moving with you ---------------------------------------------

    private var directionJob: Job? = null
    /** Something is being followed: the position is asked for every second ([updateLocationUpdates]). */
    @Volatile private var directionGps = false
    /** Until then you count as driving: a fix a second, so the next hit starts with where you are, your course and your speed. */
    @Volatile private var drivingUntil = 0L

    /** Your fix, for [Direction]: when it was taken by this phone's clock, not when it arrived. */
    private fun directionFix(l: Location) {
        if (!Direction.enabled) return
        val ageMs = ((android.os.SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos) / 1_000_000L).coerceIn(0L, 60_000L)
        val now = System.currentTimeMillis()
        Direction.fix(now - ageMs, l.latitude, l.longitude, if (l.hasSpeed()) l.speed.toDouble() else null,
            if (l.hasBearing()) l.bearing.toDouble() else null, if (l.hasAccuracy()) l.accuracy.toDouble() else null)
        if (l.hasSpeed() && l.speed >= DRIVING_MS) {
            val was = now < drivingUntil
            drivingUntil = now + DRIVING_HOLD_MS
            if (!was) updateLocationOnMain()
        }
    }

    /** A hit heard by [heard]: followed from now on if it is police-type gear ([Direction.wants]), with this as a reading. */
    private fun followDirection(a: Advert, hits: List<Hit>, heard: Direction.Heard) {
        if (!Direction.enabled) return
        val hit = Direction.wants(hits) ?: return
        val now = System.currentTimeMillis()
        if (Direction.follows(a.mac, heard)) {
            // The adapter's frames reach it straight from the driver; its list only repeats them.
            if (heard != Direction.Heard.USB) Direction.reading(a.mac, a.rssi, heard, a.timestamp, now)
            return
        }
        val ch = a.wifi?.let { DeviceIntel.channelOf(it.frequencyMhz) } ?: 0
        Direction.follow(a.mac, hit.label, heard, strong = hit.category == Category.BODY_CAM || LOCK_STRONG.containsMatchIn(hit.label),
            wearable = a.isBle || WORN.containsMatchIn(hit.label),
            fixedKind = hit.category == Category.ALPR, channel = ch, rssi = a.rssi, now = now)
    }

    /** Once a second: every followed hit moves on with you, a log line each, and what is worth saying is said. */
    private fun startDirection() {
        directionJob?.cancel()
        Direction.reset()
        Direction.enabled = Prefs.hitDirection(this)
        Direction.frontRear = Prefs.usbFrontRear(this)
        directionJob = serviceScope.launch {
            while (isActive) {
                delay(1_000)
                val now = System.currentTimeMillis()
                Direction.tick(now, com.rfsentinel.app.usb.LockOn.target?.mac).forEach { com.rfsentinel.app.usb.UsbWifi.log(it) }
                Direction.callout(now) { a, b -> a == b || com.rfsentinel.app.detect.WifiFingerprint.sameAccessPoint(a, b) }?.let(::sayDirection)
                val follows = Direction.active(now)
                val parked = drivingUntil != 0L && now >= drivingUntil
                if (parked) drivingUntil = 0L
                if (follows != directionGps || parked) { directionGps = follows; updateLocationOnMain() }
            }
        }
    }

    /** "Ahead", "Behind you", "Moving with you": only about something that alerted and isn't muted. */
    private fun sayDirection(c: Direction.Callout) {
        if (com.rfsentinel.app.data.AlertMutes.isMuted(this, c.mac, System.currentTimeMillis())) return
        if (lastAlerted.keys.none { it == c.mac || com.rfsentinel.app.detect.WifiFingerprint.sameAccessPoint(it, c.mac) }) return
        AlertPlayer.direction(this, c.read)
    }

    /**
     * A USB Bluetooth adapter's advertising report, or one a mesh radio's RFS-32 firmware relayed ([board]):
     * the same as one the phone's Bluetooth heard, badged USB BT or ESP32.
     */
    private fun processUsbBt(r: com.rfsentinel.app.usb.UsbBluetooth.Report, board: Boolean = false) {
        val a = AdvertFactory.fromHci(r)
        if (board) com.rfsentinel.app.esp.HeardBy.esp.mark(a.mac, a.timestamp)
        else {
            com.rfsentinel.app.esp.HeardBy.usbBt.mark(a.mac, a.timestamp)
            com.rfsentinel.app.usb.AntennaCheck.heardBt(a.mac, a.name, a.rssi, a.timestamp)
        }
        if (sharing()) linkOutbox?.add(LinkCodec.Sighting(if (board) LinkCodec.KIND_ESP else LinkCodec.KIND_PHONE, a,
            hits = listOfNotNull(placeHit(a.mac, a.timestamp))))
        process(a, heard = Direction.Heard.USB_BLUETOOTH.takeUnless { board })
    }

    private fun processEsp(e: com.rfsentinel.app.esp.EspSighting, usbWifi: Boolean = false) {
        val now = System.currentTimeMillis()
        (if (usbWifi) com.rfsentinel.app.esp.HeardBy.usb else com.rfsentinel.app.esp.HeardBy.esp).mark(e.mac, now)
        noteProbes(e.mac, e.probedSsids, e.rssi, now)
        if (e.hits.isNotEmpty()) {
            espHits[e.mac] = now to e.hits
            classified.remove(e.mac) // re-classify with the new evidence
        }
        val advert = if (e.ble) Advert(
            mac = e.mac, source = Advert.Source.BLE, rssi = e.rssi, name = e.name,
            manufacturerData = e.companyId?.let { mapOf(it to ByteArray(0)) }.orEmpty(),
            serviceUuids = listOfNotNull(e.serviceUuid16?.let { Advert.uuid16(it) }),
            timestamp = now
        ) else Advert(
            mac = e.mac, source = Advert.Source.WIFI, rssi = e.rssi, name = e.name,
            wifi = Advert.WifiInfo(e.frequencyMhz, e.capabilities, null, emptyList(), client = e.client), timestamp = now
        )
        if (sharing()) linkOutbox?.add(LinkCodec.Sighting(LinkCodec.KIND_ESP, advert, hits = e.hits + listOfNotNull(placeHit(advert.mac, now)),
            probed = e.probedSsids))
        process(advert, e.remoteId, e.position?.let { DeviceRegistry.GeoSample(now, it.first, it.second) })
    }

    // ---- Sentinel Link -------------------------------------------------------------

    /** What this phone heard, waiting to go to the linked Sentinels (null while Sentinel Link is off). */
    @Volatile private var linkOutbox: LinkOutbox? = null
    private var linkPlanesAt = NEVER

    /** This phone's own aircraft to share: police and government first, then the nearest. */
    private fun planesToShare(now: Long, lat: Double, lon: Double): List<com.rfsentinel.app.online.PoliceAircraft.Plane> {
        if (!sharing()) return emptyList()
        val air = com.rfsentinel.app.online.PoliceAircraft
        // With those of the Sentinels linked over Bluetooth, like their devices.
        linkedPlanes.values.removeAll { now - it.first > LINKED_PLANE_MS }
        val own = air.own(now)
        val hexes = own.mapTo(HashSet()) { it.plane.hex }
        return (own + linkedPlanes.values.map { it.second }.filter { it.plane.hex !in hexes }).sortedWith(compareBy<com.rfsentinel.app.online.PoliceAircraft.Seen>({ it.hit == null }, { if (lat.isNaN()) 0.0 else air.distance(it.plane, lat, lon) }))
            .map { it.plane }
    }

    /** Aircraft of the Sentinels linked here over Bluetooth, passed on over the mesh and the internet relay. */
    private val linkedPlanes = HashMap<String, Pair<Long, com.rfsentinel.app.online.PoliceAircraft.Seen>>()

    /** Which external hardware runs here, for the group ([com.rfsentinel.app.link.LinkHardware]); null while this phone shares nothing. */
    private fun hardwareHere(): List<LinkHardware.Item>? {
        if (!sharing()) return null
        return LinkHardware.items(listOf(
            LinkHardware.Kind.WIFI to com.rfsentinel.app.usb.UsbWifi.status, LinkHardware.Kind.BT to com.rfsentinel.app.usb.UsbBluetooth.status,
            LinkHardware.Kind.SDR to com.rfsentinel.app.sdr.SdrRadio.status, LinkHardware.Kind.ESP to com.rfsentinel.app.esp.EspBoards.status,
            // One line per kind: with several boards, one that runs.
            LinkHardware.Kind.OUISPY to com.rfsentinel.app.esp.OuiSpyBle.statuses.let { l -> l.firstOrNull { "live" in it } ?: l.firstOrNull() }.orEmpty(),
            LinkHardware.Kind.MESH to com.rfsentinel.app.esp.MeshBle.status),
            com.rfsentinel.app.usb.UsbWifi.wide)
    }

    /** The hardware summary as a sealed packet (the same one on every way of linking). */
    private fun hardwarePacket(hw: List<LinkHardware.Item>, now: Long): ByteArray? {
        val link = com.rfsentinel.app.link.LinkStore
        val key = link.groupKey(this) ?: return null
        val codec = com.rfsentinel.app.link.MeshCodec
        return codec.sealHardware(codec.messageKey(key), link.myId(this), link.nextMeshCounter(this), now, hw)
    }

    private var linkHwBeat = LinkHardware.Beat(HW_NET_GAP_MS, LinkHardware.BT_HEARTBEAT_MS)
    private var mqttHwBeat = LinkHardware.Beat(HW_NET_GAP_MS, LinkHardware.NET_HEARTBEAT_MS)
    private var meshHwBeat = LinkHardware.Beat(LinkHardware.MESH_GAP_MS, LinkHardware.MESH_HEARTBEAT_MS)

    private val linkFlush = object : Runnable {
        override fun run() {
            val box = linkOutbox ?: return
            val loc = lastLocation?.takeIf { usableForPlacing(it) }
            val now = System.currentTimeMillis()
            val tick = SystemClock.elapsedRealtime() // pacing: a clock set back must not stop sends
            hardwareHere()?.takeIf { linkHwBeat.due(it, tick) }?.let { hw ->
                hardwarePacket(hw, now)?.let { com.rfsentinel.app.link.PhoneLink.sendHardware(it); linkHwBeat.sent(hw, tick) }
            }
            // Taken only with a phone to give it to: taking it marks it as sent.
            if (com.rfsentinel.app.link.PhoneLink.linked.isNotEmpty()) for (box in listOf(placeOutbox, airOutbox))
                notePacket(box, com.rfsentinel.app.link.PlaceOutbox.BLUETOOTH, now, loc?.latitude ?: Double.NaN, loc?.longitude ?: Double.NaN)
                    ?.let { com.rfsentinel.app.link.PhoneLink.sendHardware(it) }
            if (tick - linkPlanesAt >= LINK_PLANES_MS && sharing()) {
                linkPlanesAt = tick
                box.setPlanes(com.rfsentinel.app.online.PoliceAircraft.own(now).map { it.plane })
            }
            box.drain(System.currentTimeMillis(), loc?.latitude ?: Double.NaN, loc?.longitude ?: Double.NaN)
                ?.let { com.rfsentinel.app.link.PhoneLink.send(it) }
            pipeline.postDelayed(this, LINK_FLUSH_MS)
        }
    }

    /** Something alerted here: what goes to the other Sentinels goes now, not at each relay's next turn (the mesh keeps its 15 s between packets). */
    private fun relayNow() {
        fun now(flush: Runnable) { pipeline.removeCallbacks(flush); pipeline.post(flush) }
        if (linkOutbox != null) now(linkFlush)
        if (mqttOutbox != null) now(mqttFlush)
        if (meshOutbox != null) now(meshFlush)
    }

    private val onBatch: (LinkCodec.Batch, String, com.rfsentinel.app.link.PhoneLink.Path) -> Unit =
        { b, name, path -> pipeline.post { onPeerBatch(b, name, path) } }

    /**
     * Sentinel Link runs with the scan when this phone is in a group: over Bluetooth while sharing is on, over the
     * Meshtastic node and the internet relay while each is on - each one without the others.
     */
    private fun updateLink() {
        val link = com.rfsentinel.app.link.LinkStore
        if (link.hasGroup(this) && link.enabled(this)) {
            if (linkOutbox == null) {
                linkOutbox = LinkOutbox(link.myId(this))
                linkHwBeat = LinkHardware.Beat(HW_NET_GAP_MS, LinkHardware.BT_HEARTBEAT_MS)
                pipeline.postDelayed(linkFlush, LINK_FLUSH_MS)
            }
            com.rfsentinel.app.link.PhoneLink.start(this, onBatch)
        } else stopBluetoothLink()
        updateMesh()
        updateMeshRadio()
        updateMqtt()
        if (linkOutbox == null && meshOutbox == null && mqttOutbox == null) com.rfsentinel.app.link.PhoneLink.unlisten()
        else com.rfsentinel.app.link.PhoneLink.listen(this, onBatch)
        com.rfsentinel.app.link.PhoneLink.onGateway = { p -> pipeline.post { com.rfsentinel.app.link.MqttRelay.send(p) } }
        com.rfsentinel.app.link.PhoneLink.onPlace = { m, name, path -> pipeline.post { placeIn(m, name, path) } }
        com.rfsentinel.app.link.PhoneLink.onAir = { m, name, path -> pipeline.post { airIn(m, name, path) } }
    }

    /** What goes out through the MQTT broker (null while it's off). */
    @Volatile private var mqttOutbox: com.rfsentinel.app.link.MeshOutbox? = null
    private var mqttLastSend = NEVER
    private var mqttLastName = NEVER

    /** The internet relay runs while it's turned on and a broker is set (Bluetooth sharing on or off). */
    private fun updateMqtt() {
        val link = com.rfsentinel.app.link.LinkStore
        val relay = com.rfsentinel.app.link.MqttRelay
        val broker = relay.parse(link.mqttBroker(this))
        val key = link.groupKey(this)
        if (!link.mqttOn(this) || broker == null || key == null) { stopMqtt(); return }
        if (mqttOutbox == null) {
            mqttOutbox = com.rfsentinel.app.link.MeshOutbox(com.rfsentinel.app.link.MeshOutbox.NET_REPEAT_MS)
            mqttHwBeat = LinkHardware.Beat(HW_NET_GAP_MS, LinkHardware.NET_HEARTBEAT_MS)
            mqttLastSend = NEVER
            mqttLastName = NEVER
            pipeline.postDelayed(mqttFlush, MQTT_TICK_MS)
        }
        watchNetwork()
        relay.start(broker, link.mqttUser(this), link.mqttPassword(this), link.mqttCheckCert(this), key, link.mqttPlain(this)) { com.rfsentinel.app.link.PhoneLink.meshIn(it, viaNet = true) }
    }

    private var netCallback: android.net.ConnectivityManager.NetworkCallback? = null

    /** While the internet relay is on: it retries as soon as Android has a network again. */
    private fun watchNetwork() {
        if (netCallback != null) return
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) = com.rfsentinel.app.link.MqttRelay.networkBack()
            override fun onLost(network: android.net.Network) = com.rfsentinel.app.link.MqttRelay.networkLost()
        }
        // Refused (too many callbacks): the timed retries still run.
        runCatching { getSystemService(android.net.ConnectivityManager::class.java).registerDefaultNetworkCallback(cb) }
            .onSuccess { netCallback = cb }
    }

    private fun stopMqtt() {
        netCallback?.let { runCatching { getSystemService(android.net.ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
        netCallback = null
        if (mqttOutbox == null) return
        mqttOutbox = null
        pipeline.removeCallbacks(mqttFlush)
        com.rfsentinel.app.link.MqttRelay.stop()
    }

    /**
     * Every few seconds, the devices due (the mesh's turns: watchlist matches first, repeats spaced out), as many
     * packets as they fill; a packet with none every minute so the others know this Sentinel is there and where.
     */
    private val mqttFlush = object : Runnable {
        override fun run() {
            val box = mqttOutbox ?: return
            pipeline.postDelayed(this, MQTT_TICK_MS)
            val relay = com.rfsentinel.app.link.MqttRelay
            val now = System.currentTimeMillis()
            val tick = SystemClock.elapsedRealtime() // pacing
            relay.keepAlive(tick)
            if (!relay.ready) return
            val ctx = this@ScanForegroundService
            val link = com.rfsentinel.app.link.LinkStore
            val key = link.groupKey(ctx) ?: return
            val loc = lastLocation?.takeIf { usableForPlacing(it) }
            val lat = loc?.latitude ?: Double.NaN
            val lon = loc?.longitude ?: Double.NaN
            val codec = com.rfsentinel.app.link.MeshCodec
            hardwareHere()?.takeIf { mqttHwBeat.due(it, tick) }?.let { hw ->
                if (relay.send(codec.sealHardware(codec.messageKey(key), link.myId(ctx), link.nextMeshCounter(ctx), now, hw), lat, lon)) mqttHwBeat.sent(hw, tick)
            }
            for (notes in listOf(placeOutbox, airOutbox)) notePacket(notes, com.rfsentinel.app.link.PlaceOutbox.NET, now, lat, lon)?.let { relay.send(it) }
            if (tick - mqttPlanesAt >= MQTT_PLANES_MS) {
                mqttPlanesAt = tick
                var planes = planesToShare(now, lat, lon)
                for (i in 0 until MQTT_PLANE_PACKETS) {
                    val part = codec.fit(planes, codec.MAX_BODY - codec.baseSize(!lat.isNaN(), null))
                    if (part.isEmpty()) break
                    if (!relay.send(codec.sealAircraft(codec.messageKey(key), link.myId(ctx), link.nextMeshCounter(ctx), now, lat, lon, null, part))) break
                    planes = planes.drop(part.size)
                }
            }
            var presence = tick - mqttLastSend >= MQTT_PRESENCE_MS
            repeat(MQTT_MAX_PACKETS) {
                val name = if (tick - mqttLastName >= MESH_NAME_MS) link.myName(ctx) else null
                val devices = box.take(tick, codec.MAX_BODY - codec.baseSize(!lat.isNaN(), name))
                if (devices.isEmpty() && !presence) return
                val bytes = codec.seal(codec.messageKey(key), link.myId(ctx), link.nextMeshCounter(ctx), now, lat, lon, name, devices)
                if (!relay.send(bytes)) return
                mqttLastSend = tick
                presence = false
                if (name != null) mqttLastName = tick
            }
        }
    }

    /** What goes out over the Meshtastic node (null while it's off). */
    @Volatile private var meshOutbox: com.rfsentinel.app.link.MeshOutbox? = null
    private var meshLastSend = NEVER
    private var meshPlanesAt = NEVER
    private var mqttPlanesAt = NEVER
    private var meshLastName = NEVER

    /** The Meshtastic node runs while it's turned on and chosen (Bluetooth sharing on or off). */
    private fun updateMesh() {
        val link = com.rfsentinel.app.link.LinkStore
        val node = link.meshNode(this)
        val key = link.groupKey(this)
        if (!link.meshOn(this) || node == null || key == null) { stopMesh(); return }
        if (meshOutbox == null) {
            meshOutbox = com.rfsentinel.app.link.MeshOutbox()
            meshHwBeat = LinkHardware.Beat(LinkHardware.MESH_GAP_MS, LinkHardware.MESH_HEARTBEAT_MS)
            meshLastSend = NEVER
            meshLastName = NEVER
            pipeline.postDelayed(meshFlush, MESH_TICK_MS)
        }
        val meshLog = com.rfsentinel.app.esp.MeshtasticLog()
        com.rfsentinel.app.link.MeshNode.heard = { m -> meshLog.feed(m)?.let { s -> pipeline.post { processEsp(s) } } }
        com.rfsentinel.app.link.MeshNode.start(this, node, key) { com.rfsentinel.app.link.PhoneLink.meshIn(it) }
    }

    /**
     * The boards and mesh radios paired over Bluetooth. If Sentinel Link holds one ([updateMesh]), only its RFS-32
     * relay is used, so what the board hears still reaches the list. Runs on every Sentinel Link change too: turning
     * the node on mid-scan must switch this to the relay only, or both would read the same Meshtastic service.
     */
    private fun updateMeshRadio() {
        val link = com.rfsentinel.app.link.LinkStore
        val held = link.meshNode(this).takeIf { link.meshOn(this) && link.groupKey(this) != null }
        com.rfsentinel.app.esp.MeshBle.start(this, Prefs.boards(this).map { it.address }, held) { list -> pipeline.post { list.forEach(::processEsp) } }
    }

    private fun stopMesh() {
        if (meshOutbox == null) return
        meshOutbox = null
        pipeline.removeCallbacks(meshFlush)
        com.rfsentinel.app.link.MeshNode.stop()
        com.rfsentinel.app.link.MeshNode.heard = null
    }

    /**
     * One packet now and then: at the chosen interval, sooner (15 s apart at least) for a new watchlist match,
     * and every 10 minutes even with nothing new so the others know this Sentinel is there and where.
     */
    private val meshFlush = object : Runnable {
        override fun run() {
            val box = meshOutbox ?: return
            pipeline.postDelayed(this, MESH_TICK_MS)
            val node = com.rfsentinel.app.link.MeshNode
            if (!node.canSend) return
            val ctx = this@ScanForegroundService
            val link = com.rfsentinel.app.link.LinkStore
            val now = System.currentTimeMillis()
            val tick = SystemClock.elapsedRealtime() // pacing
            val since = tick - meshLastSend
            val urgent = box.urgent(tick)
            val interval = link.meshIntervalSec(ctx).let { s ->
                if (s != link.MESH_INTERVAL_AUTO) s * 1000L
                else com.rfsentinel.app.esp.LoRaStats.let { st ->
                    val own = st.own?.takeIf { now - st.ownAt < OWN_STATS_MS }
                    com.rfsentinel.app.link.MeshPace.intervalMs(own?.channelUtil, own?.airUtilTx,
                        com.rfsentinel.app.link.MeshNode.queueFree, box.waiting(tick))
                }
            }
            // Checking in: the "still here" packet at the chosen pace instead of every 10 minutes.
            val presence = since >= (if (link.meshCheckIn(ctx)) maxOf(interval, MESH_MIN_GAP_MS) else MESH_PRESENCE_MS)
            val loc = lastLocation?.takeIf { usableForPlacing(it) }
            val lat = loc?.latitude ?: Double.NaN
            val lon = loc?.longitude ?: Double.NaN
            val codec = com.rfsentinel.app.link.MeshCodec
            // Watch this place's reports: one back or moving as soon as the node may, the rest at the usual pace.
            val placeUrgent = placeOutbox.urgent(com.rfsentinel.app.link.PlaceOutbox.MESH, tick)
            if (since >= MESH_MIN_GAP_MS && (placeUrgent || since >= interval))
                notePacket(placeOutbox, com.rfsentinel.app.link.PlaceOutbox.MESH, now, lat, lon)?.let { if (node.send(it, placeUrgent)) { meshLastSend = tick; return } }
            // Alerts that aren't about a device: transmissions a minute apart at least, so in a city they leave the air to the devices.
            val airUrgent = airOutbox.urgent(com.rfsentinel.app.link.PlaceOutbox.MESH, tick)
            if (since >= MESH_MIN_GAP_MS && (airUrgent || (since >= interval && tick - meshAirAt >= MESH_AIR_MS)))
                notePacket(airOutbox, com.rfsentinel.app.link.PlaceOutbox.MESH, now, lat, lon)?.let { if (node.send(it, airUrgent)) { meshLastSend = tick; meshAirAt = tick; return } }
            // Hardware: a few bytes when it changes (a minute apart at most) and every 15 minutes; devices follow a tick later.
            if (!urgent && since >= MESH_MIN_GAP_MS) hardwareHere()?.takeIf { meshHwBeat.due(it, tick) }?.let { hw ->
                val packet = hardwarePacket(hw, now) ?: return
                if (node.send(packet, false)) { meshHwBeat.sent(hw, tick); return }
            }
            // Aircraft: one packet of their own at the same pace, police first; the devices' packet follows a tick later.
            if (!urgent && tick - meshPlanesAt >= interval && since >= MESH_TICK_MS) {
                meshPlanesAt = tick
                val planes = codec.fit(planesToShare(now, lat, lon), codec.MAX_BODY - codec.baseSize(!lat.isNaN(), null))
                val key = link.groupKey(ctx) ?: return
                if (planes.isNotEmpty() &&
                    node.send(codec.sealAircraft(codec.messageKey(key), link.myId(ctx), link.nextMeshCounter(ctx), now, lat, lon, null, planes), false)) return
            }
            if (since < interval && !(urgent && since >= MESH_MIN_GAP_MS) && !presence) return
            val key = link.groupKey(ctx) ?: return
            val name = if (tick - meshLastName >= MESH_NAME_MS) link.myName(ctx) else null
            val devices = box.take(tick, codec.MAX_BODY - codec.baseSize(!lat.isNaN(), name))
            if (devices.isEmpty() && !presence) return
            val bytes = codec.seal(codec.messageKey(key), link.myId(ctx), link.nextMeshCounter(ctx), now, lat, lon, name, devices)
            if (node.send(bytes, urgent)) {
                meshLastSend = tick
                if (name != null) meshLastName = tick
            }
        }
    }

    private fun stopLink() {
        stopMesh()
        stopMqtt()
        stopBluetoothLink()
        com.rfsentinel.app.link.PhoneLink.unlisten()
        com.rfsentinel.app.link.PhoneLink.onPlace = null; com.rfsentinel.app.link.PhoneLink.onAir = null; com.rfsentinel.app.link.PhoneLink.onGateway = null
        com.rfsentinel.app.esp.HeardBy.peer.clear()
        com.rfsentinel.app.esp.HeardBy.bySentinel.clear()
        com.rfsentinel.app.esp.HeardBy.peerMesh.clear()
        com.rfsentinel.app.esp.HeardBy.peerBoard.clear()
        com.rfsentinel.app.online.PoliceAircraft.shared.clear()
    }

    private fun stopBluetoothLink() {
        if (linkOutbox == null) return
        linkOutbox = null
        pipeline.removeCallbacks(linkFlush)
        com.rfsentinel.app.link.PhoneLink.stop()
        com.rfsentinel.app.esp.HeardBy.peerBluetooth.clear()
    }

    /**
     * What a linked Sentinel heard: its hardware's evidence is kept like this phone's own, and a device this
     * phone isn't hearing itself goes through the same pipeline (list, radar, map, alerts) placed where that
     * Sentinel was.
     */
    private fun onPeerBatch(b: LinkCodec.Batch, name: String, path: com.rfsentinel.app.link.PhoneLink.Path) {
        if (linkOutbox == null && meshOutbox == null && mqttOutbox == null) return
        val now = System.currentTimeMillis()
        val via = when (path) {
            com.rfsentinel.app.link.PhoneLink.Path.BLUETOOTH -> name
            com.rfsentinel.app.link.PhoneLink.Path.MESH -> "$name · mesh"
            com.rfsentinel.app.link.PhoneLink.Path.NET -> "$name · internet"
        }
        val byMesh = path != com.rfsentinel.app.link.PhoneLink.Path.BLUETOOTH
        val quiet = !com.rfsentinel.app.link.LinkStore.alerts(this, path)
        // Phones' clocks differ: ages are kept, times are this phone's.
        val shift = now - b.time
        val at = if (b.lat.isNaN() || b.lon.isNaN()) null else Location("sentinel-link").apply {
            latitude = b.lat; longitude = b.lon; time = now
        }
        val heardBy = com.rfsentinel.app.esp.HeardBy
        // Another phone's board, or one on LoRa: its interval isn't known here, so the longest.
        val boardMs = if (!byMesh || !com.rfsentinel.app.link.BoardControl.isBoard(this, b.origin)) null
            else heardBy.boardHoldMs(com.rfsentinel.app.link.LinkStore.run {
                val c = this@ScanForegroundService
                if (path == com.rfsentinel.app.link.PhoneLink.Path.NET && boardNetOn(c)) boardNetEvery(c) else com.rfsentinel.app.esp.BoardNet.EVERY_S.last()
            })
        for (s in b.sightings) {
            val mac = s.advert.mac
            val a = LinkCodec.rebased(s.advert, (s.advert.timestamp + shift).coerceAtMost(now))
            heardBy.peer.mark(mac, via, now, if (byMesh) heardBy.MESH_HOLD_MS else heardBy.WINDOW_MS)
            (if (byMesh) heardBy.peerMesh else heardBy.peerBluetooth).mark(mac, now)
            boardMs?.let { heardBy.peerBoard.mark(mac, name, now, it) }
            heardBy.bySentinel.mark(name, mac, now, if (byMesh) heardBy.MESH_HOLD_MS else heardBy.WINDOW_MS)
            fun post() { if (at != null) DeviceRegistry.heardFrom(mac, b.origin.toString(), at.latitude, at.longitude, a.rssi, a.timestamp, now) }
            if (s.hits.isNotEmpty()) {
                espHits[mac] = now to s.hits
                classified.remove(mac)
            }
            if (s.probed.isNotEmpty() || s.fingerprint != null) {
                noteProbes(mac, s.probed, a.rssi, now, fingerprint = s.fingerprint, hidden = s.hidden, skeleton = a.wifi?.probeSkeleton)
            }
            // Heard here too: this phone's own reading (signal, place) is the one shown.
            if (heardBy.phone.within(mac, HEARD_HERE_MS, now) || heardBy.esp.within(mac, HEARD_HERE_MS, now) ||
                heardBy.usb.within(mac, HEARD_HERE_MS, now) || heardBy.usbBt.within(mac, HEARD_HERE_MS, now)) { post(); continue }
            // Heard by a Sentinel linked here over Bluetooth: this phone's node passes it on to the mesh.
            process(a, via = via, peerAt = at, toMesh = b.hops == 0, quiet = quiet)
            post()
        }
        if (b.planes.isNotEmpty()) onlineWatch.sharedAircraft(b.planes, via, quiet)
        val direct = !byMesh && b.hops == 0
        if (direct) for (p in b.planes) linkedPlanes[p.hex] = now to com.rfsentinel.app.online.PoliceAircraft.Seen(p, com.rfsentinel.app.online.PoliceAircraft.shared[p.hex]?.second?.hit)
        for (r in b.radios) {
            val kind = runCatching { com.rfsentinel.app.sdr.RadioWatch.Kind.valueOf(r.kind) }
                .getOrDefault(com.rfsentinel.app.sdr.RadioWatch.Kind.SHARED)
            val e = com.rfsentinel.app.sdr.RadioWatch.Event(r.freqHz, r.snrDb,
                com.rfsentinel.app.sdr.RadioWatch.Band(r.bandLabel, r.bandStartHz, r.bandEndHz, kind), r.confidence,
                r.targetLabel?.let { com.rfsentinel.app.sdr.RadioWatch.Target(r.freqHz, it) }, r.repeat, r.tdma)
            if (!e.repeat) {
                val note = radioNote(e)
                if (!airOnce.first(note, now, quiet)) continue
                if (direct && sharing()) airOutbox.add(note, false, SystemClock.elapsedRealtime(), skip = com.rfsentinel.app.link.PlaceOutbox.BLUETOOTH)
            }
            onRadio(e, via, quiet)
        }
    }

    /** This phone's own alert that isn't about a device in the list, to the linked Sentinels, once in a while for the same one. */
    private fun shareAir(n: AirNote, urgent: Boolean, skip: Int? = null) {
        if (!airOnce.first(n, System.currentTimeMillis()) || !sharing()) return
        airOutbox.add(n, urgent, SystemClock.elapsedRealtime(), skip)
        if (urgent) relayNow()
    }

    private fun radioNote(e: com.rfsentinel.app.sdr.RadioWatch.Event) = AirNote(AirNote.RADIO,
        e.band.kind.ordinal or (if (e.tdma) AirNote.TDMA else 0) or (if (e.target != null) AirNote.TARGET else 0),
        e.snrDb, e.confidence, e.freqHz, e.target?.label ?: e.band.label)

    /** A new signal on this phone's radar detector. */
    private fun shareDetector(a: com.rfsentinel.app.esp.RadarAlert) {
        val score = com.rfsentinel.app.esp.RadarAlert.headline(listOf(a))?.first ?: return
        shareAir(AirNote(AirNote.DETECTOR, 0, a.strength, score, Math.round((a.ghz ?: 0.0) * 1e9), a.band), urgent = !a.common)
    }

    /** Other Sentinels' alerts that aren't about a device (pipeline thread): told like this phone's own, or only logged when their way is muted. */
    @VisibleForTesting
    internal fun airIn(m: com.rfsentinel.app.link.MeshCodec.Message, from: String, path: com.rfsentinel.app.link.PhoneLink.Path) {
        val now = System.currentTimeMillis()
        val via = when (path) {
            com.rfsentinel.app.link.PhoneLink.Path.BLUETOOTH -> from
            com.rfsentinel.app.link.PhoneLink.Path.MESH -> "$from · mesh"
            com.rfsentinel.app.link.PhoneLink.Path.NET -> "$from · internet"
        }
        val quiet = !com.rfsentinel.app.link.LinkStore.alerts(this, path)
        val at = if (m.lat.isNaN() || m.lon.isNaN()) null else m.lat to m.lon
        for (n in m.air.orEmpty()) {
            if (!airOnce.first(n, now, quiet)) continue
            if (n.kind == AirNote.RADIO) {
                val kinds = com.rfsentinel.app.sdr.RadioWatch.Kind.entries
                val kind = kinds.getOrNull(n.sub and 0x3F) ?: com.rfsentinel.app.sdr.RadioWatch.Kind.SHARED
                val target = n.sub and AirNote.TARGET != 0
                onRadio(com.rfsentinel.app.sdr.RadioWatch.Event(n.hz, n.strength,
                    com.rfsentinel.app.sdr.RadioWatch.Band(if (target) "a watched frequency" else n.text, n.hz, n.hz, kind), n.confidence,
                    if (target) com.rfsentinel.app.sdr.RadioWatch.Target(n.hz, n.text) else null, tdma = n.sub and AirNote.TDMA != 0), via, quiet)
                continue
            }
            val detector = if (n.kind != AirNote.DETECTOR) null
                else com.rfsentinel.app.esp.RadarAlert(n.text, (n.hz / 1e9).takeIf { n.hz > 0 }, emptySet(), n.strength)
            val (category, label, about) = when (n.kind) {
                AirNote.SCANNER -> Triple(Category.RADIO, "Scanner: ${n.text}", "Its Uniden scanner receives a call on this channel. Scanners hear far: the radios may be anywhere the system covers.")
                AirNote.TALKGROUP -> Triple(Category.RADIO, "Talkgroup active: ${n.text}", "A call started on a P25 talkgroup it watches. The radios may be anywhere the site covers.")
                AirNote.DETECTOR -> Triple(Category.ALPR, com.rfsentinel.app.esp.RadarAlert.HEADLINE + detector!!.title,
                    "Its radar detector picked this up" + (detector.level?.let { ", $it" } ?: "") + ". ${detector.about}")
                AirNote.CELL -> Triple(Category.CELL_ANOMALY, n.text, "Its phone or board saw signs of a fake cell tower. A sign, not proof.")
                AirNote.GNSS -> Triple(Category.GNSS, n.text, "Its satellite receiver saw signs of jamming or spoofing. A sign, not proof.")
                AirNote.ATTACK -> Triple(Category.HACKER, n.text, "It saw signs of this attack around it.")
                else -> continue // a newer version's
            }
            if (!Prefs.categoryEnabled(this, category)) continue
            val hit = Hit(category, "$label · via $from", n.confidence, "Reported by $from, over Sentinel Link. $about", "Sentinel Link")
            if (Prefs.saveLinked(this)) logDetection("${n.name.uppercase()} ${n.text}".trim(), when (n.kind) { AirNote.CELL -> "CELL"; AirNote.GNSS -> "GNSS"; AirNote.ATTACK -> "BLE"; else -> "SDR" }, hit, now,
                at?.first ?: lastLocation?.latitude, at?.second ?: lastLocation?.longitude, heardBy = "via $via")
            // A detector's K and X are mostly doors and other cars: in the history, no sound.
            if (quiet || detector?.common == true || n.confidence < Prefs.alertThreshold(this, category)) continue
            placeAlert("link:${n.name}:${n.text}", hit, "$label, from $from",
                alertsOff(category) + (if (n.kind == AirNote.TALKGROUP) Prefs.p25AlertsOff(this) else emptySet()), lat = at?.first, lon = at?.second)
        }
    }

    /** The watchlist version the cached classifications were made with. */
    private var watchlistVersion = OuiWatchlist.version

    /**
     * The watchlist changed (entry added or removed, preset switched): re-check every device
     * now instead of waiting for cached results and held matches to expire. A device that is
     * no longer flagged stops its radar beeps and can alert again if it's re-added.
     */
    private fun recheckWatchlist(now: Long) {
        watchlistVersion = OuiWatchlist.version
        val before = HashMap(classified)
        classified.clear()
        for (a in DeviceRegistry.lastAdverts()) {
            val hits = classify(a, now).hits.ifEmpty { before[a.mac]?.matched?.let { classify(it, now).hits }.orEmpty() }
            DeviceRegistry.replaceHits(a.mac, hits)
            if (hits.isEmpty()) lastAlerted.remove(a.mac)
        }
    }

    private fun classify(a: Advert, now: Long, extra: List<Hit> = emptyList(), prev: Classified? = null): Classified {
        val macVendor = if (a.randomBle) null else VendorDb.macVendor(a.mac)
        val identity = DeviceIntel.identify(a, macVendor)
        val companyVendors = a.manufacturerData.keys.mapNotNull { VendorDb.company(it) }
        val vendor = macVendor ?: companyVendors.firstOrNull()
        // Per-packet rules, the watchlist, matches carried over from a rotated address and the
        // patrol-vehicle cluster, then fused into one calibrated score.
        // A network whose name has one of your ignored words (Settings › Ignored network names): listed, never flagged.
        val ignored = a.source == Advert.Source.WIFI && a.wifi?.client != true &&
            a.name?.let { SignatureEngine.ignoredSsid(it, Prefs.ignoredSsidAll(this)) } == true
        // The user's own board likewise, unless they put its very address on the watchlist.
        val own = com.rfsentinel.app.esp.OwnBoards.isOwn(this, a.mac, now) && OuiWatchlist.customAddressEntry(a.mac)?.let { com.rfsentinel.app.util.MacUtil.hex(it.prefix).length == 12 } != true
        val raw = if (ignored || own) emptyList() else SignatureEngine.classify(a) +
            OuiWatchlist.hits(a.mac, a.name, listOfNotNull(macVendor) + companyVendors, a.randomBle) +
            OuiWatchlist.advertHits(a) +
            OuiWatchlist.comboHits(com.rfsentinel.app.oui.ComboRule.Facts(a.name, listOfNotNull(macVendor) + companyVendors,
                com.rfsentinel.app.oui.ComboRule.band(a.isBle, a.wifi?.frequencyMhz),
                com.rfsentinel.app.usb.ProbeIntel.of(a.mac)?.let { p -> setOfNotNull(p.fingerprint, p.skeleton?.let { com.rfsentinel.app.usb.ProbeIntel.shapeKey(it) }) }.orEmpty(),
                identity.type, a.rssi)) +
            DeviceRegistry.inheritedHits(a.mac) +
            listOfNotNull(DeviceRegistry.clusterHit(a.mac, now), com.rfsentinel.app.sdr.P25Link.hitFor(a.mac)) +
            // A board goes by the company ID alone; this phone hears the rest of the advert.
            espHits[a.mac]?.takeIf { now - it.first < ESP_HIT_TTL_MS }?.second.orEmpty()
                .filterNot { it.category == Category.BODY_CAM && SignatureEngine.borrowsTaserId(a) } +
            probeHits[a.mac]?.takeIf { now - it.first < ESP_HIT_TTL_MS }?.second.orEmpty() +
            extra
        val noAirTags = Prefs.excludeAirTags(this)
        val kept = DeviceIntel.dropTrainRouter(com.rfsentinel.app.detect.FlockNoise.filter(com.rfsentinel.app.detect.VehicleRouter.refine(raw, a), a.name, OuiWatchlist.flockRegion, Prefs.flockCameras(this),
            a.wifi, OuiWatchlist.flockRare), a)
        // Non-stop probing backs up a fixed-camera match that survived the noise filters (never alone).
        val sifted = kept + listOfNotNull(com.rfsentinel.app.detect.ProbeBehaviour.supportHit(a, kept))
        val (on, off) = sifted.filter { !(noAirTags && SignatureEngine.isAppleFindMy(it)) }
            .partition { Prefs.categoryEnabled(this, it.category) }
        // Watch this place is its own switch: its match counts even with Your watchlist turned off.
        val hits = EvidenceFusion.fuse(on + listOfNotNull(placeHit(a.mac, now)))
        // A kind turned off in the detection list still names the device (an Arlo base station with home
        // cameras off): listed like any other device, no colour, no alert, not logged.
        val quiet = if (hits.isEmpty()) EvidenceFusion.fuse(off).firstOrNull()?.takeIf { !it.listOnly } else null
        val named = quiet?.let { DeviceIntel.quietlyIdentified(identity, it) } ?: identity
        return Classified(now, hits, named, vendor, prev?.contents ?: com.rfsentinel.app.detect.AdvertContents(),
            if (hits.isNotEmpty()) a else prev?.matched)
    }

    private fun maybeLog(a: Advert, hits: List<Hit>, vendor: String?, loc: Location?, now: Long, via: String? = null, shop: Boolean = false) {
        if (via != null && !Prefs.saveLinked(this)) return
        val best = hits.firstOrNull() ?: return
        // A maybe that became strong alerts at once, so its row doesn't wait either.
        lastLogged[a.mac]?.let { (at, tier) ->
            if (now - at < LOG_THROTTLE_MS && !com.rfsentinel.app.detect.Tier.becameStrong(tier, best.tier)) return
        }
        lastLogged[a.mac] = now to best.tier
        logDetection(a.mac, a.source.name, best, now, loc?.latitude, loc?.longitude,
            rssi = a.rssi, vendor = vendor, deviceName = a.name,
            radio = com.rfsentinel.app.detect.DeviceIntel.radioSummary(a),
            heardBy = via?.let { "via $it" } ?: com.rfsentinel.app.esp.HeardBy.own(a.mac, a.source, a.name),
            // What the device is by itself, when a match worked out from its neighbours tops its list.
            sign = if (shop) null else hits.firstOrNull { EmergencyFusion.family(it) != null })
    }

    private fun logDetection(
        mac: String, source: String, hit: Hit, now: Long, latitude: Double?, longitude: Double?,
        rssi: Int = 0, vendor: String? = null, deviceName: String? = null, radio: String? = null, heardBy: String? = null,
        /** What counts toward [EmergencyFusion]: nothing for a shop's own router or printer. */
        sign: Hit? = hit
    ) {
        val tag = Prefs.gpsTaggingEnabled(this)
        val row = DetectionEntity(
            mac = mac, label = hit.label, source = source, rssi = rssi, timestamp = now,
            latitude = if (tag) latitude else null, longitude = if (tag) longitude else null,
            category = hit.category.name, confidence = hit.confidence, evidence = hit.evidence,
            vendor = vendor, deviceName = deviceName, radio = radio, heardBy = heardBy
        )
        serviceScope.launch {
            AppDatabase.getInstance(this@ScanForegroundService).detectionDao().insert(row)
        }
        com.rfsentinel.app.link.TakCot.send(this, mac, hit.label, hit.category.shortTag, hit.confidence, latitude, longitude, now = now)
        // Swiped-away (muted) devices don't count as signs.
        if (sign != null && EmergencyFusion.family(sign) != null && !com.rfsentinel.app.data.AlertMutes.isMuted(this, mac, now))
            synchronized(emergencyFusion) { emergencyFusion.add(sign, now, mac, latitude, longitude) }?.let { onEmergencyFused(it, now, latitude, longitude) }
    }

    private val emergencyFusion = EmergencyFusion()

    /** Two or more kinds of radio pointing to a police or emergency vehicle at once: one row, one distinct alert. */
    private fun onEmergencyFused(hit: Hit, now: Long, lat: Double?, lon: Double?) {
        logDetection(EmergencyFusion.NAME, "FUSION", hit, now, lat, lon)
        if (hit.confidence >= Prefs.alertThreshold(this, hit.category))
            placeAlert(EmergencyFusion.NAME, hit, hit.label.replace(" - ", ", "), lat = lat, lon = lon)
    }

    /**
     * The ways not to alert you about this: what its category has turned off (Settings › What to detect)
     * plus what your watchlist entry for the device has.
     */
    private fun alertsOff(category: Category, mac: String? = null, hits: List<Hit> = emptyList()): Set<AlertKind> =
        Prefs.categoryAlertsOff(this, category) + (if (mac != null) OuiWatchlist.alertsOff(mac, hits) else emptySet())

    /** [mac] is a new address of a device already heard: its last alert counts for it too, or every address change would alert again. */
    private fun carryAlert(mac: String, now: Long) {
        val before = DeviceRegistry.linkedFrom(mac) ?: return
        lastAlerted[before]?.let { lastAlerted.putIfAbsent(mac, it) }
        alertedTier[before]?.let { alertedTier.putIfAbsent(mac, it) }
        if (followMuted.remove(before)) followMuted += mac
        // A mute only looks one address back: handed on at each change. The first address and the latest keep it, not every one between.
        com.rfsentinel.app.data.AlertMutes.mutedUntil(this, before, now)?.let { until ->
            com.rfsentinel.app.data.AlertMutes.mute(this, mac, until)
            if (DeviceRegistry.linkedFrom(before) != null) com.rfsentinel.app.data.AlertMutes.mute(this, before, 0L)
        }
    }

    private fun maybeAlert(a: Advert, best: Hit, hits: List<Hit>, now: Long, via: String? = null) {
        // Someone else's tracker nearby is normal; trackers only alert when they follow you.
        if (best.category == Category.TRACKER) return
        if (best.listOnly || best.confidence < Prefs.alertThreshold(this, best.category)) return
        // Acknowledged from the list: listed and logged, no alert.
        if (com.rfsentinel.app.data.AlertMutes.isMuted(this, a.mac, now)) return
        val window = Prefs.dedupeWindowMs(this)
        val last = lastAlerted[a.mac] ?: 0L
        val again = now - last <= window
        val stronger = again && com.rfsentinel.app.detect.Tier.becameStrong(alertedTier[a.mac], best.tier)
        if (again && !stronger) return
        lastAlerted[a.mac] = now
        alertedTier[a.mac] = best.tier
        // The ways your watchlist entry for it says not to alert.
        val off = alertsOff(best.category, a.mac, hits)
        if (com.rfsentinel.app.esp.HeardBy.esp.within(a.mac, 60_000, now)) com.rfsentinel.app.esp.SentinelBoard.flash()
        // Spoken once per access point, not once per phrase: patrol cars sharing one network name are each said
        // (a router's 2.4 and 5 GHz radios still count as one, under the first of them to alert).
        val ap = a.isWifi && a.wifi?.client != true
        val voiceKey = if (ap) lastAlerted.entries
            .filter { it.key == a.mac || com.rfsentinel.app.detect.WifiFingerprint.sameAccessPoint(a.mac, it.key) }
            .minByOrNull { it.value }?.key else null
        AlertPlayer.play(this, best.tier, com.rfsentinel.app.util.Spoken.device(this, best, via = via, ssid = a.name.takeIf { ap }),
            off = off, voiceKey = if (stronger && voiceKey != null) "$voiceKey strong" else voiceKey)
        relayNow()
        // After the sound: the notification, the alert log and the bubble take longer than starting it does.
        NotificationHelper.sendAlert(this, a.mac, best, a.rssi, via = via, banner = AlertKind.BANNER !in off)
    }

    private fun knownAlprActive() = (Prefs.knownAlprAlerts(this) || Prefs.speedCameraAlerts(this)) &&
        Prefs.mappedCameras(this) && AlprStore.cameras.isNotEmpty()

    private fun wantsAlert(kind: com.rfsentinel.app.alpr.KnownCamera.Kind) =
        if (kind == com.rfsentinel.app.alpr.KnownCamera.Kind.ALPR) Prefs.knownAlprAlerts(this) else Prefs.speedCameraAlerts(this)

    /**
     * Warns once (per camera, per 30 minutes) when you're approaching a plate
     * reader (~20 s of travel) or a speed / red-light camera (~30 s) mapped in
     * OpenStreetMap, and getting closer.
     * Runs on the main thread with each location fix; the lookup is a cheap
     * bounding-box filter.
     */
    private fun checkKnownAlpr(loc: Location) {
        if (!knownAlprActive()) return
        val now = System.currentTimeMillis()
        val speed = if (loc.hasSpeed()) loc.speed else null
        // Search out to the larger (speed camera) radius, then apply each kind's own.
        val radius = KnownCameras.warnRadius(speed, com.rfsentinel.app.alpr.KnownCamera.Kind.SPEED)
        // Moving (~7 km/h or more): a camera facing across your way watches a cross street, not you.
        val heading = if (loc.hasBearing() && (speed ?: 0f) >= 2f) loc.bearing.toDouble() else null
        if (Prefs.speedCameraAlerts(this)) checkAverageSpeed(loc, heading, now)
        val near = KnownCameras.near(AlprStore.cameras, loc.latitude, loc.longitude, radius)
            .filter { (cam, d) ->
                wantsAlert(cam.type) && d <= KnownCameras.warnRadius(speed, cam.type) && KnownCameras.watchesYourWay(cam, heading, com.rfsentinel.app.alpr.CameraDirections.of(this, cam)) &&
                    !com.rfsentinel.app.alpr.IgnoredCameras.contains(this, cam.osmId) // silenced from the map
            }
        val nearIds = near.map { it.first.osmId }.toSet()
        alprLastDistance.keys.retainAll(nearIds)
        alprLastAlert.entries.removeAll { now - it.value >= KNOWN_ALPR_REPEAT_MS } // a long drive passes many cameras
        for ((found, d) in near) {
            val cam = com.rfsentinel.app.nav.RoadLimit.fill(found, loc)
            val prev = alprLastDistance.put(cam.osmId, d)
            // Only once a second fix shows you getting closer: a camera you just passed
            // (or one near where the scan started) mustn't warn.
            val approaching = prev != null && d < prev - 3
            if (!approaching || now - (alprLastAlert[cam.osmId] ?: 0L) < KNOWN_ALPR_REPEAT_MS) continue
            alprLastAlert[cam.osmId] = now
            val alpr = cam.type == com.rfsentinel.app.alpr.KnownCamera.Kind.ALPR
            val hit = Hit(
                Category.ALPR, if (alpr) "Known plate camera ahead" else "${cam.label} ahead", 80,
                "${cam.label}, ~${com.rfsentinel.app.util.Units.distance(d)} away" + (cam.operator?.let { ", operated by $it" } ?: "") +
                    ". Mapped in OpenStreetMap" + (if (alpr) " - it may not broadcast any signal." else "."),
                "OpenStreetMap (" + (if (alpr) "surveillance:type=ALPR" else "highway=speed_camera / enforcement") + "), ODbL"
            )
            placeAlert("alpr:" + cam.osmId, hit, com.rfsentinel.app.util.Spoken.camera(this, cam), lat = cam.lat, lon = cam.lon)
            // The same camera from another source (OpenStreetMap and an ExCam file) mustn't warn again.
            for ((other, _) in near) if (other.type == cam.type &&
                DeviceRegistry.metersBetween(cam.lat, cam.lon, other.lat, other.lon) < 100) alprLastAlert[other.osmId] = now
            break // one warning per fix is enough
        }
    }

    /**
     * Average-speed sections: measures your average from the start camera and warns (once a minute)
     * while it's over the limit; at the end, says the average.
     */
    private fun checkAverageSpeed(loc: Location, heading: Double?, now: Long) {
        if (loc.hasAccuracy() && loc.accuracy > 30f) return // a poor fix would add distance you didn't drive
        val near = KnownCameras.near(AlprStore.cameras, loc.latitude, loc.longitude, com.rfsentinel.app.alpr.AverageSpeed.PASS_M)
            .filter { (c, _) ->
                c.section != null && KnownCameras.watchesYourWay(c, heading, com.rfsentinel.app.alpr.CameraDirections.of(this, c)) &&
                    !com.rfsentinel.app.alpr.IgnoredCameras.contains(this, c.osmId)
            }
        fun v(kmh: Int) = if (com.rfsentinel.app.util.Units.imperial) Math.round(kmh / 1.609344).toInt() else kmh
        val unit = if (com.rfsentinel.app.util.Units.imperial) "mph" else "km/h"
        for (e in averageSpeed.update(loc.latitude, loc.longitude, now, near)) when (e) {
            is com.rfsentinel.app.alpr.AverageSpeed.Event.Over -> {
                val hit = Hit(Category.ALPR, "Average speed over the limit", 80,
                    "Your average since the section started is ${v(e.averageKmh)} $unit; the limit is ${v(e.limit)} $unit. " +
                        "Average-speed cameras check the time between the start and the end of the section.",
                    "Average-speed section (OpenStreetMap enforcement=average_speed / ExCam)")
                placeAlert("avgspeed", hit, "Average speed ${v(e.averageKmh)}, limit ${v(e.limit)}", lat = loc.latitude, lon = loc.longitude)
            }
            is com.rfsentinel.app.alpr.AverageSpeed.Event.Ended -> {
                Log.i(TAG, "Average-speed section ended")
                val within = e.limit == null || e.averageKmh <= e.limit
                AlertPlayer.play(this, com.rfsentinel.app.detect.Tier.of(if (within) 50 else 80),
                    "Section ended, average ${v(e.averageKmh)}" + (e.limit?.let { ", limit ${com.rfsentinel.app.util.Units.limitNumber(it)}" } ?: ""), off = alertsOff(Category.ALPR))
            }
            is com.rfsentinel.app.alpr.AverageSpeed.Event.Started -> Log.i(TAG, "Average-speed section started")
            com.rfsentinel.app.alpr.AverageSpeed.Event.Lost -> Log.i(TAG, "Average-speed section dropped: no end camera")
        }
    }

    /** Remote ID puts the drone within ~200 m of you: alert once per drone per 5 minutes. */
    private fun maybeAlertDroneOverhead(a: Advert, info: RemoteId.Info, loc: Location, now: Long) {
        if (!Prefs.categoryEnabled(this, Category.DRONE) || WhitelistCache.contains(a.mac)) return
        if (com.rfsentinel.app.data.AlertMutes.isMuted(this, a.mac, now)) return
        val hit = DroneProximity.overheadHit(info, loc.latitude, loc.longitude) ?: return
        val last = lastDroneOverhead[a.mac] ?: 0L
        if (now - last < DRONE_OVERHEAD_REPEAT_MS) return
        lastDroneOverhead[a.mac] = now
        val off = alertsOff(hit.category, a.mac)
        AlertPlayer.play(this, hit.tier, "Drone overhead", off = off)
        NotificationHelper.sendAlert(this, a.mac, hit, a.rssi, banner = AlertKind.BANNER !in off)
    }

    // ---- History & housekeeping -----------------------------------------------

    private suspend fun loadHistory(mac: String) {
        val known = AppDatabase.getInstance(this).knownDeviceDao().get(mac)
        DeviceRegistry.setKnown(mac, known)
    }

    /**
     * Keeps the CPU awake for one short slice of periodic work (a WiFi scan
     * request, a status/trace/history update). The lock is never held between
     * slices, so the phone can still deep-sleep; BLE results wake it by themselves.
     */
    private fun holdAwake() {
        runCatching { wakeLock?.acquire(WAKE_SLICE_MS) }
    }

    /** Sightings to merge into known_devices, and the pages to save ([LastHeard]), taken synchronously from memory. */
    private class HistoryBatch(val seen: List<DeviceRegistry.Snapshot>, val sessionStart: Long, val details: List<DeviceDetailsEntity>)

    /** When each device's page was last saved, and the matches it had then. */
    private val detailsSaved = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Int>>()

    /** [final]: the scan is stopping, so every page with something newer is saved. */
    private fun takeHistory(final: Boolean = false): HistoryBatch? {
        val since = lastHistoryFlush
        val now = System.currentTimeMillis()
        lastHistoryFlush = now
        // Forget long-unsaved devices (rotating addresses): one heard again is just saved again.
        detailsSaved.values.removeIf { now - it.first > 2 * DETAILS_SAVE_MS }
        // Settings › Sentinel Link: devices only a linked Sentinel heard are saved only when that's on.
        val saveLinked = Prefs.saveLinked(this)
        val seen = DeviceRegistry.summaries(since).filter {
            saveLinked || !com.rfsentinel.app.esp.HeardBy.peer.recent(it.mac) || com.rfsentinel.app.esp.HeardBy.ownRecent(it.mac)
        }
        if (seen.isEmpty()) return null
        // A page is saved when first heard, when its matches change, and otherwise every few minutes.
        val details = seen.mapNotNull { sum ->
            val (savedAt, hits) = detailsSaved[sum.mac] ?: (0L to 0)
            val due = savedAt == 0L || hits != sum.hits.hashCode() ||
                (if (final) sum.lastSeen > savedAt else now - savedAt >= DETAILS_SAVE_MS)
            if (!due) return@mapNotNull null
            val s = DeviceRegistry.get(sum.mac) ?: return@mapNotNull null
            runCatching { DeviceDetailsEntity(s.mac, now, LastHeard.toJson(LastHeard.of(this, s))) }
                .onFailure { Log.w(TAG, "Device page save failed", it) }.getOrNull()
                ?.also { detailsSaved[s.mac] = now to s.hits.hashCode() }
        }
        return HistoryBatch(seen, DeviceRegistry.sessionStart, details)
    }

    /** Merges this session's sightings into known_devices (throttled, batched). */
    private suspend fun flushHistory() {
        val since = lastHistoryFlush
        val batch = takeHistory() ?: return
        try {
            writeHistory(batch)
        } catch (e: Exception) {
            // Taking the batch moved the clock on: without this, what failed would never be written.
            lastHistoryFlush = since
            batch.details.forEach { detailsSaved.remove(it.mac) }
            throw e
        }
    }

    private suspend fun writeHistory(batch: HistoryBatch) {
        val dao = AppDatabase.getInstance(this).knownDeviceDao()
        val sessionStart = batch.sessionStart
        batch.seen.chunked(400).forEach { chunk ->
            dao.recordSightings(chunk.map { s ->
                KnownDeviceEntity(
                    mac = s.mac,
                    firstSeen = s.firstSeen,
                    lastSeen = s.lastSeen,
                    sessions = 1,
                    detectCount = 1,
                    name = s.name,
                    vendor = s.vendor,
                    deviceType = s.deviceType
                )
            }, sessionStart)
        }
        batch.details.chunked(200).forEach { AppDatabase.getInstance(this).deviceDetailsDao().upsertAll(it) }
    }

    private suspend fun pruneOldData() {
        val db = AppDatabase.getInstance(this)
        db.deviceDetailsDao().keepNewest(DETAILS_KEEP)
        val days = Prefs.retentionDays(this)
        if (days <= 0) return
        val before = System.currentTimeMillis() - days * 24L * 60 * 60 * 1000
        db.detectionDao().prune(before)
        db.knownDeviceDao().prune(before)
        db.deviceDetailsDao().pruneOrphans()
    }

    private fun startHousekeeping() {
        housekeepingJob?.cancel()
        housekeepingJob = serviceScope.launch {
            while (isActive) {
                delay(STATUS_INTERVAL_MS)
                holdAwake()
                val devices = DeviceRegistry.snapshot()
                val flagged = devices.count { d -> com.rfsentinel.app.ui.LiveWindow.alerting(d) }
                val place = runCatching { checkPlaceWatch(devices) }.onFailure { Log.w(TAG, "Place watch failed", it) }.getOrNull()
                val text = (blindNote()?.let { "$it · " } ?: "") + (if (flagged > 0) "$flagged flagged" else "Nothing flagged") +
                    " · ${devices.size} device${if (devices.size == 1) "" else "s"} nearby" + (place?.let { " · $it" } ?: "") +
                    (com.rfsentinel.app.sdr.SdrRadio.p25Hold?.let { " · holding P25 talkgroup $it" } ?: "")
                NotificationHelper.updateServiceNotification(this@ScanForegroundService, text)
                StatusWidget.updateAll(this@ScanForegroundService, devices.size, flagged)
                runCatching { TripRecorder.flush(this@ScanForegroundService) }
                    .onFailure { Log.w(TAG, "Trace flush failed", it) }
                // Settings > Data > Live export: files another mapping app can read (every 30 s).
                runCatching {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        com.rfsentinel.app.util.LiveExport.maybeWrite(this@ScanForegroundService, DeviceRegistry.sessionStart, lastLocation ?: lastFix)
                    }
                }.onFailure { Log.w(TAG, "Live export failed", it) }
                if (System.currentTimeMillis() - lastHistoryFlush >= HISTORY_FLUSH_MS) {
                    runCatching { flushHistory() }.onFailure { Log.w(TAG, "History flush failed", it) }
                }
                // Forget classification cache for devices that left.
                classified.keys.retainAll(devices.map { it.mac }.toSet())
                pruneTimestamps(System.currentTimeMillis())
                fixedPosition(System.currentTimeMillis())
                watchdog()
                regainLocation(System.currentTimeMillis())
            }
        }
    }

    /**
     * Settings › Watch this place: started and stopped with the setting, checked with each status update. Returns its state
     * for the status notification, or null when off.
     */
    private fun checkPlaceWatch(devices: List<DeviceRegistry.Snapshot>): String? {
        val now = System.currentTimeMillis()
        val here = (lastLocation ?: lastFix)?.let { it.latitude to it.longitude }
        if (!Prefs.placeWatch(this)) {
            if (placeWatch.on) {
                placeStatus("Off: ${placeWatch.learned} devices known, ${placeWatch.reports} reports", now)
                placeWatch.stop(); placeHits.clear(); placeNames.clear(); Log.i(TAG, "Place watch off")
            }
            if (placeFile.exists()) placeFile.delete()
            return null
        }
        placeWatch.settings = Prefs.placeWatchSettings(this)
        val since = Prefs.placeWatchSince(this)
        if (placeWatch.on && since != placeSince) placeWatch.stop() // turned off and on again: a new watch
        if (!placeWatch.on) {
            placeHits.clear(); placeNames.clear(); placeSince = since
            // Still on since before a restart: back to what it learned (it keeps the place: away if the phone moved).
            val kept = placeFile.takeIf { it.exists() }?.let { f -> runCatching { f.readText() }.getOrNull() }
                ?.takeIf { it.startsWith("$since\n") }?.substringAfter('\n')
            if (kept != null && placeWatch.restore(kept, now, placeFile.lastModified())) {
                placeLearnedLogged = !placeWatch.learning(now)
                Log.i(TAG, "Place watch restored: ${placeWatch.learned} known, ${(now - placeWatch.startedAt) / 60_000} min on")
                placeStatus("On again after a restart, ${placeWatch.learned} devices known", now)
            } else {
                placeWatch.start(now, here); placeLearnedLogged = false
                val learn = placeWatch.settings.learnMs / 60_000
                Log.i(TAG, "Place watch on: learning for $learn min, ${placeWatch.settings}" + if (here == null) ", no position yet" else "")
                placeStatus("On, learning for $learn min", now)
            }
            placeSavedAt = 0L
        }
        // Only what is heard here: this phone and its own hardware, or a Sentinel linked over Bluetooth (in its range). A
        // device relayed over the mesh or the internet may be far away, and so may a LoRa node: the level its packets come
        // with is the last relay's, and node lists carry none.
        val heard = com.rfsentinel.app.esp.HeardBy
        val near = devices.filter { d ->
            !com.rfsentinel.app.esp.isLoRaNode(d.mac, d.name) && com.rfsentinel.app.esp.LoRaStats.of(d.mac) == null &&
                (heard.phone.within(d.mac, PLACE_HEARD_MS, now) || heard.esp.within(d.mac, PLACE_HEARD_MS, now) ||
                    heard.usb.within(d.mac, PLACE_HEARD_MS, now) || heard.usbBt.within(d.mac, PLACE_HEARD_MS, now) ||
                    heard.peerBluetooth.within(d.mac, PLACE_HEARD_MS, now))
        }
        // Names for the reports: a device gone isn't on the list any more.
        if (placeNames.size > PLACE_NAMES_MAX) placeNames.clear()
        near.forEach { d -> placeNames[d.mac] = placeName(d) }
        val events = placeWatch.check(now, here, near.map { d -> PlaceWatch.Device(d.mac, d.rssi, d.lastSeen, d.source.name, placeKind(d)) }) {
            DeviceRegistry.linkedFrom(it)
        }
        if (!placeWatch.learning(now) && !placeLearnedLogged) {
            placeLearnedLogged = true
            Log.i(TAG, "Place watch: learned ${placeWatch.learned} devices" + if (placeWatch.place == null) ", no position" else "")
            placeStatus("Watching, ${placeWatch.learned} devices learned", now)
        }
        val byMac = near.associateBy { it.mac }
        // Reported on the pipeline thread, like every other detection.
        for (e in events) {
            val d = byMac[e.mac]
            val name = d?.let { placeName(it) } ?: placeNames[e.mac]
            pipeline.post { reportPlace(e, d, name, now) }
        }
        if (events.isNotEmpty() || now - placeSavedAt >= PLACE_SAVE_MS) {
            placeSavedAt = now
            runCatching { placeFile.writeText("$placeSince\n" + placeWatch.save()) }.onFailure { Log.w(TAG, "Place watch not saved", it) }
        }
        return when {
            placeWatch.away -> "away from the watched place"
            placeWatch.learning(now) -> "learning this place"
            else -> "watching this place"
        }
    }

    private fun placeName(d: DeviceRegistry.Snapshot) = d.name ?: d.vendor ?: d.deviceType.takeIf { it.isNotBlank() }

    /** [PlaceWatch.Device.kind]. Random static addresses mostly stay, but Apple's Find My devices change them every 15 minutes. */
    private fun placeKind(d: DeviceRegistry.Snapshot): String? {
        val fixed = when (d.addressType) {
            com.rfsentinel.app.detect.AddressType.PUBLIC, com.rfsentinel.app.detect.AddressType.WIFI_GLOBAL -> true
            com.rfsentinel.app.detect.AddressType.RANDOM_STATIC -> d.vendor?.startsWith("Apple") != true
            else -> false
        }
        return if (fixed) null else "${d.source} ${d.vendor.orEmpty()}"
    }

    private fun placeHow(who: String) = "${PlaceWatch.SOURCE} on $who (Settings › What to detect › Trackers & followers)"

    /**
     * A Watch this place report. A new device gets a "New device" match for [PLACE_HIT_MS]: it alerts, is logged and goes to
     * linked Sentinels and the mesh through the usual pipeline. One back or moving alerts, one gone is logged; both go to
     * linked Sentinels and the mesh as place reports ([placeOutbox]). Whitelisted devices are left out.
     */
    private fun reportPlace(e: PlaceWatch.Event, d: DeviceRegistry.Snapshot?, name: String?, now: Long) {
        if (WhitelistCache.contains(e.mac)) return
        Log.i(TAG, "Place watch: ${e.kind.name.lowercase()}, ${e.source}, ${e.value}")
        val how = placeHow(com.rfsentinel.app.link.LinkStore.myName(this))
        if (e.kind == PlaceWatch.Kind.NEW) {
            val what = name ?: "A device"
            placeHits[e.mac] = now to Hit(Category.CUSTOM, "New device: $what", 70,
                "$what wasn't around while RF Sentinel learned the watched place, and was heard twice within a minute, at ${e.rssi} dBm.", how)
            classified.remove(e.mac) // its next advert picks the match up
            return
        }
        val codec = com.rfsentinel.app.link.MeshCodec
        val note = com.rfsentinel.app.link.MeshCodec.PlaceNote(when (e.kind) {
            PlaceWatch.Kind.GONE -> codec.PLACE_GONE
            PlaceWatch.Kind.BACK -> codec.PLACE_BACK
            else -> codec.PLACE_MOVED
        }, e.mac, e.rssi, e.value, name)
        val hit = placeNoteHit(note, "here", how) ?: return
        reportAttack(e.mac, e.source, hit, name, "place:${e.kind}:${e.mac}", placeSpoken(note), now,
            d?.let { com.rfsentinel.app.esp.HeardBy.tag(it.mac, it.source) })
        if (sharing()) placeOutbox.add(note, note.kind != codec.PLACE_GONE, SystemClock.elapsedRealtime())
    }

    /** Watch this place's state (on, learned, off): logged, and told to the linked Sentinels. */
    private fun placeStatus(text: String, now: Long) {
        val note = com.rfsentinel.app.link.MeshCodec.PlaceNote(com.rfsentinel.app.link.MeshCodec.PLACE_STATUS, null, 0, 0, text)
        placeNoteHit(note, "here", placeHow(com.rfsentinel.app.link.LinkStore.myName(this)))?.let { hit ->
            pipeline.post { reportAttack("PLACE", "BLE", hit, null, "place:status", hit.label, now, null) }
        }
        if (sharing()) placeOutbox.add(note, false, SystemClock.elapsedRealtime())
    }

    /** What a place report says, [where] it was made: "here", or "at Pixel's watched place". */
    private fun placeNoteHit(n: com.rfsentinel.app.link.MeshCodec.PlaceNote, where: String, how: String): Hit? {
        val codec = com.rfsentinel.app.link.MeshCodec
        val what = n.text ?: n.mac ?: "A device"
        fun t(secs: Int) = if (secs < 120) "$secs s" else "${secs / 60} min"
        return when (n.kind) {
            codec.PLACE_GONE -> Hit(Category.CUSTOM, "Gone: $what", 30,
                "$what (${n.mac}) was heard $where at ${n.rssi} dBm, and not for ${t(n.value)} now.", how)
            codec.PLACE_BACK -> Hit(Category.CUSTOM, "Back: $what", 70,
                "$what (${n.mac}) is back $where after ${t(n.value)} away, at ${n.rssi} dBm.", how)
            codec.PLACE_MOVED -> Hit(Category.CUSTOM, "Moving: $what", 70,
                "$what (${n.mac}) $where: its signal kept jumping, now from ${n.value} to ${n.rssi} dBm. " +
                    "It was moved, or someone carries it.", how)
            codec.PLACE_STATUS -> n.text?.let { Hit(Category.CUSTOM, "Watch this place: $it", 30, "Watch this place $where: $it.", how) }
            else -> null
        }
    }

    private fun placeSpoken(n: com.rfsentinel.app.link.MeshCodec.PlaceNote) = when (n.kind) {
        com.rfsentinel.app.link.MeshCodec.PLACE_BACK -> "Device back"
        com.rfsentinel.app.link.MeshCodec.PLACE_MOVED -> "Device moving"
        else -> "Watch this place"
    }

    /** Another Sentinel's Watch this place reports (pipeline thread): alerted (or only logged when its way is muted) like ours. */
    private fun placeIn(m: com.rfsentinel.app.link.MeshCodec.Message, from: String, path: com.rfsentinel.app.link.PhoneLink.Path) {
        val alerts = com.rfsentinel.app.link.LinkStore.alerts(this, path)
        // The same packet may come over the mesh and the internet both; one that is only logged doesn't count.
        if ((m.origin to m.counter) in placeSeen) return
        if (alerts) placeSeen.add(m.origin to m.counter)
        if (placeSeen.size > 256) placeSeen.remove(placeSeen.first())
        val now = System.currentTimeMillis()
        val via = when (path) {
            com.rfsentinel.app.link.PhoneLink.Path.BLUETOOTH -> from
            com.rfsentinel.app.link.PhoneLink.Path.MESH -> "$from · mesh"
            com.rfsentinel.app.link.PhoneLink.Path.NET -> "$from · internet"
        }
        for (n in m.place.orEmpty()) {
            if (n.mac != null && WhitelistCache.contains(n.mac)) continue
            val hit = placeNoteHit(n, "at $from's watched place", placeHow(from)) ?: continue
            val mac = n.mac ?: "PLACE"
            if (alerts) reportAttack(mac, "BLE", hit, n.text, "place:${m.origin}:${n.kind}:$mac", "$from: ${placeSpoken(n)}", now, via)
            else logDetection(mac, "BLE", hit, now, lastLocation?.latitude, lastLocation?.longitude, deviceName = n.text, heardBy = via)
        }
    }

    /** The place reports, or alerts, not sent [way] yet, in one packet, or null with none. */
    @Suppress("UNCHECKED_CAST")
    private fun notePacket(box: NoteOutbox<*>, way: Int, now: Long, lat: Double, lon: Double): ByteArray? {
        val tick = SystemClock.elapsedRealtime()
        if (!box.waiting(way, tick)) return null
        val link = com.rfsentinel.app.link.LinkStore
        val key = link.groupKey(this) ?: return null
        val codec = com.rfsentinel.app.link.MeshCodec
        val name = link.myName(this)
        val notes = box.take(way, codec.MAX_BODY - codec.baseSize(!lat.isNaN(), name), tick)
        if (notes.isEmpty()) return null
        val counter = link.nextMeshCounter(this)
        return if (box === airOutbox) codec.sealAir(codec.messageKey(key), link.myId(this), counter, now, lat, lon, name, notes as List<AirNote>)
        else codec.sealPlace(codec.messageKey(key), link.myId(this), counter, now, lat, lon, name, notes as List<com.rfsentinel.app.link.MeshCodec.PlaceNote>)
    }

    /**
     * Drops per-address timestamps old enough to make no difference any more (an entry past its window acts
     * the same as none), so a long scan past thousands of rotating addresses doesn't keep every one of them.
     */
    @VisibleForTesting
    internal fun pruneTimestamps(now: Long) {
        val alertKeep = maxOf(Prefs.dedupeWindowMs(this), RADAR_HOLD_MS)
        lastAlerted.entries.removeAll { now - it.value > alertKeep }
        alertedTier.keys.retainAll(lastAlerted.keys)
        lastLogged.entries.removeAll { now - it.value.first >= LOG_THROTTLE_MS }
        lastDroneOverhead.entries.removeAll { now - it.value >= DRONE_OVERHEAD_REPEAT_MS }
        // These belong to the pipeline thread.
        pipeline.post {
            followMuted.removeAll { DeviceRegistry.get(it) == null }
            espHits.entries.removeAll { now - it.value.first >= ESP_HIT_TTL_MS }
            probeHits.entries.removeAll { now - it.value.first >= ESP_HIT_TTL_MS }
        }
    }

    // ---- Watchdog ----------------------------------------------------------------

    @Volatile private var lastBleResultAt = 0L
    @Volatile private var lastWifiResultAt = 0L
    @Volatile private var bleStartedAt = 0L
    @Volatile private var wifiStartedAt = 0L
    /** Set when the watchdog restarted a scanner; cleared by its next result. */
    @Volatile private var bleWatchdogRestartAt: Long? = null
    @Volatile private var wifiWatchdogRestartAt: Long? = null
    /** Silence allowed before a restart; doubles after each restart that brought nothing back. */
    @Volatile private var bleSilenceMs = BLE_SILENCE_MS
    @Volatile private var wifiSilenceMs = WIFI_SILENCE_MS
    /** Bluetooth results since the last watchdog tick, for [bleRate]. */
    private val bleResults = java.util.concurrent.atomic.AtomicInteger()
    private val bleRate = BleRateWatch()
    private var rateTickAt = 0L
    private var wasInteractive = false
    /** When the screen last came on, and whether the unfiltered scan was checked since. */
    private var screenOnAt = 0L
    private var screenOnChecked = true

    /** Results came back after a restart: the scanner really was stuck, so say so. */
    private fun onRecovered(which: String, restartAt: Long, now: Long) {
        if (now - restartAt <= 90_000L) {
            Log.i(TAG, "Watchdog: $which scan recovered after restart")
            lastWatchdogRestart = restartAt to which
        }
    }

    /**
     * A scanner that goes silent is restarted. Android (or a phone maker's battery
     * manager) can stop delivering results without reporting an error - the scan
     * looks alive but nothing arrives until it's restarted. Nearly every place has
     * some Bluetooth or WiFi around, so minutes of silence mean a stuck scanner.
     * Skipped with the screen off: Android pauses unfiltered BLE scans then by design.
     */
    private fun watchdog() {
        val now = System.currentTimeMillis()
        val interactive = (getSystemService(POWER_SERVICE) as PowerManager).isInteractive
        val adapterOn = runCatching {
            (getSystemService(BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter?.isEnabled == true
        }.getOrDefault(false)
        // No location access and nothing heard since the scan started: not stuck, and a restart can't help ([onForegroundType]
        // starts both again once the access comes).
        val bleBlind = fgsLocation == false && lastBleResultAt < bleStartedAt
        val wifiBlind = fgsLocation == false && lastWifiResultAt < wifiStartedAt
        if (interactive && adapterOn && bleWanted() && !bleBlind &&
            now - maxOf(lastBleResultAt, bleStartedAt) > bleSilenceMs
        ) {
            Log.w(TAG, "Watchdog: no Bluetooth results for ${(now - maxOf(lastBleResultAt, bleStartedAt)) / 1000} s - restarting the scan")
            com.rfsentinel.app.util.HwLogs.phone.log("Watchdog: no Bluetooth results for ${(now - maxOf(lastBleResultAt, bleStartedAt)) / 1000} s - restarting the scan")
            // A quiet area isn't a stuck scanner: back off while restarts bring nothing.
            if (bleWatchdogRestartAt != null) bleSilenceMs = (bleSilenceMs * 2).coerceAtMost(MAX_SILENCE_MS)
            bleWatchdogRestartAt = now
            android.os.Handler(Looper.getMainLooper()).post { bleEngine.stop(); startBle() }
        }
        // Throttled rather than silent: results still trickle in, at a tenth of the usual rate.
        val count = bleResults.getAndSet(0)
        val span = now - rateTickAt
        rateTickAt = now
        val bleRunning = adapterOn && bleWanted() && bleEngine.isScanning() && !bleBlind
        var restarted = bleWatchdogRestartAt == now
        if (interactive && wasInteractive && bleRunning && !restarted) {
            if (bleRate.tick(count, span, now)) {
                Log.w(TAG, "Watchdog: Bluetooth results down to %.1f/s - restarting the scan".format(count * 1000.0 / span))
                com.rfsentinel.app.util.HwLogs.phone.log("Watchdog: Bluetooth results down to %.1f/s - restarting the scan".format(count * 1000.0 / span))
                android.os.Handler(Looper.getMainLooper()).post { bleEngine.stop(); startBle() }
                restarted = true
            }
        } else if (!bleRunning || restarted) bleRate.reset()
        // With the screen off the baseline learned with it on is kept, so a scan that doesn't come back is still spotted.
        if (interactive && !wasInteractive) { screenOnAt = now; screenOnChecked = false }
        // Screen back on: Android should resume the unfiltered scan by itself, but it can stay paused while the
        // filtered one keeps running - alerts still come, the list stays empty. Nothing unfiltered since: restart once.
        if (interactive && !screenOnChecked && now - screenOnAt >= SCREEN_ON_CHECK_MS) {
            screenOnChecked = true
            if (bleRunning && !restarted && bleEngine.lastUnfilteredAt < screenOnAt && now - bleStartedAt >= SCREEN_ON_CHECK_MS) {
                Log.w(TAG, "Watchdog: no unfiltered Bluetooth results since the screen came on - restarting the scan")
                com.rfsentinel.app.util.HwLogs.phone.log("Watchdog: no unfiltered Bluetooth results since the screen came on - restarting the scan")
                android.os.Handler(Looper.getMainLooper()).post { bleEngine.stop(); startBle() }
            }
        }
        wasInteractive = interactive
        val wifiOn = runCatching { (applicationContext.getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager).isScanAlwaysAvailable ||
            (applicationContext.getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager).isWifiEnabled }.getOrDefault(false)
        if (wifiOn && wifiWanted() && !wifiBlind && !wifiEngine.heldByCar &&
            now - maxOf(lastWifiResultAt, wifiStartedAt) > maxOf(wifiSilenceMs, 4 * Prefs.scanIntervalMs(this))
        ) {
            Log.w(TAG, "Watchdog: no WiFi results - restarting the WiFi scan")
            com.rfsentinel.app.util.HwLogs.phone.log("Watchdog: no WiFi results - restarting the WiFi scan")
            if (wifiWatchdogRestartAt != null) wifiSilenceMs = (wifiSilenceMs * 2).coerceAtMost(MAX_SILENCE_MS)
            wifiWatchdogRestartAt = now
            android.os.Handler(Looper.getMainLooper()).post { wifiEngine.stop(); startWifiPolling() }
        }
    }

    /**
     * Fake-cell-tower check every 15 s: reads the cells the phone already sees
     * (passive, no extra permission beyond location). Probable signs alert like a
     * device match; weak ones are only written to the match history.
     */
    private fun startCellChecks() {
        cellJob?.cancel()
        if (!ownOn() || !Prefs.categoryEnabled(this, Category.CELL_ANOMALY) || !hasFineLocation()) return
        val monitor = cellMonitor ?: CellMonitor(this).also { cellMonitor = it }
        cellJob = serviceScope.launch {
            while (isActive) {
                runCatching { monitor.check() }.getOrNull().orEmpty().forEach { onCellAnomaly(it) }
                checkServingCellChange()
                delay(CELL_CHECK_MS)
            }
        }
    }

    /** Serving cell of the previous check, for the optional "cell tower changed" alert. */
    private var lastServing: com.rfsentinel.app.detect.CellAnalyzer.Cell? = null

    /**
     * Optional (Settings): says so each time the phone moves to another serving cell.
     * A switch while you stand still is the classic sign of a fake tower pulling phones in.
     */
    private fun checkServingCellChange() {
        val serving = CellTowerStore.current.firstOrNull { it.registered && it.cellId != null } ?: return
        val prev = lastServing
        lastServing = serving
        if (prev == null || prev.key == serving.key || !Prefs.cellChangeAlerts(this)) return
        val now = System.currentTimeMillis()
        val detail = "Your phone moved from ${prev.rat.label} cell ${prev.cellId} (area ${prev.area ?: "?"}) to " +
            "${serving.rat.label} cell ${serving.cellId} (area ${serving.area ?: "?"})" +
            (serving.operator?.let { " on $it" } ?: "") + (serving.dbm?.let { ", $it dBm" } ?: "") +
            ". Normal while moving; a change while you're parked is worth a look."
        val hit = Hit(Category.CELL_ANOMALY, "Cell tower changed", 30, detail, "Android cell info")
        placeAlert("cellchange", hit, "Cell tower changed")
        val loc = lastLocation
        logDetection("CELL " + serving.key, "CELL", hit, now, loc?.latitude, loc?.longitude,
            rssi = serving.dbm ?: 0)
    }

    /**
     * A strong two-way radio transmission on a normally quiet public-safety channel, from
     * an RTL-SDR ([com.rfsentinel.app.sdr.RadioWatch]): logged, and an alert when it clears
     * the alert threshold. Only signal strength is known - nothing that was said.
     */
    private fun onRadio(e: com.rfsentinel.app.sdr.RadioWatch.Event, via: String? = null, quiet: Boolean = false) {
        val now = System.currentTimeMillis()
        if (via == null && sharing()) linkOutbox?.addRadio(LinkCodec.Radio(e.freqHz, e.snrDb, e.band.label, e.band.startHz, e.band.endHz,
            e.band.kind.name, e.confidence, e.target?.label, e.repeat, e.tdma, now))
        // Bluetooth has it with the batch.
        if (via == null && !e.repeat) shareAir(radioNote(e), urgent = false, skip = com.rfsentinel.app.link.PlaceOutbox.BLUETOOTH)
        if (!Prefs.categoryEnabled(this, Category.RADIO)) return
        // The main screen's TETRA bar and its beeps: this phone's own dongles only.
        if (via == null) com.rfsentinel.app.sdr.TetraWatch.heard(e, now)
        val tetra = e.tdma && e.band.kind == com.rfsentinel.app.sdr.RadioWatch.Kind.TETRA
        val proximity = com.rfsentinel.app.sdr.RadioWatch.proximity(e.snrDb)
        // Who uses this frequency: a watched frequency's own label, the imported list, or RadioReference.
        val named = com.rfsentinel.app.sdr.FreqNames.lookup(e.freqHz, Prefs.radioMatchKhz(this) * 1000L)
        val name = e.target?.label ?: named?.name
        if (named == null && com.rfsentinel.app.sdr.RadioReference.ready(this)) (lastLocation ?: lastFix)?.let { l ->
            serviceScope.launch { com.rfsentinel.app.sdr.RadioReference.refreshAround(this@ScanForegroundService, l.latitude, l.longitude) }
        }
        val threshold = Prefs.alertThreshold(this, Category.RADIO)
        val trend = com.rfsentinel.app.sdr.RadioLog.observe(e, name, Prefs.radioTrendDb(this), now)
        val firstNet = e.band.kind == com.rfsentinel.app.sdr.RadioWatch.Kind.FIRSTNET
        val cell = firstNet || e.band.kind == com.rfsentinel.app.sdr.RadioWatch.Kind.CELLULAR_UPLINK
        if (trend != null && e.confidence >= threshold && via == null && AlertKind.VOICE !in alertsOff(Category.RADIO)) {
            AlertPlayer.callout(this, (if (cell) "Cellular signal " else "Radio ${spokenMhz(e.freqHz)} ") +
                if (trend == com.rfsentinel.app.sdr.RadioLog.Trend.CLOSER) "getting closer" else "moving away",
                com.rfsentinel.app.util.VoiceQueue.PROBABLE)
        }
        if (e.repeat) return // same channel within 2 minutes: list and trend only, no new log entry or alert
        val near = if (tetra) proximity.lowercase() else when {
            e.snrDb >= com.rfsentinel.app.sdr.RadioWatch.VERY_CLOSE_DB -> "very close"
            e.snrDb >= com.rfsentinel.app.sdr.RadioWatch.CLOSER_DB -> "close"
            else -> "nearby"
        }
        val heardBy = via?.let { "Heard by $it (Sentinel Link): \"$near\" is from that phone. " } ?: ""
        val detail = heardBy + "A radio transmitted on ${e.mhz} MHz (${e.band.label}), ${e.snrDb} dB above the noise - $near. " +
            (named?.let { "Matches ${"%.4f".format(java.util.Locale.US, it.hz / 1e6)} MHz: ${it.name} (${it.source}). " } ?: "") +
            when (e.band.kind) {
                com.rfsentinel.app.sdr.RadioWatch.Kind.PUBLIC_SAFETY_MOBILE ->
                    "Public-safety radios (police, fire, EMS) transmit on this band; not proof of who it is."
                com.rfsentinel.app.sdr.RadioWatch.Kind.TETRA -> if (e.tdma)
                    "It came in TETRA time-slot bursts: " + (if (e.band == com.rfsentinel.app.sdr.RadioWatch.TETRA_BAND)
                        "an emergency-services (police, fire, ambulance) TETRA handset or car radio. "
                    else "a TETRA handset or car radio. Who uses this band depends on the country: often transport, airports or industry. ") +
                        "Encrypted, nothing decoded; not proof of who it is."
                else "TETRA handsets transmit on this band, but this signal had no TETRA time slots; a weak sign on its own."
                com.rfsentinel.app.sdr.RadioWatch.Kind.TARGET -> "One of the frequencies you watch (Settings > RTL-SDR radio)."
                com.rfsentinel.app.sdr.RadioWatch.Kind.CUSTOM -> "A band you added in Settings > RTL-SDR radio."
                else -> (if (e.tdma) "It came in time-slot bursts like a DMR handset's (a P25 Phase 2 radio looks the same). Nothing decoded. " else "") +
                    if (e.p25Nac != null) "" else "Police use this band, but so do businesses, schools and transit; a weak sign on its own."
            } + (e.p25Nac?.let { " It decoded as P25, the digital radio police, fire and EMS use (network access code %03X): a P25 radio, not just any transmitter. Voice not decoded; not proof of who it is.".format(it) } ?: "")
        val cellDetail = if (firstNet) heardBy + "Something is transmitting on Band 14 (${e.mhz} MHz), " +
            "${e.snrDb} dB above the quiet level - $near. Band 14 is the public-safety LTE block: FirstNet phones, car routers " +
            "and body cameras of police, fire and EMS. AT&T phones can use it when it has room, so it's a sign, not proof. " +
            "Signal strength only, nothing decoded. It matters most when it travels with you."
        else heardBy + "A cellular transmitter is on the air nearby on ${e.mhz} MHz (${e.band.label}), " +
            "${e.snrDb} dB above the quiet level - $near. Something is transmitting on the phone / modem side of an " +
            "LTE band: a phone, but also a vehicle modem, a Cradlepoint-style router or a camera with a SIM. Signal " +
            "strength only, nothing decoded - it can't tell devices or carriers apart. On its own it means little " +
            "(phones are everywhere); it matters most when it travels with you or lines up with a device flagged over Wi-Fi / Bluetooth."
        val label = when {
            firstNet -> "FirstNet transmitter nearby (Band 14)"
            cell -> "Cellular transmitter nearby (LTE uplink)"
            name != null -> "Radio transmitting: $name"
            tetra -> "TETRA radio transmitting · $proximity"
            e.tdma -> "${e.slots} radio transmitting nearby"
            e.p25Nac != null -> "P25 radio transmitting nearby"
            else -> "Two-way radio transmitting nearby"
        } + (via?.let { " · via $it" } ?: "")
        val hit = Hit(Category.RADIO, label, e.confidence, if (cell) cellDetail else detail, when {
            e.tdma -> "SDR signal strength and ${e.slots} burst timing (no decoding)"
            e.p25Nac != null -> "SDR signal strength and a P25 frame header (no voice)"
            else -> "SDR signal strength (no decoding)"
        })
        // Spoken: the frequency (and its name) when that's on, else the short phrase.
        val spoken = when {
            cell -> "Cellular transmitter nearby"
            Prefs.radioSpeakFreq(this) -> (if (e.tdma) "${e.slots} radio " else "Radio ") + spokenMhz(e.freqHz) + (name?.let { ", $it" } ?: "")
            tetra -> "TETRA radio, ${proximity.lowercase()}"
            e.tdma -> "${e.slots} radio nearby"
            e.p25Nac != null -> "P25 radio nearby"
            else -> "Radio transmitting nearby"
        } + (via?.let { ", via $it" } ?: "")
        radioDetection(hit, "RADIO " + e.mhz + " MHz", e.snrDb, now, "radio:" + e.freqHz, spoken, e.confidence >= threshold && !quiet, via)
    }

    /** A radio [hit] into the detection history (tagged with where you are), and alerted when [alert]. [talkgroup]: a P25
     *  alert, which also follows Settings › RTL-SDR radio › Talkgroup alerts. */
    /** [at]: where the transmitter itself is when it said so (its GPS); otherwise placed where you are. */
    private fun radioDetection(hit: Hit, mac: String, rssi: Int, now: Long, key: String, spoken: String, alert: Boolean,
                               via: String? = null, talkgroup: Boolean = false, at: Pair<Double, Double>? = null) {
        val loc = lastLocation
        if (via == null || Prefs.saveLinked(this))
            logDetection(mac, "SDR", hit, now, at?.first ?: loc?.latitude, at?.second ?: loc?.longitude, rssi = rssi, heardBy = via?.let { "via $it" })
        // Dismissed from the list (swiped left): logged, no alert.
        if (!alert) return
        placeAlert(key, hit, spoken, alertsOff(hit.category) + (if (talkgroup) Prefs.p25AlertsOff(this) else emptySet()),
            lat = at?.first, lon = at?.second)
    }

    /**
     * Every alert that isn't about a device heard now goes through here, so all of them behave alike: muted or
     * swiped away from the list means quiet, the same banner and card, the same place to open
     * ([com.rfsentinel.app.ui.AlertTarget]), listed under Alerts on the main screen, then [spoken] as its chips allow.
     */
    private fun placeAlert(key: String, hit: Hit, spoken: String?, off: Set<AlertKind> = alertsOff(hit.category),
                           lat: Double? = null, lon: Double? = null, shown: String? = null) {
        if (com.rfsentinel.app.data.AlertMutes.isMuted(this, key)) return
        if (spoken != null) AlertPlayer.play(this, hit.tier, spoken, off = off)
        NotificationHelper.sendMapAlert(this, key, hit, lat = lat, lon = lon, banner = AlertKind.BANNER !in off, shown = shown)
    }

    /** The name of the P25 system on [log], if it has one. Read as the radio reports: the SDR may be on another system by the time the alert is made. */
    private fun p25Net(log: com.rfsentinel.app.sdr.P25Log = com.rfsentinel.app.sdr.SdrRadio.p25Log): String? =
        log.summary().site?.let { com.rfsentinel.app.sdr.P25Services.systemName(this, "%03X".format(it.sysId)) }

    /** What is around you now, for [com.rfsentinel.app.sdr.P25Link]: devices in range that aren't whitelisted, and tire sensors that aren't your car's. */
    private fun aroundNow(now: Long): List<String> {
        val own = Prefs.tpmsOwn(this)
        return DeviceRegistry.snapshot(now)
            .filter { com.rfsentinel.app.ui.LiveWindow.inRange(it, now) && !WhitelistCache.contains(it.mac) }.map { it.mac } +
            com.rfsentinel.app.sdr.SdrRadio.tpmsRecent.filterValues { now - it.lastSeen <= com.rfsentinel.app.sdr.P25Link.SENSOR_MS }
                .keys.map { "tpms:$it" }.filter { it !in own }
    }

    /** A call started on a P25 talkgroup: reported when it is one you watch (Settings > RTL-SDR radio). [net]: its system's name. */
    private fun onP25Call(tg: Int, log: com.rfsentinel.app.sdr.P25Log, net: String?) {
        if (!Prefs.categoryEnabled(this, Category.RADIO)) return
        checkP25Unusual()
        val watched = com.rfsentinel.app.sdr.P25Log.watched(Prefs.p25Talkgroups(this))
        // A patch: watched when it carries a watched talkgroup.
        val patchOf = if (tg in watched) null else log.members(tg).firstOrNull { it in watched }
        val name = watched[patchOf ?: tg] ?: return
        val row = log.rows().firstOrNull { it.tg == tg }
        val called = name.ifEmpty { "talkgroup ${patchOf ?: tg}" }
        val detail = (if (patchOf != null) "A call started on P25 talkgroup $patchOf${if (name.isNotEmpty()) " ($name)" else ""}, one you watch, " +
            "patched with others as supergroup $tg. " else "A call started on P25 talkgroup $tg${if (name.isNotEmpty()) " ($name)" else ""}, one you watch. ") +
            (row?.lastSource?.let { "Radio $it keyed up. " } ?: "") +
            (if (row?.emergency == true) "Marked as an emergency call. " else "") +
            (if (row?.encrypted == true) "Encrypted. " else "") +
            (net?.let { "System: $it. " } ?: "") +
            "Heard on the site's control channel: the radios may be anywhere the site covers, not necessarily near you."
        val hit = Hit(Category.RADIO, "Talkgroup active: $called" + (net?.let { " · $it" } ?: ""), P25_CONFIDENCE, detail, "P25 control channel (signalling only, no voice)")
        shareAir(AirNote(AirNote.TALKGROUP, 0, 0, P25_CONFIDENCE, 0, called), urgent = true)
        radioDetection(hit, "P25 TG $tg", 0, System.currentTimeMillis(), "p25:$tg", "Talkgroup $called active",
            P25_CONFIDENCE >= Prefs.alertThreshold(this, Category.RADIO), talkgroup = true)
    }

    /** A call started on a channel of the Uniden scanner (Settings › Hardware › Uniden scanner). */
    private fun onScannerCall(c: com.rfsentinel.app.sdr.Uniden.Call) {
        if (!Prefs.categoryEnabled(this, Category.RADIO)) return
        val n = c.now
        val detail = "Your Uniden scanner receives a call on ${c.name}" + (n.department.ifEmpty { n.system }.ifEmpty { null }?.let { ", $it" } ?: "") + ". " +
            (n.service.ifEmpty { null }?.let { "Service: $it. " } ?: "") + (n.radio?.let { "Radio $it. " } ?: "") +
            (if (n.near) "Found by Close Call, which only picks up strong signals: it is probably near you."
            else "Scanners hear far: the radios may be anywhere the system covers, not necessarily near you.")
        val hit = Hit(Category.RADIO, "Scanner: ${c.name}", P25_CONFIDENCE, detail, "Uniden scanner on USB")
        shareAir(AirNote(AirNote.SCANNER, 0, 0, P25_CONFIDENCE, 0, c.name), urgent = true)
        radioDetection(hit, "Scanner" + (n.tg?.let { " TG $it" } ?: n.mhz?.let { " $it MHz" } ?: ""), 0, System.currentTimeMillis(), c.key,
            "Scanner, ${c.name}", P25_CONFIDENCE >= Prefs.alertThreshold(this, Category.RADIO))
    }

    private val pagerAlertAt = HashMap<String, Long>()

    /**
     * A page matching the watch list (Settings > RTL-SDR radio). Stays out of the detection history, and its text out of
     * the alert log: pages are memory only. Paging networks repeat a page, so one watch alerts once per [PAGER_ALERT_GAP_MS].
     */
    private fun onPagerPage(page: com.rfsentinel.app.sdr.PagerLog.Page) {
        if (!Prefs.categoryEnabled(this, Category.RADIO)) return
        val rules = com.rfsentinel.app.sdr.PagerRules
        val watch = rules.match(rules.watches(Prefs.pagerWatch(this)), page) ?: return
        val key = "pager:" + (watch.capcode ?: watch.words)
        val now = System.currentTimeMillis()
        if (now - (pagerAlertAt[key] ?: 0L) < PAGER_ALERT_GAP_MS) return
        if (P25_CONFIDENCE < Prefs.alertThreshold(this, Category.RADIO) || com.rfsentinel.app.data.AlertMutes.isMuted(this, key, now)) return
        pagerAlertAt[key] = now
        val called = watch.name.ifEmpty { "capcode ${watch.capcode}" }
        val hit = Hit(Category.RADIO, "Pager watch: $called", P25_CONFIDENCE,
            "A page matched your watch. Read it in Tools › Pager messages.", "Pager messages")
        placeAlert(key, hit, "Pager watch $called", alertsOff(hit.category) + Prefs.pagerAlertsOff(this),
            shown = page.text.takeIf { it.isNotEmpty() && Prefs.pagerAlertText(this) })
    }

    /** A call's radio heard strongly on the site's input: it is keying up close to you. */
    private fun onP25Input(call: com.rfsentinel.app.sdr.P25History.Call, hz: Long, snr: Int, net: String?) {
        if (!Prefs.categoryEnabled(this, Category.RADIO)) return
        val now = System.currentTimeMillis()
        // The devices around right now (not your whitelisted ones): one that's here each time this radio is may ride with it.
        call.source?.let { radio ->
            com.rfsentinel.app.sdr.P25Link.heard(radio, aroundNow(now), now)
        }
        val min = Prefs.radioMinSnr(this)
        val confidence = p25InputConfidence(snr, min)
        val name = call.tg?.let { com.rfsentinel.app.sdr.P25Log.watched(Prefs.p25Talkgroups(this))[it]?.ifEmpty { null } }
        val called = name ?: call.tg?.let { "talkgroup $it" } ?: "a private call"
        val near = when { snr >= 40 -> "very close"; snr >= 30 -> "close"; else -> "nearby" }
        val mhz = "%.4f".format(java.util.Locale.US, hz / 1e6)
        val detail = "Radio ${call.source} keyed up on $called and was heard on the site's input ($mhz MHz), $snr dB above the " +
            "noise - $near. On the input only radios transmit, so this one is near you, not just somewhere the site covers." +
            (if (call.emergency) " Marked as an emergency call." else "") + (if (call.encrypted) " Encrypted." else "") +
            (net?.let { " System: $it." } ?: "")
        val hit = Hit(Category.RADIO, "P25 radio keyed up $near: $called" + (net?.let { " · $it" } ?: ""), confidence, detail,
            "P25 control channel grant + SDR signal strength on the input (no voice)")
        radioDetection(hit, "P25 radio ${call.source}", snr, now, "p25in:${call.tg ?: call.target}",
            "Radio keyed up $near, $called" + (net?.let { ", $it" } ?: ""), confidence >= Prefs.alertThreshold(this, Category.RADIO), talkgroup = true)
    }

    private val p25NearbyAt = HashMap<Int, Long>()

    /**
     * A radio heard calling the site on the control channel's input with nobody talking (switched on, changing talkgroup,
     * status or data): strong enough to be near you. One report per radio per [P25_NEARBY_GAP_MS].
     */
    private fun onP25Nearby(msg: com.rfsentinel.app.sdr.P25Tsbk.Inbound, snr: Int, tg: Int?, net: String?) {
        if (!Prefs.categoryEnabled(this, Category.RADIO)) return
        val now = System.currentTimeMillis()
        if (now - (p25NearbyAt[msg.radio] ?: 0L) < P25_NEARBY_GAP_MS) return
        p25NearbyAt[msg.radio] = now
        if (p25NearbyAt.size > 500) p25NearbyAt.entries.removeAll { now - it.value >= P25_NEARBY_GAP_MS }
        com.rfsentinel.app.sdr.P25Link.heard(msg.radio, aroundNow(now), now)
        val min = Prefs.radioMinSnr(this)
        val confidence = p25InputConfidence(snr, min)
        val name = tg?.let { com.rfsentinel.app.sdr.P25Log.watched(Prefs.p25Talkgroups(this))[it]?.ifEmpty { null } }
        val on = name ?: tg?.let { "talkgroup $it" }
        val near = when { snr >= 40 -> "very close"; snr >= 30 -> "close"; else -> "nearby" }
        val detail = "Radio ${msg.radio} sent the site a ${msg.kind}, heard on the control channel's input $snr dB above the noise - $near. " +
            "Nobody was talking: radios send these on their own (switching on, changing talkgroup, status, data). On the input " +
            "only radios transmit, so this one is near you." + (on?.let { " Its talkgroup: $it." } ?: "") + (net?.let { " System: $it." } ?: "")
        val hit = Hit(Category.RADIO, "P25 radio $near" + (on?.let { ": $it" } ?: "") + (net?.let { " · $it" } ?: ""), confidence, detail,
            "P25 control channel input + SDR signal strength (no voice)")
        radioDetection(hit, "P25 radio ${msg.radio}", snr, now, "p25radio:${msg.radio}",
            "P25 radio $near" + (net?.let { ", $it" } ?: ""), confidence >= Prefs.alertThreshold(this, Category.RADIO), talkgroup = true)
    }

    /**
     * A P25 or DMR radio sent its own GPS position. Listed at that spot every time it updates; alerted once per
     * [P25_NEARBY_GAP_MS] per radio when it is close to you. No fix of yours yet: listed, distance unknown, no alert.
     */
    private fun onRadioPosition(p: com.rfsentinel.app.sdr.SdrRadio.RadioFix) {
        if (!Prefs.categoryEnabled(this, Category.RADIO)) return
        val now = System.currentTimeMillis()
        val me = lastLocation
        val m = me?.let { FloatArray(1).also { r -> Location.distanceBetween(it.latitude, it.longitude, p.lat, p.lon, r) }[0].toDouble() }
        val confidence = p25GpsConfidence(m)
        val far = m?.let { " " + com.rfsentinel.app.util.Units.distance(it) + " away" } ?: ""
        val who = p.radio?.let { "Radio $it" } ?: "A radio"
        val how = if (p.system == "P25") "P25 data (Motorola LRRP)" else "DMR (GPS Info in its call)"
        val detail = "$who sent its own GPS position over $how" +
            (if (p.relayed) ", relayed by the site" else "") + "." + (m?.let { " It is" + far + " from you." } ?: " Your position isn't known yet.") +
            (p.radiusM?.let { " Accurate to about ${it.toInt()} m." } ?: "") +
            " Public-safety radios in patrol cars and on officers send these on their own; the row sits where the radio said it was."
        val hit = Hit(Category.RADIO, "${p.system} radio position$far", confidence, detail, "${p.system} radio GPS report, no voice")
        val id = "${p.system} radio ${p.radio ?: "GPS"}"
        // Its list row's key (every position listed there, alert or not), so swiping that row mutes this alert.
        val key = com.rfsentinel.app.sdr.SdrRadio.radioFixKey(p)
        com.rfsentinel.app.sdr.SdrRadio.radioFixes[key] = com.rfsentinel.app.sdr.SdrRadio.FixSeen(p, m, now)
        com.rfsentinel.app.sdr.SdrRadio.radioFixes.values.removeIf { now - it.lastSeen > com.rfsentinel.app.sdr.SdrRadio.TPMS_LIST_MS }
        val alert = m != null && confidence >= Prefs.alertThreshold(this, Category.RADIO) && now - (radioGpsAt[id] ?: 0L) >= P25_NEARBY_GAP_MS
        if (alert) radioGpsAt[id] = now
        if (radioGpsAt.size > 500) radioGpsAt.entries.removeAll { now - it.value >= P25_NEARBY_GAP_MS }
        radioDetection(hit, id, 0, now, key, "${p.system} radio$far", alert, at = p.lat to p.lon)
    }

    private val radioGpsAt = HashMap<String, Long>()

    /**
     * A ship said over AIS where it is: a row at that spot. Police, rescue and distress ones are logged too, and alerted when
     * close, once per [P25_NEARBY_GAP_MS]; of the other ships only the nearest [SHIPS_LISTED] are listed.
     */
    private fun onShip(s: com.rfsentinel.app.sdr.Ais.Ship) {
        if (!Prefs.categoryEnabled(this, Category.RADIO)) return
        val lat = s.lat ?: return; val lon = s.lon ?: return
        val now = System.currentTimeMillis()
        val m = lastLocation?.let { FloatArray(1).also { r -> Location.distanceBetween(it.latitude, it.longitude, lat, lon, r) }[0].toDouble() }
        val what = s.kind.label + (s.name?.let { " · $it" } ?: "")
        val sdr = com.rfsentinel.app.sdr.SdrRadio
        val fix = com.rfsentinel.app.sdr.SdrRadio.RadioFix("AIS", s.mmsi, lat, lon, null, label = what)
        val key = sdr.radioFixKey(fix)
        sdr.radioFixes[key] = com.rfsentinel.app.sdr.SdrRadio.FixSeen(fix, m, now)
        sdr.radioFixes.values.removeIf { now - it.lastSeen > com.rfsentinel.app.sdr.SdrRadio.TPMS_LIST_MS }
        val urgent = setOf(com.rfsentinel.app.sdr.Ais.Kind.POLICE, com.rfsentinel.app.sdr.Ais.Kind.RESCUE,
            com.rfsentinel.app.sdr.Ais.Kind.RESCUE_AIRCRAFT, com.rfsentinel.app.sdr.Ais.Kind.DISTRESS)
        if (s.kind !in urgent) {
            sdr.radioFixes.entries.filter { (_, f) -> f.fix.system == "AIS" && urgent.none { f.fix.label?.startsWith(it.label) == true } }
                .sortedBy { it.value.metres ?: 0.0 }.drop(SHIPS_LISTED).forEach { sdr.radioFixes.remove(it.key) }
            return
        }
        if (now - (radioGpsAt[key] ?: 0L) < P25_NEARBY_GAP_MS) return
        radioGpsAt[key] = now
        val confidence = p25GpsConfidence(m)
        val far = m?.let { " " + com.rfsentinel.app.util.Units.distance(it) + " away" } ?: ""
        val hit = Hit(Category.RADIO, what + far, confidence, "Ship ${s.mmsi} sent its position and type over AIS, the ships' radio " +
            "position system." + (m?.let { " It is" + far + " from you." } ?: " Your position isn't known yet.") +
            (s.speedKt?.let { " Speed %.0f knots.".format(java.util.Locale.US, it) } ?: "") + " The type is what its crew set.",
            "AIS position report")
        radioDetection(hit, "AIS ship ${s.mmsi}", 0, now, key, s.kind.label + far,
            m != null && confidence >= Prefs.alertThreshold(this, Category.RADIO), at = lat to lon)
    }

    /** A station said over APRS where it is: a row at that spot, the nearest [SHIPS_LISTED] of them. */
    private fun onAprs(p: com.rfsentinel.app.sdr.Aprs.Position) {
        if (!Prefs.categoryEnabled(this, Category.RADIO)) return
        val now = System.currentTimeMillis()
        val m = lastLocation?.let { FloatArray(1).also { r -> Location.distanceBetween(it.latitude, it.longitude, p.lat, p.lon, r) }[0].toDouble() }
        val sdr = com.rfsentinel.app.sdr.SdrRadio
        val fix = com.rfsentinel.app.sdr.SdrRadio.RadioFix("APRS", p.call.hashCode(), p.lat, p.lon, null, label = "APRS · ${p.call}")
        sdr.radioFixes[sdr.radioFixKey(fix)] = com.rfsentinel.app.sdr.SdrRadio.FixSeen(fix, m, now)
        sdr.radioFixes.values.removeIf { now - it.lastSeen > com.rfsentinel.app.sdr.SdrRadio.TPMS_LIST_MS }
        sdr.radioFixes.entries.filter { it.value.fix.system == "APRS" }.sortedBy { it.value.metres ?: 0.0 }.drop(SHIPS_LISTED)
            .forEach { sdr.radioFixes.remove(it.key) }
    }

    /** A weather radio alert: every one is listed, law enforcement, civil and child abduction ones alert. */
    private fun onWeather(a: com.rfsentinel.app.sdr.Same.Alert) {
        if (!Prefs.categoryEnabled(this, Category.RADIO)) return
        val confidence = if (a.urgent) P25_CONFIDENCE else SAME_ROUTINE_CONFIDENCE
        val hit = Hit(Category.RADIO, a.name, confidence, "${a.words}. Sent on weather radio; the areas may not include where you are.",
            "Weather radio alert (SAME)")
        radioDetection(hit, "SAME ${a.event}", 0, System.currentTimeMillis(), "same:${a.event}", a.words,
            a.urgent && confidence >= Prefs.alertThreshold(this, Category.RADIO))
    }

    /** Everything heard along your way, to recognise one vehicle from what it carries (memory only). */
    private val vehicles = com.rfsentinel.app.detect.VehicleGraph()
    private var vehiclesAt = 0L
    /** Each vehicle's devices, once alerted: not again for [com.rfsentinel.app.detect.VehicleGraph.WINDOW_MS]. */
    private val vehicleAlerted = HashMap<String, Long>()

    private fun vehicleHeard(key: String, previous: String?, now: Long, lat: Double, lon: Double) {
        vehicles.moved(now, lat, lon)
        vehicles.heard(key, previous, now, lat, lon)
        if (now - vehiclesAt < VEHICLE_CHECK_MS || !Prefs.followerAlerts(this)) return
        vehiclesAt = now
        val followMs = Prefs.followMinMinutes(this) * 60_000L
        val followM = Prefs.followMinMeters(this).toDouble()
        val own = Prefs.tpmsOwn(this)
        vehicleAlerted.entries.removeIf { now - it.value > com.rfsentinel.app.detect.VehicleGraph.WINDOW_MS }
        for (v in vehicles.vehicles(now, PlaceFollow.MIN_PLACES, followMs, followM) { it in own || WhitelistCache.contains(it) }) {
            if (v.members.any { it in vehicleAlerted }) continue
            v.members.forEach { vehicleAlerted[it] = now }
            onVehicle(v, now)
        }
    }

    /** Two or more devices travelling together with you: one vehicle, alerted like any follower. */
    private fun onVehicle(v: com.rfsentinel.app.detect.VehicleGraph.Vehicle, now: Long) {
        val snaps = v.members.associateWith { if (it.startsWith("tpms:")) null else DeviceRegistry.get(it) }
        val flagged = snaps.values.mapNotNull { it?.best }.maxByOrNull { it.confidence }
        val tpms = v.members.count { it.startsWith("tpms:") }
        fun label(k: String) = if (k.startsWith("tpms:")) "tire sensor" else snaps[k]?.let { s ->
            (s.best?.label ?: s.name?.takeIf { it.isNotBlank() } ?: s.vendor ?: "unnamed device") +
                (if (com.rfsentinel.app.detect.Advert.Source.WIFI in s.sources) " (WiFi)" else " (Bluetooth)")
        } ?: "device"
        val confidence = (45 + 5 * (v.members.size - 2).coerceAtMost(3) + (if (tpms > 0) 10 else 0) +
            (if (flagged != null) 15 else 0) + 5 * (v.places - PlaceFollow.MIN_PLACES).coerceIn(0, 2)).coerceAtMost(85)
        val minutes = v.spanMs / 60_000
        val km = com.rfsentinel.app.util.Units.distance(v.spreadM)
        val detail = "${v.members.size} devices have been with you together at ${v.places} places over $minutes min ($km apart): " +
            v.members.groupingBy(::label).eachCount().entries.joinToString(", ") { (l, n) -> if (n > 1) "$n× $l" else l } + ". " +
            "Things in one vehicle travel together whatever their addresses do, so this is one vehicle going your way. " +
            "Could also be a car in the same traffic. What was with you before you set off counts as yours and is left out."
        val hit = Hit(flagged?.category ?: Category.TRACKER, "Vehicle travelling with you", confidence, detail,
            "RF Sentinel co-travel analysis (devices heard together at several places)")
        val rep = v.members.firstOrNull { snaps[it] != null } ?: v.members.first()
        val loc = lastLocation
        logDetection(rep, "FOLLOW", hit, now, loc?.latitude, loc?.longitude)
        if (confidence < Prefs.alertThreshold(this, hit.category)) return
        placeAlert("vehicle:$rep", hit, "Vehicle travelling with you", alertsOff(hit.category))
    }

    /** Tire sensors heard along your way (memory only, like [placeFollow]). */
    private val tpmsFollow = PlaceFollow()
    private var tpmsAlertAt = 0L

    /**
     * A tire-pressure sensor: the same one heard with you at three places or more (the follow settings) is a car
     * following you. The first ones ever to do that are your own car's, learned for [TPMS_LEARN_MS] and never alerted
     * (Settings › RTL-SDR radio › Forget my car's tire sensors to learn again).
     */
    private fun onTpms(r: com.rfsentinel.app.sdr.Tpms.Reading) {
        if (!Prefs.categoryEnabled(this, Category.RADIO)) return
        val loc = lastLocation ?: lastFix ?: return
        val now = System.currentTimeMillis()
        val key = "tpms:" + r.key
        tpmsFollow.heard(key, null, now, loc.latitude, loc.longitude)
        vehicleHeard(key, null, now, loc.latitude, loc.longitude)
        if (key !in Prefs.tpmsOwn(this)) {
            matchTpmsBt(r, key, now, loc.latitude, loc.longitude)
            matchTpmsRadio(r, key, now)
        }
        if (!Prefs.followerAlerts(this) || key in Prefs.tpmsOwn(this)) return
        val followMs = Prefs.followMinMinutes(this) * 60_000L
        val followM = Prefs.followMinMeters(this).toDouble()
        if (tpmsFollow.places(key, followMs, followM) > 0)
            com.rfsentinel.app.sdr.SdrRadio.activity(com.rfsentinel.app.sdr.SdrRadio.Mode.TPMS)
        if (!tpmsFollow.follower(key, now, followMs, followM)) return
        val learning = Prefs.tpmsLearnAt(this)
        if (learning == 0L || now - learning < TPMS_LEARN_MS) {
            if (learning == 0L) Prefs.setTpmsLearnAt(this, now)
            Prefs.addTpmsOwn(this, key)
            com.rfsentinel.app.util.HwLogs.sdr.log("tire sensors: one more learned as your car's (${Prefs.tpmsOwn(this).size} in all)")
            return
        }
        val places = tpmsFollow.places(key, followMs, followM)
        val detail = "The same tire-pressure sensor (${r.protocol}, ID ${r.id}) was heard with you at $places places over the last " +
            "${Prefs.followMinMinutes(this)}+ minutes: the car it is on has been travelling with you. Every car's wheels send a fixed " +
            "ID while driving, whatever its driver's phone does. Could also be a car going the same way in traffic." +
            (r.kpa?.let { " Tire: %.0f kPa".format(java.util.Locale.US, it) + (r.tempC?.let { t -> ", %.0f °C.".format(java.util.Locale.US, t) } ?: ".") } ?: "")
        val hit = Hit(Category.RADIO, "Vehicle following you (tire sensor)", TPMS_CONFIDENCE, detail, "SDR tire-pressure sensor ID (315 / 433 MHz)")
        val alert = TPMS_CONFIDENCE >= Prefs.alertThreshold(this, Category.RADIO) && now - tpmsAlertAt >= TPMS_ALERT_GAP_MS
        if (alert) tpmsAlertAt = now
        radioDetection(hit, "TPMS ${r.protocol} ${r.id}", 0, now, key, "Vehicle following you", alert)
    }

    /** Key fobs and remotes join the co-travel graph like tire sensors: one heard at your places with a car's sensors is that car's. */
    private fun onSubGhz(m: com.rfsentinel.app.sdr.SubGhz.Message) {
        if (m.kind == com.rfsentinel.app.sdr.SubGhz.Kind.SENSOR || !Prefs.categoryEnabled(this, Category.RADIO)) return
        val loc = lastLocation ?: lastFix ?: return
        vehicleHeard("subghz:${m.protocol}:${m.id}", null, System.currentTimeMillis(), loc.latitude, loc.longitude)
    }

    private var jammerAt = 0L
    /** Per raw-signal kind and frequency (1 MHz), when it last made a list entry. */
    private val rawSignalAt = HashMap<String, Long>()

    /** A non-Wi-Fi / non-Bluetooth signal shape in raw 2.4 / 4.9 GHz spectrum (HackRF 2.4 GHz view, ESP32 raw radio). */
    private fun onRawSignal(f: com.rfsentinel.app.sdr.RawSignatures.Found) {
        if (!Prefs.categoryEnabled(this, Category.RADIO)) return
        val now = System.currentTimeMillis()
        com.rfsentinel.app.sdr.RadioLog.raw(f, now) // listed under Radio whether or not it alerts
        // The same key as its Radio row: swiping the row away quiets the alert too.
        val key = "radio:" + com.rfsentinel.app.sdr.RadioLog.rawHz(f)
        if (now - (rawSignalAt[key] ?: 0L) < TPMS_ALERT_GAP_MS) return
        rawSignalAt[key] = now
        if (rawSignalAt.size > 200) rawSignalAt.values.removeAll { now - it >= TPMS_ALERT_GAP_MS }
        val mhz = "%.1f MHz".format(java.util.Locale.US, f.centerHz / 1e6)
        val hit = Hit(Category.RADIO, f.kind.label, f.kind.confidence, com.rfsentinel.app.sdr.RawSignatures.detail(f),
            "Raw radio spectrum" + (f.source.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: ""))
        val alert = f.kind.alerts && f.kind.confidence >= Prefs.alertThreshold(this, Category.RADIO)
        radioDetection(hit, "${f.kind.label} $mhz", 0, now, key, f.kind.label, alert)
    }

    /** A 315 / 433 MHz band drowned out: what a key-fob jammer does to stop a car locking (or its alarm hearing the fob). */
    private fun onJammer(mhz: Double, db: Double) {
        if (!Prefs.categoryEnabled(this, Category.RADIO)) return
        val now = System.currentTimeMillis()
        val band = "%.2f MHz".format(java.util.Locale.US, mhz)
        val detail = "The $band band, where car key fobs, garage remotes and alarms talk, is drowned out: its noise floor is " +
            "%.0f dB over its usual level, steadily. A key-fob jammer does this so a car doesn't lock when its owner presses the fob. ".format(java.util.Locale.US, db) +
            "Check your car is locked by hand. Could also be a nearby transmitter stuck on, or interference from something plugged in."
        val hit = Hit(Category.RADIO, "Key-fob jammer nearby", JAMMER_CONFIDENCE, detail, "SDR noise floor on the key-fob band (315 / 433 MHz)")
        val alert = JAMMER_CONFIDENCE >= Prefs.alertThreshold(this, Category.RADIO) && now - jammerAt >= TPMS_ALERT_GAP_MS
        if (alert) jammerAt = now
        radioDetection(hit, "Jammer $band", 0, now, "jammer:$band", "Key-fob jammer nearby", alert)
    }

    private val tpmsBt by lazy {
        TpmsBtMatch().also { m -> runCatching { java.io.File(filesDir, TPMS_PAIRS_FILE).takeIf { it.exists() }?.readText()?.let(m::load) } }
    }
    /** Per tire sensor, when it was last paired (each check walks every device heard). */
    private val tpmsBtAt = HashMap<String, Long>()
    private val tpmsBtAlerted = HashMap<String, Long>()
    private var tpmsBtSavedAt = 0L

    private val tpmsRadioAt = HashMap<String, Long>()

    /** A tire sensor that was around each time one P25 radio keyed up near you ([com.rfsentinel.app.sdr.P25Link]): that radio's car, talking or not. */
    private fun matchTpmsRadio(r: com.rfsentinel.app.sdr.Tpms.Reading, key: String, now: Long) {
        com.rfsentinel.app.sdr.P25Link.sensor(key, now)
        val hit = com.rfsentinel.app.sdr.P25Link.sensorHit(key) ?: return
        if (!Prefs.categoryEnabled(this, hit.category) || now - (tpmsRadioAt[key] ?: 0L) < TPMS_BT_ALERT_GAP_MS) return
        if (tpmsRadioAt.size > 200) tpmsRadioAt.values.removeAll { now - it >= TPMS_BT_ALERT_GAP_MS }
        tpmsRadioAt[key] = now
        com.rfsentinel.app.util.HwLogs.sdr.log("tire sensors: one linked to a P25 radio heard near you")
        radioDetection(hit, "TPMS ${r.protocol} ${r.id}", 0, now, key, "Vehicle with a P25 radio near you",
            hit.confidence >= Prefs.alertThreshold(this, hit.category))
    }

    /** A tire sensor heard: pair it with the flagged Bluetooth devices heard around now; a pair heard together again is one vehicle. */
    private fun matchTpmsBt(r: com.rfsentinel.app.sdr.Tpms.Reading, key: String, now: Long, lat: Double, lon: Double) {
        if (now - (tpmsBtAt[key] ?: 0L) < TPMS_BT_CHECK_MS) return
        tpmsBtAt[key] = now
        if (tpmsBtAt.size > 500) tpmsBtAt.values.removeAll { now - it >= TPMS_BT_CHECK_MS }
        val flagged = DeviceRegistry.snapshot(now).filter {
            Advert.Source.BLE in it.sources && it.best != null && now - it.lastSeen <= TpmsBtMatch.WINDOW_MS &&
                !WhitelistCache.contains(it.mac)
        }.associateBy { it.mac }
        val matches = if (flagged.isEmpty()) emptyList() else tpmsBt.heard(key, flagged.keys.toList(), now, lat, lon)
        if (tpmsBt.changed && (matches.isNotEmpty() || now - tpmsBtSavedAt >= TPMS_BT_SAVE_MS)) {
            tpmsBtSavedAt = now
            val text = tpmsBt.save()
            serviceScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val tmp = java.io.File(filesDir, "$TPMS_PAIRS_FILE.$now.tmp") // own name per save: two saves never share a file
                    tmp.writeText(text)
                    if (!tmp.renameTo(java.io.File(filesDir, TPMS_PAIRS_FILE))) { tmp.delete(); error("rename failed") }
                }.onFailure { com.rfsentinel.app.util.HwLogs.sdr.log("tire sensors: couldn't save Bluetooth pairs (${it.javaClass.simpleName})") }
            }
        }
        for (p in matches) {
            com.rfsentinel.app.util.HwLogs.sdr.log("tire sensors: one matched to a flagged Bluetooth device (" +
                (if (p.encounters >= 2) "${p.encounters} encounters" else "${p.spots} places together") + ")")
            if (now - (tpmsBtAlerted[p.mac] ?: 0L) < TPMS_BT_ALERT_GAP_MS) continue
            tpmsBtAlerted[p.mac] = now
            val bt = flagged[p.mac]
            val name = bt?.name?.takeIf { it.isNotBlank() } ?: bt?.vendor ?: p.mac
            val how = if (p.encounters >= 2) "on ${p.encounters} separate occasions, with time apart in between"
                else "while travelling together over ${p.spots} places 2 km apart"
            val detail = "The Bluetooth device $name" + (bt?.best?.let { " (flagged: ${it.label})" } ?: "") +
                " and the tire-pressure sensor ${r.protocol} ID ${r.id} were heard together $how: they are most likely in the " +
                "same vehicle. When either is heard again, the other is that vehicle's too. Could also be two vehicles that " +
                "often park or drive near you at the same times."
            val hit = Hit(Category.RADIO, "Tire sensor matches a flagged Bluetooth device", TPMS_BT_CONFIDENCE, detail,
                "SDR tire-pressure sensor ID heard with a Bluetooth device")
            val alert = TPMS_BT_CONFIDENCE >= Prefs.alertThreshold(this, Category.RADIO)
            radioDetection(hit, "TPMS ${r.protocol} ${r.id}", 0, now, "tpmsbt:" + p.mac, "Tire sensor matches a Bluetooth device", alert)
        }
    }

    private var p25UnusualAt = 0L

    /** Every few minutes while calls come in: law enforcement talkgroups much busier than usual (Settings › RTL-SDR radio). */
    private fun checkP25Unusual() {
        val now = System.currentTimeMillis()
        if (Prefs.p25LogDays(this) == 0 || now - p25UnusualAt < P25_UNUSUAL_CHECK_MS) return
        p25UnusualAt = now
        val log = com.rfsentinel.app.sdr.SdrRadio.p25Log
        val site = log.summary().site
        val controlHz = site?.let { log.hz(it.channel) }
        // Kept with the alert off too: it is what a later alert compares with.
        val heard = log.takeListened()
        val alert = Prefs.p25Unusual(this)
        serviceScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val services = com.rfsentinel.app.sdr.P25Services
            val found = com.rfsentinel.app.sdr.P25History.check(applicationContext, heard, alert, now)
            if (alert && site != null) services.refresh(applicationContext, site, controlHz, now)
            if (found.isEmpty()) return@launch
            val watched = com.rfsentinel.app.sdr.P25Log.watched(Prefs.p25Talkgroups(applicationContext))
            val lists = found.map { it.system }.distinct().associateWith { services.load(applicationContext, it) }
            pipeline.post {
                for (u in found) {
                    val list = lists[u.system].orEmpty()
                    val service = services.of(u.tg, watched, list, log.members(u.tg))
                    onP25Unusual(u, watched[u.tg]?.ifEmpty { null } ?: list[u.tg]?.name?.ifEmpty { null }, service,
                        services.likelyLaw(u.tg, watched, list), now)
                }
            }
        }
    }

    /** Only law enforcement alerts, for sure or probably ([likelyLaw]). Another [service], or one nobody knows, is listed and kept in the history: no sound, no banner. */
    private fun onP25Unusual(u: com.rfsentinel.app.sdr.P25History.Unusual, name: String?, service: com.rfsentinel.app.sdr.P25Services.Service,
                             likelyLaw: Boolean, now: Long) {
        val law = service == com.rfsentinel.app.sdr.P25Services.Service.LAW
        val known = service != com.rfsentinel.app.sdr.P25Services.Service.UNKNOWN
        if (!Prefs.categoryEnabled(this, Category.RADIO)) return
        val alerts = law || likelyLaw
        val key = "${u.system}:${u.tg}" + if (alerts) "" else "?"
        val told = Prefs.p25UnusualAt(this).filterValues { now - it in 0 until P25_UNUSUAL_AGAIN_MS }
        if (key in told) return
        Prefs.setP25UnusualAt(this, told + (key to now))
        val called = name ?: "talkgroup ${u.tg}"
        val detail = "P25 talkgroup ${u.tg}${name?.let { " ($it)" }.orEmpty()} on system ${com.rfsentinel.app.sdr.P25Services.systemName(this, u.system) ?: u.system}: ${u.recent} calls in ${u.minutes} min of " +
            "listening over the last hour" +
            (if (u.new) ", never heard before in ${u.days} days of listening here. "
            else String.format(java.util.Locale.US, ", against %.1f expected from %d days of listening here. ", u.usual, u.days)) +
            (if (law) "Busier than usual can mean an incident, an event or a planned operation. "
            else if (known) "Not law enforcement, so no alert. "
            else if (likelyLaw) "Probably law enforcement: no list has it, but the numbers on both sides are. A guess: it can be another service. "
            else "Whose talkgroup it is isn't known, so no alert: add the system's list in P25 talkgroups › Talkgroup names. ") +
            "Heard on the site's control channel: the radios may be anywhere the site covers."
        val hit = Hit(Category.RADIO, "Unusual activity: $called" + if (known) "" else if (likelyLaw) ", probably law enforcement" else ", service unknown", P25_UNUSUAL_CONFIDENCE, detail,
            "P25 call log (signalling only, no voice)")
        radioDetection(hit, "P25 TG ${u.tg}", 0, now, "p25u:${u.tg}", "Unusual activity on $called" + if (law) "" else ", probably law enforcement",
            alerts && P25_UNUSUAL_CONFIDENCE >= Prefs.alertThreshold(this, Category.RADIO), talkgroup = true)
        if (!alerts) NotificationHelper.sendMapAlert(this, com.rfsentinel.app.data.AlertLog.QUIET + u.tg, hit, banner = false)
    }

    /** "154.43" for 154.430 MHz: three decimals, trailing zeros dropped, read well by the voice. */
    private fun spokenMhz(hz: Long): String =
        "%.3f".format(java.util.Locale.US, hz / 1e6).trimEnd('0').trimEnd('.')

    /** Police aircraft (ADS-B) and Waze reports: internet sources, both off by default. */
    private val onlineWatchLazy = lazy {
        com.rfsentinel.app.online.OnlineWatch(this, serviceScope, { lastLocation ?: lastFix },
            onCallout = { text -> pipeline.post {
                // Waze "getting closer" call-outs follow the category's Voice chip too.
                if (AlertKind.VOICE !in alertsOff(Category.POLICE_REPORT)) AlertPlayer.callout(this, text)
            } }) { alert ->
            pipeline.post { onOnlineHit(alert) }
        }
    }
    private val onlineWatch by onlineWatchLazy

    private fun onlineActive() = Prefs.categoryEnabled(this, Category.AIRCRAFT) ||
        (Prefs.categoryEnabled(this, Category.POLICE_REPORT) && Prefs.wazeReady(this))

    /**
     * A police aircraft overhead or a Waze report: logged, and an alert above the threshold. What the alert
     * does depends on its level (sound and voice, a notification only, or nothing beyond the log).
     */
    private fun onOnlineHit(alert: com.rfsentinel.app.online.OnlineWatch.Alert) {
        val hit = alert.hit
        if (!Prefs.categoryEnabled(this, hit.category)) return
        val now = System.currentTimeMillis()
        val tag = Prefs.gpsTaggingEnabled(this)
        // Logged where it was (the aircraft's own ADS-B position, the Waze report's spot), so its row opens the map there.
        if (alert.log) serviceScope.launch {
            AppDatabase.getInstance(this@ScanForegroundService).detectionDao().insert(
                DetectionEntity(
                    mac = alert.key.substringBefore(':').uppercase() + " " + alert.key.substringAfter(':'), label = hit.label,
                    source = "ONLINE", rssi = 0, timestamp = now,
                    latitude = if (tag) alert.lat else null, longitude = if (tag) alert.lon else null,
                    category = hit.category.name, confidence = hit.confidence, evidence = hit.evidence
                )
            )
        }
        if (alert.log) com.rfsentinel.app.link.TakCot.send(this, alert.key, hit.label, hit.category.shortTag, hit.confidence,
            alert.lat, alert.lon, air = hit.category == Category.AIRCRAFT, now = now)
        // An aircraft or Waze report hidden from the list (swiped left): logged, no alert.
        if (alert.level != com.rfsentinel.app.online.WazePolice.Level.LOG &&
            // A circling aircraft you asked to hear about (Settings) alerts below the threshold: it's never strong.
            (hit.confidence >= Prefs.alertThreshold(this, hit.category) || hit.label == com.rfsentinel.app.online.PoliceAircraft.CIRCLING) &&
            !com.rfsentinel.app.data.AlertMutes.isMuted(this, alert.key, now)) {
            placeAlert(alert.key, hit, (alert.spoken ?: com.rfsentinel.app.util.Spoken.shortWord(hit))
                .takeIf { alert.level == com.rfsentinel.app.online.WazePolice.Level.LOUD }, lat = alert.lat, lon = alert.lon)
        }
    }

    private var gnssWatching = false
    private val gnssListener: (com.rfsentinel.app.detect.GnssAnalyzer.Anomaly) -> Unit = { a -> pipeline.post { onGnssAnomaly(a) } }

    /**
     * GPS / Galileo / GLONASS / BeiDou jamming and spoofing signs ([GnssWatch]): heard
     * whenever GPS is on (map, traces, camera warnings); it doesn't turn GPS on itself.
     */
    private fun startGnssChecks() {
        val want = ownOn() && Prefs.categoryEnabled(this, Category.GNSS) && hasFineLocation()
        if (want && !gnssWatching) { GnssWatch.start(this, gnssListener); gnssWatching = true }
        else if (!want && gnssWatching) { GnssWatch.stop(this, gnssListener); gnssWatching = false }
    }

    private fun onGnssAnomaly(a: com.rfsentinel.app.detect.GnssAnalyzer.Anomaly) {
        if (!Prefs.categoryEnabled(this, Category.GNSS)) return
        val now = System.currentTimeMillis()
        val hit = Hit(Category.GNSS, a.title, a.confidence, a.detail, "Phone satellite receiver (heuristic, not proof)")
        val loc = lastLocation
        logDetection("GNSS " + a.key, "GNSS", hit, now, loc?.latitude, loc?.longitude)
        shareAir(AirNote(AirNote.GNSS, 0, 0, a.confidence, 0, a.title), urgent = true)
        if (a.confidence >= Prefs.alertThreshold(this, hit.category)) {
            placeAlert("gnss:" + a.key, hit, a.title)
        }
    }

    /** A WiFi deauthentication flood heard by the USB WiFi adapter (Hacking tools category). */
    private fun onDeauth(a: com.rfsentinel.app.usb.DeauthWatch.Attack) {
        if (!Prefs.categoryEnabled(this, Category.HACKER)) return
        val now = System.currentTimeMillis()
        com.rfsentinel.app.detect.HackerWatch.noteDeauth(a.bssid, now)
        val ssid = DeviceRegistry.get(a.bssid)?.name
        val net = ssid?.let { "\"$it\"" } ?: "network ${a.bssid}"
        val channel = if (a.channel >= 5955) "6 GHz channel ${(a.channel - 5950) / 5}" else "channel ${a.channel}" // 6 GHz comes in MHz
        val detail = "${a.frames} deauthentication / disassociation frames in ${a.windowS} s for $net ($channel)" +
            (if (a.broadcast) ", sent to every device on it" else "") + ". Something is knocking devices off this WiFi: a jammer " +
            "or a hacking tool (ESP32 / ESP8266 deauther, Flipper Zero WiFi board, WiFi Pineapple). A normal network sends a " +
            "handful, never a stream. Heard by the USB WiFi adapter; nothing is sent."
        val tool = a.tool?.let { t -> " Its frames match ${t.label}: ${t.how}. Tools can change these, so that's likely, not proof." } ?: ""
        val hit = Hit(Category.HACKER, "WiFi deauth attack on $net" + (a.tool?.let { " (likely ${it.label})" } ?: ""),
            if (a.broadcast) 80 else 70, detail.replaceFirst(". Something is knocking", ".$tool Something is knocking"),
            "802.11 management frames (USB WiFi adapter, receive-only)")
        reportAttack(a.bssid, "WIFI", hit, ssid, "deauth:" + a.bssid, "WiFi attack nearby", now, "USB WiFi")
    }

    /** One transmitter answering under many network names (USB WiFi adapter): a Karma / PineAP fake access point. */
    private fun onKarma(a: com.rfsentinel.app.usb.KarmaWatch.Attack) {
        if (!Prefs.categoryEnabled(this, Category.HACKER)) return
        val now = System.currentTimeMillis()
        val shown = a.names.take(6).joinToString { "\"$it\"" } + if (a.names.size > 6) "..." else ""
        val channel = if (a.channel >= 5955) "6 GHz channel ${(a.channel - 5950) / 5}" else "channel ${a.channel}"
        val detail = "One access point (${a.transmitter}, $channel) answered under ${a.names.size} different network names " +
            "in ${a.windowS} s: $shown. A real access point answers under its own name only. This is how a WiFi Pineapple " +
            "or ESP32 Karma attack makes phones join it, posing as networks they know - don't join open networks here. " +
            "Heard by the USB WiFi adapter; nothing is sent."
        val hit = Hit(Category.HACKER, "Fake WiFi access point (Karma / PineAP)", 80, detail,
            "802.11 beacons and probe responses (USB WiFi adapter, receive-only); SignalSweep research (GPL-3.0; facts only)")
        reportAttack(a.transmitter, "WIFI", hit, a.names.firstOrNull(), "karma:" + a.transmitter, "WiFi attack nearby", now, "USB WiFi")
    }

    private val findMyChain = com.rfsentinel.app.detect.FindMyChain()

    /** One Find My tag that keeps changing its address while it travels with you (FindMyChain). */
    private fun onFindMyClone(c: com.rfsentinel.app.detect.FindMyChain.Clone, a: Advert) {
        if (!Prefs.categoryEnabled(this, Category.TRACKER)) return
        val detail = "${c.addresses.size} Find My tag addresses, each taking over right as the one before went quiet, about as " +
            "strong, heard at ${c.places} places over ${c.spanMs / 60_000} min while you moved. A real AirTag keeps one address " +
            "for a day; a clone (OpenHaystack, ESP32 or Flipper firmware) hops between keys so iPhones and Android never " +
            "warn \"tracker moving with you\". Addresses: ${c.addresses.takeLast(6).joinToString()}"
        val hit = Hit(Category.TRACKER, "Hidden tracker: Find My clone changing its address", 70, detail,
            "Bluetooth adverts, receive-only")
        reportAttack(a.mac, "BLE", hit, null, "findmyclone:" + c.addresses.first(), "Hidden tracker following you",
            System.currentTimeMillis(), com.rfsentinel.app.esp.HeardBy.tag(a.mac, Advert.Source.BLE))
    }

    /** A flood of fake trackers on throwaway addresses (HackerWatch.tagFlood). */
    private fun onTagFlood(f: com.rfsentinel.app.detect.HackerWatch.TagFlood) {
        if (!Prefs.categoryEnabled(this, Category.HACKER)) return
        val now = System.currentTimeMillis()
        val detail = "${f.addresses} of the ${f.heard} ${f.network} trackers heard in ${f.windowS / 60} min were each heard once or twice " +
            "on an address they never used again - real tags keep theirs. Their signal strengths differ by about ${f.spreadDb} dB" +
            (if (f.spreadDb <= 4) " (alike: likely one transmitter)" else "") + "." +
            (if (f.invalidKeys > 0) " ${f.invalidKeys} sent a key no real tag can have." else "") +
            " A Flipper Zero or ESP32 tracker-spam attack makes phones show \"tracker found\" warnings that aren't real; " +
            "in a crowd, many real tags come and go too, which lowers the confidence. Real trackers are still reported as usual."
        val hit = Hit(Category.HACKER, "Fake tracker flood (${f.network})", f.score, detail,
            "Bluetooth adverts, receive-only; SignalSweep research (GPL-3.0; facts only)")
        reportAttack(f.sample, "BLE", hit, null, "tagflood:" + f.network, "Fake trackers nearby", now,
            com.rfsentinel.app.esp.HeardBy.tag(f.sample, Advert.Source.BLE))
    }

    /** An attack heard over time rather than one device: logged, and alerted like a detection. */
    private fun reportAttack(mac: String, source: String, hit: Hit, name: String?, key: String, spoken: String, now: Long, heardBy: String?) {
        val loc = lastLocation
        logDetection(mac, source, hit, now, loc?.latitude, loc?.longitude, deviceName = name, heardBy = heardBy)
        if (hit.category == Category.HACKER) shareAir(AirNote(AirNote.ATTACK, 0, 0, hit.confidence, 0, hit.label), urgent = true)
        if (hit.confidence >= Prefs.alertThreshold(this, hit.category)) {
            placeAlert(key, hit, spoken)
        }
    }

    /** The ESP32 LTE scanner's cell-site simulator checks, across its scans (pipeline thread). */
    private val cellScanWatch = com.rfsentinel.app.esp.CellScan.Watch()

    private fun onCellAnomaly(a: com.rfsentinel.app.detect.CellAnalyzer.Anomaly) {
        val now = System.currentTimeMillis()
        if (now - (lastCellAlert[a.key] ?: 0L) < CELL_REPEAT_MS) return
        lastCellAlert[a.key] = now
        CellMonitor.lastAnomaly = now to a
        val hit = Hit(Category.CELL_ANOMALY, a.title, a.confidence, a.detail, if (a.key.startsWith("scan-")) "ESP32 LTE cell scanner (heuristic, not proof)" else "Android cell info (heuristic, not proof)")
        val loc = lastLocation
        logDetection("CELL " + a.key.substringAfter(':'), "CELL", hit, now, loc?.latitude, loc?.longitude)
        shareAir(AirNote(AirNote.CELL, 0, 0, a.confidence, 0, a.title), urgent = true)
        if (a.confidence >= Prefs.alertThreshold(this, hit.category)) {
            placeAlert("cell:" + a.key, hit, "Cell network warning")
        }
    }

    /** A device that alerted, as last heard: when, how strong, and how long its ticks go on with nothing more heard. */
    private class RadarHeard(val at: Long, val rssi: Int, val freshMs: Long)
    private val radarLast = ConcurrentHashMap<String, RadarHeard>()
    /** Wakes the tick loop for a packet: a fast advertiser's ticks must start (and its window run) within milliseconds. */
    private val radarWake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private var radarTickAt = 0L

    /**
     * A packet (or a report: a USB WiFi adapter's every 2 s, the phone's WiFi scan's far less often) of a device that
     * alerted. Its ticks go on for [Beeper.tickFreshMs] after it, so they follow how it is heard, whatever the source.
     */
    private fun radarHeard(mac: String, rssi: Int) {
        if (!lastAlerted.containsKey(mac) || !Prefs.radarBeep(this)) return
        val now = System.currentTimeMillis()
        val gap = radarLast[mac]?.let { now - it.at } ?: Long.MAX_VALUE
        radarLast[mac] = RadarHeard(now, rssi, com.rfsentinel.app.util.Beeper.tickFreshMs(gap))
        radarWake.trySend(Unit)
    }

    /**
     * Radar-detector beeps, like a Geiger counter: while a device that alerted is being heard, ticks at a rate set by
     * its signal (a tick every 4 s when faint and far, faster and faster up close, never closer together than 60 ms),
     * and silent as soon as it stops being heard ([radarHeard]) - not on a timer that outlives it. A device ticks from
     * [RADAR_QUIET_MS] after its alert for at most [RADAR_HOLD_MS] (one parked next to you doesn't tick forever), and
     * again when it re-alerts. With no device ticking: a TETRA radio heard in the last seconds.
     */
    private fun startRadarBeep() {
        radarJob?.cancel()
        radarJob = serviceScope.launch {
            while (isActive) {
                val ctx = this@ScanForegroundService
                val now = System.currentTimeMillis()
                radarLast.values.removeIf { now - it.at > it.freshMs }
                // Silent while Locate beeps, so the two never play over each other. The strongest one being heard sets the rate.
                val target = if (!Prefs.radarBeep(ctx) || com.rfsentinel.app.ui.LiveRead.locating != null) null else radarLast.entries
                    .filter { (mac, _) ->
                        (lastAlerted[mac]?.let { now - it in RADAR_QUIET_MS..RADAR_HOLD_MS } == true) &&
                            !com.rfsentinel.app.data.AlertMutes.isMuted(ctx, mac, now) &&
                            DeviceRegistry.get(mac)?.let { s -> com.rfsentinel.app.ui.LiveWindow.alerting(s, now) &&
                                AlertKind.BEEP !in (s.best?.let { alertsOff(it.category, s.mac, s.hits) } ?: OuiWatchlist.alertsOff(s.mac, s.hits)) } == true
                    }
                    .maxByOrNull { it.value.rssi }?.value
                // No flagged device to beep for: a TETRA radio heard in the last seconds, faster as it gets stronger.
                val tetra = com.rfsentinel.app.sdr.TetraWatch.heard?.takeIf {
                    target == null && now - it.at < com.rfsentinel.app.sdr.TetraWatch.HOLD_MS && Prefs.radioTetraBeep(ctx) &&
                        com.rfsentinel.app.ui.LiveRead.locating == null && Prefs.categoryEnabled(ctx, Category.RADIO) &&
                        AlertKind.BEEP !in alertsOff(Category.RADIO)
                }
                if (target != null) {
                    // Due by its signal: tick. Not yet: wait for that, or for a packet (a stronger one is due sooner).
                    val wait = radarTickAt + com.rfsentinel.app.util.Beeper.tickIntervalMs(target.rssi, com.rfsentinel.app.util.Beeper.RADAR_SLOWEST_MS) - now
                    if (wait <= 0) { AlertPlayer.tick(ctx); radarTickAt = now }
                    else kotlinx.coroutines.withTimeoutOrNull(wait) { radarWake.receive() }
                } else if (tetra != null) {
                    AlertPlayer.tick(ctx)
                    delay(com.rfsentinel.app.util.Beeper.tickIntervalMs(com.rfsentinel.app.sdr.TetraWatch.beepRssi(tetra.snr)))
                } else kotlinx.coroutines.withTimeoutOrNull(1_000L) { radarWake.receive() }
            }
        }
    }

    /**
     * Keeps the floating threat bubble and the floating mini map in sync (hidden while
     * our own screens are visible).
     */
    private fun startBubble() {
        bubbleJob?.cancel()
        val bubble = Prefs.threatBubble(this); val miniMap = Prefs.floatingMap(this)
        if (!bubble) com.rfsentinel.app.ui.ThreatBubble.hide(this)
        if (!miniMap) com.rfsentinel.app.ui.FloatingMap.hide(this)
        if (!bubble && !miniMap) return
        bubbleJob = serviceScope.launch {
            while (isActive) {
                val ctx = this@ScanForegroundService
                if (RFSentinelApp.inForeground || !com.rfsentinel.app.ui.ThreatBubble.canShow(ctx)) {
                    com.rfsentinel.app.ui.ThreatBubble.hide(ctx)
                    com.rfsentinel.app.ui.FloatingMap.hide(ctx)
                } else {
                    val devices = DeviceRegistry.snapshot()
                    // Only devices still in range: the bubble clears as soon as a threat is gone.
                    val flagged = devices.filter { com.rfsentinel.app.ui.LiveWindow.alerting(it) }
                    val top = flagged.maxOfOrNull { it.best!!.confidence } ?: 0
                    val probable = flagged.any { it.best!!.confidence >= Prefs.alertThreshold(ctx, it.best!!.category) }
                    val cellWarning = CellMonitor.lastAnomaly?.takeIf { System.currentTimeMillis() - it.first < 15 * 60_000L }
                    val level = when {
                        flagged.any { it.following } || top >= 80 -> com.rfsentinel.app.ui.ThreatBubble.Level.DANGER
                        probable || cellWarning != null -> com.rfsentinel.app.ui.ThreatBubble.Level.PROBABLE
                        flagged.isNotEmpty() -> com.rfsentinel.app.ui.ThreatBubble.Level.WEAK
                        else -> com.rfsentinel.app.ui.ThreatBubble.Level.CLEAR
                    }
                    if (Prefs.threatBubble(ctx)) com.rfsentinel.app.ui.ThreatBubble.update(ctx, level, flagged.size)
                    else com.rfsentinel.app.ui.ThreatBubble.hide(ctx)
                    if (Prefs.floatingMap(ctx)) {
                        // The same dots as the full map: pinpointed, else where they were heard strongest.
                        val dots = devices.mapNotNull { s ->
                            val p = s.place ?: return@mapNotNull null
                            com.rfsentinel.app.ui.FloatingMap.Dot(p.lat, p.lon,
                                com.rfsentinel.app.ui.DeviceColors.forDevice(ctx, s), com.rfsentinel.app.ui.DeviceColors.isFlagged(s))
                        }
                        // Known cameras within ~5 km, when the map shows them.
                        val fix = lastFix
                        val cams = if (fix == null || !Prefs.showKnownAlpr(ctx)) emptyList() else
                            com.rfsentinel.app.alpr.AlprStore.cameras.asSequence()
                                .filter { kotlin.math.abs(it.lat - fix.latitude) < 0.045 && kotlin.math.abs(it.lon - fix.longitude) < 0.065 }
                                .take(400)
                                .map { com.rfsentinel.app.ui.FloatingMap.Cam(it.lat, it.lon, it.type,
                                    com.rfsentinel.app.alpr.IgnoredCameras.contains(ctx, it.osmId)) }
                                .toList()
                        com.rfsentinel.app.ui.FloatingMap.update(ctx, level, flagged.size, fix, dots, cams)
                    } else com.rfsentinel.app.ui.FloatingMap.hide(ctx)
                }
                delay(2_000)
            }
        }
    }

    private fun updateLocationOnMain() {
        android.os.Handler(Looper.getMainLooper()).post { updateLocationUpdates() }
    }

    private fun refreshTile() {
        TileService.requestListeningState(this, ComponentName(this, ScanTileService::class.java))
    }

    override fun onDestroy() {
        // Take the final history first, while the extra info its saved pages show (USB probes...) is still here.
        val history = runCatching { takeHistory(final = true) }.onFailure { Log.w(TAG, "History take failed", it) }.getOrNull()
        com.rfsentinel.app.ui.LiveRead.reset()
        com.rfsentinel.app.usb.LockOn.reset()
        directionJob?.cancel(); Direction.reset()
        com.rfsentinel.app.usb.DeauthWatch.onAttack = null
        com.rfsentinel.app.usb.DeauthWatch.clear()
        com.rfsentinel.app.usb.KarmaWatch.onAttack = null
        com.rfsentinel.app.usb.KarmaWatch.clear()
        com.rfsentinel.app.usb.PcapRecorder.stop()
        locatingHandler.removeCallbacks(locatingCheck)
        com.rfsentinel.app.esp.EspBoards.stop(this)
        com.rfsentinel.app.sdr.Uniden.onCall = null
        com.rfsentinel.app.link.WatchLink.stop()
        com.rfsentinel.app.esp.RadarDetector.onNew = null
        com.rfsentinel.app.sdr.Uniden.wants = { false }
        com.rfsentinel.app.sdr.Uniden.position = { null }
        com.rfsentinel.app.usb.UsbWifi.stop(this)
        com.rfsentinel.app.usb.UsbBluetooth.stop(this)
        com.rfsentinel.app.sdr.SdrRadio.stop(this)
        // Its hooks point into this service: cleared, so a stopped scan isn't kept in memory by them.
        com.rfsentinel.app.sdr.SdrRadio.onAircraft = null
        com.rfsentinel.app.usb.UsbWifi.linkShare = null
        com.rfsentinel.app.sdr.SdrRadio.onPagerPage = null
        com.rfsentinel.app.sdr.SdrRadio.location = null
        if (gnssWatching) { GnssWatch.stop(this, gnssListener); gnssWatching = false }
        if (onlineWatchLazy.isInitialized()) onlineWatch.stop() // not built just to be stopped
        com.rfsentinel.app.esp.OuiSpyBle.onLiveChanged = null // its stop must not restart the phone's scan here
        com.rfsentinel.app.esp.OuiSpyBle.stop()
        com.rfsentinel.app.esp.MeshBle.stop()
        com.rfsentinel.app.esp.RadarDetector.stop()
        stopLink()
        // External hardware is gone with the scan: its "heard by" marks (External filter, badges) go too.
        com.rfsentinel.app.esp.HeardBy.esp.clear()
        com.rfsentinel.app.esp.HeardBy.usb.clear()
        com.rfsentinel.app.esp.HeardBy.usbBt.clear()
        com.rfsentinel.app.usb.ProbeIntel.clear()
        com.rfsentinel.app.data.ProbeLog.flush(this)
        nanRemoteId?.stop()
        if (audioDevicesWatched) {
            (getSystemService(AUDIO_SERVICE) as android.media.AudioManager).unregisterAudioDeviceCallback(audioDevices)
            audioDevicesWatched = false
        }
        bleEngine.stop()
        wifiEngine.stop()
        if (btStateReceiverRegistered) {
            try { unregisterReceiver(btStateReceiver) } catch (_: Exception) {}
            btStateReceiverRegistered = false
        }
        if (locationListening) stopLocationUpdates(getSystemService(LOCATION_SERVICE) as LocationManager)
        AlertPlayer.stopIntro()
        serviceScope.cancel()
        pipelineThread.quitSafely()
        cellMonitor?.close()
        com.rfsentinel.app.ui.ThreatBubble.hide(this)
        com.rfsentinel.app.ui.FloatingMap.hide(this)
        // The final history (taken above) and trace are taken synchronously, so a scan restarted right
        // away (new session, new trace) can't clear or reuse them; written after.
        val trip = TripRecorder.detach() // stopping the scanner ends the trace recording too
        val app = application as RFSentinelApp
        app.appScope.launch {
            history?.let { runCatching { writeHistory(it) }.onFailure { e -> Log.w(TAG, "History flush failed", e) } }
            trip?.let { runCatching { TripRecorder.persist(app, it) }.onFailure { e -> Log.w(TAG, "Trace save failed", e) } }
        }
        wakeLock?.let { if (it.isHeld) it.release() }
        Prefs.setStartedByCar(this, false)
        lastFix = null // only true while scanning: kept, it would pass for your position hours later
        isRunning = false
        refreshTile()
        StatusWidget.updateAll(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
