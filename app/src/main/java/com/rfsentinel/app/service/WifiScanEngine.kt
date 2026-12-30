package com.rfsentinel.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.SystemClock
import androidx.core.content.ContextCompat

/**
 * Passive WiFi access-point scanner. NOTE: android.net.wifi.WifiManager
 * scan results only surface access points / hotspots being broadcast -
 * a laptop or MDT acting purely as a WiFi *client* (not broadcasting its
 * own AP/hotspot) will not appear here. This is a real limitation: most
 * in-vehicle laptops (e.g. Panasonic Toughbooks) connect out via cellular
 * and don't broadcast a discoverable AP, so this engine mainly helps for
 * equipment that runs its own WiFi hotspot (some body-cam docking
 * stations, mobile routers, etc).
 */
class WifiScanEngine(
    private val context: Context,
    private val onResults: (List<ScanResult>) -> Unit
) {
    private val wifiManager =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private var registered = false
    /** The newest result handed on (its ScanResult.timestamp). */
    private var newestUs = 0L
    /** Scan requests Android refused in a row (its limit of about 4 per 2 minutes, or WiFi scanning off). */
    @Volatile var refused = 0
        private set

    /** Nothing this app can do: a restart wouldn't help, and an external adapter still hears WiFi. */
    val heldByCar get() = heldByCar(refused, com.rfsentinel.app.car.CarState.connected)

    // Since [start], for the log: requests Android took and refused, broadcasts, and networks it handed over.
    private var asked = 0; private var turnedDown = 0; private var broadcasts = 0; private var heard = 0
    /** What came of the requests: tells Android's limit, a radio kept busy and a silent street apart. */
    private fun tally() = "WiFi so far: $asked scans asked for, $turnedDown refused, $broadcasts results from Android, $heard fresh networks; " +
        "Android's scan limit ${if (com.rfsentinel.app.util.Prefs.wifiScanThrottled(context)) "on" else "off"}, WiFi " +
        (if (runCatching { wifiManager.isWifiEnabled }.getOrDefault(false)) "on" else "off")

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) { broadcasts++; read(MAX_RESULT_AGE_US) }
    }

    private fun read(maxAgeUs: Long) {
        // Even when OUR request was throttled (EXTRA_RESULTS_UPDATED = false) the
        // cached results may come from another app's fresh scan, so use them - but
        // only entries actually heard recently. The cache also holds access points
        // from minutes ago; replaying those as "seen now" would place them at your
        // current position and could fake a device following you.
        try {
            val nowUs = SystemClock.elapsedRealtime() * 1000
            // Every band, always: the WiFi bands setting is for external adapters only.
            // And only once each: a broadcast without a new scan carries the same results again.
            val fresh = wifiManager.scanResults.filter { nowUs - it.timestamp <= maxAgeUs && it.timestamp > newestUs }
            if (fresh.isNotEmpty()) { newestUs = fresh.maxOf { it.timestamp }; heard += fresh.size; onResults(fresh) }
        } catch (e: SecurityException) {
            // Missing location permission - caller should have requested it already.
        }
    }

    companion object {
        /** Cached scan results older than this are ignored (ScanResult.timestamp is µs since boot). */
        const val MAX_RESULT_AGE_US = 30_000_000L
        /** What Android heard just before the scan started: no older than an advert's time can say ([AdvertFactory.heardAt]). */
        private const val START_AGE_US = 10_000_000L

        /**
         * Android allows an app 4 scans in 2 minutes unless its throttle is off (Developer options): asked every 5 s, all 4
         * go in the first 15 s and WiFi is deaf for the next 105. Evenly spread, the longest gap is 30 s.
         */
        /**
         * Wireless Android Auto runs over the phone's own WiFi, and Android then refuses every scan until it lets go: on
         * recorded drives the first request was refused, and scans came back the second Android Auto left the car's WiFi.
         */
        internal fun heldByCar(refused: Int, car: Boolean) = car && refused >= 3
        internal fun refusedText(car: Boolean) = if (car) "WiFi: Android refuses scans while Android Auto uses the phone's WiFi"
            else "WiFi: Android is refusing scan requests (its limit, no location access, or WiFi scanning is off)"

        fun pollMs(chosenMs: Long, throttled: Boolean) = if (throttled) maxOf(chosenMs, 30_000L) else chosenMs
    }

    fun start() {
        if (registered) return
        newestUs = 0L; refused = 0
        asked = 0; turnedDown = 0; broadcasts = 0; heard = 0
        val filter = IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
        // Protected system broadcasts still reach NOT_EXPORTED receivers.
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        registered = true
        // The first scan takes Android about 4 s: until then, what it has just heard anyway.
        read(START_AGE_US)
    }

    fun stop() {
        if (!registered) return
        com.rfsentinel.app.util.HwLogs.phone.log(tally())
        try {
            context.unregisterReceiver(receiver)
        } catch (e: Exception) {
            // already unregistered
        }
        registered = false
    }

    /**
     * Android throttles startScan() to a handful of calls per app per ~2 minutes
     * outside a small allowance (varies by OEM/API level). A foreground service
     * with a visible notification improves - but doesn't eliminate - this.
     */
    fun requestScan(): Boolean {
        try {
            @Suppress("DEPRECATION") // no replacement API; still the only way to request a scan
            val taken = wifiManager.startScan()
            asked++
            if (taken) refused = 0 else { refused++; turnedDown++; com.rfsentinel.app.ui.LiveWindow.wifiRefusedAt = System.currentTimeMillis() }
            com.rfsentinel.app.util.HwLogs.phone.logStatus("WiFi", if (refused >= 3) refusedText(com.rfsentinel.app.car.CarState.connected) else "WiFi: scanning")
            return taken
        } catch (e: Exception) {
            // Throttled or disabled - safe to ignore, next cycle will retry.
            return false
        }
    }
}
