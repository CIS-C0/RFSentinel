package com.rfsentinel.app.detect

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Is a transmitter ahead, behind, or moving with you? Worked out from how its signal changes along your own GPS track;
 * one instance follows one transmitter heard by one radio.
 *
 * One antenna hears nothing about direction, but movement gives it away: something parked or oncoming gets stronger as
 * you close on it and fades once you passed, at the pace your own speed sets, while something travelling with you hardly
 * changes over a distance no parked transmitter could be heard for. So this keeps a few thousand guesses at once (a
 * particle filter), each one a place, a speed and a loudness, in four kinds: parked, oncoming, going your way at its own
 * speed, and staying with you. Every second each guess moves on, is asked how strong it would sound where you are now, and
 * gains or loses weight by how well that fits the reading. The answer is how much weight is ahead, behind and with you.
 *
 * What a signal does with distance (slopes, shadowing, the receiver's floor, 6 dB more to the front than to the rear for
 * an adapter on the dashboard) was fitted to the lock-on sessions and drive logs of December 2026: 39 sessions, and about
 * 13,000 passes of transmitters whose place was known from other drives.
 *
 * Pure (no Android), unit-tested. Not thread-safe: [Direction] calls it under its own lock.
 */
class AheadBehind(private val radio: Radio, seed: Long = 1L, private val n: Int = GUESSES) {

    /**
     * How a radio hears. [floor]: the weakest level it reports (dBm), [soft]: how gradually it gets there (dB);
     * [loud] +- [loudSd]: what the followed kind of transmitter sounds like at [BREAK_M]; [shade]: how far places (hills, cars,
     * buildings) shift it (dB); [noise]: spread of a single reading (dB); [front]: dB gained straight ahead and lost
     * straight behind; [missed]: chance per second to get a reading of something well above the floor; [again]: unheard for this
     * many seconds, what it was then may be over; [first]: how often something heard for the first time at speed is ahead. The
     * adapter hears a hit as soon as it comes into range; a radio that listens now and then may well get it only after you passed.
     */
    class Radio(val floor: Double, val loud: Double, val loudSd: Double, val shade: Double, val noise: Double,
                val front: Double, val missed: Double, val soft: Double = 3.5, val again: Double = 40.0, val first: Double = 0.86)

    /**
     * Chances 0..1. [ahead] / [behind]: which side it is on, whatever it does; [with]: it moves with you, [withAhead]: and is
     * in front; [aheadAlone] / [behindAlone]: on that side and not moving with you.
     */
    class Odds(val ahead: Double, val behind: Double, val with: Double, val withAhead: Double, val aheadAlone: Double, val behindAlone: Double)

    /**
     * One second. You are at [x], [y] (metres), heading along the unit vector [ux], [uy] at [v] m/s. [level]: the power
     * mean of its [readings] readings in that second (dBm), null when there were none; [ageS]: how old they are;
     * [listening]: the radio was on its channel, so hearing nothing means something ([Radio.missed]). [frontRear]: the
     * front antenna's reading minus the rear one's (dB), for an adapter whose two antennas point ahead and back.
     */
    class Second(val dt: Double, val x: Double, val y: Double, val ux: Double, val uy: Double, val v: Double,
                 val level: Double? = null, val readings: Int = 1, val ageS: Double = 0.0, val listening: Double = 1.0,
                 val frontRear: Double? = null)

    /** Metres you drove since it was first heard, and for how long. */
    var driven = 0.0; private set
    var seconds = 0.0; private set
    var started = false; private set
    /** Seconds since the last reading. */
    var quiet = 0.0; private set

    // The guesses. kind; along (m ahead of you, for the moving ones) and across; px, py: a parked one's place; speed: along
    // your way (for WITH: relative to you); near / far: its loss slopes; loud: dBm at BREAK_M; shade and its variance; lw: log weight.
    private val rnd = Rnd(seed)
    private var kind = ByteArray(n)
    private var along = DoubleArray(n); private var across = DoubleArray(n)
    private var px = DoubleArray(n); private var py = DoubleArray(n)
    private var speed = DoubleArray(n)
    private var near = DoubleArray(n); private var far = DoubleArray(n)
    private var loud = DoubleArray(n)
    private var shade = DoubleArray(n); private var shadeVar = DoubleArray(n)
    private val lw = DoubleArray(n)
    private val w = DoubleArray(n)
    // Redrawing writes here, then the arrays swap; of: each guess's story, pick: the one being copied.
    private var kind2 = ByteArray(n)
    private val of = IntArray(n); private var pick = 0
    private val spare = Array(10) { DoubleArray(n) }
    // The way you went some [TURN_M] metres ago: far from the way you go now, you turned off.
    private var wayX = 1.0; private var wayY = 0.0; private var off = 0

    /** Moves everything on by one second and weighs it against what was heard; null until the first reading. */
    fun step(s: Second): Odds? {
        if (!started) {
            if (s.level == null) return null
            started = true; driven = 0.0; seconds = 0.0; wayX = s.ux; wayY = s.uy
            draw(s, 1)
            for (i in 0 until n) lw[i] = 0.0
        } else {
            move(s)
            if (s.level != null && quiet >= radio.again) again(s)
        }
        quiet = if (s.level != null) 0.0 else quiet + s.dt
        return weigh(s)
    }

    /**
     * Heard again after a long silence: what it was then may have ended (it drove off, or it is another one), so half of the
     * guesses start over from here. The other half remembers, and the readings decide between them.
     */
    private fun again(s: Second) {
        weights()
        redraw(s)
        draw(s, 2)
        var old = 0.0
        for (i in 1 until n step 2) old += exp(lw[i])
        val back = ln(0.5 / old); val fresh = ln(0.5 / ((n + 1) / 2))
        for (i in 0 until n) if (i % 2 == 0) lw[i] = fresh else lw[i] += back
    }

    /** Draws every [every]th guess as for something heard for the first time at [s]. */
    private fun draw(s: Second, every: Int) {
        // Standing still, anything can come from anywhere; at speed, what the adapter hears for the first time is nearly always
        // ahead (84 % of 13,000 first hearings at 30-90 mph, 13 % behind).
        val moving = ((s.v - 3.0) / 5.0).coerceIn(0.0, 1.0)
        val front = 0.5 + (radio.first - 0.5) * moving
        val frontOncoming = 0.5 + (min(radio.first + 0.1, 0.96) - 0.5) * moving
        val vv = max(s.v, 13.0)
        // Even coverage instead of pure chance: each quantity steps through 0..1 by its own irrational stride.
        val u0 = DoubleArray(6) { rnd.next() }
        for (i in 0 until n step every) {
            fun even(d: Int): Double { val a = u0[d] + (i / every + 1) * STRIDE[d]; return a - Math.floor(a) }
            val k = even(0)
            val kd = when { k < SHARE_PARKED -> PARKED; k < SHARE_PARKED + SHARE_ONCOMING -> ONCOMING
                k < SHARE_PARKED + SHARE_ONCOMING + SHARE_FREE -> FREE; else -> WITH }
            kind[i] = kd
            val same = kd >= FREE
            val lo = if (same) 8.0 else if (kd == ONCOMING) 20.0 else 5.0
            val hi = if (same) REACH_WITH_M else REACH_M
            var g = lo * (hi / lo).pow(even(1))
            val side = when (kd) { PARKED -> front; ONCOMING -> frontOncoming; else -> 0.5 }
            if (even(2) >= side) g = -g
            var l = when (kd) { PARKED -> min(-22.0 * ln(1 - rnd.next()) + 4, 300.0); ONCOMING -> 4 + 20 * rnd.next(); else -> 1 + 6 * rnd.next() }
            if (rnd.next() < 0.5) l = -l
            along[i] = g; across[i] = l
            px[i] = s.x + g * s.ux - l * s.uy; py[i] = s.y + g * s.uy + l * s.ux
            speed[i] = when (kd) {
                PARKED -> 0.0
                ONCOMING -> -(0.6 + 0.75 * rnd.next()) * vv
                FREE -> if (g > 0) s.v * (0.45 + 0.55 * rnd.next()) else s.v * (1 + 0.5 * rnd.next())
                else -> WITH_SPREAD * rnd.gauss()
            }
            far[i] = 1.4 + 1.0 * even(3); near[i] = 1.6 + 1.8 * even(4)
            loud[i] = radio.loud + radio.loudSd * rnd.gauss()
            shade[i] = 0.0; shadeVar[i] = radio.shade * radio.shade
        }
    }

    private fun move(s: Second) {
        val dt = s.dt
        driven += s.v * dt; seconds += dt
        turn(s)
        // Whatever stays with you stands still when you do.
        val spread = WITH_SPREAD * (0.15 + 0.85 * min(s.v / 8.0, 1.0))
        val keep = exp(-dt / WITH_SETTLE_S); val push = spread * sqrt(1 - keep * keep)
        val jog = 0.5 * sqrt(dt)
        for (i in 0 until n) {
            val rel: Double
            when (kind[i]) {
                PARKED -> rel = 0.0
                WITH -> { speed[i] = keep * speed[i] + push * rnd.gauss(); rel = speed[i] }
                FREE -> { speed[i] = max(speed[i] + jog * rnd.gauss(), 0.0); rel = speed[i] - s.v }
                else -> { speed[i] = min(speed[i] + jog * rnd.gauss(), -2.0); rel = speed[i] - s.v }
            }
            along[i] += rel * dt
            // Shadowing changes with the way the two of you move past things, and a little when nothing moves but the traffic.
            val moved = when (kind[i]) { PARKED -> s.v; ONCOMING -> s.v - speed[i]; else -> 0.55 * s.v + abs(rel) } * dt
            val r = exp(-max(moved, 4 * dt) / SHADE_M)
            shade[i] *= r
            shadeVar[i] = r * r * shadeVar[i] + (1 - r * r) * radio.shade * radio.shade
            val u = rnd.next()
            if (kind[i] == PARKED) {
                // A parked car pulls out and goes your way.
                if (u < PULLS_OUT * dt && s.v > 3) {
                    val dx = px[i] - s.x; val dy = py[i] - s.y
                    if (dx * dx + dy * dy < 250.0 * 250.0) {
                        along[i] = dx * s.ux + dy * s.uy; across[i] = (-dx * s.uy + dy * s.ux).coerceIn(-7.0, 7.0)
                        kind[i] = WITH; speed[i] = WITH_SPREAD * rnd.gauss()
                    }
                }
            } else if (kind[i] >= FREE) {
                if (u < STOPS * dt) { // One going your way stops.
                    px[i] = s.x + along[i] * s.ux - across[i] * s.uy; py[i] = s.y + along[i] * s.uy + across[i] * s.ux
                    kind[i] = PARKED; speed[i] = 0.0
                } else if (kind[i] == FREE && abs(rel) < 3 && u > 1 - 0.05 * dt) { kind[i] = WITH; speed[i] = WITH_SPREAD * rnd.gauss() }
            }
        }
    }

    /**
     * You turned off the road you were on: what drove there mostly drives on there, so those guesses stay behind on it, at
     * the place they were. A bend the whole road makes doesn't count: it takes more metres. Nor does a single course that is
     * off, as GPS gives now and then at walking pace.
     */
    private fun turn(s: Second) {
        if (wayX * s.ux + wayY * s.uy >= TURN_COS) {
            off = 0
            val r = exp(-s.v * s.dt / TURN_M)
            wayX = r * wayX + (1 - r) * s.ux; wayY = r * wayY + (1 - r) * s.uy
            val l = hypot(wayX, wayY); wayX /= l; wayY /= l
            return
        }
        if (s.v < 2 || ++off < 2) return
        off = 0
        for (i in 0 until n) {
            val k = kind[i]
            if (k == PARKED || rnd.next() >= (if (k == WITH) 0.5 else if (k == FREE) 0.7 else 0.85)) continue
            px[i] = s.x + along[i] * wayX - across[i] * wayY; py[i] = s.y + along[i] * wayY + across[i] * wayX
            kind[i] = PARKED; speed[i] = 0.0
        }
        wayX = s.ux; wayY = s.uy
    }

    // Where guess i is now, seen from you: metres ahead (negative: behind) and across, [age] seconds ago.
    private var gAlong = 0.0; private var gDist = 0.0
    private fun place(i: Int, s: Second, age: Double) {
        val back = s.v * age
        val a: Double; val c: Double
        if (kind[i] == PARKED) {
            val dx = px[i] - (s.x - back * s.ux); val dy = py[i] - (s.y - back * s.uy)
            a = dx * s.ux + dy * s.uy; c = -dx * s.uy + dy * s.ux
        } else {
            a = along[i] - (if (kind[i] == WITH) speed[i] else speed[i] - s.v) * age; c = across[i]
        }
        gAlong = a; gDist = max(hypot(a, c), 1.0)
    }

    /** What guess i sounds like at the place [place] found, without shadowing and floor. */
    private fun sounds(i: Int): Double {
        val lg = log10(max(gDist, 7.0) / BREAK_M)
        val l = loud[i] - 10 * (if (lg < 0) near[i] else far[i]) * lg
        // Not for the ones going your way: their side must come from how they move, not from how loud they are.
        return if (kind[i] >= FREE) l else l + radio.front * gAlong / gDist
    }

    private fun weigh(s: Second): Odds {
        val level = s.level
        val limit = radio.floor - HEARD_UNDER_DB
        val miss = radio.missed * s.listening
        if (level != null) {
            // Many readings a second average the fading out, faster than their number alone: they come from different spots too.
            val m = min(s.readings, 8).toDouble()
            val r = radio.noise * radio.noise / (m * sqrt(m)) + 0.6
            for (i in 0 until n) {
                place(i, s, s.ageS)
                val mu = sounds(i) + shade[i]
                // The receiver's floor: far under it, whatever still gets through reads about the floor.
                val z = ((mu - radio.floor) / radio.soft).coerceIn(-50.0, 50.0)
                val seen = radio.floor + radio.soft * softplus(z)
                val j = 1 / (1 + exp(-z))
                val q = j * j * shadeVar[i] + r
                val e = level - seen
                lw[i] += ln(0.97 * exp(-0.5 * e * e / q) / sqrt(q) + 0.03 * exp(-0.5 * e * e / 196.0) / 14.0)
                // And it got through at all.
                lw[i] -= softplus(-1.7 * ((mu - limit) / sqrt(shadeVar[i] + 4.0)).coerceIn(-30.0, 30.0))
                val k = j * shadeVar[i] / q
                shade[i] += k * e; shadeVar[i] *= 1 - k * j
            }
        } else if (miss > 0) {
            for (i in 0 until n) {
                place(i, s, 0.0)
                val z = (sounds(i) + shade[i] - limit) / sqrt(shadeVar[i] + 4.0)
                lw[i] += ln1p(-miss / (1 + exp((-1.7 * z).coerceIn(-50.0, 50.0))))
            }
        }
        s.frontRear?.let { d ->
            for (i in 0 until n) {
                place(i, s, s.ageS)
                val e = d.coerceIn(-FRONT_REAR_DB, FRONT_REAR_DB) - FRONT_REAR_DB * gAlong / gDist
                lw[i] += ln(0.9 * exp(-0.5 * e * e / 36.0) + 0.1)
            }
        }
        // Weights, the answer, and a fresh draw once too few guesses carry them.
        weights()
        var ahead = 0.0; var behind = 0.0; var with = 0.0; var withAhead = 0.0; var aheadAlone = 0.0; var behindAlone = 0.0; var sq = 0.0
        for (i in 0 until n) {
            sq += w[i] * w[i]
            place(i, s, 0.0)
            val f = gAlong / gDist
            if (f > 0.2) ahead += w[i] else if (f < -0.2) behind += w[i]
            if (kind[i] == WITH || kind[i] == FREE && abs(speed[i] - s.v) <= max(3.0, 0.3 * s.v)) {
                with += w[i]; if (gAlong > 0) withAhead += w[i]
            } else if (f > 0.2) aheadAlone += w[i] else if (f < -0.2) behindAlone += w[i]
        }
        if (1 / sq < n / 2.0) redraw(s)
        return Odds(ahead, behind, with, withAhead, aheadAlone, behindAlone)
    }

    /** [w] from the log weights, adding up to 1. */
    private fun weights() {
        var top = Double.NEGATIVE_INFINITY
        for (i in 0 until n) if (lw[i] > top) top = lw[i]
        var sum = 0.0
        for (i in 0 until n) { lw[i] -= top; w[i] = exp(lw[i]); sum += w[i] }
        for (i in 0 until n) w[i] /= sum
    }

    /** The kinds of story kept apart in [redraw]: what it does, and which side of you it is on now. */
    private fun story(i: Int, s: Second): Int {
        place(i, s, 0.0)
        return kind[i] * 2 + if (gAlong > 0) 0 else 1
    }

    /**
     * Draws the guesses again by weight, story by story: each keeps its own total weight and at least a few guesses. Drawn
     * all together, a story could die out by bad luck while it was merely less likely, and which side something with you
     * is on would settle by chance. Then the copies are spread a little.
     */
    private fun redraw(s: Second) {
        val total = DoubleArray(STORIES)
        for (i in 0 until n) { val g = story(i, s); of[i] = g; total[g] += w[i] }
        val alive = total.count { it > 1e-9 }
        val from = arrayOf(along, across, px, py, speed, near, far, loud, shade, shadeVar)
        var k = 0
        var last = 0; for (g in 0 until STORIES) if (total[g] > 1e-9) last = g
        for (g in 0 until STORIES) {
            if (total[g] <= 1e-9) continue
            val m = if (g == last) n - k else (n * (KEEP_STORY + (1 - KEEP_STORY * alive) * total[g])).toInt().coerceIn(1, n - k - 1)
            val weight = ln(total[g] / m)
            val step = total[g] / m
            var at = rnd.next() * step
            var c = 0.0; var i = -1
            for (q in 0 until m) {
                while (c <= at && i < n - 1) { i++; if (of[i] == g) { c += w[i]; pick = i } }
                kind2[k] = kind[pick]
                for (a in from.indices) spare[a][k] = from[a][pick]
                lw[k] = weight
                k++; at += step
            }
        }
        val old = kind; kind = kind2; kind2 = old
        along = spare[0]; across = spare[1]; px = spare[2]; py = spare[3]; speed = spare[4]
        near = spare[5]; far = spare[6]; loud = spare[7]; shade = spare[8]; shadeVar = spare[9]
        for (a in from.indices) spare[a] = from[a]
        for (q in 0 until n) {
            loud[q] += 0.5 * rnd.gauss()
            place(q, s, 0.0)
            val jitter = 3 + 0.04 * gDist
            val a = jitter * rnd.gauss()
            if (kind[q] == PARKED) {
                val b = 0.5 * jitter * rnd.gauss()
                px[q] += a * s.ux - b * s.uy; py[q] += a * s.uy + b * s.ux
            } else along[q] += a
        }
    }

    /** Small fast random numbers (xorshift64*), the same every run for the same seed. */
    private class Rnd(seed: Long) {
        private var s = if (seed == 0L) 0x9E3779B97F4A7C15uL.toLong() else seed * -0x61c8864680b583ebL
        private var spare = 0.0; private var has = false
        fun next(): Double {
            s = s xor (s ushr 12); s = s xor (s shl 25); s = s xor (s ushr 27)
            return ((s * 0x2545F4914F6CDD1DL) ushr 11) * (1.0 / (1L shl 53))
        }
        fun gauss(): Double {
            if (has) { has = false; return spare }
            val r = sqrt(-2 * ln(1 - next())); val a = 2 * Math.PI * next()
            spare = r * sin(a); has = true
            return r * cos(a)
        }
    }

    companion object {
        /** Four kinds, two sides; each keeps at least this share of the guesses. */
        private const val STORIES = 8
        private const val KEEP_STORY = 0.03
        /** Guesses kept: about half a millisecond a second on a desktop core. With fewer, two runs of one drive start to disagree. */
        const val GUESSES = 4_000
        private const val PARKED: Byte = 0
        private const val ONCOMING: Byte = 1
        /** Going your way at its own speed. */
        private const val FREE: Byte = 2
        /** Staying with you: speed is relative to yours. */
        private const val WITH: Byte = 3
        private const val SHARE_PARKED = 0.52
        private const val SHARE_ONCOMING = 0.27
        private const val SHARE_FREE = 0.08
        /** First heard at most this far off (parked, oncoming), and when it goes your way. */
        private const val REACH_M = 1_200.0
        private const val REACH_WITH_M = 350.0
        /** Something staying with you drifts by about this speed (m/s), changing over this many seconds. */
        private const val WITH_SPREAD = 2.5
        private const val WITH_SETTLE_S = 15.0
        /** Chance per second that a parked one near you pulls out your way, and that one going your way stops. */
        private const val PULLS_OUT = 0.005
        private const val STOPS = 0.004
        /** A turn: your way now more than 35 degrees off the way you went about this many metres ago (tighter than some 70 m radius). */
        private const val TURN_M = 45.0
        private const val TURN_COS = 0.82
        /** Shadowing changes over about this many metres. */
        private const val SHADE_M = 70.0
        /** The loss gets steeper inside this distance. */
        private const val BREAK_M = 110.0
        /** Half of the readings are lost this far under the reported floor. */
        private const val HEARD_UNDER_DB = 6.0
        /** Two antennas pointing ahead and back: how much stronger the one facing it reads. */
        const val FRONT_REAR_DB = 13.0
        /** Strides that cover 0..1 evenly in several dimensions at once (the R sequence, powers of 1 / 1.1347...). */
        private val STRIDE = DoubleArray(6) { 1.0 / 1.1347241384015194.pow(it + 1) }

        private fun softplus(z: Double) = if (z > 0) z + ln1p(exp(-z)) else ln1p(exp(z))

        /** The USB adapter on 5 GHz (Axon in-car systems, AirLink) and on 2.4 GHz (Cradlepoint, Inseego...). */
        val USB_5 = Radio(floor = -86.0, loud = -79.0, loudSd = 7.0, shade = 3.0, noise = 3.2, front = 3.0, missed = 0.6)
        val USB_24 = Radio(floor = -94.0, loud = -79.0, loudSd = 7.5, shade = 4.0, noise = 3.3, front = 2.0, missed = 0.6)
        /** The adapter with an antenna each way: as loud to the rear as to the front. */
        val USB_5_BOTH = Radio(floor = -86.0, loud = -75.0, loudSd = 8.0, shade = 3.5, noise = 3.0, front = 0.0, missed = 0.6)
        /** The phone's own Wi-Fi: a scan now and then, so silence says nothing. */
        val PHONE_WIFI = Radio(floor = -90.0, loud = -81.0, loudSd = 8.0, shade = 4.5, noise = 3.3, front = 1.0, missed = 0.0, again = 75.0, first = 0.65)
        /** Bluetooth: body gear was heard only every 15 to 40 s on the drives, even when it was near. */
        val BLUETOOTH = Radio(floor = -98.0, loud = -96.0, loudSd = 7.0, shade = 4.5, noise = 3.5, front = 1.0, missed = 0.06, again = 60.0, first = 0.6)
    }
}
