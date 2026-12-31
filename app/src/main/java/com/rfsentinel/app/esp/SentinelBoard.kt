package com.rfsentinel.app.esp

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import com.rfsentinel.app.esp.SentinelBoardProtocol as P
import com.rfsentinel.app.usb.MonitorFrames
import com.rfsentinel.app.usb.MonitorSighting
import com.rfsentinel.app.usb.UsbBluetooth
import com.rfsentinel.app.util.HwLogs
import com.rfsentinel.app.util.Prefs

/**
 * The relays of the boards running RFS-32, RF Sentinel's board firmware (firmware/ in this repository): the WiFi frames and
 * Bluetooth adverts each board hears go through the same parsers as a USB WiFi or Bluetooth adapter's. [MeshBle] holds
 * the Bluetooth links and [EspReader] the USB ones; each opens a [BoardRelay] and feeds it. Decoding runs on a thread of
 * its own, off the Bluetooth, USB and main threads.
 */
object SentinelBoard {
    internal val handler by lazy { Handler(HandlerThread("SentinelBoard").apply { start() }.looper) }
    /** The relays open now, over Bluetooth and USB. */
    val links = java.util.concurrent.CopyOnWriteArrayList<BoardRelay>()

    @Volatile var onWifi: ((List<MonitorSighting>) -> Unit)? = null
    @Volatile var onBle: ((UsbBluetooth.Report) -> Unit)? = null
    @Volatile var onStatusChanged: (() -> Unit)? = null
    /** Emergency vehicles a board heard at 5.9 GHz (ESP32-C5 relay). */
    @Volatile var onV2x: ((List<EspSighting>) -> Unit)? = null

    /** A board's link is up: [address] its Bluetooth address (null over USB), [apply] sends it its [BoardRelay.commands]. */
    fun open(address: String?, label: String = "", apply: () -> Unit) = BoardRelay(address, label, apply).also { links += it }

    /** The relay of the paired board at [address], null while it isn't linked or has none. */
    fun of(address: String) = links.firstOrNull { it.address.equals(address, ignoreCase = true) }
    /** The linked board with Sentinel Link id [id]. */
    fun linked(id: Long) = links.firstOrNull { it.linkedId == id }

    /** The paired boards that can't send to the group: nobody chose their LoRa region yet. */
    fun noRegion(): List<String> = links.filter { it.needsRegion }.mapNotNull { it.address }

    /** The linked board whose WiFi asks someone to sign in on a web page ([com.rfsentinel.app.ui.BoardSignIn]). */
    fun signInWanted(c: Context) = links.firstOrNull { it.netWord == "portal" }?.takeIf { com.rfsentinel.app.link.LinkStore.boardNetOn(c) }

    /** A [com.rfsentinel.app.link.BoardControl] command for every linked board. */
    fun control(command: Int) = links.forEach { it.control(command) }

    /** An alert on something a board heard: flash their LEDs. */
    fun flash() = links.forEach { it.flash() }

    /** Settings changed what to relay: tell the boards. */
    fun applyRelay() = links.forEach { it.apply() }

    // [handler]'s thread only. A board says a WiFi network again after 5 s at most.
    private val wifiMerge = BoardMerge<String>(12_000L)
    private val bleMerge = BoardMerge<String>(5_000L)

    private val networks = java.util.concurrent.ConcurrentHashMap<String, Pair<BoardNet.Seen, Long>>()

    /** The 2.4 GHz networks the boards heard lately: what they can join, also when the phone's own WiFi scan brings nothing. */
    fun networks(now: Long = System.currentTimeMillis()): List<BoardNet.Seen> = networks.values.filter { now - it.second < 10 * 60_000L }.map { it.first }

    internal fun wifi(from: BoardRelay, batch: List<MonitorSighting>, now: Long) {
        for (m in batch) if (m.isAccessPoint && m.ssid != null && m.frequencyMhz in 2400..2500)
            networks[m.ssid] = BoardNet.Seen(m.ssid, m.frequencyMhz, m.rssi, m.capabilities) to now
        if (networks.size > 300) networks.values.removeAll { now - it.second > 60_000L } // on the road
        val out = if (links.size < 2) batch else batch.map { m ->
            val rssi = wifiMerge.take(from, m.mac, m.rssi, null, now) ?: m.rssi
            if (rssi == m.rssi) m else m.copy(rssi = rssi)
        }
        onWifi?.invoke(out)
    }

    internal fun ble(from: BoardRelay, r: UsbBluetooth.Report, now: Long) {
        val rssi = if (links.size < 2) r.rssi else bleMerge.take(from, r.mac, r.rssi, r.data.contentHashCode(), now) ?: return
        onBle?.invoke(if (rssi == r.rssi) r else UsbBluetooth.Report(r.addr, r.addrType, rssi, r.data, r.connectable, r.phy, r.again))
    }

    internal fun closed(relay: BoardRelay) {
        links -= relay
        handler.post { wifiMerge.forget(relay); bleMerge.forget(relay) }
        onStatusChanged?.invoke()
    }
}

/**
 * One linked board's relay, from its link coming up to [close]: what it is asked for, what it says and what it hears.
 * [address]: null over USB. [label] tells it from the others in the log ("" for the first).
 */
class BoardRelay internal constructor(val address: String?, private val label: String, val apply: () -> Unit) {
    private companion object {
        const val FRESH_MS = 8_000L // firmware before 0.6.0 repeats a network at most every 5 s
        const val FRESH_LEVELS_MS = 2_500L // later ones say each time they hear it
        const val MAX_ADVERTS = 2_000
        const val COUNT_MS = 2_000L // how often firmware before 0.6.0 repeats an advert: what counts how often a device is heard relies on it
        const val LOG_STATUS_MS = 60_000L
        const val TRUST_AGAIN_MS = 10 * 60_000L
    }

    private fun log(s: String) = HwLogs.meshRadio.log(if (label.isEmpty()) s else "$label: $s")
    // Handler thread only.
    private val frames = MonitorFrames(atOnce = true)
    private val v2x = V2xTracker()
    private val v2xBatch = LinkedHashMap<String, EspSighting>()
    private var v2xSent = 0L
    private var lastStatusLog = 0L
    /** Each Bluetooth device's last advert: a level record is that advert again, at another signal. */
    private val lastAdverts = object : LinkedHashMap<Long, P.Ble>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, P.Ble>) = size > MAX_ADVERTS
    }
    private var levels = false
    /** Nothing came over this link yet: the board, which may have been running for hours, must send everything whole. */
    @Volatile private var fresh = true
    private var wifiFrames = 0L
    private var adverts = 0L
    private var lastStatus: P.Status? = null
    private var lastStatusAt = 0L
    /** What the board says it keeps for "works without the phone" ("0" = off); null = its firmware can't. */
    @Volatile private var boardAlone: String? = null
    /** The same for its sending over the home WiFi ([BoardNet]). */
    @Volatile private var boardNet: String? = null
    /** The board's Sentinel Link id, null while its firmware doesn't say (before 0.5.0). */
    @Volatile var linkedId: Long? = null; private set
    /** What came of the board's last send over the home WiFi: its own word, and [netState] in words. */
    @Volatile var netWord: String? = null; private set
    val netState get() = BoardNet.stateText(netWord)
    @Volatile private var lookWanted = false
    @Volatile private var onLook: ((word: String?, link: String?) -> Unit)? = null
    private val link = StringBuilder()
    private var linkParts = 0
    /** Its firmware knows the command to restart (0.5.5). */
    @Volatile var canRestart = false; private set
    private val controls = java.util.concurrent.ConcurrentLinkedQueue<Int>()

    /** A [com.rfsentinel.app.link.BoardControl] command for this board. */
    fun control(command: Int) { controls += command; apply() }
    /** What [aloneSetup] was made from last time: made again only when one of them changed. */
    @Volatile private var setupFrom: List<Any?>? = null
    @Volatile private var trustFrom: List<Any?>? = null
    @Volatile private var setupAt = 0L
    /** What the board did or waited for on its own ("" when it doesn't say: firmware before 0.4.0). */
    @Volatile var aloneState = ""; private set
    /** It can't send to the group: nobody chose its LoRa region yet. */
    @Volatile var needsRegion = false; private set

    /** One line for Settings; "" until the board answered. */
    @Volatile var status = ""; private set

    private fun setStatus(s: String) { if (s != status) { status = s; SentinelBoard.onStatusChanged?.invoke() } }

    /** What to ask the board for, from Settings. */
    private fun config(context: Context): ByteArray =
        P.config(Prefs.boardRelayWifi(context), Prefs.boardRelayBle(context), Prefs.boardRelayClients(context),
            v2x = Prefs.boardRelayV2x(context), fresh = fresh).also { fresh = false }

    @Volatile private var flashWanted = false

    /** See [SentinelBoard.flash]. */
    fun flash() {
        if (status.isEmpty()) return
        flashWanted = true
        apply()
    }

    /** Joins the WiFi again now, to see whether it wants a sign-in; [answer] on a thread of ours: the board's word and the page's address. */
    fun look(answer: (word: String?, link: String?) -> Unit) {
        onLook = answer
        lookWanted = true
        log("Board: asking whether its WiFi has a sign-in page")
        apply()
    }

    /** [config], then the "works without the phone" setup when the board's differs from what Settings want. */
    fun commands(context: Context): List<ByteArray> {
        if (flashWanted) { flashWanted = false; return listOf(P.FLASH) + commands(context) }
        val out = arrayListOf(config(context))
        val look = lookWanted
        lookWanted = false
        while (true) out += P.control(controls.poll() ?: break)
        boardAlone?.let { have ->
            val setup = aloneSetup(context)
            val want = BoardAlone.hash(setup)
            if (want == have) return@let
            boardAlone = want
            log("Board: ${if (want == "0") "switching off watching without the phone" else "sending the watch setup (${setup.size} bytes)"}")
            out += BoardAlone.chunks(setup)
        }
        boardNet?.let { have ->
            val setup = BoardNet.wanted(context)
            val want = BoardAlone.hash(setup)
            if (want == have) return@let
            boardNet = want
            netWord = if (want == "0") "off" else "wait" // the board says so only on the next link
            com.rfsentinel.app.link.LinkStore.setBoardNetWord(context, netWord)
            log("Board: sending over the home WiFi ${if (want == "0") "off" else "on"}")
            out += BoardNet.command(setup)
        }
        if (look) out += P.LOOK // after the setup it is about
        return out
    }

    /** [config], with the setup again when the group, the watchlist or what you trust changed since; call now and then. */
    fun repeat(context: Context): List<ByteArray> {
        val stale = boardAlone != null && (setupFrom != sources(context) ||
            // Rules trust new addresses by themselves all the time, and each setup is written to the board's flash.
            trustFrom != trusted() && System.currentTimeMillis() - setupAt >= TRUST_AGAIN_MS)
        return if (stale) commands(context) else listOf(config(context))
    }

    private fun sources(context: Context): List<Any?> {
        val link = com.rfsentinel.app.link.LinkStore
        return listOf(Prefs.boardAlone(context), link.groupKey(context)?.contentHashCode(), ownName(context), link.meshHops(context),
            com.rfsentinel.app.oui.OuiWatchlist.version, link.boardNetOn(context), link.boardWifi(context), link.boardNetEvery(context), link.mqttBroker(context), link.mqttUser(context))
    }

    private fun ownName(context: Context) =
        BoardList.ownName(com.rfsentinel.app.link.LinkStore.myName(context), Prefs.boards(context), address)

    private fun trusted(): List<Any?> = listOf(com.rfsentinel.app.data.WhitelistCache.macs(), com.rfsentinel.app.data.TrustedNetworks.macs(),
        com.rfsentinel.app.data.TrustedNetworks.rules, com.rfsentinel.app.data.TrustRules.macs(), com.rfsentinel.app.data.TrustRules.rules)

    private fun aloneSetup(context: Context): ByteArray {
        setupFrom = sources(context); trustFrom = trusted(); setupAt = System.currentTimeMillis()
        if (!Prefs.boardAlone(context)) return BoardAlone.OFF
        val key = com.rfsentinel.app.link.LinkStore.groupKey(context) ?: return BoardAlone.OFF // no group to send to
        val list = com.rfsentinel.app.oui.OuiWatchlist
        if (list.allEntries().isEmpty()) list.load(context)
        return BoardAlone.setup(key, ownName(context), list.allEntries(),
            BoardAlone.ignoreRules(context), com.rfsentinel.app.link.LinkStore.meshHops(context))
    }

    /**
     * The board answered with its firmware details. A paired Bluetooth board's are remembered so Settings can offer
     * the relay choices; a USB board's are not, it shows them only while it is plugged in.
     */
    fun found(context: Context, info: Map<String, String>) {
        val fw = info["fw"] ?: "?"
        canRestart = Regex("""(\d+)\.(\d+)\.(\d+)""").find(fw)?.destructured?.let { (a, b, c) -> KotlinVersion(a.toInt(), b.toInt(), c.toInt()) >= KotlinVersion(0, 5, 5) } == true
        val remember = address != null
        address?.let { Prefs.setBoardFirmware(context, it, fw) }
        // Another board's ability isn't taken back by one that can't.
        val others = Prefs.boards(context).size > 1
        boardAlone = info["alone"]
        boardNet = info["net"]
        if (boardNet != null || remember && !others) com.rfsentinel.app.link.LinkStore.setBoardNetCapable(context, boardNet != null)
        details(context, info)
        aloneState = BoardAlone.stateText(info)
        needsRegion = remember && BoardAlone.noRegion(info)
        if (aloneState.isNotEmpty()) log("Board on its own: $aloneState")
        if (info["v2x"] != null || remember && !others) Prefs.setBoardV2xCapable(context, info["v2x"] == "1")
        if (boardAlone != null || remember && !others) Prefs.setBoardAloneCapable(context, boardAlone != null)
        val mesh = info["mesh"].takeUnless { it.isNullOrEmpty() }
        log("RFS-32 firmware $fw (protocol ${info["rfs"] ?: "?"}, ${mesh?.let { "Meshtastic $it" } ?: "relay only, no Meshtastic"}, " +
            "build ${P.buildName(info["env"])}${info["bands"]?.let { ", WiFi $it GHz" }.orEmpty()})" +
            (if (mesh != null) ", LoRa ${if (info["lora"] == "1") "found" else "not found"}" else "") + ", " +
            "WiFi relay ${if (info["wifi"] == "0") "unavailable: the board's WiFi or Paxcounter uses the radio" else "available"}")
        val wifi = Prefs.boardRelayWifi(context); val ble = Prefs.boardRelayBle(context)
        log("Board relay: asking for " + listOfNotNull("WiFi".takeIf { wifi }, "Bluetooth".takeIf { ble },
            "5.9 GHz in turns".takeIf { wifi && info["v2x"] == "1" && Prefs.boardRelayV2x(context) }).joinToString(" and ").ifEmpty { "nothing (both off in Settings)" })
        setStatus(if (wifi || ble) "RFS-32 firmware $fw: starting the relay…" else "RFS-32 firmware $fw: relay off in Settings")
    }

    private var app: Context? = null

    /** What firmware 0.5.0 adds: its id, what it is doing, its last send over WiFi. */
    private fun details(context: Context, info: Map<String, String>) {
        app = context.applicationContext
        netWord = info["netst"]
        if (netWord != null) com.rfsentinel.app.link.LinkStore.setBoardNetWord(context, netWord)
        val id = info["id"]?.toULongOrNull(16)?.toLong() ?: return
        linkedId = id
        com.rfsentinel.app.link.BoardControl.received(context, id, info)
        address?.let { com.rfsentinel.app.link.LinkStore.setOwnBoard(context, it, id) }
        // In the group's list from the start: missing until its first packet, it looked as if this phone didn't listen for it.
        if (boardAlone != null && Prefs.boardAlone(context) && com.rfsentinel.app.link.LinkStore.hasGroup(context))
            com.rfsentinel.app.link.LinkStore.addMembers(context, listOf(com.rfsentinel.app.link.LinkCodec.Member(id, ownName(context))))
        com.rfsentinel.app.link.PhoneLink.boardChanged()
    }

    fun failed(why: String) { log("Board relay: $why"); setStatus("Board relay: $why") }

    /** One notification from the board. */
    fun feed(value: ByteArray) {
        val copy = value.copyOf()
        SentinelBoard.handler.post { take(copy) }
    }

    @Volatile private var closed = false

    /** The link dropped: nothing it said holds any more. */
    fun close() { closed = true; SentinelBoard.closed(this) }

    internal fun take(b: ByteArray) {
        if (closed) return
        val now = System.currentTimeMillis()
        val again = ArrayList<MonitorSighting>()
        for (r in P.decode(b)) when (r) {
            is P.Wifi -> if (r.channel == P.V2X_CHANNEL) v2xFrame(r, now)
                else { wifiFrames++; frames.frame(r.b, r.at, r.end, r.channel, r.rssi, now) }
            is P.Ble -> { lastAdverts[r.device] = r; r.countedAt = now; advert(r, r.rssi, now, again = false) }
            is P.WifiLevel -> { levels = true; wifiFrames++; frames.signal(r.mac, r.channel, r.rssi, now)?.let { again += it } }
            is P.BleLevel -> { levels = true; lastAdverts[r.device]?.let {
                val again = now - it.countedAt in 0 until COUNT_MS
                if (!again) it.countedAt = now
                advert(it, r.rssi, now, again)
            } }
            is P.Status -> status(r, now)
            is P.Note -> log("Board: ${r.text}")
            is P.SubGhz -> subGhz = r
            is P.Link -> link(r)
            is P.Info -> app?.let { details(it, P.info(r.text.toByteArray())) } // its answer to a command
        }
        frames.report(if (levels) FRESH_LEVELS_MS else FRESH_MS, now) { SentinelBoard.wifi(this, it, now) }
        if (again.isNotEmpty()) SentinelBoard.wifi(this, again, now)
        if (v2xBatch.isNotEmpty() && (v2x.urgent || now - v2xSent >= 1_000)) {
            v2x.urgent = false; v2xSent = now
            SentinelBoard.onV2x?.invoke(v2xBatch.values.toList())
            v2xBatch.clear()
        }
    }

    private fun advert(r: P.Ble, rssi: Int, now: Long, again: Boolean) {
        adverts++
        SentinelBoard.ble(this, UsbBluetooth.Report(r.addr, r.addrType, rssi, r.data, r.connectable, "LE 1M (legacy)", again), now)
    }

    private fun v2xFrame(r: P.Wifi, now: Long) {
        if (v2x.frames == 0L) log("Board: first 5.9 GHz vehicle radio frame heard")
        val f = r.b.copyOfRange(r.at, r.end)
        com.rfsentinel.app.usb.PcapRecorder.frame(f, 0, f.size, V2x.CCH_MHZ, r.rssi, now)
        v2x.frame(f, V2x.CCH_MHZ, r.rssi, now)?.let { v2xBatch[it.mac] = it }
    }

    private fun link(r: P.Link) {
        if (r.part == 0) { link.setLength(0); linkParts = 0 }
        if (r.part != linkParts) return // a piece was lost: the window's own timeout says so
        link.append(r.text); linkParts++
        if (linkParts < r.parts) return
        // Never the address: it holds the board's own and a token.
        log("Board's WiFi: ${netState.ifEmpty { "no answer" }}, ${if (link.isEmpty()) "no sign-in address" else "sign-in address received"}")
        onLook?.invoke(netWord, link.toString())
        onLook = null
    }

    private var subGhz: P.SubGhz? = null

    private fun status(s: P.Status, now: Long) {
        // Live rates: what the board heard since its last status (once a second; every 5 s on firmware 0.1.0).
        val prev = lastStatus?.takeIf { s.uptimeS >= it.uptimeS }
        val secs = (now - lastStatusAt) / 1000.0
        fun rate(a: Long, b: Long?) = if (b == null || secs < 0.5 || a < b) null else Math.round((a - b) / secs)
        val wifiRate = rate(s.wifiHeard, prev?.wifiHeard)
        val bleRate = rate(s.bleHeard, prev?.bleHeard)
        lastStatus = s; lastStatusAt = now
        val parts = ArrayList<String>()
        if (s.flags and P.ST_WIFI_ON != 0) parts += (if (s.channel == P.V2X_CHANNEL) "V2X 5.9 GHz" else "WiFi ch ${s.channel}") + (wifiRate?.let { " · $it frames/s" } ?: "")
        else if (s.flags and P.ST_WIFI_BLOCKED != 0) parts += "WiFi off: the board's WiFi or Paxcounter is on"
        if (v2x.frames > 0) parts += v2x.summary(now)
        if (s.flags and P.ST_BLE_ON != 0) parts += "Bluetooth" + (bleRate?.let { " · $it adverts/s" } ?: "")
        subGhz?.takeIf { parts.isNotEmpty() }?.let { parts += P.subGhzText(it) }
        val sent = s.wifiSent + s.bleSent
        val lost = if (sent + s.dropped > 0) s.dropped * 100 / (sent + s.dropped) else 0
        setStatus(if (parts.isEmpty()) "Board relay: paused"
        else "Board relay · ${parts.joinToString(" · ")}" + (if (lost >= 5) " · $lost% lost" else "") +
            if (s.flags and P.ST_ALONE != 0) " · keeps watching without the phone" else "")
        if (now - lastStatusLog >= LOG_STATUS_MS) {
            lastStatusLog = now
            log("Board relay: up ${s.uptimeS / 60} min, WiFi ${s.wifiHeard} heard / ${s.wifiSent} sent, Bluetooth ${s.bleHeard} heard / " +
                "${s.bleSent} sent, ${if (v2x.frames > 0) "5.9 GHz ${v2x.frames} frames, " else ""}${s.dropped} lost, ${s.freeHeapKb} KB free, flags ${s.flags}")
        }
    }
}
