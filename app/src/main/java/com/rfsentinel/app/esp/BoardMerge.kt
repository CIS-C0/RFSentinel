package com.rfsentinel.app.esp

/**
 * One device heard by several boards at once stays one device with one signal: the strongest board's, or the row would
 * jump between "getting closer" and "moving away" with every board's turn. What a weaker board heard still counts (it
 * may have caught a name the other missed), except an exact repeat of what the best one just gave. Plain logic, for
 * tests; one thread.
 */
class BoardMerge<K : Any>(private val holdMs: Long) {
    private class Best(val board: Any, val rssi: Int, val content: Int?, val at: Long)

    private val best = HashMap<K, Best>()

    /** The signal to give [key], heard by [board] at [rssi] with [content] (a hash, null: never the same); null: drop it. */
    fun take(board: Any, key: K, rssi: Int, content: Int?, now: Long): Int? {
        val b = best[key]
        // The best board gone quiet for [holdMs] no longer speaks for it.
        if (b == null || b.board === board || rssi > b.rssi || now - b.at !in 0 until holdMs) {
            best[key] = Best(board, rssi, content, now)
            if (best.size > MAX) best.values.removeAll { now - it.at !in 0 until holdMs }
            return rssi
        }
        return if (content != null && content == b.content && now - b.at < REPEAT_MS) null else b.rssi
    }

    /** [board]'s link ended: the others speak for what it heard. */
    fun forget(board: Any) { best.values.removeAll { it.board === board } }

    private companion object {
        const val REPEAT_MS = 1_000L
        const val MAX = 5_000
    }
}
