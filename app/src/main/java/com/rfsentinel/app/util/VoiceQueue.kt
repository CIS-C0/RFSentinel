package com.rfsentinel.app.util

/**
 * What to say next, and what to drop (pure; unit-tested). Spoken alerts must
 * be about *now*: a burst of detections shouldn't leave a minute of stale
 * announcements, the same phrase shouldn't repeat back to back, and the most
 * urgent thing (something following you) goes first.
 */
class VoiceQueue(
    private val maxAgeMs: Long = MAX_AGE_MS,
    private val repeatGapMs: Long = REPEAT_GAP_MS
) {
    /**
     * [nav]: a driving direction - never merged into "3 alerts", never dropped as a repeat.
     * [key]: what it is about; the same key isn't said twice in a row (the words themselves unless given).
     */
    data class Item(val text: String, val priority: Int, val time: Long, val nav: Boolean = false, val key: String = text) {
        /** Held back while radio voice played ([radioWait]): it may wait longer than [MAX_AGE_MS] before it's dropped. */
        var radioHeld = false
    }

    companion object {
        const val MAX_AGE_MS = 12_000L
        /** A driving direction is useless once the turn is past: it waits less than an alert does. */
        const val NAV_MAX_AGE_MS = 6_000L
        const val REPEAT_GAP_MS = 30_000L
        /** From this many waiting, they're merged into one announcement. */
        const val MERGE_FROM = 3
        /** Radio voice (SDR) quiet this long: an alert can be said without talking over it. */
        const val RADIO_QUIET_MS = 1_200L
        /** ...but an alert waits for that at most this long after it was queued (a long call isn't talked over). */
        const val RADIO_HOLD_MS = 45_000L

        // Priorities.
        const val FOLLOWING = 4
        /** Driving directions: level with a strong alert (a following alert still goes first). */
        const val NAV = 3
        const val STRONG = 3
        const val PROBABLE = 2
        const val WEAK = 1
    }

    private val waiting = ArrayList<Item>()
    private val lastSaid = HashMap<String, Long>()

    val size get() = waiting.size

    private fun norm(s: String) = s.trim().lowercase()

    /**
     * Queues [text]; false when it's a repeat of something said (or waiting) recently. [key]: the thing it is
     * about, when the same words can be about two things (two patrol cars' routers on one network name).
     */
    fun add(text: String, priority: Int, now: Long, key: String = text): Boolean {
        val k = norm(key)
        if (waiting.any { norm(it.key) == k }) return false
        lastSaid[k]?.let { if (now - it < repeatGapMs) return false }
        waiting += Item(text, priority, now, key = key)
        return true
    }

    /**
     * Queues a driving direction. Unlike an alert it is said again if it comes round again ("Turn
     * left" twice in a minute are two turns); only the same words already waiting are dropped.
     */
    fun addNav(text: String, now: Long): Boolean {
        val key = text.trim().lowercase()
        if (waiting.any { it.nav && it.text.trim().lowercase() == key }) return false
        waiting += Item(text, NAV, now, nav = true)
        return true
    }

    /** True when [priority] should interrupt something of [speaking] priority. */
    fun preempts(priority: Int, speaking: Int) = priority >= FOLLOWING && priority > speaking

    /**
     * The next thing to say, or null: stale items are dropped, the most urgent
     * (then oldest) goes first, and a pile-up becomes one sentence.
     */
    fun next(now: Long): Item? {
        waiting.removeAll { now - it.time > if (it.nav) NAV_MAX_AGE_MS else if (it.radioHeld) maxAgeMs + RADIO_HOLD_MS else maxAgeMs }
        if (waiting.isEmpty()) return null
        // The same words about several things: "Police vehicle router nearby, 2 of them".
        waiting.filter { !it.nav }.groupBy { norm(it.text) }.values.filter { it.size > 1 }.forEach { same ->
            waiting.removeAll(same.toSet())
            same.forEach { lastSaid[norm(it.key)] = now }
            waiting += Item("${same.first().text.trim().trimEnd('.')}, ${same.size} of them", same.maxOf { it.priority },
                same.minOf { it.time }, key = same.first().key)
        }
        val ordered = waiting.sortedWith(compareByDescending<Item> { it.priority }.thenBy { it.time })
        val alerts = ordered.filter { !it.nav }
        val item = if (!ordered.first().nav && alerts.size >= MERGE_FROM && ordered.first().priority < FOLLOWING) {
            // "3 alerts: Axon body camera nearby, Flock camera nearby and Drone overhead"
            // (driving directions waiting stay as they are, said after it.)
            val names = alerts.take(3).map { it.text.trim().trimEnd('.') }
            val more = alerts.size - names.size
            val list = names.dropLast(1).joinToString(", ") + " and " + names.last() +
                (if (more > 0) ", and $more more" else "")
            waiting.removeAll(alerts.toSet())
            Item("${alerts.size} alerts: $list.", alerts.first().priority, now)
                .also { alerts.forEach { o -> lastSaid[norm(o.key)] = now } }
        } else {
            waiting.remove(ordered.first())
            ordered.first()
        }
        if (!item.nav) lastSaid[norm(item.key)] = now
        // Keep the repeat memory small.
        if (lastSaid.size > 64) lastSaid.entries.removeAll { now - it.value > repeatGapMs }
        return item
    }

    /**
     * How long to wait before speaking, radio voice having last played at [radioAt]: until it has been quiet
     * [RADIO_QUIET_MS], at most [RADIO_HOLD_MS] after the oldest waiting item. 0 when something following you or a
     * driving direction is waiting: those don't wait.
     */
    fun radioWait(now: Long, radioAt: Long): Long {
        if (waiting.isEmpty() || waiting.any { it.nav || it.priority >= FOLLOWING }) return 0
        val wait = minOf(radioAt + RADIO_QUIET_MS, waiting.minOf { it.time } + RADIO_HOLD_MS).minus(now).coerceAtLeast(0)
        if (wait > 0) waiting.forEach { it.radioHeld = true }
        return wait
    }

    fun clear() = waiting.clear()
}
