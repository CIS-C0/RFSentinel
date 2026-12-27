package com.rfsentinel.app.sdr

import com.rfsentinel.app.esp.SerialPort
import com.rfsentinel.app.util.HwLogs

/**
 * A Uniden scanner (SDS100 / 150 / 200, BCD436HP / 536HP) on USB in its serial mode: what it is receiving now, asked a few
 * times a second. Only questions are sent (MDL, GSI): nothing on the scanner changes. The scanner does the receiving and
 * decoding, P25 Phase 2 included when it can; USB carries no sound. Protocol from Uniden's remote command specification,
 * as sdsctl, bearcatter and pysds200 (all MIT) use it.
 */
object Uniden {
    /** What the scanner's screen says, from one GSI answer. [active]: a transmission is being received. */
    data class Now(val system: String, val department: String, val channel: String, val tg: Int?, val mhz: String?,
                   val service: String, val radio: String?, val p25: Boolean, val active: Boolean)

    /** A channel heard: [calls] transmissions, the last one still going on at [lastAt]. */
    data class Call(val key: String, val now: Now, val calls: Int, val lastAt: Long, val alertedAt: Long) {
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

    @Volatile var status: String = ""
        private set
    @Volatile var onStatusChanged: (() -> Unit)? = null
    /** A call that hasn't been offered for an alert in [ALERT_GAP_MS]; on the reader's thread. */
    @Volatile var onCall: ((Call) -> Unit)? = null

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

    /** Takes in one answer; the call to offer for an alert, if one just started. */
    @Synchronized internal fun take(n: Now, at: Long): Call? {
        if (!n.active || (n.channel.isEmpty() && n.tg == null && n.mhz == null)) return null
        val key = KEY + listOf(n.system, n.department, n.channel, n.tg ?: n.mhz).joinToString("/")
        val old = heard[key]
        val new = old == null || at - old.lastAt > CALL_GAP_MS
        val offer = new && (old == null || at - old.alertedAt >= ALERT_GAP_MS)
        val c = Call(key, n, (old?.calls ?: 0) + (if (new) 1 else 0), at, if (offer) at else old!!.alertedAt)
        heard[key] = c
        return c.takeIf { offer }
    }

    /** Whether [n]'s channel is one the user wants alerts for: by its service type, else by its name, else its department's. */
    fun wanted(n: Now, alerts: Alerts): Boolean {
        val s = P25Services
        val who = s.of(n.service, n.channel).takeIf { it != P25Services.Service.UNKNOWN } ?: s.of("", n.department)
        return when (alerts) {
            Alerts.NONE -> false
            Alerts.POLICE -> who == P25Services.Service.LAW
            Alerts.RESCUE -> who == P25Services.Service.LAW || n.service.startsWith("Multi", ignoreCase = true) ||
                s.rescue(n.service) || (who == P25Services.Service.OTHER && s.rescue(n.channel + " " + n.department))
        }
    }

    private val TAG = Regex("<(\\w+)((?:\\s+\\w+=\"[^\"]*\")*)\\s*/?>")
    private val ATTR = Regex("(\\w+)=\"([^\"]*)\"")

    /** One GSI answer; null when it isn't a whole one. */
    fun parse(answer: String): Now? {
        val start = answer.lastIndexOf("<ScannerInfo")
        if (start < 0 || answer.indexOf("</ScannerInfo>", start) < 0) return null
        val tags = TAG.findAll(answer, start).associate { t -> t.groupValues[1] to ATTR.findAll(t.groupValues[2]).associate { it.groupValues[1] to text(it.groupValues[2]) } }
        fun of(tag: String, name: String) = tags[tag]?.get(name).orEmpty()
        val on = if ("TGID" in tags) "TGID" else "ConvFrequency"
        val p25 = of("Property", "P25Status").let { it.isNotEmpty() && it != "None" }
        return Now(
            system = of("System", "Name"), department = of("Department", "Name"), channel = of(on, "Name"),
            tg = of("TGID", "TGID").filter { it.isDigit() }.toIntOrNull()?.takeIf { it > 0 },
            mhz = Regex("\\d+\\.\\d+").find(of("ConvFrequency", "Freq").ifEmpty { of("SiteFrequency", "Freq") })?.value,
            service = of(on, "SvcType"),
            radio = of("UnitID", "U_Id").substringAfter(':').trim().takeIf { r -> r.any { it in '1'..'9' } },
            p25 = p25,
            active = on in tags && !of("Property", "Mute").equals("Mute", ignoreCase = true) &&
                ((of("Property", "Sig").toIntOrNull() ?: 0) > 0 || p25))
    }

    private fun text(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&").trim()
}

/** Talks to one scanner until [stop]. */
class UnidenReader(private val port: SerialPort, private val clock: () -> Long = System::currentTimeMillis) {
    @Volatile private var stopped = false
    private val buf = ByteArray(4096)

    fun stop() { stopped = true }

    fun run() {
        while (!stopped) {
            Uniden.say("Uniden scanner · connecting…")
            val model = model()
            if (model != null) follow(model)
            else if (!stopped) {
                Uniden.say("Uniden scanner: no answer. Unplug it, plug it in again and choose serial mode on its screen")
                pause(5_000)
            }
        }
    }

    private fun model(): String? {
        for (baud in listOf(115_200, 9_600)) repeat(2) {
            if (stopped) return null
            port.setBaud(baud)
            val a = ask("MDL", 1_000) { it.substringAfter("MDL,", "").contains('\r') }
            Regex("MDL,([\\w-]{2,20})\r").find(a)?.let {
                HwLogs.uniden.log("scanner ${it.groupValues[1]} answers at $baud baud")
                return it.groupValues[1]
            }
        }
        return null
    }

    /** Asks what it receives until it stops answering. */
    private fun follow(model: String) {
        var missed = 0
        var answered = false
        while (!stopped) {
            val a = ask("GSI", 1_500) { "</ScannerInfo>" in it || Regex("(ERR|NG)[^\r]*\r").containsMatchIn(it) }
            if (stopped) return
            val n = Uniden.parse(a)
            if (n != null) {
                if (!answered) HwLogs.uniden.log("live status works")
                answered = true; missed = 0
                Uniden.say("Uniden $model · listening")
                // The log gets the kind of call only: channel names say where you are.
                Uniden.take(n, clock())?.let {
                    HwLogs.uniden.log("call: service ${n.service.ifEmpty { "unknown" }}, ${if (n.tg != null) "talkgroup" else "channel"}${if (n.p25) ", P25" else ""}")
                    Uniden.onCall?.invoke(it)
                }
                pause(300)
            } else {
                if (++missed == MISSES) {
                    HwLogs.uniden.log("no live status in $MISSES tries, last answer ${a.length} characters${if ("ERR" in a) ", an error" else if ("NG" in a) ", not now" else ""}")
                    if (answered || a.isEmpty()) return
                    Uniden.say("Uniden $model: connected, but it doesn't say what it receives. Leave its menu, or update its firmware")
                }
                // An older one that never tells: asked now and then, in case it only was in a menu.
                pause(if (missed >= MISSES) 5_000 else 300)
            }
        }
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

    private companion object { const val MISSES = 10 }
}
