package com.rfsentinel.app.esp

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.detect.Hit
import com.rfsentinel.app.detect.RemoteId
import java.util.UUID

/**
 * colonelpanichacks' "OUI SPY for the app" firmware (made for the OUI SPY Recon app). It has no GATT service of its
 * own: its console runs over the Nordic UART service, one text line per message, and its output goes to the link
 * that last wrote to it. RF Sentinel only reads: it sends `mode` (which also claims the console), never a command
 * that changes the board. Formats read from the firmware's own strings (build of Dec 2026):
 * - `DET {"mac":..,"rssi":..,"type":..,"match":..,"desc":..,"node":..,"dom":..[,"lat","lon"][,"age"]}`: a catch
 * - `RID {"mac":..,"rssi":..,"id":..,"lat":..,"lon":..,"alt":..,"plat":..,"plon":..}`: a drone's Remote ID
 * - `WD {"t":"ble"|"wifi","mac":..,"name"|"ssid":..,"rssi":..,"ch":..,"sec":..}`: its wardriver (when on)
 */
object OuiSpyRecon {
    val NUS_RX: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
    val NUS_TX: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")

    const val SOURCE = "OUI-SPY board (Recon app firmware)"
    /** Read-only, and makes the board send its console output to this link. */
    const val HELLO = "mode\n"
    /** Longest line kept: anything longer is a broken stream, dropped. */
    private const val MAX_LINE = 4096
    /** Catches older than this (replayed after a dropped link) are old news, with no position of ours. */
    private const val MAX_AGE_S = 60

    private val MAC = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")

    /** Joins notifications into lines (a line spans several when longer than the link's MTU). */
    class Lines {
        private val buf = StringBuilder()
        fun feed(bytes: ByteArray): List<String> {
            buf.append(String(bytes, Charsets.UTF_8))
            val out = ArrayList<String>()
            while (true) {
                val nl = buf.indexOf("\n")
                if (nl < 0) break
                out += buf.substring(0, nl).trimEnd('\r')
                buf.delete(0, nl + 1)
            }
            if (buf.length > MAX_LINE) buf.setLength(0)
            return out
        }
    }

    /** What one console line means to RF Sentinel. */
    sealed class Line {
        class Sighting(val s: EspSighting) : Line()
        class Mode(val running: String?) : Line()
        /** A known line RF Sentinel has no use for (status, mesh, wardrive replays...). */
        object Other : Line()
    }

    fun parse(raw: String): Line {
        val line = raw.trim()
        val sp = line.indexOf(' ')
        val tag = if (sp > 0) line.substring(0, sp) else line
        val body = if (sp > 0) line.substring(sp + 1).trim() else ""
        when {
            line.startsWith("[OUI-SPY] no mode running") -> return Line.Mode(null)
            line.startsWith("OK mode ") -> return Line.Mode(line.removePrefix("OK mode ").substringBefore(' ').ifBlank { null })
            line.startsWith("[OUI-SPY] starting mode '") -> return Line.Mode(line.substringAfter('\'').substringBefore('\''))
        }
        if (!body.startsWith("{")) return Line.Other
        val o = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return Line.Other
        val s = when (tag) {
            "DET" -> catch(o)
            "RID" -> drone(o)
            "WD" -> wardrive(o)
            else -> null
        }
        return s?.let { Line.Sighting(it) } ?: Line.Other
    }

    private fun JsonObject.text(k: String): String? =
        get(k)?.takeIf { !it.isJsonNull }?.let { runCatching { it.asString }.getOrNull() }?.takeIf { it.isNotBlank() }

    private fun JsonObject.int(k: String): Int? =
        get(k)?.takeIf { !it.isJsonNull }?.let { runCatching { it.asInt }.getOrNull() }

    private fun JsonObject.coord(k: String, limit: Double): Double? =
        get(k)?.takeIf { !it.isJsonNull }?.let { runCatching { it.asDouble }.getOrNull() }
            ?.takeIf { it != 0.0 && it in -limit..limit }

    private fun JsonObject.mac(): String? = text("mac")?.uppercase()?.takeIf { MAC.matches(it) }

    private fun JsonObject.rssi(): Int = (int("rssi") ?: -90).coerceIn(-127, 20)

    private fun catch(o: JsonObject): EspSighting? {
        val mac = o.mac() ?: return null
        if ((o.int("age") ?: 0) > MAX_AGE_S) return null
        val type = o.text("type").orEmpty()
        val match = o.text("match").orEmpty()
        val desc = o.text("desc")?.take(80)
        val ble = !type.contains("wifi", ignoreCase = true)
        val category = categoryOf("$desc $type $match ${o.text("dom").orEmpty()}")
        val label = desc ?: "OUI-SPY catch ($type $match)".trim()
        return EspSighting(
            mac = mac, rssi = o.rssi(), ble = ble,
            companyId = if (type.equals("BLE_CID", true)) match.toIntOrNull(16) else null,
            serviceUuid16 = if (type.equals("BLE_SVC", true)) match.toIntOrNull(16) else null,
            // Trackers are left to RF Sentinel's own follow-me check: one nearby is no alert by itself.
            hits = if (category == null) emptyList() else listOf(Hit(category, label,
                // The company ID alone is also on cheap watches that borrow it.
                if (category == Category.BODY_CAM && type.equals("BLE_CID", true)) 60 else 70, "Reported by the OUI-SPY board ($type $match)", SOURCE))
        )
    }

    /** The board's catch named by what it is ("Axon body cam (WiFi probe)", "Meta glasses"...), sorted like RF Sentinel's own. */
    internal fun categoryOf(text: String): Category? {
        val t = text.lowercase()
        // Whole words: "ring" must not match "during", nor "tile" "mobile".
        fun any(vararg w: String) = w.any { Regex("\\b" + Regex.escape(it) + "\\b").containsMatchIn(t) }
        return when {
            any("airtag", "find my", "tile", "smarttag", "chipolo", "pebblebee", "tracker") -> null
            any("drone", "remote id", "dji", "parrot", "skydio", "autel") -> Category.DRONE
            any("raven", "shotspotter", "gunshot") -> Category.AUDIO_SENSOR
            any("flock", "plate", "alpr", "lpr") -> Category.ALPR
            any("glasses", "ray-ban", "rayban", "vuzix", "even realities") -> Category.GLASSES
            any("axon", "taser", "body cam", "bodycam", "watchguard", "digital ally") -> Category.BODY_CAM
            any("motorola", "hytera", "harris", "kenwood", "radio") -> Category.PUBLIC_SAFETY
            any("avigilon", "axis", "hanwha", "verkada", "ring", "camera") -> Category.NETWORK_CAMERA
            else -> Category.CUSTOM
        }
    }

    private fun drone(o: JsonObject): EspSighting? {
        val mac = o.mac() ?: return null
        val info = RemoteId.Info(
            uasId = o.text("id")?.take(40),
            latitude = o.coord("lat", 90.0), longitude = o.coord("lon", 180.0),
            altitudeGeoM = o.int("alt")?.toDouble(), heightM = o.int("hagl")?.toDouble(),
            operatorLatitude = o.coord("plat", 90.0), operatorLongitude = o.coord("plon", 180.0),
            selfIdDescription = o.text("desc")?.take(80), operatorId = o.text("op")?.take(40)
        )
        return EspSighting(
            mac = mac, rssi = o.rssi(), ble = o.text("src")?.contains("wifi", true) != true, remoteId = info,
            hits = listOf(Hit(Category.DRONE, "Drone broadcasting Remote ID", 95,
                "Reported by the OUI-SPY board" + (info.uasId?.let { " (ID $it)" } ?: ""), SOURCE))
        )
    }

    private fun wardrive(o: JsonObject): EspSighting? {
        val mac = o.mac() ?: return null
        return when (o.text("t")) {
            "ble" -> EspSighting(mac = mac, rssi = o.rssi(), ble = true, name = o.text("name")?.take(64), companyId = o.int("mfr"))
            "wifi" -> {
                val ch = o.int("ch") ?: 0
                val sec = o.text("sec").orEmpty()
                EspSighting(
                    mac = mac, rssi = o.rssi(), ble = false, name = o.text("ssid")?.take(64),
                    frequencyMhz = when (ch) { in 1..13 -> 2407 + 5 * ch; 14 -> 2484; in 32..177 -> 5000 + 5 * ch; else -> 0 },
                    capabilities = if (sec.isBlank() || sec.equals("open", true)) "" else "[$sec]"
                )
            }
            else -> null
        }
    }
}
