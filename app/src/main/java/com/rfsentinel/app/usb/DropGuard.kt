package com.rfsentinel.app.usb

import android.content.Context
import android.hardware.usb.UsbDevice

/**
 * Channels an adapter falls off USB on. An ALFA AWUS036AXML on a phone's hub dropped off the bus every time it reached
 * one 6 GHz channel near the end of its first hop round: 52 s after every start, 400 times in three weeks, each start going straight back to it. So the channel tuned to when the adapter goes is remembered, and
 * after two drops on the same one it is left out for a month. A drop that took
 * other USB devices with it (the car, the hub or the cable) counts only when the one before it was on the same channel. 2.4 GHz channels are never left out.
 */
internal class DropGuard {
    private class Hop(val band: Int, val channel: Int, val at: Long)
    private var last: Hop? = null
    private var before: Hop? = null
    private var heardAt = 0L

    /** The adapter took the command to tune to [channel] in [band] (0 = 2.4, 1 = 5, 2 = 6 GHz). */
    fun hop(band: Int, channel: Int, at: Long) { before = last; last = Hop(band, channel, at) }
    /** Something arrived from the adapter. */
    fun heard(at: Long) { heardAt = at }

    /** The adapter is off the bus: the 5 or 6 GHz channel it was on, or had left less than [JUST_LEFT_MS] before; null: neither. */
    fun dropped(): Pair<Int, Int>? {
        val l = last ?: return null
        // Silent for long before it went: a hang or a pulled plug, not the channel.
        if (heardAt < l.at - JUST_LEFT_MS) return null
        if (l.band != 0) return l.band to l.channel
        val b = before ?: return null
        return (b.band to b.channel).takeIf { b.band != 0 && heardAt - l.at < JUST_LEFT_MS }
    }

    /** Drops on one channel: how many, and the last one. */
    internal data class Strike(val count: Int, val at: Long)

    companion object {
        private const val JUST_LEFT_MS = 400L
        private const val KEEP_MS = 30 * 24 * 60 * 60_000L

        private fun sp(c: Context) = c.getSharedPreferences("usb_drops", Context.MODE_PRIVATE)
        /** Up to 2.62 a car cutting the power counted against the channel too: those counts start over. */
        private const val STRIKES = "v2 "
        private fun id(d: UsbDevice) = "%04x:%04x".format(d.vendorId, d.productId)

        internal fun parse(s: String?): Map<Pair<Int, Int>, Strike> = s.orEmpty().split(';').mapNotNull { e ->
            val p = e.split(',').mapNotNull { it.toLongOrNull() }
            if (p.size != 4) null else (p[0].toInt() to p[1].toInt()) to Strike(p[2].toInt(), p[3])
        }.toMap()
        internal fun format(m: Map<Pair<Int, Int>, Strike>) = m.entries.joinToString(";") { (c, s) -> "${c.first},${c.second},${s.count},${s.at}" }

        /** [strikes] with one more on [channel]; those older than [KEEP_MS] are forgotten, so a better cable or hub gets its channels back. */
        internal fun add(strikes: Map<Pair<Int, Int>, Strike>, channel: Pair<Int, Int>, now: Long): Map<Pair<Int, Int>, Strike> {
            val kept = strikes.filterValues { now - it.at < KEEP_MS }
            return kept + (channel to Strike((kept[channel]?.count ?: 0) + 1, now))
        }
        /** Two drops leave a channel out. */
        internal fun skipped(strikes: Map<Pair<Int, Int>, Strike>, now: Long): Set<Pair<Int, Int>> =
            strikes.filterValues { now - it.at < KEEP_MS && it.count >= 2 }.keys

        /** The last drop: whose, on which channel, when. It counts once the adapter is back within [BACK_MS]. */
        @Volatile private var pending: Triple<String, Pair<Int, Int>, Long>? = null
        /** An adapter that lost power is back within a second; a hand pulling the plug takes longer, and says nothing about the channel. */
        internal fun byItself(droppedAt: Long, now: Long) = now - droppedAt in 0..BACK_MS
        private const val BACK_MS = 10_000L

        /** The adapter went off the bus on [channel]. */
        fun note(d: UsbDevice, channel: Pair<Int, Int>) { pendingPath = d.deviceName; pending = Triple(id(d), channel, System.currentTimeMillis()) }

        /** Every USB device that went off the bus lately, by path: when. */
        private val left = java.util.concurrent.ConcurrentHashMap<String, Long>()
        fun left(d: UsbDevice) {
            val now = System.currentTimeMillis()
            left.values.removeAll { now - it > BACK_MS }
            left[d.deviceName] = now
        }
        /** Another device went within a moment of the one on [path] at [at]. */
        internal fun together(path: String, at: Long, left: Map<String, Long>) =
            left.any { (p, t) -> p != path && kotlin.math.abs(t - at) < TOGETHER_MS }
        private const val TOGETHER_MS = 3_000L
        private var pendingPath = ""
        /** The channel of the last drop shared with other devices: a channel drawing too much for the hub comes up twice in a row. */
        private var lastShared: Pair<Int, Int>? = null

        /** It starts again: counts the drop it comes back from, then says which channels to leave out. */
        fun starting(c: Context, d: UsbDevice): Set<Pair<Int, Int>> {
            pending?.let { (who, channel, at) ->
                if (who == id(d)) {
                    pending = null
                    val shared = together(pendingPath, at, left)
                    if (byItself(at, System.currentTimeMillis()) && (!shared || channel == lastShared)) strike(c, d, channel)
                    else if (shared) UsbWifi.log("${id(d)}: other USB devices went with it - not blaming ${names(setOf(channel))}")
                    if (shared) lastShared = channel
                }
            }
            return skipped(c, d)
        }

        private fun skipped(c: Context, d: UsbDevice): Set<Pair<Int, Int>> = skipped(parse(sp(c).getString(STRIKES + id(d), null)), System.currentTimeMillis())

        private fun strike(c: Context, d: UsbDevice, channel: Pair<Int, Int>) {
            val now = System.currentTimeMillis()
            val all = add(parse(sp(c).getString(STRIKES + id(d), null)), channel, now)
            sp(c).edit().remove(id(d)).putString(STRIKES + id(d), format(all)).apply()
            UsbWifi.log("${id(d)}: off the USB bus while on ${names(setOf(channel))} (${all[channel]?.count}x)" +
                if (channel in skipped(all, now)) " - leaving that channel out from now on" else "")
        }

        /** A raw capture hung the adapter until it was unplugged: when, and how many times so far. */
        fun rawHung(c: Context) = sp(c).edit().putLong("raw_hung", System.currentTimeMillis()).putInt("raw_hangs", rawHangs(c) + 1).apply()
        fun rawHungAt(c: Context) = sp(c).getLong("raw_hung", 0L)
        fun rawHangs(c: Context) = sp(c).getInt("raw_hangs", 0)
        /**
         * On Auto, raw captures rest after one hung the adapter: a week, then a month from the second time on. A day was too
         * short: it ended just before the next morning's drive, which hung again. Someone who chose raw signals keeps them.
         */
        internal fun rawRests(mode: com.rfsentinel.app.util.Prefs.WifiRaw, hungAt: Long, hangs: Int, now: Long) =
            mode == com.rfsentinel.app.util.Prefs.WifiRaw.AUTO && hungAt > 0 && now - hungAt in 0..rawRestMs(hangs)
        internal fun rawRestMs(hangs: Int) = (if (hangs >= 2) 30 else 7) * 24 * 60 * 60_000L

        fun names(channels: Set<Pair<Int, Int>>) = channels.sortedWith(compareBy({ it.first }, { it.second }))
            .joinToString { "${listOf("2.4", "5", "6")[it.first]} GHz ch ${it.second}" }
    }
}
