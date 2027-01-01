package com.rfsentinel.app.esp

/**
 * A junction's own broadcasts, North American (SAE J2735) and European (ETSI SPATEM / MAPEM carry the same bodies), unaligned
 * PER: what each signal group shows and until when (SPaT), and where the lanes run and which group each obeys (MAP). Read
 * in full, unlike [J2735]'s alerts. A frame cut short (the board keeps its first 500 bytes) gives what came before the cut.
 */
object SignalMessages {
    const val MAP = 18

    /** MovementPhaseState by value. */
    enum class Phase { UNKNOWN, DARK, STOP_THEN_GO, RED, GET_READY, GREEN, GREEN_ARROW, YELLOW, YELLOW_ARROW, CAUTION }

    /** The junction's own number with its region's. */
    data class JunctionId(val region: Int, val id: Int)

    /** One signal group now. Times: tenths of a second into the UTC hour, null when unknown or more than an hour away. */
    data class Movement(val group: Int, val phase: Phase, val minEnd: Int?, val maxEnd: Int?, val likelyEnd: Int?)

    /** [clockMs]: when it was sent by the light's own clock, ms into the UTC hour ([minute] false: into the minute); null when not said. */
    data class State(val id: JunctionId, val clockMs: Int?, val minute: Boolean, val movements: List<Movement>)

    enum class Turn { LEFT, STRAIGHT, RIGHT, U_TURN }

    /** One way out of a lane and the signal group it obeys. */
    data class Connection(val group: Int, val turns: Set<Turn>)

    /** A lane leading to the junction: cm east and north of [Junction]'s reference, the stop line first. */
    class Lane(val id: Int, val approach: Int?, val xs: IntArray, val ys: IntArray, val out: List<Connection>)

    class Junction(val id: JunctionId, val lat: Double, val lon: Double, val lanes: List<Lane>)

    private class Unreadable(what: String) : Exception(what)

    // ---- SPaT -------------------------------------------------------------------------------------------

    fun states(p: ByteArray, at: Int): List<State> {
        val out = ArrayList<State>()
        runCatching {
            val b = Bits(p, at)
            b.bit()
            val ts = b.bit(); val name = b.bit(); b.bit()
            if (ts) b.skip(20)
            if (name) skipName(b)
            repeat(b.int(5) + 1) {
                val ext = b.bit(); val opt = b.int(6) // name, moy, timeStamp, enabledLanes, maneuverAssistList, regional
                if (opt and 0x20 != 0) skipName(b)
                val id = junctionId(b)
                b.skip(7 + 16)
                val moy = if (opt and 0x10 != 0) b.int(20).takeIf { it < 527_040 } else null
                val sec = if (opt and 0x08 != 0) b.int(16).takeIf { it < 60_000 } else null
                if (opt and 0x04 != 0) b.skip(8 * (b.int(4) + 1))
                val moves = ArrayList<Movement>()
                // In the list before its movements are read: a cut frame keeps the ones that came whole.
                out += State(id, sec?.let { it + (moy ?: 0) % 60 * 60_000 }, moy != null, moves)
                repeat(b.int(8) + 1) { movement(b)?.let { moves += it } }
                if (opt and 0x02 != 0) assists(b)
                if (opt and 0x01 != 0) regional(b)
                if (ext) b.skipExtensions()
            }
        }
        return out.filter { it.movements.isNotEmpty() }
    }

    private fun movement(b: Bits): Movement? {
        val ext = b.bit(); val opt = b.int(3) // name, maneuverAssistList, regional
        if (opt and 4 != 0) skipName(b)
        val group = b.int(8)
        var now: Movement? = null
        repeat(b.int(4) + 1) { i -> event(b, group).let { if (i == 0) now = it } } // the later ones are forecasts
        if (opt and 2 != 0) assists(b)
        if (opt and 1 != 0) regional(b)
        if (ext) b.skipExtensions()
        return now.takeIf { group != 0 } // 0: unknown group
    }

    private fun event(b: Bits, group: Int): Movement {
        val ext = b.bit(); val opt = b.int(3) // timing, speeds, regional
        val phase = Phase.entries.getOrNull(b.int(4)) ?: throw Unreadable("phase")
        var min: Int? = null; var max: Int? = null; var likely: Int? = null
        if (opt and 4 != 0) {
            val t = b.int(5) // startTime, maxEndTime, likelyTime, confidence, nextTime
            if (t and 0x10 != 0) b.skip(16)
            min = mark(b)
            if (t and 0x08 != 0) max = mark(b)
            if (t and 0x04 != 0) likely = mark(b)
            if (t and 0x02 != 0) b.skip(4)
            if (t and 0x01 != 0) b.skip(16)
        }
        if (opt and 2 != 0) repeat(b.int(4) + 1) {
            val sExt = b.bit(); val s = b.int(5) // speed, confidence, distance, class, regional
            enum(b, 2)
            if (s and 0x10 != 0) b.skip(9)
            if (s and 0x08 != 0) b.skip(3)
            if (s and 0x04 != 0) b.skip(14)
            if (s and 0x02 != 0) b.skip(8)
            if (s and 0x01 != 0) regional(b)
            if (sExt) b.skipExtensions()
        }
        if (opt and 1 != 0) regional(b)
        if (ext) b.skipExtensions()
        return Movement(group, phase, min, max, likely)
    }

    private fun mark(b: Bits): Int? = b.int(16).takeIf { it < 36_000 }

    private fun assists(b: Bits) = repeat(b.int(4) + 1) {
        val ext = b.bit(); val opt = b.int(5); b.skip(8)
        if (opt and 0x10 != 0) b.skip(14)
        if (opt and 0x08 != 0) b.skip(14)
        if (opt and 0x04 != 0) b.skip(1)
        if (opt and 0x02 != 0) b.skip(1)
        if (opt and 0x01 != 0) regional(b)
        if (ext) b.skipExtensions()
    }

    // ---- MAP --------------------------------------------------------------------------------------------

    fun junctions(p: ByteArray, at: Int): List<Junction> {
        val out = ArrayList<Junction>()
        runCatching {
            val b = Bits(p, at)
            b.bit(); val opt = b.int(8) // timeStamp, layerType, layerID, intersections, then road segments and the rest
            if (opt and 0x80 != 0) b.skip(20)
            b.skip(7)
            if (opt and 0x40 != 0) enum(b, 3)
            if (opt and 0x20 != 0) b.skip(7)
            if (opt and 0x10 != 0) repeat(b.int(5) + 1) {
                val ext = b.bit(); val o = b.int(5) // name, laneWidth, speedLimits, preemptPriorityData, regional
                if (o and 0x10 != 0) skipName(b)
                val id = junctionId(b)
                b.skip(7)
                val posExt = b.bit(); val elevation = b.bit(); val posReg = b.bit()
                val lat = (b.long(31) - 900_000_000L) / 1e7; val lon = (b.long(32) - 1_800_000_000L) / 1e7
                if (lat !in -90.0..90.0 || lon !in -180.0..180.0) throw Unreadable("position")
                if (elevation) b.skip(16)
                if (posReg) regional(b)
                if (posExt) b.skipExtensions()
                if (o and 0x08 != 0) b.skip(15)
                if (o and 0x04 != 0) speedLimits(b)
                val lanes = ArrayList<Lane>()
                out += Junction(id, lat, lon, lanes)
                val nodes = HashMap<Int, Pair<IntArray, IntArray>>()
                repeat(b.int(8) + 1) { lane(b, lat, lon, nodes)?.let { lanes += it } }
                if (o and 0x02 != 0) throw Unreadable("priority data") // nothing wanted after the lanes
                if (o and 0x01 != 0) regional(b)
                if (ext) b.skipExtensions()
            }
        }
        return out.filter { it.lanes.isNotEmpty() }
    }

    /** A lane, or null when it doesn't lead vehicles to a signal. */
    private fun lane(b: Bits, lat: Double, lon: Double, known: HashMap<Int, Pair<IntArray, IntArray>>): Lane? {
        val ext = b.bit(); val opt = b.int(7) // name, ingressApproach, egressApproach, maneuvers, connectsTo, overlays, regional
        val id = b.int(8)
        if (opt and 0x40 != 0) skipName(b)
        val approach = if (opt and 0x20 != 0) b.int(4).takeIf { it != 0 } else null // 0: unknown
        if (opt and 0x10 != 0) b.skip(4)
        val attrReg = b.bit()
        val ingress = b.int(2) and 2 != 0
        b.skip(10)
        if (b.bit()) throw Unreadable("lane type")
        val vehicles = b.int(3) == 0
        if (vehicles) { if (b.bit()) throw Unreadable("vehicle lane attributes"); b.skip(8) } else b.skip(16)
        if (attrReg) { b.skip(8); b.skipLength() }
        val laneTurns = if (opt and 0x08 != 0) turns(b.int(12)) else emptySet()
        if (b.bit()) throw Unreadable("node list")
        val at = if (!b.bit()) nodes(b, lat, lon) else computed(b, known)
        at?.let { known[id] = it }
        val out = ArrayList<Connection>()
        if (opt and 0x04 != 0) repeat(b.int(4) + 1) {
            val c = b.int(4) // remoteIntersection, signalGroup, userClass, connectionID
            val hasTurns = b.bit()
            b.skip(8)
            val t = if (hasTurns) turns(b.int(12)) else laneTurns
            if (c and 8 != 0) junctionId(b)
            if (c and 4 != 0) out += Connection(b.int(8), t)
            if (c and 2 != 0) b.skip(8)
            if (c and 1 != 0) b.skip(8)
        }
        if (opt and 0x02 != 0) b.skip(8 * (b.int(3) + 1))
        if (opt and 0x01 != 0) regional(b)
        if (ext) b.skipExtensions()
        return if (ingress && vehicles && at != null && out.isNotEmpty()) Lane(id, approach, at.first, at.second, out) else null
    }

    /** AllowedManeuvers: bit 0 (the highest here) straight, then left, right, U-turn; the rest are conditions. */
    private fun turns(bits: Int): Set<Turn> = buildSet {
        if (bits and 0x400 != 0) add(Turn.LEFT)
        if (bits and 0x800 != 0) add(Turn.STRAIGHT)
        if (bits and 0x200 != 0) add(Turn.RIGHT)
        if (bits and 0x100 != 0) add(Turn.U_TURN)
    }

    private val WIDTHS = intArrayOf(10, 11, 12, 13, 14, 16)

    /** Each node is an offset from the one before it (the first from the reference), or a position of its own. */
    private fun nodes(b: Bits, lat: Double, lon: Double): Pair<IntArray, IntArray>? {
        val n = b.int(6) + 2
        val xs = IntArray(n); val ys = IntArray(n)
        var x = 0; var y = 0; var whole = true
        for (i in 0 until n) {
            val ext = b.bit(); val attributes = b.bit()
            when (val k = b.int(3)) {
                6 -> {
                    val lo = (b.long(32) - 1_800_000_000L) / 1e7; val la = (b.long(31) - 900_000_000L) / 1e7
                    x = TrafficLights.eastCm(lon, lo, lat); y = TrafficLights.northCm(lat, la)
                }
                7 -> { b.skip(8); b.skipLength(); whole = false }
                else -> { val w = WIDTHS[k]; x += b.int(w) - (1 shl (w - 1)); y += b.int(w) - (1 shl (w - 1)) }
            }
            xs[i] = x; ys[i] = y
            if (attributes) nodeAttributes(b)
            if (ext) b.skipExtensions()
        }
        return if (whole) xs to ys else null
    }

    private fun nodeAttributes(b: Bits) {
        val ext = b.bit(); val opt = b.int(7) // localNode, disabled, enabled, data, dWidth, dElevation, regional
        if (opt and 0x40 != 0) repeat(b.int(3) + 1) { enum(b, 4) }
        if (opt and 0x20 != 0) repeat(b.int(3) + 1) { enum(b, 6) }
        if (opt and 0x10 != 0) repeat(b.int(3) + 1) { enum(b, 6) }
        if (opt and 0x08 != 0) repeat(b.int(3) + 1) {
            if (b.bit()) { b.skip(7); b.skipLength() } else when (b.int(3)) {
                0, 4 -> b.skip(9)
                1, 2, 3 -> b.skip(8)
                5 -> speedLimits(b)
                6 -> regional(b)
                else -> throw Unreadable("lane data")
            }
        }
        if (opt and 0x04 != 0) b.skip(10)
        if (opt and 0x02 != 0) b.skip(10)
        if (opt and 0x01 != 0) regional(b)
        if (ext) b.skipExtensions()
    }

    /** A lane given as another one moved sideways; null when that one isn't known, or it is turned or stretched too. */
    private fun computed(b: Bits, known: Map<Int, Pair<IntArray, IntArray>>): Pair<IntArray, IntArray>? {
        val ext = b.bit(); val opt = b.int(4) // rotateXY, scaleXaxis, scaleYaxis, regional
        val from = known[b.int(8)]
        val dx = if (b.bit()) b.int(16) - 32_767 else b.int(12) - 2_047
        val dy = if (b.bit()) b.int(16) - 32_767 else b.int(12) - 2_047
        if (opt and 8 != 0) b.skip(15)
        if (opt and 4 != 0) b.skip(12)
        if (opt and 2 != 0) b.skip(12)
        if (opt and 1 != 0) regional(b)
        if (ext) b.skipExtensions()
        if (from == null || opt and 0xE != 0) return null
        return IntArray(from.first.size) { from.first[it] + dx } to IntArray(from.second.size) { from.second[it] + dy }
    }

    // ---- shared pieces ------------------------------------------------------------------------------------

    private fun skipName(b: Bits) = b.skip(7 * (b.int(6) + 1))
    private fun junctionId(b: Bits): JunctionId { val region = if (b.bit()) b.int(16) else 0; return JunctionId(region, b.int(16)) }
    private fun regional(b: Bits) = repeat(b.int(2) + 1) { b.skip(8); b.skipLength() }
    private fun speedLimits(b: Bits) = repeat(b.int(4) + 1) { enum(b, 4); b.skip(13) }
    private fun enum(b: Bits, width: Int): Int { if (b.bit()) throw Unreadable("newer value"); return b.int(width) }
}
