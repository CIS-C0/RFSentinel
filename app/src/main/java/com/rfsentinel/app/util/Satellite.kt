package com.rfsentinel.app.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build

/**
 * Phone plans with satellite data (T-Satellite and others) let only apps marked for it through (the manifest's
 * PROPERTY_SATELLITE_DATA_OPTIMIZED), and expect them to send very little. While [on], only Sentinel Link's internet relay
 * goes on by itself: maps, cameras, aircraft, Waze and update checks wait for a normal network.
 */
object Satellite {
    @Volatile var on = false
        private set

    class Waiting : java.io.IOException("Waiting for a normal network: on satellite, only Sentinel Link is sent")

    /** Older Android versions don't know these flags, and a flag they don't know reads as missing. So can a VPN's: it must not turn the map off. */
    internal fun narrow(sdk: Int, satellite: Boolean, notConstrained: Boolean, vpnOrWifi: Boolean = false) =
        (sdk >= 35 && satellite) || (sdk >= 36 && !notConstrained && !vpnOrWifi)

    fun watch(context: Context) {
        if (Build.VERSION.SDK_INT < 35) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, c: NetworkCapabilities) = set(narrow(Build.VERSION.SDK_INT,
                c.hasTransport(NetworkCapabilities.TRANSPORT_SATELLITE), Build.VERSION.SDK_INT < 36 || c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_BANDWIDTH_CONSTRAINED),
                listOf(NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.TRANSPORT_ETHERNET).any(c::hasTransport)))
            override fun onLost(network: Network) = set(false)
        }
        runCatching { context.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(cb) }
            .onFailure { HwLogs.link.log("satellite: network not watched - ${HwLog.describe(it)}") }
    }

    private fun set(v: Boolean) {
        if (v == on) return
        on = v
        HwLogs.link.log(if (v) "satellite: slow network, only the relay is sent" else "satellite: normal network again")
        android.os.Handler(android.os.Looper.getMainLooper()).post { applyToMap() }
    }

    /** The map fetches its tiles itself: offline while [on], else back to Android's own answer. Nothing to do before the map exists. */
    fun applyToMap() { runCatching { org.maplibre.android.MapLibre.setConnected(if (on) false else null) } }

    internal fun setForTest(v: Boolean) { on = v }
}
