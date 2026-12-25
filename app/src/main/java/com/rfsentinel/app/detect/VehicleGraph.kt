package com.rfsentinel.app.detect

/**
 * One vehicle from everything it carries. Tire sensors, the driver's phone and watch, a dashcam's WiFi, a fleet
 * router: each alone may change its address or look ordinary, but things in one vehicle turn up *together* at
 * the places along your way. Two or more of them heard together with you at [minPlaces] places is one vehicle
 * travelling with you, even when none of them is flagged and phones rotate their addresses.
 *
 * Yours aren't followers: what was already with you before you set off (heard where you stood still for
 * [STILL_MS], or in the first [START_MS] of listening) is your company for the trip and never joins a vehicle. More than [MAX_MEMBERS] devices travelling
 * together is a bus or a train, not one car.
 *
 * Memory only, forgotten after [WINDOW_MS]. Pure Kotlin: the service feeds it, it returns vehicles.
 */
class VehicleGraph {
    class Vehicle(val members: List<String>, val places: Int, val spanMs: Long, val spreadM: Double)

    private class Visit(val at: Long, val lat: Double, val lon: Double)
    private class Track(val visits: ArrayDeque<Visit> = ArrayDeque(), var company: Boolean = false)

    private val tracks = HashMap<String, Track>()
    /** Where you stood still since [stillSince], and the keys heard there (your company once you leave). */
    private var stillLat = Double.NaN
    private var stillLon = Double.NaN
    private var stillSince = 0L
    private val heardStill = HashSet<String>()
    /** When listening started: what's heard in its first [START_MS] was with you already (started while driving). */
    private var startedAt = 0L

    val size get() = tracks.size

    /** Your position now: a move after standing still [STILL_MS] starts a trip, with what was heard there as company. */
    fun moved(now: Long, lat: Double, lon: Double) {
        if (startedAt == 0L) startedAt = now
        if (stillLat.isNaN() || metres(stillLat, stillLon, lat, lon) > PLACE_RADIUS_M) {
            if (stillSince != 0L && now - stillSince >= STILL_MS) {
                for (t in tracks.values) t.company = false
                for (k in heardStill) tracks[k]?.company = true
            }
            stillLat = lat; stillLon = lon; stillSince = now
            heardStill.clear()
        }
    }

    /** [key] heard with you at [lat], [lon]; [previous] is its address before a rotation. */
    fun heard(key: String, previous: String?, now: Long, lat: Double, lon: Double) {
        if (previous != null && previous != key) tracks.remove(previous)?.let { old ->
            tracks[key]?.let { old.visits.addAll(it.visits); old.company = old.company || it.company }
            tracks[key] = old
            if (heardStill.remove(previous)) heardStill += key
        }
        if (heardStill.size < MAX_TRACKS) heardStill += key
        val t = tracks.getOrPut(key) { Track(company = startedAt == 0L || now - startedAt < START_MS) }
        val last = t.visits.lastOrNull()
        // One visit a minute at most; standing still, one every few minutes is enough.
        if (last != null && (now - last.at < SAMPLE_MS ||
                (now - last.at < STILL_SAMPLE_MS && metres(last.lat, last.lon, lat, lon) < MOVE_M))) return
        t.visits.addLast(Visit(now, lat, lon))
        while (t.visits.isNotEmpty() && now - t.visits.first().at > WINDOW_MS) t.visits.removeFirst()
        if (tracks.size > MAX_TRACKS + PRUNE_SLACK) prune(now)
    }

    private fun prune(now: Long) {
        tracks.values.removeAll { (it.visits.lastOrNull()?.at ?: 0L) < now - WINDOW_MS }
        if (tracks.size > MAX_TRACKS) tracks.entries.sortedWith(compareBy({ it.value.visits.size }, { it.value.visits.lastOrNull()?.at ?: 0L }))
            .take(tracks.size - MAX_TRACKS).forEach { tracks.remove(it.key) }
    }

    /**
     * The vehicles travelling with you now: [minPlaces] or more places together, spread over [minMs] and [minM]
     * (the follow settings). [yours]: keys never to count (whitelist, your car's tire sensors).
     */
    fun vehicles(now: Long, minPlaces: Int, minMs: Long, minM: Double, yours: (String) -> Boolean = { false }): List<Vehicle> {
        // Only what was heard at enough separate places can travel with you.
        val cands = tracks.entries.filter { (k, t) ->
            !t.company && t.visits.size >= minPlaces && now - t.visits.last().at <= WINDOW_MS && !yours(k) && places(t.visits, minPlaces).size >= minPlaces
        }.map { it.key to it.value.visits.toList() }
        if (cands.size < 2) return emptyList()
        val parent = IntArray(cands.size) { it }
        fun root(i: Int): Int { var r = i; while (parent[r] != r) r = parent[r]; parent[i] = r; return r }
        val size = IntArray(cands.size) { 1 }
        /** For each: the longest stretch with another, and its number of places. */
        val best = HashMap<Int, Pair<Int, List<Visit>>>()
        for (i in cands.indices) for (j in i + 1 until cands.size) {
            // Both on the same bus already: no vehicle comes of it. Without this a full train took seconds, and alerts waited.
            val same = root(i) == root(j)
            if (same && size[root(i)] > MAX_MEMBERS) continue
            val together = together(cands[i].second, cands[j].second)
            val spots = places(together)
            if (spots.size < minPlaces) continue
            val span = together.last().at - together.first().at
            if (span < minMs || !spreadOver(spots, minM)) continue
            if (!same) { size[root(i)] += size[root(j)]; parent[root(j)] = root(i) }
            for (k in intArrayOf(i, j)) if (spots.size > (best[k]?.first ?: 0)) best[k] = spots.size to together
        }
        return cands.indices.groupBy(::root).values.filter { it.size in 2..MAX_MEMBERS }.map { group ->
            val seen = group.mapNotNull { best[it] }.maxByOrNull { it.first }?.second ?: emptyList()
            val spots = places(seen)
            Vehicle(group.map { cands[it].first }.sorted(), spots.size,
                if (seen.isEmpty()) 0L else seen.last().at - seen.first().at, spread(spots))
        }
    }

    /** [a]'s visits when [b] was heard within [TOGETHER_MS] and [PLACE_RADIUS_M] (both lists in time order). */
    private fun together(a: List<Visit>, b: List<Visit>): List<Visit> {
        val out = ArrayList<Visit>()
        var j = 0
        for (v in a) {
            while (j < b.size && b[j].at < v.at - TOGETHER_MS) j++
            var k = j
            while (k < b.size && b[k].at <= v.at + TOGETHER_MS) {
                if (metres(v.lat, v.lon, b[k].lat, b[k].lon) <= PLACE_RADIUS_M) { out += v; break }
                k++
            }
        }
        return out
    }

    /** Separate places among [visits]: none within [PLACE_RADIUS_M] of another; the first [max]. */
    private fun places(visits: List<Visit>, max: Int = Int.MAX_VALUE): List<Visit> {
        val out = ArrayList<Visit>()
        for (v in visits) if (out.size >= max) break else if (out.none { metres(it.lat, it.lon, v.lat, v.lon) < PLACE_RADIUS_M }) out += v
        return out
    }

    /** Whether [spread] is [min] or more, without measuring every pair. */
    private fun spreadOver(p: List<Visit>, min: Double) = min <= 0 || p.any { a -> p.any { b -> metres(a.lat, a.lon, b.lat, b.lon) >= min } }

    private fun spread(p: List<Visit>) = p.maxOfOrNull { a -> p.maxOf { b -> metres(a.lat, a.lon, b.lat, b.lon) } } ?: 0.0

    private fun metres(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double {
        val dLat = Math.toRadians(bLat - aLat)
        val dLon = Math.toRadians(bLon - aLon) * Math.cos(Math.toRadians((aLat + bLat) / 2))
        return 6_371_000.0 * Math.sqrt(dLat * dLat + dLon * dLon)
    }

    companion object {
        const val PLACE_RADIUS_M = 300.0
        const val WINDOW_MS = 2 * 60 * 60_000L
        /** Heard this close in time at one place: together (tire sensors send about once a minute). */
        const val TOGETHER_MS = 2 * 60_000L
        /** Standing this long somewhere makes what you heard there your company when you leave. */
        const val STILL_MS = 5 * 60_000L
        const val MAX_MEMBERS = 8
        const val START_MS = 3 * 60_000L
        private const val SAMPLE_MS = 60_000L
        private const val STILL_SAMPLE_MS = 5 * 60_000L
        private const val MOVE_M = 150.0
        private const val MAX_TRACKS = 3_000
        /** This many over before the least useful go: sorting them all for every new device cost more than the rest of the scan. */
        private const val PRUNE_SLACK = 300
    }
}
