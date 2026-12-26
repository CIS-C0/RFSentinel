package com.rfsentinel.app.sdr

import kotlin.math.abs

/**
 * Motorola SmartNet / SmartZone, the trunked radio system before P25: its 3600 baud two-level FSK control channel, from
 * raw I/Q to the same messages a P25 control channel gives ([P25Tsbk.Msg]), so the talkgroup list, watches, history and
 * call playing work on both. The control channel sends 84-bit words (OSWs) nonstop: an 8-bit sync, then 76 interleaved
 * bits carrying an address, a group flag and a command, with parity and a CRC. A message is one or two of them.
 *
 * Framing, interleave, error correction, CRC and the meaning of the words follow OP25 (rx_smartnet.cc and
 * tk_smartnet.py, Copyright 2020 Graham J. Norbury, GPL-3.0-or-later; see NOTICE.md). Pure: unit-tested.
 */
object SmartNet {

    const val BAUD = 3600
    private const val SYNC = 0xAC
    private const val FRAME = 84
    private const val PAYLOAD = 76

    /** One outbound word: [addr] a talkgroup, radio or system, [cmd] a channel number or a command. */
    data class Osw(val addr: Int, val group: Boolean, val cmd: Int)

    /** Raw I/Q to words: the channel [offsetHz] from the tuned centre. A word whose CRC failed gives null. */
    class Demod(offsetHz: Long, inputRate: Int = P25Demod.SAMPLE_RATE, private val onOsw: (Osw?) -> Unit) {
        private val framer = Framer(onOsw)
        private val fsk = FskBits(offsetHz, inputRate, BAUD, deviationHz = 2_300.0, cutHz = 6_000.0, box = 6, onBit = framer::bit)
        val good get() = framer.good
        val bad get() = framer.bad
        /** The carrier's distance from where it was expected. */
        val centreHz get() = fsk.centreHz
        fun feed(buf: ByteArray, count: Int) = fsk.feed(buf, count)
    }

    /** Bits to words. The dongle's side of the carrier may turn the bits over: both ways are looked for until one gives words. */
    class Framer(private val onOsw: (Osw?) -> Unit) {
        var good = 0; private set
        var bad = 0; private set
        private val ring = IntArray(FRAME + 8); private var at = 0
        private var bits = 0L; private var goodAt = Long.MIN_VALUE / 2
        /** 1 when the bits come turned over; null until the first good word. */
        private var flip: Int? = null

        fun bit(b: Boolean) {
            ring[at] = if (b) 1 else 0; if (++at == ring.size) at = 0
            if (++bits < ring.size) return
            // The sync at both ends of the word: 16 bits. Where the next word is due, a few of them may be wrong.
            val since = bits - goodAt
            val due = since % FRAME == 0L && since <= HOLD_FRAMES * FRAME
            val wrong = syncErrors(0) + syncErrors(FRAME)
            val turned = when {
                flip != 1 && (wrong == 0 || due && wrong <= SYNC_ERRORS) -> 0
                flip != 0 && (wrong == 16 || due && 16 - wrong <= SYNC_ERRORS) -> 1
                else -> { if (due) { bad++; onOsw(null) }; if (since > HOLD_FRAMES * FRAME) flip = null; return }
            }
            val osw = decode(IntArray(PAYLOAD) { ring[(at + 8 + it) % ring.size] xor turned })
            if (osw != null) { good++; goodAt = bits; flip = turned; onOsw(osw) }
            else if (due) { bad++; onOsw(null) }
        }

        private fun syncErrors(from: Int): Int {
            var e = 0
            for (k in 0 until 8) if (ring[(at + from + k) % ring.size] != (SYNC shr (7 - k) and 1)) e++
            return e
        }
    }

    /** The 76 bits after the sync to a word, or null when its CRC fails. */
    internal fun decode(payload: IntArray): Osw? {
        val raw = IntArray(PAYLOAD)
        for (k in 0 until PAYLOAD / 4) for (l in 0 until 4) raw[k * 4 + l] = payload[k + l * 19]
        // Each bit is followed by itself added to the one before: two parities off in a row mean the bit they share is wrong.
        fun off(k: Int) = raw[2 * k + 1] != raw[2 * k] xor (if (k > 0) raw[2 * k - 2] else 0)
        val b = IntArray(PAYLOAD / 2 - 1) { k -> raw[2 * k] xor (if (off(k) && off(k + 1)) 1 else 0) }
        fun number(from: Int, len: Int): Int { var v = 0; for (i in from until from + len) v = v shl 1 or b[i]; return v }
        if (number(27, 10) xor 0x3FF != crc(b)) return null
        return Osw(number(0, 16) xor ADDR_XOR, b[16] == 0, number(17, 10) xor CMD_XOR)
    }

    /** Over the first 27 bits of [b]. */
    internal fun crc(b: IntArray): Int {
        var acc = 0x0393; var op = 0x036E
        for (i in 0 until 27) {
            op = if (op and 1 == 1) (op shr 1) xor 0x0225 else op shr 1
            if (b[i] == 1) acc = acc xor op
        }
        return acc
    }

    internal const val ADDR_XOR = 0x33C7 xor 0xFFFF
    internal const val CMD_XOR = 0x32A xor 0x3FF
    /** Words lost in a row before the framer looks for the sync anew. */
    private const val HOLD_FRAMES = 20
    private const val SYNC_ERRORS = 3

    /** Channels [first]..[last] of a band plan: [baseHz] + n × [stepHz], as channel table [id] of [P25Tsbk.Iden]. */
    internal class Segment(val id: Int, val first: Int, val last: Int, val baseHz: Long, val stepHz: Int = 25_000)

    /** A system's channel numbers to frequencies. Standard plans only. */
    internal enum class Plan(private val txOffsetHz: Long, private vararg val segments: Segment) {
        /** 800 MHz after rebanding. 0x230-0x2CF exist only in the older plan and keep its frequencies. */
        REBANDED(-45_000_000L, Segment(0, 0, 0x1B7, 851_012_500L), Segment(1, 0x1B8, 0x22F, 851_025_000L),
            Segment(2, 0x230, 0x2CF, 851_012_500L + 0x230 * 25_000L), *Top.ALL),
        STANDARD(-45_000_000L, Segment(0, 0, 0x2CF, 851_012_500L), *Top.ALL),
        /** 800 MHz near the Mexican border. */
        SPLINTER(-45_000_000L, Segment(0, 0, 0x257, 851_000_000L), Segment(1, 0x258, 0x2CF, 866_012_500L), *Top.ALL),
        BAND_900(-39_000_000L, Segment(0, 0, 0x1DE, 935_012_500L, 12_500));

        private object Top {
            val ALL = arrayOf(Segment(3, 0x2D0, 0x2F7, 866_000_000L), Segment(4, 0x32F, 0x33F, 867_000_000L),
                Segment(5, 0x3C1, 0x3FE, 867_425_000L), Segment(6, 0x3BE, 0x3BE, 868_975_000L))
        }

        val tables get() = segments.map { P25Tsbk.Iden(it.id, it.baseHz, it.stepHz, 1, txOffsetHz) }
        /** [cmd] as a [P25Tsbk] channel (4-bit table, 12-bit number), or null when it is a command. */
        fun channel(cmd: Int): Int? = segments.firstOrNull { cmd in it.first..it.last }?.let { it.id shl 12 or (cmd - it.first) }
        fun hz(cmd: Int): Long? = segments.firstOrNull { cmd in it.first..it.last }?.let { it.baseHz + (cmd - it.first).toLong() * it.stepHz }
    }

    /** The plan that puts control channel [cmd] where it is heard ([hz]); most systems' when several do. */
    internal fun planFor(cmd: Int, hz: Long): Plan {
        val near = Plan.entries.filter { p -> p.hz(cmd)?.let { abs(it - hz) <= PLAN_HZ } == true }
        return near.minByOrNull { p -> abs(p.hz(cmd)!! - hz) / PLAN_STEP_HZ } ?: if (hz > 900_000_000L) Plan.BAND_900 else Plan.REBANDED
    }
    /** A dongle's crystal may be this far off... */
    private const val PLAN_HZ = 45_000L
    /** ...and one plan only wins over another by more than this. */
    private const val PLAN_STEP_HZ = 7_000L

    /**
     * Words to messages. [hz]: where the control channel is heard, which tells the band plan. Digital calls are noted in
     * [digital]: their voice is P25, the others' analog FM.
     *
     * shortcut: 800 and 900 MHz plans only. VHF and UHF systems number their channels their own way: they need the plan
     * typed in Settings if someone wants them.
     */
    class Parser(private val hz: Long) {
        private var plan = if (hz > 900_000_000L) Plan.BAND_900 else Plan.REBANDED
        private var planSure = false
        private var tablesSent = false
        private var tablesFor: Int? = null
        private var first: Osw? = null
        private var idleBetween = false
        private var sysId: Int? = null
        private var control: Int? = null
        /** Talkgroups whose last grant was for a digital (P25 voice) channel; the others in [analog]. */
        val digital = HashSet<Int>()
        val analog = HashSet<Int>()

        fun add(o: Osw?): List<P25Tsbk.Msg> {
            if (o == null) { first = null; return emptyList() } // half a message is worse than none
            if (o.cmd == IDLE) { idleBetween = true; return emptyList() }
            val a = first
            first = null
            // An idle word may cut a message in two; before a channel word it was the message's own second half.
            val ch = plan.channel(o.cmd)
            val pair = if (a != null && !(idleBetween && ch != null)) pair(a, o, ch) else null
            idleBetween = false
            if (pair != null) return pair
            if (o.cmd == ANALOG || o.cmd == DIGITAL) { first = o; return emptyList() }
            if (ch == null) return emptyList()
            if (o.group) return if (planSure && tg(o) != 0) listOf(P25Tsbk.GrantUpdate(listOf(ch to tg(o)))) else emptyList()
            return if (o.addr and 0xFF00 == CONTROL) site(o.cmd) else emptyList()
        }

        private fun tg(o: Osw) = o.addr and 0xFFF0

        /** Two words that belong together, or null when they don't. */
        private fun pair(a: Osw, o: Osw, ch: Int?): List<P25Tsbk.Msg>? {
            if (ch != null) return when {
                !o.group && o.addr and 0xFF00 == CONTROL && a.cmd == ANALOG -> { system(a.addr); site(o.cmd) }
                !planSure -> emptyList() // which frequency isn't known yet
                o.group && tg(o) != 0 && (a.cmd == ANALOG || a.group) -> {
                    val tg = tg(o)
                    if (a.cmd == DIGITAL) { digital += tg; analog -= tg } else { analog += tg; digital -= tg }
                    if (a.addr == 0) listOf(P25Tsbk.GrantUpdate(listOf(ch to tg)))
                    else listOf(P25Tsbk.Grant(ch, tg, null, a.addr, o.addr and 7 in EMERGENCY, o.addr and 8 != 0))
                }
                // A private call: the radio called comes first.
                !o.group && o.addr != 0 && a.addr != 0 -> listOf(P25Tsbk.Grant(ch, null, a.addr, o.addr, false, false))
                else -> null
            }
            if (a.cmd != ANALOG) return null
            val plain = !a.group && !o.group
            return when {
                o.cmd == 0x30B && o.addr and 0xFC00 == 0x2800 && o.group -> { system(a.addr); site(o.addr and 0x3FF) }
                o.cmd == 0x30B && o.addr and 0xFC00 == 0x6000 -> {
                    system(a.addr)
                    val at = plan.channel(o.addr and 0x3FF)
                    when {
                        at == null || !planSure -> emptyList()
                        o.group -> listOf(P25Tsbk.Neighbor(0, 0, at))
                        else -> listOf(P25Tsbk.Secondary(0, 0, listOf(at)))
                    }
                }
                o.cmd == 0x310 && plain -> listOf(P25Tsbk.Affiliation(a.addr, tg(o)))
                o.cmd == 0x319 && plain -> listOf(P25Tsbk.RadioEvent("call alert", o.addr, a.addr))
                o.cmd == 0x340 && a.group && o.group && a.addr and 7 in PATCHED -> {
                    val sg = o.addr and 0xFFF shl 4; val member = a.addr and 0xFFF0
                    if (sg == 0 || member == 0 || sg == member) emptyList() else listOf(P25Tsbk.Patch(sg, listOf(member), true))
                }
                // The patch taken apart.
                o.cmd == 0x30B && o.group && o.addr == 0x2021 && a.addr and 7 in PATCHED -> listOf(P25Tsbk.Patch(a.addr and 0xFFF0, emptyList(), false))
                o.cmd in SECOND_ONLY -> emptyList()
                else -> null
            }
        }

        private fun system(id: Int) { sysId = id }

        /** The control channel says its own number: with where it is heard, that gives the plan. */
        private fun site(cmd: Int): List<P25Tsbk.Msg> {
            control = cmd
            val was = plan
            plan = planFor(cmd, hz); planSure = true
            val out = ArrayList<P25Tsbk.Msg>()
            val id = sysId; val ch = plan.channel(cmd)
            // The site first: another system starts a new list, which needs the tables again.
            if (id != null && ch != null) out += P25Tsbk.Site(null, id, null, null, ch)
            if (!tablesSent || plan != was || id != tablesFor) { tablesSent = true; tablesFor = id; out += plan.tables }
            return out
        }

        private companion object {
            const val IDLE = 0x2F8
            const val ANALOG = 0x308
            const val DIGITAL = 0x321
            const val CONTROL = 0x1F00
            val EMERGENCY = setOf(2, 4, 5)
            val PATCHED = setOf(3, 4, 5, 7)
            /** Second words of messages not used here: never a first word. */
            val SECOND_ONLY = setOf(0x300, 0x302, 0x303, 0x30A, 0x30B, 0x30D, 0x311, 0x315, 0x317, 0x318, 0x31A, 0x31B, 0x320, 0x322, 0x32E)
        }
    }
}

/**
 * Finds a SmartNet control channel and follows it for one turn: messages to [onMsg], and calls worth hearing played
 * through [play] in between. Levels and counts to the log; frequencies and numbers only with "log everything".
 */
class SmartNetWatch(
    private val turn: SdrTurn,
    /** Where the control channel was on the last turn; null: look for it. */
    var lockHz: Long?,
    /** Takes in a message; the call to play now, if any. */
    private val onMsg: (P25Tsbk.Msg) -> P25History.Call?,
    /** Plays a call until it ends: (call, digital). The dongle comes back tuned elsewhere. */
    private val play: (P25History.Call, Boolean) -> Unit,
) {
    fun run() {
        turn.sdr.setSampleRate(P25Demod.SAMPLE_RATE)
        while (!turn.stop()) {
            val known = lockHz
            if (known == null) turn.status("SmartNet · looking for a control channel…")
            val hz = known ?: hunt()
            if (hz == null) {
                if (turn.stop()) return
                turn.status("SmartNet · no control channel heard here · looking again shortly")
                turn.pause(RETRY_MS)
                continue
            }
            lockHz = hz
            if (!listen(hz)) lockHz = null
        }
    }

    private fun hunt(): Long? {
        turn.sdr.setGain(P25Hunt.DEFAULT_GAIN)
        val plan = P25Hunt.plan(BANDS)
        val scan = P25Hunt.scan(turn.sdr, plan, turn.stop) ?: return null
        val tries = P25Hunt.strongest(scan.found.filter { c -> BANDS.any { c.hz in it } }).let { all ->
            P25Hunt.rank(all, { false }) { if (it.hits >= 2) 1 else 0 } }.take(MAX_TRIES)
        turn.log("SmartNet scan: ${plan.size} steps, tuner didn't lock ${scan.unlocked}, no samples ${scan.short}, " +
            "strongest ${P25Hunt.levels(tries)}, highest point %.0f dB".format(scan.peakDb))
        for ((i, c) in tries.withIndex()) {
            if (turn.stop()) return null
            if (!turn.tune(c.hz - OFFSET_HZ, "SmartNet")) continue
            val demod = SmartNet.Demod(OFFSET_HZ) {}
            var n = 0L
            turn.stream("SmartNet") { buf, count ->
                demod.feed(buf, count); n += count
                demod.good < LOCK_WORDS && n < TRIAL_S * P25Demod.SAMPLE_RATE
            }
            val found = demod.good >= LOCK_WORDS
            turn.log("SmartNet try ${i + 1}/${tries.size}: ${if (turn.logAll()) "%.4f MHz ".format(java.util.Locale.US, c.hz / 1e6) else ""}" +
                "%.0f dB: ${demod.good} good words, ${demod.bad} bad${if (found) " - control channel" else ""}".format(c.snrDb))
            if (found) return c.hz + demod.centreHz.toLong()
        }
        return null
    }

    /** Follows [hz] until the turn ends (true) or the channel goes quiet (false). */
    private fun listen(hz: Long): Boolean {
        val where = "%.3f MHz".format(java.util.Locale.US, hz / 1e6)
        turn.log("SmartNet control channel" + (if (turn.logAll()) " ($where)" else ""))
        turn.status("SmartNet · control channel $where")
        val parser = SmartNet.Parser(hz)
        var next: P25History.Call? = null
        // A call first met halfway through its grant: analog or digital isn't known until the grant is repeated.
        var untyped: P25History.Call? = null
        var good = 0; var bad = 0; var messages = 0; var played = 0; var quiet = false
        while (!turn.stop() && !quiet) {
            next?.let { c -> next = null; play(c, c.tg in parser.digital); played++; turn.sdr.setSampleRate(P25Demod.SAMPLE_RATE) }
            turn.sdr.setGain(P25Hunt.DEFAULT_GAIN)
            if (!turn.tune(hz - OFFSET_HZ, "SmartNet")) return false
            var samples = 0L; var goodAt = 0L; var shownAt = 0L; var seen = 0
            val demod = SmartNet.Demod(OFFSET_HZ) { w ->
                for (m in parser.add(w)) {
                    messages++
                    val c = onMsg(m) ?: untyped ?: continue
                    if (c.tg in parser.digital || c.tg in parser.analog) { next = c; untyped = null } else untyped = c
                }
            }
            parser.add(null) // a word from before the call isn't the first half of one after it
            var live = false
            turn.stream("SmartNet", P25Hunt.DEFAULT_GAIN) { buf, count ->
                live = true
                demod.feed(buf, count); samples += count
                if (demod.good > seen) { seen = demod.good; goodAt = samples }
                if (samples - shownAt > 2L * P25Demod.SAMPLE_RATE) { shownAt = samples; turn.status("SmartNet · control channel $where · $messages messages") }
                quiet = samples - goodAt > LOST_S * P25Demod.SAMPLE_RATE
                next == null && !quiet
            }
            if (!live && !turn.stop()) quiet = true // a turn that ended during a call keeps the channel
            good += demod.good; bad += demod.bad
        }
        turn.log("SmartNet ${if (quiet) "control channel went quiet" else "turn over or stopped"}: $good good words, $bad bad, $messages messages, $played calls played")
        return !quiet
    }

    private companion object {
        val BANDS = listOf(851_000_000L..869_000_000L, 935_000_000L..940_000_000L)
        const val OFFSET_HZ = 250_000L
        /** 43 words a second: a control channel gives a dozen in this time, noise none. */
        const val TRIAL_S = 0.4
        const val LOCK_WORDS = 4
        const val MAX_TRIES = 16
        const val LOST_S = 3
        const val RETRY_MS = 15_000L
    }
}
