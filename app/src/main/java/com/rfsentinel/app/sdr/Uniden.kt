package com.rfsentinel.app.sdr

import com.rfsentinel.app.esp.SerialPort
import com.rfsentinel.app.util.HwLogs

/**
 * A Uniden scanner on USB: what it is receiving now, asked a few times a second. The SDS100 / 150 / 200 and BCD436HP / 536HP
 * answer GSI, older ones (BCD325P2, BCD996P2, BC125AT and its sisters) only GLG, which has no service type. On its own the app
 * only asks (MDL, GSI, GLG); it presses a key ([Button]) when the user taps one, and sends the position (LCR) only when the
 * user turned that on. The scanner does the receiving and decoding, P25 Phase 2 included when
 * it can; USB carries no sound. Protocol from Uniden's remote command specifications, as sdsctl, bearcatter, pysds200 and
 * bearpaw (all MIT) use it, and what seesharp15's uniden-api measured on real ones.
 */
object Uniden {
    /** What the scanner's screen says, from one answer. [active]: a transmission is being received. [digital]: "P25", "DMR" or "NXDN". */
    data class Now(val system: String, val department: String, val channel: String, val tg: String?, val mhz: String?,
                   val service: String, val radio: String? = null, val digital: String? = null, val active: Boolean, val menu: Boolean = false,
                   val hold: Boolean = false, val volume: Int? = null, val bars: Int? = null) {
        /** Found by Close Call, which only picks up strong signals. */
        val near get() = service == CLOSE_CALL
    }

    /** A channel heard: [calls] transmissions, the last one still going on at [lastAt]. */
    data class Call(val key: String, val now: Now, val calls: Int, val lastAt: Long, val alertedAt: Long?) {
        val name get() = now.channel.ifEmpty { now.tg?.let { "talkgroup $it" } ?: now.mhz?.let { "$it MHz" } ?: "unnamed channel" }
    }

    /** Who alerts (Settings › Hardware › Uniden scanner). */
    enum class Alerts(val label: String) { NONE("Off"), POLICE("Police"), RESCUE("Police, fire and EMS") }

    /** A pause this long on a channel and the next transmission is a new call. */
    private const val CALL_GAP_MS = 5_000L
    /** A busy channel alerts once in this long. */
    const val ALERT_GAP_MS = 5 * 60_000L
    const val KEEP_MS = 5 * 60_000L
    const val KEY = "scan:"
    private const val CLOSE_CALL = "Close Call"

    @Volatile var status: String = ""
        private set
    @Volatile var onStatusChanged: (() -> Unit)? = null
    /** A call to alert on: one of [wants], at most once per channel in [ALERT_GAP_MS]; on the reader's thread. */
    @Volatile var onCall: ((Call) -> Unit)? = null
    @Volatile var wants: (Now) -> Boolean = { false }

    /** What the scanner's screen shows now, while it answers GSI: such a scanner takes [press]. */
    @Volatile var screen: Now? = null
        internal set

    /** The scanner's keys the app can press. [wire]: what is sent, from the [Now] on screen; null when it can't be now. */
    enum class Button(val label: String, internal val wire: (Now) -> String?) {
        HOLD("Hold", { "KEY,C,P" }), SKIP("Skip", { "KEY,>,P" }), AVOID("Avoid", { "KEY,L,P" }),
        QUIETER("Volume down", { n -> n.volume?.takeIf { it > 0 }?.let { "VOL,${it - 1}" } }),
        LOUDER("Volume up", { n -> n.volume?.takeIf { it < MAX_VOLUME }?.let { "VOL,${it + 1}" } });

        fun usable(n: Now) = wire(n) != null
    }
    /** The SDS200's; the others stop at 15 and refuse more. */
    private const val MAX_VOLUME = 29

    /** Keys tapped, not sent yet. */
    internal val pressed = java.util.concurrent.LinkedBlockingQueue<Button>(8)
    /** The user tapped [b]; false when no scanner that takes keys is connected. In its menu a key would change settings. */
    fun press(b: Button, now: Long = System.currentTimeMillis()): Boolean {
        if (screen?.menu != false) return false
        // Avoid pressed twice in a row is the scanner's permanent avoid: here it stays the one that ends when it is turned off.
        if (b == Button.AVOID) { if (now - avoidedAt < AVOID_GAP_MS) return true; avoidedAt = now }
        return pressed.offer(b)
    }
    private var avoidedAt = Long.MIN_VALUE / 2
    private const val AVOID_GAP_MS = 3_000L

    /** Where the phone is, when the user wants the scanner to know (Settings › Hardware › Uniden scanner); null otherwise. */
    @Volatile var position: () -> Pair<Double, Double>? = { null }

    /** "LCR,[latitude],[longitude],[range]" with the position moved to [at] and the scanner's own range kept; null when [answer] isn't one. */
    internal fun moved(answer: String, at: Pair<Double, Double>): String? {
        val range = Regex("LCR,[-\\d.]+,[-\\d.]+,([\\d.]+)\r").find(answer)?.groupValues?.get(1) ?: return null
        return "LCR,%.6f,%.6f,%s".format(java.util.Locale.US, at.first, at.second, range)
    }

    private val heard = HashMap<String, Call>()

    internal fun say(s: String) {
        if (s == status) return
        HwLogs.uniden.logStatus("Scanner", s)
        status = s
        onStatusChanged?.invoke()
    }

    @Synchronized fun clear() = heard.clear()

    /** Channels heard in the last [KEEP_MS], the latest first. */
    @Synchronized fun calls(now: Long): List<Call> {
        heard.values.removeAll { now - it.lastAt > KEEP_MS }
        return heard.values.sortedByDescending { it.lastAt }
    }

    /** Takes in one answer; the call to alert on, if one just started or was just recognized. */
    @Synchronized internal fun take(n: Now, at: Long): Call? {
        if (!n.active || (n.channel.isEmpty() && n.tg == null && n.mhz == null)) return null
        // The scanner names the department, sometimes the talkgroup, only a moment into the call: they are no part of the key.
        val key = KEY + n.system + "/" + (n.tg ?: "${n.mhz}/${n.channel}")
        val old = heard[key]
        val new = old == null || at - old.lastAt > CALL_GAP_MS
        val now = if (old == null) n else n.copy(channel = n.channel.ifEmpty { old.now.channel }, department = n.department.ifEmpty { old.now.department },
            service = n.service.ifEmpty { old.now.service }, radio = n.radio ?: old.now.radio.takeIf { !new }, digital = n.digital ?: old.now.digital)
        val alerted = old?.alertedAt
        val alert = (alerted == null || (new && at - alerted >= ALERT_GAP_MS)) && wants(now)
        val c = Call(key, now, (old?.calls ?: 0) + (if (new) 1 else 0), at, if (alert) at else alerted)
        heard[key] = c
        // The log gets the kind of call only: channel names say where you are.
        if (old == null) HwLogs.uniden.log("new channel: service ${now.service.ifEmpty { "unknown" }}, ${if (now.tg != null) "talkgroup" else "frequency"}${now.digital?.let { ", $it" } ?: ""}")
        return c.takeIf { alert }
    }

    /** Whether [n]'s channel is one the user wants alerts for: by its service type, else its name, its department's or its system's. */
    fun wanted(n: Now, alerts: Alerts): Boolean {
        val s = P25Services
        val who = listOf(s.of(n.service, n.channel), s.of("", n.department), s.of("", n.system)).firstOrNull { it != P25Services.Service.UNKNOWN }
        return when (alerts) {
            Alerts.NONE -> false
            Alerts.POLICE -> who == P25Services.Service.LAW
            Alerts.RESCUE -> who == P25Services.Service.LAW || n.service.startsWith("Multi", ignoreCase = true) ||
                s.rescue(n.service) || (who == P25Services.Service.OTHER && s.rescue(n.channel + " " + n.department))
        }
    }

    private val TAG = Regex("<(\\w+)((?:\\s+\\w+=\"[^\"]*\")*)\\s*/?>")
    private val ATTR = Regex("(\\w+)=\"([^\"]*)\"")

    /** Where the channel is, by what the scanner does: a trunked system, a channel, a search or Close Call, tone-out, discovery. Not weather: it never ends. */
    private val CHANNEL = listOf("TGID", "ConvFrequency", "SrchFrequency", "CcHitsChannel", "ToneOutChannel", "ConventionalDiscovery")

    /** One GSI or GLG answer; null when it isn't a whole one. */
    fun parse(answer: String): Now? {
        val start = answer.lastIndexOf("<ScannerInfo")
        if (start < 0) return parseLine(answer)
        if (answer.indexOf("</ScannerInfo>", start) < 0) return null
        val tags = TAG.findAll(answer, start).associate { t -> t.groupValues[1] to ATTR.findAll(t.groupValues[2]).associate { it.groupValues[1] to text(it.groupValues[2]) } }
        fun of(tag: String?, name: String) = tags[tag]?.get(name).orEmpty()
        fun id(s: String) = Regex("\\d[\\d-]*").find(s)?.value?.takeIf { i -> i.any { it in '1'..'9' } } // "TGID:1234", "UID None"
        val on = CHANNEL.firstOrNull { it in tags }
        val mode = of("ScannerInfo", "Mode")
        val name = of(on, "Name"); val tg = id(of("TGID", "TGID"))
        val digital = when (of("Property", "P25Status").uppercase()) {
            "", "NONE", "DATA", "LINK" -> null
            "DMR", "CAP", "CON", "DT3", "XPT" -> "DMR"
            "NX9", "NX4", "ND9", "ND4", "IDS", "NXD" -> "NXDN"
            else -> "P25"
        }
        // Mute follows the transmission, the signal bars lag behind it. Only a squelch turned fully open unmutes on noise.
        val noise = of("Property", "SQL") == "0" && (of("Property", "Sig").toIntOrNull() ?: 0) == 0 && digital == null
        return Now(
            system = of("System", "Name"), department = of("Department", "Name"), channel = name, tg = tg,
            mhz = mhz(of(if (on == "TGID") "SiteFrequency" else on, "Freq")),
            service = of(on, "SvcType").ifEmpty { if (on == "CcHitsChannel" || (on != null && mode.startsWith(CLOSE_CALL))) CLOSE_CALL else "" },
            radio = id(of("UnitID", "U_Id").ifEmpty { of(on, "U_Id") }), digital = digital,
            active = on != null && (on != "TGID" || tg != null || name.isNotEmpty()) && of("Property", "Mute").equals("Unmute", ignoreCase = true) && !noise,
            menu = mode.startsWith("Menu", ignoreCase = true),
            hold = listOf(on, "Department", "System").any { of(it, "Hold").equals("On", ignoreCase = true) } || mode.endsWith("Hold", ignoreCase = true),
            volume = of("Property", "VOL").toIntOrNull(), bars = of("Property", "Sig").toIntOrNull())
    }

    /** GLG,[frequency or talkgroup],[modulation],[attenuator],[tone],[system],[group],[channel],[squelch open],[muted]...: all empty between calls. */
    private fun parseLine(answer: String): Now? {
        val f = Regex("GLG,([^\\r]*)\\r").findAll(answer).lastOrNull()?.let { m -> m.groupValues[1].split(',').map { it.trim() } } ?: return null
        if (f.size < 9) return null
        val frequency = f[0].length == 8 && f[0].all { it.isDigit() } // in 100 Hz
        val mhz = mhz(if (frequency) f[0].dropLast(4) + "." + f[0].takeLast(4) else f[0])
        val names = f.subList(4, 7)
        return Now(system = names[0], department = names[1], channel = names[2],
            tg = f[0].takeIf { mhz == null && it.any { c -> c in '1'..'9' } }, mhz = mhz, service = "",
            active = f[7] == "1" && f[8] != "1")
    }

    /** " 853.750000MHz" as "853.7500". */
    private fun mhz(s: String) = Regex("0*(\\d+)\\.(\\d+)").find(s)?.let { m -> m.groupValues[1] + "." + m.groupValues[2].trimEnd('0').padEnd(4, '0') }

    /** The scanner refuses: "ERR" (it doesn't know the question) or "GSI,NG" (not now). Never a name with those letters in it. */
    internal val REFUSED = Regex("(?:^|[\\r\\u0000])\\s*(?:\\w+,)?(ERR|NG)(?:,[^\\r]*)?\\r")

    private fun text(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&").trim()
}

/** Talks to one scanner until [stop]. */
class UnidenReader(private val port: SerialPort, private val wifi: Boolean = false, private val clock: () -> Long = System::currentTimeMillis) {
    @Volatile private var stopped = false
    private val buf = ByteArray(4096)

    fun stop() { stopped = true }

    fun run() {
        var known: String? = null
        while (!stopped) {
            Uniden.say("Uniden ${known ?: "scanner"} · connecting…")
            val model = model()
            if (model != null) { known = model; try { follow(model) } finally { Uniden.screen = null; Uniden.pressed.clear() } }
            else if (!stopped) {
                Uniden.say(if (wifi) "Uniden ${known ?: "scanner"}: no answer over WiFi. Check that it is on and that this phone is on the same WiFi"
                    else if (known == null) "Uniden scanner: no answer. Unplug it, plug it in again and, if it asks, choose serial mode on its screen"
                    else "Uniden $known: no answer. It may be loading its lists. If this stays, unplug it and plug it in again")
                pause(5_000)
            }
        }
    }

    private fun model(): String? {
        for (baud in if (wifi) listOf(115_200) else listOf(115_200, 9_600)) repeat(2) {
            if (stopped) return null
            port.setBaud(baud)
            val a = ask("MDL", 1_000) { it.substringAfter("MDL,", "").contains('\r') }
            Regex("MDL,([\\w-]{2,20})\r").find(a)?.let {
                HwLogs.uniden.log("scanner ${it.groupValues[1]} answers " + if (wifi) "over WiFi" else "at $baud baud")
                return it.groupValues[1]
            }
        }
        return null
    }

    /** Asks what it receives until it stops answering. */
    private fun follow(model: String) {
        var question = "GSI"
        var missed = 0
        var answered = false
        while (!stopped) {
            val a = ask(question, 1_500) { (if (question == "GSI") "</ScannerInfo>" in it else Regex("GLG,[^\\r]*\\r").containsMatchIn(it)) || Uniden.REFUSED.containsMatchIn(it) }
            if (stopped) return
            val n = Uniden.parse(a)
            if (n != null) {
                if (!answered) HwLogs.uniden.log("live status works ($question)")
                answered = true; missed = 0
                Uniden.say("Uniden $model · " + if (n.menu) "its menu is open" else "listening")
                Uniden.take(n, clock())?.let { Uniden.onCall?.invoke(it) }
                if (question == "GSI") {
                    Uniden.screen = n
                    press(n)
                    tellPosition()
                }
                if (Uniden.pressed.isEmpty()) pause(300)
            } else {
                val refused = Uniden.REFUSED.find(a)?.groupValues?.get(1)
                if (++missed == MISSES) {
                    HwLogs.uniden.log("no live status in $MISSES tries, last answer ${a.length} characters${if (refused == "ERR") ", an error" else if (refused == "NG") ", not now" else ""}")
                    if (answered || a.isEmpty()) return
                    Uniden.say("Uniden $model: connected, but it doesn't say what it receives. Leave its menu, or update its firmware")
                }
                // An older one doesn't know GSI.
                if (refused == "ERR" && !answered) question = if (question == "GSI") "GLG" else "GSI"
                // One that never tells: asked now and then, in case it only was in a menu.
                pause(if (missed >= MISSES) 5_000 else 300)
            }
        }
    }

    /** One tapped key a round, so the next one goes by the screen after it. */
    private fun press(n: Uniden.Now) {
        val b = Uniden.pressed.poll() ?: return
        val wire = b.wire(n).takeIf { !n.menu } ?: return
        val a = ask(wire, 1_000) { '\r' in it }
        HwLogs.uniden.log("${b.label}: " + when { a.isEmpty() -> "no answer"; Uniden.REFUSED.containsMatchIn(a) -> "refused"; else -> "done" })
    }

    private var toldAt: Pair<Double, Double>? = null
    private var tellNext = 0L
    /** The phone's position to the scanner, after [MOVED_M] metres; its answer is logged without the position. */
    private fun tellPosition() {
        val now = clock()
        if (now < tellNext) return
        tellNext = now + 30_000
        val at = Uniden.position() ?: return
        toldAt?.let { if (com.rfsentinel.app.service.DeviceRegistry.metersBetween(it.first, it.second, at.first, at.second) < MOVED_M) return }
        val wire = Uniden.moved(ask("LCR", 1_000) { '\r' in it }, at)
        val done = wire != null && !Uniden.REFUSED.containsMatchIn(ask(wire, 1_000) { '\r' in it }.ifEmpty { "ERR\r" })
        HwLogs.uniden.log("position: " + if (done) "sent" else if (wire == null) "the scanner doesn't tell its own" else "refused")
        // One that doesn't take it: asked again now and then, it may only be busy.
        if (done) toldAt = at else tellNext = now + 5 * 60_000
    }

    private fun ask(command: String, ms: Long, whole: (String) -> Boolean): String {
        port.write("$command\r")
        val out = java.io.ByteArrayOutputStream()
        val until = clock() + ms
        while (!stopped && clock() < until && out.size() < 64_000) {
            val n = port.read(buf, 200)
            if (n <= 0) continue
            out.write(buf, 0, n)
            if (whole(out.toString("UTF-8"))) break
        }
        return out.toString("UTF-8")
    }

    private fun pause(ms: Long) {
        val until = clock() + ms
        // Reading, not sleeping: a late answer must not land in the next question's.
        while (!stopped && clock() < until) port.read(buf, 100)
    }

    private companion object { const val MISSES = 10; const val MOVED_M = 2_000.0 }
}
