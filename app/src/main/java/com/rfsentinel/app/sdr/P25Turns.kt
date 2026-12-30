package com.rfsentinel.app.sdr

/**
 * Settings › P25 › Several systems in turn: which systems were heard here, on which control channel, and when it is time
 * to leave one for the next. Told apart by system ID; in memory only. Pure: unit-tested.
 */
internal class P25Turns {
    private class Heard(val lock: P25Hunt.Lock, val channels: List<Long>, val at: Long)

    private val systems = HashMap<Int, Heard>()
    private var current: Int? = null
    private var since = 0L
    private var scannedAt: Long? = null

    /** On a control channel from [now] on; which system it is comes with [heard]. */
    @Synchronized fun start(now: Long) { current = null; since = now }

    /** The control channel [lock] is [system]'s, which also announces [channels] (its others and its neighbours'). */
    @Synchronized fun heard(system: Int, lock: P25Hunt.Lock, channels: List<Long>, now: Long) {
        // Its earlier channels stay known: another site of the same system isn't another system.
        val before = systems[system]?.let { it.channels + it.lock.hz }.orEmpty()
        systems[system] = Heard(lock, (channels + before).distinct().take(MAX_CHANNELS), now)
        current = system
    }

    /** [turnMs] on this system are over, and there is another to go to or a search for one to do. 0: turns are off. */
    @Synchronized fun due(now: Long, turnMs: Long) = turnMs > 0 && now - since >= turnMs && (scanDue(now) || systems.keys.any { it != current })

    /** No other system answered: this one goes on for another turn. */
    @Synchronized fun stay(now: Long) { since = now }

    /** The other systems' control channels, the one heard longest ago first. */
    @Synchronized fun others(): List<P25Hunt.Lock> = systems.filterKeys { it != current }.values.sortedBy { it.at }.map { it.lock }

    /** [lock] was silent: its system is dropped until a search finds it again. */
    @Synchronized fun lost(lock: P25Hunt.Lock) { systems.values.removeIf { it.lock == lock } }

    /** Every channel of the systems known, for a search to pass over. */
    @Synchronized fun channels(): List<Long> = systems.values.flatMap { it.channels + it.lock.hz }

    @Synchronized fun scanDue(now: Long) = scannedAt.let { it == null || now - it >= SCAN_GAP_MS }
    @Synchronized fun scanned(now: Long) { scannedAt = now }

    @Synchronized fun clear() { systems.clear(); current = null; since = 0; scannedAt = null }

    companion object {
        /** A search for more systems takes the SDR away for tens of seconds: this often at most. */
        const val SCAN_GAP_MS = 15 * 60_000L
        private const val MAX_CHANNELS = 64
    }
}
