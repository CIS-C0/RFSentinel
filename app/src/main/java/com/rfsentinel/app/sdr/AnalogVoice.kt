package com.rfsentinel.app.sdr

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Plays one analog voice channel until it goes quiet: narrow FM (an analog SmartNet call) or AM (the airband), through
 * [AudioDemod]. FM has that class's own noise squelch; AM is opened by the carrier's level above the noise around it.
 * Pure (sound goes to a callback): unit-tested.
 */
class AnalogVoice(private val turn: SdrTurn, private val what: String) {

    /** [seconds] of voice heard, and why it ended. [bare]: a carrier with nothing on it; [steady]: never quiet for the whole time. */
    class Heard(val seconds: Double, val snrDb: Int, val bare: Boolean, val steady: Boolean)

    /** Sound at [AudioDemod.audioRate] from the channel at [hz], at most [maxS]; it waits [startS] for a first carrier, then ends [quietS] after the last. */
    fun play(hz: Long, mode: AudioDemod.Mode, startS: Double, quietS: Double, maxS: Double, gain: Int, onOpen: () -> Unit = {},
             out: (ShortArray, Int) -> Unit): Heard {
        val none = Heard(0.0, 0, bare = false, steady = false)
        if (!turn.tune(hz - OFFSET_HZ, what)) return none
        val rate = turn.sdr.sampleRate
        val am = mode == AudioDemod.Mode.AM
        var open = false; var bare = false
        var level = 0.0; var levelN = 0
        val demod = AudioDemod(mode, OFFSET_HZ, rate) { pcm, n ->
            // Closed: silence, so the speaker keeps its pace and speech after a short gap isn't clipped.
            if (am && !open) pcm.fill(0, 0, n)
            out(pcm, n)
        }
        if (am) demod.tap = { v -> if (open) { level += abs(v); levelN++ } }
        val iq = ByteArray(SNR_SAMPLES * 2); var have = 0; var snr = 0; var best = 0
        var t = 0L; var voice = 0L; var openAt = -1L; var gaps = 0
        turn.stream(what, gain) { buf, count ->
            if (am) {
                val n = minOf(iq.size - have, count * 2)
                System.arraycopy(buf, 0, iq, have, n); have += n
                if (have == iq.size) {
                    have = 0
                    snr = RadioWatch.channelSnrDb(RadioWatch.powerSpectrum(iq, SNR_SAMPLES), rate, OFFSET_HZ, 8_000)
                    val was = open
                    open = snr >= if (open) CLOSE_DB else OPEN_DB
                    if (was && !open) gaps++
                    if (open) best = maxOf(best, snr)
                }
            }
            demod.feed(buf, count)
            t += count
            if (!am) open = demod.open
            if (open) { if (voice == 0L) onOpen(); voice += count; openAt = t }
            // A bare carrier (a spur, an instrument landing beam between idents) has nothing to hear.
            if (am && levelN >= BARE_S * demod.audioRate) { if (level / levelN < BARE_LEVEL) bare = true; level = 0.0; levelN = 0 }
            !bare && t < maxS * rate && (if (openAt < 0) t < startS * rate else t - openAt < quietS * rate)
        }
        return Heard(if (bare) 0.0 else voice.toDouble() / rate, best, bare, steady = gaps == 0 && t >= maxS * rate)
    }

    companion object {
        const val OFFSET_HZ = 250_000L
        /** About 34 ms at 1.92 MS/s: the carrier's level is looked at this often. */
        private const val SNR_SAMPLES = 65_536
        internal const val OPEN_DB = 10
        private const val CLOSE_DB = 7
        private const val BARE_S = 2.0
        /** Mean modulation (0 to 1) under this is no voice, only the receiver's own hum. */
        private const val BARE_LEVEL = 0.02
    }
}

/**
 * The aviation band, 118-137 MHz: finds who is talking and plays it, one transmission after the other, for police and
 * rescue helicopters calling each other and the tower. Frequencies typed in Settings are watched instead of the whole
 * band. A channel that never stops (recorded weather, a spur) is left alone for a while.
 */
class AirbandWatch(
    private val turn: SdrTurn,
    /** The frequencies typed in Settings; empty: the whole band. */
    private val typed: () -> List<Long>,
    /** Plays the channel at this frequency; the level it had in the scan. */
    private val play: (Long, Int) -> AnalogVoice.Heard,
) {
    private val skipUntil = HashMap<Long, Long>()
    private var clockS = 0.0

    fun run() {
        turn.sdr.setSampleRate(P25Demod.SAMPLE_RATE)
        turn.log("airband: listening between 118 and 137 MHz, AM")
        val plan = P25Hunt.plan(listOf(BAND))
        var played = 0; var scans = 0; var peak = 0f; var steady = 0; var bare = 0
        val from = System.nanoTime()
        while (!turn.stop()) {
            clockS = System.nanoTime() / 1e9
            turn.sdr.setGain(P25Hunt.DEFAULT_GAIN)
            val mine = typed()
            turn.status("airband · listening" + if (mine.isEmpty()) "" else " on ${mine.size} frequencies")
            val steps = if (mine.isEmpty()) plan else centres(mine)
            val scan = P25Hunt.scan(turn.sdr, steps, turn.stop, AnalogVoice.OPEN_DB.toDouble()) ?: break
            scans++; peak = maxOf(peak, scan.peakDb)
            if (scan.unlocked + scan.short == steps.size) { turn.log("airband: no samples or no lock on any step"); turn.pause(2_000); continue }
            val c = pick(scan.found, mine) ?: continue
            val heard = play(c.hz, c.snrDb.toInt())
            if (heard.bare) bare++
            if (heard.steady) steady++
            if (heard.seconds > 0) played++
            if (heard.bare || heard.steady) skipUntil[channel(c.hz)] = (clockS + SKIP_S).toLong()
            else if (heard.seconds == 0.0) skipUntil[channel(c.hz)] = (clockS + MISSED_S).toLong()
        }
        turn.log("airband: turn over or stopped after %.0f s: $scans scans, highest point %.0f dB, $played transmissions played, $steady channels never quiet, $bare without voice"
            .format(java.util.Locale.US, (System.nanoTime() - from) / 1e9, peak))
    }

    /** The strongest channel on the air that isn't being left alone; a typed frequency plays as typed. */
    internal fun pick(found: List<P25Hunt.Candidate>, mine: List<Long>): P25Hunt.Candidate? =
        P25Hunt.strongest(found.filter { it.hz in BAND }).mapNotNull { c ->
            if (mine.isEmpty()) c else mine.minByOrNull { abs(it - c.hz) }?.takeIf { abs(it - c.hz) <= NEAR_HZ }?.let { c.copy(hz = it) }
        }.firstOrNull { (skipUntil[channel(it.hz)] ?: 0L) <= clockS }

    companion object {
        val BAND = 118_000_000L..137_000_000L
        /** A dongle's crystal may be off by this much. */
        private const val NEAR_HZ = 8_000L
        private const val SKIP_S = 600.0
        private const val MISSED_S = 5.0

        /** Tuned centres that cover [mine], each frequency away from the receiver's own spike in the middle. */
        internal fun centres(mine: List<Long>): List<Long> {
            val out = ArrayList<Long>()
            for (hz in mine.sorted()) if (out.none { hz - it in 100_000L..700_000L }) out += hz - AnalogVoice.OFFSET_HZ
            return out
        }

        /** The channel [hz] belongs to: the 25/3 kHz steps the band is cut in. */
        internal fun channel(hz: Long): Long = ((hz * 3 / 25_000.0).roundToLong() * 25_000.0 / 3).roundToLong()
    }
}
