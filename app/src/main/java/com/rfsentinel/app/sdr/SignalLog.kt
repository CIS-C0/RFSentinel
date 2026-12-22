package com.rfsentinel.app.sdr

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Keeps what the radio waterfall shows (any SDR, ESP32 raw radio) on the phone, for reviewing unknown signals later:
 * every strong burst (where, how wide, how strong, when, where the phone was) plus a coarse full line every 30 s.
 * One JSON line each in files/signals/<day>.jsonl, read over adb with the logs provider. Never leaves the phone.
 */
object SignalLog {
    private const val ABOVE_NOISE_DB = 10f
    private const val SNAPSHOT_MS = 30_000L
    private const val SNAPSHOT_BINS = 128
    private const val DAY_CAP = 20L shl 20
    private const val KEEP_DAYS = 30
    /** The whole folder: oldest days go first past this (background sweeps record all day). */
    private const val TOTAL_CAP = 200L shl 20
    @Volatile private var appContext: Context? = null
    fun init(context: Context) { appContext = context.applicationContext }
    /** A background row ([SdrWaterfall.background]), kept once [init] ran. */
    fun add(row: SdrWaterfall.Row) { appContext?.let { add(it, row) } }
    private val io = Executors.newSingleThreadExecutor { Thread(it, "signal-log").apply { isDaemon = true } }
    private var lastSnapshot = 0L
    private var day = ""

    /** Strong stretches of [s]: start Hz, end Hz, peak dB; with the noise level (median) it was measured against. */
    internal fun bursts(s: SdrWaterfall.Segment): Pair<Float, List<Triple<Long, Long, Float>>> {
        val sorted = s.db.copyOf().also { it.sort() } // the blanks first
        val from = sorted.count { it <= SdrWaterfall.NO_DATA }
        if (sorted.size - from < 8) return 0f to emptyList()
        val noise = sorted[from + (sorted.size - from) / 2]
        val binHz = (s.endHz - s.startHz).toDouble() / (s.db.size - 1).coerceAtLeast(1)
        val out = ArrayList<Triple<Long, Long, Float>>()
        var i = 0
        while (i < s.db.size) {
            if (s.db[i] < noise + ABOVE_NOISE_DB) { i++; continue }
            val start = i; var peak = s.db[i]
            while (i < s.db.size && s.db[i] >= noise + ABOVE_NOISE_DB) { peak = maxOf(peak, s.db[i]); i++ }
            out += Triple(s.startHz + (start * binHz).toLong(), s.startHz + ((i - 1) * binHz).toLong(), peak)
        }
        return noise to out
    }

    fun add(context: Context, row: SdrWaterfall.Row) {
        val fix = com.rfsentinel.app.service.ScanForegroundService.lastFix
        val dir = File(context.filesDir, "signals")
        io.execute {
            runCatching {
                val now = row.at
                val where = fix?.let { ",\"lat\":%.6f,\"lon\":%.6f,\"acc\":%.0f".format(Locale.US, it.latitude, it.longitude, it.accuracy) } ?: ""
                val lines = StringBuilder()
                for (s in row.segments) {
                    val (noise, b) = bursts(s)
                    if (b.isEmpty()) continue
                    lines.append("{\"t\":$now$where,\"band\":\"${s.band.orEmpty().replace("\"", "")}\",\"noise\":%.0f,\"b\":[".format(Locale.US, noise))
                    b.joinTo(lines, ",") { "[${it.first},${it.second},%.0f]".format(Locale.US, it.third) }
                    lines.append("]}\n")
                }
                if (now - lastSnapshot >= SNAPSHOT_MS && row.segments.isNotEmpty()) {
                    lastSnapshot = now
                    lines.append("{\"t\":$now$where,\"snap\":[")
                    row.segments.joinTo(lines, ",") { s ->
                        val step = maxOf(1, s.db.size / SNAPSHOT_BINS)
                        val db = (s.db.indices step step).map { i -> (i until minOf(i + step, s.db.size)).maxOf { s.db[it] }.toInt() }
                        "{\"s\":${s.startHz},\"e\":${s.endHz},\"db\":$db}"
                    }
                    lines.append("]}\n")
                }
                if (lines.isEmpty()) return@runCatching
                val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now))
                if (today != day) {
                    day = today
                    dir.mkdirs()
                    val cut = System.currentTimeMillis() - KEEP_DAYS * 86_400_000L
                    dir.listFiles()?.filter { it.lastModified() < cut }?.forEach { it.delete() }
                    var total = dir.listFiles()?.sumOf { it.length() } ?: 0L
                    for (old in dir.listFiles()?.sortedBy { it.name }.orEmpty()) {
                        if (total <= TOTAL_CAP) break
                        total -= old.length(); old.delete()
                    }
                }
                val f = File(dir, "$today.jsonl")
                if (f.length() < DAY_CAP) f.appendText(lines.toString())
            }
        }
    }
}
