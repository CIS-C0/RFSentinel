package com.rfsentinel.app.sdr

import kotlin.math.PI
import kotlin.math.atan2

/**
 * AIS, the position reports of ships and boats on 161.975 and 162.025 MHz: 9600 baud GMSK bursts, HDLC frames. Used
 * for police, coast guard and rescue boats, which say what they are in their ship type.
 *
 * Written from ITU-R M.1371 (messages 1-3, 5, 9, 18, 19, 24). Bursts last 27 ms with only 24 bits of preamble, so instead of
 * a clock that must lock, every one of the five sample positions in a bit is decoded on its own and the checksum picks.
 * Pure (no Android): unit-tested.
 */
object Ais {

    val CHANNELS = longArrayOf(161_975_000L, 162_025_000L)
    private const val BAUD = 9_600

    /** What a message says; fields it doesn't carry are null. */
    data class Message(val type: Int, val mmsi: Int, val lat: Double? = null, val lon: Double? = null, val speedKt: Double? = null,
                       val name: String? = null, val shipType: Int? = null)

    enum class Kind(val label: String) {
        POLICE("Law enforcement vessel"), RESCUE("Search and rescue vessel"), RESCUE_AIRCRAFT("Search and rescue aircraft"),
        DISTRESS("Distress beacon"), MILITARY("Military vessel"), MEDICAL("Medical transport vessel"), PILOT("Pilot vessel"), OTHER("Ship")
    }

    fun kind(mmsi: Int, shipType: Int?): Kind = when {
        mmsi / 1_000_000 == 111 -> Kind.RESCUE_AIRCRAFT
        mmsi / 1_000_000 in setOf(970, 972, 974) -> Kind.DISTRESS
        shipType == 55 -> Kind.POLICE
        shipType == 51 -> Kind.RESCUE
        shipType == 35 -> Kind.MILITARY
        shipType == 58 -> Kind.MEDICAL
        shipType == 50 -> Kind.PILOT
        else -> Kind.OTHER
    }

    /** One channel, [offsetHz] from the tuned centre, to messages. */
    class Demod(offsetHz: Long, inputRate: Int = P25Demod.SAMPLE_RATE, private val onMessage: (Message) -> Unit) {
        /** Frames whose checksum held. */
        var frames = 0; private set
        private val taps = P25Demod.lowPass(9_000.0)
        private val fr = DoubleArray(taps.size); private val fi = DoubleArray(taps.size); private var at = 0
        private var lr = 0.0; private var li = 0.0; private var d1 = 0.0; private var d2 = 0.0
        private var n = 0L
        private var last: ByteArray? = null; private var lastAt = 0L
        private val slicers = Array(PHASES) { Slicer(::frame) }
        private val baseband = P25Record.Baseband(offsetHz, inputRate, onSample = ::sample)
        init { require(baseband.rate == PHASES * BAUD) { "AIS needs $PHASES samples a bit" } }

        fun feed(buf: ByteArray, count: Int) = baseband.feed(buf, count)

        private fun sample(r: Double, i: Double) {
            fr[at] = r; fi[at] = i
            var yr = 0.0; var yi = 0.0; var j = at
            for (t in taps) { yr += t * fr[j]; yi += t * fi[j]; if (--j < 0) j = taps.size - 1 }
            if (++at == taps.size) at = 0
            val f = atan2(yi * lr - yr * li, yr * lr + yi * li)
            lr = yr; li = yi
            slicers[(n++ % PHASES).toInt()].add(f + d1 + d2)
            d2 = d1; d1 = f
        }

        /** The same burst comes from several sample positions: once is enough. */
        private fun frame(b: ByteArray) {
            if (last?.contentEquals(b) == true && n - lastAt < PHASES * BAUD / 100) return
            last = b; lastAt = n; frames++
            parse(b)?.let(onMessage)
        }
    }

    /** One sample position's bits: sliced halfway between the highest and lowest of the bits around, so a crystal error does nothing. */
    private class Slicer(private val onFrame: (ByteArray) -> Unit) {
        private val v = DoubleArray(WINDOW); private var at = 0
        private var level = false
        private var recent = 0; private var ones = 0
        private val bits = BooleanArray(MAX_BITS); private var n = -1

        fun add(x: Double) {
            v[at] = x.coerceIn(-LIMIT, LIMIT); if (++at == WINDOW) at = 0
            var hi = v[0]; var lo = v[0]
            for (y in v) { if (y > hi) hi = y; if (y < lo) lo = y }
            val now = v[(at + WINDOW - 1 - AHEAD) % WINDOW] > (hi + lo) / 2
            bit(now == level); level = now // a change is a 0
        }

        private fun bit(b: Boolean) {
            recent = (recent shl 1 or (if (b) 1 else 0)) and 0xff
            if (recent == 0x7e) { // a flag: its first seven bits are already in
                if (n - 7 >= MIN_BITS) close(n - 7)
                n = 0; ones = 0; return
            }
            if (n < 0) return
            if (b) { if (++ones > 6) { n = -1; return } }
            else { val stuffed = ones == 5; ones = 0; if (stuffed) return }
            if (n == MAX_BITS) { n = -1; return }
            bits[n++] = b
        }

        private fun close(len: Int) {
            if (len % 8 != 0) return
            val b = ByteArray(len / 8) { k -> var x = 0; for (i in 0 until 8) if (bits[8 * k + i]) x = x or (1 shl i); x.toByte() }
            var crc = 0xffff
            for (x in b) { crc = crc xor (x.toInt() and 0xff); repeat(8) { crc = if (crc and 1 == 1) crc shr 1 xor 0x8408 else crc shr 1 } }
            if (crc == 0xf0b8) onFrame(b.copyOf(b.size - 2))
        }
    }

    internal fun parse(b: ByteArray): Message? {
        val size = b.size * 8
        fun num(from: Int, len: Int): Int { var v = 0; for (i in from until from + len) v = v shl 1 or (b[i / 8].toInt() shr (7 - i % 8) and 1); return v }
        fun signed(from: Int, len: Int) = num(from, len) shl (32 - len) shr (32 - len)
        fun text(from: Int, chars: Int) = (0 until chars).map { num(from + 6 * it, 6) }.takeWhile { it != 0 }
            .joinToString("") { (if (it < 32) it + 64 else it).toChar().toString() }.trim().ifEmpty { null }
        if (size < 160) return null
        val type = num(0, 6); val m = Message(type, num(8, 30))
        if (m.mmsi == 0) return null
        /** Longitude at [from], latitude after it; 181 and 91 degrees mean unknown. */
        fun at(from: Int, speed: Int, scale: Double = 10.0): Message {
            val lon = signed(from, 28) / 600_000.0; val lat = signed(from + 28, 27) / 600_000.0
            val ok = lon in -180.0..180.0 && lat in -90.0..90.0
            return m.copy(lat = lat.takeIf { ok }, lon = lon.takeIf { ok }, speedKt = speed.takeIf { it < 1023 }?.let { it / scale })
        }
        return when (type) {
            1, 2, 3 -> at(61, num(50, 10))
            9 -> at(61, num(50, 10), 1.0)
            18 -> at(57, num(46, 10))
            19 -> if (size < 272) null else at(57, num(46, 10)).copy(name = text(143, 20), shipType = num(263, 8).takeIf { it != 0 })
            5 -> if (size < 240) null else m.copy(name = text(112, 20), shipType = num(232, 8).takeIf { it != 0 })
            24 -> when (num(38, 2)) { 0 -> m.copy(name = text(40, 20)); 1 -> m.copy(shipType = num(40, 8).takeIf { it != 0 }); else -> null }
            else -> null
        }
    }

    /** A ship put together from its messages: the position comes every few seconds, the name and type every six minutes. */
    data class Ship(val mmsi: Int, val name: String?, val shipType: Int?, val lat: Double?, val lon: Double?, val speedKt: Double?) {
        val kind get() = kind(mmsi, shipType)
    }

    class Tracker {
        private val ships = LinkedHashMap<Int, Ship>()
        val count get() = ships.size

        /** The ship as known after [m]; null while it hasn't said where it is. */
        fun add(m: Message): Ship? {
            val was = ships.remove(m.mmsi)
            val s = Ship(m.mmsi, m.name ?: was?.name, m.shipType ?: was?.shipType, m.lat ?: was?.lat, m.lon ?: was?.lon, m.speedKt ?: was?.speedKt)
            ships[m.mmsi] = s
            if (ships.size > MAX_SHIPS) ships.remove(ships.keys.first())
            return s.takeIf { it.lat != null }
        }
    }

    private const val PHASES = 5
    /** Bit stuffing puts a change in every six bits: this many hold both levels. */
    private const val WINDOW = 13
    /** Bits seen after the one decided: few, since noise follows a burst's last flag at once. */
    private const val AHEAD = 2
    /** Noise swings much wider than a ship: cut at about 9 kHz (three samples of phase steps, in radians). */
    private const val LIMIT = 3.6
    private const val MIN_BITS = 168
    /** Five slots, the longest message. */
    private const val MAX_BITS = 1_200
    private const val MAX_SHIPS = 1_000
}

/** One turn on the two AIS channels, both at once; ships and positions stay off the log. */
class AisWatch(private val turn: SdrTurn, private val tracker: Ais.Tracker, private val onShip: (Ais.Ship) -> Unit) {
    fun run() {
        turn.sdr.setSampleRate(P25Demod.SAMPLE_RATE)
        turn.sdr.setGain(GAIN)
        if (turn.sdr.sampleRate != P25Demod.SAMPLE_RATE) {
            turn.log("AIS needs ${P25Demod.SAMPLE_RATE} samples a second, the receiver is at ${turn.sdr.sampleRate}: skipped")
            turn.status("AIS ships · couldn't set the sample rate"); turn.pause(60_000); return
        }
        if (!turn.tune(CENTRE_HZ, "AIS")) { turn.status("AIS ships · the tuner didn't lock on 162 MHz"); turn.pause(5_000); return }
        turn.log("AIS receiver on 162 MHz, both channels, gain ${GAIN / 10.0} dB")
        turn.status("AIS ships · listening on 162 MHz…")
        val heard = HashSet<Int>()
        val channels = Ais.CHANNELS.map { hz -> Ais.Demod(hz - CENTRE_HZ) { m -> heard += m.mmsi; tracker.add(m)?.let(onShip) } }
        var shown = 0L
        turn.stream("AIS", GAIN) { buf, count ->
            for (c in channels) c.feed(buf, count)
            val now = System.currentTimeMillis()
            if (now - shown >= 2_000) { shown = now; turn.status("AIS ships · ${heard.size} heard, ${channels.sumOf { it.frames }} messages") }
            true
        }
        turn.log("AIS receiver stopped: ${channels.joinToString(" and ") { "${it.frames}" }} messages on the two channels, ${heard.size} ships")
    }

    private companion object {
        /** Both channels clear of the receiver's spike in the middle. */
        const val CENTRE_HZ = 161_750_000L
        const val GAIN = 402
    }
}
