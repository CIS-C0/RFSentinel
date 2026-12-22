package com.rfsentinel.app.link

/**
 * What a board that works without the phone sends to stay live on slow LoRa: a device in full once, then three bytes
 * ("still here", its signal) under a short id ([MeshCodec.shortId]). This remembers the full records and turns those
 * bytes back into devices. PhoneLink's thread only.
 */
class LiveRefs(private val maxPerOrigin: Int = 400, private val keepMs: Long = 30 * 60_000L) {
    private class Known(val device: MeshCodec.Device, val at: Long)
    private class Lru<K, V>(private val max: Int) : LinkedHashMap<K, V>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?) = size > max
    }

    private val byOrigin = Lru<Long, Lru<Int, Known>>(16)

    /** [m] with its short ids as devices; ids whose full record was missed are left out (it comes again within 10 min). */
    fun resolve(m: MeshCodec.Message, now: Long): MeshCodec.Message {
        val known = byOrigin.getOrPut(m.origin) { Lru(maxPerOrigin) }
        for (d in m.devices) known[MeshCodec.shortId(d.mac) ?: continue] = Known(d, now)
        if (m.refs.isEmpty()) return m
        return m.with(m.time, m.devices + m.refs.mapNotNull { r ->
            known[r.id]?.takeIf { now - it.at <= keepMs }?.device?.let { MeshCodec.Device(it.mac, it.source, r.rssi, 0, it.name, it.hits) }
        })
    }

    fun clear() = byOrigin.clear()
}

/**
 * Packets without a time come from a board that has no clock yet. Their age can't be checked, so only a counter above
 * every one seen from that Sentinel is taken: a recorded packet can't be played back. [load] and [save] keep the
 * last counter of such a Sentinel over a restart of the app (saved every [SAVE_EVERY] packets).
 */
class CounterGuard(private val load: (Long) -> Int, private val save: (Long, Int) -> Unit) {
    private val last = HashMap<Long, Int>()
    private val saved = HashMap<Long, Int>()

    /** Takes note of [counter]; false for a packet without a time ([timed] false) that isn't newer than the last. */
    fun ok(origin: Long, counter: Int, timed: Boolean): Boolean {
        val before = last.getOrPut(origin) { load(origin).also { saved[origin] = it } }
        val newer = Integer.compareUnsigned(counter, before) > 0
        if (newer) last[origin] = counter
        if (timed) return true
        if (newer && (saved[origin] == 0 || counter - saved.getValue(origin) >= SAVE_EVERY)) { saved[origin] = counter; save(origin, counter) }
        return newer
    }

    companion object { const val SAVE_EVERY = 16 }
}
