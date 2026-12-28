package com.rfsentinel.app.link

import kotlin.math.abs

/**
 * One alert that isn't about a device in the list, for the linked Sentinels ([MeshCodec.sealAir]). [text]: the name
 * without its frequency. [hz]: 0 when there's none. [strength]: dB above the noise, or a radar detector's 0 to 8.
 */
class AirNote(val kind: Int, val sub: Int, val strength: Int, val confidence: Int, val hz: Long, val text: String) {
    val name get() = NAMES.getOrElse(kind) { "other" }

    /** The same thing heard by another Sentinel, or come another way. */
    fun same(o: AirNote) = kind == o.kind && when {
        kind == RADIO -> abs(hz - o.hz) < 6_000 // half a channel
        kind == DETECTOR && hz != 0L && o.hz != 0L -> text == o.text && abs(hz - o.hz) <= 10_000_000L
        else -> text == o.text
    }

    companion object {
        const val HZ_STEP = 100L
        /** An SDR transmission. [sub]: [com.rfsentinel.app.sdr.RadioWatch.Kind]'s place, with [TDMA] and [TARGET]. */
        const val RADIO = 1
        /** A call on the Uniden scanner. */
        const val SCANNER = 2
        /** A call on a watched P25 talkgroup. */
        const val TALKGROUP = 3
        /** A radar detector's signal; [text] is its band. */
        const val DETECTOR = 4
        /** Signs of a fake cell tower, of satellite jamming, of an attack over WiFi or Bluetooth. */
        const val CELL = 5
        const val GNSS = 6
        const val ATTACK = 7
        const val TDMA = 0x80
        /** [text] names a watched frequency, not a band. */
        const val TARGET = 0x40
        private val NAMES = listOf("other", "radio", "scanner", "talkgroup", "radar detector", "cell", "satellites", "attack")
        /** One heard longer ago isn't news. */
        const val KEEP_MS = 2 * 60_000L
    }
}

/** Alerts already told, by this phone or by another Sentinel: heard by two of the group, or come two ways, one counts once. */
class AirOnce {
    private val taken = ArrayList<Pair<AirNote, Long>>()

    /** False when the same one was told in the last [AirNote.KEEP_MS]. [quiet]: only logged, so one that comes another way can still alert. */
    @Synchronized
    fun first(n: AirNote, now: Long, quiet: Boolean = false): Boolean {
        taken.removeAll { now - it.second !in 0..AirNote.KEEP_MS }
        if (taken.any { it.first.same(n) }) return false
        if (quiet) return true
        taken += n to now
        if (taken.size > 300) taken.removeAt(0)
        return true
    }
}
