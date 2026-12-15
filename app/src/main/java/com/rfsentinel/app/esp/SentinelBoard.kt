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
 * The relay of a mesh radio running RF Sentinel's board firmware (firmware/ in this repository): the WiFi frames and
 * Bluetooth adverts the board hears go through the same parsers as a USB WiFi or Bluetooth adapter's. [MeshBle] holds
 * the Bluetooth link and [EspReader] the USB one, and feed it; decoding runs on a thread of its own, off the
 * Bluetooth, USB and main threads.
 */
object SentinelBoard {
    private const val FRESH_MS = 8_000L // the board repeats a network at most every 5 s
    private const val EMIT_MS = 2_000L
    private const val LOG_STATUS_MS = 60_000L

    private val handler by lazy { Handler(HandlerThread("SentinelBoard").apply { start() }.looper) }
    private val log = HwLogs.meshRadio
    // Handler thread only.
    private var frames = MonitorFrames()
    private var lastEmit = 0L
    private var lastStatusLog = 0L
    private var wifiFrames = 0L
    private var adverts = 0L

    @Volatile var onWifi: ((List<MonitorSighting>) -> Unit)? = null
    @Volatile var onBle: ((UsbBluetooth.Report) -> Unit)? = null
    @Volatile var onStatusChanged: (() -> Unit)? = null
    /** Set while a board is linked over USB ([EspReader]): asks it to apply the relay choices again. */
    @Volatile var usbControl: (() -> Unit)? = null
    /** One line for Settings; "" while no board with the firmware is linked. */
    @Volatile var status = ""; private set

    private fun setStatus(s: String) { if (s != status) { status = s; onStatusChanged?.invoke() } }

    /** What to ask the board for, from Settings. */
    fun config(context: Context): ByteArray =
        P.config(Prefs.boardRelayWifi(context), Prefs.boardRelayBle(context), Prefs.boardRelayClients(context))

    /**
     * The board answered with its firmware details. The paired Bluetooth radio's are [remember]ed so Settings can offer
     * the relay choices; a USB board's are not, it shows them only while it is plugged in.
     */
    fun found(context: Context, info: Map<String, String>, remember: Boolean = true) {
        val fw = info["fw"] ?: "?"
        if (remember) Prefs.setBoardFirmware(context, fw)
        val mesh = info["mesh"].takeUnless { it.isNullOrEmpty() }
        log.log("RF Sentinel firmware $fw (protocol ${info["rfs"] ?: "?"}, ${mesh?.let { "Meshtastic $it" } ?: "relay only, no Meshtastic"}, " +
            "build ${info["env"] ?: "?"}${info["bands"]?.let { ", WiFi $it GHz" }.orEmpty()})" +
            (if (mesh != null) ", LoRa ${if (info["lora"] == "1") "found" else "not found"}" else "") + ", " +
            "WiFi relay ${if (info["wifi"] == "0") "unavailable: the board's WiFi or Paxcounter uses the radio" else "available"}")
        val wifi = Prefs.boardRelayWifi(context); val ble = Prefs.boardRelayBle(context)
        log.log("Board relay: asking for " + listOfNotNull("WiFi".takeIf { wifi }, "Bluetooth".takeIf { ble }).joinToString(" and ").ifEmpty { "nothing (both off in Settings)" })
        setStatus(if (wifi || ble) "RF Sentinel firmware $fw: starting the relay…" else "RF Sentinel firmware $fw: relay off in Settings")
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
        frames = MonitorFrames(); lastEmit = 0L; wifiFrames = 0L; adverts = 0L
        setStatus("")
    }

    private fun take(b: ByteArray) {
        val now = System.currentTimeMillis()
        for (r in P.decode(b)) when (r) {
            is P.Wifi -> { wifiFrames++; frames.frame(r.b, r.at, r.end, r.channel, r.rssi, now) }
            is P.Ble -> { adverts++; onBle?.invoke(UsbBluetooth.Report(r.addr, r.addrType, r.rssi, r.data, r.connectable, "LE 1M (legacy)")) }
            is P.Status -> status(r, now)
            is P.Note -> log.log("Board: ${r.text}")
            is P.Info -> {} // read by the link before the records start
        }
        if (now - lastEmit >= EMIT_MS) {
            lastEmit = now
            val batch = frames.drain(now, FRESH_MS)
            if (batch.isNotEmpty()) onWifi?.invoke(batch)
        }
    }

    private fun status(s: P.Status, now: Long) {
        val parts = ArrayList<String>()
        if (s.flags and P.ST_WIFI_ON != 0) parts += "WiFi ch ${s.channel}"
        else if (s.flags and P.ST_WIFI_BLOCKED != 0) parts += "WiFi off: the board's WiFi or Paxcounter is on"
        if (s.flags and P.ST_BLE_ON != 0) parts += "Bluetooth"
        val sent = s.wifiSent + s.bleSent
        val lost = if (sent + s.dropped > 0) s.dropped * 100 / (sent + s.dropped) else 0
        setStatus(if (parts.isEmpty()) "Board relay: paused"
        else "Board relay · ${parts.joinToString(" · ")} · $wifiFrames frames, $adverts adverts" + if (lost >= 5) " · $lost% lost" else "")
        if (now - lastStatusLog >= LOG_STATUS_MS) {
            lastStatusLog = now
            log.log("Board relay: up ${s.uptimeS / 60} min, WiFi ${s.wifiHeard} heard / ${s.wifiSent} sent, Bluetooth ${s.bleHeard} heard / " +
                "${s.bleSent} sent, ${s.dropped} lost, ${s.freeHeapKb} KB free, flags ${s.flags}")
        }
    }
}
