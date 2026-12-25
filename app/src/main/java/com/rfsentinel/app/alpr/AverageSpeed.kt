package com.rfsentinel.app.alpr

import com.rfsentinel.app.service.DeviceRegistry

/**
 * Average-speed (section control) tracking. Between the camera where a section starts and the one where it
 * ends, your average speed is what's checked, so a warning at each camera isn't enough. Fed with every GPS
 * fix and the section cameras nearby, it measures the distance you drove since the start and says when your
 * average goes over the limit, and what it was at the end. Pure Kotlin, unit-tested.
 */
class AverageSpeed {
    sealed class Event {
        data class Started(val limit: Int?) : Event()
        data class Over(val averageKmh: Int, val limit: Int) : Event()
        data class Ended(val averageKmh: Int, val limit: Int?) : Event()
        /** No end camera came (you left the road, or GPS was lost too long): nothing to report. */
        object Lost : Event()
    }

    private class Zone(val camId: String, val limit: Int?, val startedAt: Long, var anchorLat: Double, var anchorLon: Double) {
        var meters = 0.0
        var lastFixAt = startedAt
        var warnedAt: Long? = null
    }

    private var zone: Zone? = null
    private var lastEnd: Triple<Double, Double, Long>? = null

    val active: Boolean get() = zone != null

    /** Average so far, km/h; null outside a section or right after its start. */
    fun averageKmh(now: Long): Int? {
        val z = zone ?: return null
        val s = (now - z.startedAt) / 1000.0
        return if (s < MIN_S || z.meters < MIN_M) null else Math.round(z.meters / s * 3.6).toInt()
    }

    /**
     * One GPS fix. [nearby]: section cameras around you with their distance (metres), already
     * filtered to the ones watching your way. Returns what happened, usually nothing.
     */
    fun update(lat: Double, lon: Double, now: Long, nearby: List<Pair<KnownCamera, Double>>): List<Event> {
        val out = ArrayList<Event>(2)
        zone?.let { z ->
            if (now - z.lastFixAt > GAP_MS || now - z.startedAt > MAX_MS || z.meters > MAX_M) {
                zone = null
                out += Event.Lost
            } else {
                z.lastFixAt = now
                // Distance counted from an anchor moved only every 10 m, so GPS jitter while stopped adds nothing.
                val d = DeviceRegistry.metersBetween(z.anchorLat, z.anchorLon, lat, lon)
                if (d >= ANCHOR_M) { z.meters += d; z.anchorLat = lat; z.anchorLon = lon }
            }
        }
        val passed = nearby.firstOrNull { (c, d) -> c.section != null && d <= PASS_M }?.first
        val z = zone
        if (z != null) {
            // An end right after the start is the other carriageway's, not this section's.
            if (passed != null && passed.osmId != z.camId && passed.section != KnownCamera.Section.START && z.meters >= MIN_SECTION_M) {
                val s = (now - z.startedAt) / 1000.0
                out += Event.Ended(Math.round(z.meters / s.coerceAtLeast(1.0) * 3.6).toInt(), z.limit ?: passed.maxspeed)
                zone = null
                lastEnd = Triple(passed.lat, passed.lon, now)
                if (passed.section == KnownCamera.Section.MIDDLE) start(passed, lat, lon, now, out)
                return out
            }
            val avg = averageKmh(now)
            if (avg != null && z.limit != null && avg > z.limit && now - (z.warnedAt ?: Long.MIN_VALUE / 2) >= REPEAT_MS) {
                z.warnedAt = now
                out += Event.Over(avg, z.limit)
            }
            return out
        }
        if (passed != null && passed.section != KnownCamera.Section.END) {
            // The other carriageway's start often stands next to the end you just passed.
            val e = lastEnd
            val nextToLastEnd = e != null && now - e.third < 60_000 &&
                DeviceRegistry.metersBetween(e.first, e.second, passed.lat, passed.lon) < 150
            if (!nextToLastEnd) start(passed, lat, lon, now, out)
        }
        return out
    }

    private fun start(cam: KnownCamera, lat: Double, lon: Double, now: Long, out: MutableList<Event>) {
        zone = Zone(cam.osmId, cam.maxspeed, now, lat, lon)
        out += Event.Started(cam.maxspeed)
    }

    fun reset() { zone = null; lastEnd = null }

    companion object {
        /** Passing a section camera: within this many metres (3+ fixes at 130 km/h). */
        const val PASS_M = 60.0
        private const val ANCHOR_M = 10.0
        private const val MIN_S = 20.0
        private const val MIN_M = 300.0
        private const val MIN_SECTION_M = 300.0
        private const val REPEAT_MS = 60_000L
        private const val GAP_MS = 120_000L
        private const val MAX_MS = 60 * 60_000L
        private const val MAX_M = 80_000.0
    }
}
