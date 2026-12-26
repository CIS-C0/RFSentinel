package com.rfsentinel.app.sdr

import android.content.Context
import com.rfsentinel.app.util.HwLog
import com.rfsentinel.app.util.HwLogs
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.log10

/**
 * Settings › Log everything the RTL-SDR hears: raw I/Q kept to build and test decoders with, followed signals and those
 * nothing here could name. "iq_<date>_<Hz>hz_<kind>.wav" ([P25Record.Baseband]) and beside it a .json in SigMF's words: how it
 * was received and what the decoders made of it, never where. Written on its own thread, so the receive loop never waits.
 */
object IqCapture {
    const val DIR = "sdrraw"
    /** Everything in [DIR] together, recordings of older versions and of the USB WiFi adapter counted. */
    const val BUDGET = 200L * 1024 * 1024
    /** Kept of one kind of signal on one channel: a busy channel must not push the rare ones out. */
    const val PER_CHANNEL = 6
    /** Nothing is saved with less than this free on the phone. */
    private const val MIN_FREE = 500L * 1024 * 1024
    /** One capture holds at most this many samples (4 bytes each), about 30 s of a 48 kHz channel. */
    private const val MAX_SAMPLES = 1_500_000

    /** How the receiver was set: [gainDb] as asked of the tuner, [ppm] the crystal's correction in use. */
    class Radio(val label: String, val sampleRate: Int, val gainDb: Double, val ppm: Double)

    /** One capture: [time] is its first sample's, the signal at 0 Hz; [trigger] why it was kept, [triggerAt] at which sample. */
    class Shot(val iq: P25Record.Baseband, val hz: Long, val time: Long, val kind: String, val trigger: String,
               val decoders: String, val radio: Radio, val triggerAt: Int = 0)

    private val writer = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(4)) { r ->
        Thread({ android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "iq-capture").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }
    @Volatile private var dropped = 0

    /** Hands [s] to the writer thread; dropped, and logged, when it is four captures behind. */
    fun save(context: Context, s: Shot) {
        try { writer.execute { write(context.filesDir, s) } }
        catch (_: RejectedExecutionException) { log(s, "raw I/Q dropped, the phone's storage is too slow (${++dropped} so far)") }
    }

    private fun write(filesDir: File, s: Shot) {
        if (filesDir.usableSpace < MIN_FREE) { log(s, "raw I/Q not saved: under ${MIN_FREE shr 20} MB free on this phone"); return }
        runCatching {
            val dir = File(filesDir, DIR)
            val f = store(dir, s)
            val gone = prune(dir)
            log(s, "raw I/Q saved (${s.kind}, %.1f s at %d Hz, %d KB)".format(java.util.Locale.US, s.iq.samples.toDouble() / s.iq.rate, s.iq.rate, f.length() / 1024) +
                if (gone > 0) ", $gone older removed" else "")
        }.onFailure { log(s, "raw I/Q not saved - ${HwLog.describe(it)}") }
    }

    private fun log(s: Shot, text: String) = HwLogs.sdr.log("${s.radio.label}: $text")

    /** The recording and its sidecar in [dir]; a recording only shows up there whole. */
    internal fun store(dir: File, s: Shot): File {
        dir.mkdirs()
        var at = s.time
        while (File(dir, name(at, s)).exists()) at += 1000 // two in one second
        val f = File(dir, name(at, s))
        val wav = s.iq.wav()
        val part = File(dir, "writing.part")
        try {
            part.writeBytes(wav)
            sidecar(f).writeText(meta(s, wav).toString(1))
            if (!part.renameTo(f)) throw java.io.IOException("couldn't rename the recording")
        } catch (e: Throwable) { part.delete(); sidecar(f).delete(); throw e }
        return f
    }

    private fun name(time: Long, s: Shot) = "iq_${P25Record.stamp(time)}_${s.hz}hz_${s.kind}.wav"
    fun sidecar(f: File) = File(f.parentFile, f.nameWithoutExtension + ".json")

    /** What to know of a recording without playing it: SigMF's own keys, and "rfs:" ones for the rest. Never a position. */
    internal fun meta(s: Shot, wav: ByteArray): JSONObject {
        val o = sigmf("ci16_le", s.iq.rate, s.hz, s.time, s.radio.label, s.trigger)
        o.getJSONArray("captures").getJSONObject(0).put("core:header_bytes", 44)
        o.getJSONArray("annotations").put(JSONObject().put("core:sample_start", s.triggerAt).put("core:label", s.kind).put("core:comment", s.decoders))
        val g = o.getJSONObject("global").put("rfs:device_rate", s.radio.sampleRate).put("rfs:gain_db", s.radio.gainDb).put("rfs:ppm", s.radio.ppm)
        levels(wav, s.iq.rate)?.let { l ->
            for ((k, v) in listOf("start", "quiet", "median", "loudest").zip(l)) g.put("rfs:level_${k}_dbfs", Math.round(v * 10) / 10.0)
        }
        return o
    }

    /** The part every recording's sidecar shares ([datatype] in SigMF's names where it has one). */
    fun sigmf(datatype: String, rate: Int, hz: Long, time: Long, radio: String, trigger: String): JSONObject = JSONObject()
        .put("global", JSONObject().put("core:version", "1.0.0").put("core:datatype", datatype).put("core:sample_rate", rate).put("core:hw", radio)
            .put("core:recorder", "RF Sentinel ${com.rfsentinel.app.BuildConfig.VERSION_NAME}").put("core:description", trigger))
        .put("captures", JSONArray().put(JSONObject().put("core:sample_start", 0).put("core:frequency", hz)
            .put("core:datetime", java.time.Instant.ofEpochMilli(time).toString())))
        .put("annotations", JSONArray())

    /** Level in dB under full scale, 20 ms at a time: the first, the 5th percentile, the middle, the loudest. A start as loud as the middle missed the signal's beginning. */
    internal fun levels(wav: ByteArray, rate: Int): List<Double>? {
        val b = java.nio.ByteBuffer.wrap(wav).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val block = rate / 50
        val db = (0 until (wav.size - 44) / 4 / block).map { n ->
            var p = 0.0
            for (k in 0 until 2 * block) { val v = b.getShort(44 + 4 * n * block + 2 * k) / 32768.0; p += v * v }
            10 * log10((p / block).coerceAtLeast(1e-10))
        }
        if (db.isEmpty()) return null
        val sorted = db.sorted()
        return listOf(db.first(), sorted[sorted.size / 20], sorted[sorted.size / 2], sorted.last())
    }

    private fun prune(dir: File): Int {
        val files = dir.listFiles().orEmpty()
        val gone = toDrop(files.associate { it.name to it.length() })
        for (n in gone) { val f = File(dir, n); f.delete(); sidecar(f).delete() }
        return gone.size
    }

    /**
     * Which of [files] (name to bytes) go: past [perChannel] of one kind on one channel, the oldest; then, over [budget], from the
     * kind that takes the most space, its fullest channel's oldest. Only names this version writes: older recordings stay.
     */
    internal fun toDrop(files: Map<String, Long>, perChannel: Int = PER_CHANNEL, budget: Long = BUDGET): List<String> {
        class Kept(val name: String, val kind: String, val channel: Long)
        val mine = files.keys.sortedDescending().mapNotNull { n ->
            NAME.matchEntire(n)?.let { m -> Kept(n, m.groupValues[2], Math.round(m.groupValues[1].toLong() / 12_500.0)) }
        }
        val out = mine.groupBy { it.kind to it.channel }.values.flatMap { it.drop(perChannel) }.toMutableList()
        val left = (mine - out.toSet()).toMutableList()
        var total = files.values.sum() - out.sumOf { files.getValue(it.name) }
        while (total > budget && left.size > 1) {
            val kind = left.groupBy { it.kind }.values.maxBy { k -> k.sumOf { files.getValue(it.name) } }
            // Newest first in each: the last is the oldest.
            val old = kind.groupBy { it.channel }.values.sortedBy { it.last().name }.maxBy { it.size }.last()
            left -= old; out += old; total -= files.getValue(old.name)
        }
        return out.map { it.name }
    }
    private val NAME = Regex("""iq_\d{8}_\d{6}_(\d+)hz_([a-z0-9]+)\.wav""")

    private val lastAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** True, and noted, when [what] wasn't captured in the last [gapMs]: captures cost the scans time. */
    fun due(what: String, gapMs: Long, now: Long = System.currentTimeMillis()): Boolean {
        if (now - (lastAt[what] ?: Long.MIN_VALUE / 2) < gapMs) return false
        lastAt[what] = now
        return true
    }

    /** How wide the signal [offsetHz] from the centre of [psd] is, in Hz: out from its peak to where it sinks into the noise. */
    internal fun widthHz(psd: FloatArray, sampleRate: Int, offsetHz: Long): Int {
        val bin = sampleRate.toDouble() / psd.size
        val floor = RadioWatch.noiseDb(psd) + 6
        val at = (psd.size / 2 + offsetHz / bin).toInt().coerceIn(0, psd.size - 1)
        // Two bins under the floor in a row end it, not one: a spectrum this short is ragged.
        fun edge(step: Int): Int {
            var last = at; var k = at; var under = 0
            while (k in psd.indices && under < 2) { if (psd[k] > floor) { last = k; under = 0 } else under++; k += step }
            return last
        }
        return ((edge(1) - edge(-1) + 1) * bin).toInt()
    }
    /** The rate to keep a signal [widthHz] wide at: room around it for the receiver's own error, 48 kHz at least. */
    internal fun rateFor(widthHz: Int) = maxOf(P25Record.RATE, (2.5 * widthHz).toInt())

    /**
     * A receive loop's capture with the moment before it: [feed] it every read, [trigger] it when something shows. The last
     * [preS] seconds are always in memory as the dongle sent them (a copy, no maths), so the signal's start is in the recording.
     * [seconds] after the trigger, or on [close], [done] gets the capture, its trigger's sample and the time of its first sample.
     */
    class Tap(private val offsetHz: Long, private val sampleRate: Int, private val rate: Int, private val seconds: Double, preS: Double = 0.3,
              private val done: (iq: P25Record.Baseband, triggerAt: Int, startedAt: Long) -> Unit) : AutoCloseable {
        private val ring = ByteArray((preS * sampleRate).toInt().coerceAtLeast(1) * 2)
        private var at = 0; private var held = 0
        private var rec: P25Record.Baseband? = null
        private var pre = 0; private var started = 0L; private var until = 0
        val recording get() = rec != null

        /** The read just made: [n] bytes of [buf]. */
        fun feed(buf: ByteArray, n: Int) {
            rec?.let { r -> r.feed(buf, n / 2); if (r.samples >= until) close(); return }
            var from = maxOf(0, n - ring.size)
            while (from < n) {
                val c = minOf(n - from, ring.size - at)
                System.arraycopy(buf, from, ring, at, c)
                from += c; at = (at + c) % ring.size; held = minOf(ring.size, held + c)
            }
        }

        /** Starts a capture; false when one is running. */
        fun trigger(now: Long = System.currentTimeMillis()): Boolean {
            if (rec != null) return false
            val r = P25Record.Baseband(offsetHz, sampleRate, rate)
            val old = ByteArray(held)
            val from = (at - held + ring.size) % ring.size
            val c = minOf(held, ring.size - from)
            System.arraycopy(ring, from, old, 0, c); System.arraycopy(ring, 0, old, c, held - c)
            r.feed(old, held / 2)
            started = now - held / 2 * 1000L / sampleRate
            pre = r.samples; until = minOf(MAX_SAMPLES, pre + (seconds * r.rate).toInt())
            at = 0; held = 0
            rec = r
            return true
        }

        override fun close() { val r = rec ?: return; rec = null; done(r, pre, started) }
    }
}
