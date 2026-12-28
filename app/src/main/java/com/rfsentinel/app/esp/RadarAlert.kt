package com.rfsentinel.app.esp

/**
 * One signal a radar detector reports, whatever its brand. [band]: "Ka", "K", "X", "Ku", "Laser", "MRCD"... [strength]: 0 to 8.
 * [arrows]: empty when it doesn't tell the side. [quiet]: the detector itself keeps it silent as a known false alarm (a lockout).
 */
data class RadarAlert(val band: String, val ghz: Double?, val arrows: Set<V1Protocol.Arrow>, val strength: Int,
                      val muted: Boolean = false, val quiet: Boolean = false) {
    val laser get() = band == "Laser"
    val title get() = band + (ghz?.takeIf { !laser }?.let { String.format(java.util.Locale.US, " %.3f GHz", it) } ?: "")
    val where get() = V1Protocol.Arrow.entries.filter { it in arrows }.joinToString(" and ") { it.words }.ifEmpty { null }
    /** Null: the detector didn't say. */
    val level get() = when { strength >= 6 -> "strong"; strength >= 3 -> "medium"; strength > 0 -> "weak"; else -> null }

    /** A band doors and other cars' sensors set off all day. */
    val common get() = band == "K" || band == "X"

    /** What usually sends on this band. */
    val about get() = when (band) {
        "Laser" -> "Police laser guns measure one car at a time, so you may be the target. Some cars' cruise control lasers set it off too."
        "Ka" -> "Mostly used by police radar."
        "K" -> "Used by some police radar, but also by automatic doors and the blind spot sensors of cars."
        "X" -> "Rarely used by police now. Often an automatic door."
        "Ku" -> "Used by police radar in parts of Europe."
        "POP" -> "A very short burst of police radar."
        "MRCD", "MRCT", "GT3", "GT4" -> "A photo radar, often a fixed or trailer speed camera."
        else -> "Your detector's manual says what this alert means."
    }

    companion object {
        const val HEADLINE = "Radar detector: "

        /** The strongest of [alerts] for the banner and the car screens, with a 40-95 score; laser first, then the first of equals. */
        fun headline(alerts: List<RadarAlert>): Pair<Int, String>? {
            val a = alerts.filter { !it.quiet }.maxWithOrNull(compareBy({ it.laser }, { !it.muted }, { it.strength })) ?: return null
            val score = (if (a.laser) 95 else 55 + a.strength.coerceIn(0, 8) * 5).coerceAtMost(95) - if (a.muted) 15 else 0
            return score to listOfNotNull(HEADLINE + a.title, a.where, "muted".takeIf { a.muted }).joinToString(", ")
        }
    }
}

/** The signals a detector reported lately, one entry per source, for the list. Thread-safe. */
class RadarSignals {
    /** [key] stays the same while the signal drifts or its frequency becomes known. */
    data class Signal(val key: String, val alert: RadarAlert, val since: Long, val lastAt: Long) {
        fun live(now: Long) = now - lastAt <= LIVE_MS
    }

    private val list = ArrayList<Signal>()

    /** [alerts]: all it hears at [now]. What the detector itself keeps quiet stays out. Returns the new ones. */
    @Synchronized fun feed(alerts: List<RadarAlert>, now: Long): List<RadarAlert> {
        val new = ArrayList<RadarAlert>()
        list.removeAll { now - it.lastAt > KEEP_MS }
        for (a in alerts) {
            if (a.quiet) continue
            val i = list.indices.filter { same(list[it], a, now) }.minByOrNull { kotlin.math.abs((list[it].alert.ghz ?: 0.0) - (a.ghz ?: 0.0)) }
            if (i == null) list += Signal(KEY + a.band + ":" + (a.ghz?.let { Math.round(it * 1000) } ?: "") + ":" + now, a, now, now).also { new += a }
            else list[i] = list[i].copy(alert = if (a.ghz == null) a.copy(ghz = list[i].alert.ghz) else a, lastAt = now)
        }
        return new
    }

    /** Within 10 MHz, or one whose frequency isn't known (yet) just before or after. */
    private fun same(s: Signal, a: RadarAlert, now: Long): Boolean {
        val f = s.alert.ghz; val g = a.ghz
        return s.alert.band == a.band && if (f != null && g != null) kotlin.math.abs(f - g) <= 0.010 else a.laser || s.live(now)
    }

    @Synchronized fun recent(now: Long): List<Signal> = list.filter { now - it.lastAt <= KEEP_MS }.sortedWith(
        compareByDescending<Signal> { it.live(now) }.thenByDescending { it.live(now) && it.alert.laser }
            .thenByDescending { if (it.live(now)) it.alert.strength / 3 else 0 } // weak, medium, strong: rows don't swap at every bar
            .thenByDescending { if (it.live(now)) 0L else it.lastAt }.thenBy { it.since })
    @Synchronized fun clear() = list.clear()

    companion object {
        const val KEY = "radar:"
        const val KEEP_MS = 2 * 60_000L
        private const val LIVE_MS = 5_000L
    }
}
