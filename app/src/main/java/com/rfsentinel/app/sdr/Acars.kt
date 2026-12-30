package com.rfsentinel.app.sdr

import com.rfsentinel.app.online.PoliceAircraft
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * ACARS, the text messages between airliners and the ground: 2400 baud MSK (1200 / 2400 Hz) on AM, 7-bit characters with
 * odd parity and a CRC-16. Written from ARINC 618. The tone crosses zero at every bit's end, rising for a 1: instead of a
 * clock and a carrier that must lock, every one of the 20 sample positions in a bit is decoded on its own (following the
 * sender's clock once in a block) and the checksum picks. Message text is treated like pages: in memory only ([PagerLog]). Pure (no Android): unit-tested.
 */
object Acars {
    // shortcut: one tuning per region, so 129.125 and 131.725 MHz are left out in North America (over 1.6 MHz apart), take turns if a tester misses them.
    /** 131.450 is Japan's: like for APRS, every country outside Europe gets this list. 131.550 is used worldwide. */
    val NORTH_AMERICA = longArrayOf(130_025_000L, 130_425_000L, 130_450_000L, 131_125_000L, 131_450_000L, 131_475_000L, 131_550_000L)
    val EUROPE = longArrayOf(131_525_000L, 131_550_000L, 131_725_000L, 131_825_000L)

    /** The channels where you are, by the same region rule as APRS. */
    fun channels(presets: Set<String>, country: String) =
        if (Aprs.frequency(presets, country) == Aprs.EUROPE_HZ) EUROPE else NORTH_AMERICA

    /** [tail]: the aircraft's registration, null for a ground station's call to all; [flight] only comes from the aircraft. */
    data class Message(val tail: String?, val flight: String?, val label: String, val text: String, val fromAircraft: Boolean) {
        /** As a row of the Pager messages screen. */
        fun page() = PagerLog.Page("ACARS", 0, PagerLog.Kind.ALPHA, text.ifEmpty { "No text, message type $label" }, acars = this,
            title = listOfNotNull(flight, tail).joinToString(" · ").ifEmpty { "Ground station" } + if (tail == null || fromAircraft) "" else " · from the ground")
    }

    /** A block from its mode character to its end-of-text one, parity taken off; null when it isn't laid out like one. */
    internal fun parse(b: ByteArray): Message? {
        if (b.size < 13 || b.size > 13 && b[12].toInt() != STX) return null
        val s = String(b, Charsets.ISO_8859_1)
        val tail = s.substring(1, 8).filter { it.isLetterOrDigit() || it == '-' }.ifEmpty { null }
        val label = s.substring(9, 11).replace('\u007f', 'd')
        val body = if (b.size > 13) s.substring(13, s.length - 1) else ""
        // A digit as the block's number: from the aircraft, whose text starts with a message number (4) and the flight (6).
        val down = s[11] in '0'..'9'
        val flight = if (down && body.length >= 10) body.substring(4, 10).trim().takeIf { f -> f.isNotEmpty() && f.all { it.isLetterOrDigit() } } else null
        val text = (if (down) body.drop(10) else body).replace("\r", "").map { if (it == '\n' || it in ' '..'~') it else ' ' }.joinToString("").trim()
        return Message(tail, flight, label, text, down)
    }

    /** CRC-16 (CCITT, low bit first, from 0): 0 over a block with its own two bytes at the end. */
    internal fun crc(b: ByteArray): Int {
        var c = 0
        for (x in b) { c = c xor (x.toInt() and 0xff); repeat(8) { c = if (c and 1 != 0) c shr 1 xor 0x8408 else c shr 1 } }
        return c
    }

    /** One channel, [offsetHz] from the tuned centre, to messages. */
    class Demod(offsetHz: Long, inputRate: Int = P25Demod.SAMPLE_RATE, private val onMessage: (Message) -> Unit) {
        /** Blocks whose parity and checksum held. */
        var frames = 0; private set
        private var samples = 0L; private var last: ByteArray? = null; private var lastAt = 0L
        private val x = DoubleArray(SHAPE.size); private var at = 0
        private var before = 0.0; private var now = 0.0
        private val slicers = Array(BIT) { Slicer(it + 1, ::block) }
        private val tap = AudioTap(offsetHz, inputRate, CUT_HZ, am = true, onAudio = ::sample)
        init { require(tap.rate == BIT * BAUD) { "ACARS needs $BIT samples a bit" } }

        fun feed(buf: ByteArray, count: Int) = tap.feed(buf, count)

        private fun sample(v: Double) {
            x[at] = v; if (++at == x.size) at = 0
            var y = 0.0; var j = at
            for (h in SHAPE) { y += h * x[j]; if (++j == x.size) j = 0 }
            samples++
            for (s in slicers) s.sample(before, now, y)
            before = now; now = y
        }

        /** The same block comes from several sample positions: once is enough. */
        private fun block(b: ByteArray) {
            if (crc(b) != 0 || last?.contentEquals(b) == true && samples - lastAt < tap.rate / 10) return
            last = b; lastAt = samples; frames++
            parse(ByteArray(b.size - 2) { (b[it].toInt() and 0x7f).toByte() })?.let(onMessage)
        }
    }

    /** One sample position's bits to blocks, the two checksum bytes included: from the sync to the first character with bad parity. */
    private class Slicer(private var wait: Int, private val onBlock: (ByteArray) -> Unit) {
        private var bits = 0; private var inverted = false
        private var block: java.io.ByteArrayOutputStream? = null
        private var byte = 0; private var count = 0; private var left = 0
        private var lean = 0.0; private var level = 0.0; private var n = 0; private var moved = 0

        /** One more sample, with those either side: a sender's clock 0.02 % off slips 7 samples over the longest block. */
        fun sample(before: Double, now: Double, after: Double) {
            if (--wait > 0) return
            wait = BIT
            if (block != null) {
                lean += abs(after) - abs(before); level += abs(now)
                if (++n == TRACK_BITS) {
                    val step = if (abs(lean) <= 0.07 * level) 0 else if (lean > 0) 1 else -1
                    wait += step; moved += step; lean = 0.0; level = 0.0; n = 0
                }
            }
            bit(now > 0)
            // Back to its own position after a block, or they would all end up on the same one.
            if (block == null && moved != 0) { wait = Math.floorMod(wait - moved - 1, BIT) + 1; moved = 0 }
        }

        private fun bit(one: Boolean) {
            val b = block
            if (b == null) {
                bits = bits ushr 1 or (if (one) 1 shl 31 else 0)
                val wrong = Integer.bitCount(bits xor START)
                // One bit wrong at most; all of them: a receiver or transmitter that turns the audio upside down.
                if (wrong > 1 && wrong < 31) return
                inverted = wrong >= 31; block = java.io.ByteArrayOutputStream(); byte = 0; count = 0; left = 0
                lean = 0.0; level = 0.0; n = 0
                return
            }
            byte = byte ushr 1 or (if (one != inverted) 0x80 else 0)
            if (++count < 8) return
            b.write(byte)
            if (left > 0) { if (--left == 0) { block = null; bits = 0; onBlock(b.toByteArray()) } }
            else if (Integer.bitCount(byte) % 2 == 0 || b.size() > MAX_BYTES) { block = null; bits = 0 }
            else if (byte == ETX || byte == ETB) left = 2
            byte = 0; count = 0
        }
    }

    /** What finds the same aircraft in a message and in the aircraft list: the registration, and the ICAO address when it follows from it. */
    fun keys(tail: String): List<String> = plain(tail).let { listOfNotNull(it, icao(it)) }
    fun keys(p: PoliceAircraft.Plane): List<String> = listOfNotNull(p.hex.lowercase(), p.registration?.let(::plain))
    private fun plain(tail: String) = tail.filter { it.isLetterOrDigit() }.uppercase()

    /** The ICAO address of a United States or Canadian registration (both countries number theirs in order), or null. */
    internal fun icao(plain: String): String? {
        if (CANADA.matches(plain)) return "%06x".format(0xC00001 + (if (plain[1] == 'G') 17_576 else 0) + plain.drop(2).fold(0) { n, c -> n * 26 + (c - 'A') })
        if (!US.matches(plain)) return null
        var n = 0xA00001 + (plain[1] - '1') * 101_711
        // After each digit: nothing, one or two letters (601 in all), then the next digit's block.
        val blocks = intArrayOf(10_111, 951, 35)
        for ((i, c) in plain.drop(2).withIndex()) {
            val letter = LETTERS.indexOf(c)
            if (i == 3) { n += if (letter >= 0) 1 + letter else 25 + (c - '0'); break }
            if (letter >= 0) { n += 1 + letter * 25 + (plain.getOrNull(i + 3)?.let { 1 + LETTERS.indexOf(it) } ?: 0); break }
            n += 601 + (c - '0') * blocks[i]
        }
        return "%06x".format(n)
    }
    private const val LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ" // no I or O
    private val CANADA = Regex("C[FG][A-Z]{3}")
    private val US = Regex("N[1-9](\\d{0,4}|\\d{0,3}[A-HJ-NP-Z]|\\d{0,2}[A-HJ-NP-Z]{2})")

    private const val BAUD = 2_400
    /** Samples a bit. */
    private const val BIT = 20
    private const val TRACK_BITS = 64
    /** The audio reaches 2.4 kHz: the rest is room for a crystal some 30 ppm off. */
    private const val CUT_HZ = 8_000.0
    /** What the zero crossing at a bit's end looks like over the bits either side, whichever tones they are. */
    private val SHAPE = DoubleArray(2 * BIT) { k -> ((k - BIT) / (BIT * BAUD).toDouble()).let { t -> sin(2 * PI * 1_800 * t) * cos(2 * PI * 600 * t) } }
    /** "*", SYN, SYN, SOH, low bit first. */
    private const val START = 0x2A or (0x16 shl 8) or (0x16 shl 16) or (0x01 shl 24)
    private const val STX = 0x02
    /** End of the text, or of this block of it; with their parity bit. */
    private const val ETX = 0x83
    private const val ETB = 0x97
    /** 220 characters of text and what is around them. */
    private const val MAX_BYTES = 240
}

/** One turn on the region's ACARS channels, all at once; aircraft and text stay off the log. */
class AcarsWatch(private val turn: SdrTurn, private val channels: LongArray, private val onMessage: (Acars.Message, Long) -> Unit) {
    fun run() {
        turn.sdr.setSampleRate(P25Demod.SAMPLE_RATE)
        turn.sdr.setGain(GAIN)
        if (turn.sdr.sampleRate != P25Demod.SAMPLE_RATE) {
            turn.log("ACARS needs ${P25Demod.SAMPLE_RATE} samples a second, the receiver is at ${turn.sdr.sampleRate}: skipped")
            turn.status("ACARS · couldn't set the sample rate"); turn.pause(60_000); return
        }
        val centre = centre(channels)
        if (!turn.tune(centre, "ACARS")) { turn.status("ACARS · the tuner didn't lock on 131 MHz"); turn.pause(5_000); return }
        val names = channels.joinToString(", ") { "%.3f".format(java.util.Locale.US, it / 1e6) }
        turn.log("ACARS receiver on $names MHz, gain ${GAIN / 10.0} dB")
        turn.status("ACARS · listening on ${channels.size} channels…")
        val demods = channels.map { hz -> Acars.Demod(hz - centre) { onMessage(it, hz) } }
        var shown = 0
        turn.stream("ACARS", GAIN) { buf, count ->
            for (d in demods) d.feed(buf, count)
            val n = demods.sumOf { it.frames }
            if (n != shown) { shown = n; turn.status("ACARS · $n messages") }
            true
        }
        turn.log("ACARS receiver stopped: ${demods.joinToString(", ") { "${it.frames}" }} messages on those channels")
    }

    internal companion object {
        const val GAIN = 402
        /** The middle of [channels], moved off any of them: the receiver's own spike is there. */
        fun centre(channels: LongArray): Long {
            val middle = (channels.min() + channels.max()) / 2
            return (0L..200_000L step 12_500L).map { middle + it }.first { c -> channels.all { abs(it - c) >= 30_000L } }
        }
    }
}
