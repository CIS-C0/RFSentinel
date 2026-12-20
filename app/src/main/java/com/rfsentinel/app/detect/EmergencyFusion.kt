package com.rfsentinel.app.detect

/**
 * Signs of a police or emergency vehicle from different radios heard within [WINDOW_MS] of each other: a V2X message,
 * a P25 / DMR radio close by, body-camera gear, police vehicle gear, an e-ticket printer. One family alone is what it
 * is; two or more families at once is far less likely to be chance, so they become one row that says so and alerts
 * even when each sign alone stayed below the alert threshold. Pure: the service feeds it every logged hit.
 */
class EmergencyFusion {
    private class Sign(val at: Long, val label: String, val confidence: Int, val category: Category)

    private val signs = HashMap<String, Sign>()
    private var reportedAt: Long? = null

    /** The fused hit when this one makes two or more families, at most once per [REPEAT_MS]; null otherwise. */
    fun add(hit: Hit, now: Long): Hit? {
        val family = family(hit) ?: return null
        signs[family] = Sign(now, hit.label, hit.confidence, hit.category)
        signs.values.removeAll { now - it.at > WINDOW_MS }
        if (signs.size < 2 || reportedAt?.let { now - it < REPEAT_MS } == true) return null
        reportedAt = now
        val list = signs.entries.sortedByDescending { it.value.confidence }
        val evidence = "Signs from ${list.size} different radios within ${WINDOW_MS / 60_000} minutes: " +
            list.joinToString("; ") { (f, s) -> "$f - ${s.label} (${(now - s.at) / 1000} s ago)" } +
            ". Each alone can be something else; together they point to a police or emergency vehicle near you."
        return Hit(list.first().value.category, "Emergency vehicle nearby - ${list.size} signs", CONFIDENCE, evidence, "Several radios together")
    }

    companion object {
        const val WINDOW_MS = 2 * 60_000L
        const val REPEAT_MS = 5 * 60_000L
        const val CONFIDENCE = 95
        /** The list row's name (and the key its alert is muted by). */
        const val NAME = "Emergency vehicle nearby"
        /** Bus priority, tow trucks and the like sit below this and aren't signs of a police or emergency vehicle. */
        private const val MIN_CONFIDENCE = 40

        /** Which kind of radio a hit is a sign from; null when it isn't one (a site-wide talkgroup, a bus, the fused row). */
        internal fun family(h: Hit): String? {
            if (h.confidence < MIN_CONFIDENCE || h.label.startsWith(NAME)) return null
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
