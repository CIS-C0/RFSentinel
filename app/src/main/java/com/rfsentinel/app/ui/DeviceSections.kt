package com.rfsentinel.app.ui

import android.content.Context
import com.rfsentinel.app.data.DetectionEntity
import com.rfsentinel.app.data.DeviceNames
import com.rfsentinel.app.data.KnownDeviceEntity
import com.rfsentinel.app.detect.AdStructure
import com.rfsentinel.app.detect.Advert
import com.rfsentinel.app.detect.Bytes
import com.rfsentinel.app.detect.DeviceIntel
import com.rfsentinel.app.detect.Hit
import com.rfsentinel.app.detect.VendorDb
import com.rfsentinel.app.oui.OuiWatchlist
import com.rfsentinel.app.service.DeviceRegistry
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/** One section of a device's page: its title and its rows. */
typealias DeviceSection = Pair<String, List<Pair<String, String>>>

/**
 * The sections of a device's page (why it's flagged, identity, drone Remote ID, history, raw advertisement).
 * Shared by the page and by the scanner, which saves them while the device is heard ([com.rfsentinel.app.data.LastHeard]),
 * so a device no longer in range shows the same details as when it was.
 */
object DeviceSections {
    /** A LoRa node's telemetry and how its last packet came in; only what it sent. */
    internal fun nodeRows(n: com.rfsentinel.app.esp.NodeStats, now: Long = System.currentTimeMillis(),
                          imperial: Boolean = com.rfsentinel.app.util.Units.imperial,
                          history: List<com.rfsentinel.app.esp.LoRaStats.Sample> = emptyList()): List<Pair<String, String>> {
        val m = n.metrics
        val out = mutableListOf<Pair<String, String>>()
        m.battery?.let { out += "Battery" to if (it > 100) "On outside power" else "$it%" }
        m.voltage?.takeIf { it > 0f }?.let { out += "Voltage" to String.format("%.2f V", it) }
        n.snr?.let { out += "Signal to noise" to String.format("%.1f dB", it) }
        n.hops?.let { out += "Hops" to if (it == 0) "Heard directly" else "Passed on by $it node" + if (it > 1) "s" else "" }
        m.channelUtil?.let { c ->
            out += "Channel use" to String.format("%.1f%%", c) + (m.airUtilTx?.let { String.format(" · its own sends %.1f%%", it) } ?: "")
        }
        m.uptimeS?.let { u ->
            out += "Up for" to when {
                u >= 86_400 -> "${u / 86_400} d ${u % 86_400 / 3_600} h"
                u >= 3_600 -> "${u / 3_600} h ${u % 3_600 / 60} min"
                else -> "${u / 60} min"
            }
        }
        m.temperatureC?.let { out += "Temperature" to if (imperial) String.format("%.1f °F", it * 9 / 5 + 32) else String.format("%.1f °C", it) }
        m.humidity?.let { out += "Humidity" to String.format("%.0f%%", it) }
        m.pressureHpa?.let { out += "Air pressure" to String.format("%.0f hPa", it) }
        out += trendRows(history, imperial)
        if (out.isNotEmpty()) {
            val min = (now - n.at) / 60_000
            out += "Node report" to if (min < 1) "Just now" else "$min min ago"
        }
        return out
    }


    /** Its telemetry over the last day as small bar plots, one row per value it reported at least [TREND_MIN] times. */
    internal fun trendRows(history: List<com.rfsentinel.app.esp.LoRaStats.Sample>, imperial: Boolean): List<Pair<String, String>> {
        if (history.size < TREND_MIN) return emptyList()
        val hours = ((history.last().at - history.first().at) / 3_600_000).coerceAtLeast(1)
        val span = if (hours == 1L) "the last hour" else "$hours h"
        fun row(name: String, fmt: String, pick: (com.rfsentinel.app.esp.LoRaStats.Sample) -> Float?): Pair<String, String>? {
            val v = history.mapNotNull(pick).takeLast(TREND_BARS)
            if (v.size < TREND_MIN) return null
            return "$name over $span" to spark(v) + "  " + String.format(fmt, v.first()) + " → " + String.format(fmt, v.last())
        }
        return listOfNotNull(
            row("Battery", "%.0f%%") { s -> s.metrics.battery?.takeIf { it in 0..100 }?.toFloat() },
            row("Voltage", "%.2f V") { s -> s.metrics.voltage?.takeIf { it > 0f } },
            row("Signal to noise", "%.1f dB") { it.snr },
            row("Channel use", "%.1f%%") { it.metrics.channelUtil },
            if (imperial) row("Temperature", "%.1f °F") { s -> s.metrics.temperatureC?.let { it * 9 / 5 + 32 } }
            else row("Temperature", "%.1f °C") { it.metrics.temperatureC },
            row("Humidity", "%.0f%%") { it.metrics.humidity },
            row("Air pressure", "%.0f hPa") { it.metrics.pressureHpa },
        )
    }

    /** [v] as block characters, lowest to highest; flat when it doesn't change. */
    internal fun spark(v: List<Float>): String {
        val lo = v.min(); val hi = v.max()
        return v.joinToString("") { x -> BARS[if (hi - lo < 1e-6f) 3 else Math.round((x - lo) / (hi - lo) * 7)].toString() }
    }
    private const val BARS = "▁▂▃▄▅▆▇█"
    private const val TREND_MIN = 3
    private const val TREND_BARS = 24

    const val FLAGGED = "Why it's flagged"
    const val NOT_FLAGGED = "Not flagged"
    const val WAS_FLAGGED = "Why it was flagged"
    const val HISTORY = "History"
    const val RAW = "Raw advertisement"

    private fun dateFmt() = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)

    /**
     * Every section for [mac]: [s] is the device as heard now (null when it isn't), [known] its saved record,
     * [pastMatches] / [pastHits] its match history. [saving]: the History section keeps only what this sighting adds
     * (the saved record and match history are read again when it's shown).
     */
    fun build(
        context: Context, mac: String, s: DeviceRegistry.Snapshot?, known: KnownDeviceEntity?,
        pastMatches: List<DetectionEntity>, pastHits: List<Hit>, saving: Boolean = false
    ): List<DeviceSection> {
        val out = mutableListOf<DeviceSection>()
        val a = s?.advert
        val dateFmt = dateFmt()
        val knownType = known?.let { DeviceIntel.savedType(it.deviceType, it.vendor, it.mac) }

        // Why flagged
        if (s == null && pastHits.isNotEmpty()) {
            out += WAS_FLAGGED to pastMatchRows(pastMatches, pastHits)
        } else if (s != null) {
            out += if (s.hits.isEmpty()) {
                NOT_FLAGGED to listOf("Result" to "No watchlist entry or equipment signature matched.")
            } else {
                FLAGGED to s.hits.flatMap { h ->
                    listOf(
                        "● ${h.label}" to "${h.tier.label} match, ${h.confidence}% · ${h.category.title}",
                        "   Why" to h.evidence,
                        "   Based on" to h.source
                    )
                }
            }
        }

        // Identity
        val id = mutableListOf<Pair<String, String>>()
        (s?.deviceType ?: knownType)?.let { id += "Device type" to it }
        // The category the list files it under (a device no longer heard: from its saved type and name).
        (s?.let { DeviceFilter.seen(it) } ?: knownType?.let {
            DeviceFilter.Seen(mac, it, known?.name, pastHits, emptySet(), pastHits.isNotEmpty(), vendor = VendorDb.macVendor(mac))
        })?.let { id += "Category" to DeviceOrder.categoryLabel(it) }
        (s?.name ?: known?.name)?.let { id += (if (a?.isWifi == true) "Network name (SSID)" else "Advertised name") to it }
        VendorDb.macVendor(mac)?.let { id += "Address registrant (IEEE)" to it }
        a?.manufacturerData?.keys?.forEach { cid ->
            id += "Bluetooth company" to (VendorDb.company(cid) ?: "Unknown") + String.format(" (0x%04X)", cid)
        }
        if (s == null) pastMatches.firstOrNull { it.source == "BLE" || it.source == "WIFI" }?.let { m ->
            // The radio side as saved with its last match.
            id += "Radio" to (if (m.source == "BLE") "Bluetooth LE" else "WiFi") + (m.radio?.let { " · $it" } ?: "")
            m.heardBy?.let { id += "Heard by" to it }
        }
        if (s != null) {
            id += "Address type" to s.addressType.label
            id += "Trackability" to s.addressType.trackability(known?.firstSeen, known?.lastSeen, known?.sessions ?: 0,
                DeviceRegistry.linkedFrom(mac) != null)
            id += "Radio" to s.sources.joinToString(" + ") { if (it == Advert.Source.BLE) "Bluetooth LE" else "WiFi" }
            id += "Heard by" to com.rfsentinel.app.esp.HeardBy.tag(mac, s.source, s.name)
        }
        a?.connectable?.let { id += "Connectable" to if (it) "Yes (accepts connections)" else "No (broadcast only)" }
        a?.phy?.let { id += "PHY" to it }
        a?.txPower?.let { id += "Advertised TX power" to "$it dBm" }
        s?.facts?.forEach { id += it }
        DeviceNames.lookalike(mac, DeviceRegistry.fingerprintOf(DeviceRegistry.currentAddress(mac)))?.let {
            id += "Looks like" to "Your \"$it\": its adverts look the same, so it's that device under a new address, or one of the same model"
        }
        DeviceRegistry.companions(DeviceRegistry.currentAddress(mac)).takeIf { it.isNotEmpty() }?.let { c ->
            id += "Moved together with" to c.joinToString("\n") { (m, label) -> (DeviceNames.of(m) ?: label) + " · " + m }
        }
        s?.hits?.firstOrNull { it.category == com.rfsentinel.app.detect.Category.TRACKER }
            ?.takeIf { !com.rfsentinel.app.detect.SignatureEngine.reportsOwnerState(it) }?.let {
                DeviceRegistry.ownerPhone(DeviceRegistry.currentAddress(mac))?.let { phone ->
                    id += "With its owner" to "Moved with $phone at every place: most likely that phone owner's tag, so it doesn't alert as following you"
                }
            }
        // A Meshtastic node's own report (telemetry) and how the radio heard it.
        com.rfsentinel.app.esp.LoRaStats.of(mac)?.let { id += nodeRows(it, history = com.rfsentinel.app.esp.LoRaStats.historyOf(mac)) }
        // Heard by a USB WiFi adapter / Marauder board: its WPS block, fingerprint, network requests.
        com.rfsentinel.app.usb.ProbeIntel.of(mac)?.let { r ->
            if (r.hidden) id += "Hidden network" to (s?.name?.let { "Its name, \"$it\", was revealed by a device joining or asking for it" }
                ?: "It hides its name - shown once a device joins or asks for it (USB WiFi adapter)")
            r.wps?.deviceName?.let { id += "Device name (WPS)" to it }
            r.wps?.product?.let { id += "Maker / model (WPS)" to it }
            r.wps?.uuid?.let { u ->
                id += "WPS UUID" to u + if (OuiWatchlist.isFingerprintWatched(com.rfsentinel.app.usb.ProbeIntel.uuidKey(u))) " · on your watchlist" else
                    " (same on every address this device uses - Watchlist can watch it)"
            }
            r.traits?.let { id += "Probe details" to it }
            r.fingerprint?.let { fp ->
                val n = com.rfsentinel.app.usb.ProbeIntel.sharing(fp)
                id += "Probe fingerprint" to fp + (if (n > 1) " · shared by $n addresses this session" else "") +
                    if (OuiWatchlist.isFingerprintWatched(fp)) " · on your watchlist" else
                    " (same for every device of this model / OS - Watchlist can watch it)"
            }
            r.skeleton?.let { sk ->
                id += "Probe shape" to "%08x".format(sk) + (com.rfsentinel.app.detect.SignatureEngine.probeShapeNote(sk)?.let { " · $it" } ?: "") +
                    if (OuiWatchlist.isFingerprintWatched(com.rfsentinel.app.usb.ProbeIntel.shapeKey(sk))) " · on your watchlist" else ""
            }
            if (r.probed.isNotEmpty()) id += "Networks it asked for" to r.probed.reversed().joinToString(", ")
        }
        a?.wifi?.probeRun?.let { run ->
            id += "Wildcard probes" to run.describe() +
                if (run.nonStop) " · non-stop, like a mains-powered fixed device" else ""
        }
        if (id.isNotEmpty()) out += "Identity" to id

        // Drone Remote ID
        s?.remoteId?.let { r ->
            val rows = mutableListOf<Pair<String, String>>()
            r.uasId?.let { rows += "UAS ID" to it }
            r.idType?.let { rows += "ID type" to it }
            r.uaType?.let { rows += "Aircraft type" to it }
            r.status?.let { rows += "Status" to it }
            if (r.hasPosition) rows += "Drone position" to String.format(Locale.US, "%.6f, %.6f", r.latitude, r.longitude)
            r.altitudeGeoM?.let { rows += "Altitude (WGS84)" to com.rfsentinel.app.util.Units.length(it) }
            r.heightM?.let { rows += "Height above takeoff/ground" to com.rfsentinel.app.util.Units.length(it) }
            r.speedMs?.let { rows += "Ground speed" to String.format(Locale.US, "%.1f m/s (%s)", it, com.rfsentinel.app.util.Units.speed(it)) }
            r.verticalSpeedMs?.let { rows += "Vertical speed" to String.format(Locale.US, "%.1f m/s", it) }
            r.directionDeg?.let { rows += "Heading" to "$it°" }
            if (r.hasOperatorPosition) rows += "Operator position" to String.format(Locale.US, "%.6f, %.6f", r.operatorLatitude, r.operatorLongitude)
            r.operatorId?.let { rows += "Operator ID" to it }
            r.selfIdDescription?.let { rows += "Description" to it }
            out += "Drone Remote ID (ASTM F3411)" to rows
        }

        // Session & history
        out += HISTORY to if (saving) heardRows(context, s) else {
            val hist = mutableListOf<Pair<String, String>>()
            if (s != null) hist += "First heard this session" to DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(s.firstSeen))
            hist += savedRows(known, pastMatches)
            hist += heardRows(context, s)
            hist
        }

        // Raw advertisement
        if (a != null) {
            val raw = mutableListOf<Pair<String, String>>()
            a.manufacturerData.forEach { (cid, data) ->
                raw += String.format("Manufacturer 0x%04X", cid) to Bytes.hex(data)
            }
            a.serviceUuids.forEach { u ->
                val short = Advert.shortOf(u)
                raw += "Service UUID" to (if (short != null) String.format("0x%04X", short) + (VendorDb.uuid16(short)?.let { " - $it" } ?: "") else u.toString())
            }
            a.serviceData.forEach { (u, data) ->
                val short = Advert.shortOf(u)
                val label = if (short != null) String.format("0x%04X", short) + (VendorDb.uuid16(short)?.let { " $it" } ?: "") else u.toString()
                raw += "Service data $label" to Bytes.hex(data)
            }
            AdStructure.parse(a.rawBytes).forEach { ad ->
                raw += String.format("AD 0x%02X %s", ad.type, ad.typeName) to Bytes.hex(ad.data).ifEmpty { "(empty)" }
            }
            a.wifi?.let { w ->
                raw += "Capabilities" to w.capabilities.ifEmpty { "(none)" }
                raw += "Information elements" to "${w.infoElements.size}" +
                    if (w.infoElements.isNotEmpty()) " (IDs " + w.infoElements.map { it.first }.distinct().joinToString() + ")" else ""
            }
            if (raw.isNotEmpty()) out += RAW to raw
        }
        return out
    }

    /** What it matched when it was heard (the newest match of each kind), from the match history. */
    fun pastMatchRows(pastMatches: List<DetectionEntity>, pastHits: List<Hit>): List<Pair<String, String>> {
        val dateFmt = dateFmt()
        return pastMatches.distinctBy { it.label }.take(pastHits.size).zip(pastHits).flatMap { (m, h) ->
            listOfNotNull(
                "● ${h.label}" to "${h.tier.label} match, ${h.confidence}% · ${h.category.title}",
                h.evidence.takeIf { it.isNotBlank() }?.let { "   Why" to it },
                "   Last matched" to dateFmt.format(Date(m.timestamp))
            )
        }
    }

    /** The saved record and match history. */
    fun savedRows(known: KnownDeviceEntity?, pastMatches: List<DetectionEntity>): List<Pair<String, String>> {
        val dateFmt = dateFmt()
        val hist = mutableListOf<Pair<String, String>>()
        known?.let {
            hist += "First ever seen" to dateFmt.format(Date(it.firstSeen))
            hist += "Last seen (saved)" to dateFmt.format(Date(it.lastSeen))
            hist += "Scanning sessions seen in" to "${it.sessions}"
            hist += "Detect count" to "${it.detectCount} (at most one per minute)"
        } ?: run { hist += "History" to "First time this address has been heard" }
        if (pastMatches.isNotEmpty()) {
            hist += "Logged matches" to "${pastMatches.size}" + (if (pastMatches.size >= 200) "+" else "")
            pastMatches.take(5).forEach { m ->
                hist += dateFmt.format(Date(m.timestamp)) to "${m.label} · ${m.rssi} dBm" +
                    (if (m.latitude != null) String.format(Locale.US, " · %.5f, %.5f", m.latitude, m.longitude) else "")
            }
        }
        return hist
    }

    /** What this sighting adds: how far it came along, where it was placed. */
    private fun heardRows(context: Context, s: DeviceRegistry.Snapshot?): List<Pair<String, String>> {
        val hist = mutableListOf<Pair<String, String>>()
        if (s != null && s.path.size >= 2) {
            val first = s.path.first()
            val moved = s.path.maxOf { DeviceRegistry.metersBetween(first.lat, first.lon, it.lat, it.lon) }
            hist += "Travelled with you" to "${com.rfsentinel.app.util.Units.length(moved)} while in range"
        }
        s?.broadcast?.let { b ->
            hist += "Position (its own GPS, over V2X)" to String.format(Locale.US, "%.6f, %.6f", b.lat, b.lon)
        } ?: s?.located?.let { e ->
            hist += "Pinpointed position" to String.format(Locale.US, "%.6f, %.6f · ", e.lat, e.lon) +
                com.rfsentinel.app.detect.Locator.describe(e)
        } ?: s?.takeIf { it.best != null && !it.following && com.rfsentinel.app.util.Prefs.pinpointFlagged(context) }?.let {
            hist += "Pinpointing" to "Not yet: pass it from more than one side (around the block) and it is placed on the map " +
                "with the circle it is very likely in"
        }
        return hist
    }
}
