package com.rfsentinel.app.link

/**
 * The phones nearby that wait for another one ("Link up a Sentinel" open), for "Join a Sentinel". [D]: what it takes to
 * connect to one. The name only helps to pick a phone, anyone can send any: the 6 digits on both screens are the check.
 * Plain logic, for tests.
 */
class PairList<D> {
    /** [name]: "" from a version that doesn't send one. */
    class Phone<D>(val tag: Int, var device: D, var name: String, var rssi: Int, internal var at: Long)

    private val phones = ArrayList<Phone<D>>()

    /** An advert of the phone [tag] (made up anew each time its owner opens the screen). */
    fun heard(tag: Int, device: D, name: String?, rssi: Int, now: Long) {
        val clean = name.orEmpty().filter { it.isLetterOrDigit() || it in " -_.,'()+&/" || it.isSurrogate() }.trim().take(NAME_MAX)
        val p = phones.firstOrNull { it.tag == tag }
        if (p == null) {
            if (phones.size < MAX) phones += Phone(tag, device, clean, rssi, now)
            return
        }
        p.device = device; p.rssi = rssi; p.at = now
        // A scan result can come without the name (it's in the answer to a scan request).
        if (clean.isNotEmpty()) p.name = clean
    }

    /** Those still heard, in the order they were found: a row never moves under the finger while its phone waits. */
    fun now(now: Long): List<Phone<D>> {
        phones.removeAll { now - it.at > GONE_MS }
        return phones.toList()
    }

    fun find(tag: Int) = phones.firstOrNull { it.tag == tag }

    companion object {
        /** Its owner closed the screen, or it's out of range. */
        const val GONE_MS = 8_000L
        const val MAX = 20
        const val NAME_MAX = 24
    }
}
