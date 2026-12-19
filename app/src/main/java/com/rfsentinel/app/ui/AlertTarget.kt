package com.rfsentinel.app.ui

import android.content.Context
import android.content.Intent

/** Where an alert opens, the same from its notification, its list row and the alert history. */
object AlertTarget {
    /** [key] as [com.rfsentinel.app.data.AlertLog] keeps it; [mac] for a device; [lat] / [lon] where it was. */
    fun intent(context: Context, key: String, mac: String? = null, lat: Double? = null, lon: Double? = null): Intent {
        fun of(c: Class<*>) = Intent(context, c)
        fun device(m: String) = of(DeviceDetailActivity::class.java).putExtra(DeviceDetailActivity.EXTRA_MAC, m)
        if (mac != null) return device(mac)
        MapActivity.onlineIntent(context, key, lat, lon)?.let { return it }
        return when {
            key.startsWith("tpmsbt:") -> device(key.removePrefix("tpmsbt:"))
            key.startsWith("vehicle:") && !key.startsWith("vehicle:tpms:") -> device(key.removePrefix("vehicle:"))
            key.startsWith("p25") -> of(P25Activity::class.java)
            key.startsWith("pager:") -> of(PagerActivity::class.java)
            key.startsWith("cell") -> of(CellTowersActivity::class.java)
            key.startsWith("gnss:") -> of(GnssActivity::class.java)
            key.startsWith("radio:") || key.startsWith("tpms:") -> of(DetectionLogActivity::class.java)
            lat != null && lon != null -> of(MapActivity::class.java)
                .putExtra(MapActivity.EXTRA_CENTER_LAT, lat).putExtra(MapActivity.EXTRA_CENTER_LON, lon)
            else -> of(DetectionLogActivity::class.java)
        }
    }
}
