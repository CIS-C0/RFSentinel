package com.rfsentinel.app.sdr

/**
 * APRS, amateur radio position reports: 1200 baud AFSK (1200 / 2200 Hz) over FM, AX.25 UI frames, a change of tone for
 * a 0. Positions plain, compressed and Mic-E (APRS 1.0.1 chapters 6, 9 and 10); comments and messages are not read.
 * Pure (no Android): unit-tested.
 */
object Aprs {
    const val NORTH_AMERICA_HZ = 144_390_000L
    const val EUROPE_HZ = 144_800_000L

    fun frequency(presets: Set<String>, country: String) =
        if (presets.none { it == "us" || it == "canada" } && com.rfsentinel.app.util.Prefs.tetraRegion(country)) EUROPE_HZ else NORTH_AMERICA_HZ

    data class Position(val call: String, val lat: Double, val lon: Double)

    /** An AX.25 frame without its CRC to the position in it; null when it has none. */
    fun parse(f: ByteArray): Position? {
        fun address(at: Int): String {
            val call = String(CharArray(6) { ((f[at + it].toInt() and 0xff) shr 1).toChar() }).trim()
            val ssid = f[at + 6].toInt() shr 1 and 15
            return if (ssid == 0) call else "$call-$ssid"
        }
        var end = 6
        while (end < f.size && f[end].toInt() and 1 == 0) end += 7
        // Destination, source, up to eight digipeaters, then a UI frame without layer 3.
        if (end < 13 || end + 3 > f.size || f[end + 1].toInt() != 0x03 || f[end + 2] != 0xF0.toByte()) return null
        val info = String(f, end + 3, f.size - end - 3, Charsets.ISO_8859_1)
        if (info.isEmpty()) return null
        val at = when (info[0]) {
            '!', '=' -> position(info.drop(1))
            '/', '@' -> position(info.drop(8)) // after the time
            '`', '\'' -> micE(String(CharArray(6) { ((f[it].toInt() and 0xff) shr 1).toChar() }), info)
            else -> null
        } ?: return null
        val (lat, lon) = at
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0 || lat == 0.0 && lon == 0.0) return null
        return Position(address(7), lat, lon)
    }

    private val PLAIN = Regex("^(\\d{2})([0-9 ]{2}\\.[0-9 ]{2})([NS]).(\\d{3})([0-9 ]{2}\\.[0-9 ]{2})([EW])")

    private fun position(s: String): Pair<Double, Double>? {
        val m = PLAIN.find(s)
        if (m != null) {
            val g = m.groupValues
            fun degrees(d: String, min: String) = d.toInt() + min.replace(' ', '0').toDouble() / 60
            return degrees(g[1], g[2]) * (if (g[3] == "S") -1 else 1) to degrees(g[4], g[5]) * (if (g[6] == "W") -1 else 1)
        }
        // Compressed: a symbol table, four base-91 digits of latitude, four of longitude.
        if (s.length < 10 || s[0].isDigit() && s[0] > '9' || (1..8).any { s[it] !in '!'..'{' }) return null
        if (s[0] != '/' && s[0] != '\\' && s[0] !in 'A'..'Z' && s[0] !in 'a'..'j') return null
        fun base91(from: Int) = (from until from + 4).fold(0.0) { v, k -> v * 91 + (s[k] - '!') }
        return 90 - base91(1) / 380_926 to -180 + base91(5) / 190_463
    }

    /** The latitude is in the destination address, the longitude in the first three bytes of the text. */
    private fun micE(dest: String, info: String): Pair<Double, Double>? {
        if (info.length < 9) return null
        val digits = dest.map { c -> when (c) { in '0'..'9' -> c - '0'; in 'A'..'J' -> c - 'A'; in 'P'..'Y' -> c - 'P'; 'K', 'L', 'Z' -> 0; else -> return null } }
        val lat = digits[0] * 10 + digits[1] + (digits[2] * 10 + digits[3] + (digits[4] * 10 + digits[5]) / 100.0) / 60
        var deg = info[1].code - 28 + if (dest[4] >= 'P') 100 else 0
        if (deg in 180..189) deg -= 80 else if (deg in 190..199) deg -= 190
        var min = info[2].code - 28; if (min >= 60) min -= 60
        val lon = deg + (min + (info[3].code - 28) / 100.0) / 60
        return lat * (if (dest[3] >= 'P') 1 else -1) to lon * (if (dest[5] >= 'P') -1 else 1)
    }

    /** One channel, [offsetHz] from the tuned centre, to positions. */
    class Demod(offsetHz: Long, inputRate: Int = P25Demod.SAMPLE_RATE, private val onPosition: (Position) -> Unit) {
        /** Frames whose checksum held. */
        var frames = 0; private set
        private var samples = 0L; private var last: ByteArray? = null; private var lastAt = 0L
        // Radios boost the 2200 Hz tone more or less: three weighings, whichever passes the checksum.
        private val hdlc = Array(GAINS.size) { Hdlc(MIN_BITS, MAX_BITS, ::frame) }
        private val level = BooleanArray(GAINS.size)
        private lateinit var afsk: Afsk
        private val tap = AudioTap(offsetHz, inputRate, 9_000.0, am = false) { samples++; afsk.add(it) }
        init { afsk = Afsk(tap.rate, 1_200.0, 1_200.0, 2_200.0, GAINS) { k, mark -> hdlc[k].bit(mark == level[k]); level[k] = mark } }

        fun feed(buf: ByteArray, count: Int) = tap.feed(buf, count)

        private fun frame(b: ByteArray) {
            // The same frame from another weighing: once is enough (a digipeated copy differs or comes later).
            if (last?.contentEquals(b) == true && samples - lastAt < tap.rate / 10) return
            last = b; lastAt = samples; frames++
            parse(b)?.let(onPosition)
        }
    }

    private val GAINS = doubleArrayOf(0.6, 1.0, 1.8)
    /** Two addresses, control, protocol and the checksum. */
    private const val MIN_BITS = 144
    private const val MAX_BITS = 2_700
}

/** One turn on the APRS channel; callsigns and positions stay off the log. */
class AprsWatch(private val turn: SdrTurn, private val hz: Long, private val onFrame: () -> Unit, private val onPosition: (Aprs.Position) -> Unit) {
    fun run() {
        turn.sdr.setSampleRate(P25Demod.SAMPLE_RATE)
        turn.sdr.setGain(GAIN)
        val mhz = "%.3f MHz".format(java.util.Locale.US, hz / 1e6)
        if (turn.sdr.sampleRate != P25Demod.SAMPLE_RATE) {
            turn.log("APRS needs ${P25Demod.SAMPLE_RATE} samples a second, the receiver is at ${turn.sdr.sampleRate}: skipped")
            turn.status("APRS · couldn't set the sample rate"); turn.pause(60_000); return
        }
        if (!turn.tune(hz - OFFSET_HZ, "APRS")) { turn.status("APRS · the tuner didn't lock on $mhz"); turn.pause(5_000); return }
        turn.log("APRS receiver on $mhz, gain ${GAIN / 10.0} dB")
        turn.status("APRS · listening on $mhz…")
        var positions = 0
        val demod = Aprs.Demod(OFFSET_HZ) { positions++; onPosition(it) }
        var seen = 0
        turn.stream("APRS", GAIN) { buf, count ->
            demod.feed(buf, count)
            while (seen < demod.frames) { seen++; onFrame(); turn.status("APRS · $seen messages on $mhz") }
            true
        }
        turn.log("APRS receiver stopped: ${demod.frames} messages, $positions with a position")
    }

    private companion object {
        /** Off the receiver's spike in the middle. */
        const val OFFSET_HZ = 50_000L
        const val GAIN = 402
    }
}
