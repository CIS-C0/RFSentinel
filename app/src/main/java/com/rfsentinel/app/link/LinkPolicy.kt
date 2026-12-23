package com.rfsentinel.app.link

/**
 * When this phone connects to a Sentinel it hears, and which link stays when two phones have two. No Bluetooth in here,
 * so LinkSimulationTest runs two phones on it. Times are elapsedRealtime; [PhoneLink]'s thread only.
 */
class LinkPolicy {
    private class Tries(val at: Long, val count: Int)
    private val tries = HashMap<String, Tries>()
    private val waitingSince = HashMap<Long, Long>()
    /** Sentinels whose last link this phone opened, though their id is lower: they may not hear this one. */
    private val opened = HashSet<Long>()

    /** Whether to connect now to the Sentinel [id] (null: not met yet) heard at [address]; a yes counts as a try. */
    fun connect(myId: Long, id: Long?, address: String, now: Long): Boolean {
        // The lower id connects; wait for it, unless it never does.
        if (id != null && id < myId && id !in opened) {
            val since = waitingSince.getOrPut(id) { now }
            if (now - since < WAIT_FOR_LOWER_MS) return false
        }
        // Android often refuses a connection (status 133) and takes the next one: soon again, then less and less.
        val last = tries[address]
        if (last != null && now - last.at < (RETRY_MIN_MS shl (last.count - 1).coerceAtMost(5)).coerceAtMost(RETRY_MAX_MS)) return false
        tries[address] = Tries(now, (last?.count ?: 0) + 1)
        if (tries.size > 200) tries.entries.removeAll { now - it.value.at > RETRY_MAX_MS }
        return true
    }

    /** [id] is linked, through a connection this phone opened ([byMe]) or the other one did. */
    fun linked(id: Long, address: String, byMe: Boolean) {
        waitingSince.remove(id)
        tries.remove(address)
        if (byMe) opened += id else opened -= id
    }

    fun clear() { waitingSince.clear(); tries.clear(); opened.clear() }

    companion object {
        const val RETRY_MIN_MS = 5_000L
        const val RETRY_MAX_MS = 30_000L
        /** A Sentinel with a lower id connects to us; after this long without a link we connect ourselves. */
        const val WAIT_FOR_LOWER_MS = 45_000L
        private const val STALE_MS = 35_000L

        /** A link that should have carried something by now: each side sends at least every 20 s. */
        fun stale(lastRx: Long, now: Long) = now - lastRx > STALE_MS

        /**
         * Two phones that connected to each other at once have two links: both keep the one the lower id opened
         * (and, between two the same way, the newest), so they agree without talking about it. A [stale] one is a phone
         * that restarted: it never beats the new one. True: the new one stays.
         */
        fun newStays(myId: Long, peerId: Long, newByMe: Boolean, oldByMe: Boolean, oldLastRx: Long, now: Long): Boolean {
            val lowerIsMe = myId < peerId
            return stale(oldLastRx, now) || oldByMe != lowerIsMe || newByMe == lowerIsMe
        }
    }
}

/**
 * What this phone sent over Bluetooth in the last [KEEP_MS] and who took it: a Sentinel whose link dropped gets what it
 * missed once it's back. A batch keeps its number, so the receiver drops one that had come through after all.
 */
class LinkBacklog {
    class Entry(val batch: LinkCodec.Batch?, private val packet: ByteArray?, val at: Long, val taken: HashMap<Long, Long> = HashMap()) {
        val bytes: ByteArray by lazy { packet ?: LinkCodec.batch(batch!!) }
    }

    private val entries = ArrayDeque<Entry>()

    /** Keeps a [batch], or the bytes of another message ([packet]). */
    fun add(batch: LinkCodec.Batch?, packet: ByteArray?, now: Long): Entry {
        trim(now)
        return Entry(batch, packet, now).also { entries.addLast(it) }
    }

    /** The link to [peer] ended: what went out after it was last heard ([lastRx]) may not have arrived. */
    fun dropped(peer: Long, lastRx: Long) = entries.forEach { e -> if ((e.taken[peer] ?: 0L) >= lastRx) e.taken.remove(peer) }

    /** What [peer] didn't take, oldest first: each device only in the last batch that has it, aircraft left out (they come again). */
    fun missed(peer: Long, now: Long): List<Entry> {
        trim(now)
        val devices = HashSet<String>()
        return entries.asReversed().filter { peer !in it.taken }.mapNotNull { e ->
            val b = e.batch ?: return@mapNotNull e
            val s = b.sightings.filter { devices.add("${it.kind}|${it.advert.mac}") || it.hits.isNotEmpty() }
            // Its time moves on with the clock: the receiver goes by the ages in it.
            if (s.isEmpty() && b.radios.isEmpty()) null
            else Entry(LinkCodec.Batch(b.origin, b.seq, b.hops, b.time + (now - e.at), b.lat, b.lon, s, b.radios), null, e.at, e.taken)
        }.asReversed()
    }

    fun clear() = entries.clear()

    private fun trim(now: Long) { while (entries.isNotEmpty() && (now - entries.first().at > KEEP_MS || entries.size >= MAX)) entries.removeFirst() }

    companion object {
        const val KEEP_MS = 60_000L
        private const val MAX = 200
    }
}
