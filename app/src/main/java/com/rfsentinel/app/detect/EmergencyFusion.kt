package com.rfsentinel.app.detect

import kotlin.math.roundToInt

/**
 * Signs of a police or emergency vehicle from different radios heard within [WINDOW_MS] of each other: a V2X message,
 * a P25 / DMR radio close by, body-camera gear, police vehicle gear, an e-ticket printer. One family alone is what it
 * is; two or more families at once is far less likely to be chance, so they become one row that says so and alerts
 * even when each sign alone stayed below the alert threshold. At least one must be a sign of its own ([specific]): a
 * shop's router, its printer and a guard's radio are three families too. Pure: the service feeds it every logged hit.
 */
class EmergencyFusion {
    private class Sign(val at: Long, val family: String, val hit: Hit, val lat: Double?, val lon: Double?)

    /** One sign per device, the last it gave; a hit without an address is its family's. */
    private val signs = HashMap<String, Sign>()
    private var reportedAt: Long? = null

    /**
     * The fused hit when this one makes two or more families, at most once per [REPEAT_MS]; null otherwise.
     * One device ([mac]) is one sign: police gear that turns out to be a body camera isn't two radios.
     * [lat], [lon]: where it was heard; signs from different places along your way aren't one vehicle.
     */
    fun add(hit: Hit, now: Long, mac: String? = null, lat: Double? = null, lon: Double? = null): Hit? {
        val family = family(hit) ?: return null
        signs.values.removeAll { now - it.at > WINDOW_MS }
        val sign = Sign(now, family, hit, lat, lon)
        signs[mac ?: family] = sign
        if (reportedAt?.let { now - it < REPEAT_MS } == true) return null
        // The strongest of each family, out of those heard around here.
        val list = signs.values.filter { near(it, sign) }.groupBy { it.family }.values
            .map { f -> f.maxBy { it.hit.confidence } }.sortedByDescending { it.hit.confidence }
        val lead = list.firstOrNull { specific(it.hit) }
        if (list.size < 2 || lead == null) return null
        reportedAt = now
        val evidence = "Signs from ${list.size} different radios within ${WINDOW_MS / 60_000} minutes: " +
            list.joinToString("; ") { "${it.family} - ${it.hit.label} (${(now - it.at) / 1000} s ago)" } +
            ". Each alone can be something else; together they point to a police or emergency vehicle near you."
        // As sure as the signs themselves: all of them would have to be something else.
        val confidence = ((1 - list.fold(1.0) { miss, s -> miss * (1 - s.hit.confidence / 100.0) }) * 100).roundToInt()
        // The kind of the sign that counts on its own: a printer's alerts are off at first, which would silence this one too.
        return Hit(lead.hit.category, "Emergency vehicle nearby - ${list.size} signs",
            confidence.coerceIn(list.first().hit.confidence, maxOf(CONFIDENCE, list.first().hit.confidence)), evidence, "Several radios together")
    }

    /** Heard from about the same spot, or so close in time that you hadn't moved on. */
    private fun near(a: Sign, b: Sign): Boolean = b.at - a.at <= SAME_MOMENT_MS ||
        a.lat == null || a.lon == null || b.lat == null || b.lon == null || GnssAnalyzer.distanceM(a.lat, a.lon, b.lat, b.lon) <= NEAR_M

    companion object {
        const val WINDOW_MS = 2 * 60_000L
        const val REPEAT_MS = 5 * 60_000L
        /** The most it claims. */
        const val CONFIDENCE = 95
        const val NEAR_M = 1_000.0
        const val SAME_MOMENT_MS = 30_000L
        /** The list row's name (and the key its alert is muted by). */
        const val NAME = "Emergency vehicle nearby"
        /** Bus priority, tow trucks and the like sit below this and aren't signs of a police or emergency vehicle. */
        private const val MIN_CONFIDENCE = 40

        /** Matches worked out from the other radios around a device: counting them would count the same radio twice. */
        fun derived(h: Hit) = h.source == PatrolCluster.SOURCE ||
            h.source == com.rfsentinel.app.sdr.P25Link.SOURCE || h.source == com.rfsentinel.app.sdr.P25Link.SENSOR_SOURCE

        /** A sign that means police or emergency services by itself. Guards carry DMR radios, buses ask lights for green, shops have routers and printers. */
        private fun specific(h: Hit) = when (h.category) {
            Category.V2X -> h.confidence >= 80
            Category.RADIO -> h.label.startsWith("P25 radio")
            Category.BODY_CAM, Category.PUBLIC_SAFETY -> h.confidence >= 50
            else -> false
        }

        /** Which kind of radio a hit is a sign from; null when it isn't one (a site-wide talkgroup, a bus, the fused row). */
        internal fun family(h: Hit): String? {
            if (h.confidence < MIN_CONFIDENCE || h.label.startsWith(NAME) || derived(h)) return null
            return when (h.category) {
                Category.V2X -> "V2X"
                Category.RADIO -> if (h.label.startsWith("P25 radio") || h.label.startsWith("DMR radio")) "two-way radio" else null
                Category.BODY_CAM -> "body camera"
                Category.PUBLIC_SAFETY -> "police gear"
                Category.MOBILE_PRINTER -> "e-ticket printer"
                else -> null
            }
        }
    }
}
