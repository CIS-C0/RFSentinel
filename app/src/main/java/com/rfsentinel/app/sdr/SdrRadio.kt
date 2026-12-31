package com.rfsentinel.app.sdr

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import kotlin.math.roundToInt

/**
 * An RTL-SDR dongle or a HackRF ([SdrDevice]) on an OTG cable, used while scanning as a receive-only radio-activity
 * detector ([RadioWatch]): it sweeps the public-safety bands and reports strong
 * transmissions nearby. Only signal strength per channel is measured. It has its own
 * log ([com.rfsentinel.app.util.HwLogs.sdr], Settings → External hardware → Export a hardware log).
 *
 * Or an ADS-B receiver on 1090 MHz ([ModeS], [AdsbTracker]): aircraft heard directly, no internet
 * needed, handed to [onAircraft] every few seconds. Or it finds and follows a P25 trunked-radio
 * control channel ([P25Hunt]). Or it decodes pager messages ([PagerHunt], [PagerLog]). Any mix of them ([modes]): it takes
 * turns, each of its own [turnMs].
 *
 * The radio waterfall screen ([SdrWaterfall]) gets a row per sweep, or, zoomed in with [tuneHz],
 * holds one frequency for a fast live view (the sweep and ADS-B pause meanwhile).
 */
object SdrRadio {

    private const val ACTION_PERMISSION = "com.rfsentinel.app.SDR_PERMISSION"
    private const val SAMPLE_RATE = 2_048_000
    private const val GAIN_TENTHS_DB = 297
    /** The 2.4 GHz view: 16 MHz used of each 20 MHz hop (the edges roll off), 2400 to 2496 MHz. */
    private const val WIFI_RATE = RawLook.RATE
    private val WIFI_CENTERS = (0 until 6).map { 2_408_000_000L + it * 16_000_000L }
    /** 4940-4988 MHz public-safety band, checked in the same sweep (not drawn). */
    private val PS49_CENTERS = listOf(4_948_000_000L, 4_964_000_000L, 4_980_000_000L)
    private const val PS49_READS = 6
    /** Longer than a slow hopper's test ([RawSignatures.HELD_MS]). */
    private const val LOOK_MS = 120L
    /** The parts of 2.4 GHz whose turn it isn't: long enough that Wi-Fi at full load has paused. */
    private const val GLANCE_MS = 20L
    /** HackRF background raw-signal checks: one 2.4 + 4.9 GHz pass at most this often, between radio sweeps. */
    private const val RAW_EVERY_MS = 5_000L
    private const val RAW_FOLLOW_MS = 1_500L
    private const val PORTAPACK = "PortaPack found: choose HackRF mode on its screen to use it as an SDR"
    private const val NET = "net:"             // runningDevice of a network SDR
    private const val NET_RETRY_MS = 10_000L
    private const val ERROR_RETRY_MS = 30_000L
    /** A session at least this long worked: the next silence of that dongle counts from one again ([stuck]). */
    private const val WORKED_MS = 60_000L
    /** A dongle that drops off USB and is back within this reset itself (seen: ~0.4 s, a walkie-talkie next to the antenna). */
    private const val RESET_MS = 5_000L
    /** A second reset within this: advice on the status line. */
    private const val RESET_ADVICE_MS = 5 * 60_000L
    /** Stream restarts in a row before the status line says what to try. */
    private const val STALL_ADVICE = 3
    private const val XFER = 16_384           // bytes per USB read (8192 samples)
    /** For continuous decoding: one read is ~33 ms of samples; Android before 9 caps a transfer at 16 KB. */
    private val STREAM_XFER = if (android.os.Build.VERSION.SDK_INT >= 28) 131_072 else XFER
    /** The sweep's spectra: one thread, in order; it ends by itself when nothing is swept. */
    private val spectra = java.util.concurrent.ThreadPoolExecutor(1, 1, 10, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue<Runnable>()) { r ->
        Thread(r, "sdr-spectrum").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

    private const val READS_PER_CHUNK = 8     // ~32 ms of samples per tuned chunk
    private const val SLOT_READS = 16         // ~64 ms: more than one TETRA or DMR frame, so a radio's slot is always in it
    private const val STALL_CHUNKS = 8        // chunks in a row without samples before the stream is restarted
    private const val ADSB_PUSH_MS = 2_000L
    private const val TUNED_READS = 4          // ~16 ms of samples per waterfall row
    private const val TUNED_ROW_MS = 40L       // at most ~25 rows a second
    private const val TUNED_LOG_MS = 5_000L    // "log everything": what the waterfall hears, every 5 s
    /** Frequency corrections learned per session at most: a warming crystal drifts a little, a wrong reading must not loop. */
    private const val MAX_FREQ_FIXES = 3
    private const val P25_RETRY_MS = 30_000L   // no control channel found: look again after this
    private const val P25_WEAK_RETRY_MS = 5_000L // one heard but too weak to decode: sooner, the antenna may be moving
    internal const val STAY_MS = 30_000L       // Stay on activity: the turn runs on this long after the last activity
    internal const val MAX_STAY_MS = 10 * 60_000L // ...but at most this long in all, so the other scans still get turns
    private const val PAGER_RETRY_MS = 5_000L  // no paging channel decoded: look again after this (they can be silent between pages)
    private const val INPUT_DELAY_MS = 400L    // after a grant: the radio is on the air by then
    private const val INPUT_GAP_MS = 5_000L    // at most one input check this often: each costs ~0.2 s of control channel
    private const val INPUT_READS = 16         // ~70 ms of the input
    private const val INBOUND_GAP_MS = 20_000L // the control channel's input: one listen this often (radios checking in nearby)
    private const val INBOUND_S = 1.5          // each that long: the control channel misses ~7% of its messages
    private const val IDENTIFY_S = 0.6         // sweep: listening this long to a transmission tells P25 from other radios
    private const val IDENTIFY_GAP_MS = 3_000L // at most one such check this often, so the sweep keeps its pace
    private const val P25_BONUS = 15           // decoded as P25: that much surer it's a public-safety radio
    private const val P25_MAX_CONFIDENCE = 85
    private const val KNOWN_PPM = 100e-6       // a heard / announced frequency pair further apart than this is a different channel
    /** Tire sensors: tuned this far below the channel, a multiple of [Tpms.RATE] so the centre spike lands on a null. */
    private const val TPMS_OFFSET_HZ = 512_000L
    /** Tire sensors stay in the main list this long after they were last heard. */
    const val TPMS_LIST_MS = 5 * 60_000L
    /** A key-fob jammer: the band's floor (gain taken out) this far over its usual level, while the other band's isn't. */
    private const val JAM_DB = 15.0
    private const val TPMS_DWELL_MS = 10_000L   // each band this long: a sensor sends about every 15-60 s while driving
    /** An FM station fills at least this much. */
    private const val FM_WIDTH_HZ = 100_000L
    private const val INPUT_OFFSET_HZ = 250_000L // the input this far above the tuned centre, clear of the DC spike
    private const val RAW_GAP_MS = 60_000L      // "log everything": a signal nothing named is kept at most this often, each kind of trigger
    private const val RAW_UNKNOWN_S = 1.5      // ...listening this long: the sweep waits meanwhile
    private const val RAW_BURST_S = 0.3        // ...and this long after a burst on the tire-sensor bands (plus as much before)
    private const val RAW_BURST_DB = 12.0      // ...one this strong: fainter ones are mostly noise
    private const val RECORD_GAP_MS = 20_000L  // at most one call recording this often: each costs P25Record.SECONDS of control channel
    private const val FOLLOW_START_S = 3.0     // no voice this long after tuning to a call: it isn't there (op25/dsd-neo grant timeout; radios can take 1-2 s to key up)
    private const val FOLLOW_QUIET_S = 2.0     // voice gone this long: the call is over (op25/dsd-neo hangtime; a fade isn't the end, a terminator ends it at once)
    private const val FOLLOW_MAX_MS = 120_000L // then back to the control channel regardless
    /** A call handed to the second SDR that waited longer than this is over or nearly: skipped. */
    private const val VOICE_STALE_MS = 2_000L
    private const val PRIORITY_WAIT_MS = 5_000L // a priority call that cut another: looked for this long on the control channel
    private const val PLAY_START_MS = 1_500L    // Play voice transmissions: no voice this long after tuning, it's over (or wasn't one)
    private const val PLAY_QUIET_MS = 6_000L    // the squelch shut this long after voice, back to the sweep (a reply often comes in this time)
    private const val NO_SPEECH_MS = 30_000L    // a channel left because nobody talked isn't played again for this long
    private const val HOT_MS = 120_000L         // a walkie-talkie channel played is checked often this long after: a reply plays at once
    private const val HOT_CHECK_MS = 400L       // how often, between sweep chunks (~70 ms a look)
    private const val PLAY_MAX_MS = 60_000L     // ...and at most this long, so a stuck carrier doesn't hold the sweep
    private const val STUCK_MS = 10 * 60_000L   // a channel played that long isn't played again for this long

    /** Radio rows swiped away in the list (frequency to until when): not played, and stopped if playing now. */
    private val skipUntil = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    fun skip(freqHz: Long, until: Long) { skipUntil[freqHz] = until }
    fun unskip(freqHz: Long) { skipUntil.remove(freqHz) }
    private fun skipped(freqHz: Long, now: Long) = (skipUntil[freqHz] ?: 0L) > now

    /** The hardware status line, the TETRA watch's dongles after it. */
    @Volatile var status: String = ""
        get() = tetraNote.let { t -> if (t.isEmpty()) field else if (field.isBlank()) t else "$field · $t" }
        private set
    /** Dongles watching the TETRA band ([TetraWatch]) by USB device name, [MAIN] for the first one in TETRA only. */
    private val tetraWatches = java.util.concurrent.ConcurrentHashMap<String, TetraWatch>()
    private val tetraNote get() = tetraWatches.values.map { it.note }.filter { it.isNotEmpty() }.sorted()
        .let { if (it.isEmpty()) "" else "TETRA watch · " + it.joinToString(" · ") }
    /** Extra SDRs (beyond the first) and their threads: each watches the TETRA band. */
    private val extras = java.util.concurrent.ConcurrentHashMap<String, Thread>()
    /** With TETRA watch off and P25 voice on, a second SDR (USB device name, thread) plays the calls ([launchVoice]): the first stays on the control channel. */
    @Volatile private var voiceRx: Pair<String, Thread>? = null
    /** The call handed to [voiceRx], taken as soon as it's free; [voiceBusy] while it plays one. */
    private val voiceNext = java.util.concurrent.atomic.AtomicReference<P25History.Call?>(null)
    @Volatile private var voiceBusy = false
    private const val MAIN = ""
    private val tetraOn get() = appContext?.let { com.rfsentinel.app.util.Prefs.radioTetraOn(it) } == true
    /** Settings › TETRA only: every dongle on the TETRA band, the other scans paused. */
    private val tetraOnly get() = tetraOn && appContext?.let { com.rfsentinel.app.util.Prefs.radioTetraOnly(it) } == true
    private val tetraHops get() = appContext?.let { com.rfsentinel.app.util.Prefs.radioTetraHops(it) } ?: TetraWatch.Hops()
    /** Extra dongles cover the TETRA band: the sweep leaves it to them. */
    val tetraWatched get() = extras.isNotEmpty()
    /** ADS-B messages decoded since the app started, for the main screen's messages-per-second line. */
    @Volatile var adsbMessages = 0L; private set
    /** What to watch (Settings > RTL-SDR radio); picked up at the next sweep. */
    @Volatile var config = RadioWatch.Config()
    private var receiver: BroadcastReceiver? = null
    private var onEvent: ((RadioWatch.Event) -> Unit)? = null
    @Volatile private var runningDevice: String? = null
    @Volatile private var stop = false
    /** The thread reading the dongle now; an older one still winding down stops on its own. */
    @Volatile private var worker: Thread? = null
    /** The last thread started, kept after [halt] so the next one can wait for it to let go of the dongle. */
    private var lastWorker: Thread? = null
    @Volatile private var usb: UsbManager? = null
    private var appContext: Context? = null
    /** Settings › "Log everything the RTL-SDR hears": frequencies, aircraft and capcodes in the log too (page text never). */
    private val logAll get() = appContext?.let { com.rfsentinel.app.util.Prefs.sdrLogAll(it) } == true
    private fun logHeard(text: String) = com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: heard: $text")
    private val main =android.os.Handler(android.os.Looper.getMainLooper())
    /** "RTL-SDR" or "HackRF": the plugged-in device, for the status line. */
    @Volatile private var deviceLabel = "RTL-SDR"
    private val UNPLUGGED get() = "$deviceLabel unplugged"
    /** For the reading thread: stop now (scan stopped, unplugged, or a newer thread took over). */
    private val halted get() = stop || Thread.currentThread() !== worker
    /** [short] and [color]: the hardware card's graph, coloured by the scan whose turn it was. */
    enum class Mode(val label: String, val short: String, val color: Int) {
        SWEEP("radio sweep", "Sweep", 0xFF3D7BD9.toInt()), ADSB("ADS-B", "ADS-B", 0xFFE0A33A.toInt()),
        P25("P25", "P25", 0xFF9C5BD0.toInt()), PAGER("pagers", "Pagers", 0xFF2EA6A0.toInt()),
        TPMS("tire sensors", "TPMS", 0xFFD06BA0.toInt()), SMARTNET("SmartNet", "SmartNet", 0xFF6F7BE0.toInt()),
        UAT("UAT aircraft", "UAT", 0xFFC98A1B.toInt()), AIS("AIS ships", "AIS", 0xFF3FA0C8.toInt()),
        AIRBAND("airband", "Airband", 0xFF6FA84B.toInt()),
        WEATHER("weather alerts", "Weather", 0xFFE06A4A.toInt()), APRS("APRS", "APRS", 0xFF8C9A3D.toInt()),
        ACARS("ACARS", "ACARS", 0xFF7A8CA0.toInt())
    }
    /** What the SDR does (Settings > RTL-SDR radio); with more than one it takes turns ([turnMs]). */
    @Volatile var modes: Set<Mode> = setOf(Mode.SWEEP)
    /** How long each scan's turn lasts (Settings › RTL-SDR radio); 60 s when not set. */
    @Volatile var turnMs: Map<Mode, Long> = emptyMap()
    /** The scan whose turn it is now; null when none is ticked. */
    @Volatile var mode: Mode? = null; private set
    @Volatile private var turnEnd = 0L
    @Volatile private var turnStart = 0L
    /** Settings › Stay on activity: a scan that hears something keeps the SDR ([activity]). */
    @Volatile var stayOnActivity = false
    /** This turn was lengthened by [activity]. */
    @Volatile private var stayed = false
    /** A turn starts and [activity] lengthens it under this lock (activity can come from the service's thread). */
    private val turnLock = Any()
    /** Numbers each sweep's waterfall line, unique across turns (the screen redraws a line while its number repeats). */
    private var sweepLines = 0L
    /** The scans that get turns: the trunked system alone while a talkgroup is held ([p25Hold]). */
    private val active get() = if (p25Hold != null) setOf(trunkMode) else modes
    /** The waterfall screen is open: the sweep keeps the SDR so it always draws (a held P25 talkgroup still wins). */
    private val sweepHeld get() = SdrWaterfall.listening && p25Hold == null
    /** [m] keeps the SDR: its turn, still ticked (or the waterfall holds the sweep), and the waterfall not zoomed in. */
    private fun keeps(m: Mode) = mode == m && tuneHz == null && antennaCheck == null && finder == null && !wifiBand && !reapplyNow &&
        if (sweepHeld) m == Mode.SWEEP else m in active && (active.size == 1 || System.currentTimeMillis() < turnEnd)

    /** Bias-tee or frequency correction changed: applied by the worker between turns ([reapplyNow]: cut this one short). */
    @Volatile private var reapply = false
    @Volatile private var reapplyNow = false
    /** "vid:pid/serial" or "host:port": whose learned frequency correction to use. */
    @Volatile private var deviceKey = ""
    /** The USB dongle that last dropped off, "vid:pid", and when: back within [RESET_MS] means it reset itself. */
    @Volatile private var goneId: String? = null
    @Volatile private var goneAt = 0L
    /** When the dongle came back from a reset: its next statuses say so until it runs again. */
    @Volatile private var resetAt = 0L
    private val resetting get() = System.currentTimeMillis() - resetAt < 60_000L
    /** When the last resets happened, for advice once it keeps resetting. Main thread only. */
    private val resetTimes = ArrayDeque<Long>()
    /** The status line's start after a reset: plain, or with what to do once it keeps happening. */
    @Volatile private var resetSays = ""
    /** Where the waterfall was zoomed in (and listening) when the dongle dropped off: given back if it was only a reset. */
    @Volatile private var resetTune: Pair<Long, Boolean>? = null
    private var freqFix: FreqCorrection? = null
    private var freqFixes = 0
    private var biasOn = false
    /** The ADS-B gain, kept from one ADS-B turn to the next while the dongle stays open. */
    private var adsbGain = AdsbGain()

    /** Settings › bias-tee or frequency correction changed; [afterTyping]: a moment after the typing stops, not per key. */
    fun deviceSettingsChanged(afterTyping: Boolean = false) {
        main.removeCallbacks(reapplyLater)
        if (afterTyping) main.postDelayed(reapplyLater, 2_000L) else reapplyLater.run()
    }
    private val reapplyLater = Runnable { reapply = true; reapplyNow = true }

    /** On the worker thread: the bias-tee and frequency correction from Settings. [start]: the session's first time. */
    private fun applyDeviceSettings(sdr: SdrDevice, start: Boolean) {
        reapply = false; reapplyNow = false
        val c = appContext ?: return
        val bias = com.rfsentinel.app.util.Prefs.sdrBiasTee(c)
        // Never touched unless asked: on some generic dongles GPIO 0 may be wired to something else.
        if (bias || biasOn) {
            val ok = sdr.setBiasTee(bias)
            biasOn = bias && ok
            com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: bias-tee ${if (!ok) "not supported by this SDR" else if (bias) "on" else "off"}")
        }
        val ppm = com.rfsentinel.app.util.Prefs.sdrPpm(c, deviceKey)
        if (start || kotlin.math.abs(ppm - sdr.ppm) >= 0.01) {
            val changed = !start && kotlin.math.abs(ppm - sdr.ppm) >= 0.01
            sdr.ppm = ppm
            if (start && ppm != 0.0 || changed) com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: frequency correction " + "%+.1f ppm".format(java.util.Locale.US, ppm))
            // Everything learned so far was heard through the old correction: learn it again.
            if (changed) { sweepWatch = null; p25Lock = null; p25Turns.clear(); pagerHz = null }
        }
        freqFix = if (com.rfsentinel.app.util.Prefs.sdrPpmAuto(c) && freqFixes < MAX_FREQ_FIXES) FreqCorrection(sdr.ppm) else null
    }

    /** A P25 site said where its control channel is: one reading towards the frequency correction. */
    private fun learnFrequency(heardHz: Long, announcedHz: Long?) {
        val fix = freqFix ?: return
        val c = appContext ?: return
        val ppm = fix.add(heardHz, announcedHz ?: return) ?: return
        freqFix = null
        freqFixes++
        com.rfsentinel.app.util.Prefs.setSdrPpm(c, ppm.toFloat(), deviceKey)
        com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: frequency correction learned from the P25 control channel: " +
            "%+.1f ppm (was %+.1f)".format(java.util.Locale.US, ppm, fix.appliedPpm))
        deviceSettingsChanged()
    }
    /** The scan after the current one, round the ticked ones. */
    private fun next(): Mode? = nextAfter(mode, active)
    private fun nextAfter(m: Mode?, active: Set<Mode>): Mode? =
        Mode.entries.filter { it in active }.let { l -> l.firstOrNull { it.ordinal > (m?.ordinal ?: -1) } ?: l.firstOrNull() }
    /**
     * Whose turn it is now, and the scan to give it back to later: [held] (the waterfall open) keeps the sweep and
     * remembers the scan it cut short; back from the waterfall ([resume], or [tuned]: zoomed in), that scan carries on.
     */
    /** The dongle [backId] ("vid:pid") just plugged in is the one [goneId] that dropped off at [goneAt], moments ago. */
    /** The status line's start after a reset; from the second in a few minutes ([resets]), what to do about it. */
    internal fun resetLine(label: String, resets: Int, biasTee: Boolean) =
        if (resets < 2) "$label reset itself"
        else "$label keeps resetting: keep transmitters a few metres from the antenna" + (if (biasTee) ", and turn off the bias-tee if there's no LNA" else "")

    /** The dongle (USB device name) that stopped answering while still plugged in, and how many sessions in a row. */
    @Volatile private var stuck = "" to 0

    /** Until the next try on a dongle silent [tries] times in a row: soon at first, then rarely (plugging it in again starts at once). */
    internal fun stuckWaitMs(tries: Int) = if (tries <= 2) 3_000L else if (tries <= 5) 30_000L else 300_000L

    /** The status of a dongle that is plugged in and silent. */
    internal fun stuckLine(label: String, tries: Int) = "$label: couldn't get an answer from it" +
        (if (tries <= 2) "" else ". Unplug it and plug it back in, or use a powered hub") +
        " · trying again in " + (stuckWaitMs(tries) / 1000).let { if (it < 60) "$it s" else "${it / 60} min" }

    /** The status while the sample stream stalls; after [restarts] in a row, what to try. */
    internal fun stalledLine(restarts: Int, network: Boolean) = "no samples from the SDR · restarting it" +
        if (restarts < STALL_ADVICE) "" else if (network) " · check the network to the SDR" else " · try another USB cable or port, or a powered hub"

    internal fun resetBack(goneId: String?, goneAt: Long, backId: String, now: Long) = goneId == backId && now - goneAt in 0..RESET_MS

    internal fun pickTurn(held: Boolean, mode: Mode?, tuned: Boolean, resume: Mode?, active: Set<Mode>): Pair<Mode?, Mode?> =
        if (held) Mode.SWEEP to (if (mode != Mode.SWEEP) mode else resume)
        else ((resume ?: mode?.takeIf { tuned })?.takeIf { it in active } ?: nextAfter(mode, active)) to null
    /**
     * [m] heard something worth staying for (a P25 call, a police aircraft, a page, a following car): with
     * [stayOnActivity], its turn runs on [STAY_MS] past now, up to [MAX_STAY_MS] from its start. Any thread.
     */
    fun activity(m: Mode) {
        synchronized(turnLock) {
            if (!stayOnActivity || mode != m || active.size < 2 || sweepHeld) return
            val end = stayUntil(turnEnd, turnStart, System.currentTimeMillis())
            if (end == turnEnd) return
            turnEnd = end
            if (stayed) return
            stayed = true
        }
        com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: staying on ${m.label}: activity heard")
    }
    internal fun stayUntil(turnEnd: Long, turnStart: Long, now: Long) = maxOf(turnEnd, minOf(now + STAY_MS, turnStart + MAX_STAY_MS))
    /** " · ADS-B in 40 s" while taking turns, or " · holding talkgroup 1234", for the status line. */
    private fun turnNote(): String {
        p25Hold?.let { return " · holding talkgroup $it" }
        if (sweepHeld) return if (modes.any { it != Mode.SWEEP }) " · other scans wait while the waterfall is open" else ""
        if (modes.size < 2) return ""
        val left = ((turnEnd - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
        return (if (stayed) " · staying for activity" else "") + " · ${next()?.label} in $left s"
    }
    /** P25: the control channel to go back to on its next turn, and the system the talkgroup list is for. */
    private var p25Hunt: P25Hunt? = null
    private var p25Lock: P25Hunt.Lock? = null
    private var p25Nac: Int? = null
    /** Control-channel messages decoded since the app started. */
    @Volatile var p25Messages = 0L; private set
    /** Why calls weren't played (the P25 screen). */
    val p25Missed = P25Missed()
    /** Talkgroups and calls heard on the current control channel (the P25 screen). */
    val p25Log: P25Log get() = if (trunkMode == Mode.SMARTNET) smartNetLog else p25OwnLog
    @Volatile private var p25OwnLog = P25Log()
    /** With several systems in turn: each one's own list, by network code, so coming back finds it as it was. */
    private val p25Logs = HashMap<Int, P25Log>()
    private val p25Turns = P25Turns()
    /** Settings › P25 › Several systems in turn: this long on each, 0 for off. Holding a talkgroup keeps its system. */
    private fun p25TurnMs() = if (p25Hold != null) 0L else appContext?.let { com.rfsentinel.app.util.Prefs.p25TurnMinutes(it) * 60_000L } ?: 0L
    /** The last search found no control channel in the ticked bands (the P25 screen then offers VHF). */
    @Volatile var p25Nothing = false; private set
    private val smartNetLog = P25Log()
    /** P25 or SmartNet: the trunked system followed last, whose talkgroups the screens show and Hold keeps. */
    @Volatile var trunkMode = Mode.P25; private set
    private var smartNetHz: Long? = null
    private var smartNetSystem: Int? = null
    /** Ships heard over AIS, kept between turns: their names come only every few minutes. */
    private val aisTracker = Ais.Tracker()
    /** AIS position reports heard since start. */
    @Volatile var aisMessages = 0L; private set
    /** A ship said where it is. */
    @Volatile var onShip: ((Ais.Ship) -> Unit)? = null
    /** A weather radio alert header came through. */
    @Volatile var onWeather: ((Same.Alert) -> Unit)? = null
    /** An APRS station said where it is. */
    @Volatile var onAprs: ((Aprs.Position) -> Unit)? = null
    /** APRS frames heard since start. */
    @Volatile var aprsMessages = 0L; private set
    /** The APRS channel where you are (the service sets it from the app's region). */
    @Volatile var aprsHz = Aprs.NORTH_AMERICA_HZ
    /** The ACARS channels where you are (the service sets them from the app's region). */
    @Volatile var acarsHz = Acars.NORTH_AMERICA
    /** Aircraft messages, in memory only like pages and shown with them; apart, so neither pushes the other's out. */
    val acarsLog = PagerLog()
    /** What each aircraft receiver heard last, and when: one's turn doesn't wipe the other's list. */
    private val aircraftHeard = HashMap<Mode, Triple<Long, List<com.rfsentinel.app.online.PoliceAircraft.Plane>, List<String>>>()
    /** Pages heard, in memory only (the Pager messages screen). */
    val pagerLog = PagerLog()
    /** The paging channel to go back to on its next turn. */
    private var pagerHz: Long? = null
    /** The Pager messages screen's chosen channel in Hz; 0 for all of them. */
    @Volatile var pagerChannel = 0L
    /** A page that wasn't ignored, for the watch alerts. */
    @Volatile var onPagerPage: ((PagerLog.Page) -> Unit)? = null
    /** A tire-pressure sensor heard (Settings › RTL-SDR radio › Tire sensors): kept in memory only, for the follow check. */
    @Volatile var onTpms: ((Tpms.Reading) -> Unit)? = null
    /** Remotes, key fobs and weather sensors heard on the tire-sensor bands. */
    @Volatile var onSubGhz: ((SubGhz.Message) -> Unit)? = null
    /** A band whose floor jumped [JAM_DB]+ over its usual level for two turns in a row: MHz, dB over. */
    @Volatile var onJammer: ((Double, Double) -> Unit)? = null
    class SubSeen(val message: SubGhz.Message, val mhz: Double, val firstSeen: Long, val lastSeen: Long, val count: Int)
    /** A radio's last GPS position, for the main list: [metres] from you when it came (null: your position unknown). */
    class FixSeen(val fix: RadioFix, val metres: Double?, val lastSeen: Long)
    /** By list row key ([radioFixKey]), filled by the scan service. */
    val radioFixes = java.util.concurrent.ConcurrentHashMap<String, FixSeen>()
    /** One row per radio (one for a DMR radio whose id wasn't sent); also its alert and mute key. */
    fun radioFixKey(f: RadioFix) = "radiogps:${f.system}:${f.radio ?: "?"}"
    /** Remotes, key fobs and sensors of the last [TPMS_LIST_MS] (the main list), by protocol and ID. */
    val subGhzRecent = java.util.concurrent.ConcurrentHashMap<String, SubSeen>()
    /** Tire-sensor messages decoded since the app started. */
    @Volatile var tpmsMessages = 0L; private set
    /** Tire sensors decoded since the app started (keys only, never logged): shown in the status so a working decoder is visible. */
    private val tpmsSensors = java.util.Collections.synchronizedSet(HashSet<String>())
    /** A tire sensor heard lately, for the main list: its last reading (pressure and temperature kept from an earlier one if this one has none). */
    class TpmsSeen(val reading: Tpms.Reading, val firstSeen: Long, val lastSeen: Long, val count: Int)
    /** Per sensor key, in memory only. */
    val tpmsRecent = java.util.concurrent.ConcurrentHashMap<String, TpmsSeen>()
    /** A call started on this talkgroup (the service alerts on watched ones). */
    @Volatile var onP25Call: ((Int) -> Unit)? = null
    /** Settings › RTL-SDR radio: after a call starts, briefly listen where its radio transmits (the site's input). */
    @Volatile var p25Inputs = false
    /** A call's radio heard on the input: [snrDb] above the noise, so close to you (the call, its input frequency). */
    @Volatile var onP25Input: ((P25History.Call, Long, Int) -> Unit)? = null
    /** A radio heard calling the site on the control channel's input, nobody talking: who, how strong, its talkgroup if known. */
    @Volatile var onP25Nearby: ((P25Tsbk.Inbound, Int, Int?) -> Unit)? = null
    /** A radio's own GPS position: [system] P25 (LRRP data) or DMR (GPS Info), [radio] its id when known, [relayed] sent on by the site. */
    data class RadioFix(val system: String, val radio: Int?, val lat: Double, val lon: Double, val radiusM: Double?, val relayed: Boolean = false,
                        /** What sent it, when it isn't a two-way radio ("Law enforcement vessel · NAME"). */ val label: String? = null)
    @Volatile var onRadioPosition: ((RadioFix) -> Unit)? = null
    /** Settings › RTL-SDR radio: save the radio signal of clear calls ([P25Record]). */
    @Volatile var p25Record = false
    /** Settings › RTL-SDR radio › Save played calls: each P25 call and sweep transmission played is kept ([P25Record.speechFiles]). */
    @Volatile var saveCalls = true
    /** Settings › Listen to P25 voice: which clear calls to play live ([P25Follow]). */
    enum class Listen { OFF, WATCHED, ALL }
    @Volatile var p25Listen = Listen.OFF
    /** Settings › Radio sweep › Play voice transmissions: a new transmission is tuned to and played until it goes quiet. */
    @Volatile var sweepListen = false
    /** Settings › Radio sweep › Record voice transmissions: followed the same way and saved, played aloud only with [sweepListen]. */
    @Volatile var sweepRecord = false
    /** Settings › Radio sweep › Skip transmissions without speech: one played or recorded where nobody talks ([SpeechCheck]) is left. */
    @Volatile var sweepSpeechOnly = false
    /** The watched talkgroups (Settings › Watch these talkgroups). */
    @Volatile var p25Watched = P25Log.Watched()
    /** P25 talkgroups › long-press › Priority: their calls play first, and cut a call of another talkgroup that is playing. */
    @Volatile var p25Priority: Set<Int> = emptySet()
    /** P25 talkgroups › long-press › Never play: their calls are listed and alerted on, never played (unless held). */
    @Volatile var p25Lockout: Set<Int> = emptySet()
    /** A priority talkgroup whose call cut the one playing: followed when the control channel names its channel again, for a few seconds. */
    private var p25Wanted: Pair<Int, Long>? = null

    /** [tg] is watched, or is a patch carrying a watched talkgroup. */
    private fun p25IsWatched(tg: Int?) = tg in p25Watched || p25Log.members(tg).any { it in p25Watched }
    /** [tg] is a priority, or is a patch carrying one. */
    private fun p25IsPriority(tg: Int?) = tg != null && (tg in p25Priority || p25Log.members(tg).any { it in p25Priority })
    /** Never played: the talkgroup, or every talkgroup of the patch. */
    private fun p25LockedOut(tg: Int?) = tg != null && (tg in p25Lockout || p25Log.members(tg).let { m -> m.isNotEmpty() && m.all { it in p25Lockout } })

    /** P25 talkgroups › Mute: no call is played, the SDR stays on the control channel. */
    @Volatile var p25Mute = false
    /**
     * P25 talkgroups › Hold: only this talkgroup's clear calls play (whatever Listen is set to, with no length limit),
     * the SDR stays on P25 (no sweep or ADS-B turns), and recordings pause; the input check stays on for its calls.
     * Until released (null) or scanning stops.
     */
    @Volatile var p25Hold: Int? = null
        set(tg) {
            field = tg
            if (tg != null) onAircraft?.invoke(emptyList(), emptyList()) // no ADS-B while held
        }
    /** The call playing now (the P25 screen marks it), or null. */
    @Volatile var p25Playing: P25History.Call? = null; private set
    private var speaker: android.media.AudioTrack? = null
    /**
     * The waterfall screen zoomed in: hold this frequency instead of sweeping (or receiving ADS-B),
     * until set back to null. Picked up within a chunk.
     */
    @Volatile var tuneHz: Long? = null
    /** The waterfall's Listen: play [tuneHz] through the speaker ([AudioDemod]) while it's held. */
    @Volatile var listen = false
    /**
     * The Radio waterfall's "Antenna check": set to get one reading of the FM radio band (on the air everywhere) and of the
     * 7 weather-radio channels (162.400-162.550 MHz, United States only: Canada's went off the air in March 2026), then the
     * scans carry on. Called on the SDR's thread.
     */
    @Volatile var antennaCheck: ((AntennaReading) -> Unit)? = null
    /**
     * The Radio waterfall's "Find a remote's frequency" (like a Flipper Zero's frequency analyzer): while set, the SDR hops
     * the bands remotes use ([FINDER_CENTERS]) and hands it each signal that stands out: where this dongle hears it (Hz)
     * and how far above the noise (dB); (0, 0) once, when it's ready for the button to be pressed. Called on the SDR's thread.
     */
    @Volatile var finder: ((Long, Int) -> Unit)? = null
    /**
     * The Radio waterfall's 2.4 GHz view (like a Flipper's or a Wi-Fi analyzer's): while set, a HackRF sweeps 2400-2496 MHz
     * in [WIFI_CENTERS] hops at 20 MS/s, a row per sweep (peak hold, so short Wi-Fi, Bluetooth and drone bursts show).
     * An RTL-SDR can't reach it: the view is then drawn from the phone's own Wi-Fi and Bluetooth scans instead.
     */
    @Volatile var wifiBand = false

    /** The HackRF's raw-signal history: the 2.4 GHz view and the background checks between sweeps share it. */
    private val hackRaw = RawSignatures.Watch("HackRF", longLooks = true)
    private var lastRawMs = 0L
    /**
     * The strongest FM station and weather channel, and how far each stands above the noise; [ok] false when the tuner
     * or the samples failed.
     * shortcut: the 20 / 8 dB steps are not calibrated on real antennas, adjust them from testers' hardware logs.
     */
    data class AntennaReading(val fmHz: Long, val fmDb: Int, val weatherHz: Long, val weatherDb: Int, val ok: Boolean = true) {
        /** What it says about the antenna, in words. */
        val verdict: String get() {
            if (!ok) return "The SDR gave no reading. Try again."
            val fm = "FM radio %.1f MHz: %d dB above the noise.".format(java.util.Locale.US, fmHz / 1e6, fmDb)
            val weather = if (weatherDb >= 8) "\nWeather radio %.3f MHz: %d dB above the noise.".format(java.util.Locale.US, weatherHz / 1e6, weatherDb) else ""
            return when {
                maxOf(fmDb, weatherDb) >= 20 -> "The antenna and SDR receive well.\n\n$fm$weather"
                maxOf(fmDb, weatherDb) >= 8 -> "Stations are heard, but weak. Pull the antenna out fully, or try near a window or outside.\n\n$fm$weather"
                else -> "No station heard. Check that the antenna is screwed on and its cable is plugged into the SDR. " +
                    "A filter that blocks FM radio also hides these stations."
            }
        }
    }
    internal val WEATHER_HZ = (0 until 7).map { 162_400_000L + it * 25_000L }
    /** Chunk centres covering FM radio, 87.5 to 108 MHz.
     *  shortcut: not Japan's 76-95 MHz band, add its chunks if a tester there asks. */
    private val FM_CENTERS = (0 until 13).map { 88_300_000L + it * 1_600_000L }
    /**
     * Where remotes send (car keys, garage openers, sensors), each tuned a little off so the usual channels clear the
     * centre spike: 300 / 303.875 / 304.25, 310, 315, 318, 390, 418, 433.92 / 434.42, 868.35 and 915 MHz.
     */
    private val FINDER_CENTERS = listOf(300_400_000L, 303_600_000L, 310_400_000L, 315_400_000L, 318_400_000L,
        390_400_000L, 418_400_000L, 434_200_000L, 868_000_000L, 915_400_000L)
    private const val FINDER_READS = 15         // ~60 ms a look, in 4 ms spectra: all of them in under a second
    private const val FINDER_MIN_DB = 15.0      // a remote pressed near the antenna stands far above this

    /** Learned channels for the sweep, kept while the waterfall zooms in and out (new per device). */
    private var sweepWatch: RadioWatch? = null
    /** An SDR is plugged in and being read. */
    val running: Boolean get() = runningDevice != null
    /** Where you are (latitude, longitude), to drop impossible aircraft positions. */
    @Volatile var location: (() -> Pair<Double, Double>?)? = null
    /** Aircraft with a position, and addresses heard without one, every couple of seconds in ADS-B mode. */
    @Volatile var onAircraft: ((List<com.rfsentinel.app.online.PoliceAircraft.Plane>, List<String>) -> Unit)? = null

    fun isSdr(d: UsbDevice) = RtlSdr.isRtlSdr(d.vendorId, d.productId) || HackRf.isHackRf(d.vendorId, d.productId)
    fun labelOf(d: UsbDevice) = if (HackRf.isHackRf(d.vendorId, d.productId)) "HackRF" else "RTL-SDR"

    @Synchronized
    fun start(context: Context, events: (RadioWatch.Event) -> Unit) {
        val app = context.applicationContext
        appContext = app
        onEvent = events
        if (receiver == null) {
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    when (intent.action) {
                        // Just plugged in: Android's "Open RF Sentinel?" prompt comes first; ask ourselves only if it didn't help.
                        UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                            deviceOf(intent)?.let { d ->
                                if (resetBack(goneId, goneAt, "%04x:%04x".format(d.vendorId, d.productId), System.currentTimeMillis())) {
                                    resetAt = System.currentTimeMillis(); goneId = null
                                    resetTimes.addLast(resetAt)
                                    while (resetAt - resetTimes.first() > RESET_ADVICE_MS) resetTimes.removeFirst()
                                    resetSays = resetLine(deviceLabel, resetTimes.size, appContext?.let { com.rfsentinel.app.util.Prefs.sdrBiasTee(it) } == true)
                                    // Still zoomed in (the screen stayed open): the run picks it up again, nothing to give back.
                                    if (tuneHz != null) resetTune = null
                                    com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel dropped off USB and came back: it reset itself (a strong signal close to the antenna, or a power dip) - reconnecting")
                                    if (resetTimes.size > 1) com.rfsentinel.app.util.HwLogs.sdr.log("$resetSays (${resetTimes.size} resets in a few minutes)")
                                    status = "$resetSays · reconnecting…"
                                }
                            }
                            connect(app, ask = false)
                            main.postDelayed({ if (receiver != null) connect(app) }, com.rfsentinel.app.usb.UsbAttachActivity.ATTACH_GRACE_MS)
                        }
                        ACTION_PERMISSION, com.rfsentinel.app.usb.UsbAttachActivity.ACTION_READY -> connect(app)
                        UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                            val d = deviceOf(intent)
                            if (d != null && d.deviceName == runningDevice) {
                                com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel dropped off USB (unplugged, or it reset itself)")
                                droppedOff(); halt(UNPLUGGED); clearUnpluggedSoon()
                            }
                            else if (d != null && status == PORTAPACK) status = ""
                            // Between two tries on a silent one: its status said "trying again".
                            else if (d != null && d.deviceName == stuck.first && runningDevice == null) { stuck = "" to 0; droppedOff(); status = UNPLUGGED; clearUnpluggedSoon() }
                            else if (d != null && extras.remove(d.deviceName) != null) com.rfsentinel.app.util.HwLogs.sdr.log("TETRA watch: an extra SDR was unplugged")
                        }
                    }
                }
            }
            ContextCompat.registerReceiver(app, r, IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                addAction(ACTION_PERMISSION)
                addAction(com.rfsentinel.app.usb.UsbAttachActivity.ACTION_READY)
            }, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiver = r
        }
        connect(app)
    }

    @Synchronized
    fun stop(context: Context) {
        receiver?.let { runCatching { context.applicationContext.unregisterReceiver(it) } }
        receiver = null
        halt("")
        onEvent = null
        tuneHz = null
        listen = false
        p25Hold = null
    }

    @Synchronized
    private fun halt(newStatus: String) {
        stop = true
        worker = null
        runningDevice = null
        status = newStatus
    }

    /** The running USB dongle just went away: remembered, to tell a reset (back at once) from an unplug. */
    private fun droppedOff() { goneId = deviceKey.substringBefore('/'); goneAt = System.currentTimeMillis(); resetTune = tuneHz?.let { it to listen } }

    /** The waterfall screen is closing (Android's USB prompt after a reset can close it): keep its frequency for [screenOpened]. */
    fun screenClosed() { if (resetting) tuneHz?.let { resetTune = it to listen } }

    /** The waterfall screen is open: back on the frequency it held before the dongle reset itself. */
    fun screenOpened() {
        val back = resetTune?.takeIf { resetting && tuneHz == null }
        resetTune = null
        if (back == null) return
        tuneHz = back.first; listen = back.second
        com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: back on " + "%.4f MHz".format(java.util.Locale.US, back.first / 1e6) + " after the reset")
    }

    /** "RTL-SDR unplugged" stays a little, then leaves the hardware status (unless it came back). */
    private fun clearUnpluggedSoon() = main.postDelayed({ if (status == UNPLUGGED) status = "" }, 15_000L)

    /** Whether the dongle [name] is no longer plugged in (no unplug notice needed). A network SDR never is: its socket says when it's lost. */
    private fun gone(name: String): Boolean = !name.startsWith(NET) &&
        runCatching { usb?.deviceList?.values?.none { it.deviceName == name } }.getOrNull() == true

    private fun deviceOf(intent: Intent): UsbDevice? =
        if (android.os.Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)

    /** [ask]: false right after a plug-in, while Android's own prompt may still give access. */
    @Synchronized
    private fun connect(context: Context, ask: Boolean = true) {
        val mgr = context.getSystemService(UsbManager::class.java) ?: return
        usb = mgr
        val all = runCatching { mgr.deviceList.values.toList() }.getOrDefault(emptyList())
        val d = com.rfsentinel.app.usb.UsbPick.pick(context, com.rfsentinel.app.usb.UsbPick.Kind.SDR, all)
        runningDevice?.let { name ->
            if (name.startsWith(NET)) {
                if (d == null) return
                // A plugged-in SDR takes over from the network one.
                com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: a USB SDR is plugged in - using it instead")
                halt("")
            } else {
                if (!gone(name)) { connectExtras(context, mgr, all, name); return }
                // Unplugged without the system saying so: let that one go so the dongle can start again.
                com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: $name is gone - starting over")
                halt("")
            }
        }
        if (d == null) {
            val net = RtlTcp.parse(com.rfsentinel.app.util.Prefs.networkSdr(context))
            if (net != null) connectNet(net.first, net.second)
            else if (all.any { HackRf.isPortaPackMenu(it.vendorId, it.productId) }) {
                if (status != PORTAPACK) com.rfsentinel.app.util.HwLogs.sdr.log("PortaPack plugged in but in its own menu (1d50:6018): it is an SDR only in HackRF mode")
                status = PORTAPACK
            }
            else com.rfsentinel.app.usb.UsbPick.waitingFor(context, com.rfsentinel.app.usb.UsbPick.Kind.SDR, all)?.let {
                status = "SDR: waiting for $it, picked in Settings"
            }
            return
        }
        deviceLabel = labelOf(d)
        if (!mgr.hasPermission(d)) {
            com.rfsentinel.app.util.HwLogs.sdr.log("%04x:%04x ($deviceLabel) plugged in - asking for USB access".format(d.vendorId, d.productId))
            status = if (resetting) "$resetSays - allow USB access on the prompt to reconnect"
                else "$deviceLabel found - allow USB access on the prompt; if it lists apps, pick RF Sentinel › Always so it reconnects by itself"
            if (!ask) return
            val pi = PendingIntent.getBroadcast(context, 2, Intent(ACTION_PERMISSION).setPackage(context.packageName), PendingIntent.FLAG_MUTABLE)
            runCatching { mgr.requestPermission(d, pi) }
            return
        }
        // An extra one winding down (its TETRA watch was stopped): let it go before it becomes the first.
        extras.remove(d.deviceName)?.join(2_000)
        val conn = openUsb(mgr, d) ?: run {
            val wait = stuckAgain(d.deviceName, worked = false)
            com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: couldn't open it, next try in ${wait / 1000} s")
            main.postDelayed({ if (receiver != null) connect(context) }, wait)
            return
        }
        deviceKey = "%04x:%04x/%s".format(d.vendorId, d.productId, runCatching { d.serialNumber }.getOrNull().orEmpty())
        launch(d.deviceName, "%04x:%04x".format(d.vendorId, d.productId), { conn.close() }) { device(conn, d) }
        connectExtras(context, mgr, all, d.deviceName)
    }

    /** Null when it can't be opened: Android also throws when it went away since it was listed. */
    private fun openUsb(mgr: UsbManager, d: UsbDevice) = runCatching { mgr.openDevice(d) }.getOrNull()

    /** The dongle [name] is plugged in but silent, [worked]: after a session that ran. Its status, and how long until the next try. */
    private fun stuckAgain(name: String, worked: Boolean): Long {
        val tries = if (stuck.first == name && !worked) stuck.second + 1 else 1
        stuck = name to tries
        status = stuckLine(deviceLabel, tries)
        return stuckWaitMs(tries)
    }

    private fun device(conn: android.hardware.usb.UsbDeviceConnection, d: UsbDevice): SdrDevice =
        if (HackRf.isHackRf(d.vendorId, d.productId)) HackRf(conn, d, com.rfsentinel.app.util.HwLogs.sdr::log) {
            appContext?.let { com.rfsentinel.app.util.Prefs.hackRfGain(it) }
        } else RtlSdr(conn, d, com.rfsentinel.app.util.HwLogs.sdr::log)

    /**
     * The SDRs plugged in besides [first] watch the TETRA band nonstop ([TetraWatch]) while Detect TETRA radios is on. Two RTL-SDR
     * Blog V3s have the same USB ID, so they're told apart by their USB device name. Access is asked for one at a time.
     */
    private fun connectExtras(context: Context, mgr: UsbManager, all: List<UsbDevice>, first: String) {
        if (!tetraOn) { connectVoice(context, mgr, all, first); return }
        for (x in com.rfsentinel.app.usb.UsbPick.candidates(com.rfsentinel.app.usb.UsbPick.Kind.SDR, all)) {
            if (x.deviceName == first || extras.containsKey(x.deviceName) || x.deviceName == voiceRx?.first) continue
            if (!mgr.hasPermission(x)) {
                com.rfsentinel.app.util.HwLogs.sdr.log("TETRA watch: a second ${labelOf(x)} is plugged in - asking for USB access")
                val pi = PendingIntent.getBroadcast(context, 3, Intent(ACTION_PERMISSION).setPackage(context.packageName), PendingIntent.FLAG_MUTABLE)
                runCatching { mgr.requestPermission(x, pi) }
                return
            }
            val conn = openUsb(mgr, x) ?: run { com.rfsentinel.app.util.HwLogs.sdr.log("TETRA watch: couldn't open the second ${labelOf(x)}"); null } ?: continue
            launchExtra(x, conn)
        }
    }

    private fun launchExtra(d: UsbDevice, conn: android.hardware.usb.UsbDeviceConnection) {
        val name = d.deviceName
        val rx = "RX${extras.size + 2}"
        val t = Thread({
            val me = Thread.currentThread()
            var worked = false
            try {
                val sdr = device(conn, d)
                if (!sdr.open()) { com.rfsentinel.app.util.HwLogs.sdr.log("TETRA watch: $rx (${labelOf(d)}) couldn't start (see the USB log)"); return@Thread }
                val w = TetraWatch(sdr, { centersFor(name) }, rx, { config }, { stop || extras[name] !== me || !tetraOn || gone(name) },
                    { e -> onEvent?.invoke(e) }, com.rfsentinel.app.util.HwLogs.sdr::log, hops = { tetraHops })
                tetraWatches[name] = w
                worked = true
                w.run()
                if (!sdr.lost && !gone(name)) sdr.close()
            } catch (e: Exception) {
                com.rfsentinel.app.util.HwLogs.sdr.log("TETRA watch: $rx stopped: ${com.rfsentinel.app.util.HwLog.describe(e)}")
            } finally {
                tetraWatches.remove(name)
                runCatching { conn.close() }
                extras.remove(name, me)
                // TETRA watch turned off: the dongle can play P25 calls instead.
                if (!tetraOn && !stop && !gone(name)) main.post { voiceSettingsChanged() }
                // It ran and then failed, still plugged in: one more go (none after a failed start).
                else if (worked && !stop && !gone(name)) main.postDelayed({ tetraSettingsChanged() }, ERROR_RETRY_MS)
            }
        }, "tetra-sdr")
        extras[name] = t
        t.start()
    }

    /** P25 voice wanted from a second SDR: TETRA watch off (it has the extra dongles then), P25 on, and calls to play. */
    private fun voiceWanted() = !tetraOn && Mode.P25 in modes && (p25Listen != Listen.OFF || p25Hold != null)

    /** The first SDR other than [first] plays P25 calls ([launchVoice]) while [voiceWanted]. Access is asked for once it is. */
    private fun connectVoice(context: Context, mgr: UsbManager, all: List<UsbDevice>, first: String) {
        if (voiceRx != null || !voiceWanted()) return
        val x = com.rfsentinel.app.usb.UsbPick.candidates(com.rfsentinel.app.usb.UsbPick.Kind.SDR, all)
            .firstOrNull { it.deviceName != first && !extras.containsKey(it.deviceName) } ?: return
        if (!mgr.hasPermission(x)) {
            com.rfsentinel.app.util.HwLogs.sdr.log("P25 voice: a second ${labelOf(x)} is plugged in - asking for USB access")
            val pi = PendingIntent.getBroadcast(context, 3, Intent(ACTION_PERMISSION).setPackage(context.packageName), PendingIntent.FLAG_MUTABLE)
            runCatching { mgr.requestPermission(x, pi) }
            return
        }
        val conn = openUsb(mgr, x) ?: run { com.rfsentinel.app.util.HwLogs.sdr.log("P25 voice: couldn't open the second ${labelOf(x)} - the first one plays calls"); return }
        launchVoice(x, conn)
    }

    /**
     * The second SDR waits for a call the first one hands it from the control channel ([voiceNext]) and plays it ([followCall]):
     * the control channel isn't left, so no grant is missed meanwhile and a priority call can cut in at once.
     * Gone (unplugged, failed, not wanted): the first one plays calls again.
     */
    private fun launchVoice(d: UsbDevice, conn: android.hardware.usb.UsbDeviceConnection) {
        val name = d.deviceName
        val t = Thread({
            val me = Thread.currentThread()
            var out: android.media.AudioTrack? = null
            var played = 0
            var worked = false
            try {
                val sdr = device(conn, d)
                if (!sdr.open()) { com.rfsentinel.app.util.HwLogs.sdr.log("P25 voice: RX2 (${labelOf(d)}) couldn't start (see the USB log) - the first SDR plays calls"); return@Thread }
                sdr.setSampleRate(P25Demod.SAMPLE_RATE); sdr.setGain(GAIN_TENTHS_DB)
                out = newSpeaker()
                com.rfsentinel.app.util.HwLogs.sdr.log("P25 voice: RX2 (${labelOf(d)}) plays calls, the first SDR stays on the control channel")
                worked = true
                val quit = { stop || voiceRx?.second !== me || sdr.lost || !voiceWanted() || gone(name) }
                while (!quit()) {
                    val call = voiceNext.getAndSet(null)
                    if (call == null) { Thread.sleep(50); continue }
                    if (System.currentTimeMillis() - call.time > VOICE_STALE_MS) continue
                    voiceBusy = true
                    try { if (followCall(sdr, call, quit, "RX2", out)) played++ } finally { voiceBusy = false }
                }
                if (!sdr.lost && !gone(name)) sdr.close()
            } catch (e: Exception) {
                com.rfsentinel.app.util.HwLogs.sdr.log("P25 voice: RX2 failed: ${com.rfsentinel.app.util.HwLog.describe(e)}")
            } finally {
                voiceBusy = false; voiceNext.set(null)
                runCatching { out?.release() }
                runCatching { conn.close() }
                if (voiceRx?.second === me) voiceRx = null
                com.rfsentinel.app.util.HwLogs.sdr.log("P25 voice: RX2 stopped after $played calls played - the first SDR plays calls again")
                // TETRA watch turned on: the dongle joins it.
                if (tetraOn && !stop && !gone(name)) main.post { tetraSettingsChanged() }
                // It ran and then failed, still plugged in: one more go (none after a failed start).
                else if (worked && !stop && !gone(name)) main.postDelayed({ voiceSettingsChanged() }, ERROR_RETRY_MS)
            }
        }, "p25-voice")
        voiceRx = name to t
        t.start()
    }

    /** Listen to P25 voice or the scans changed: a second SDR starts playing calls (or stops on its own). No new access prompt for the first. */
    fun voiceSettingsChanged() {
        synchronized(this) {
            val name = runningDevice ?: return
            val c = appContext ?: return
            val mgr = usb ?: return
            if (receiver == null || name.startsWith(NET) || gone(name)) return
            connectExtras(c, mgr, runCatching { mgr.deviceList.values.toList() }.getOrDefault(emptyList()), name)
        }
    }

    /** Which halves of the TETRA band the dongle [key] watches: the first joins in TETRA only, the others always. */
    private fun centersFor(key: String): List<Long> {
        val order = (if (tetraOnly && runningDevice != null) listOf(MAIN) else emptyList()) + extras.keys.sorted()
        val i = order.indexOf(key)
        return if (i < 0) emptyList() else TetraWatch.split(order.size, tetraHops.three, TetraWatch.band(config))[i]
    }

    /** Detect TETRA radios or TETRA only changed: extra dongles start (or stop on their own). */
    fun tetraSettingsChanged() { synchronized(this) { if (receiver != null) appContext?.let { connect(it) } } }

    /** TETRA only: the first dongle watches its share of the band until that's turned off or the screen needs it. */
    private fun runTetra(sdr: SdrDevice) {
        mode = null
        com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: TETRA only - the other scans pause")
        status = deviceLabel
        val w = TetraWatch(sdr, { centersFor(MAIN) }, "RX1", { config },
            { halted || sdr.lost || !tetraOnly || tuneHz != null || finder != null || antennaCheck != null || reapply },
            { e -> onEvent?.invoke(e) }, com.rfsentinel.app.util.HwLogs.sdr::log, hops = { tetraHops })
        tetraWatches[MAIN] = w
        try { w.run() } finally { tetraWatches.remove(MAIN) }
        status = "$deviceLabel · live"
    }

    /** Settings › Network SDR: an rtl_tcp server, used while no USB SDR is plugged in. */
    private fun connectNet(host: String, port: Int) {
        deviceLabel = "Network SDR · $host"
        deviceKey = "$host:$port"
        launch("$NET$host:$port", "$host:$port", {}) { RtlTcp(host, port, com.rfsentinel.app.util.HwLogs.sdr::log) }
    }

    /** Settings › Network SDR changed: a moment after the typing stops, drop the old server and try the new one. */
    fun networkChanged() {
        main.removeCallbacks(reconnectNet)
        main.postDelayed(reconnectNet, 2_000L)
    }
    private val reconnectNet = Runnable {
        synchronized(this) {
            if (runningDevice?.startsWith(NET) == true) halt("")
            if (receiver != null) appContext?.let { connect(it) }
        }
    }

    /** Reads [name] on a new thread made by [open]; [release] frees it once the thread is done. */
    private fun launch(name: String, intro: String, release: () -> Unit, open: () -> SdrDevice) {
        runningDevice = name
        stop = false
        val net = name.startsWith(NET)
        // Only a USB dongle resets itself: a network SDR starting in the minute after says what it is.
        status = if (resetting && !net) "$resetSays · reconnecting…" else "$deviceLabel · starting…"
        val previous = lastWorker
        val t = Thread({
            // A quick stop and start: the last session puts the dongle to sleep as it ends (tuner standby, demodulator
            // off). Let it finish first, or that lands in the middle of this session's start.
            runCatching { previous?.join(3_000) }
            val sdr = open()
            val began = System.currentTimeMillis()
            val result = runCatching { run(sdr, name, intro) }
            // An antenna check still waiting (the SDR failed or was unplugged): answer it, never silence.
            antennaCheck?.let { ask -> antennaCheck = null; ask(AntennaReading(0, 0, 0, 0, ok = false)) }
            val failure = result.exceptionOrNull()
            if (net) sdr.close()
            runCatching { release() }
            synchronized(this) {
                if (worker !== Thread.currentThread()) return@synchronized
                worker = null
                runningDevice = null
                // Never leave the last "live" line behind: unplugged, failed, or just stopped answering.
                val unplugged = gone(name)
                if (unplugged || result.getOrNull() == true) {
                    if (!net) droppedOff()
                    var wait = if (net) NET_RETRY_MS else 3_000L
                    if (net) status = "$deviceLabel: " + ((sdr as? RtlTcp)?.why?.let { "can't connect, $it" } ?: "connection lost") + ", retrying"
                    else if (unplugged) { status = UNPLUGGED; clearUnpluggedSoon() }
                    else wait = stuckAgain(name, worked = System.currentTimeMillis() - began >= WORKED_MS)
                        .also { sdr.fault?.let { why -> status = "$deviceLabel: $why" } }
                    com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: " + if (net) "can't reach it" else if (unplugged) "unplugged" else "still plugged in but not answering (${stuck.second} in a row), next try in ${wait / 1000} s")
                    // Plugged back in (it gets a new name), only stuck, or the network server may be back: try again shortly.
                    appContext?.let { main.postDelayed({ if (receiver != null) connect(it) }, wait) }
                } else if (failure != null) {
                    com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel stopped: ${com.rfsentinel.app.util.HwLog.describe(failure)}")
                    status = "$deviceLabel stopped: ${failure.message ?: "unknown error"} · trying again in ${ERROR_RETRY_MS / 1000} s"
                    appContext?.let { main.postDelayed({ if (receiver != null) connect(it) }, ERROR_RETRY_MS) }
                }
            }
        }, "rtl-sdr")
        lastWorker = t
        worker = t
        t.start()
    }

    /** Reads until stopped; true when it ended because the dongle went away (unplugged or not answering). */
    private fun run(sdr: SdrDevice, name: String, intro: String): Boolean {
        com.rfsentinel.app.util.HwLogs.sdr.log("=== $deviceLabel radio activity watch ($intro) ===")
        if (!sdr.open()) {
            if (sdr.lost || gone(name)) return true
            // Control transfers failing: the dongle is stuck (seen after a strong signal), not an unknown tuner. Tried again: it used
            // to be left like that, and twice in a tester's log the SDR stayed off for hours.
            if (sdr is HackRf || sdr.ctlErrors > 0) return true
            status = "RTL-SDR: this tuner isn't supported yet (R820T / R820T2 / R860 / R828D only)"
            return false
        }
        sweepWatch = null; p25Hunt = null; p25Lock = null; p25Turns.clear(); pagerHz = null; smartNetHz = null
        biasOn = false; freqFixes = 0; adsbGain = AdsbGain()
        applyDeviceSettings(sdr, start = true)
        var tuned = false
        // The scan the open waterfall cut short: its turn again once the screen closes.
        var resume: Mode? = null
        while (!halted && !sdr.lost && !gone(name)) {
            // Settings changed mid-turn: apply them, then the interrupted scan carries on.
            if (reapply) { applyDeviceSettings(sdr, start = false); tuned = true }
            antennaCheck?.let { ask -> antennaCheck = null; ask(runCatching { checkAntenna(sdr) }.getOrDefault(AntennaReading(0, 0, 0, 0, ok = false))); tuned = true }
            if (finder != null) { runFinder(sdr, name); tuned = true; continue }
            if (wifiBand) { runWifiBand(sdr, name); tuned = true; continue }
            if (tuneHz != null) { runTuned(sdr, name); tuned = true; continue }
            if (tetraOnly) { runTetra(sdr); tuned = true; continue }
            val held = sweepHeld
            if (held && mode != Mode.SWEEP) com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: radio sweep while the waterfall is open")
            val (m, after) = pickTurn(held, mode, tuned, resume, active)
            resume = after
            tuned = false
            if (m == null) {
                mode = null
                status = "$deviceLabel · idle: no scan ticked in Settings › Hardware › RTL-SDR radio"
                Thread.sleep(500); continue
            }
            val turn = turnMs[m] ?: 60_000L
            if (!held && active.size > 1) com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: turn: ${m.label} for ${turn / 1000} s")
            // Held for the waterfall in another scan's place: no sweep turn left once the screen closes, the cut-short scan
            // goes on at once (it ran on for the rest of a 30 s turn).
            synchronized(turnLock) {
                stayed = false; turnStart = System.currentTimeMillis()
                mode = m; turnEnd = turnStart + if (held && after != null) 0L else turn
            }
            when (m) {
                Mode.SWEEP -> runSweep(sdr, name)
                Mode.ADSB -> runAdsb(sdr, name)
                Mode.P25 -> runP25(sdr, name)
                Mode.PAGER -> runPager(sdr, name)
                Mode.TPMS -> runTpms(sdr, name)
                Mode.SMARTNET -> runSmartNet(sdr, name)
                Mode.UAT -> UatWatch(turn(sdr, name, m), { location?.invoke() }, { adsbMessages++ }) { at, none -> aircraft(m, at, none) }.run().also { if (m !in active) aircraft(m, emptyList(), emptyList()) }
                Mode.AIS -> AisWatch(turn(sdr, name, m), aisTracker) { aisMessages++; onShip?.invoke(it) }.run()
                Mode.AIRBAND -> runAirband(sdr, name)
                Mode.WEATHER -> SameWatch(turn(sdr, name, m)) { a, hz ->
                    pagerLog.add(PagerLog.Page("SAME", 0, PagerLog.Kind.ALPHA, a.words, title = a.name), hz, System.currentTimeMillis())
                    activity(m); onWeather?.invoke(a)
                }.run()
                Mode.APRS -> AprsWatch(turn(sdr, name, m), aprsHz, { aprsMessages++ }) { onAprs?.invoke(it) }.run()
                Mode.ACARS -> AcarsWatch(turn(sdr, name, m), acarsHz) { a, hz -> acarsLog.add(a.page(), hz, System.currentTimeMillis()) }.run()
            }
        }
        if (sdr.lost) com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: the dongle stopped answering (unplugged?)")
        else if (halted) com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: stopped (scanning stopped or the SDR scans switched off)")
        val away = sdr.lost || gone(name)
        if (!away) sdr.close()
        return away && !halted
    }

    /** A radio's GPS position from a P25 data packet: to the talkgroup screen and the service (listed at that spot). */
    private fun position(p: P25Tsbk.Position) {
        p25Log.add(p, System.currentTimeMillis())
        onRadioPosition?.invoke(RadioFix("P25", p.radio.takeIf { it > 0 }, p.lat, p.lon, p.radiusM, p.outbound))
    }

    /** How many data packets a followed channel carried (counts only). */
    private fun dataNote(f: P25Follow) = if (f.dataPackets > 0) ", ${f.dataPackets} data packets" else ""

    /** What a mode in its own file runs on: this dongle until the turn of [m] ends, the status line and the log. */
    private fun turn(sdr: SdrDevice, name: String, m: Mode): SdrTurn {
        var lastCheck = System.currentTimeMillis(); var away = false
        return SdrTurn(sdr, { logAll }, {
            val now = System.currentTimeMillis()
            if (now - lastCheck >= 2_000L) { lastCheck = now; away = gone(name) }
            halted || sdr.lost || away || !keeps(m)
        }, { if (!halted) status = "$deviceLabel · $it" + turnNote() }, { com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: $it") }, STREAM_XFER)
    }

    /** Aircraft [m] hears now, with those the other receiver heard within the last minute. */
    private fun aircraft(m: Mode, located: List<com.rfsentinel.app.online.PoliceAircraft.Plane>, unlocated: List<String>) {
        val now = System.currentTimeMillis()
        aircraftHeard[m] = Triple(now, located, unlocated)
        aircraftHeard.values.removeAll { now - it.first > AdsbTracker.STALE_MS }
        val all = (located + aircraftHeard.values.flatMap { it.second }).distinctBy { it.hex }
        onAircraft?.invoke(all, aircraftHeard.values.flatMap { it.third }.distinct() - all.map { it.hex }.toSet())
    }

    /** Follows a SmartNet control channel; calls go to the P25 screens and play as Listen to P25 voice says. */
    private fun runSmartNet(sdr: SdrDevice, name: String) {
        trunkMode = Mode.SMARTNET
        val turn = turn(sdr, name, Mode.SMARTNET)
        val watch = SmartNetWatch(turn, smartNetHz, { msg ->
            val now = System.currentTimeMillis()
            p25Messages++
            if (msg is P25Tsbk.Site && msg.sysId != smartNetSystem) { smartNetLog.clear(now); smartNetSystem = msg.sysId } // another system: a new list
            for (tg in smartNetLog.add(msg, now)) onP25Call?.invoke(tg)
            val calls = smartNetLog.takeCalls()
            if (calls.isNotEmpty()) activity(Mode.SMARTNET)
            appContext?.let { c -> P25History.append(c, calls) }
            if (logAll) for (c in calls) logHeard("SmartNet call" + (c.tg?.let { " talkgroup $it" } ?: "") + (c.source?.let { " from radio $it" } ?: "") +
                (c.hz?.let { " on %.4f MHz".format(java.util.Locale.US, it / 1e6) } ?: "") + (if (c.encrypted) ", encrypted" else ""))
            val hold = p25Hold
            if (p25Mute || hold == null && p25Listen == Listen.OFF) null else {
                val ok = calls.filter { !it.encrypted && it.hz != null && (if (hold != null) it.tg == hold else
                    !p25LockedOut(it.tg) && (p25Listen == Listen.ALL || p25IsWatched(it.tg) || p25IsPriority(it.tg))) }
                ok.lastOrNull { p25IsPriority(it.tg) } ?: ok.lastOrNull()
            }
        }) { call, digital ->
            val who = call.tg?.let { "talkgroup $it" } ?: "a private call"
            if (digital) followCall(sdr, call, turn.stop) else {
                p25Playing = call
                // Muted or released meanwhile: the call ends like the turn does.
                val own = SdrTurn(sdr, turn.logAll, { turn.stop() || p25Mute || p25Hold.let { if (it == null) p25Listen == Listen.OFF else it != call.tg } }, { turn.status(it) }, turn::log, STREAM_XFER)
                try { playAnalog(own, call.hz!!, "SmartNet", "playing $who", AudioDemod.Mode.NFM, PLAY_START_MS / 1000.0, ANALOG_QUIET_S, FOLLOW_MAX_MS / 1000.0) }
                finally { p25Playing = null }
            }
        }
        watch.run()
        smartNetHz = watch.lockHz
        speaker?.release(); speaker = null
    }

    /** Plays aircraft radio, one transmission after the other; each is a row in the main list. */
    private fun runAirband(sdr: SdrDevice, name: String) {
        val turn = turn(sdr, name, Mode.AIRBAND)
        fun mine() = appContext?.let { RadioSettings.targets(com.rfsentinel.app.util.Prefs.airbandFreqs(it)) }.orEmpty().filter { it.freqHz in AirbandWatch.BAND }
        AirbandWatch(turn, { mine().map { it.freqHz } }) { hz, snr ->
            val at = mine().firstOrNull { it.freqHz == hz }
            val channel = if (at != null) hz else AirbandWatch.channel(hz)
            val label = at?.label ?: FreqNames.lookup(channel, 4_000)?.name
            playAnalog(turn, hz, "airband", "airband · playing %.3f MHz".format(java.util.Locale.US, channel / 1e6) + (label?.let { " · $it" } ?: ""),
                AudioDemod.Mode.AM, 0.5, AIRBAND_QUIET_S, PLAY_MAX_MS / 1000.0) {
                activity(Mode.AIRBAND)
                RadioLog.observe(RadioWatch.Event(channel, snr, AIRBAND, AIRBAND_CONFIDENCE), label, 0, System.currentTimeMillis())
            }
        }.run()
    }

    /** An analog transmission to the speaker, and to Voice history when played calls are saved. */
    private fun playAnalog(turn: SdrTurn, hz: Long, what: String, note: String, mode: AudioDemod.Mode, startS: Double, quietS: Double, maxS: Double,
                           onOpen: () -> Unit = {}): AnalogVoice.Heard {
        val rate = turn.sdr.sampleRate / 64
        val track = runCatching { newSpeaker(rate).also { it.play() } }
            .onFailure { turn.log("$what: no audio output - ${com.rfsentinel.app.util.HwLog.describe(it)}") }.getOrNull()
        val sound = if (saveCalls) ArrayList<ShortArray>() else null
        val start = System.currentTimeMillis(); var opened = false
        val heard = try {
            AnalogVoice(turn, what).play(hz, mode, startS, quietS, maxS, GAIN_TENTHS_DB, { opened = true; turn.status(note); onOpen() }) { pcm, n ->
                sound?.add(pcm.copyOf(n)); track?.write(pcm, 0, n)
                if (track != null && opened) com.rfsentinel.app.util.Voice.radioHeard()
            }
        } finally { track?.stop(); track?.release() }
        turn.log("$what: " + (if (heard.seconds > 0) "${if (track != null) "played" else "heard"} %.1f s".format(java.util.Locale.US, heard.seconds) else "nothing to play") +
            (if (heard.bare) ", a carrier without voice" else if (heard.steady) ", never quiet" else "") + (if (logAll) " on %.4f MHz".format(java.util.Locale.US, hz / 1e6) else ""))
        val ctx = appContext
        if (sound != null && heard.seconds > 0 && ctx != null) runCatching { P25Record.saveTransmission(ctx, start, hz, sound, rate) }
            .onSuccess { P25Transcribe.enqueue(ctx, it, sound, rate) }
            .onFailure { turn.log("$what: sound not saved - ${com.rfsentinel.app.util.HwLog.describe(it)}") }
        return heard
    }

    private const val ANALOG_QUIET_S = 2.0
    private const val AIRBAND_QUIET_S = 3.0
    /** Aircraft talk all day: a row to look at, never an alert. */
    private const val AIRBAND_CONFIDENCE = 10
    private val AIRBAND = RadioWatch.Band("Airband", 118_000_000L, 137_000_000L, RadioWatch.Kind.CUSTOM)

    private fun runAdsb(sdr: SdrDevice, name: String) {
        sdr.setSampleRate(ModeS.SAMPLE_RATE)
        val gain = adsbGain
        sdr.setGain(gain.tenths)
        if (!sdr.tune(ModeS.FREQ_HZ)) {
            com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: the tuner didn't lock on 1090 MHz")
            status = "$deviceLabel · ADS-B: the tuner didn't lock on 1090 MHz"
            var waited = 0
            while (!halted && keeps(Mode.ADSB) && waited < 50) { Thread.sleep(100); waited++ }
            return
        }
        sdr.resetBuffer()
        com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: ADS-B receiver on 1090 MHz, ${sdr.sampleRate} S/s, gain ${gain.tenths / 10.0} dB")
        status = "$deviceLabel · ADS-B · listening on 1090 MHz…" + turnNote()
        val xfer = STREAM_XFER
        val buf = ByteArray(xfer)
        val mag = IntArray(xfer / 2 + 2 * ModeS.OVERLAP)
        var have = 0
        val demod = ModeS.Demod()
        val tracker = AdsbTracker()
        val frames = ArrayList<ModeS.Frame>()
        val loggedPlanes = HashSet<String>()
        var lastPush = 0L; var lastLog = System.currentTimeMillis(); var fails = 0; var messages = 0L; var logged = 0L
        var lastCheck = System.currentTimeMillis()
        var blockSamples = 0
        // A reader thread keeps a read waiting on the dongle while the last one is decoded: no samples lost in between.
        val ahead = ReadAhead(sdr, xfer)
        try { while (!halted && !sdr.lost && keeps(Mode.ADSB)) {
            val n = ahead.read(buf)
            // Every couple of seconds: still plugged in? (Reads alone can fail quietly for a long time.)
            if (System.currentTimeMillis() - lastCheck >= 2_000L) { lastCheck = System.currentTimeMillis(); if (gone(name)) break }
            if (n <= 0) {
                if (++fails % STALL_CHUNKS == 0) {
                    if (fails <= STALL_CHUNKS * 3) com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: no samples for $fails reads in a row - restarting the stream")
                    if (!halted) status = "$deviceLabel · ADS-B · " + stalledLine(fails / STALL_CHUNKS, sdr is RtlTcp) + turnNote()
                    sdr.resetBuffer()
                }
                continue
            }
            fails = 0
            ModeS.magnitudes(buf, n / 2, mag, have)
            val total = have + n / 2
            if (total < 2 * ModeS.OVERLAP) { have = total; continue }
            frames.clear()
            demod.scan(mag, total, frames, gain.quiet)
            // Once a second: the gain the noise floor asks for.
            blockSamples += n / 2
            if (blockSamples >= sdr.sampleRate) {
                blockSamples = 0
                gain.endOfBlock()?.let { c ->
                    sdr.setGain(c.tenths)
                    com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: ADS-B gain ${c.tenths / 10.0} dB, ${gain.rangeDb.roundToInt()} dB above the noise: ${c.why}")
                }
            }
            val now = System.currentTimeMillis()
            val me = location?.invoke()
            for (f in frames) tracker.add(f, now, me?.first, me?.second)
            messages += frames.size
            adsbMessages += frames.size
            System.arraycopy(mag, total - ModeS.OVERLAP, mag, 0, ModeS.OVERLAP)
            have = ModeS.OVERLAP
            if (now - lastPush >= ADSB_PUSH_MS) {
                lastPush = now
                tracker.prune(now)
                val located = tracker.located(now)
                val unlocated = tracker.unlocated(now)
                // Each aircraft once per turn; no position (it would be near you).
                if (logAll) {
                    for (p in located) if (loggedPlanes.add(p.hex)) logHeard("aircraft ${p.hex}" + (p.callsign?.let { " $it" } ?: "") + (p.altitudeFt?.let { " at $it ft" } ?: ""))
                    for (hex in unlocated) if (loggedPlanes.add(hex)) logHeard("aircraft $hex, no position")
                }
                aircraft(Mode.ADSB, located, unlocated)
                if (!halted) status = "$deviceLabel · ADS-B · ${located.size + unlocated.size} aircraft heard, ${located.size} with a position" + turnNote()
            }
            if (now - lastLog >= 60_000) {
                com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: ADS-B ${messages - logged} messages in ${(now - lastLog) / 1000} s, " +
                    "${demod.preambles} preambles, ${demod.fixed} fixed, ${tracker.count} aircraft, gain ${gain.tenths / 10.0} dB, " +
                    "${gain.rangeDb.roundToInt()} dB above the noise, USB errors ${sdr.ctlErrors}")
                lastLog = now; logged = messages
            }
        } } finally { ahead.close() }
        // Only its turn ended: the aircraft stay listed until they go stale, and come back on the next turn.
        if (Mode.ADSB !in active) aircraft(Mode.ADSB, emptyList(), emptyList())
        com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: ADS-B receiver stopped after $messages messages")
    }

    private fun runSweep(sdr: SdrDevice, name: String) {
        sdr.setSampleRate(SAMPLE_RATE)
        sdr.setGain(GAIN_TENTHS_DB)
        sdr.resetBuffer()
        var cfg = sweepConfig()
        var plan = RadioWatch.plan(cfg)
        val watch = sweepWatch ?: RadioWatch().also { sweepWatch = it }
        watch.config = cfg
        fun logPlan() = com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: ${sdr.sampleRate} S/s, gain ${GAIN_TENTHS_DB / 10.0} dB, ${plan.size} chunks per sweep over " +
            cfg.bands.joinToString { "%.1f-%.1f MHz".format(it.startHz / 1e6, it.endHz / 1e6) } +
            (if (cfg.targets.isNotEmpty()) ", ${cfg.targets.size} watched frequencies" else "") +
            ", reporting from ${cfg.minSnrDb} dB, USB errors ${sdr.ctlErrors}")
        logPlan()
        val buf = ByteArray(XFER)
        val iq = ByteArray(XFER * maxOf(READS_PER_CHUNK, SLOT_READS))
        var lastLog = 0L; var sweepStart = System.currentTimeMillis(); var sweepMs = 0L
        // Where a sweep's time goes, for the log: the tuner, waiting for samples (the settling ones too); the rest is working them out.
        var tuneNs = 0L; var readNs = 0L; var mathNs = 0L
        var events = 0; var unlocked = 0; var readErrors = 0; var failedChunks = 0; var emptyChunks = 0
        var rawPasses = 0; var rawMatched = 0
        // Each band's noise floor since the last log line (sum of chunk medians, chunks): a noisy band or a dead antenna shows here.
        val noise = java.util.TreeMap<Long, Pair<Double, Int>>()
        var lastCheck = System.currentTimeMillis()
        // The waterfall's row for this sweep, while it is on screen.
        // Drawn chunk by chunk: each new chunk redraws this sweep's line, the chunks not reached yet from the sweep before.
        var row = HashMap<Long, SdrWaterfall.Segment>()
        var lastRow = HashMap<Long, SdrWaterfall.Segment>()
        var sweepId = ++sweepLines
        fun bandOf(center: Long) = cfg.bands.firstOrNull { RadioWatch.covers(it, center) }?.label
        // Each chunk's empty segment, made once per plan (sorted by centre): show() runs for every chunk.
        val blanks = java.util.TreeMap<Long, SdrWaterfall.Segment>()
        var blanksFor: List<Long>? = null
        fun show(center: Long, seg: SdrWaterfall.Segment) {
            val l = SdrWaterfall.listener ?: return
            row[center] = seg
            if (blanksFor !== plan) {
                blanksFor = plan; blanks.clear(); plan.forEach { c -> blanks[c] = SdrWaterfall.blank(c, sdr.sampleRate, RadioWatch.USABLE_HZ, bandOf(c)) }
            }
            // Every chunk has the same span, so centre order is start order.
            l(SdrWaterfall.Row(blanks.keys.map { c -> row[c] ?: lastRow[c] ?: blanks.getValue(c) },
                tuned = false, at = System.currentTimeMillis(), sweep = sweepId))
        }
        // "Log everything": every channel heard in this sweep.
        val heard = ArrayList<P25Hunt.Candidate>()
        var lastIdentify = 0L; var identified = 0; var p25Found = 0; var played = 0
        // Play voice transmissions: a channel played for the whole PLAY_MAX_MS (a stuck carrier) is left alone a while.
        val stuck = HashMap<Long, Long>()
        // The walkie-talkie channel last played: a conversation's reply is caught between chunks instead of a sweep later.
        var hot: Pair<RadioWatch.Event, Long>? = null; var hotUntil = 0L; var hotChecked = 0L
        fun hotOn(): Boolean {
            val now = System.currentTimeMillis()
            if (hot == null || now > hotUntil || skipped(hot!!.first.freqHz, now) || !(sweepListen || sweepRecord) || SdrWaterfall.listening) return false
            hotChecked = now
            return (measureInput(sdr, hot!!.second) ?: 0) >= RadioWatch.activeDb(cfg.minSnrDb)
        }
        fun play(e: RadioWatch.Event, hz: Long) {
            val from = System.currentTimeMillis()
            val ok = playTransmission(sdr, e, hz)
            if (ok) played++
            val now = System.currentTimeMillis()
            if (now - from >= PLAY_MAX_MS) stuck[e.freqHz] = now + STUCK_MS
            else if (nobodyTalked) stuck[e.freqHz] = now + NO_SPEECH_MS // else its static would be played again at every sweep
            // Nothing heard, or a stuck carrier: no longer checked (it would hold the sweep).
            if (ok && e.walkie && now - from < PLAY_MAX_MS && !skipped(e.freqHz, now)) { hot = e to hz; hotUntil = now + HOT_MS }
            else if (hot?.first?.freqHz == e.freqHz) hot = null
            sdr.setSampleRate(SAMPLE_RATE); sdr.setGain(GAIN_TENTHS_DB); sdr.resetBuffer()
        }
        while (!halted && !sdr.lost && keeps(Mode.SWEEP)) {
            // Settings changed: the new bands / targets / sensitivity from this sweep on.
            if (sweepConfig() != cfg) { cfg = sweepConfig(); plan = RadioWatch.plan(cfg); watch.config = cfg; logPlan() }
            for (center in plan) {
                if (halted || sdr.lost || !keeps(Mode.SWEEP)) break
                if (System.currentTimeMillis() - lastCheck >= 2_000L) { lastCheck = System.currentTimeMillis(); if (gone(name)) break }
                if (System.currentTimeMillis() - hotChecked >= HOT_CHECK_MS && hotOn()) hot?.let { (e, hz) -> play(e, hz) }
                var hotLooked = false
                fun skipped() {
                    if (SdrWaterfall.listening) show(center, SdrWaterfall.blank(center, sdr.sampleRate, RadioWatch.USABLE_HZ, bandOf(center)))
                }
                val t0 = System.nanoTime()
                val tuned = sdr.tune(center)
                val t1 = System.nanoTime(); tuneNs += t1 - t0
                if (!tuned) { unlocked++; skipped(); continue }
                repeat(sdr.settleReads) { sdr.read(buf) }
                // TETRA and DMR chunks also keep the power in 2 ms steps, to see a radio's time-slot bursts.
                val slotted = cfg.bands.any { cfg.slotted(it) && RadioWatch.covers(it, center) }
                var got = 0
                // Worked out on its own thread while the next samples come in, not after the last ones.
                val spectrum = RadioWatch.Companion.Spectrum(sampleRate = if (slotted) sdr.sampleRate else 0)
                for (i in 0 until if (slotted) SLOT_READS else READS_PER_CHUNK) {
                    val n = sdr.read(buf)
                    if (n <= 0) { readErrors++; break }
                    System.arraycopy(buf, 0, iq, got, n); got += n
                    val pairs = got / 2
                    spectra.execute { spectrum.add(iq, pairs) }
                }
                readNs += System.nanoTime() - t1
                if (got < 2 * 1024) {
                    // The sample stream stalled: restart it (as librtlsdr's reset_buffer) instead of sweeping on with nothing.
                    if (++failedChunks % STALL_CHUNKS == 0) {
                        if (failedChunks <= STALL_CHUNKS * 3) com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: no samples for $failedChunks chunks in a row - restarting the stream")
                        if (!halted) status = "$deviceLabel · " + stalledLine(failedChunks / STALL_CHUNKS, sdr is RtlTcp) + turnNote()
                        sdr.resetBuffer()
                    }
                    emptyChunks++
                    skipped()
                    continue
                }
                failedChunks = 0
                val t2 = System.nanoTime()
                val result = spectra.submit(java.util.concurrent.Callable { spectrum.result() }).get()
                mathNs += System.nanoTime() - t2
                val bursts = result.takeIf { slotted }
                val psd = result.psd
                // A HackRF's gain moves on its own: taken out, or the cellular check would see the band itself rise and fall.
                val extra = (sdr.gainDb(GAIN_TENTHS_DB) - GAIN_TENTHS_DB / 10.0).toFloat()
                if (extra != 0f) for (a in listOf(psd) + bursts?.groups.orEmpty()) for (k in a.indices) a[k] -= extra
                cfg.bands.firstOrNull { RadioWatch.covers(it, center) }?.let { b ->
                    val med = RadioWatch.noiseDb(psd).toDouble()
                    noise.merge(b.startHz, med to 1) { a, c -> (a.first + c.first) to (a.second + c.second) }
                }
                if (SdrWaterfall.listening) show(center, SdrWaterfall.segment(center, psd, sdr.sampleRate, RadioWatch.USABLE_HZ, bandOf(center)))
                if (logAll) heard += P25Hunt.candidates(center, psd, sdr.sampleRate)
                // Play voice transmissions: the first new one in this chunk, once the others are reported. Not while the
                // waterfall is open (it holds the sweep to draw; Tune › Listen plays there).
                var toPlay: Pair<RadioWatch.Event, Long>? = null
                val playing = (sweepListen || sweepRecord) && !SdrWaterfall.listening
                watch.walkies = playing
                val chunkAt = System.currentTimeMillis()
                var toKeep: RadioWatch.Event? = null
                fun playable(e: RadioWatch.Event) = playing && toPlay == null && (stuck[e.freqHz] ?: 0L) <= chunkAt && !skipped(e.freqHz, chunkAt)
                for (found in watch.analyze(center, psd, sdr.sampleRate, chunkAt, bursts)) {
                    // Swept only for the open waterfall (radio sweep not ticked): nothing reported.
                    if (Mode.SWEEP !in active) continue
                    var e = found
                    // A walkie-talkie: played (a reply within minutes too: it's a conversation), never reported. Strongest first.
                    if (e.walkie) { if (playable(e)) toPlay = e to RadioWatch.walkieHz(e.freqHz, center, psd, sdr.sampleRate); continue }
                    if (!e.repeat && playing && identifies(e)) {
                        // Before a check or play of anything else (often a ghost the walkie's own strong signal makes): its reply first.
                        if (playable(e) && !hotLooked) { hotLooked = true; if (hotOn()) toPlay = hot }
                        val on = RadioWatch.activeDb(cfg.minSnrDb)
                        val hz = peakHz(e, center, psd, sdr.sampleRate)
                        // The tuner's image of a walkie-talkie out of this chunk: the walkie is played now, not a sweep later.
                        val w = sdr.imageHz(center, hz)?.let { RadioWatch.walkieChannel(it, cfg) }?.let { e.copy(freqHz = it, walkie = true) }
                        if (w != null && playable(w) && (measureInput(sdr, w.freqHz) ?: 0) >= on) {
                            com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: ${e.mhz} MHz is the tuner's image of a walkie-talkie (${w.mhz} MHz): played there")
                            toPlay = w to w.freqHz; continue
                        }
                        // Gone when looked at on its own (another tuning): a ghost or a short burst, not checked, played or reported.
                        if ((measureInput(sdr, hz) ?: 0) < on) {
                            com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: ${e.mhz} MHz gone when looked at again (a ghost or a short burst): not reported")
                            // All there is of it: the chunk it was seen in.
                            if (logAll && IqCapture.due("short", RAW_GAP_MS))
                                saveRaw(P25Record.Baseband(hz - center, sdr.sampleRate, IqCapture.rateFor(IqCapture.widthHz(psd, sdr.sampleRate, hz - center))).also { it.feed(iq, got / 2) },
                                    hz, chunkAt, "short", "sweep: ${e.snrDb} dB, gone when looked at again", "none run", sdr, GAIN_TENTHS_DB, minS = 0.0)
                            continue
                        }
                    }
                    if (!e.repeat) {
                        events++
                        // A new transmission: listen for a moment to tell a P25 radio (conventional, which no control channel lists) from the rest.
                        // Always when it's to be played: analog and P25 voice are played differently.
                        // Not once one is picked to play: the check would hold it back, and a short transmission be over.
                        if (identifies(e) && (playable(e) || System.currentTimeMillis() - lastIdentify >= IDENTIFY_GAP_MS && toPlay == null)) {
                            lastIdentify = System.currentTimeMillis()
                            identified++
                            identifyP25(sdr, e, center, psd)?.let { h ->
                                p25Found++; activity(Mode.SWEEP)
                                e = e.copy(p25Nac = h.nac, confidence = minOf(e.confidence + P25_BONUS, P25_MAX_CONFIDENCE))
                            }
                        }
                        com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: transmission ${e.mhz} MHz, ${e.snrDb} dB above the noise (${e.band.label})" +
                            (e.slots?.let { ", $it time slots" } ?: "") + (if (e.p25Nac != null) ", P25" + (if (logAll) " NAC %03X".format(e.p25Nac) else "") else ""))
                        if (playable(e) && identifies(e)) toPlay = e to peakHz(e, center, psd, sdr.sampleRate)
                        // Phones' own bands are never recorded.
                        else if (e.band.kind != RadioWatch.Kind.CELLULAR_UPLINK && e.band.kind != RadioWatch.Kind.FIRSTNET) toKeep = toKeep ?: e
                    }
                    onEvent?.invoke(e)
                }
                toPlay?.let { (e, hz) -> play(e, hz) }
                // Not followed (nothing plays, or time slots): a moment of it for a future decoder.
                if (toPlay == null && logAll && !SdrWaterfall.listening) toKeep?.takeIf { IqCapture.due("sweep", RAW_GAP_MS) }?.let { e ->
                    val hz = peakHz(e, center, psd, sdr.sampleRate)
                    capture(sdr, hz, IqCapture.widthHz(psd, sdr.sampleRate, hz - center), if (e.p25Nac != null) "p25" else "unknown",
                        "sweep: ${e.snrDb} dB, ${e.band.label}" + (e.slots?.let { ", $it time slots" } ?: ""), if (e.p25Nac != null) "P25 NAC %03X".format(e.p25Nac) else "P25 not found")
                }
            }
            if (!keeps(Mode.SWEEP)) break // cut short: not a whole sweep
            watch.sweepDone()
            // HackRF: the 2.4 / 4.9 GHz raw-signal checks between sweeps too (~0.7 s every RAW_EVERY_MS, ~1.1 s and sooner after a signal
            // that stayed on its channel; plugged in = charging).
            if (sdr is HackRf && System.currentTimeMillis().let { it - lastRawMs >= if (hackRaw.follow(it)) RAW_FOLLOW_MS else RAW_EVERY_MS }) {
                sdr.setSampleRate(WIFI_RATE)
                val r = rawSweep(sdr, whole = hackRaw.follow(System.currentTimeMillis()))
                val at = System.currentTimeMillis()
                rawMatched += rawFeed(r, at)
                if (rawPasses++ == 0) com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: 2.4 / 4.9 GHz raw-signal checks on between sweeps")
                // Kept for later review; not drawn, the open waterfall shows the sweep's own layout.
                if (!SdrWaterfall.listening) SignalLog.add(SdrWaterfall.Row(r.peaks.filter { it.band == "2.4 GHz" }, tuned = false, at = at))
                sdr.setSampleRate(SAMPLE_RATE); sdr.setGain(GAIN_TENTHS_DB); sdr.resetBuffer()
            }
            if (logAll) logHeard("sweep ${watch.sweeps}: ${P25Hunt.heard(heard)}")
            heard.clear()
            val now = System.currentTimeMillis()
            // The next chunk starts a new line; every line has the whole plan's layout (chunks not heard as blanks).
            if (row.isNotEmpty()) lastRow = row
            row = HashMap(); sweepId = ++sweepLines
            sweepMs = now - sweepStart; sweepStart = now
            if (gone(name)) break
            if (!halted) status = (if (watch.sweeps < 6) "$deviceLabel · learning the radio bands here…"
                     else "$deviceLabel · live · sweep ${sweepMs / 100 / 10.0} s · $events transmissions nearby so far") + turnNote()
            if (now - lastLog > (if (watch.sweeps < 20) 10_000 else 60_000)) {
                lastLog = now
                com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: sweep ${watch.sweeps} in $sweepMs ms (tuner ${tuneNs / 1_000_000}, samples ${readNs / 1_000_000}, spectrum ${mathNs / 1_000_000}), ${watch.learnedChannels} channels, ${watch.busyChannels} always busy, " +
                    "$events reported ($identified checked for P25, $p25Found were, $played played), PLL unlocked $unlocked, read errors $readErrors, chunks without samples $emptyChunks, " +
                    "tuner write failures ${sdr.tunerWriteFails}, USB errors ${sdr.ctlErrors}, noise " +
                    noise.entries.joinToString { (hz, v) -> "%.0f MHz %.0f dB".format(hz / 1e6, v.first / v.second) })
                noise.clear()
            }
            tuneNs = 0L; readNs = 0L; mathNs = 0L
        }
        com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: radio sweep stopped after ${watch.sweeps} sweeps" +
            (if (rawPasses > 0) ", $rawPasses raw-signal passes, $rawMatched matches" else ""))
    }

    /** What the sweep covers: the TETRA band only while no extra dongle watches it. */
    private fun sweepConfig() = config.let { c -> if (tetraWatched) c.copy(bands = c.bands.filter { it.kind != RadioWatch.Kind.TETRA }) else c }

    /** Worth a P25 check: a two-way radio band (not cellular, not TETRA), and no time slots (P25 Phase 1 is continuous). */
    private fun identifies(e: RadioWatch.Event) = !e.tdma && e.band.kind != RadioWatch.Kind.CELLULAR_UPLINK && e.band.kind != RadioWatch.Kind.FIRSTNET && e.band.kind != RadioWatch.Kind.TETRA

    /**
     * Is [e] a P25 radio? The sweep's channel grid is 12.5 kHz, so the peak in [psd] (tuned to [center]) near it gives the
     * real centre first; then a short listen at the P25 sample rate. The sweep's rate is put back after.
     */
    private fun identifyP25(sdr: SdrDevice, e: RadioWatch.Event, center: Long, psd: FloatArray): P25Hunt.Heard? {
        val hz = peakHz(e, center, psd, sdr.sampleRate)
        sdr.setSampleRate(P25Demod.SAMPLE_RATE)
        try { return P25Hunt.identify(sdr, hz, IDENTIFY_S) { halted || sdr.lost } }
        finally { sdr.setSampleRate(SAMPLE_RATE); sdr.resetBuffer() }
    }

    /** [e]'s real centre: the peak in [psd] (tuned to [center]) nearest it, as the sweep's channel grid is 12.5 kHz. */
    private fun peakHz(e: RadioWatch.Event, center: Long, psd: FloatArray, rate: Int) =
        P25Hunt.candidates(center, psd, rate, 3.0).minByOrNull { kotlin.math.abs(it.hz - e.freqHz) }
            ?.hz?.takeIf { kotlin.math.abs(it - e.freqHz) <= RadioWatch.STEP_HZ } ?: e.freqHz

    /** The last transmission played was left because nobody talked. Sweep thread only. */
    private var nobodyTalked = false

    /**
     * Play voice transmissions: [e], at [hz], played through the speaker until it goes quiet. Analog radios (walkie-talkies,
     * businesses) as narrow FM with its squelch; a P25 or NXDN radio's clear voice decoded, an encrypted one ends it. The sweep
     * goes on after. False when nothing was played.
     */
    private fun playTransmission(sdr: SdrDevice, e: RadioWatch.Event, hz: Long): Boolean {
        nobodyTalked = false
        val p25 = e.p25Nac != null
        val mhz = "%.4f MHz".format(java.util.Locale.US, hz / 1e6)
        sdr.setSampleRate(if (p25) P25Demod.SAMPLE_RATE else SAMPLE_RATE)
        if (!sdr.tune(hz - INPUT_OFFSET_HZ)) return false
        sdr.resetBuffer()
        val buf = ByteArray(XFER)
        repeat(sdr.settleReads) { sdr.read(buf) }
        var out: android.media.AudioTrack? = null
        // Record voice transmissions without Play: followed and saved the same, nothing played (alerts don't wait for it).
        var verb = "playing"
        fun aloud() { if (out != null) com.rfsentinel.app.util.Voice.radioHeard() }
        val heard = if (saveCalls || sweepRecord) ArrayList<ShortArray>() else null
        val raw = if (logAll) P25Record.Baseband(INPUT_OFFSET_HZ, sdr.sampleRate) else null
        // LSM: 26 real recordings played 41 s of speech with it, 26 s with C4FM, never less (simulcast or not).
        val follow = if (!p25) null else P25Follow(INPUT_OFFSET_HZ.toDouble(), lsm = true, onPosition = ::position) { pcm ->
            heard?.add(pcm.copyOf()); out?.write(pcm, 0, pcm.size, android.media.AudioTrack.WRITE_NON_BLOCKING)
            aloud()
        }
        var nxdn: Nxdn? = null
        var dmr: Dmr? = null
        var check: SpeechCheck? = null; var open = false
        val demod = if (p25) null else AudioDemod(AudioDemod.modeFor(hz), INPUT_OFFSET_HZ, sdr.sampleRate) { pcm, n ->
            // A digital radio's FM audio is its data's hiss: its decoded voice is played instead.
            if (nxdn?.sure != true && dmr?.active != true) { if (open) check?.feed(pcm, n); heard?.add(pcm.copyOf(n)); out?.write(pcm, 0, n) }
        }
        check = demod?.let { SpeechCheck(it.audioRate) }
        // Narrow FM: MDC-1200 bursts name the radio (unit ID) or flag an emergency.
        var mdcUnit: Mdc1200.Packet? = null; var mdcCount = 0
        demod?.takeIf { it.mode == AudioDemod.Mode.NFM }?.let { d ->
            val mdc = Mdc1200(d.audioRate) { p ->
                mdcCount++; if (mdcUnit?.emergency != true) mdcUnit = p
                status = "$deviceLabel · $verb $mhz · ${p.label}" + turnNote()
            }
            // NXDN digital voice (Kenwood NEXEDGE, Icom IDAS) on the same channel: decoded when clear.
            val nx = Nxdn(d.audioRate, d.audioRate) { pcm ->
                check?.voice()
                heard?.add(pcm); out?.write(pcm, 0, pcm.size)
                aloud()
            }.also { nxdn = it }
            // DMR digital voice (MOTOTRBO, Hytera, most business radios): decoded when clear.
            val dm = Dmr(d.audioRate, d.audioRate) { pcm ->
                check?.voice()
                heard?.add(pcm); out?.write(pcm, 0, pcm.size)
                aloud()
            }.also { dmr = it }
            dm.onPosition = { radio, lat, lon, err -> onRadioPosition?.invoke(RadioFix("DMR", radio.takeIf { it > 0 }, lat, lon, err)) }
            d.tap = { v -> mdc.sample(v); nx.sample(v); dm.sample(v) }
        }
        var digital = ""; var cipher = -1
        val track = if (!sweepListen) null else runCatching { newSpeaker(demod?.audioRate ?: ImbeDecoder.RATE).also { it.play() } }
            .onFailure { com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: no audio output to play a transmission - ${com.rfsentinel.app.util.HwLog.describe(it)}") }
            .getOrNull()
        if (track == null && !sweepRecord) return false
        out = track
        aloud() // playing from now: an alert about this transmission waits for it, not for its first audio
        if (track == null) verb = "recording"
        activity(Mode.SWEEP)
        status = "$deviceLabel · $verb $mhz${if (p25) " · P25" else ""}" + turnNote()
        val start = System.currentTimeMillis()
        var heardAt = start; var heardMs = 0L; var fails = 0
        // A radio held next to the dongle overloads it: clipped samples and ghosts 350 kHz away, digital voice unreadable.
        var gain = GAIN_TENTHS_DB; var gainAt = 0L; var clipped = 0L; var bytes = 0L
        val ahead = ReadAhead(sdr, buf.size)
        try {
            while (!halted && !sdr.lost && (sweepListen || sweepRecord) && keeps(Mode.SWEEP) && !SdrWaterfall.listening &&
                System.currentTimeMillis() - start < PLAY_MAX_MS && !skipped(e.freqHz, System.currentTimeMillis())) {
                val n = ahead.read(buf)
                if (n <= 0) { if (++fails >= STALL_CHUNKS) break; continue }
                fails = 0
                raw?.takeIf { it.samples < it.rate * P25Record.RAW_MAX_S }?.feed(buf, n / 2)
                val now = System.currentTimeMillis()
                var clip = 0
                for (i in 0 until n) { val b = buf[i].toInt() and 0xff; if (b == 0 || b == 255) clip++ }
                clipped += clip; bytes += n
                if (clip * 200 > n && gain > AdsbGain.STEPS.first() && now - gainAt >= 300) {
                    gain = P25Hunt.lowerGain(gain); sdr.setGain(gain); gainAt = now
                }
                if (demod != null) {
                    open = demod.open // as the audio about to come out was let through
                    demod.feed(buf, n / 2)
                    if (sweepSpeechOnly && check?.nobody == true) { nobodyTalked = !check!!.heard; break }
                    nxdn?.takeIf { it.frames >= Nxdn.CONFIRM_FRAMES }?.let { x ->
                        if (x.cipher >= 0) cipher = x.cipher
                        val note = "digital radio (NXDN)" + Nxdn.cipherLabel(cipher).let { if (it.isEmpty()) "" else " · $it" }
                        if (note != digital) { digital = note; status = "$deviceLabel · $verb $mhz · $note" + turnNote(); RadioLog.digital(e.freqHz, note) }
                    }
                    dmr?.takeIf { it.confirmed }?.let { x ->
                        if (x.cipher >= 0) cipher = x.cipher
                        val note = "digital radio (DMR)" + Dmr.cipherLabel(cipher).let { if (it.isEmpty()) "" else " · $it" }
                        if (note != digital) { digital = note; status = "$deviceLabel · $verb $mhz · $note" + turnNote(); RadioLog.digital(e.freqHz, note) }
                    }
                    // Encrypted: nothing to hear, the sweep goes on (as for P25).
                    if (cipher > 0) break
                    if (demod.open || nxdn?.sure == true || dmr?.active == true) { heardMs += now - heardAt; heardAt = now; aloud() }
                    else if (now - heardAt >= if (heardMs == 0L) PLAY_START_MS else PLAY_QUIET_MS) break
                } else if (follow != null) {
                    follow.feed(buf, n / 2)
                    if (follow.ended || follow.quietS >= (if (follow.frames == 0) FOLLOW_START_S else FOLLOW_QUIET_S)) break
                }
            }
        } finally { ahead.close(); track?.stop(); track?.release() }
        val secs = if (follow != null) follow.frames * 0.18 else if (cipher > 0 || nobodyTalked) 0.0 else heardMs / 1000.0
        val made = "$deviceLabel: transmission ${if (logAll) "$mhz " else ""}(${e.band.label}) " +
            (if (secs > 0) "${if (track != null) "played" else "recorded"} (%.1f s)".format(java.util.Locale.US, secs) else "not played") +
            (if (follow != null) ", P25" + (follow.endedBy?.let { ", ended: $it" } ?: "") + dataNote(follow) else "") +
            (if (nobodyTalked) ", left: nobody talking" else "") +
            (nxdn?.takeIf { it.frames > 0 }?.let { x -> nxdnNote(x, cipher) } ?: "") +
            (dmr?.takeIf { it.bursts > 0 || it.dataSyncs > 0 }?.let { x -> dmrNote(x) } ?: "") +
            (if (clipped > 0) ", %.2f%% samples clipped".format(java.util.Locale.US, 100.0 * clipped / maxOf(1L, bytes)) else "") +
            (if (gain != GAIN_TENTHS_DB) ", gain lowered to ${gain / 10.0} dB (overload)" else "") +
            // Unit IDs stay off the log unless "log everything" is on.
            (if (mdcCount > 0) ", $mdcCount MDC-1200 bursts" + (mdcUnit?.let { u -> if (logAll) " (${u.label})" else if (u.emergency) " (emergency)" else "" } ?: "") else "") +
            (if (logAll) follow?.talker?.let { ", radio $it" } ?: "" else "")
        com.rfsentinel.app.util.HwLogs.sdr.log(made)
        val kind = when { p25 -> "p25"; (nxdn?.frames ?: 0) >= Nxdn.CONFIRM_FRAMES -> "nxdn"; dmr?.confirmed == true -> "dmr"; heardMs > 0 -> "analog"; else -> "unknown" }
        saveRaw(raw, hz, start, kind, "sweep: ${e.snrDb} dB", made, sdr, gain)
        val ctx = appContext
        val rate = demod?.audioRate ?: ImbeDecoder.RATE
        if (heard != null && secs > 0 && ctx != null)
            runCatching { P25Record.saveTransmission(ctx, start, hz, heard, rate,
                mdcUnit?.let { "u" + it.unitText } ?: follow?.talker?.let { "r$it" }) }
                .onSuccess { P25Transcribe.enqueue(ctx, it, heard, rate) }
                .onFailure { com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: transmission sound not saved - ${com.rfsentinel.app.util.HwLog.describe(it)}") }
        return secs > 0
    }

    /** What the NXDN decoder made of a transmission, for the log: frames, voice, the cipher; IDs only with "log everything". */
    private fun nxdnNote(x: Nxdn, cipher: Int) = ", NXDN ${x.frames} frames (${x.badFrames} bad), ${x.voiceFrames} voice" +
        (if (x.voiceFrames > 0) " (%.1f bits fixed each)".format(java.util.Locale.US, x.ambeErrors.toDouble() / x.voiceFrames) else "") +
        (if (x.longestGap >= 0.2) ", longest gap %.1f s".format(java.util.Locale.US, x.longestGap) else "") +
        (if (x.encryptedFrames > 0) ", ${x.encryptedFrames} encrypted" else "") +
        ", " + (Nxdn.cipherLabel(cipher).ifEmpty { "cipher not heard" }) +
        (if (logAll && x.source >= 0) ", unit ${x.source} to ${x.destination}" else "")

    /** What the DMR decoder made of a transmission, for the log: bursts, voice, privacy; IDs only with "log everything". */
    private fun dmrNote(x: Dmr) = ", DMR ${x.bursts} bursts (${x.badBursts} bad), ${x.dataSyncs} data, ${x.voiceFrames} voice" +
        (if (x.voiceFrames > 0) " (%.1f bits fixed each)".format(java.util.Locale.US, x.ambeErrors.toDouble() / x.voiceFrames) else "") +
        (if (x.longestGap >= 0.2) ", longest gap %.1f s".format(java.util.Locale.US, x.longestGap) else "") +
        (if (x.encryptedFrames > 0) ", ${x.encryptedFrames} encrypted" else "") +
        (if (x.heldFrames > 0) ", ${x.heldFrames} before the privacy was known" else "") +
        ", ${x.linkControls} link controls, ${x.headers} headers, ${x.piHeaders} encryption headers" + (if (x.polarityFlips > 0) ", polarity flipped ${x.polarityFlips}×" else "") +
        (if (logAll && x.source >= 0) ", unit ${x.source} to ${x.destination}" else "")

    /** Finds a P25 control channel and follows it; looks again when it goes quiet or none was found. */
    private fun runP25(sdr: SdrDevice, name: String) {
        trunkMode = Mode.P25
        sdr.setGain(GAIN_TENTHS_DB)
        sdr.resetBuffer()
        val hunt = p25Hunt ?: P25Hunt(sdr, readAhead = true, logAll = { logAll },
            bands = { P25Hunt.bandsFor(appContext?.let { com.rfsentinel.app.util.Prefs.p25Bands(it) } ?: P25Hunt.DEFAULT_KEYS) },
            gainTenths = GAIN_TENTHS_DB) { com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: $it") }.also { p25Hunt = it }
        var lastCheck = System.currentTimeMillis(); var away = false
        val stop = {
            val now = System.currentTimeMillis()
            if (now - lastCheck >= 2_000L) { lastCheck = now; away = gone(name) }
            halted || sdr.lost || away || !keeps(Mode.P25)
        }
        com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: P25 control channel receiver, gain ${GAIN_TENTHS_DB / 10.0} dB")
        while (!stop()) {
            // Its last turn's control channel first: no new search when it is still there.
            val known = p25Lock
            if (known == null) status = "$deviceLabel · P25 · looking for a control channel…" + turnNote()
            // Before a scan: the last one that decoded, the site's other control channels (and its neighbours') as this
            // dongle hears them, then the older ones found on earlier runs.
            val lock = (if (known != null && p25Turns.due(System.currentTimeMillis(), p25TurnMs())) nextSystem(hunt, known, stop) else null)
                ?: known ?: hunt.hunt(firstTries(rememberedLocks(), alternates()), stop = stop)
            val back = lock != null && lock === known
            if (lock != null || !stop()) p25Nothing = lock == null && hunt.nothing
            if (lock == null) {
                if (stop()) break
                val wait = if (hunt.weakSeen) P25_WEAK_RETRY_MS else P25_RETRY_MS
                com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: P25 - no control channel decoded (${hunt.tried} channels tried), looking again in ${wait / 1000} s")
                status = "$deviceLabel · P25 · ${hunt.hint ?: "no control channel heard here"} · looking again shortly" + turnNote()
                val until = System.currentTimeMillis() + wait
                while (!stop() && System.currentTimeMillis() < until) Thread.sleep(200)
                continue
            }
            // Frequency and network code stay off the log (together they name the local system), unless "log everything" is on.
            val where = "%.3f MHz · NAC %03X".format(java.util.Locale.US, lock.hz / 1e6, lock.nac)
            com.rfsentinel.app.util.HwLogs.sdr.log((if (back) "$deviceLabel: P25 back on the control channel" else "$deviceLabel: P25 control channel found after ${hunt.tried} tries") +
                (if (logAll) " ($where)" else ""))
            p25Lock = lock
            if (!back) { rememberLock(lock); p25Missed.start(System.currentTimeMillis()); p25Turns.start(System.currentTimeMillis()) }
            if (lock.nac != p25Nac) { // another system: a new list, or its own again when they take turns
                p25Nac = lock.nac
                if (p25TurnMs() > 0) p25OwnLog = p25Logs.getOrPut(lock.nac) { P25Log() }
                else { p25Logs.clear(); p25Log.clear(System.currentTimeMillis()) }
                p25Logs[lock.nac] = p25OwnLog
            }
            status = "$deviceLabel · P25 · control channel $where" + turnNote()
            var messages = 0; var lastStatus = 0L
            var pending: Pair<P25History.Call, Long>? = null; var lastInput = 0L; var inputs = 0; var heard = 0
            var toRecord: P25History.Call? = null; var lastRecord = 0L; var recorded = 0
            var toFollow: P25History.Call? = null; var followed = 0
            var lastInbound = System.currentTimeMillis(); var inbounds = 0; val nearby = HashSet<Int>()
            // A call's input: once it's on the air, tune there for a moment and measure it (the control channel comes back after).
            // A call to play goes first, for as long as it lasts; then a call to record, its voice channel for a few seconds.
            val detour = detour@{
                toFollow?.let { call -> toFollow = null
                    val from = System.currentTimeMillis()
                    if (followCall(sdr, call, stop)) followed++
                    p25Missed.away(System.currentTimeMillis() - from); return@detour true }
                toRecord?.let { call -> toRecord = null; if (recordCall(sdr, call)) recorded++; return@detour true }
                if (inboundDue(lastInbound)) {
                    lastInbound = System.currentTimeMillis()
                    controlInput(lock)?.let { hz ->
                        inbounds++
                        var strongest: Int? = null
                        val got = P25Hunt.inbound(sdr, hz, lock.nac, INBOUND_S, stop) { msg, snr ->
                            strongest = maxOf(strongest ?: snr, snr)
                            if (snr < RadioWatch.activeDb(config.minSnrDb)) return@inbound
                            val tg = p25Log.heardRadio(msg.radio, snr, System.currentTimeMillis())
                            if (nearby.add(msg.radio) && logAll) logHeard("P25 radio ${msg.radio} ${msg.kind} on the control channel's input, $snr dB" +
                                (tg?.let { ", talkgroup $it" } ?: ""))
                            onP25Nearby?.invoke(msg, snr, tg); activity(Mode.P25)
                        }
                        // For tuning "near you" from real drives: what the input held, decoded or not.
                        got?.let { (n, peak) -> com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: P25 control channel input: $n radio messages" +
                            (strongest?.let { ", strongest $it dB" } ?: "") + ", peak level $peak dB, nearby from ${RadioWatch.activeDb(config.minSnrDb)} dB") }
                    }
                    return@detour true
                }
                val (call, hz) = pending ?: return@detour false
                if (System.currentTimeMillis() - call.time < INPUT_DELAY_MS) return@detour false
                pending = null
                val snr = measureInput(sdr, hz) ?: return@detour true
                inputs++
                com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: P25 input check: the talking radio $snr dB above the noise, nearby from " +
                    "${RadioWatch.activeDb(config.minSnrDb)} dB" + (if (logAll) " (" + (call.tg?.let { "talkgroup $it" } ?: "private call") + (call.source?.let { ", radio $it" } ?: "") + ")" else ""))
                if (snr >= RadioWatch.activeDb(config.minSnrDb)) {
                    heard++; p25Log.heardInput(call.tg, call.target, snr, System.currentTimeMillis()); onP25Input?.invoke(call, hz, snr)
                    activity(Mode.P25)
                }
                true
            }
            val detourDue = { toFollow != null || toRecord != null || pending?.let { System.currentTimeMillis() - it.first.time >= INPUT_DELAY_MS } == true ||
                inboundDue(lastInbound) }
            // Never in the middle of a call being played.
            val leave = { stop() || p25Playing == null && toFollow == null && p25Turns.due(System.currentTimeMillis(), p25TurnMs()) }
            val lost = hunt.listen(lock, leave, detour, detourDue) {
                messages++; p25Messages++
                val now = System.currentTimeMillis()
                // Two systems can share a network code: their lists stay apart.
                if (it is P25Tsbk.Site && p25Log.summary().site?.sysId.let { was -> was != null && was != it.sysId }) p25Log.clear(now)
                for (tg in p25Log.add(it, now)) onP25Call?.invoke(tg)
                if (it is P25Tsbk.Site) { learnFrequency(hunt.carrierHz, p25Log.hz(it.channel)); p25Turns.heard(it.sysId, lock, alternates(), now) }
                val calls = p25Log.takeCalls()
                if (calls.isNotEmpty()) activity(Mode.P25)
                appContext?.let { c -> P25History.append(c, calls) }
                if (logAll) for (c in calls) logHeard("P25 call" + (c.tg?.let { " talkgroup $it" } ?: "") + (c.target?.let { " to radio $it" } ?: "") +
                    (c.source?.let { " from radio $it" } ?: "") + (c.hz?.let { " on %.4f MHz".format(java.util.Locale.US, it / 1e6) } ?: "") +
                    (if (c.encrypted) ", encrypted" else "") + (if (c.emergency) ", emergency" else "") + (if (c.phase2) ", Phase 2" else ""))
                val hold = p25Hold
                if (p25Inputs && pending == null && now - lastInput >= INPUT_GAP_MS) {
                    calls.lastOrNull { it.source != null && it.channel != null && (hold == null || it.tg == hold) }?.let { c ->
                        p25Log.inputHz(c.channel!!)?.let { hz -> pending = c to hz; lastInput = now }
                    }
                }
                val listen = p25Listen
                val voice = voiceRx != null
                if ((listen != Listen.OFF || hold != null) && !p25Mute && toFollow == null && (!voice || !voiceBusy && voiceNext.get() == null)) {
                    val ok = calls.filter { !it.encrypted && !it.phase2 && it.hz != null &&
                        (if (hold != null) it.tg == hold else !p25LockedOut(it.tg) && (listen == Listen.ALL || p25IsWatched(it.tg) || p25IsPriority(it.tg))) }
                    (ok.lastOrNull { p25IsPriority(it.tg) } ?: ok.lastOrNull())?.let { toFollow = it }
                    // A priority call that cut the one playing: its channel, as the site repeats it.
                    p25Wanted?.let { (tg, at) ->
                        if (toFollow != null || now - at > PRIORITY_WAIT_MS) p25Wanted = null
                        else p25Log.rows().firstOrNull { r -> r.tg == tg && r.lastAt == now && !r.encrypted && !r.phase2 && r.lastHz != null }?.let { r ->
                            toFollow = P25History.Call(now, r.tg, null, r.lastSource, r.lastChannel, r.lastHz, r.emergency, r.encrypted, null, r.phase2)
                            p25Wanted = null
                        }
                    }
                }
                // A second SDR plays it: the first stays here.
                var handed: P25History.Call? = null
                if (voice) toFollow?.let { c -> toFollow = null; if (voiceNext.compareAndSet(null, c)) handed = c }
                if (listen != Listen.OFF && hold == null && !p25Mute) p25Missed.calls(
                    calls.filter { !p25LockedOut(it.tg) && (listen == Listen.ALL || p25IsWatched(it.tg) || p25IsPriority(it.tg)) }, handed ?: toFollow)
                if (p25Record && hold == null && toRecord == null && now - lastRecord >= RECORD_GAP_MS) {
                    calls.lastOrNull { !it.encrypted && !it.phase2 && it.hz != null && it !== toFollow && it !== handed }?.let { toRecord = it; lastRecord = now }
                }
                if (now - lastStatus >= 2_000L && !halted) { lastStatus = now; status = "$deviceLabel · P25 · control channel $where · $messages messages" +
                    (p25Playing?.let { c -> " · RX2 playing " + (c.tg?.let { "talkgroup $it" } ?: "a private call") } ?: "") + turnNote() }
            }
            if (lost) p25Lock = null
            com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: P25 ${if (lost) "control channel went quiet" else "turn over or stopped"} after $messages messages (${hunt.blocks} blocks in all), " +
                p25Log.rows().let { r -> "${r.size} talkgroups / private calls, ${r.sumOf { it.calls }} calls" } +
                (if (inputs > 0) ", $inputs input checks, $heard radios heard nearby" else "") +
                (if (inbounds > 0) ", $inbounds control channel input checks, ${nearby.size} radios heard calling the site nearby" else "") +
                (if (recorded > 0) ", $recorded calls recorded" else "") +
                (if (followed > 0) ", $followed calls played" else ""))
        }
        speaker?.release(); speaker = null
    }

    /**
     * This system's turn is over: the next one's control channel, or null to stay on [here] (none answered). Now and then
     * the bands are searched for a system not known yet, passing over the channels of those that are.
     */
    private fun nextSystem(hunt: P25Hunt, here: P25Hunt.Lock, stop: () -> Boolean): P25Hunt.Lock? {
        val log = com.rfsentinel.app.util.HwLogs.sdr
        if (p25Turns.scanDue(System.currentTimeMillis())) {
            p25Turns.scanned(System.currentTimeMillis())
            status = "$deviceLabel · P25 · looking for another system…" + turnNote()
            val skip = p25Turns.channels() + alternates() + here.hz
            val found = hunt.hunt(rememberedLocks().filter { hz -> skip.none { kotlin.math.abs(it - hz) <= 6_250L } }, skip = skip, stop = stop)
            log.log("$deviceLabel: P25 turns - searched for another system: ${if (found != null) "one found" else if (stop()) "cut short" else "none"}")
            if (found != null) return found
        }
        for (o in p25Turns.others()) {
            if (stop()) return null
            hunt.hunt(listOf(o.hz), search = false, stop = stop)?.let { return it }
            if (stop()) return null
            p25Turns.lost(o)
            log.log("$deviceLabel: P25 turns - a system heard before is silent now")
        }
        p25Turns.stay(System.currentTimeMillis())
        return null
    }

    /** Settings › Listen for radios nearby is on, nothing else is waiting, and the last listen to the control channel's input was a while ago. */
    private fun inboundDue(last: Long) = p25Inputs && p25Hold == null && System.currentTimeMillis() - last >= INBOUND_GAP_MS

    /** How this dongle's frequencies relate to the site's own: the control channel as heard over as announced (1 when unknown). */
    private fun dongleRatio(): Double {
        val lock = p25Lock ?: return 1.0
        val announced = p25Log.summary().site?.channel?.let(p25Log::hz) ?: return 1.0
        val r = lock.hz.toDouble() / announced
        return if (kotlin.math.abs(r - 1) <= KNOWN_PPM) r else 1.0
    }

    /** Where the radios transmit to the control channel [lock] (as this dongle hears it), once the site's channel table said so. */
    private fun controlInput(lock: P25Hunt.Lock): Long? {
        val site = p25Log.summary().site ?: return null
        val input = p25Log.inputHz(site.channel) ?: return null
        val down = p25Log.hz(site.channel) ?: return null
        // Only when the channel the site names is the one being listened to (not a secondary that didn't say so).
        if (kotlin.math.abs(lock.hz.toDouble() / down - 1) > KNOWN_PPM) return null
        return kotlin.math.round(input * dongleRatio()).toLong()
    }

    /** The site's other control channels and its neighbours', as this dongle hears them (empty before a site was heard). */
    private fun alternates(): List<Long> {
        val r = dongleRatio()
        return p25Log.alternates().map { kotlin.math.round(it * r).toLong() }.filter { hz -> p25Lock?.let { kotlin.math.abs(it.hz - hz) <= 6_250L } != true }
    }

    /**
     * The last control channel that decoded leads: a site announcing many alternates pushed it past the hunt's first tries.
     * One channel heard a few hundred Hz apart (announced vs measured) is tried once: a tester's log tried it twice in a row.
     */
    internal fun firstTries(remembered: List<Long>, alternates: List<Long>): List<Long> {
        val out = ArrayList<Long>()
        for (hz in remembered.take(1) + alternates + remembered.drop(1)) if (out.none { kotlin.math.abs(it - hz) <= 6_250L }) out += hz
        return out
    }

    /** Control channels this dongle found on earlier runs, newest first (kept on the phone only). */
    private fun rememberedLocks(): List<Long> = appContext?.let { c -> com.rfsentinel.app.util.Prefs.p25Known(c).map { it.hz } }.orEmpty()

    private fun rememberLock(lock: P25Hunt.Lock) { appContext?.let { com.rfsentinel.app.util.Prefs.addP25Known(it, lock) } }

    /**
     * Plays [call] live from its voice channel until it ends, goes quiet, or listening stops ([FOLLOW_MAX_MS] at most,
     * unless its talkgroup is held);
     * false when no voice was heard. Frequency kept off the log.
     */
    private fun followCall(sdr: SdrDevice, call: P25History.Call, stop: () -> Boolean, rx: String? = null, own: android.media.AudioTrack? = null): Boolean {
        val hz = call.hz ?: return false
        val who = deviceLabel + (rx?.let { " $it" } ?: "")
        val out = own ?: speaker ?: runCatching { newSpeaker() }.onFailure { com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: P25 no audio output - ${com.rfsentinel.app.util.HwLog.describe(it)}") }
            .getOrNull()?.also { speaker = it } ?: return false
        if (!sdr.tune(hz - INPUT_OFFSET_HZ)) return false
        sdr.resetBuffer()
        val buf = ByteArray(XFER)
        repeat(sdr.settleReads) { sdr.read(buf) }
        var started = false
        val heard = if (saveCalls) ArrayList<ShortArray>() else null
        val raw = if (logAll) P25Record.Baseband(INPUT_OFFSET_HZ, sdr.sampleRate) else null
        // A priority talkgroup's call announced on this voice channel (not while one is held, nor when this one is a priority).
        var priority: Int? = null
        val otherCall = { _: Int, tg: Int ->
            if (priority == null && p25Hold == null && tg != call.tg && p25IsPriority(tg) && !p25IsPriority(call.tg) && !p25LockedOut(tg)) priority = tg
        }
        // LSM even where the control channel read as C4FM: voice decoded better on every real recording (see the sweep's follow).
        val follow = P25Follow(INPUT_OFFSET_HZ.toDouble(), lsm = true, grantClear = !call.encrypted, onOtherCall = otherCall,
            onPosition = ::position) { pcm ->
            heard?.add(pcm.copyOf())
            // A little silence first: voice comes in 180 ms bursts, and the buffer shouldn't run dry between them.
            if (!started) { started = true; out.write(ShortArray(ImbeDecoder.RATE / 5), 0, ImbeDecoder.RATE / 5, android.media.AudioTrack.WRITE_NON_BLOCKING) }
            out.write(pcm, 0, pcm.size, android.media.AudioTrack.WRITE_NON_BLOCKING)
            com.rfsentinel.app.util.Voice.radioHeard()
        }
        p25Playing = call
        com.rfsentinel.app.util.Voice.radioHeard() // its voice is about to come: alerts wait from now, not the first frame
        if (rx == null) status = "$deviceLabel · P25 · playing ${call.tg?.let { "talkgroup $it" } ?: "a private call"}" + turnNote()
        out.play()
        val start = System.currentTimeMillis()
        var fails = 0
        // A radio keying up next to the dongle clips it, as in the sweep's listener: less gain for the call, back after.
        val gain0 = if (rx != null) GAIN_TENTHS_DB else p25Lock?.gainTenths ?: GAIN_TENTHS_DB
        var gain = gain0; var gainAt = 0L
        val ahead = ReadAhead(sdr, buf.size)
        try {
            var talker: String? = null
            while (!stop() && !p25Mute && !follow.ended && fails < STALL_CHUNKS && priority == null &&
                follow.quietS < (if (follow.frames == 0) FOLLOW_START_S else FOLLOW_QUIET_S)) {
                val hold = p25Hold
                if (if (hold != null) hold != call.tg else p25Listen == Listen.OFF || System.currentTimeMillis() - start >= FOLLOW_MAX_MS) break
                val n = ahead.read(buf)
                if (n <= 0) { fails++; continue }
                fails = 0 // stalls in a row end it, not stalls over a long call
                if (P25Hunt.clips(buf, n) * 200 > n && gain > AdsbGain.STEPS.first() && System.currentTimeMillis() - gainAt >= 300) {
                    gain = P25Hunt.lowerGain(gain); sdr.setGain(gain); gainAt = System.currentTimeMillis()
                }
                follow.feed(buf, n / 2)
                raw?.takeIf { it.samples < it.rate * P25Record.RAW_MAX_S }?.feed(buf, n / 2)
                val now = follow.talker?.let { id -> "$id" + (follow.alias?.let { " · $it" } ?: "") }
                if (now != talker && rx == null) { talker = now
                    status = "$deviceLabel · P25 · playing ${call.tg?.let { "talkgroup $it" } ?: "a private call"} · radio $talker" + turnNote() }
            }
        } finally { ahead.close(); p25Playing = null; out.stop(); if (gain != gain0) sdr.setGain(gain0) } // stop: what's buffered still plays
        priority?.let { p25Wanted = it to System.currentTimeMillis() }
        val why = follow.endedBy ?: when {
            priority != null -> "priority call" + (if (logAll) " on talkgroup $priority" else "")
            stop() || p25Mute -> "stopped"
            fails >= STALL_CHUNKS -> "no samples"
            follow.frames == 0 -> "no voice heard"
            follow.quietS >= FOLLOW_QUIET_S -> "voice lost for 2 s"
            else -> "listening changed"
        }
        val made = "$who: P25 call " + (if (follow.frames > 0) "played (%.1f s)".format(java.util.Locale.US, follow.frames * 0.18) else "not played") +
            ", ended: $why" + (if (follow.garbled > 0) ", ${follow.garbled} garbled frames skipped" else "") +
            (if (follow.alias != null) ", talker's name heard" else "") + // never the name itself
            (if (gain != gain0) ", gain lowered to ${gain / 10.0} dB (overload)" else "") + dataNote(follow)
        com.rfsentinel.app.util.HwLogs.sdr.log(made)
        saveRaw(raw, hz, start, "p25", "P25 grant", made, sdr, gain)
        val ctx = appContext
        if (heard != null && follow.frames > 0 && ctx != null) runCatching { P25Record.saveSpeech(ctx, call, heard, follow.talker) }
            .onSuccess { P25Transcribe.enqueue(ctx, it, heard) }
            .onFailure { com.rfsentinel.app.util.HwLogs.sdr.log("$who: P25 call sound not saved - ${com.rfsentinel.app.util.HwLog.describe(it)}") }
        return follow.frames > 0
    }

    /** Log everything: raw I/Q kept for decoding elsewhere ([IqCapture]), [time] its first sample's; under [minS] isn't. */
    private fun saveRaw(raw: P25Record.Baseband?, hz: Long, time: Long, kind: String, trigger: String, decoders: String, sdr: SdrDevice, gain: Int,
                        triggerAt: Int = 0, minS: Double = 1.0) {
        val ctx = appContext ?: return
        if (raw == null || raw.samples == 0 || raw.samples < minS * raw.rate) return
        IqCapture.save(ctx, IqCapture.Shot(raw, hz, time, kind, trigger, decoders, IqCapture.Radio(sdr.label, sdr.sampleRate, sdr.gainDb(gain), sdr.ppm), triggerAt))
    }

    /** Log everything: tunes to [hz] and keeps [RAW_UNKNOWN_S] of it, [widthHz] wide, at the sample rate and gain in use. The caller retunes. */
    private fun capture(sdr: SdrDevice, hz: Long, widthHz: Int, kind: String, trigger: String, decoders: String) {
        if (!sdr.tune(hz - INPUT_OFFSET_HZ)) return
        sdr.resetBuffer()
        val buf = ByteArray(XFER)
        repeat(sdr.settleReads) { sdr.read(buf) }
        val raw = P25Record.Baseband(INPUT_OFFSET_HZ, sdr.sampleRate, IqCapture.rateFor(widthHz))
        val start = System.currentTimeMillis()
        ReadAhead(sdr, buf.size).use { ahead ->
            while (!halted && !sdr.lost && raw.samples < RAW_UNKNOWN_S * raw.rate) { val n = ahead.read(buf); if (n <= 0) break; raw.feed(buf, n / 2) }
        }
        saveRaw(raw, hz, start, kind, trigger, decoders, sdr, GAIN_TENTHS_DB, minS = 0.1)
    }

    /**
     * Log everything, for a scan that stays on one tuning (null with the setting off): feed it every read, trigger it when a
     * signal shows, close it before retuning. The recording starts 0.3 s before the trigger. [gain] and [decoders] (what was
     * made of the signal) are asked when it is saved.
     */
    private fun rawTap(sdr: SdrDevice, hz: Long, offsetHz: Long, rate: Int, seconds: Double, kind: String, trigger: String, gain: () -> Int, decoders: () -> String) =
        if (!logAll) null else IqCapture.Tap(offsetHz, sdr.sampleRate, rate, seconds) { iq, at, started ->
            saveRaw(iq, hz, started, kind, trigger, decoders(), sdr, gain(), at, minS = 0.0)
        }

    /** 8 kHz mono speech out, as media (so it goes to the car or headphones like other audio). */
    private fun newSpeaker(rate: Int = ImbeDecoder.RATE): android.media.AudioTrack = android.media.AudioTrack.Builder()
        .setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(android.media.AudioFormat.Builder().setSampleRate(rate)
            .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT).setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO).build())
        .setTransferMode(android.media.AudioTrack.MODE_STREAM)
        .setBufferSizeInBytes(rate) // half a second
        .build()

    /** Records [P25Record.SECONDS] of [call]'s voice channel to a file; false when nothing was saved. Frequency kept off the log. */
    private fun recordCall(sdr: SdrDevice, call: P25History.Call): Boolean {
        val ctx = appContext ?: return false
        val hz = call.hz ?: return false
        if (!sdr.tune(hz - INPUT_OFFSET_HZ)) return false
        sdr.resetBuffer()
        val buf = ByteArray(XFER)
        repeat(sdr.settleReads) { sdr.read(buf) }
        val rec = P25Record.Baseband(INPUT_OFFSET_HZ, sdr.sampleRate)
        var fails = 0
        ReadAhead(sdr, buf.size).use { ahead ->
            while (rec.samples < P25Record.SECONDS * P25Record.RATE && !halted && fails < STALL_CHUNKS) {
                val n = ahead.read(buf)
                if (n <= 0) { fails++; continue }
                fails = 0
                rec.feed(buf, n / 2)
            }
        }
        if (rec.samples < P25Record.RATE) return false
        val start = System.currentTimeMillis() - rec.samples * 1000L / rec.rate
        val shot = IqCapture.Shot(rec, hz, start, "p25", "P25 grant", "none run", IqCapture.Radio(sdr.label, sdr.sampleRate, sdr.gainDb(p25Lock?.gainTenths ?: GAIN_TENTHS_DB), sdr.ppm))
        val file = runCatching { P25Record.save(ctx, call, shot) }.onFailure { com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: P25 recording not saved - ${com.rfsentinel.app.util.HwLog.describe(it)}"); return false }.getOrThrow()
        com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: P25 call recorded (%.1f s, %d KB)".format(java.util.Locale.US, rec.samples.toDouble() / P25Record.RATE, file.length() / 1024))
        return true
    }

    /** A call's input level in dB above the noise, or null when the tuner didn't get there. Frequency kept off the log. */
    private fun measureInput(sdr: SdrDevice, hz: Long): Int? {
        if (!sdr.tune(hz - INPUT_OFFSET_HZ)) return null
        sdr.resetBuffer()
        val buf = ByteArray(XFER)
        repeat(sdr.settleReads) { sdr.read(buf) }
        val iq = ByteArray(XFER * INPUT_READS)
        var got = 0
        for (i in 0 until INPUT_READS) {
            val n = sdr.read(buf)
            if (n <= 0) break
            System.arraycopy(buf, 0, iq, got, n); got += n
        }
        if (got < 2 * 1024) return null
        return RadioWatch.channelSnrDb(RadioWatch.powerSpectrum(iq, got / 2), sdr.sampleRate, INPUT_OFFSET_HZ)
    }

    /** Finds a paging channel and decodes it; looks again when it goes quiet or none decoded. */
    private fun runPager(sdr: SdrDevice, name: String) {
        sdr.setGain(GAIN_TENTHS_DB)
        sdr.resetBuffer()
        var shown = ""
        fun show(text: String) { shown = text; status = text }
        var stalls = 0
        val hunt = PagerHunt(sdr, { appContext?.let { com.rfsentinel.app.util.Prefs.pagerSpeeds(it) } ?: PagerDemod.SPEEDS }, STREAM_XFER, { stalled ->
            stalls = if (stalled) stalls + 1 else 0
            status = if (stalled) "$deviceLabel · pagers · " + stalledLine(stalls, sdr is RtlTcp) + turnNote() else shown
        }, { logAll }) {
            com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: $it")
        }
        var lastCheck = System.currentTimeMillis(); var away = false
        val stop = {
            val now = System.currentTimeMillis()
            if (now - lastCheck >= 2_000L) { lastCheck = now; away = gone(name) }
            halted || sdr.lost || away || !keeps(Mode.PAGER)
        }
        val onPage = { page: PagerLog.Page, hz: Long ->
            val ignored = appContext?.let { page.capcode in PagerRules.ignored(com.rfsentinel.app.util.Prefs.pagerIgnore(it)) } == true
            // Never the text: pages are never saved or exported.
            if (logAll) logHeard("%s page to capcode %d on %.4f MHz, %s, %d characters%s%s".format(java.util.Locale.US, page.protocol, page.capcode,
                hz / 1e6, page.kind.name.lowercase(), page.text.length, if (page.partial) ", partly garbled" else "", if (ignored) ", ignored" else ""))
            if (!ignored) {
                pagerLog.add(page, hz, System.currentTimeMillis())
                onPagerPage?.invoke(page); activity(Mode.PAGER)
            }
        }
        var next = 0
        while (!stop()) {
            // Frequencies typed in Settings: listen to those in turn, no scan.
            val typed = appContext?.let { c -> RadioSettings.targets(com.rfsentinel.app.util.Prefs.pagerFreqs(c)).map { it.freqHz } }.orEmpty()
            val picked = pagerChannel
            val mine = typed.filter { it == picked }.ifEmpty { typed }
            if (mine.isNotEmpty()) {
                val hz = mine[next++ % mine.size]
                show("$deviceLabel · pagers · listening on %.4f MHz".format(java.util.Locale.US, hz / 1e6) + turnNote())
                val from = System.currentTimeMillis()
                hunt.listen(hz, { stop() || pagerChannel != picked }, onPage)
                if (System.currentTimeMillis() - from < 1_000L) Thread.sleep(1_000L) // the tuner didn't lock: don't spin
                continue
            }
            val known = pagerHz
            if (known == null) show("$deviceLabel · pagers · looking for a paging channel…" + turnNote())
            val hz = known ?: hunt.hunt(stop, onPage)
            if (hz == null) {
                if (stop()) break
                show("$deviceLabel · pagers · nothing decoding here · looking again shortly" + turnNote())
                val until = System.currentTimeMillis() + PAGER_RETRY_MS
                while (!stop() && System.currentTimeMillis() < until) Thread.sleep(200)
                continue
            }
            pagerHz = hz
            show("$deviceLabel · pagers · listening on %.4f MHz".format(java.util.Locale.US, hz / 1e6) + turnNote())
            val before = pagerLog.total
            val quiet = hunt.listen(hz, stop, onPage)
            if (quiet) pagerHz = null
            // A count only: frequency, capcodes and text stay off the log (the frequency too with "log everything").
            com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: pagers ${if (quiet) "channel went quiet" else "turn over or stopped"} after ${pagerLog.total - before} pages" +
                (if (logAll) " on %.4f MHz".format(java.util.Locale.US, hz / 1e6) else ""))
        }
    }

    /**
     * Tire-pressure sensors: [Tpms.CHANNELS] in turn, [TPMS_DWELL_MS] each, every message decoded to [onTpms]. IDs stay
     * off the log (counts only), even with "log everything": they would trace the cars around you.
     */
    private fun runTpms(sdr: SdrDevice, name: String) {
        sdr.setSampleRate(SAMPLE_RATE)
        // Another car's sensors are faint (a few milliwatts, behind a wheel): the tuner's top gain, stepped down
        // while samples clip, as when playing a transmission. Not yet checked against a real car: the log says what it heard.
        var gain = AdsbGain.STEPS.last(); var gainAt = 0L
        sdr.setGain(gain)
        sdr.resetBuffer()
        var lastCheck = System.currentTimeMillis(); var away = false
        val stop = {
            val now = System.currentTimeMillis()
            if (now - lastCheck >= 2_000L) { lastCheck = now; away = gone(name) }
            halted || sdr.lost || away || !keeps(Mode.TPMS)
        }
        if (sdr.sampleRate % Tpms.RATE != 0) {
            // The decoder needs a whole multiple of its rate (an rtl_tcp server may refuse the one asked for).
            com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: tire sensors need ${SAMPLE_RATE / 1000} kS/s, the receiver is at ${sdr.sampleRate / 1000} kS/s: skipped")
            status = "$deviceLabel · tire sensors · couldn't set the sample rate" + turnNote()
            while (!stop()) Thread.sleep(200)
            return
        }
        val buf = ByteArray(STREAM_XFER)
        val sensors = HashSet<String>(); var unlocked = 0
        // Per band, for the log: bursts seen, the strongest one, messages decoded (bursts without messages: a sensor
        // this doesn't decode, or too faint; no bursts: nothing reached the antenna).
        val bursts = IntArray(Tpms.CHANNELS.size); val heard = IntArray(Tpms.CHANNELS.size); val peak = DoubleArray(Tpms.CHANNELS.size)
        var next = 0
        // Per band: its usual floor with the gain taken out (-99: not yet), the last turn's, turns over in a row.
        val usual = DoubleArray(Tpms.CHANNELS.size) { -99.0 }; val lastFloor = DoubleArray(Tpms.CHANNELS.size)
        val over = IntArray(Tpms.CHANNELS.size); val remotes = HashSet<String>()
        while (!stop()) {
            val band = next++ % Tpms.CHANNELS.size
            val hz = Tpms.CHANNELS[band]
            if (!sdr.tune(hz - TPMS_OFFSET_HZ)) { unlocked++; Thread.sleep(200); continue }
            sdr.resetBuffer()
            val demod = Tpms.Demod(sdr.sampleRate, TPMS_OFFSET_HZ.toDouble()) { r ->
                heard[band]++; tpmsMessages++; sensors += r.key; tpmsSensors += r.key
                val now = System.currentTimeMillis()
                tpmsRecent.compute(r.key) { _, o ->
                    TpmsSeen(r.copy(kpa = r.kpa ?: o?.reading?.kpa, tempC = r.tempC ?: o?.reading?.tempC), o?.firstSeen ?: now, now, (o?.count ?: 0) + 1)
                }
                if (tpmsRecent.size > 300) tpmsRecent.values.removeIf { now - it.lastSeen > TPMS_LIST_MS }
                onTpms?.invoke(r)
            }
            var named = 0
            demod.pulses = SubGhz.Pulses(Tpms.RATE) { h, l ->
                for (m in SubGhz.decode(h, l)) {
                    named++
                    val now = System.currentTimeMillis()
                    val key = "${m.protocol}:${m.id}"
                    remotes += key
                    subGhzRecent.compute(key) { _, o -> SubSeen(m, hz / 1e6, o?.firstSeen ?: now, now, (o?.count ?: 0) + 1) }
                    if (subGhzRecent.size > 300) subGhzRecent.values.removeIf { now - it.lastSeen > TPMS_LIST_MS }
                    onSubGhz?.invoke(m)
                }
            }
            val until = System.currentTimeMillis() + TPMS_DWELL_MS
            var fails = 0
            // A burst nothing decoded is kept. Sensor and remote IDs are never written beside it, as in the log.
            var seen = 0
            val tap = rawTap(sdr, hz, TPMS_OFFSET_HZ, Tpms.RATE, RAW_BURST_S, "burst", "tire sensors: a burst nothing decoded", { gain }) {
                "${demod.bursts} bursts this turn, strongest %.0f dB, ${demod.frames} tire messages, $named remotes".format(java.util.Locale.US, demod.peakDb)
            }
            ReadAhead(sdr, buf.size).use { ahead ->
                while (!stop() && System.currentTimeMillis() < until) {
                    val n = ahead.read(buf)
                    if (n <= 0) {
                        if (++fails % STALL_CHUNKS == 0) status = "$deviceLabel · tire sensors · " + stalledLine(fails / STALL_CHUNKS, sdr is RtlTcp) + turnNote()
                        continue
                    }
                    fails = 0
                    val now = System.currentTimeMillis()
                    if (P25Hunt.clips(buf, n) * 200 > n && gain > AdsbGain.STEPS.first() && now - gainAt >= 300) {
                        gain = P25Hunt.lowerGain(gain); sdr.setGain(gain); gainAt = now
                    }
                    tap?.feed(buf, n)
                    val before = demod.frames + named
                    demod.feed(buf, n / 2)
                    if (tap != null && demod.bursts > seen && demod.frames + named == before && demod.peakDb >= RAW_BURST_DB && IqCapture.due("burst $hz", RAW_GAP_MS)) tap.trigger()
                    seen = demod.bursts
                }
            }
            tap?.close()
            bursts[band] += demod.bursts; peak[band] = maxOf(peak[band], demod.peakDb)
            if (!stop()) jamCheck(band, demod.floorDb - sdr.gainDb(gain), usual, lastFloor, over)
            // Every sensor heard shows here: alerts only come for one that follows you, so this is how to see it works.
            if (!halted) status = "$deviceLabel · tire sensors · " + when {
                tpmsSensors.isNotEmpty() || remotes.isNotEmpty() -> "${tpmsSensors.size} tire sensors, ${remotes.size} remotes / sensors heard since start"
                bursts.sum() > 0 -> "none decoded yet, ${bursts.sum()} signals heard on 315 / 433 MHz"
                else -> "nothing heard yet on 315 / 433 MHz"
            } + turnNote()
        }
        // Counts and levels only: sensor IDs would trace the cars around you.
        val bands = Tpms.CHANNELS.indices.joinToString("; ") { b ->
            "%.2f MHz: %d bursts".format(java.util.Locale.US, Tpms.CHANNELS[b] / 1e6, bursts[b]) +
                (if (bursts[b] > 0) ", strongest %.0f dB over the noise".format(java.util.Locale.US, peak[b]) else "") + ", ${heard[b]} messages"
        }
        com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: tire sensors turn over: $bands; ${sensors.size} sensors, ${remotes.size} remotes / sensors, gain ${gain / 10.0} dB" +
            (if (unlocked > 0) ", PLL unlocked $unlocked" else ""))
    }

    /**
     * Key-fob jammer: a band's floor (gain taken out) [JAM_DB]+ over its usual level for two turns in a row, while the
     * other band's isn't (the gain's own effect moves both). A jammer on before the first turns is missed (logged).
     */
    private fun jamCheck(band: Int, floor: Double, usual: DoubleArray, last: DoubleArray, over: IntArray) {
        last[band] = floor
        if (usual[band] < -98) { usual[band] = floor; return }
        val rise = floor - usual[band]
        val other = (band + 1) % usual.size
        val otherRise = if (usual[other] < -98) 0.0 else last[other] - usual[other]
        if (rise >= JAM_DB && otherRise < JAM_DB / 2) {
            if (++over[band] == 2) {
                val mhz = Tpms.CHANNELS[band] / 1e6
                com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: %.2f MHz floor %.0f dB over its usual level two turns in a row: jammer?".format(java.util.Locale.US, mhz, rise))
                onJammer?.invoke(mhz, rise)
            }
        } else {
            over[band] = 0
            // The usual level follows slowly (quickly down), never while raised.
            if (rise < JAM_DB) usual[band] += if (rise < 0) rise / 2 else rise / 8
        }
    }

    /** One look at FM radio, chunk by chunk, then at the weather channels, all inside one tuned chunk away from the centre spike. */
    private fun checkAntenna(sdr: SdrDevice): AntennaReading {
        sdr.setSampleRate(SAMPLE_RATE)
        sdr.setGain(GAIN_TENTHS_DB)
        // The strongest station against the quietest chunk: a city's FM band can be full from end to end in places.
        var fmHz = 0L; var fmPeak = Float.NEGATIVE_INFINITY; var floor = Float.POSITIVE_INFINITY; var chunks = 0
        for (center in FM_CENTERS) {
            if (halted || sdr.lost) break
            val (offset, peak, quiet) = RadioWatch.widePeak(spectrum(sdr, center) ?: continue, sdr.sampleRate, FM_WIDTH_HZ)
            chunks++
            if (peak > fmPeak) { fmPeak = peak; fmHz = center + offset }
            if (quiet < floor) floor = quiet
        }
        val weatherCenter = WEATHER_HZ.first() - INPUT_OFFSET_HZ
        val weather = spectrum(sdr, weatherCenter)?.let { psd -> WEATHER_HZ.map { RadioWatch.channelSnrDb(psd, sdr.sampleRate, it - weatherCenter) } }
        if (chunks == 0 && weather == null) return AntennaReading(0, 0, 0, 0, ok = false)
        val fmDb = if (chunks == 0) 0 else (fmPeak - floor).toInt()
        val best = weather?.indices?.maxBy { weather[it] }
        // FM stations sit on a 100 kHz grid.
        val reading = AntennaReading((fmHz + 50_000) / 100_000 * 100_000, fmDb, best?.let { WEATHER_HZ[it] } ?: 0, best?.let { weather[it] } ?: 0)
        // Levels only: which station is strongest would tell where the phone is (unless "log everything" is on).
        com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: antenna check: FM radio $fmDb dB in $chunks of ${FM_CENTERS.size} chunks, " +
            "weather channels ${weather?.max() ?: "not read"} dB, gain ${GAIN_TENTHS_DB / 10.0} dB" +
            (if (logAll) ", strongest FM %.1f MHz, weather %.3f MHz".format(java.util.Locale.US, reading.fmHz / 1e6, reading.weatherHz / 1e6) else ""))
        return reading
    }

    /** Hops [FINDER_CENTERS] while [finder] is set: a key fob sends for a fraction of a second, so each look is short. */
    private fun runFinder(sdr: SdrDevice, name: String) {
        sdr.setSampleRate(SAMPLE_RATE)
        sdr.setGain(GAIN_TENTHS_DB)
        com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: finding a remote's frequency")
        status = "$deviceLabel · finding a remote's frequency"
        var cycles = 0; var hits = 0; var best = 0; var lastCheck = System.currentTimeMillis()
        val pick = RemoteFinder()
        while (!halted && !sdr.lost && !reapplyNow && finder != null) {
            if (System.currentTimeMillis() - lastCheck >= 2_000L) { lastCheck = System.currentTimeMillis(); if (gone(name)) break }
            for (center in FINDER_CENTERS) {
                val tell = finder ?: break
                val reads = spectra(sdr, center, FINDER_READS) ?: continue
                pick.look(center, reads.map { P25Hunt.candidates(center, it, sdr.sampleRate, FINDER_MIN_DB) })?.let {
                    hits++; best = maxOf(best, it.snrDb.toInt()); tell(it.hz, it.snrDb.toInt())
                    if (logAll) logHeard("remote finder: %.4f MHz %.0f dB".format(java.util.Locale.US, it.hz / 1e6, it.snrDb))
                }
            }
            val wasReady = pick.ready
            pick.endRound(); cycles++
            if (!wasReady && pick.ready) finder?.invoke(0L, 0) // what was already on the air is learnt: press now
        }
        // Levels only: a remote's frequency could single out the car or the house (unless "log everything" is on).
        com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: remote finder off after $cycles rounds, $hits signals heard" +
            (if (hits > 0) ", strongest $best dB" else ""))
    }

    /** Tunes to [center] and throws away what was sampled before; false when the tuner failed. */
    private fun settle(sdr: SdrDevice, center: Long): Boolean {
        if (!sdr.tune(center)) return false
        sdr.resetBuffer()
        val buf = ByteArray(XFER)
        repeat(sdr.settleReads) { sdr.read(buf) }
        return true
    }

    /** A power spectrum of each of [reads] USB reads (~4 ms each) with the SDR tuned to [center]; null when the tuner failed. */
    private fun spectra(sdr: SdrDevice, center: Long, reads: Int): List<FloatArray>? {
        if (!settle(sdr, center)) return null
        val buf = ByteArray(XFER)
        return (0 until reads).mapNotNull { sdr.read(buf).takeIf { it >= 2 * 1024 }?.let { n -> RadioWatch.powerSpectrum(buf, n / 2) } }
    }

    /** A pass over 2.4 and 4.9 GHz: [peaks], [steadies] and [empty] looks without samples; what [RawLook] timed at 2.4 GHz. */
    private class RawSweep {
        val peaks = ArrayList<SdrWaterfall.Segment>(); val steadies = ArrayList<SdrWaterfall.Segment>(); var empty = 0
        val bursts = ArrayList<Pair<Long, Int>>(); val wide = ArrayList<Long>()
        /** The fewest and the most reads a 2.4 GHz look brought. */
        var fewest = Int.MAX_VALUE; var most = 0
    }
    private var rawTurn = 0

    /**
     * One pass at [WIFI_RATE] (already set). 2.4 GHz: [LOOK_MS] on each part of the band when [whole], enough to tell how long a
     * signal holds its channel; else on two of them in turn and [GLANCE_MS] on the others. 4.9 GHz: a few reads.
     */
    private fun rawSweep(sdr: SdrDevice, whole: Boolean): RawSweep {
        val out = RawSweep()
        for ((i, c) in WIFI_CENTERS.withIndex()) {
            val long = whole || (i - rawTurn).mod(WIFI_CENTERS.size) < 2
            val look = rawLook(sdr, c, if (long) LOOK_MS else GLANCE_MS, out)
            if (look == null) { out.empty++; out.peaks += SdrWaterfall.blank(c, sdr.sampleRate, RawLook.HALF_HZ, "2.4 GHz"); continue }
            out.fewest = minOf(out.fewest, look.reads); out.most = maxOf(out.most, look.reads)
            // Peak hold: a Bluetooth hop or a Wi-Fi beacon is shorter than one read. Steady: what stayed on.
            out.peaks += SdrWaterfall.segment(c, look.peak(), sdr.sampleRate, RawLook.HALF_HZ, "2.4 GHz")
            out.steadies += SdrWaterfall.segment(c, look.steady(), sdr.sampleRate, RawLook.HALF_HZ, "2.4 GHz")
        }
        rawTurn += 2
        for (c in PS49_CENTERS) {
            val reads = spectra(sdr, c, PS49_READS)
            if (reads.isNullOrEmpty()) { out.empty++; out.peaks += SdrWaterfall.blank(c, sdr.sampleRate, RawLook.HALF_HZ, "4.9 GHz"); continue }
            fun hold(pick: (Float, Float) -> Float) = SdrWaterfall.segment(c, reads.reduce { a, b -> FloatArray(a.size) { pick(a[it], b[it]) } }, sdr.sampleRate, RawLook.HALF_HZ, "4.9 GHz")
            out.peaks += hold { a, b -> maxOf(a, b) }
            out.steadies += hold { a, b -> minOf(a, b) }
        }
        lastRawMs = System.currentTimeMillis()
        return out
    }

    /** [ms] at [center], its timed signals into [out]; null when the tuner or the samples failed. */
    private fun rawLook(sdr: SdrDevice, center: Long, ms: Long, out: RawSweep): RawLook? {
        if (!settle(sdr, center)) return null
        val buf = ByteArray(XFER); val look = RawLook(center)
        val t0 = System.nanoTime()
        var now = t0
        while (now - t0 < ms * 1_000_000) {
            val n = sdr.read(buf)
            if (n <= 0) break
            look.add(buf, n / 2)
            now = System.nanoTime()
        }
        if (look.reads == 0) return null
        out.bursts += look.bursts((now - t0) / 1_000_000); out.wide += look.wide()
        return look
    }

    /** A raw sweep into the HackRF's checks; how many signal shapes it matched. */
    private fun rawFeed(r: RawSweep, now: Long): Int =
        hackRaw.feed(r.peaks, r.steadies.takeIf { it.size == r.peaks.size }, now, r.bursts, r.wide).onEach { RawSignatures.onFound?.invoke(it) }.size

    /** The 2.4 GHz view ([wifiBand]): HackRF only; the SDR's other scans wait until it's turned off or the screen closes. */
    private fun runWifiBand(sdr: SdrDevice, name: String) {
        if (sdr !is HackRf) { phoneWifiBand(name); return }
        sdr.setSampleRate(WIFI_RATE)
        sdr.setGain(GAIN_TENTHS_DB)
        com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: 2.4 GHz view on, ${sdr.sampleRate / 1_000_000} MS/s")
        status = "$deviceLabel · 2.4 GHz view · Wi-Fi, Bluetooth, drones, video senders"
        var lastCheck = System.currentTimeMillis(); var sweeps = 0; var empty = 0; var found = 0
        val began = lastCheck; var fewest = Int.MAX_VALUE; var most = 0
        while (!halted && !sdr.lost && !reapplyNow && wifiBand && tuneHz == null && finder == null && antennaCheck == null) {
            if (System.currentTimeMillis() - lastCheck >= 2_000L) { lastCheck = System.currentTimeMillis(); if (gone(name)) break }
            val line = ++sweepLines
            val r = rawSweep(sdr, whole = true)
            empty += r.empty; sweeps++; if (r.most > 0) { fewest = minOf(fewest, r.fewest); most = maxOf(most, r.most) }
            val now = System.currentTimeMillis()
            found += rawFeed(r, now)
            SdrWaterfall.background(SdrWaterfall.Row(r.peaks.filter { it.band == "2.4 GHz" }, tuned = false, at = now, sweep = line))
        }
        // Counts only: no frequencies of anyone's devices.
        com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: 2.4 GHz view off after $sweeps sweeps of ${(System.currentTimeMillis() - began) / maxOf(1, sweeps)} ms, $found raw-signal matches" +
            (if (most > 0) ", $fewest to $most reads a look" else "") + (if (empty > 0) ", $empty hops without samples" else ""))
    }

    /**
     * The 2.4 GHz view on an SDR that can't tune there: drawn from the phone's own Wi-Fi and Bluetooth scans
     * ([WifiSpectrum]), a row a second. The SDR idles meanwhile, like on the zoomed-in view.
     */
    private fun phoneWifiBand(name: String) {
        phoneBand = true
        try { phoneWifiBandLoop(name) } finally { phoneBand = false }
    }

    /** True while [phoneWifiBand] runs: an ESP32 SDR ([com.rfsentinel.app.esp.EspSdr]) draws the band instead when plugged in. */
    @Volatile var phoneBand = false

    private fun phoneWifiBandLoop(name: String) {
        com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: 2.4 GHz view from the phone's Wi-Fi and Bluetooth scans (the SDR can't tune there)")
        status = "2.4 GHz from the phone's Wi-Fi and Bluetooth scans · $deviceLabel stops near 1.7 GHz, a HackRF shows every signal"
        var lastCheck = System.currentTimeMillis()
        while (!halted && !reapplyNow && wifiBand && tuneHz == null && finder == null && antennaCheck == null) {
            val now = System.currentTimeMillis()
            if (now - lastCheck >= 2_000L) { lastCheck = now; if (gone(name)) break }
            if (com.rfsentinel.app.esp.EspSdr.connected) { Thread.sleep(500); continue }
            val heard = com.rfsentinel.app.service.DeviceRegistry.band24(now, 120_000L, 10_000L)
            SdrWaterfall.listener?.invoke(SdrWaterfall.Row(listOf(WifiSpectrum.segment(heard)), tuned = false, at = now, sweep = ++sweepLines))
            Thread.sleep(1_000L)
        }
    }

    /** The power spectrum with the SDR tuned to [center]; null when the tuner or the samples failed. */
    private fun spectrum(sdr: SdrDevice, center: Long): FloatArray? {
        if (!sdr.tune(center)) return null
        sdr.resetBuffer()
        val buf = ByteArray(XFER)
        repeat(sdr.settleReads) { sdr.read(buf) }
        val iq = ByteArray(XFER * INPUT_READS)
        var got = 0
        for (i in 0 until INPUT_READS) {
            val n = sdr.read(buf)
            if (n <= 0) break
            System.arraycopy(buf, 0, iq, got, n); got += n
        }
        if (got < 2 * 1024) return null
        return RadioWatch.powerSpectrum(iq, got / 2)
    }

    /**
     * Holds [tuneHz] for the waterfall screen: a row of the ~2 MHz around it every few tens of ms. With [listen] on,
     * it's also played: tuned [INPUT_OFFSET_HZ] below so the channel sits clear of the centre spike, read without gaps.
     */
    private fun runTuned(sdr: SdrDevice, name: String) {
        val hz = tuneHz ?: return
        val listening = listen
        val center = if (listening) hz - INPUT_OFFSET_HZ else hz
        sdr.setSampleRate(SAMPLE_RATE)
        sdr.setGain(GAIN_TENTHS_DB)
        val mhz = "%.3f MHz".format(java.util.Locale.US, hz / 1e6)
        val still = { !halted && !sdr.lost && tuneHz == hz && listen == listening && antennaCheck == null && finder == null && !reapplyNow }
        if (!sdr.tune(center)) {
            com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: the tuner didn't lock on $mhz")
            status = "$deviceLabel · waterfall: the tuner can't tune to $mhz"
            while (still()) Thread.sleep(100)
            return
        }
        sdr.resetBuffer()
        val buf = ByteArray(XFER)
        repeat(sdr.settleReads) { sdr.read(buf) }
        // Listening: the channel demodulated to the speaker; without an audio output the waterfall carries on alone.
        var speakerOut: android.media.AudioTrack? = null
        val demod = if (!listening) null else AudioDemod(AudioDemod.modeFor(hz), INPUT_OFFSET_HZ, sdr.sampleRate) { pcm, n ->
            speakerOut?.write(pcm, 0, n)
        }
        // Narrow FM: an MDC-1200 burst names the radio keying up (unit ID, or an emergency), shown on the status line.
        var mdcCount = 0
        demod?.takeIf { it.mode == AudioDemod.Mode.NFM }?.let { d ->
            val mdc = Mdc1200(d.audioRate) { p ->
                mdcCount++
                status = "$deviceLabel · waterfall on $mhz · listening, ${d.mode.label} · ${p.label}"
                if (logAll) logHeard("MDC-1200 on $mhz: ${p.label}, opcode %02X argument %02X".format(p.op, p.arg))
            }
            d.tap = mdc::sample
        }
        if (demod != null) speakerOut = runCatching { newSpeaker(demod.audioRate).also { it.play() } }
            .onFailure { com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: no audio output for listening - ${com.rfsentinel.app.util.HwLog.describe(it)}") }
            .getOrNull()
        val ahead = if (listening) ReadAhead(sdr, XFER) else null
        val tap = if (demod?.mode != AudioDemod.Mode.NFM) null else rawTap(sdr, hz, INPUT_OFFSET_HZ, P25Record.RATE, 10.0, "tuned", "waterfall: the squelch opened", { GAIN_TENTHS_DB }) { "$mdcCount MDC-1200 bursts since tuning" }
        val what = demod?.let { "listening, ${it.mode.label}" } ?: "radio sweep paused"
        com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: waterfall on $mhz ($what)")
        status = "$deviceLabel · waterfall on $mhz · " + (if (demod != null && speakerOut == null) "no audio output" else what)
        val iq = ByteArray(XFER * TUNED_READS)
        var lastRow = 0L; var lastCheck = System.currentTimeMillis(); var fails = 0; var lastHeard = 0L
        try { while (still()) {
            if (System.currentTimeMillis() - lastCheck >= 2_000L) { lastCheck = System.currentTimeMillis(); if (gone(name)) break }
            var got = 0
            for (i in 0 until TUNED_READS) {
                val n = ahead?.read(buf) ?: sdr.read(buf)
                if (n <= 0) break
                tap?.feed(buf, n)
                val shut = demod?.open == false
                demod?.feed(buf, n / 2)
                if (shut && demod?.open == true && tap?.recording == false && IqCapture.due("tuned", RAW_GAP_MS)) tap.trigger()
                if (demod?.open == true && speakerOut != null) com.rfsentinel.app.util.Voice.radioHeard()
                System.arraycopy(buf, 0, iq, got, n); got += n
            }
            if (got < 2 * 1024) {
                if (++fails % STALL_CHUNKS == 0) sdr.resetBuffer()
                continue
            }
            fails = 0
            val now = System.currentTimeMillis()
            val logNow = now - lastHeard >= TUNED_LOG_MS && logAll
            val listener = SdrWaterfall.listener
            if (!logNow && (listener == null || now - lastRow < TUNED_ROW_MS)) continue
            val psd = RadioWatch.powerSpectrum(iq, got / 2)
            if (logNow) { lastHeard = now; logHeard("waterfall on $mhz: ${P25Hunt.heard(P25Hunt.candidates(center, psd, sdr.sampleRate))}") }
            if (listener == null || now - lastRow < TUNED_ROW_MS) continue
            lastRow = now
            // The outer tenth on each side rolls off in the receiver's filter: left out.
            listener(SdrWaterfall.Row(listOf(SdrWaterfall.segment(center, psd, sdr.sampleRate, sdr.sampleRate * 0.45, null)), tuned = true, at = now))
        } } finally {
            ahead?.close()
            tap?.close()
            speakerOut?.let { runCatching { it.stop(); it.release() } }
        }
        com.rfsentinel.app.util.HwLogs.sdr.log("$deviceLabel: waterfall left $mhz" + (if (listening) ", stopped listening" else "") +
            (if (mdcCount > 0) ", $mdcCount MDC-1200 bursts" else ""))
    }
}
