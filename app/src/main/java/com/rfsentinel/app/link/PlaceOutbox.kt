package com.rfsentinel.app.link

/** Watch this place's reports waiting to go. [urgent][NoteOutbox.urgent] ones: a device back or moving. */
class PlaceOutbox : NoteOutbox<MeshCodec.PlaceNote>(KEEP_MS, { MeshCodec.size(it) }) {
    companion object {
        const val BLUETOOTH = 0
        const val MESH = 1
        const val NET = 2
        const val KEEP_MS = 10 * 60_000L
    }
}

/**
 * Reports waiting to go to the linked Sentinels: each way ([PlaceOutbox.BLUETOOTH], MESH, NET) sends each report once,
 * oldest first, while it's fresh ([keepMs]). Urgent ones don't wait the mesh's turn. [size]: the bytes one takes, null when it can't go.
 */
open class NoteOutbox<T>(private val keepMs: Long, private val size: (T) -> Int?) {
    private inner class Entry(val note: T, val at: Long, val urgent: Boolean) {
        val sent = BooleanArray(3)
    }

    private val entries = ArrayList<Entry>()

    /** [skip]: a way it doesn't need. */
    @Synchronized
    fun add(note: T, urgent: Boolean, now: Long, skip: Int? = null) {
        if (size(note) == null) return
        entries += Entry(note, now, urgent).also { e -> skip?.let { e.sent[it] = true } }
        trim(now)
    }

    @Synchronized
    fun waiting(way: Int, now: Long) = entries.any { !it.sent[way] && now - it.at <= keepMs }

    @Synchronized
    fun urgent(way: Int, now: Long) = entries.any { !it.sent[way] && it.urgent && now - it.at <= keepMs }

    /** The reports not sent [way] yet that fit [room] bytes, oldest first; they count as sent. */
    @Synchronized
    fun take(way: Int, room: Int, now: Long): List<T> {
        trim(now)
        val out = ArrayList<T>()
        var left = room
        for (e in entries) {
            if (e.sent[way]) continue
            val bytes = size(e.note) ?: continue
            if (bytes > left) break
            out += e.note
            left -= bytes
            e.sent[way] = true
        }
        return out
    }

    private fun trim(now: Long) {
        entries.removeAll { now - it.at > keepMs || it.sent.all { s -> s } }
        while (entries.size > MAX) entries.removeAt(0)
    }

    companion object {
        const val MAX = 64
    }
}

/**
 * Watch this place reports already taken from another Sentinel: the same one comes again in another packet on every
 * other way of linking, and must not be logged and alerted twice.
 */
class PlaceOnce {
    private data class Key(val origin: Long, val kind: Int, val mac: String?, val value: Int, val text: String?)
    private val taken = LinkedHashMap<Key, Pair<PhoneLink.Path, Long>>()

    /**
     * False when this report came by another way in the last [PlaceOutbox.KEEP_MS]; again by the same way it's a new one,
     * unless it comes right after: its Sentinel's own packet, and one a phone passed on.
     */
    fun first(origin: Long, n: MeshCodec.PlaceNote, path: PhoneLink.Path, now: Long): Boolean {
        val key = Key(origin, n.kind, n.mac, n.value, n.text)
        val before = taken[key]
        if (before != null && now - before.second <= (if (before.first != path) PlaceOutbox.KEEP_MS else SAME_WAY_MS)) return false
        taken.remove(key)
        taken[key] = path to now
        if (taken.size > 256) taken.remove(taken.keys.first())
        return true
    }

    private companion object { const val SAME_WAY_MS = 60_000L }
}
