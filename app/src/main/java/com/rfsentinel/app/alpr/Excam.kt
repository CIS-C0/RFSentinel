package com.rfsentinel.app.alpr

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.InputStream

/**
 * ExCam (Extensible Cameras Format, highwayradar.com/excam): a camera database as XZ-packed UTF-8
 * JSON lines. Line 1 is `{"_meta":{"name":..,"date":"YYYY-MM-DD","revision":n}}`, then one camera per
 * line: `{"lat":..,"lon":..,"flg":bits,"dir":[deg..],"spd":kmh,"str":".."}`. A link page is one
 * `{"_link":{"dataUrl":..,"date":..,"revision":n}}` object pointing at the newest file.
 * Unknown fields are ignored, as the format asks. Pure Kotlin, unit-tested on the JVM.
 */
object Excam {
    /** Camera ids: the position, so a camera keeps its id (and its "Ignore alerts") across file revisions. */
    const val ID_PREFIX = "excam/"
    /** A database bigger than this is cut there: it would not fit in memory on small phones. */
    const val MAX_CAMERAS = 300_000

    private const val SPEED = 1 shl 0
    private const val RED_LIGHT = 1 shl 1
    private const val SECTION_START = 1 shl 2
    private const val SECTION_END = 1 shl 3
    private const val DUMMY = 1 shl 6
    private const val PLATES = 1 shl 13

    data class Db(val name: String, val date: String, val revision: Int, val cameras: List<KnownCamera>,
                  /** Lines that were no camera RF Sentinel warns about (bus lane, weight, dummy...) or broken. */
                  val skipped: Int)

    data class Link(val dataUrl: String, val date: String, val revision: Int)

    private val XZ_MAGIC = byteArrayOf(0xFD.toByte(), '7'.code.toByte(), 'z'.code.toByte(), 'X'.code.toByte(), 'Z'.code.toByte(), 0)

    /** The file's text: XZ-unpacked when it starts with XZ's magic bytes, as it is otherwise. */
    fun reader(input: InputStream): BufferedReader {
        val b = BufferedInputStream(input, 64 * 1024)
        b.mark(XZ_MAGIC.size)
        val head = ByteArray(XZ_MAGIC.size)
        val n = b.read(head)
        b.reset()
        val xz = n == XZ_MAGIC.size && head.contentEquals(XZ_MAGIC)
        val stream: InputStream = if (xz) org.tukaani.xz.XZInputStream(b) else b
        return stream.bufferedReader(Charsets.UTF_8)
    }

    /** Reads a whole database; throws [IllegalArgumentException] when it isn't one. */
    fun read(reader: BufferedReader): Db {
        val first = reader.readLine()?.trim()?.removePrefix("\uFEFF") ?: throw IllegalArgumentException("The file is empty")
        val meta = obj(first)?.getAsJsonObject("_meta")
            ?: throw IllegalArgumentException(if (obj(first)?.has("_link") == true) "This is an ExCam link, not the database: import it as a link"
                else "Not an ExCam camera file (no _meta line)")
        val cameras = ArrayList<KnownCamera>()
        var skipped = 0
        val seen = HashSet<String>()
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isBlank()) continue
            if (cameras.size >= MAX_CAMERAS) { skipped++; continue }
            val c = camera(line)
            if (c == null || !seen.add(c.osmId)) skipped++ else cameras += c
        }
        return Db(meta.text("name") ?: "ExCam cameras", meta.text("date") ?: "", meta.int("revision") ?: 0, cameras, skipped)
    }

    /** One camera line, or null when it's broken or no camera RF Sentinel warns about. */
    fun camera(line: String): KnownCamera? {
        val o = obj(line) ?: return null
        val lat = o.num("lat") ?: return null
        val lon = o.num("lon") ?: return null
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0 || (lat == 0.0 && lon == 0.0)) return null
        val flg = o.int("flg") ?: return null
        if (flg and DUMMY != 0) return null // a dummy box enforces nothing
        val start = flg and SECTION_START != 0
        val end = flg and SECTION_END != 0
        val kind = when {
            flg and PLATES != 0 -> KnownCamera.Kind.ALPR
            flg and SPEED != 0 || start || end -> KnownCamera.Kind.SPEED
            flg and RED_LIGHT != 0 -> KnownCamera.Kind.RED_LIGHT
            else -> return null // lane, bus lane, distance, weight... cameras: no warning for those
        }
        val section = when {
            start && end -> KnownCamera.Section.MIDDLE
            start -> KnownCamera.Section.START
            end -> KnownCamera.Section.END
            else -> null
        }
        return KnownCamera(
            osmId = ID_PREFIX + "%.5f,%.5f".format(java.util.Locale.ROOT, lat, lon), lat = lat, lon = lon,
            brand = null, operator = o.text("str")?.take(80),
            direction = direction(o), kind = kind,
            maxspeed = o.int("spd")?.takeIf { it in 5..200 && kind == KnownCamera.Kind.SPEED },
            section = section.takeIf { kind == KnownCamera.Kind.SPEED }
        )
    }

    /**
     * The direction watched. KnownCamera holds one axis (it warns both ways along it), so a list along one
     * road ([90] or [90, 270]) keeps its first value; one across several roads ([179, 90]) is unknown: always warn.
     */
    private fun direction(o: JsonObject): Int? {
        val arr = o.get("dir")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        val dirs = arr.mapNotNull { runCatching { ((it.asDouble % 360 + 360) % 360).toInt() }.getOrNull() }
        if (dirs.isEmpty()) return null
        val axis = dirs.first() % 180
        return dirs.first().takeIf { dirs.all { d -> kotlin.math.abs(((d % 180) - axis + 270) % 180 - 90) < 20 } }
    }

    /** An ExCam link page, or null when [text] isn't one. */
    fun link(text: String): Link? {
        val l = obj(text.trim().removePrefix("\uFEFF"))?.getAsJsonObject("_link") ?: return null
        val url = l.text("dataUrl")?.takeIf { it.startsWith("https://") || it.startsWith("http://") } ?: return null
        return Link(url, l.text("date") ?: "", l.int("revision") ?: 0)
    }

    /** True when (date, revision) is newer than what was imported. Dates are YYYY-MM-DD, so they compare as text. */
    fun newer(date: String, revision: Int, haveDate: String, haveRevision: Int): Boolean =
        date > haveDate || (date == haveDate && revision > haveRevision)

    private fun obj(line: String): JsonObject? =
        runCatching { JsonParser.parseString(line).takeIf { it.isJsonObject }?.asJsonObject }.getOrNull()

    private fun JsonObject.num(k: String): Double? =
        get(k)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asDouble }.getOrNull() }?.takeIf { it.isFinite() }

    private fun JsonObject.int(k: String): Int? =
        get(k)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asDouble.toInt() }.getOrNull() }

    private fun JsonObject.text(k: String): String? =
        get(k)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asString }.getOrNull() }?.trim()?.takeIf { it.isNotEmpty() }
}
