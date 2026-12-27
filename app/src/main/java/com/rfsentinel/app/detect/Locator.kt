package com.rfsentinel.app.detect

import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pinpoints a stationary device from signal readings taken at many spots as you move past it
 * (RSSI multilateration, the way wardriving tools place access points).
 *
 * Model: rssi = P0 - 10 n log10(d). The device's power at 1 m (P0) and how fast its signal fades
 * (n) are unknown and fitted for every candidate spot, P0 within what real radios can do, so a far
 * device can't pass for a loud near one. Every spot on a grid around your route is scored, and the result is the
 * best-fitting spot with an 80 % circle - so when you only drove a straight line and
 * the device could be on either side of the road, the circle honestly covers both sides
 * instead of guessing one.
 *
 * Pure (no Android), unit-tested.
 */
object Locator {

    /** One reading: where your phone was and how strong the device was there. */
    data class Reading(val time: Long, val lat: Double, val lon: Double, val rssi: Int)

    data class Estimate(
        val lat: Double,
        val lon: Double,
        /** 80 % circle: the device is likely within this many metres. */
        val radiusM: Double,
        /** Distinct spots (about [CELL_M] m apart) the fit used. */
        val spots: Int,
        val readings: Int,
        /** How far apart the farthest two of those spots are. */
        val baselineM: Double,
        val time: Long,
        /** Placed by [fromPosts]: how many Sentinels heard it at once; 0: from a drive past it. */
        val posts: Int = 0
    )

    /** Readings closer than this are one spot; its strongest reading counts (fades only ever weaken a signal). */
    const val CELL_M = 4.0
    /** Fewer spots than this missed their own circle a quarter of the time in simulated drives. */
    const val MIN_SPOTS = 12
    /** Spots must spread at least this far, else every direction fits about as well. */
    const val MIN_BASELINE_M = 15.0
    /** Readings older than this are dropped: a parked car may leave. */
    const val WINDOW_MS = 10 * 60_000L
    /** Rough signal noise (dB) from body, car and multipath fades. */
    private const val SIGMA_DB = 6.0
    /** A fit this far off means the device moved (or the model doesn't hold): no estimate. */
    private const val MAX_RMS_DB = 10.0
    private const val GRID = 90
    private const val MAX_SPOTS = 120
    /** A route whose spots spread less than this across their main direction counts as one straight line. */
    private const val STRAIGHT_M = 6.0
    /** GPS error added to every circle. */
    private const val GPS_ERROR_M = 5.0

    /** The range of plausible powers at 1 m, per radio. */
    private class Radio(val p0Min: Double, val p0Max: Double, val reachM: Double)
    private val BLE = Radio(p0Min = -85.0, p0Max = -35.0, reachM = 150.0)
    private val WIFI = Radio(p0Min = -60.0, p0Max = -15.0, reachM = 250.0)
    /** How fast the signal fades with distance: about 2 in the open, 3.5 among buildings. Each spot takes the best fit. */
    private val EXPONENTS = doubleArrayOf(2.0, 2.5, 3.0, 3.5)

    fun estimate(readings: List<Reading>, wifi: Boolean, now: Long = readings.maxOfOrNull { it.time } ?: 0L): Estimate? {
        val recent = readings.filter { now - it.time <= WINDOW_MS }
        if (recent.size < MIN_SPOTS) return null
        val radio = if (wifi) WIFI else BLE
        val lat0 = recent.map { it.lat }.average()
        val lon0 = recent.map { it.lon }.average()
        val mx = 111_320.0 * cos(Math.toRadians(lat0))
        val my = 110_540.0

        // One spot per ~4 m cell: where the phone was (average) and the strongest reading there.
        class Spot(var x: Double, var y: Double, var rssi: Int, var n: Int)
        val cells = HashMap<Long, Spot>()
        for (r in recent) {
            val x = (r.lon - lon0) * mx
            val y = (r.lat - lat0) * my
            val key = ((x / CELL_M).roundToInt().toLong() shl 32) xor ((y / CELL_M).roundToInt().toLong() and 0xFFFFFFFFL)
            val s = cells[key]
            if (s == null) cells[key] = Spot(x, y, r.rssi, 1)
            else { s.x += (x - s.x) / (s.n + 1); s.y += (y - s.y) / (s.n + 1); s.n++; s.rssi = max(s.rssi, r.rssi) }
        }
        // The strongest spots say the most (and keep the fit quick on a long drive past it).
        val spots = cells.values.sortedByDescending { it.rssi }.take(MAX_SPOTS)
        if (spots.size < MIN_SPOTS) return null
        var baseline = 0.0
        for (i in spots.indices) for (j in i + 1 until spots.size)
            baseline = max(baseline, hypot(spots[i].x - spots[j].x, spots[i].y - spots[j].y))
        if (baseline < MIN_BASELINE_M) return null

        // Search everywhere the device could be heard from: the spots' box plus the radio's reach.
        val minX = spots.minOf { it.x } - radio.reachM; val maxX = spots.maxOf { it.x } + radio.reachM
        val minY = spots.minOf { it.y } - radio.reachM; val maxY = spots.maxOf { it.y } + radio.reachM
        val step = max(maxX - minX, maxY - minY) / GRID
        val xs = DoubleArray(spots.size) { spots[it].x }
        val ys = DoubleArray(spots.size) { spots[it].y }
        val rs = DoubleArray(spots.size) { spots[it].rssi.toDouble() }

        // Squared error at a candidate spot, with the device's power (within what radios can do) and the
        // fade exponent fitted. rssi + 10 n log10(d) is each reading's own guess at the power.
        val l10 = DoubleArray(spots.size)
        fun sseAt(gx: Double, gy: Double): Double {
            for (k in xs.indices) {
                val dx = gx - xs[k]; val dy = gy - ys[k]
                l10[k] = 5 * log10(max(dx * dx + dy * dy, 1.0)) // 10 log10(d), d at least 1 m
            }
            var best = Double.MAX_VALUE
            for (n in EXPONENTS) {
                var p0 = 0.0
                for (k in xs.indices) p0 += rs[k] + n * l10[k]
                p0 = (p0 / xs.size).coerceIn(radio.p0Min, radio.p0Max)
                var e = 0.0
                for (k in xs.indices) { val d = rs[k] + n * l10[k] - p0; e += d * d }
                if (e < best) best = e
            }
            return best
        }

        val nx = ((maxX - minX) / step).toInt() + 1
        val ny = ((maxY - minY) / step).toInt() + 1
        val sse = DoubleArray(nx * ny)
        var best = 0
        for (iy in 0 until ny) for (ix in 0 until nx) {
            val i = iy * nx + ix
            sse[i] = sseAt(minX + ix * step, minY + iy * step)
            if (sse[i] < sse[best]) best = i
        }
        // The best spot, refined on a finer grid around the coarse one.
        var bx = minX + (best % nx) * step; var by = minY + (best / nx) * step
        var bestSse = sse[best]
        val fine = step / 8
        val cx0 = bx; val cy0 = by
        for (j in -8..8) for (i in -8..8) {
            val gx = cx0 + i * fine; val gy = cy0 + j * fine
            val e = sseAt(gx, gy)
            if (e < bestSse) { bestSse = e; bx = gx; by = gy }
        }
        val rms = sqrt(bestSse / spots.size)
        if (rms > MAX_RMS_DB) return null

        // 80 % region: every spot that fits nearly as well (chi-square, 2 degrees of freedom). 95 % (5.99) drew
        // circles too big to act on; 80 % is about 20 % smaller and pinpoints more devices.
        // The noise is never taken below what the best fit itself shows.
        val sigma2 = max(SIGMA_DB * SIGMA_DB, bestSse / max(1, spots.size - 4)) // 4 fitted: x, y, power, exponent
        val region = sse.indices.filter { (sse[it] - bestSse) / sigma2 <= 3.22 }
        fun gx(i: Int) = minX + (i % nx) * step
        fun gy(i: Int) = minY + (i / nx) * step

        // Driving one straight line can't tell which side of it the device is: both sides fit.
        // Then the centre goes on your line and the circle covers both sides, instead of a coin toss.
        var cx = bx; var cy = by
        val mX = spots.map { it.x }.average(); val mY = spots.map { it.y }.average()
        var sxx = 0.0; var syy = 0.0; var sxy = 0.0
        for (sp in spots) { val dx = sp.x - mX; val dy = sp.y - mY; sxx += dx * dx; syy += dy * dy; sxy += dx * dy }
        sxx /= spots.size; syy /= spots.size; sxy /= spots.size
        val half = (sxx + syy) / 2; val root = sqrt(((sxx - syy) / 2).let { it * it } + sxy * sxy)
        val minorSpread = sqrt(max(0.0, half - root))
        if (minorSpread < STRAIGHT_M) {
            // Unit vector along the route (largest spread) and across it.
            val ang = 0.5 * kotlin.math.atan2(2 * sxy, sxx - syy)
            val ux = cos(ang); val uy = kotlin.math.sin(ang)
            val across = { x: Double, y: Double -> (x - mX) * -uy + (y - mY) * ux }
            val side = max(step, 2 * STRAIGHT_M)
            if (region.any { across(gx(it), gy(it)) > side } && region.any { across(gx(it), gy(it)) < -side }) {
                val along = (bx - mX) * ux + (by - mY) * uy
                cx = mX + along * ux; cy = mY + along * uy
            }
        }
        var reach = 0.0
        for (i in region) reach = max(reach, hypot(gx(i) - cx, gy(i) - cy))
        reach = max(reach, hypot(bx - cx, by - cy))
        val radius = hypot(reach + step / 2, GPS_ERROR_M)
        // No better than "somewhere within reach": not worth showing.
        if (radius > radio.reachM) return null

        return Estimate(
            lat = lat0 + cy / my, lon = lon0 + cx / mx, radiusM = radius,
            spots = spots.size, readings = recent.size, baselineM = baseline, time = now
        )
    }

    /** Fewer receivers than this can't tell a side. */
    const val MIN_POSTS = 3
    /** Receivers closer than this hear the same thing: they count as one. */
    const val POST_APART_M = 20.0
    /** What receivers heard this long ago still counts as "at once": over Meshtastic a phone repeats a flagged device every 3 minutes. */
    const val POST_FRESH_MS = 4 * 60_000L
    /** It may have moved since: a reading counts less with each minute (dB). */
    private const val POST_AGE_DB = 3.0
    /** Different receivers, antennas and walls, not one phone's fades. */
    private const val POST_SIGMA_DB = 8.0
    /** How far a device's power at 1 m usually is from the middle of what radios can do. */
    private const val POWER_SD_DB = 9.0

    /**
     * Places a device from a few receivers at different spots that hear it at once (linked phones, boards left somewhere):
     * one reading each. Too few to fit power and fading like [estimate], so every spot is weighed with what
     * radios usually do, and the circle holds 80 % of that weight. Null when that says no more than "within reach".
     */
    fun fromPosts(readings: List<Reading>, wifi: Boolean, now: Long = readings.maxOfOrNull { it.time } ?: 0L): Estimate? {
        val recent = readings.filter { now - it.time <= POST_FRESH_MS && it.rssi in -120..-1 }
        if (recent.size < MIN_POSTS) return null
        val radio = if (wifi) WIFI else BLE
        val lat0 = recent.map { it.lat }.average(); val lon0 = recent.map { it.lon }.average()
        val mx = 111_320.0 * cos(Math.toRadians(lat0)); val my = 110_540.0
        class Post(val x: Double, val y: Double, val rssi: Double, val trust: Double)
        val posts = ArrayList<Post>()
        for (r in recent.sortedByDescending { it.rssi }) {
            val sigma = POST_SIGMA_DB + POST_AGE_DB * (now - r.time).coerceAtLeast(0) / 60_000
            val p = Post((r.lon - lon0) * mx, (r.lat - lat0) * my, r.rssi.toDouble(), 1 / (sigma * sigma))
            if (posts.none { hypot(it.x - p.x, it.y - p.y) < POST_APART_M }) posts += p
        }
        if (posts.size < MIN_POSTS) return null
        val minX = posts.maxOf { it.x } - radio.reachM; val maxX = posts.minOf { it.x } + radio.reachM
        val minY = posts.maxOf { it.y } - radio.reachM; val maxY = posts.minOf { it.y } + radio.reachM
        if (minX >= maxX || minY >= maxY) return null // no spot is in reach of them all
        val step = max(maxX - minX, maxY - minY) / GRID
        val n = ((maxX - minX) / step).toInt() + 1; val m = ((maxY - minY) / step).toInt() + 1
        val usual = (radio.p0Min + radio.p0Max) / 2
        val k = posts.size; val trust = posts.sumOf { it.trust }
        val weight = DoubleArray(n * m)
        var total = 0.0
        val own = DoubleArray(k)
        for (i in weight.indices) {
            val x = minX + (i % n) * step; val y = minY + (i / n) * step
            var w = 0.0
            for (e in EXPONENTS) {
                for (j in 0 until k) { val p = posts[j]; own[j] = p.rssi + 5 * e * log10(max((x - p.x) * (x - p.x) + (y - p.y) * (y - p.y), 1.0)) }
                var mean = 0.0
                for (j in 0 until k) mean += own[j] * posts[j].trust / trust
                var off = (mean - usual) * (mean - usual) / (POWER_SD_DB * POWER_SD_DB + 1 / trust)
                for (j in 0 until k) off += (own[j] - mean) * (own[j] - mean) * posts[j].trust
                w += kotlin.math.exp(-off / 2)
            }
            weight[i] = w; total += w
        }
        if (total < 1e-12) return null // nothing fits: it moved, or a position is wrong
        var cx = 0.0; var cy = 0.0
        for (i in weight.indices) { cx += weight[i] * (minX + (i % n) * step); cy += weight[i] * (minY + (i / n) * step) }
        cx /= total; cy /= total
        val far = weight.indices.map { hypot(minX + (it % n) * step - cx, minY + (it / n) * step - cy) to weight[it] }.sortedBy { it.first }
        var sum = 0.0
        val radius = hypot(far.first { sum += it.second; sum >= 0.8 * total }.first + step / 2, 2 * GPS_ERROR_M)
        if (radius > radio.reachM * 0.75) return null
        var baseline = 0.0
        for (a in posts) for (b in posts) baseline = max(baseline, hypot(a.x - b.x, a.y - b.y))
        return Estimate(lat0 + cy / my, lon0 + cx / mx, radius, k, recent.size, baseline, now, posts = k)
    }

    /**
     * A fix moved on by [speedMs] along [bearingDeg] for [ageS] seconds (at most 3 s, and not when
     * nearly stopped: the course is noise then).
     */
    fun ahead(lat: Double, lon: Double, speedMs: Double, bearingDeg: Double, ageS: Double): Pair<Double, Double> {
        if (speedMs < 1.0 || ageS <= 0.0) return lat to lon
        val d = speedMs * ageS.coerceAtMost(3.0)
        val b = Math.toRadians(bearingDeg)
        return (lat + d * cos(b) / 110_540.0) to (lon + d * kotlin.math.sin(b) / (111_320.0 * cos(Math.toRadians(lat))))
    }

    /** "±12 m from 18 spots" */
    fun describe(e: Estimate): String = "±${DeviceIntel.length(e.radiusM)} from " +
        if (e.posts > 0) "${e.posts} Sentinels hearing it at once" else "${e.spots} spots you passed"
}
