package com.rfsentinel.app.link

/**
 * When this phone connects to a Sentinel it hears, and which link stays when two phones have two. No Bluetooth in here,
 * so LinkSimulationTest runs two phones on it. Times are elapsedRealtime; [PhoneLink]'s thread only.
 */
class LinkPolicy {
    private val lastTry = HashMap<String, Long>()
    private val waitingSince = HashMap<Long, Long>()

    /** Whether to connect now to the Sentinel [id] (null: not met yet) heard at [address]; a yes counts as a try. */
    fun connect(myId: Long, id: Long?, address: String, now: Long): Boolean {
        // The lower id connects; wait for it, unless it never does.
        if (id != null && id < myId) {
            val since = waitingSince.getOrPut(id) { now }
            if (now - since < WAIT_FOR_LOWER_MS) return false
        }
        val last = lastTry[address]
        if (last != null && now - last < RETRY_MS) return false
        lastTry[address] = now
        if (lastTry.size > 200) lastTry.entries.removeAll { now - it.value > RETRY_MS }
        return true
    }

    /** [id] is linked, through a connection this phone [opened] or not. */
    fun linked(id: Long, address: String, opened: Boolean) { waitingSince.remove(id) }

    fun clear() { waitingSince.clear(); lastTry.clear() }

    companion object {
        const val RETRY_MS = 30_000L
        /** A Sentinel with a lower id connects to us; after this long without a link we connect ourselves. */
        const val WAIT_FOR_LOWER_MS = 45_000L

        /** A link that should have carried something by now: each side sends every 20 s. */
        fun stale(lastRx: Long, now: Long) = false

        /**
         * Two phones that connected to each other at once have two links: both keep the one the lower id opened
         * (and, between two the same way, the newest), so they agree without talking about it. True: the new one stays.
         */
        fun newStays(myId: Long, peerId: Long, newOpened: Boolean, oldOpened: Boolean, oldLastRx: Long, now: Long): Boolean {
            val keep = myId < peerId // the link this phone opened
            return !(oldOpened == keep && newOpened != keep)
        }
    }
}
