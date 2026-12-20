package com.rfsentinel.app.util

/**
 * Very coarse signal-strength banding. RSSI is NOT a reliable distance
 * measure (it varies with antenna orientation, obstacles, device power
 * settings) - treat this as "closer/farther", never as meters.
 */
object ProximityUtil {
    /** No reading at all (a LoRa node from a radio's node list): shown as "Signal unknown", never as a weak signal. */
    const val UNKNOWN = -127

    fun known(rssi: Int) = rssi > UNKNOWN

    /** "Near -45 dBm", or "Signal unknown". */
    fun signal(rssi: Int): String = if (known(rssi)) "${band(rssi)} $rssi dBm" else "Signal unknown"

    fun band(rssi: Int): String = when {
        rssi >= -60 -> "Near"
        rssi >= -80 -> "Nearby"
        else -> "Far"
    }
}
