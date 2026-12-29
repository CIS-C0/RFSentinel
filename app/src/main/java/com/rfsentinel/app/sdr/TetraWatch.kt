package com.rfsentinel.app.sdr

/**
 * The TETRA handset band (380-385 MHz, or another 5 MHz the user chose) watched nonstop on one dongle, instead of a 64 ms look per sweep. An idle TETRA
 * radio only sends a short burst every few seconds; a sweep passing by catches few of them.
 *
 * At [RATE] one dongle sees half the band ([LOW] or [HIGH]); two dongles see all of it at once. One dongle watching both
 * halves swaps every [SWAP_MS]. Each look is [READS] USB reads (~64 ms, a whole TETRA frame) through [RadioWatch]'s
 * time-slot check; only bursts with TETRA's rhythm are reported (the sweep's plain-energy alerts are left to the sweep).
 * Energy only: nothing is decoded.
 *
 * [centers] is read before every look: which halves this dongle watches can change as dongles come and go.
 */
class TetraWatch(
    private val sdr: SdrDevice,
    private val centers: () -> List<Long>,
    private val label: String,
    private val config: () -> RadioWatch.Config,
    private val stop: () -> Boolean,
    private val onEvent: (RadioWatch.Event) -> Unit,
    private val log: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val hops: () -> Hops = { Hops() }
) {

    /** One dongle's hopping options (Settings, all off by default): [fast] swaps every [FAST_SWAP_MS]; [hold] stays on a hop
     *  while its bursts keep coming (up to [MAX_HOLD_MS]); [three] is used by [split]. */
    data class Hops(val three: Boolean = false, val fast: Boolean = false, val hold: Boolean = false)

    var looks = 0; private set
    var reported = 0; private set
    @Volatile var note = ""; private set

    /** Watches until [stop] or the dongle goes away. */
    fun run() {
        sdr.setSampleRate(RATE)
        sdr.setGain(GAIN_TENTHS_DB)
        sdr.resetBuffer()
        val watch = RadioWatch(learnEveryMs = CHANNEL_LEARN_MS)
        val buf = ByteArray(XFER)
        val iq = ByteArray(XFER * READS)
        val sent = HashMap<Long, Long>()
        var center = 0L; var swapAt = 0L; var turn = 0; var learnAt = clock(); var logAt = clock()
        var failed = 0; var unlocked = 0; var burstAt = Long.MIN_VALUE / 2
        // Reads go on while a look is worked out: with one plain read after another the dongle was deaf meanwhile.
        var ahead: ReadAhead? = null
        log("$label: TETRA watch, ${sdr.sampleRate} S/s, gain ${GAIN_TENTHS_DB / 10.0} dB")
        try { while (!stop() && !sdr.lost) {
            val mine = centers()
            if (mine.isEmpty()) { ahead?.close(); ahead = null; note = "$label idle"; Thread.sleep(500); center = 0L; continue }
            val now0 = clock()
            val h = hops()
            // Hold: a radio still talking on this hop keeps the dongle here, never longer than MAX_HOLD_MS so the other hops get a look.
            val holding = h.hold && now0 - burstAt < HOLD_ON_MS && now0 - swapAt < MAX_HOLD_MS
            if (center !in mine || (mine.size > 1 && now0 - swapAt >= (if (h.fast) FAST_SWAP_MS else SWAP_MS) && !holding)) {
                center = mine[turn++ % mine.size]; swapAt = now0; burstAt = Long.MIN_VALUE / 2
                ahead?.close(); ahead = null // what's queued is still the last hop's
                if (!sdr.tune(center)) { unlocked++; center = 0L; Thread.sleep(50); continue }
                repeat(sdr.settleReads) { sdr.read(buf) }
                note = "$label " + mine.joinToString(" + ") { half(it) }
            }
            val reads = ahead ?: ReadAhead(sdr, XFER).also { ahead = it }
            var got = 0
            for (i in 0 until READS) {
                val n = reads.read(buf)
                if (n <= 0) break
                System.arraycopy(buf, 0, iq, got, n); got += n
            }
            if (got < 2 * 1024) { if (++failed % 8 == 0) { ahead?.close(); ahead = null; sdr.resetBuffer() }; continue }
            failed = 0
            looks++
            val bursts = RadioWatch.burstSpectrum(iq, got / 2, sdr.sampleRate)
            watch.config = config().copy(bands = listOf(band(config())), targets = emptyList())
            val now = clock()
            for (e in watch.analyze(center, bursts.psd, sdr.sampleRate, now, bursts, USABLE_HZ)) {
                if (!e.tdma) continue
                burstAt = now
                // The same radio many times a second: a few updates a second keep the bar and the list live.
                if (e.repeat && now - (sent[e.freqHz] ?: Long.MIN_VALUE / 2) < REPEAT_EVERY_MS) continue
                sent[e.freqHz] = now
                reported++
                if (!e.repeat) log("$label: TETRA bursts ${e.mhz} MHz, ${e.snrDb} dB above the noise")
                onEvent(e)
            }
            if (now - learnAt >= LEARN_MS) { watch.sweepDone(); learnAt = now }
            if (now - logAt >= 60_000L) {
                logAt = now
                log("$label: TETRA watch: $looks looks, $reported reports, ${watch.busyChannels} always-busy channels, PLL unlocked $unlocked, USB errors ${sdr.ctlErrors}")
            }
        } } finally { ahead?.close() }
        note = ""
        log("$label: TETRA watch stopped after $looks looks, $reported reports")
    }

    companion object {
        /** Each dongle sees ±[USABLE_HZ] at this rate: two cover the band. */
        const val RATE = 2_560_000
        /** 380.0-382.4 and 382.6-385.0 MHz leave 382.4-382.6 unwatched; [MID] closes it for one dongle with three hops on. */
        const val USABLE_HZ = 1_200_000.0
        const val LOW = 381_200_000L
        const val MID = 382_500_000L
        const val HIGH = 383_800_000L
        private const val XFER = 16_384
        /** 20 × 8192 samples at [RATE]: 64 ms, more than one 56.7 ms TETRA frame. */
        private const val READS = 20
        /** One dongle for both halves: each this long (a radio sends every few seconds, so both get a chance). */
        const val SWAP_MS = 2_000L
        /** Fast hops: still several 64 ms looks per hop. */
        const val FAST_SWAP_MS = 450L
        /** Hold: a burst this recent keeps the dongle on its hop... */
        const val HOLD_ON_MS = 1_500L
        /** ...for at most this long. */
        const val MAX_HOLD_MS = 10_000L
        /** Warm-up steps: alerts start after 6 of these. */
        private const val LEARN_MS = 3_000L
        /** A channel's busy history steps this slowly so a radio's long call (a minute or more) isn't learned as always busy.
         *  Spurs and carriers have no time slots, so they're never reported here anyway. */
        private const val CHANNEL_LEARN_MS = 10_000L
        private const val REPEAT_EVERY_MS = 1_000L
        private const val GAIN_TENTHS_DB = 297

        /** The TETRA band [c] watches. */
        fun band(c: RadioWatch.Config) = c.bands.firstOrNull { it.kind == RadioWatch.Kind.TETRA } ?: RadioWatch.TETRA_BAND

        /**
         * The halves of [band] each of [n] dongles watches: one alone takes both in turn ([three]: and the middle), two take
         * one each, more stay idle. [LOW], [MID] and [HIGH] are those of 380-385 MHz.
         */
        fun split(n: Int, three: Boolean = false, band: RadioWatch.Band = RadioWatch.TETRA_BAND): List<List<Long>> {
            val shift = band.startHz - RadioWatch.TETRA_BAND.startHz
            val (low, mid, high) = listOf(LOW + shift, MID + shift, HIGH + shift)
            return List(n) { i ->
                when { n == 1 -> if (three) listOf(low, mid, high) else listOf(low, high); i == 0 -> listOf(low); i == 1 -> listOf(high); else -> emptyList() }
            }
        }

        fun half(center: Long) = "%.1f-%.1f MHz".format(java.util.Locale.US, (center - USABLE_HZ) / 1e6, (center + USABLE_HZ) / 1e6)

        /** The last TETRA radio heard nearby (any dongle, sweep included), for the main screen's bar and the beeps. */
        data class Heard(val hz: Long, val snr: Int, val at: Long, val trend: Int)
        @Volatile var heard: Heard? = null; private set

        /** A TETRA burst [e] at [now]: the bar follows the strongest radio of the last few seconds. */
        fun heard(e: RadioWatch.Event, now: Long) {
            if (!e.tdma || e.band.kind != RadioWatch.Kind.TETRA) return
            val h = heard
            if (h != null && now - h.at < HOLD_MS && e.freqHz != h.hz && e.snrDb < h.snr) return
            val trend = if (h == null || h.hz != e.freqHz || now - h.at >= HOLD_MS) 0
                else if (e.snrDb - h.snr >= 3) 1 else if (h.snr - e.snrDb >= 3) -1 else h.trend
            heard = Heard(e.freqHz, e.snrDb, now, trend)
        }

        /** The bar shows this long after the last burst. */
        const val HOLD_MS = 8_000L

        /** The bar's fill (0..1) for [snr] dB above the noise: 15 dB empty, 50 dB full. */
        fun level(snr: Int) = ((snr - 15) / 35f).coerceIn(0f, 1f)

        /** The beep rate for [snr], on the radar beeps' curve: 15 dB -> 1.3 s, 40 dB -> 0.4 s, 55 dB -> 0.06 s. */
        fun beepRssi(snr: Int) = -95 + (snr - 15) * 5 / 4
    }
}
