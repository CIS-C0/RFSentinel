package com.rfsentinel.app.sdr

/**
 * NOAA / Weatheradio Canada SAME alert headers: 520.83 baud AFSK (mark 2083.3 Hz, space 1562.5 Hz) on the seven weather
 * channels, a preamble of 0xAB bytes, then ASCII low bit first, the whole header sent three times. Written from 47 CFR
 * 11.31 and NWS Instruction 10-1712. Pure (no Android): unit-tested.
 */
object Same {
    val CHANNELS = LongArray(7) { 162_400_000L + 25_000L * it }
    const val BAUD = 520.83
    const val MARK = 2083.3
    const val SPACE = 1562.5

    /** What a header says. [minutes]: how long the alert is valid. */
    data class Alert(val org: String, val event: String, val areas: Int, val minutes: Int) {
        val name get() = EVENTS[event] ?: "Alert $event"
        /** Law enforcement, civil and child abduction events. */
        val urgent get() = event in URGENT
        val howLong get() = listOfNotNull((minutes / 60).takeIf { it > 0 }?.let { "$it h" }, (minutes % 60).takeIf { it > 0 }?.let { "$it min" })
            .joinToString(" ").ifEmpty { "no set time" }
        val words get() = "$name, for $howLong, $areas area${if (areas == 1) "" else "s"}"
    }

    private val URGENT = setOf("LEW", "CAE", "CEM", "CDW", "BLU")
    private val EVENTS = mapOf(
        "LEW" to "Law enforcement warning", "CAE" to "Child abduction emergency", "CEM" to "Civil emergency message",
        "CDW" to "Civil danger warning", "BLU" to "Blue alert: police officer attacked", "LAE" to "Local area emergency",
        "SPW" to "Shelter in place warning", "EVI" to "Evacuation", "TOE" to "911 telephone outage",
        "EAN" to "National emergency", "NPT" to "National test", "RWT" to "Weekly test", "RMT" to "Monthly test",
        "DMO" to "Practice message", "ADR" to "Administrative message", "NIC" to "National information",
        "TOR" to "Tornado warning", "TOA" to "Tornado watch", "SVR" to "Severe thunderstorm warning", "SVA" to "Severe thunderstorm watch",
        "SVS" to "Severe weather statement", "SPS" to "Special weather statement", "FFW" to "Flash flood warning", "FFA" to "Flash flood watch",
        "FFS" to "Flash flood statement", "FLW" to "Flood warning", "FLA" to "Flood watch", "FLS" to "Flood statement",
        "WSW" to "Winter storm warning", "WSA" to "Winter storm watch", "BZW" to "Blizzard warning", "HWW" to "High wind warning",
        "HWA" to "High wind watch", "HUW" to "Hurricane warning", "HUA" to "Hurricane watch", "HLS" to "Hurricane statement",
        "TRW" to "Tropical storm warning", "TRA" to "Tropical storm watch", "SSW" to "Storm surge warning", "SSA" to "Storm surge watch",
        "EWW" to "Extreme wind warning", "SMW" to "Special marine warning", "DSW" to "Dust storm warning", "SQW" to "Snow squall warning",
        "CFW" to "Coastal flood warning", "CFA" to "Coastal flood watch", "TSW" to "Tsunami warning", "TSA" to "Tsunami watch",
        "EQW" to "Earthquake warning", "VOW" to "Volcano warning", "AVW" to "Avalanche warning", "AVA" to "Avalanche watch",
        "FRW" to "Fire warning", "HMW" to "Hazardous materials warning", "NUW" to "Nuclear power plant warning",
        "RHW" to "Radiological hazard warning",
    )

    private val HEADER = Regex("ZCZC-([A-Z]{3})-([A-Z]{3})((?:-\\d{6})+)\\+(\\d{2})(\\d{2})-\\d{7}-[^-]{1,8}-")

    fun parse(header: String): Alert? = HEADER.matchEntire(header)?.destructured?.let { (org, event, areas, h, m) ->
        Alert(org, event, areas.count { it == '-' }, h.toInt() * 60 + m.toInt())
    }

    /** One channel, [offsetHz] from the tuned centre, to alerts: once for the three times a header is sent. */
    class Demod(offsetHz: Long, inputRate: Int = P25Demod.SAMPLE_RATE, private val onAlert: (Alert) -> Unit) {
        /** Headers heard, whole or not. */
        var bursts = 0; private set
        private var samples = 0L
        private var bits = 0; private var reading: StringBuilder? = null
        private var byte = 0; private var count = 0
        private val heard = ArrayList<String>()
        private var heardAt = 0L; private var said = false
        private lateinit var afsk: Afsk
        private val tap = AudioTap(offsetHz, inputRate, 9_000.0, am = false) { samples++; afsk.add(it) }
        init { afsk = Afsk(tap.rate, BAUD, MARK, SPACE) { _, mark -> bit(mark) } }

        fun feed(buf: ByteArray, count: Int) = tap.feed(buf, count)

        private fun bit(one: Boolean) {
            bits = bits ushr 1 or (if (one) 1 shl 31 else 0)
            val r = reading
            if (r == null) {
                // Two preamble bytes and "ZC", two bits wrong at most.
                if (Integer.bitCount(bits xor START) <= 2) { reading = StringBuilder("ZC"); byte = 0; count = 0 }
                return
            }
            byte = byte ushr 1 or (if (one) 0x80 else 0)
            if (++count < 8) return
            r.append(byte.toChar()); byte = 0; count = 0
            val plus = r.indexOf("+")
            // After the '+': time, issue time and sender, each closed by a dash.
            val whole = plus >= 0 && r.substring(plus).count { it == '-' } >= 3
            if (whole || r.length >= MAX_HEADER || r.takeLast(3).all { it.code !in 32..126 }) { reading = null; burst(r.toString()) }
        }

        private fun burst(header: String) {
            if (header.length < MIN_HEADER) return
            bursts++
            if (samples - heardAt > GAP_S * tap.rate) { heard.clear(); said = false }
            heardAt = samples
            heard += header
            if (said) return
            // Two the same are a majority of three; otherwise the three vote letter by letter.
            val agreed = if (heard.count { it == header } >= 2) header else if (heard.size >= 3) vote(heard.takeLast(3)) else return
            parse(agreed)?.let { said = true; onAlert(it) }
        }
    }

    internal fun vote(three: List<String>): String {
        val (a, b, c) = three
        val len = maxOf(minOf(a.length, b.length), minOf(maxOf(a.length, b.length), c.length))
        return String(CharArray(len) { k ->
            val x = a.getOrNull(k); val y = b.getOrNull(k); val z = c.getOrNull(k)
            (if (x == y || x == z) x else y.takeIf { it == z }) ?: x ?: y ?: z ?: ' '
        })
    }

    private val START = 0xAB or (0xAB shl 8) or ('Z'.code shl 16) or ('C'.code shl 24)
    private const val MIN_HEADER = 30
    /** 31 areas, the most a header carries. */
    private const val MAX_HEADER = 268
    /** The copies are a second apart and last up to 4 s. */
    private const val GAP_S = 10
}

/** One turn on the weather channels, all seven at once. */
class SameWatch(private val turn: SdrTurn, private val onAlert: (Same.Alert, Long) -> Unit) {
    fun run() {
        turn.sdr.setSampleRate(P25Demod.SAMPLE_RATE)
        turn.sdr.setGain(GAIN)
        if (turn.sdr.sampleRate != P25Demod.SAMPLE_RATE) {
            turn.log("weather alerts need ${P25Demod.SAMPLE_RATE} samples a second, the receiver is at ${turn.sdr.sampleRate}: skipped")
            turn.status("Weather alerts · couldn't set the sample rate"); turn.pause(60_000); return
        }
        if (!turn.tune(CENTRE_HZ, "weather alerts")) { turn.status("Weather alerts · the tuner didn't lock on 162 MHz"); turn.pause(5_000); return }
        turn.log("weather alert receiver on the seven 162 MHz channels, gain ${GAIN / 10.0} dB")
        turn.status("Weather alerts · waiting on 162 MHz…")
        var alerts = 0
        val channels = Same.CHANNELS.map { hz -> Same.Demod(hz - CENTRE_HZ) { a -> alerts++; onAlert(a, hz) } }
        turn.stream("weather alerts", GAIN) { buf, count -> for (c in channels) c.feed(buf, count); true }
        turn.log("weather alert receiver stopped: ${channels.sumOf { it.bursts }} headers heard, $alerts alerts")
    }

    private companion object {
        /** Between two channels, so the receiver's spike in the middle is on none. */
        const val CENTRE_HZ = 162_487_500L
        const val GAIN = 402
    }
}
