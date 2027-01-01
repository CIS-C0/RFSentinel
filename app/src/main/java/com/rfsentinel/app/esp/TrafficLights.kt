package com.rfsentinel.app.esp

import com.rfsentinel.app.esp.SignalMessages.JunctionId
import com.rfsentinel.app.esp.SignalMessages.Phase
import com.rfsentinel.app.esp.SignalMessages.Turn
import com.rfsentinel.app.util.PreemptionLog
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot

/**
 * The light you are driving up to, and how long it stays as it is: from what traffic lights broadcast on 5.9 GHz
 * ([SignalMessages]), your position and your heading. Only said when the junction also sent its lanes and you are in one:
 * a light that isn't known to be yours is never shown. Nothing is sent, and nothing is kept longer than it is true.
 */
object TrafficLights {
    /** One signal: [turns] it is for (empty: not said), [seconds] until it changes (null: not said), [atLeast] when it can stay longer. */
    data class Signal(val turns: Set<Turn>, val phase: Phase, val seconds: Int?, val atLeast: Boolean)
    data class Ahead(val meters: Double, val signals: List<Signal>)

    private class Light(val phase: Phase, val heard: Long, val minEnd: Long?, val end: Long?)

    private val lights = HashMap<JunctionId, HashMap<Int, Light>>()
    private val junctions = HashMap<JunctionId, Pair<Long, SignalMessages.Junction>>()

    /** Lights send ten times a second, but the radio also looks elsewhere: this old, a state may have changed. */
    private const val FRESH_MS = 3_000L
    /** A promised time outlives a gap in hearing, but not for long. */
    private const val PROMISE_MS = 30_000L
    private const val MAP_MS = 10 * 60_000L
    private const val MAX_AHEAD_CM = 30_000.0
    /** From the middle of the lane: the phone's position error included. */
    private const val MAX_ASIDE_CM = 1_200.0
    private const val MAX_PAST_CM = 500.0
    /** The outside of a bend belongs to neither of its two straight pieces. */
    private const val BEND_CM = 400.0
    private const val MAX_TURN_DEG = 40.0
    private const val HOUR_MS = 3_600_000L

    /** [now]: any steady clock in ms, the same as [ahead]'s; [utc]: the phone's own time. */
    @Synchronized
    internal fun onStates(states: List<SignalMessages.State>, now: Long, utc: Long) {
        for (s in states) {
            val clock = clock(s, utc)
            val groups = lights.getOrPut(s.id) { HashMap() }
            for (m in s.movements) {
                val min = m.minEnd?.let { now + until(it, clock) }
                val exact = m.likelyEnd ?: m.maxEnd?.takeIf { max -> m.minEnd == null || abs(max - m.minEnd) <= 10 }
                groups[m.group] = Light(m.phase, now, min, exact?.let { now + until(it, clock) })
            }
            val timed = s.movements.count { it.minEnd != null || it.likelyEnd != null }
            PreemptionLog.note("Traffic light heard: ${s.movements.size} signals, $timed with a time, " +
                if (junctions.containsKey(s.id)) "its lanes are known" else "its lanes not heard yet")
        }
        if (lights.size > 50) lights.entries.removeAll { (_, g) -> g.values.none { now - it.heard < PROMISE_MS } }
    }

    @Synchronized
    internal fun onJunctions(found: List<SignalMessages.Junction>, now: Long) {
        for (j in found) {
            // A cut frame has fewer lanes than a whole one heard before.
            val before = junctions[j.id]?.takeIf { now - it.first < MAP_MS }?.second
            junctions[j.id] = now to if (before != null && before.lanes.size > j.lanes.size) before else j
            PreemptionLog.note("Traffic light lanes heard: ${j.lanes.size} lanes to a signal")
        }
        if (junctions.size > 50) junctions.entries.removeAll { now - it.value.first > MAP_MS }
    }

    /** Junctions whose lights were heard in the last minute. */
    @Synchronized
    fun heard(): Int {
        if (lights.isEmpty()) return 0
        val now = android.os.SystemClock.elapsedRealtime()
        return lights.values.count { g -> g.values.any { now - it.heard < 60_000 } }
    }

    /** The signals of the approach you are on, or null. [heading]: where you drive, or last drove before you stopped. */
    @Synchronized
    fun ahead(lat: Double, lon: Double, heading: Double, now: Long): Ahead? {
        var best: Ahead? = null
        for ((id, known) in junctions) {
            if (now - known.first > MAP_MS) continue
            val j = known.second
            val groups = lights[id] ?: continue
            val x = eastCm(j.lon, lon, j.lat).toDouble(); val y = northCm(j.lat, lat).toDouble()
            val on = j.lanes.mapNotNull { l -> place(l, x, y, heading)?.let { l to it } }
            val nearest = on.minByOrNull { it.second.aside } ?: continue
            val meters = nearest.second.toLine / 100
            if (best != null && best.meters <= meters) continue
            // The phone can't tell the lanes of one road apart: every lane of this approach counts.
            val lanes = on.filter { it.first.approach == nearest.first.approach }.map { it.first }
            val signals = lanes.flatMap { it.out }.groupBy { it.group }.mapNotNull { (group, outs) ->
                groups[group]?.let { signal(it, outs.flatMapTo(sortedSetOf()) { o -> o.turns }, now) }
            }
            // Signals that say the same are one line.
            val merged = signals.groupBy { Triple(it.phase, it.seconds, it.atLeast) }.map { (_, same) ->
                same.first().copy(turns = if (same.any { it.turns.isEmpty() }) emptySet() else same.flatMapTo(sortedSetOf()) { it.turns })
            }.sortedBy { it.turns.minOrNull()?.ordinal ?: -1 }
            if (merged.isNotEmpty()) best = Ahead(meters, merged)
        }
        return best
    }

    private fun signal(l: Light, turns: Set<Turn>, now: Long): Signal? {
        val age = now - l.heard
        val promised = l.minEnd ?: l.end
        if (age > FRESH_MS && (age > PROMISE_MS || promised == null || now >= promised)) return null
        if (l.phase == Phase.UNKNOWN) return null
        val end = l.end ?: l.minEnd
        return Signal(turns, l.phase, end?.let { ((it - now + 999) / 1000).toInt().coerceAtLeast(0) }, l.end == null && l.minEnd != null)
    }

    private class Place(val aside: Double, val toLine: Double)

    /** Where ([x], [y]) is on a lane driven towards its stop line; null when it's beside it, past it or going another way. */
    private fun place(l: SignalMessages.Lane, x: Double, y: Double, heading: Double): Place? {
        var best: Place? = null
        var before = 0.0 // from the stop line to this segment
        for (i in 0 until l.xs.size - 1) {
            val ax = l.xs[i].toDouble(); val ay = l.ys[i].toDouble()
            val dx = l.xs[i + 1] - ax; val dy = l.ys[i + 1] - ay
            val len = hypot(dx, dy)
            if (len < 1) continue
            val along = ((x - ax) * dx + (y - ay) * dy) / len
            val bearing = Math.toDegrees(atan2(-dx, -dy)) // from the far end to the line
            val off = abs(((heading - bearing) % 360 + 540) % 360 - 180)
            if (off <= MAX_TURN_DEG && along <= len + BEND_CM && along >= (if (i == 0) -MAX_PAST_CM else -BEND_CM)) {
                val aside = abs((x - ax) * dy - (y - ay) * dx) / len
                val toLine = before + along.coerceAtLeast(0.0)
                if (aside <= MAX_ASIDE_CM && toLine <= MAX_AHEAD_CM && (best == null || aside < best.aside)) best = Place(aside, toLine)
            }
            before += len
        }
        return best
    }

    /** ms into the UTC hour when [s] was sent: by its own clock, its minute taken from the phone when it only says the second. */
    private fun clock(s: SignalMessages.State, utc: Long): Long {
        val phone = Math.floorMod(utc, HOUR_MS)
        val own = s.clockMs?.toLong() ?: return phone
        if (s.minute) return own
        return Math.floorMod(phone + Math.floorMod(own - phone % 60_000 + 30_000, 60_000L) - 30_000, HOUR_MS)
    }

    /** From [clock] to a time mark; 0 when it just went by. */
    private fun until(mark: Int, clock: Long): Long = Math.floorMod(mark * 100L - clock, HOUR_MS).let { if (it > HOUR_MS / 2) 0 else it }

    internal fun eastCm(fromLon: Double, lon: Double, lat: Double): Int =
        ((((lon - fromLon) % 360 + 540) % 360 - 180) * 11_131_949.0 * cos(Math.toRadians(lat))).toInt()
    internal fun northCm(fromLat: Double, lat: Double): Int = ((lat - fromLat) * 11_131_949.0).toInt()

    @Synchronized
    internal fun clear() { lights.clear(); junctions.clear() }

    // ---- in words -----------------------------------------------------------------------------------------

    /** Close to the change the driver should watch the light, not a number. */
    private const val LOOK_UP_S = 3

    /** "Left: red, green in 12 s". */
    fun words(s: Signal): String {
        val turn = if (s.turns.isEmpty()) "" else s.turns.joinToString(" and ") {
            when (it) { Turn.LEFT -> "left"; Turn.STRAIGHT -> "straight"; Turn.RIGHT -> "right"; Turn.U_TURN -> "U-turn" }
        }.replaceFirstChar { it.uppercase() } + ": "
        val color = when (s.phase) {
            Phase.RED -> "red"
            Phase.GREEN, Phase.GREEN_ARROW -> "green"
            Phase.YELLOW, Phase.YELLOW_ARROW -> "yellow"
            Phase.GET_READY -> "about to turn green"
            Phase.STOP_THEN_GO -> "flashing red, stop first"
            Phase.CAUTION -> "flashing yellow, careful"
            Phase.DARK, Phase.UNKNOWN -> "light off"
        }
        val sec = s.seconds
        val time = when {
            sec == null || s.phase !in TIMED -> ""
            sec <= LOOK_UP_S -> if (s.atLeast) "" else ", about to change"
            s.phase == Phase.RED -> ", green in $sec s" + if (s.atLeast) " or more" else ""
            else -> ", $sec s left" + if (s.atLeast) " or more" else ""
        }
        return (turn + color + time).replaceFirstChar { it.uppercase() }
    }

    private val TIMED = setOf(Phase.RED, Phase.GREEN, Phase.GREEN_ARROW)

    fun color(s: Signal): Int = when (s.phase) {
        Phase.RED, Phase.STOP_THEN_GO -> 0xFFFF6B60.toInt()
        Phase.GREEN, Phase.GREEN_ARROW -> 0xFF4CD07D.toInt()
        Phase.DARK, Phase.UNKNOWN -> 0xFFB0BAC1.toInt()
        else -> 0xFFFFC94D.toInt()
    }
}
