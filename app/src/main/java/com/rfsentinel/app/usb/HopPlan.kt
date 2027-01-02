package com.rfsentinel.app.usb

/**
 * Police-first hop plan (Settings › USB WiFi bands › Police channels first), for dual-band adapters.
 *
 * Why this shape, from drive logs: 30 of 32 Sierra AirLink / Axon units in vehicles were on
 * 5 GHz UNII-3 (149: 11, 157: 7, 153: 6, 161: 4, 165: 2; one AirLink on 40, one on 6). An even sweep of 24 channels
 * gave UNII-3 a fifth of the time and came back to each police channel every ~2.8 s; a car closing at highway speed
 * covers 100+ m in that time. This plan gives UNII-3 about 60 % of the time and returns to 149 every ~0.6 s and to
 * the other four within ~1.3 s, while 1 / 6 / 11 (vehicle routers' 2.4 GHz side, cameras) still come round every
 * cycle and every other channel within a minute.
 *
 * One cycle: a UNII-3 block, the 2.4 GHz block (1, 6, 11 and one of the others in turn), a second UNII-3 block, then
 * two UNII-1 channels (36 + 44, or 40 + 48) and one radar channel in turn. Two band changes a cycle (each a full
 * channel set, the slow kind). Channels that had a police-type hit recently ([markHot]) get one extra visit a cycle.
 */
object HopPlan {
    internal val U3_A = intArrayOf(149, 157, 153, 161, 165, 149, 157)
    internal val U3_B = intArrayOf(153, 149, 161, 165, 157, 149)
    internal val MAIN_24 = intArrayOf(1, 6, 11)
    /** The rest of 2.4 GHz, one a cycle, neighbours far apart in time (as [UsbWifi.HOP_24]). */
    internal val OTHER_24 = intArrayOf(3, 9, 13, 4, 8, 2, 7, 10, 5, 12)
    internal val U1_PAIRS = arrayOf(intArrayOf(36, 44), intArrayOf(40, 48))

    /** Visited in turn, not every cycle. */
    internal fun rotates(channel: Int) = channel in OTHER_24 || U1_PAIRS.any { channel in it }

    /** A police-type hit on a channel keeps it "hot" this long. */
    const val HOT_MS = 20 * 60_000L
    /** At most this many hot channels get the extra visit (the newest). */
    const val MAX_HOT = 3
    private val hot = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    /** A police-type device was heard on [channel]: one extra visit a cycle for [HOT_MS]. Any thread. */
    fun markHot(channel: Int, now: Long = System.currentTimeMillis()) { if (channel > 0) hot[channel] = now }

    /** The hot channels now, newest first. */
    fun hotChannels(now: Long = System.currentTimeMillis()): List<Int> {
        hot.entries.removeIf { now - it.value > HOT_MS }
        return hot.entries.sortedByDescending { it.value }.take(MAX_HOT).map { it.key }
    }

    fun clearHot() = hot.clear()

    /**
     * Cycle [k] of the plan, from the channels the adapter can tune ([can]; others are skipped) and its radar
     * channels ([dfs], one a cycle in turn). [hotCh]: channels to visit once more ([hotChannels]).
     */
    fun police(k: Int, can: Set<Int>, dfs: IntArray, hotCh: List<Int> = emptyList()): IntArray {
        val out = ArrayList<Int>(26)
        fun add(c: Int) { if (c in can) out += c }
        U3_A.forEach(::add)
        MAIN_24.forEach(::add)
        add(OTHER_24[Math.floorMod(k, OTHER_24.size)])
        hotCh.filter { it <= 14 }.forEach(::add)
        U3_B.forEach(::add)
        hotCh.filter { it >= 149 }.forEach(::add)
        U1_PAIRS[Math.floorMod(k, U1_PAIRS.size)].forEach(::add)
        hotCh.filter { it in 15..148 }.forEach(::add)
        if (dfs.isNotEmpty()) add(dfs[Math.floorMod(k, dfs.size)])
        return if (out.isEmpty()) can.sorted().toIntArray() else out.toIntArray()
    }

    /**
     * The longest time, in ms, between two visits to each channel over the [cycles] given (in order, repeating), at
     * [slotMs] a visit plus [bandChangeMs] for each switch between 2.4 and 5 GHz.
     */
    fun longestGapMs(cycles: List<IntArray>, slotMs: Long, bandChangeMs: Long): Map<Int, Long> {
        val seq = cycles.flatMap { it.asList() }
        if (seq.isEmpty()) return emptyMap()
        // Start time of each slot, twice round so the gap across the wrap is seen.
        val starts = LongArray(seq.size * 2)
        var t = 0L
        for (i in starts.indices) {
            val c = seq[i % seq.size]
            val prev = seq[(i - 1 + seq.size) % seq.size]
            if (i > 0 && (c <= 14) != (prev <= 14)) t += bandChangeMs
            starts[i] = t; t += slotMs
        }
        val last = HashMap<Int, Long>(); val gap = HashMap<Int, Long>()
        for (i in starts.indices) {
            val c = seq[i % seq.size]
            last[c]?.let { p -> if (i >= seq.size) gap[c] = maxOf(gap[c] ?: 0L, starts[i] - p) }
            last[c] = starts[i]
        }
        return gap
    }
}
