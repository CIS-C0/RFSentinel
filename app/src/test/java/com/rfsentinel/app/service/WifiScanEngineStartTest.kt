package com.rfsentinel.app.service

import android.content.Context
import android.content.Intent
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.Looper
import android.os.SystemClock
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class WifiScanEngineStartTest {

    /** Heard seconds before Start: listed at once and only once; older ones stay out. */
    @Test fun whatAndroidJustHeardComesAtOnce() {
        val app = RuntimeEnvironment.getApplication()
        SystemClock.setCurrentTimeMillis(100_000)
        val nowMs = SystemClock.elapsedRealtime()
        @Suppress("DEPRECATION") fun ap(mac: String, ageMs: Long) = ScanResult().apply { BSSID = mac; SSID = mac; timestamp = (nowMs - ageMs) * 1000 }
        val wifi = shadowOf(app.getSystemService(Context.WIFI_SERVICE) as WifiManager)
        wifi.setScanResults(listOf(ap("fresh", 3_000), ap("old", 15_000)))
        val got = ArrayList<List<String>>()
        val engine = WifiScanEngine(app) { l -> got += l.map { it.BSSID } }
        engine.start()
        assertEquals(listOf(listOf("fresh")), got)
        fun results() { app.sendBroadcast(Intent(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)); shadowOf(Looper.getMainLooper()).idle() }
        results()
        assertEquals(1, got.size)
        wifi.setScanResults(listOf(ap("fresh", 0)))
        results()
        assertEquals(listOf("fresh"), got.last())
        assertEquals(2, got.size)
        engine.stop()
    }

    /** Wireless Android Auto holds the phone's WiFi: said as such, and no restart for it. */
    @Test fun refusalsInTheCarAreAndroidAutos() {
        assertEquals(true, WifiScanEngine.heldByCar(3, true))
        assertEquals(false, WifiScanEngine.heldByCar(2, true))
        assertEquals(false, WifiScanEngine.heldByCar(9, false))
        assertEquals(true, "Android Auto" in WifiScanEngine.refusedText(true))
        assertEquals(false, "Android Auto" in WifiScanEngine.refusedText(false))
    }
}
