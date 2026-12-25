package com.rfsentinel.app.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleGraphTest {
    private val min = 60_000L
    /** ~1 km further east each step (at 45° N). */
    private fun lon(step: Int) = -73.0 + step * 0.0127

    /** Parked 10 min with your own watch, then a drive where two devices of one car join you after 5 km. */
    private fun drive(g: VehicleGraph, followers: List<String>, steps: Int = 30) {
        var t = 0L
        repeat(10) { g.moved(t, 45.0, lon(0)); g.heard("watch", null, t, 45.0, lon(0)); t += min }
        for (s in 1..steps) {
            g.moved(t, 45.0, lon(s))
            g.heard("watch", null, t, 45.0, lon(s))
            g.heard("passer$s", null, t, 45.0, lon(s)) // heard once, at one place
            if (s >= 5) followers.forEach { g.heard(it, null, t, 45.0, lon(s)) }
            t += 2 * min
        }
    }

    @Test fun twoDevicesTravellingTogetherAreOneVehicle() {
        val g = VehicleGraph()
        drive(g, listOf("phone", "tpms:abc"))
        val v = g.vehicles(70 * min, 3, 10 * min, 1_000.0)
        assertEquals(1, v.size)
        assertEquals(listOf("phone", "tpms:abc"), v[0].members)
        assertTrue(v[0].places >= 3)
    }

    @Test fun whatWasWithYouBeforeLeavingIsYours() {
        val g = VehicleGraph()
        drive(g, listOf("phone"))
        // "watch" travels the whole way with "phone", but was with you while parked: no vehicle.
        assertEquals(0, g.vehicles(70 * min, 3, 10 * min, 1_000.0).size)
    }

    @Test fun aBusIsNotACar() {
        val g = VehicleGraph()
        drive(g, (1..12).map { "rider$it" })
        assertEquals(0, g.vehicles(70 * min, 3, 10 * min, 1_000.0).size)
    }

    @Test fun yoursAreLeftOut() {
        val g = VehicleGraph()
        drive(g, listOf("phone", "tpms:mine"))
        assertEquals(0, g.vehicles(70 * min, 3, 10 * min, 1_000.0) { it == "tpms:mine" }.size)
    }

    @Test fun rotatedAddressKeepsItsPlaces() {
        val g = VehicleGraph()
        var t = 0L
        repeat(10) { g.moved(t, 45.0, lon(0)); t += min }
        for (s in 1..10) {
            g.moved(t, 45.0, lon(s))
            g.heard("tpms:x", null, t, 45.0, lon(s))
            // The phone rotates its address halfway.
            if (s <= 5) g.heard("old", null, t, 45.0, lon(s)) else g.heard("new", if (s == 6) "old" else null, t, 45.0, lon(s))
            t += 2 * min
        }
        val v = g.vehicles(t, 3, 10 * min, 1_000.0)
        assertEquals(listOf("new", "tpms:x"), v.single().members)
    }

    /** A long drive through a city: thousands of passers-by are forgotten in batches, the two in one car never. */
    @Test fun aCrowdDoesNotPushTheFollowersOut() {
        val g = VehicleGraph()
        var t = 0L
        repeat(10) { g.moved(t, 45.0, lon(0)); t += min }
        for (s in 1..30) {
            g.moved(t, 45.0, lon(s))
            for (p in 0 until 400) g.heard("passer$s-$p", null, t, 45.0, lon(s))
            if (s >= 5) listOf("phone", "tpms:abc").forEach { g.heard(it, null, t, 45.0, lon(s)) }
            t += 2 * min
            assertTrue("${g.size}", g.size <= 3_300)
        }
        assertEquals(listOf("phone", "tpms:abc"), g.vehicles(t, 3, 10 * min, 1_000.0).single().members)
    }

    /** Random streets, jams and trains: the quick way finds exactly the vehicles the plain way did. */
    @Test fun quickAndPlainFindTheSameVehicles() {
        val r = java.util.Random(11)
        var found = 0
        repeat(400) { round ->
            val g = VehicleGraph(); val plain = PlainVehicles()
            // Groups that ride along for a stretch: single devices, cars, buses.
            class Ride(val keys: List<String>, val from: Int, val to: Int, val off: Double, val hear: Double)
            var id = 0
            val steps = 15 + r.nextInt(60)
            val rides = List(2 + r.nextInt(12)) {
                val n = if (r.nextInt(6) == 0) 7 + r.nextInt(8) else 1 + r.nextInt(3)
                val a = r.nextInt(steps); Ride(List(n) { "d${id++}" }, a, a + 3 + r.nextInt(steps), r.nextDouble() * 0.004, 0.3 + r.nextDouble() * 0.7)
            }
            var t = 10 * min; var pos = 0.0
            g.moved(t, 45.0, -73.0); t += VehicleGraph.START_MS
            for (s in 0 until steps) {
                if (r.nextInt(4) > 0) pos += r.nextDouble() * 0.01
                g.moved(t, 45.0, -73.0 + pos)
                for (d in rides) if (s in d.from..d.to) for (k in d.keys) if (r.nextDouble() < d.hear) {
                    g.heard(k, null, t, 45.0 + d.off, -73.0 + pos)
                }
                t += 30_000L + r.nextInt(90_000)
            }
            plain.copy(g)
            val minMs = r.nextInt(15) * min; val minM = r.nextInt(4) * 700.0
            fun show(l: List<VehicleGraph.Vehicle>) = l.map { "${it.members} ${it.places} ${it.spanMs} ${it.spreadM}" }
            val want = show(plain.vehicles(t, 3, minMs, minM) { it == "d1" })
            assertEquals("round $round", want, show(g.vehicles(t, 3, minMs, minM) { it == "d1" }))
            found += want.size
        }
        assertTrue("$found", found > 100)
    }

    /** A full train must not hold up the scan: this runs on the thread that raises the alerts. */
    @Test fun aFullTrainIsQuick() {
        val g = VehicleGraph()
        var t = 10 * min
        g.moved(t, 45.0, lon(0)); t += 4 * min
        for (s in 1..60) { g.moved(t, 45.0, lon(s)); repeat(300) { g.heard("rider$it", null, t, 45.0, lon(s)) }; t += min }
        val at = System.nanoTime()
        assertEquals(0, g.vehicles(t, 3, 10 * min, 1_000.0).size)
        val ms = (System.nanoTime() - at) / 1_000_000
        assertTrue("$ms ms", ms < 1_500) // was over 5 s on a PC
    }

    /** The plain search as first written: every pair measured in full. */
    private class PlainVehicles {
        class Visit(val at: Long, val lat: Double, val lon: Double)
        class Track(val visits: ArrayDeque<Visit>, val company: Boolean)
        val tracks = HashMap<String, Track>()

        /** What [g] holds now. */
        fun copy(g: VehicleGraph) {
            fun f(o: Any, n: String) = o.javaClass.getDeclaredField(n).apply { isAccessible = true }.get(o)
            for ((k, t) in f(g, "tracks") as Map<*, *>) tracks[k as String] = Track(ArrayDeque((f(t!!, "visits") as Collection<*>).map {
                Visit(f(it!!, "at") as Long, f(it, "lat") as Double, f(it, "lon") as Double) }), f(t, "company") as Boolean)
        }

        fun vehicles(now: Long, minPlaces: Int, minMs: Long, minM: Double, yours: (String) -> Boolean = { false }): List<VehicleGraph.Vehicle> {
            // Only what was heard at enough separate places can travel with you.
            val cands = tracks.entries.filter { (k, t) ->
                !t.company && t.visits.size >= minPlaces && now - t.visits.last().at <= VehicleGraph.WINDOW_MS && !yours(k) && places(t.visits).size >= minPlaces
            }.map { it.key to it.value.visits.toList() }
            if (cands.size < 2) return emptyList()
            val parent = IntArray(cands.size) { it }
            fun root(i: Int): Int { var r = i; while (parent[r] != r) r = parent[r]; parent[i] = r; return r }
            val best = HashMap<Int, List<Visit>>()
            for (i in cands.indices) for (j in i + 1 until cands.size) {
                val together = together(cands[i].second, cands[j].second)
                val spots = places(together)
                if (spots.size < minPlaces) continue
                val span = together.last().at - together.first().at
                if (span < minMs || spread(spots) < minM) continue
                parent[root(j)] = root(i)
                for (k in intArrayOf(i, j)) if (spots.size > places(best[k] ?: emptyList()).size) best[k] = together
            }
            return cands.indices.groupBy(::root).values.filter { it.size in 2..VehicleGraph.MAX_MEMBERS }.map { group ->
                val seen = group.mapNotNull { best[it] }.maxByOrNull { places(it).size } ?: emptyList()
                val spots = places(seen)
                VehicleGraph.Vehicle(group.map { cands[it].first }.sorted(), spots.size,
                    if (seen.isEmpty()) 0L else seen.last().at - seen.first().at, spread(spots))
            }
        }

        private fun together(a: List<Visit>, b: List<Visit>): List<Visit> {
            val out = ArrayList<Visit>()
            var j = 0
            for (v in a) {
                while (j < b.size && b[j].at < v.at - VehicleGraph.TOGETHER_MS) j++
                var k = j
                while (k < b.size && b[k].at <= v.at + VehicleGraph.TOGETHER_MS) {
                    if (metres(v.lat, v.lon, b[k].lat, b[k].lon) <= VehicleGraph.PLACE_RADIUS_M) { out += v; break }
                    k++
                }
            }
            return out
        }

        private fun places(visits: List<Visit>): List<Visit> {
            val out = ArrayList<Visit>()
            for (v in visits) if (out.none { metres(it.lat, it.lon, v.lat, v.lon) < VehicleGraph.PLACE_RADIUS_M }) out += v
            return out
        }

        private fun spread(p: List<Visit>) = p.maxOfOrNull { a -> p.maxOf { b -> metres(a.lat, a.lon, b.lat, b.lon) } } ?: 0.0

        private fun metres(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double {
            val dLat = Math.toRadians(bLat - aLat)
            val dLon = Math.toRadians(bLon - aLon) * Math.cos(Math.toRadians((aLat + bLat) / 2))
            return 6_371_000.0 * Math.sqrt(dLat * dLat + dLon * dLon)
        }
    }
}
