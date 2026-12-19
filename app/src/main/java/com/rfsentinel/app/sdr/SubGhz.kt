package com.rfsentinel.app.sdr

/**
 * Remotes, key fobs and sensors on 315 / 433.92 MHz, like a Flipper Zero's Sub-GHz reader: on-off keyed pulse trains
 * ([Pulses]) decoded by pulse width. Pure (no Android). Every decoder needs a check (a checksum, or the same frame
 * twice in one press: they all repeat theirs), so noise doesn't become remotes.
 *
 * - Fixed-code remotes (PT2262 / EV1527 "Princeton", CAME, Nice FLO, Holtek...): pulse-width rows of 12-64 bits.
 * - KeeLoq key fobs and garage remotes: 66 bits, the first 32 encrypted (new every press), then the 28-bit serial
 *   number that never changes: that's what follows a car around.
 * - Weather sensors: Acurite 592TXR (checksum), Nexus-compatible (Nexus, Rubicson, Sencor... fixed bits).
 * Protocol layouts follow rtl_433 and Microchip's HCS301 datasheet (facts, not code).
 */
object SubGhz {

    /** Collects on/off runs of one burst of pulses (µs) from per-sample on/off at [rateHz]; [onTrain] gets each finished train. */
    class Pulses(rateHz: Int, private val onTrain: (IntArray, IntArray) -> Unit) {
        private val us = 1e6 / rateHz
        private val endSamples = (END_GAP_US / us).toInt()
        private val highs = IntArray(MAX_PULSES); private val lows = IntArray(MAX_PULSES)
        private var n = 0; private var run = 0; private var on = false; private var active = false

        fun sample(level: Boolean) {
            if (!active) { if (!level) return; active = true; on = true; run = 0; n = 0 }
            if (level == on) {
                run++
                if (!on && run >= endSamples) { if (n < MAX_PULSES) lows[n++] = END_GAP_US; finish() }
                return
            }
            val d = (run * us).toInt()
            if (on) { if (n < MAX_PULSES) highs[n] = d } else { if (n < MAX_PULSES) { lows[n] = d; n++ } }
            on = level; run = 1
            if (n >= MAX_PULSES) finish()
        }

        private fun finish() {
            active = false
            if (n >= MIN_PULSES) onTrain(highs.copyOf(n), lows.copyOf(n))
            n = 0
        }
    }

    enum class Kind { REMOTE, KEY_FOB, SENSOR }

    /** One decoded message; [id] is what stays the same between presses (or readings). */
    data class Message(val kind: Kind, val protocol: String, val id: String, val button: Int? = null,
                       val tempC: Double? = null, val humidity: Int? = null)

    private const val END_GAP_US = 20_000
    private const val MAX_PULSES = 600
    private const val MIN_PULSES = 12

    /** Everything decoded from one train of [highs] (µs on) and [lows] (µs off after each). */
    fun decode(highs: IntArray, lows: IntArray): List<Message> {
        val out = LinkedHashMap<String, Message>()
        fun take(m: Message?) { if (m != null) out.putIfAbsent("${m.protocol}:${m.id}:${m.button}", m) }
        acurite592(highs, lows).forEach(::take)
        val rows = rows(highs, lows)
        rows.forEach { take(keeloq(it)) }
        pwmRepeated(rows).forEach(::take)
        nexusRepeated(rows).forEach(::take)
        return out.values.toList()
    }

    /** Splits a train at gaps over 6x its short pulse (a frame's sync gap). The gap itself is dropped from the row. */
    internal fun rows(highs: IntArray, lows: IntArray): List<Pair<IntArray, IntArray>> {
        val short = highs.sorted()[highs.size / 4].coerceAtLeast(60)
        val out = ArrayList<Pair<IntArray, IntArray>>()
        var from = 0
        for (k in highs.indices) if (lows[k] > 6 * short || k == highs.size - 1) {
            if (k + 1 - from >= MIN_PULSES) out += highs.copyOfRange(from, k + 1) to lows.copyOfRange(from, k + 1).also { it[it.size - 1] = -1 }
            from = k + 1
        }
        return out
    }

    /**
     * Pulse-width bits: every bit the same period (± 35%), a long and a short part 1.7-5x apart. [shortHigh] is the
     * bit whose high part is short. The row's last low is the sync gap (-1): inferred from the period.
     */
    internal fun pwmBits(h: IntArray, l: IntArray, shortHigh: Int): IntArray? {
        val period = (0 until h.size - 1).map { h[it] + l[it] }.sorted().let { if (it.isEmpty()) return null else it[it.size / 2] }
        val out = IntArray(h.size)
        for (k in h.indices) {
            val hi = h[k]; val lo = if (l[k] < 0) period - hi else l[k]
            if (hi <= 0 || lo <= 0 || kotlin.math.abs(hi + lo - period) > period * 0.35) return null
            val r = if (hi > lo) hi.toDouble() / lo else lo.toDouble() / hi
            if (r < 1.7 || r > 5.0) return null
            out[k] = if (hi < lo) shortHigh else 1 - shortHigh
        }
        return out
    }

    private fun hex(bits: IntArray, from: Int = 0, to: Int = bits.size): String {
        val sb = StringBuilder()
        var v = 0; var c = 0
        // Left-padded to whole nibbles.
        val pad = (4 - (to - from) % 4) % 4
        repeat(pad) { v = v shl 1; c++ }
        for (i in from until to) { v = (v shl 1) or bits[i]; if (++c == 4) { sb.append("0123456789ABCDEF"[v]); v = 0; c = 0 } }
        return sb.toString()
    }

    /** Fixed-code remotes: the same 12-64 pulse-width bits in two rows of one press. */
    internal fun pwmRepeated(rows: List<Pair<IntArray, IntArray>>): List<Message> {
        val seen = HashMap<String, Int>()
        val out = ArrayList<Message>()
        for ((h, l) in rows) {
            if (h.size !in 12..64) continue
            val b = pwmBits(h, l, 0) ?: continue
            if (b.all { it == 0 } || b.all { it == 1 }) continue
            val key = "${b.size}:" + b.joinToString("")
            if (seen.merge(key, 1, Int::plus) != 2) continue
            out += if (b.size == 24)
                // EV1527 / PT2262: 20 address bits and 4 data (button) bits.
                Message(Kind.REMOTE, "Princeton (PT2262 / EV1527)", hex(b, 0, 20), button = b.takeLast(4).fold(0) { a, x -> a * 2 + x })
            else Message(Kind.REMOTE, "Fixed-code remote (${b.size} bits)", hex(b))
        }
        return out
    }

    /**
     * KeeLoq (HCS200 / 300 / 301): 66 bits, each 3 TE (TE 200-650 µs); a 1 is a short high. Sent least-significant
     * first: 32 encrypted bits, 28-bit serial number, 4 buttons, low battery, repeat.
     */
    internal fun keeloq(row: Pair<IntArray, IntArray>): Message? {
        val (h, l) = row
        if (h.size != 66) return null
        val te = (h + l.filter { it > 0 }.toIntArray()).sorted().let { it[it.size / 4] }
        if (te !in 200..650) return null
        val b = pwmBits(h, l, 1) ?: return null
        var serial = 0L
        for (i in 59 downTo 32) serial = (serial shl 1) or b[i].toLong()
        val buttons = (63 downTo 60).fold(0) { a, i -> a * 2 + b[i] }
        if (serial == 0L || serial == 0xFFFFFFFL || buttons == 0) return null
        return Message(Kind.KEY_FOB, "KeeLoq", "%07X".format(serial), button = buttons)
    }

    /**
     * Acurite 592TXR / 5-in-1 family tower sensor: after 4 sync pairs (~600/600 µs), 56 bits of 200/400 µs pulse width
     * (a 1 is the short high). 7 bytes; the last is the sum of the others.
     */
    internal fun acurite592(highs: IntArray, lows: IntArray): List<Message> {
        val out = ArrayList<Message>()
        var k = 0
        while (k + 4 + 56 <= highs.size) {
            val sync = (k until k + 4).all { highs[it] in 450..800 && lows[it] in 450..800 }
            if (!sync) { k++; continue }
            val from = k + 4
            val bits = IntArray(56)
            var ok = true
            for (i in 0 until 56) {
                val hi = highs[from + i]; val lo = if (i == 55 && lows[from + i] > 800) 600 - hi else lows[from + i]
                if (hi !in 120..520 || lo !in 120..520 || hi + lo !in 450..800) { ok = false; break }
                bits[i] = if (hi < lo) 1 else 0 // a short high is a 1
            }
            if (ok) {
                val by = IntArray(7) { j -> (0 until 8).fold(0) { a, i -> a * 2 + bits[j * 8 + i] } }
                if (((by[0] + by[1] + by[2] + by[3] + by[4] + by[5]) and 0xFF) == by[6] && (by[2] and 0x3F) == 0x04) {
                    val id = ((by[0] and 0x3F) shl 8) or by[1]
                    val raw = ((by[4] and 0x0F) shl 7) or (by[5] and 0x7F)
                    out += Message(Kind.SENSOR, "Acurite tower sensor", "%04X".format(id),
                        tempC = (raw - 1000) / 10.0, humidity = by[3] and 0x7F)
                }
                k = from + 56
            } else k++
        }
        return out
    }

    /**
     * Nexus-compatible sensors: 36 bits pulse-position (500 µs pulses, the low after each 1000 µs = 0, 2000 µs = 1,
     * then a last pulse before the ~4 ms sync gap). ID 8 bits,
     * battery, test, channel 2 bits, temperature 12 bits signed in 0.1 °C, 4 bits 1111, humidity 8 bits. No checksum:
     * taken only when two rows of the same press agree.
     */
    internal fun nexusRepeated(rows: List<Pair<IntArray, IntArray>>): List<Message> {
        val seen = HashMap<String, Int>()
        val out = ArrayList<Message>()
        for ((h, l) in rows) {
            if (h.size != 37 || h.any { it !in 300..800 }) continue
            val b = IntArray(36) { k -> when (l[k]) { in 700..1400 -> 0; in 1600..2600 -> 1; else -> -1 } }
            if (b.any { it < 0 }) continue
            fun v(from: Int, n: Int) = (from until from + n).fold(0) { a, i -> a * 2 + b[i] }
            if (v(24, 4) != 0xF) continue
            val hum = v(28, 8)
            if (hum > 100) continue
            val key = b.joinToString("")
            if (seen.merge(key, 1, Int::plus) != 2) continue
            var t = v(12, 12); if (t >= 2048) t -= 4096
            out += Message(Kind.SENSOR, "Nexus-compatible sensor", "%02X-%d".format(v(0, 8), v(10, 2) + 1), tempC = t / 10.0, humidity = hum)
        }
        return out
    }
}
