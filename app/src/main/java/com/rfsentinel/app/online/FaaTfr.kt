package com.rfsentinel.app.online

import com.google.gson.JsonParser
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * US temporary flight restrictions (FAA): VIP visits, security areas, big events, launches. Where one is
 * active there's usually a heavy police presence on the ground too. The FAA's public list gives the ids;
 * each one's AIXM detail gives its shape (polygons, circles, arcs). Only the ids are sent, never a position.
 */
object FaaTfr {

    class Tfr(val id: String, val type: String, val name: String, val from: String?, val until: String?,
              val upper: String?, val areas: List<List<Pair<Double, Double>>>) {
        /** VIP and security restrictions: the ones that come with police on the ground. */
        val security get() = type == "VIP" || type == "SECURITY"
    }

    private const val LIST_URL = "https://tfr.faa.gov/tfrapi/exportTfrList"
    private fun detailUrl(id: String) = "https://tfr.faa.gov/download/detail_${id.replace('/', '_')}.xml"
    private const val REFRESH_MS = 30 * 60_000L
    private const val NM = 1852.0

    @Volatile var shown: List<Tfr> = emptyList()
        private set
    private val details = HashMap<String, Tfr>()
    @Volatile private var fetchedAt = 0L
    private val busy = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The FAA only covers the US and its territories: no download anywhere else. */
    fun covers(south: Double, west: Double, north: Double, east: Double) =
        north > 13.0 && south < 72.0 && west < -64.0 && east > -180.0

    /** Fetches the list (every 30 min at most) and the shape of each new one; true when [shown] changed. */
    fun refresh(): Boolean {
        if (!com.rfsentinel.app.util.Online.allowed(com.rfsentinel.app.util.Online.Service.TFR)) return false
        val now = System.currentTimeMillis()
        if (now - fetchedAt < REFRESH_MS || !busy.compareAndSet(false, true)) return false
        try {
            val list = parseList(OnlineWatch.httpGet(LIST_URL, emptyMap()))
            fetchedAt = now
            val got = list.mapNotNull { (id, type) ->
                details[id] ?: runCatching { parseDetail(id, type, OnlineWatch.httpGet(detailUrl(id), mapOf("Accept" to "application/xml"))) }
                    .onFailure { android.util.Log.w("FaaTfr", "detail $id: ${it.message}") }
                    .getOrNull()?.also { details[id] = it }
            }
            details.keys.retainAll(list.map { it.first }.toSet())
            shown = got.filter { it.areas.isNotEmpty() }
            android.util.Log.i("FaaTfr", "${list.size} listed, ${shown.size} drawn")
            return true
        } catch (e: Exception) {
            fetchedAt = now - REFRESH_MS + 5 * 60_000L // try again in 5 min
            android.util.Log.w("FaaTfr", "list: ${e.message}")
            return false
        } finally {
            busy.set(false)
        }
    }

    /** (notam id, type) of every listed restriction. */
    fun parseList(json: String): List<Pair<String, String>> =
        JsonParser.parseString(json).asJsonArray.mapNotNull { e ->
            val o = e.asJsonObject
            val id = o.get("notam_id")?.asString ?: return@mapNotNull null
            id to (o.get("type")?.asString ?: "")
        }

    private fun tag(s: String, name: String) = Regex("<$name>([^<]*)</$name>").find(s)?.groupValues?.get(1)?.trim()

    /** "25.93333333N" / "097.2W" -> signed degrees. */
    internal fun coord(v: String?): Double? {
        v ?: return null
        val n = v.dropLast(1).toDoubleOrNull() ?: return null
        return if (v.last() == 'S' || v.last() == 'W') -n else n
    }

    fun parseDetail(id: String, type: String, xml: String): Tfr {
        val areas = xml.split("<Abd>").drop(1).mapNotNull { abd -> ring(abd.substringBefore("</Abd>")) }
        val upper = tag(xml, "valDistVerUpper")?.let { v -> "$v ${tag(xml, "uomDistVerUpper") ?: ""}".trim() }
        return Tfr(id, type, tag(xml, "txtLocalName") ?: type, tag(xml, "dateEffective"), tag(xml, "dateExpire"), upper, areas)
    }

    /** One area's outline: straight edges (GRC), a whole circle (CIR), or arcs (CWA clockwise / CCA). */
    private fun ring(abd: String): List<Pair<Double, Double>>? {
        val out = ArrayList<Pair<Double, Double>>()
        var arc: Triple<Double, Double, Double>? = null // centre lat, lon, radius m
        var clockwise = true
        for (avx in abd.split("<Avx>").drop(1).map { it.substringBefore("</Avx>") }) {
            val kind = tag(avx, "codeType")
            val lat = coord(tag(avx, "geoLat")); val lon = coord(tag(avx, "geoLong"))
            val r = tag(avx, "valRadiusArc")?.toDoubleOrNull()?.let { it * radiusUnit(tag(avx, "uomRadiusArc")) }
            when (kind) {
                "CIR" -> if (lat != null && lon != null && r != null) return com.rfsentinel.app.ui.MapGeo.circle(lat, lon, r, 64)
                "CWA", "CCA" -> {
                    // The arc starts at this vertex and runs to the next one, around the given centre.
                    if (lat != null && lon != null) out += lat to lon
                    val cLat = coord(tag(avx, "geoLatArc")); val cLon = coord(tag(avx, "geoLongArc"))
                    if (cLat != null && cLon != null && r != null) { arc = Triple(cLat, cLon, r); clockwise = kind == "CWA" }
                }
                else -> if (lat != null && lon != null) {
                    arc?.let { (cLat, cLon, rad) -> out.lastOrNull()?.let { from -> out += arcPoints(cLat, cLon, rad, from, lat to lon, clockwise) } }
                    arc = null
                    out += lat to lon
                }
            }
        }
        // An arc on the last vertex closes back to the first.
        arc?.let { (cLat, cLon, rad) -> if (out.size > 0) out += arcPoints(cLat, cLon, rad, out.last(), out.first(), clockwise) }
        return out.takeIf { it.size >= 3 }
    }

    private fun radiusUnit(uom: String?) = when (uom?.uppercase()) { "KM" -> 1000.0; "M" -> 1.0; "FT" -> 0.3048; "MI" -> 1609.344; else -> NM }

    private fun bearing(cLat: Double, cLon: Double, p: Pair<Double, Double>): Double {
        val dy = p.first - cLat
        val dx = (p.second - cLon) * cos(Math.toRadians(cLat))
        return (Math.toDegrees(atan2(dx, dy)) + 360) % 360
    }

    /** Points between [from] and [to] along the circle (excluding both ends), every ~5°. */
    private fun arcPoints(cLat: Double, cLon: Double, r: Double, from: Pair<Double, Double>, to: Pair<Double, Double>,
                          clockwise: Boolean): List<Pair<Double, Double>> {
        val a = bearing(cLat, cLon, from); val b = bearing(cLat, cLon, to)
        val sweep = if (clockwise) (b - a + 360) % 360 else -((a - b + 360) % 360)
        val steps = (kotlin.math.abs(sweep) / 5).toInt()
        return (1 until steps).map { i ->
            val deg = Math.toRadians(a + sweep * i / steps)
            val dLat = r * cos(deg) / 111_320.0
            val dLon = r * sin(deg) / (111_320.0 * cos(Math.toRadians(cLat)))
            (cLat + dLat) to (cLon + dLon)
        }
    }
}
