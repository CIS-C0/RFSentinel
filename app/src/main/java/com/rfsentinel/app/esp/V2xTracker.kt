package com.rfsentinel.app.esp

import com.rfsentinel.app.detect.Hit

/**
 * V2X frames of one radio (a V2X board, or a USB WiFi adapter on the 5.9 GHz channels) turned into what the scan is told:
 * emergency vehicles, road works and traffic lights, at the position they broadcast. Ordinary traffic is only counted.
 */
class V2xTracker {
    private val stations = HashMap<String, Long>()
    /** Stations known to be emergency vehicles, with their last match (status-only frames carry no role). */
    private val emergency = HashMap<String, Pair<Long, Hit>>()
    var frames = 0L; private set
    /** An emergency vehicle just turned up: pass it on now, not with the next batch. Cleared by the reader. */
    var urgent = false

    /** One 802.11 frame without its checksum, heard on [mhz] at [rssi] dBm; null when it's nothing to report. */
    fun frame(f: ByteArray, mhz: Int, rssi: Int, now: Long): EspSighting? {
        frames++
        val m = V2x.decode(f) ?: return null
        com.rfsentinel.app.util.PreemptionLog.v2x(m)
        if (m.states.isNotEmpty()) TrafficLights.onStates(m.states, android.os.SystemClock.elapsedRealtime(), now)
        if (m.junctions.isNotEmpty()) TrafficLights.onJunctions(m.junctions, android.os.SystemClock.elapsedRealtime())
        stations[m.mac] = now
        // A vehicle's status-only frames keep its last match; a traffic light's state is only what it says now.
        val hit = V2x.hit(m) ?: (if (V2x.isVehicle(m)) emergency[m.mac]?.second else null) ?: return null
        if (emergency.put(m.mac, now to hit) == null) urgent = true
        // No position in the message (a traffic light's state, an alert): placed where the phone is.
        val at = m.lat?.let { la -> m.lon?.let { lo -> la to lo } }
        return EspSighting(mac = m.mac, rssi = rssi, ble = false, name = V2x.name(m), frequencyMhz = mhz, hits = listOf(hit), position = at)
    }

    /** "12 stations in range · 1 emergency vehicle", forgetting the ones long gone. */
    fun summary(now: Long): String {
        stations.entries.removeAll { now - it.value > 60_000 }
        emergency.entries.removeAll { now - it.value.first > 5 * 60_000 }
        val live = emergency.count { now - it.value.first < 60_000 }
        val lights = TrafficLights.heard()
        return "${stations.size} stations in range" + (if (lights > 0) " · $lights traffic light${if (lights == 1) "" else "s"}" else "") + if (live > 0) " · $live emergency vehicle${if (live == 1) "" else "s"}" else ""
    }
}
