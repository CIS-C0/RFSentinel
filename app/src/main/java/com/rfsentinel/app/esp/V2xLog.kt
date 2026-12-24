package com.rfsentinel.app.esp

import com.rfsentinel.app.detect.Hit
import com.rfsentinel.app.usb.PcapRecorder

/** The V2X2MAP firmware sends the frame only; its position is what counts. */
private const val NOMINAL_RSSI = -70

/**
 * The V2X frames one board hears, from the V2X2MAP firmware ([EspReader]) or RFS-32 Relay ([SentinelBoard]). Emergency
 * vehicles (their role, light bar and siren, and their "emergency vehicle approaching" warnings) are passed on at the position
 * they broadcast; ordinary traffic is only counted. Every frame also goes to a .pcap recording when one runs.
 */
class V2xLog {
    private val stations = HashMap<String, Long>()
    /** Stations known to be emergency vehicles, with their last match (status-only frames carry no role). */
    private val emergency = HashMap<String, Pair<Long, Hit>>()
    private val batch = LinkedHashMap<String, EspSighting>()
    var frames = 0L; private set

    fun frame(f: ByteArray, rssi: Int?, now: Long) {
        frames++
        PcapRecorder.frame(f, 0, f.size, V2x.CCH_MHZ, rssi, now)
        val m = V2x.decode(f) ?: return
        stations[m.mac] = now
        // A vehicle's status-only frames keep its last match; a traffic light's state is only what it says now.
        val hit = V2x.hit(m) ?: (if (V2x.isVehicle(m)) emergency[m.mac]?.second else null) ?: return
        emergency[m.mac] = now to hit
        // No position in the message (a traffic light's state, an alert): placed where the phone is.
        val at = m.lat?.let { la -> m.lon?.let { lo -> la to lo } }
        batch[m.mac] = EspSighting(
            mac = m.mac, rssi = rssi ?: NOMINAL_RSSI, ble = false,
            name = V2x.name(m), frequencyMhz = V2x.CCH_MHZ,
            hits = listOf(hit), position = at
        )
    }

    /** The emergency vehicles since the last call. */
    fun drain(): List<EspSighting> = batch.values.toList().also { batch.clear() }

    fun summary(now: Long): String {
        stations.entries.removeAll { now - it.value > 60_000 }
        emergency.entries.removeAll { now - it.value.first > 5 * 60_000 }
        val live = emergency.count { now - it.value.first < 60_000 }
        return "${stations.size} stations in range" + (if (live > 0) " · $live emergency vehicle${if (live == 1) "" else "s"}" else "")
    }
}
