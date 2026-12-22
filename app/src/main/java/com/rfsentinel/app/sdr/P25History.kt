package com.rfsentinel.app.sdr

import android.content.Context
import com.rfsentinel.app.util.Prefs
import java.io.File
import java.util.Calendar
import java.util.concurrent.Executors

/**
 * Every P25 call the control channel granted, kept on the phone for [Prefs.p25LogDays] days (Settings › RTL-SDR
 * radio) so talkgroup activity can be looked back on and exported without internet or a RadioReference list.
 * One CSV line per call start, written off the SDR thread. Signalling only: no voice.
 */
object P25History {

    /** One call: [tg] null for a private call to radio [target]. [site] is "system-rfss-site" when the site was heard.
     *  [phase2]: on a TDMA channel (live only, not kept in the file: its voice can't be played or recorded). */
    data class Call(val time: Long, val tg: Int?, val target: Int?, val source: Int?, val channel: Int?, val hz: Long?,
                    val emergency: Boolean, val encrypted: Boolean, val site: String?, val phase2: Boolean = false)

    /** [seconds] of a control channel heard within the minute that starts at [time]: a call count means nothing without it. */
    data class Listened(val time: Long, val site: String, val seconds: Int)

    /** Per talkgroup over the kept days, for the history screen. [byHour]: calls in each hour of the day (0-23).
     *  [system]: the P25 system of its last call. */
    data class Summary(val tg: Int?, val target: Int?, val lastDay: Int, val lastWeek: Int, val all: Int, val lastAt: Long,
                       val radios: Int, val emergency: Boolean, val encrypted: Boolean, val byHour: IntArray, val system: String? = null) {
        /** The hour of the day with the most calls, or null with none. */
        val busiestHour get() = byHour.indices.maxByOrNull { byHour[it] }?.takeIf { byHour[it] > 0 }
    }

    /** A talkgroup of [system] much busier than usual: [recent] calls in the last hour, heard for [minutes], against
     *  [usual], what its sites gave for as long a listen over the [days] before. [new]: never heard before in the kept log. */
    data class Unusual(val tg: Int, val system: String, val recent: Int, val minutes: Int, val usual: Double, val days: Int, val new: Boolean)

    const val HEADER = "time,talkgroup,private_to,radio,channel,frequency_hz,emergency,encrypted,site"
    private const val DAY_MS = 24 * 60 * 60_000L
    private const val HOUR_MS = 60 * 60_000L
    /** A site needs listening on this many days, and for this long in all, before anything on it counts as unusual. */
    const val BASELINE_DAYS = 3
    const val BASELINE_MINUTES = 15
    /** Calls in the last hour below this are never unusual, however quiet the talkgroup usually is. */
    private const val MIN_RECENT = 5
    private const val PRUNE_EVERY_MS = 60 * 60_000L

    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var lastPrune = 0L

    fun file(context: Context) = File(context.filesDir, "p25/calls.csv")
    private fun listenedFile(context: Context) = File(context.filesDir, "p25/listened.csv")
    @Volatile private var lastListenedPrune = 0L

    /** Adds [calls] in the background; trims to the kept days about once an hour. Off (0 days): nothing is kept. */
    fun append(context: Context, calls: List<Call>) {
        if (calls.isEmpty()) return
        val app = context.applicationContext
        io.execute {
            runCatching {
                val days = Prefs.p25LogDays(app)
                val f = file(app)
                if (days <= 0) { f.delete(); listenedFile(app).delete(); return@runCatching }
                f.parentFile?.mkdirs()
                if (!f.exists()) f.writeText(HEADER + "\n")
                f.appendText(calls.joinToString("") { line(it) + "\n" })
                val now = System.currentTimeMillis()
                if (now - lastPrune > PRUNE_EVERY_MS) { lastPrune = now; prune(f, now - days * DAY_MS) }
            }
        }
    }

    /** Every kept call, oldest first. Call off the main thread. */
    fun read(context: Context): List<Call> = file(context).takeIf { it.exists() }?.useLines { lines ->
        lines.drop(1).mapNotNull(::parse).toList()
    }.orEmpty()

    /** Keeps how long the control channels were heard ([heard]), then with [compare] gives the [unusual] talkgroups. Off the main thread. */
    fun check(context: Context, heard: List<Listened>, compare: Boolean, now: Long): List<Unusual> = io.submit(java.util.concurrent.Callable {
        runCatching {
            val f = listenedFile(context)
            f.parentFile?.mkdirs()
            if (heard.isNotEmpty()) f.appendText(heard.joinToString("") { "${it.time},${it.site},${it.seconds}\n" })
            if (now - lastListenedPrune > PRUNE_EVERY_MS && f.exists()) {
                lastListenedPrune = now
                val cutoff = now - Prefs.p25LogDays(context) * DAY_MS
                f.writeText(f.readLines().filter { (it.substringBefore(',').toLongOrNull() ?: 0L) >= cutoff }.joinToString("") { it + "\n" })
            }
            if (!compare || !f.exists()) emptyList() else unusual(read(context), f.readLines().mapNotNull(::parseListened), now)
        }.getOrDefault(emptyList())
    }).get()

    internal fun parseListened(line: String): Listened? {
        val f = line.split(',')
        if (f.size != 3) return null
        return Listened(f[0].toLongOrNull() ?: return null, f[1], f[2].toIntOrNull() ?: return null)
    }

    private fun prune(f: File, cutoff: Long) {
        val kept = f.readLines().drop(1).filter { (it.substringBefore(',').toLongOrNull() ?: 0L) >= cutoff }
        f.writeText((listOf(HEADER) + kept).joinToString("\n", postfix = "\n"))
    }

    internal fun line(c: Call) = listOf(c.time, c.tg ?: "", c.target ?: "", c.source ?: "", c.channel ?: "", c.hz ?: "",
        if (c.emergency) 1 else 0, if (c.encrypted) 1 else 0, c.site.orEmpty()).joinToString(",")

    internal fun parse(line: String): Call? {
        val f = line.split(',')
        if (f.size < 9) return null
        return Call(f[0].toLongOrNull() ?: return null, f[1].toIntOrNull(), f[2].toIntOrNull(), f[3].toIntOrNull(),
            f[4].toIntOrNull(), f[5].toLongOrNull(), f[6] == "1", f[7] == "1", f[8].ifEmpty { null })
    }

    /** A site heard in the last hour, for [recent] s, with [before] s of listening on [days] days to compare with, from [since] on;
     *  [sameHour]: only at this time of day. */
    private class Baseline(val recent: Int, val before: Int, val days: Int, val since: Long, val sameHour: Boolean)

    private fun sameHour(a: Long, b: Long) = (a - b).mod(DAY_MS).let { minOf(it, DAY_MS - it) <= HOUR_MS * 3 / 2 }

    private fun baseline(l: List<Listened>, now: Long): Baseline? {
        val (recent, before) = l.partition { now - it.time < HOUR_MS }
        fun of(b: List<Listened>, same: Boolean): Baseline? {
            val days = b.map { it.time / DAY_MS }.distinct().size; val s = b.sumOf { it.seconds }
            return if (days < BASELINE_DAYS || s < BASELINE_MINUTES * 60) null
                else Baseline(recent.sumOf { it.seconds }, s, days, before.minOf { it.time }, same)
        }
        if (recent.isEmpty()) return null
        // The same time of day when it was heard enough then, any time otherwise.
        return of(before.filter { sameHour(it.time, now) }, true) ?: of(before, false)
    }

    /**
     * Talkgroups at least 3 times (plus 3 calls) busier in the last hour than the days before gave for as long a listen
     * on the same sites: the SDR takes turns and you move, so an hour with no calls was mostly an hour not heard. A site not
     * heard enough before ([BASELINE_DAYS], [BASELINE_MINUTES]) is left out, and so are private calls.
     */
    fun unusual(calls: List<Call>, listened: List<Listened>, now: Long): List<Unusual> {
        val sites = listened.filter { it.time <= now }.groupBy { it.site }.mapNotNull { (s, l) -> baseline(l, now)?.let { s to it } }.toMap()
        if (sites.isEmpty()) return emptyList()
        return calls.filter { it.tg != null && it.site != null && it.time <= now }.groupBy { it.site!!.substringBefore('-') to it.tg!! }.mapNotNull { (k, list) ->
            val near = sites.filterKeys { it.substringBefore('-') == k.first }
            val recent = list.count { it.site in near && now - it.time < HOUR_MS }
            if (recent < MIN_RECENT) return@mapNotNull null
            var usual = 0.0; var most = 0.0
            for ((site, b) in near) {
                val before = list.count { it.site == site && now - it.time >= HOUR_MS && it.time >= b.since && (!b.sameHour || sameHour(it.time, now)) }
                usual += before.toDouble() * b.recent / b.before
                // One call more than was heard: a short baseline without calls doesn't mean none ever.
                most += (before + 1.0) * b.recent / b.before
            }
            if (recent < 3 * most + 3) null
            else Unusual(k.second, k.first, recent, (near.values.sumOf { it.recent } + 59) / 60, usual, near.values.maxOf { it.days },
                list.none { now - it.time >= HOUR_MS })
        }.sortedByDescending { it.recent }
    }

    /** Talkgroups (and private calls) by most recent call, counted over the last day, week and everything kept. */
    fun summarize(calls: List<Call>, now: Long): List<Summary> = calls.groupBy { it.tg to (if (it.tg == null) it.target else null) }
        .map { (k, list) ->
            val hours = IntArray(24)
            val cal = Calendar.getInstance()
            for (c in list) { cal.timeInMillis = c.time; hours[cal.get(Calendar.HOUR_OF_DAY)]++ }
            Summary(k.first, k.second, list.count { now - it.time <= DAY_MS }, list.count { now - it.time <= 7 * DAY_MS }, list.size,
                list.maxOf { it.time }, list.mapNotNull { it.source }.toSet().size, list.any { it.emergency }, list.any { it.encrypted }, hours,
                list.lastOrNull { it.site != null }?.site?.substringBefore('-'))
        }
        .sortedByDescending { it.lastAt }
}
