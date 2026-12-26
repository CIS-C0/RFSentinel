package com.rfsentinel.app.sdr

import com.rfsentinel.app.online.PoliceAircraft
import com.rfsentinel.app.service.DeviceRegistry
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * UAT, the 978 MHz ADS-B used by small aircraft and helicopters under 18,000 ft in the United States, which never
 * show on 1090 MHz: from raw I/Q at two samples a bit to address, position, altitude, speed and call sign.
 *
 * A port of dump978 (dump978.c, uat_decode.c, fec.c: Copyright 2015 Oliver Jowett, GPL-2.0-or-later; see NOTICE.md).
 * The Reed-Solomon decoder is written from the code's parameters.
 *
 * shortcut: aircraft only. The ground stations' weather broadcast on the same channel is skipped; add it if someone asks.
 * Pure (no Android): unit-tested.
 */
object Uat {

    const val FREQ_HZ = 978_000_000L
    /** Two samples for each of 1,041,667 bits a second. */
    const val SAMPLE_RATE = 2_083_334

    /** One message: 18 or 34 bytes, [fixed] of its bytes corrected. */
    class Frame(val data: ByteArray, val fixed: Int)

    data class Report(val address: Int, /** A real ICAO address, not one made up by the aircraft or the ground. */ val icao: Boolean,
                      val lat: Double?, val lon: Double?, val altitudeFt: Int?, val speedKt: Double?, val trackDeg: Double?, val callsign: String?)

    /** Raw samples to messages, across reads. */
    class Demod(private val onFrame: (Frame) -> Unit) {
        var syncs = 0L; private set
        private var phi = ShortArray(65_536); private var have = 0

        fun feed(buf: ByteArray, count: Int) {
            if (phi.size < have + count) phi = phi.copyOf(have + count)
            for (k in 0 until count) phi[have + k] = PHASE[(buf[2 * k].toInt() and 0xff shl 8) or (buf[2 * k + 1].toInt() and 0xff)]
            have += count
            val used = scan(have)
            System.arraycopy(phi, used, phi, 0, have - used); have -= used
        }

        /** Looks for messages that start and end within [len] samples; the samples done with. */
        private fun scan(len: Int): Int {
            var s0 = 0L; var s1 = 0L
            var from = 0 // where the 36 bits in s0 and s1 started filling
            var at = 0   // the bit coming in
            while (at * 2 + 2 < len) {
                s0 = s0 shl 1 or (if (step(at * 2) > 0) 1 else 0)
                s1 = s1 shl 1 or (if (step(at * 2 + 1) > 0) 1 else 0)
                at++
                if (at - from < SYNC_BITS) continue
                val hit = when {
                    java.lang.Long.bitCount((s0 xor SYNC) and MASK) <= SYNC_ERRORS -> 0
                    java.lang.Long.bitCount((s1 xor SYNC) and MASK) <= SYNC_ERRORS -> 1
                    else -> continue
                }
                val start = (at - SYNC_BITS) * 2
                if (start + FRAME_SAMPLES > len) return start // the rest comes with the next read
                syncs++
                // The sample after may sit better in the bit: the one with fewer errors wins.
                val a = frame(start + hit); val b = frame(start + hit + 1)
                val f = if (a == null || b != null && b.fixed < a.fixed) b else a
                if (f != null) {
                    onFrame(f)
                    at = start / 2 + SYNC_BITS + (f.data.size + if (f.data.size == SHORT) SHORT_FEC else LONG_FEC) * 8
                    from = at; s0 = 0; s1 = 0
                }
            }
            // Keep the bits of a sync word that may have begun, and the odd sample.
            return maxOf(0, at - SYNC_BITS) * 2
        }

        private fun step(k: Int): Int = (phi[k + 1] - phi[k]).toShort().toInt()

        /** The message whose sync word starts at sample [k], sliced halfway between the sync word's own ones and zeros. */
        private fun frame(k: Int): Frame? {
            var ones = 0; var zeros = 0; var n1 = 0
            for (i in 0 until SYNC_BITS) if (SYNC shr (SYNC_BITS - 1 - i) and 1 == 1L) { ones += step(k + 2 * i); n1++ } else zeros += step(k + 2 * i)
            val centre = (ones / n1 + zeros / (SYNC_BITS - n1)) / 2
            var wrong = 0
            for (i in 0 until SYNC_BITS) if ((step(k + 2 * i) >= centre) != (SYNC shr (SYNC_BITS - 1 - i) and 1 == 1L)) wrong++
            if (wrong > SYNC_ERRORS) return null
            val b = IntArray(LONG + LONG_FEC) { j ->
                var v = 0
                for (i in 0 until 8) v = v shl 1 or (if (step(k + 2 * (SYNC_BITS + 8 * j + i)) > centre) 1 else 0)
                v
            }
            return correct(b)
        }
    }

    /** Bytes as received to a message: a long one, or a short one in its first 30 bytes; null when neither code holds. */
    internal fun correct(b: IntArray): Frame? {
        for ((size, fec) in listOf(LONG to LONG_FEC, SHORT to SHORT_FEC)) {
            val c = b.copyOf(size + fec)
            val fixed = ReedSolomon.correct(c, fec)
            if (fixed >= 0 && (c[0] shr 3 != 0) == (size == LONG)) return Frame(ByteArray(size) { c[it].toByte() }, fixed)
        }
        return null
    }

    fun decode(f: Frame): Report {
        val b = IntArray(f.data.size) { f.data[it].toInt() and 0xff }
        val type = b[0] shr 3; val address = b[1] shl 16 or (b[2] shl 8) or b[3]
        // 0: the aircraft's own address; 2: the ground repeating a radar target's.
        val icao = b[0] and 7 == 0 || b[0] and 7 == 2
        var lat: Double? = null; var lon: Double? = null; var alt: Int? = null; var speed: Double? = null; var track: Double? = null
        if (type <= 10) {
            val la = b[4] shl 15 or (b[5] shl 7) or (b[6] shr 1)
            val lo = b[6] and 1 shl 23 or (b[7] shl 15) or (b[8] shl 7) or (b[9] shr 1)
            if (b[11] and 15 != 0 || la != 0 || lo != 0) {
                lat = (la * 360.0 / (1 shl 24)).let { if (it > 90) it - 180 else it }
                lon = (lo * 360.0 / (1 shl 24)).let { if (it > 180) it - 360 else it }
            }
            val al = b[10] shl 4 or (b[11] shr 4)
            if (al != 0) alt = (al - 1) * 25 - 1000
            val state = b[12] shr 6
            val v1 = b[12] and 0x1f shl 6 or (b[13] shr 2)
            val v2 = b[13] and 3 shl 9 or (b[14] shl 1) or (b[15] shr 7)
            if (state <= 1) { // in the air: speeds north and east, four times larger when supersonic
                val scale = if (state == 1) 4 else 1
                fun knots(v: Int) = if (v and 0x3ff == 0) null else ((v and 0x3ff) - 1) * scale * if (v and 0x400 != 0) -1 else 1
                val north = knots(v1); val east = knots(v2)
                if (north != null && east != null) {
                    speed = sqrt((north * north + east * east).toDouble())
                    if (speed > 0) track = (atan2(east.toDouble(), north.toDouble()) * 180 / PI + 360) % 360
                }
            } else if (state == 2 && v1 and 0x3ff != 0) speed = ((v1 and 0x3ff) - 1).toDouble()
        }
        var call: String? = null
        // Types 1 and 3 carry the call sign: eight base-40 characters after the emitter category. A squawk code may take its place.
        if ((type == 1 || type == 3) && b.size == LONG && b[26] and 2 != 0) {
            val v = IntArray(3) { b[17 + 2 * it] shl 8 or b[18 + 2 * it] }
            call = intArrayOf(v[0] / 40, v[0], v[1] / 1600, v[1] / 40, v[1], v[2] / 1600, v[2] / 40, v[2])
                .joinToString("") { CHARS[it % 40].toString() }.trim().ifEmpty { null }
        }
        return Report(address, icao, lat, lon, alt, speed, track, call)
    }

    /** Aircraft heard, put together from their messages, as [AdsbTracker] does for 1090 MHz. */
    class Tracker {
        private class Seen(var report: Report, var at: Long) { var positionAt = 0L; var lat = 0.0; var lon = 0.0; var callsign: String? = null }
        private val planes = HashMap<String, Seen>()

        fun add(r: Report, now: Long, refLat: Double?, refLon: Double?) {
            val p = planes.getOrPut((if (r.icao) "" else "~") + "%06x".format(r.address)) { Seen(r, now) }
            p.at = now; p.report = r
            r.callsign?.let { p.callsign = it }
            val lat = r.lat ?: return; val lon = r.lon ?: return
            if (lat !in -90.0..90.0) return
            if (refLat != null && refLon != null && DeviceRegistry.metersBetween(refLat, refLon, lat, lon) > AdsbTracker.MAX_RANGE_M) return
            p.lat = lat; p.lon = lon; p.positionAt = now
        }

        fun prune(now: Long) { planes.values.removeAll { now - it.at > AdsbTracker.STALE_MS } }

        fun located(now: Long): List<PoliceAircraft.Plane> = planes.filterValues { fresh(it, now) }.map { (hex, p) ->
            PoliceAircraft.Plane(hex = hex, callsign = p.callsign, registration = null, type = null, owner = null, lat = p.lat, lon = p.lon,
                altitudeFt = p.report.altitudeFt, speedKt = p.report.speedKt, trackDeg = p.report.trackDeg, military = false)
        }
        fun unlocated(now: Long): List<String> = planes.filterValues { !fresh(it, now) }.keys.toList()

        private fun fresh(p: Seen, now: Long) = p.positionAt > 0 && now - p.positionAt <= AdsbTracker.STALE_MS
    }

    /** RS over GF(256), x^8+x^7+x^2+x+1, first root 120: the code UAT uses in three lengths. */
    internal object ReedSolomon {
        private const val FIRST = 120
        private val exp = IntArray(512); private val log = IntArray(256)
        init {
            var x = 1
            for (i in 0 until 255) { exp[i] = x; exp[i + 255] = x; log[x] = i; x = x shl 1; if (x and 0x100 != 0) x = x xor 0x187 }
        }
        private fun mul(a: Int, b: Int) = if (a == 0 || b == 0) 0 else exp[log[a] + log[b]]
        private fun pow(e: Int) = exp[((e % 255) + 255) % 255]

        /** Corrects [c] ([roots] check bytes at its end) in place: how many bytes were wrong, or -1 and nothing changed. */
        fun correct(c: IntArray, roots: Int): Int {
            val s = IntArray(roots) { i -> var v = 0; for (x in c) v = mul(v, pow(FIRST + i)) xor x; v }
            if (s.all { it == 0 }) return 0
            // Berlekamp-Massey: the polynomial whose roots are the error places.
            var lam = IntArray(roots + 1).also { it[0] = 1 }; var prev = lam.copyOf(); var len = 0; var gap = 1; var last = 1
            for (n in 0 until roots) {
                var d = s[n]
                for (i in 1..len) d = d xor mul(lam[i], s[n - i])
                if (d == 0) { gap++; continue }
                val scale = mul(d, exp[255 - log[last]])
                val next = lam.copyOf()
                for (i in 0..roots - gap) next[i + gap] = next[i + gap] xor mul(scale, prev[i])
                if (2 * len <= n) { len = n + 1 - len; prev = lam; last = d; gap = 1 } else gap++
                lam = next
            }
            if (2 * len > roots) return -1
            val omega = IntArray(roots) { n -> var v = 0; for (i in 0..n) v = v xor mul(lam[i], s[n - i]); v }
            val fix = ArrayList<Pair<Int, Int>>()
            for (j in c.indices) {
                val p = c.size - 1 - j
                var v = 0; for (i in 0..len) v = v xor mul(lam[i], pow(-p * i))
                if (v != 0) continue
                var top = 0; for (i in 0 until roots) top = top xor mul(omega[i], pow(-p * i))
                var low = 0; for (i in 1..len step 2) low = low xor mul(lam[i], pow(-p * (i - 1)))
                if (low == 0) return -1
                fix += j to mul(mul(top, pow(p * (1 - FIRST))), exp[255 - log[low]])
            }
            if (fix.size != len) return -1
            for ((j, e) in fix) c[j] = c[j] xor e
            return len
        }
    }

    private const val SYNC = 0xEACDDA4E2L
    private const val SYNC_BITS = 36
    private const val MASK = (1L shl SYNC_BITS) - 1
    private const val SYNC_ERRORS = 4
    private const val SHORT = 18
    private const val SHORT_FEC = 12
    private const val LONG = 34
    private const val LONG_FEC = 14
    private const val FRAME_SAMPLES = 2 * (SYNC_BITS + 8 * (LONG + LONG_FEC)) + 3
    private const val CHARS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ  .."

    /** The angle of each I/Q byte pair: a whole turn is 65,536, so differences wrap by themselves. */
    private val PHASE = ShortArray(65_536) { k -> (atan2((k and 0xff) - 127.5, (k shr 8) - 127.5) / PI * 32_768).roundToInt().toShort() }
}

/** One turn on 978 MHz: aircraft with and without a position to [onPlanes] every couple of seconds. */
class UatWatch(private val turn: SdrTurn, private val location: () -> Pair<Double, Double>?, private val onMessage: () -> Unit,
               private val onPlanes: (List<PoliceAircraft.Plane>, List<String>) -> Unit) {
    fun run() {
        val sdr = turn.sdr
        sdr.setSampleRate(Uat.SAMPLE_RATE)
        // Two samples a bit is all there is: half a percent off and a long message slips.
        if (kotlin.math.abs(sdr.sampleRate - Uat.SAMPLE_RATE) > Uat.SAMPLE_RATE / 2_000) {
            turn.log("UAT needs ${Uat.SAMPLE_RATE} samples a second, the receiver is at ${sdr.sampleRate}: skipped")
            turn.status("UAT aircraft · couldn't set the sample rate"); turn.pause(60_000); return
        }
        sdr.setGain(GAIN)
        if (!turn.tune(Uat.FREQ_HZ, "UAT")) { turn.status("UAT aircraft · the tuner didn't lock on 978 MHz"); turn.pause(5_000); return }
        turn.log("UAT aircraft receiver on 978 MHz, gain ${GAIN / 10.0} dB")
        turn.status("UAT aircraft · listening on 978 MHz…")
        val tracker = Uat.Tracker(); val logged = HashSet<String>()
        var messages = 0; var fixed = 0; var pushAt = 0L; var most = 0
        val demod = Uat.Demod { f ->
            messages++; fixed += f.fixed; onMessage()
            val me = location()
            tracker.add(Uat.decode(f), System.currentTimeMillis(), me?.first, me?.second)
        }
        turn.stream("UAT", GAIN) { buf, count ->
            demod.feed(buf, count)
            val now = System.currentTimeMillis()
            if (now - pushAt >= PUSH_MS) {
                pushAt = now
                tracker.prune(now)
                val located = tracker.located(now); val unlocated = tracker.unlocated(now)
                most = maxOf(most, located.size + unlocated.size)
                // Each aircraft once per turn; no position (it would be near you).
                if (turn.logAll()) for (hex in located.map { it.hex } + unlocated) if (logged.add(hex)) turn.log("heard: UAT aircraft $hex")
                onPlanes(located, unlocated)
                turn.status("UAT aircraft · ${located.size + unlocated.size} heard, ${located.size} with a position")
            }
            true
        }
        turn.log("UAT receiver stopped: $messages messages ($fixed bytes fixed) from ${demod.syncs} sync words, $most aircraft at most")
    }

    private companion object {
        const val GAIN = 402
        const val PUSH_MS = 2_000L
    }
}
