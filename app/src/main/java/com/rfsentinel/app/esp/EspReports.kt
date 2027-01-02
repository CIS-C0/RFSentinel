package com.rfsentinel.app.esp

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.detect.Hit
import com.rfsentinel.app.detect.RemoteId

/**
 * One device an ESP32 board reported. RF Sentinel turns it into a normal
 * observation, so all its own detection rules apply on top of [hits].
 */
data class EspSighting(
    val mac: String,
    val rssi: Int,
    val ble: Boolean,
    /** Wi-Fi network name (access points) or Bluetooth device name. */
    val name: String? = null,
    val frequencyMhz: Int = 0,
    /** Wi-Fi security in Android's ScanResult style ("[WPA2-PSK]"), when known. */
    val capabilities: String = "",
    val companyId: Int? = null,
    val serviceUuid16: Int? = null,
    /** Drone position (OUI-Spy Sky Spy mode). */
    val remoteId: RemoteId.Info? = null,
    /** Matches the board itself reported. */
    val hits: List<Hit> = emptyList(),
    /** A Wi-Fi client device (heard sending probe requests), not an access point. */
    val client: Boolean = false,
    /** Network names a client asked for by name (probe requests). */
    val probedSsids: List<String> = emptyList(),
    /** Where the device says it is (a V2X vehicle's own GPS), as latitude to longitude. */
    val position: Pair<Double, Double>? = null
)

/**
 * Lines printed by OUI-Spy (colonelpanichacks/oui-spy-unified-blue) in its
 * streaming modes: Flock-You and Detector (`{"event":"detection",...}`),
 * Sky Spy (`{"mac":..,"drone_lat":..}`) and AXEOFF (`{"mac":..,"type":"BLE_SVC","match":"FE6B"}  note`).
 * Its newer console firmware (OUI SPY for the app) is read by [OuiSpyRecon].
 */
object OuiSpyReports {

    const val SOURCE = "OUI-Spy board over USB"

    fun recognises(text: String): Boolean =
        "\"event\":\"detection\"" in text || "\"drone_lat\"" in text || "\"status\":\"scanning\"" in text ||
            "OUI-SPY" in text || "[flockyou]" in text || "[SELECTOR]" in text || "[axeoff]" in text || "AXEOFF" in text ||
            "DET {" in text || "RID {" in text || "WD {" in text || "OK mode " in text

    /** OUI-Spy modes, as far as RF Sentinel is concerned. */
    enum class Mode(val label: String, val usable: Boolean) {
        FLOCK_YOU("Flock-You", true), DETECTOR("Detector", true), SKY_SPY("Sky Spy", true), AXEOFF("AXEOFF", true),
        SELECTOR("mode selector", false), OTHER("PCAP / BLE sniff / fox hunter", false)
    }

    /** Which mode [text] (banners, command replies or detection lines) shows, if any. */
    fun modeOf(text: String): Mode? = when {
        "\"drone_lat\"" in text || "\"status\":\"scanning\"" in text || "SKY SPY" in text -> Mode.SKY_SPY
        "\"detection_tier\"" in text || "[flockyou]" in text || "FLOCK-YOU" in text -> Mode.FLOCK_YOU
        "\"match_method\"" in text || "BLE DETECTOR" in text || "STARTING DETECTOR" in text ||
            "\"mode\":\"ble_detector\"" in text -> Mode.DETECTOR
        "AXEOFF" in text || "[axeoff]" in text -> Mode.AXEOFF
        "[SELECTOR]" in text || "Firmware Selector" in text || "STARTING SELECTOR" in text -> Mode.SELECTOR
        "PCAP" in text || "BLE SNIFF" in text || "FOXHUNT" in text || "blesniff" in text -> Mode.OTHER
        else -> null
    }

    fun parse(line: String): EspSighting? {
        // AXEOFF prints a note after its JSON: `{...}  Axon signature (...)`.
        val t = line.trim().let { it.substring(0, it.lastIndexOf('}') + 1) }
        if (!t.startsWith("{")) return null
        val o = runCatching { JsonParser.parseString(t).asJsonObject }.getOrNull() ?: return null
        // Detections from a previous session (replayed from the board's flash) are old news.
        if (o.text("replay_source") == "flash") return null
        return when {
            o.has("drone_lat") -> drone(o)
            o.text("event") == "detection" -> detection(o)
            o.has("match") && o.has("type") -> axeoff(o)
            else -> null
        }
    }

    private fun JsonObject.text(k: String): String? =
        get(k)?.takeIf { !it.isJsonNull }?.let { runCatching { it.asString }.getOrNull() }?.takeIf { it.isNotBlank() }

    private fun JsonObject.number(k: String): Int? =
        get(k)?.takeIf { !it.isJsonNull }?.let { runCatching { it.asInt }.getOrNull() }

    private fun JsonObject.coord(k: String): Double? =
        get(k)?.takeIf { !it.isJsonNull }?.let { runCatching { it.asDouble }.getOrNull() }?.takeIf { it != 0.0 }

    private fun detection(o: JsonObject): EspSighting? {
        val mac = o.text("mac_address")?.uppercase() ?: return null
        val method = o.text("detection_method").orEmpty()
        val ble = o.text("protocol") == "ble" || method.startsWith("ble_")
        val tier = o.number("detection_tier")
        val signature = o.text("matched_signature")
        val hit = when {
            "wildcard_probe" in method -> Hit(Category.ALPR, "Possible Flock camera (wildcard probe)", 60,
                "Reported by OUI-Spy: a Flock-style network probe ($method)", SOURCE)
            method == "wifi_ssid" -> Hit(Category.ALPR, "Flock camera (Wi-Fi name)", 80,
                "Reported by OUI-Spy: Flock network name \"${o.text("ssid") ?: "?"}\"", SOURCE)
            tier != null -> Hit(Category.ALPR, "Possible Flock equipment", when (tier) { 3 -> 70; 2 -> 55; else -> 35 },
                "Reported by OUI-Spy Flock-You ($method, tier $tier)", SOURCE)
            signature != null -> Hit(Category.CUSTOM, "OUI-Spy target: $signature", 70,
                "Matched the watchlist set up on the OUI-Spy board", SOURCE)
            else -> null
        }
        return EspSighting(
            mac = mac, rssi = o.number("rssi") ?: -90, ble = ble,
            name = if (ble) o.text("local_name") ?: o.text("device_name") else o.text("ssid"),
            frequencyMhz = if (ble) 0 else o.number("frequency") ?: 0,
            companyId = o.number("company_id"), serviceUuid16 = o.number("service_uuid"),
            hits = listOfNotNull(hit)
        )
    }

    /** AXEOFF: every line is an Axon signature (TASER company ID, Axon service UUID, 00:25:DF address or Wi-Fi frame). */
    private fun axeoff(o: JsonObject): EspSighting? {
        val mac = o.text("mac")?.uppercase() ?: return null
        val type = o.text("type").orEmpty()
        val match = o.text("match").orEmpty()
        val ble = type.startsWith("BLE")
        return EspSighting(
            mac = mac, rssi = o.number("rssi") ?: -90, ble = ble,
            companyId = if (type == "BLE_CID") match.toIntOrNull(16) else null,
            serviceUuid16 = if (type == "BLE_SVC") match.toIntOrNull(16) else null,
            // The company ID alone is also on cheap watches that borrow it.
            hits = listOf(Hit(Category.BODY_CAM, "Axon equipment", if (type == "BLE_CID") 60 else 75, "Reported by OUI-Spy AXEOFF ($type $match)", SOURCE))
        )
    }

    private fun drone(o: JsonObject): EspSighting? {
        val mac = o.text("mac")?.uppercase() ?: return null
        val info = RemoteId.Info(
            uasId = o.text("basic_id"),
            latitude = o.coord("drone_lat"), longitude = o.coord("drone_long"),
            altitudeGeoM = o.number("drone_altitude")?.toDouble(),
            operatorLatitude = o.coord("pilot_lat"), operatorLongitude = o.coord("pilot_long")
        )
        return EspSighting(
            mac = mac, rssi = o.number("rssi") ?: -90, ble = true, remoteId = info,
            hits = listOf(Hit(Category.DRONE, "Drone broadcasting Remote ID", 95,
                "Reported by OUI-Spy Sky Spy" + (info.uasId?.let { " (ID $it)" } ?: ""), SOURCE))
        )
    }
}

/**
 * GhostESP's `list -a` network list. Older firmware puts a network on one line,
 * `[0] SSID: Name, BSSID: AA:BB:..., RSSI: -55, Company: X`; 2.x spreads it over several
 * (`[0] SSID: Name,` then `BSSID:`, `RSSI:`, `Channel:`, `Band:`... each on its own line).
 */
object GhostEspReports {

    private val ANSI = Regex("""\u001B\[[0-9;]*m""")
    private val ROW = Regex("""\[\d+]\s*SSID:\s*(.*?),\s*BSSID:\s*([0-9A-Fa-f:]{17})""")
    private val RSSI = Regex("""RSSI:\s*(-?\d+)""")
    private val CHANNEL = Regex("""Channel:\s*(\d+)""")

    fun recognises(text: String): Boolean = "ghost esp" in text.lowercase() || "ghostesp" in text.lowercase()

    fun parseList(text: String): List<EspSighting> {
        val clean = ANSI.replace(text, "")
        val rows = ROW.findAll(clean).toList()
        return rows.mapIndexed { i, m ->
            // A network's fields run until the next network.
            val rest = clean.substring(m.range.last + 1, rows.getOrNull(i + 1)?.range?.first ?: clean.length)
            val ssid = m.groupValues[1].trim().takeUnless { it.isEmpty() || it.equals("(Hidden)", true) }
            val ch = CHANNEL.find(rest)?.groupValues?.get(1)?.toIntOrNull()
            EspSighting(
                mac = m.groupValues[2].uppercase(),
                rssi = RSSI.find(rest)?.groupValues?.get(1)?.toIntOrNull() ?: -90,
                ble = false, name = ssid,
                frequencyMhz = when {
                    ch == null -> 0
                    ch == 14 -> 2484
                    ch in 1..13 -> 2407 + ch * 5
                    else -> 5000 + ch * 5
                }
            )
        }
    }
}

/**
 * ESP32 Marauder (justcallmekoko/ESP32Marauder) serial output, from its passive sniffers.
 * `sniffbeacon`: `-55 Ch: 36 aa:bb:cc:dd:ee:ff ESSID: Name`;
 * `sniffprobe`: `-60 Ch: 6 Client: aa:bb:cc:dd:ee:ff Requesting: Name`.
 * Dual-band boards (ESP32-C5: Marauder v8, BFFB v2, T-Dongle C5, C5 DevKit) report 5 GHz channels too.
 */
object MarauderReports {

    private val ANSI = Regex("""\u001B\[[0-9;]*m""")
    private val BEACON = Regex("""^\s*(-?\d+)\s+Ch:\s*(\d+)\s+([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})\s+ESSID:\s?(.*)$""")
    private val PROBE = Regex("""^\s*(-?\d+)\s+Ch:\s*(\d+)\s+Client:\s*([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})\s+Requesting:\s?(.*)$""")

    /** Marauder's `help` header, or its name in a boot banner. */
    fun recognises(text: String): Boolean =
        "============ Commands ============" in text || "sniffbeacon" in text || "Marauder" in text

    /** The Flipper Zero's own command line (not in USB-UART bridge mode). */
    fun isFlipperCli(text: String): Boolean =
        "Flipper Zero Command Line" in text || "\n>: " in text || text.startsWith(">: ")

    fun frequencyOf(ch: Int): Int = when {
        ch == 14 -> 2484
        ch in 1..13 -> 2407 + ch * 5
        ch in 32..177 -> 5000 + ch * 5
        else -> 0
    }

    fun parse(line: String): EspSighting? {
        val t = ANSI.replace(line, "").trimEnd('\r', ' ')
        BEACON.find(t)?.let { m ->
            val ch = m.groupValues[2].toIntOrNull() ?: return null
            return EspSighting(
                mac = m.groupValues[3].uppercase(), rssi = m.groupValues[1].toIntOrNull() ?: return null, ble = false,
                name = m.groupValues[4].trim().takeIf { it.isNotEmpty() && it.any { c -> c.code >= 0x20 } },
                frequencyMhz = frequencyOf(ch)
            )
        }
        PROBE.find(t)?.let { m ->
            return EspSighting(
                mac = m.groupValues[3].uppercase(), rssi = m.groupValues[1].toIntOrNull() ?: return null, ble = false,
                frequencyMhz = frequencyOf(m.groupValues[2].toIntOrNull() ?: return null), client = true,
                probedSsids = listOfNotNull(m.groupValues[4].trim().takeIf { com.rfsentinel.app.usb.MonitorFrames.validSsid(it) })
            )
        }
        return null
    }
}

/**
 * FREE-WiLi 2 console: its WiFi menu's access-point scan prints one `*wifiscan` line per
 * network; the tokens after it are read as Wardrive Go does (RocketGod, GPL-3.0): BSSID
 * 3rd, RSSI 4th, channel 5th, and the network name from the 8th to the one before last.
 */
object FreeWiliReports {

    private val ANSI = Regex("""\u001B\[[0-9;]*m""")
    private val MAC = Regex("""^[0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5}$""")
    private val SPACES = Regex("""\s+""")

    fun isWifiMenu(text: String): Boolean = ANSI.replace(text, "").let {
        it.contains("Wifi Functions", ignoreCase = true) || it.contains("Scan for Access Points", ignoreCase = true)
    }

    fun parseLine(raw: String): EspSighting? {
        val line = ANSI.replace(raw, "").trim()
        val i = line.indexOf("*wifiscan")
        if (i < 0) return null
        val body = line.substring(i + "*wifiscan".length).trim().trimEnd(']', ')').trim()
        val t = body.split(SPACES).filter { it.isNotEmpty() }
        if (t.size < 8 || !MAC.matches(t[2])) return null
        val rssi = t[3].toIntOrNull() ?: return null
        val ch = t[4].toIntOrNull()
        val ssid = if (t.size >= 9) t.subList(7, t.size - 1).joinToString(" ").trim() else ""
        return EspSighting(
            mac = t[2].uppercase(), rssi = rssi, ble = false,
            name = ssid.takeIf { com.rfsentinel.app.usb.MonitorFrames.validSsid(it) },
            frequencyMhz = ch?.let { MarauderReports.frequencyOf(it) } ?: 0
        )
    }

    /** Every network in one scan's output (the last line wins for a repeated BSSID). */
    fun parseScan(text: String): List<EspSighting> =
        text.lines().mapNotNull { parseLine(it) }.associateBy { it.mac }.values.toList()
}
