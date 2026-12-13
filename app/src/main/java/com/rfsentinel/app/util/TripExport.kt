package com.rfsentinel.app.util

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.rfsentinel.app.data.TripDeviceEntity
import com.rfsentinel.app.data.TripEntity
import com.rfsentinel.app.data.TripPingEntity
import com.rfsentinel.app.data.TripPointEntity
import com.rfsentinel.app.detect.DeviceIntel
import com.rfsentinel.app.util.ExportText.iso
import com.rfsentinel.app.util.ExportText.local
import java.util.Locale

/**
 * Exports a recorded trace: your GPS track plus the devices heard along it
 * (placed where their signal was strongest), and every logged sighting when "Log every sighting in traces" was on.
 * Pure Kotlin, unit-tested.
 */
object TripExport {

    private fun x(s: String?): String = ExportText.xml(s)
    private fun q(s: String?): String = ExportText.csv(s)

    private fun describe(d: TripDeviceEntity) = buildString {
        append(d.mac)
        d.vendor?.let { append(" - ").append(it) }
        d.category?.let { append(" - ").append(it).append(' ').append(d.confidence).append('%') }
        append(" - best ").append(d.bestRssi).append(" dBm")
        d.evidence?.let { append(" - ").append(it) }
        d.probedList.takeIf { it.isNotEmpty() }?.let { append(" - asked for: ").append(it.joinToString(", ")) }
    }

    /** The sightings of the exported devices (only the flagged ones' with [onlyFlagged]), each with its device's label. */
    private fun sightings(pings: List<TripPingEntity>, devices: List<TripDeviceEntity>, onlyFlagged: Boolean): List<Pair<TripPingEntity, String>> {
        val byMac = devices.associateBy { it.mac }
        return pings.mapNotNull { p ->
            val d = byMac[p.mac]
            if (onlyFlagged && d?.flagged != true) null else p to (d?.label ?: p.mac)
        }
    }

    /** GPX 1.1: one track segment + a waypoint per positioned device, and one per sighting (type SIGHTING). */
    fun gpx(trip: TripEntity, points: List<TripPointEntity>, devices: List<TripDeviceEntity>, onlyFlagged: Boolean,
            pings: List<TripPingEntity> = emptyList()): String {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<gpx version=\"1.1\" creator=\"RF Sentinel\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
        sb.append("  <metadata><name>").append(x(trip.name)).append("</name><time>").append(iso(trip.startTime)).append("</time></metadata>\n")
        devices.filter { it.lat != null && (!onlyFlagged || it.flagged) }.forEach { d ->
            sb.append(String.format(Locale.US, "  <wpt lat=\"%.7f\" lon=\"%.7f\">\n", d.lat, d.lon))
            sb.append("    <time>").append(iso(d.lastSeen)).append("</time>\n")
            sb.append("    <name>").append(x(d.label)).append("</name>\n")
            sb.append("    <desc>").append(x(describe(d))).append("</desc>\n")
            sb.append("    <type>").append(x(d.category ?: "DEVICE")).append("</type>\n")
            sb.append("  </wpt>\n")
        }
        sightings(pings, devices, onlyFlagged).forEach { (p, label) ->
            sb.append(String.format(Locale.US, "  <wpt lat=\"%.7f\" lon=\"%.7f\"><time>%s</time>", p.lat, p.lon, iso(p.time)))
                .append("<name>").append(x(label)).append("</name><desc>").append(x("${p.mac} - ${p.rssi} dBm")).append("</desc>")
                .append("<type>SIGHTING</type></wpt>\n")
        }
        sb.append("  <trk><name>").append(x(trip.name)).append("</name><trkseg>\n")
        points.forEach { p ->
            sb.append(String.format(Locale.US, "    <trkpt lat=\"%.7f\" lon=\"%.7f\"><time>%s</time></trkpt>\n", p.lat, p.lon, iso(p.time)))
        }
        sb.append("  </trkseg></trk>\n</gpx>\n")
        return sb.toString()
    }

    /** KML: the trace as a line, devices as placemarks (flagged in red, others grey). */
    fun kml(trip: TripEntity, points: List<TripPointEntity>, devices: List<TripDeviceEntity>, onlyFlagged: Boolean,
            pings: List<TripPingEntity> = emptyList()): String {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<kml xmlns=\"http://www.opengis.net/kml/2.2\">\n<Document>\n")
        sb.append("  <name>").append(x(trip.name)).append("</name>\n")
        sb.append("  <Style id=\"trace\"><LineStyle><color>ff2d62e0</color><width>4</width></LineStyle></Style>\n")
        sb.append("  <Style id=\"flagged\"><IconStyle><color>ff1a26b3</color></IconStyle></Style>\n")
        sb.append("  <Style id=\"device\"><IconStyle><color>ff9e9e9e</color><scale>0.6</scale></IconStyle></Style>\n")
        sb.append("  <Style id=\"sighting\"><IconStyle><scale>0.3</scale></IconStyle></Style>\n")
        if (points.size >= 2) {
            sb.append("  <Placemark><name>Trace</name><styleUrl>#trace</styleUrl><LineString><tessellate>1</tessellate><coordinates>\n")
            points.forEach { p -> sb.append(String.format(Locale.US, "    %.7f,%.7f,0\n", p.lon, p.lat)) }
            sb.append("  </coordinates></LineString></Placemark>\n")
        }
        devices.filter { it.lat != null && (!onlyFlagged || it.flagged) }.forEach { d ->
            sb.append("  <Placemark><name>").append(x(d.label)).append("</name>")
                .append("<styleUrl>#").append(if (d.flagged) "flagged" else "device").append("</styleUrl>")
                .append("<description>").append(x(describe(d) + " - " + local(d.firstSeen))).append("</description>")
                .append(String.format(Locale.US, "<Point><coordinates>%.7f,%.7f,0</coordinates></Point></Placemark>\n", d.lon, d.lat))
        }
        val seen = sightings(pings, devices, onlyFlagged)
        if (seen.isNotEmpty()) {
            sb.append("  <Folder><name>Every sighting</name>\n")
            seen.forEach { (p, label) ->
                sb.append("    <Placemark><name>").append(x(label)).append("</name><styleUrl>#sighting</styleUrl>")
                    .append("<description>").append(x("${p.mac} - ${p.rssi} dBm - ${local(p.time)}")).append("</description>")
                    .append(String.format(Locale.US, "<Point><coordinates>%.7f,%.7f,0</coordinates></Point></Placemark>\n", p.lon, p.lat))
            }
            sb.append("  </Folder>\n")
        }
        sb.append("</Document>\n</kml>\n")
        return sb.toString()
    }

    /** GeoJSON FeatureCollection (RFC 7946): LineString trace + Point devices. */
    fun geoJson(trip: TripEntity, points: List<TripPointEntity>, devices: List<TripDeviceEntity>, onlyFlagged: Boolean,
                pings: List<TripPingEntity> = emptyList()): String {
        val features = JsonArray()
        if (points.isNotEmpty()) {
            features.add(JsonObject().apply {
                addProperty("type", "Feature")
                add("geometry", JsonObject().apply {
                    addProperty("type", "LineString")
                    add("coordinates", JsonArray().apply {
                        points.forEach { p -> add(JsonArray().apply { add(p.lon); add(p.lat) }) }
                    })
                })
                add("properties", JsonObject().apply {
                    addProperty("kind", "trace"); addProperty("name", trip.name)
                    addProperty("start", iso(trip.startTime)); trip.endTime?.let { addProperty("end", iso(it)) }
                    addProperty("distanceM", Math.round(trip.distanceM))
                    add("times", JsonArray().apply { points.forEach { add(iso(it.time)) } })
                })
            })
        }
        devices.filter { it.lat != null && (!onlyFlagged || it.flagged) }.forEach { d ->
            features.add(JsonObject().apply {
                addProperty("type", "Feature")
                add("geometry", JsonObject().apply {
                    addProperty("type", "Point")
                    add("coordinates", JsonArray().apply { add(d.lon); add(d.lat) })
                })
                add("properties", JsonObject().apply {
                    addProperty("kind", "device"); addProperty("mac", d.mac); addProperty("label", DeviceIntel.savedLabel(d.label, d.deviceType, d.vendor, d.mac))
                    addProperty("name", d.name); addProperty("vendor", d.vendor); addProperty("deviceType", DeviceIntel.savedType(d.deviceType, d.vendor, d.mac))
                    addProperty("source", d.source); addProperty("category", d.category); addProperty("confidence", d.confidence)
                    addProperty("evidence", d.evidence); addProperty("bestRssi", d.bestRssi)
                    add("requestedNetworks", JsonArray().apply { d.probedList.forEach { add(it) } })
                    addProperty("firstSeen", iso(d.firstSeen)); addProperty("lastSeen", iso(d.lastSeen))
                })
            })
        }
        sightings(pings, devices, onlyFlagged).forEach { (p, label) ->
            features.add(JsonObject().apply {
                addProperty("type", "Feature")
                add("geometry", JsonObject().apply {
                    addProperty("type", "Point")
                    add("coordinates", JsonArray().apply { add(p.lon); add(p.lat) })
                })
                add("properties", JsonObject().apply {
                    addProperty("kind", "sighting"); addProperty("mac", p.mac); addProperty("label", label)
                    addProperty("rssi", p.rssi); addProperty("time", iso(p.time))
                })
            })
        }
        val root = JsonObject().apply {
            addProperty("type", "FeatureCollection")
            add("features", features)
        }
        return GsonBuilder().setPrettyPrinting().serializeNulls().create().toJson(root)
    }

    /** Spreadsheet of every logged sighting: when, which device, how strong, and where you were. */
    fun sightingsCsv(pings: List<TripPingEntity>, devices: List<TripDeviceEntity>): String {
        val sb = StringBuilder("time,mac,label,rssi,latitude,longitude\n")
        sightings(pings, devices, onlyFlagged = false).forEach { (p, label) ->
            sb.append(local(p.time)).append(',').append(p.mac).append(',').append(q(label)).append(',').append(p.rssi).append(',')
                .append(String.format(Locale.US, "%.7f,%.7f", p.lat, p.lon)).append('\n')
        }
        return sb.toString()
    }

    /**
     * WiGLE's upload format (WigleWifi-1.6): WiFi access points and Bluetooth LE devices, one row per sighting when the trace
     * logged every sighting, else one per device where it was strongest. [pre] is the first line (app and phone). Rows
     * with no position are left out; times are UTC.
     */
    fun wigleCsv(pre: String, devices: List<TripDeviceEntity>, pings: List<TripPingEntity>): String {
        val sb = StringBuilder(pre).append('\n')
            .append("MAC,SSID,AuthMode,FirstSeen,Channel,Frequency,RSSI,CurrentLatitude,CurrentLongitude,AltitudeMeters,AccuracyMeters,RCOIs,MfgrId,Type\n")
        val utc = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
        val byMac = devices.associateBy { it.mac }
        fun row(d: TripDeviceEntity, time: Long, rssi: Int, lat: Double, lon: Double) {
            val wifi = d.wifi?.split('|', limit = 2)
            val freq = wifi?.getOrNull(0)?.toIntOrNull()
            val (auth, channel, type) = when {
                freq != null -> Triple(wifi.getOrNull(1).orEmpty(), wifiChannel(freq), "WIFI")
                d.source == "BLE" -> Triple("Misc [LE]", 0, "BLE")
                else -> return // a WiFi client (probe requests): not something WiGLE maps
            }
            sb.append(d.mac.uppercase()).append(',').append(wq(d.name.orEmpty())).append(',').append(wq(auth)).append(',')
                .append(utc.format(java.util.Date(time))).append(',').append(channel).append(',').append(freq ?: 0).append(',')
                .append(rssi).append(',').append(String.format(Locale.US, "%.7f,%.7f", lat, lon)).append(",0,0,,,").append(type).append('\n')
        }
        if (pings.isNotEmpty()) pings.forEach { p -> byMac[p.mac]?.let { row(it, p.time, p.rssi, p.lat, p.lon) } }
        else devices.forEach { d -> if (d.lat != null && d.lon != null) row(d, d.firstSeen, d.bestRssi, d.lat, d.lon) }
        return sb.toString()
    }

    /** Plain CSV quoting, only when needed: WiGLE reads SSIDs as they are (no spreadsheet formula guard). */
    private fun wq(s: String) = if (s.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + s.replace("\"", "\"\"") + "\"" else s

    /** The WiFi channel number of [mhz] (2.4, 5 and 6 GHz), 0 when unknown. */
    internal fun wifiChannel(mhz: Int): Int = when (mhz) {
        2484 -> 14
        in 2412..2472 -> (mhz - 2407) / 5
        in 5160..5885 -> (mhz - 5000) / 5
        in 5955..7115 -> (mhz - 5950) / 5
        else -> 0
    }

    /** Spreadsheet of every device heard on the trip. */
    fun devicesCsv(devices: List<TripDeviceEntity>): String {
        val sb = StringBuilder("mac,label,name,vendor,device_type,source,flagged,category,confidence,evidence,first_seen,last_seen,best_rssi,latitude,longitude,requested_networks\n")
        devices.forEach { d ->
            sb.append(d.mac).append(',').append(q(DeviceIntel.savedLabel(d.label, d.deviceType, d.vendor, d.mac))).append(',').append(q(d.name)).append(',')
                .append(q(d.vendor)).append(',').append(q(DeviceIntel.savedType(d.deviceType, d.vendor, d.mac))).append(',').append(d.source).append(',')
                .append(d.flagged).append(',').append(d.category ?: "").append(',').append(d.confidence).append(',')
                .append(q(d.evidence)).append(',').append(local(d.firstSeen)).append(',').append(local(d.lastSeen)).append(',')
                .append(d.bestRssi).append(',').append(d.lat ?: "").append(',').append(d.lon ?: "").append(',')
                .append(q(d.probedList.joinToString("; ").ifEmpty { null })).append('\n')
        }
        return sb.toString()
    }
}
