package com.rfsentinel.app.esp

/**
 * Who connects next when several boards are used: one at a time, so the phone's Bluetooth keeps air time for the headset
 * and the car, the ones that answer before the ones that keep failing, and each failure waits longer. Plain logic, for
 * tests; [now] is a clock that only goes forward.
 */
class LinkTurns {
    private class Turn(var due: Long, var fails: Int = 0, var upAt: Long = NONE)

    private val turns = LinkedHashMap<String, Turn>()
    /** The board connecting now, or null. */
    var holder: String? = null; private set
    private var freeAt = NONE

    fun add(id: String, now: Long) { turns.getOrPut(id) { Turn(now) } }

    fun remove(id: String, now: Long) { turns.remove(id); release(id, now) }

    /** The next board to connect, which then holds the turn until [connected], [failed], [later] or [remove]; null: none may now. */
    fun next(now: Long): String? {
        if (holder != null || wait(now) != 0L) return null
        holder = waiting().filter { it.value.due <= now }.minWithOrNull(compareBy({ it.value.fails }, { it.value.due }))?.key
        return holder
    }

    /** How long until a board may connect; null while one is at it (its end says when to look again) or none waits. */
    fun wait(now: Long): Long? {
        if (holder != null) return null
        val due = waiting().minOfOrNull { it.value.due } ?: return null
        return maxOf(due - now, freeAt - now, 0L)
    }

    /** Someone else would connect if [id] gave its turn up. */
    fun othersDue(id: String, now: Long) = waiting().any { it.key != id && it.value.due <= now }

    fun connected(id: String, now: Long) { turns[id]?.upAt = now; release(id, now) }

    /** The attempt failed or the link dropped; how long until its next one. */
    fun failed(id: String, now: Long): Long {
        val t = turns[id] ?: return 0L
        // A link that held was fine: only one that drops again at once counts on.
        t.fails = if (t.upAt != NONE && now - t.upAt >= STEADY_MS) 1 else t.fails + 1
        t.upAt = NONE
        val wait = delay(t.fails)
        t.due = now + wait
        release(id, now)
        return wait
    }

    /** Not its fault (Bluetooth off, not paired yet): again in [ms], no longer each time. */
    fun later(id: String, now: Long, ms: Long) { turns[id]?.let { it.due = now + ms; it.upAt = NONE }; release(id, now) }

    private fun waiting() = turns.entries.filter { it.value.upAt == NONE && it.key != holder }

    private fun release(id: String, now: Long) { if (holder == id) { holder = null; freeAt = now + GAP_MS } }

    companion object {
        private const val NONE = Long.MIN_VALUE / 2
        /** Between two attempts, for the phone's other Bluetooth links. */
        const val GAP_MS = 1_000L
        const val STEADY_MS = 30_000L

        /** After [fails] failures in a row: soon twice (someone may be waiting), then 10 s doubling up to a minute. */
        fun delay(fails: Int): Long = if (fails <= 2) 2_000L else minOf(10_000L shl minOf(fails - 3, 3), 60_000L)
    }
}
