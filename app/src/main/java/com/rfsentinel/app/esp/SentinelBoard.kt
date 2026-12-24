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
 * The relay of a mesh radio running RFS-32, RF Sentinel's board firmware (firmware/ in this repository): the WiFi frames and
 * Bluetooth adverts the board hears go through the same parsers as a USB WiFi or Bluetooth adapter's. [MeshBle] holds
 * the Bluetooth link and [EspReader] the USB one, and feed it; decoding runs on a thread of its own, off the
 * Bluetooth, USB and main threads.
 */
object SentinelBoard {
    private const val FRESH_MS = 8_000L // the board repeats a network at most every 5 s
    private const val EMIT_MS = 2_000L
    private const val LOG_STATUS_MS = 60_000L
    private const val TRUST_AGAIN_MS = 10 * 60_000L

    private val handler by lazy { Handler(HandlerThread("SentinelBoard").apply { start() }.looper) }
    private val log = HwLogs.meshRadio
    // Handler thread only.
    private var frames = MonitorFrames()
    private var v2x = V2xLog()
    private var lastEmit = 0L
    private var lastStatusLog = 0L
    private var wifiFrames = 0L
    private var adverts = 0L
    private var lastStatus: P.Status? = null
    private var lastStatusAt = 0L
    /** What the linked board says it keeps for "works without the phone" ("0" = off); null = its firmware can't. */
    @Volatile private var boardAlone: String? = null
    /** The same for its sending over the home WiFi ([BoardNet]). */
    @Volatile private var boardNet: String? = null
    /** The linked board's Sentinel Link id, null while none is linked or its firmware doesn't say (before 0.5.0). */
    @Volatile var linkedId: Long? = null; private set
    /** What came of the board's last send over the home WiFi, in words. */
    @Volatile var netState = ""; private set
    private val controls = java.util.concurrent.ConcurrentLinkedQueue<Int>()

    /** A [com.rfsentinel.app.link.BoardControl] command for the linked board. */
    fun control(command: Int) { controls += command; applyRelay() }
    /** What [aloneSetup] was made from last time: made again only when one of them changed. */
    @Volatile private var setupFrom: List<Any?>? = null
    @Volatile private var trustFrom: List<Any?>? = null
    @Volatile private var setupAt = 0L
    /** What the linked board did or waited for on its own ("" when it doesn't say: firmware before 0.4.0). */
    @Volatile var aloneState = ""; private set
    /** The paired Bluetooth board can't send to the group: nobody chose its LoRa region yet. */
    @Volatile var needsRegion = false; private set

    @Volatile var onWifi: ((List<MonitorSighting>) -> Unit)? = null
    /** Emergency vehicles heard at 5.9 GHz (ESP32-C5 relay). */
    @Volatile var onV2x: ((List<EspSighting>) -> Unit)? = null
    @Volatile var onBle: ((UsbBluetooth.Report) -> Unit)? = null
    @Volatile var onStatusChanged: (() -> Unit)? = null
    /** Set while a board is linked over USB ([EspReader]): asks it to apply the relay choices again. */
    @Volatile var usbControl: (() -> Unit)? = null
    /** One line for Settings; "" while no board with the firmware is linked. */
    @Volatile var status = ""; private set

    private fun setStatus(s: String) { if (s != status) { status = s; onStatusChanged?.invoke() } }

    /** What to ask the board for, from Settings. */
    fun config(context: Context): ByteArray =
        P.config(Prefs.boardRelayWifi(context), Prefs.boardRelayBle(context), Prefs.boardRelayClients(context), v2x = Prefs.boardRelayV2x(context))

    @Volatile private var flashWanted = false

    /** An alert on something the board heard: flash its LEDs, over Bluetooth and / or USB. */
    fun flash() {
        if (status.isEmpty()) return
        flashWanted = true
        applyRelay()
    }

    /** [config], then the "works without the phone" setup when the board's differs from what Settings want. */
    fun commands(context: Context): List<ByteArray> {
        if (flashWanted) { flashWanted = false; return listOf(P.FLASH) + commands(context) }
        val out = arrayListOf(config(context))
        while (true) out += P.control(controls.poll() ?: break)
        boardAlone?.let { have ->
            val setup = aloneSetup(context)
            val want = BoardAlone.hash(setup)
            if (want == have) return@let
            boardAlone = want
            log.log("Board: ${if (want == "0") "switching off watching without the phone" else "sending the watch setup (${setup.size} bytes)"}")
            out += BoardAlone.chunks(setup)
        }
        boardNet?.let { have ->
            val setup = BoardNet.wanted(context)
            val want = BoardAlone.hash(setup)
            if (want == have) return@let
            boardNet = want
            log.log("Board: sending over the home WiFi ${if (want == "0") "off" else "on"}")
            out += BoardNet.command(setup)
        }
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
        return listOf(Prefs.boardAlone(context), link.groupKey(context)?.contentHashCode(), link.myName(context), link.meshHops(context),
            com.rfsentinel.app.oui.OuiWatchlist.version, link.boardNetOn(context), link.boardWifi(context), link.mqttBroker(context), link.mqttUser(context))
    }

    private fun trusted(): List<Any?> = listOf(com.rfsentinel.app.data.WhitelistCache.macs(), com.rfsentinel.app.data.TrustedNetworks.macs(),
        com.rfsentinel.app.data.TrustedNetworks.rules, com.rfsentinel.app.data.TrustRules.macs(), com.rfsentinel.app.data.TrustRules.rules)

    private fun aloneSetup(context: Context): ByteArray {
        setupFrom = sources(context); trustFrom = trusted(); setupAt = System.currentTimeMillis()
        if (!Prefs.boardAlone(context)) return BoardAlone.OFF
        val key = com.rfsentinel.app.link.LinkStore.groupKey(context) ?: return BoardAlone.OFF // no group to send to
        val list = com.rfsentinel.app.oui.OuiWatchlist
        if (list.allEntries().isEmpty()) list.load(context)
        return BoardAlone.setup(key, "${com.rfsentinel.app.link.LinkStore.myName(context)} board", list.allEntries(),
            BoardAlone.ignoreRules(context), com.rfsentinel.app.link.LinkStore.meshHops(context))
    }

    /**
     * The board answered with its firmware details. The paired Bluetooth radio's are [remember]ed so Settings can offer
     * the relay choices; a USB board's are not, it shows them only while it is plugged in.
     */
    fun found(context: Context, info: Map<String, String>, remember: Boolean = true) {
        val fw = info["fw"] ?: "?"
        if (remember) Prefs.setBoardFirmware(context, fw)
        boardAlone = info["alone"]
        boardNet = info["net"]
        if (remember || boardNet != null) com.rfsentinel.app.link.LinkStore.setBoardNetCapable(context, boardNet != null)
        details(context, info)
        aloneState = BoardAlone.stateText(info)
        needsRegion = remember && BoardAlone.noRegion(info)
        if (aloneState.isNotEmpty()) log.log("Board on its own: $aloneState")
        if (remember || info["v2x"] != null) Prefs.setBoardV2xCapable(context, info["v2x"] == "1")
        if (remember || boardAlone != null) Prefs.setBoardAloneCapable(context, boardAlone != null)
        val mesh = info["mesh"].takeUnless { it.isNullOrEmpty() }
        log.log("RFS-32 firmware $fw (protocol ${info["rfs"] ?: "?"}, ${mesh?.let { "Meshtastic $it" } ?: "relay only, no Meshtastic"}, " +
            "build ${info["env"] ?: "?"}${info["bands"]?.let { ", WiFi $it GHz" }.orEmpty()})" +
            (if (mesh != null) ", LoRa ${if (info["lora"] == "1") "found" else "not found"}" else "") + ", " +
            "WiFi relay ${if (info["wifi"] == "0") "unavailable: the board's WiFi or Paxcounter uses the radio" else "available"}")
        val wifi = Prefs.boardRelayWifi(context); val ble = Prefs.boardRelayBle(context)
        log.log("Board relay: asking for " + listOfNotNull("WiFi".takeIf { wifi }, "Bluetooth".takeIf { ble }).joinToString(" and ").ifEmpty { "nothing (both off in Settings)" })
        setStatus(if (wifi || ble) "RFS-32 firmware $fw: starting the relay…" else "RFS-32 firmware $fw: relay off in Settings")
    }

    private var app: Context? = null

    /** What firmware 0.5.0 adds: its id, what it is doing, its last send over WiFi. */
    private fun details(context: Context, info: Map<String, String>) {
        app = context.applicationContext
        netState = BoardNet.stateText(info["netst"])
        val id = info["id"]?.toULongOrNull(16)?.toLong() ?: return
        linkedId = id
        com.rfsentinel.app.link.BoardControl.received(context, id, info)
        com.rfsentinel.app.link.PhoneLink.boardChanged()
    }

    /** Settings changed what to relay: tell the board, over Bluetooth and / or USB. */
    fun applyRelay() { MeshBle.applyRelay(); usbControl?.invoke() }

    fun failed(why: String) { log.log("Board relay: $why"); setStatus("Board relay: $why") }

    /** One notification from the board. */
    fun feed(value: ByteArray) {
        val copy = value.copyOf()
        handler.post { take(copy) }
    }

    /** The link dropped: forget what the board said. */
    fun reset() = handler.post {
        frames = MonitorFrames(); v2x = V2xLog(); lastEmit = 0L; wifiFrames = 0L; adverts = 0L; lastStatus = null; boardAlone = null; aloneState = ""; needsRegion = false
        boardNet = null; linkedId = null
        setStatus("")
    }

    private fun take(b: ByteArray) {
        val now = System.currentTimeMillis()
        for (r in P.decode(b)) when (r) {
            is P.Wifi -> if (r.channel == P.V2X_CHANNEL) v2x.frame(r.b.copyOfRange(r.at, r.end), r.rssi, now)
                else { wifiFrames++; frames.frame(r.b, r.at, r.end, r.channel, r.rssi, now) }
            is P.Ble -> { adverts++; onBle?.invoke(UsbBluetooth.Report(r.addr, r.addrType, r.rssi, r.data, r.connectable, "LE 1M (legacy)")) }
            is P.Status -> status(r, now)
            is P.Note -> log.log("Board: ${r.text}")
            is P.Info -> app?.let { details(it, P.info(r.text.toByteArray())) } // its answer to a command
        }
        if (now - lastEmit >= EMIT_MS) {
            lastEmit = now
            val batch = frames.drain(now, FRESH_MS)
            if (batch.isNotEmpty()) onWifi?.invoke(batch)
            v2x.drain().let { if (it.isNotEmpty()) onV2x?.invoke(it) }
        }
    }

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
        val sent = s.wifiSent + s.bleSent
        val lost = if (sent + s.dropped > 0) s.dropped * 100 / (sent + s.dropped) else 0
        setStatus(if (parts.isEmpty()) "Board relay: paused"
        else "Board relay · ${parts.joinToString(" · ")}" + (if (lost >= 5) " · $lost% lost" else "") +
            if (s.flags and P.ST_ALONE != 0) " · keeps watching without the phone" else "")
        if (now - lastStatusLog >= LOG_STATUS_MS) {
            lastStatusLog = now
            log.log("Board relay: up ${s.uptimeS / 60} min, WiFi ${s.wifiHeard} heard / ${s.wifiSent} sent, Bluetooth ${s.bleHeard} heard / " +
                "${s.bleSent} sent, ${s.dropped} lost, ${s.freeHeapKb} KB free, flags ${s.flags}")
        }
    }
}
