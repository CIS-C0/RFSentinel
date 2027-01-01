package com.rfsentinel.app.esp

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import com.rfsentinel.app.util.Prefs

/**
 * ESP32 boards on USB (OTG cable), used alongside the phone's own radios while
 * scanning. Supports OUI-Spy (Flock-You, Detector, Sky Spy), GhostESP and ESP32
 * Marauder (including ESP32-C5 boards: 2.4 + 5 GHz), directly or through a Flipper
 * Zero's USB-UART bridge (e.g. the BFFB board).
 * A Uniden scanner is one more USB serial device: opened here, read by [com.rfsentinel.app.sdr.UnidenReader].
 * Android asks once per board for permission; plugging a board in while
 * scanning starts it.
 */
object EspBoards {

    private const val ACTION_PERMISSION = "com.rfsentinel.app.ESP_USB_PERMISSION"

    /** What stops each one, by USB device name. */
    private val running = HashMap<String, () -> Unit>()
    private val scanners = HashSet<String>()
    private val threads = HashMap<String, Thread>()
    /** [BoardFlash] has the board: the scan leaves ESP32 boards alone. */
    @Volatile private var held = false
    private var receiver: BroadcastReceiver? = null
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private var onSightings: ((List<EspSighting>) -> Unit)? = null

    /** Latest status per board, for Settings and the notification. */
    @Volatile var status: String = ""
        private set
    var onStatusChanged: (() -> Unit)? = null

    fun isEsp32(d: UsbDevice) = SerialPort.chipOf(d.vendorId, d.productId).let { it != null && it != SerialPort.Chip.UNIDEN }
    fun isUniden(d: UsbDevice) = SerialPort.chipOf(d.vendorId, d.productId) == SerialPort.Chip.UNIDEN

    /** Starts every attached board (asking permission where needed) and watches for new ones. */
    @Synchronized
    fun start(context: Context, sightings: (List<EspSighting>) -> Unit) {
        val app = context.applicationContext
        onSightings = sightings
        if (receiver == null) {
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    when (intent.action) {
                        // Just plugged in: Android's "Open RF Sentinel?" prompt comes first; ask ourselves only if it didn't help.
                        UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                            connectAll(app, ask = false)
                            main.postDelayed({ if (receiver != null) connectAll(app) }, com.rfsentinel.app.usb.UsbAttachActivity.ATTACH_GRACE_MS)
                        }
                        ACTION_PERMISSION, com.rfsentinel.app.usb.UsbAttachActivity.ACTION_READY -> connectAll(app)
                        UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                            deviceOf(intent)?.let {
                                stopBoard(it.deviceName)
                                if (isUniden(it)) {
                                    com.rfsentinel.app.sdr.Uniden.say("Uniden scanner disconnected")
                                    if (Prefs.scannerAddress(app).isNotEmpty()) connectAll(app, ask = false)
                                }
                            }
                        }
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                addAction(ACTION_PERMISSION)
                addAction(com.rfsentinel.app.usb.UsbAttachActivity.ACTION_READY)
            }
            ContextCompat.registerReceiver(app, r, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiver = r
        }
        connectAll(app)
    }

    @Synchronized
    fun stop(context: Context) {
        receiver?.let { runCatching { context.applicationContext.unregisterReceiver(it) } }
        receiver = null
        running.keys.toList().forEach { stopBoard(it) }
        onSightings = null
        setStatus("")
        com.rfsentinel.app.sdr.Uniden.say("")
        com.rfsentinel.app.sdr.Uniden.clear()
    }

    /** The WiFi scanner's address changed in the settings: takes effect at once while scanning. */
    @Synchronized
    fun scannerChanged(context: Context) {
        if (receiver == null) return
        stopBoard(WIFI_SCANNER)
        connectAll(context.applicationContext, ask = false)
    }
    private const val WIFI_SCANNER = "scanner-wifi"

    /** Hands the ESP32 boards on USB over to [BoardFlash]: stops reading them and waits until their ports are closed. */
    fun hold() {
        val busy = synchronized(this) {
            held = true
            running.keys.filter { it !in scanners }.onEach(::stopBoard).mapNotNull { threads[it] }
        }
        busy.forEach { it.join(5_000) }
    }

    /** Back to the scan, if one runs. */
    @Synchronized
    fun release(context: Context) {
        held = false
        if (receiver != null) connectAll(context.applicationContext, ask = false)
    }

    private fun deviceOf(intent: Intent): UsbDevice? =
        if (android.os.Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)

    /** [ask]: false right after a plug-in, while Android's own prompt may still give access. */
    @Synchronized
    private fun connectAll(context: Context, ask: Boolean = true) {
        val mgr = context.getSystemService(UsbManager::class.java) ?: return
        val boards = runCatching { mgr.deviceList.values.filter { isEsp32(it) && !held || isUniden(it) } }.getOrDefault(emptyList())
        if (boards.isEmpty() && running.isEmpty()) setStatus("")
        // One scanner at a time: a plugged-in one goes before the one on the WiFi.
        if (boards.any(::isUniden)) stopBoard(WIFI_SCANNER)
        else if (WIFI_SCANNER !in running) Prefs.scannerAddress(context).let { address ->
            com.rfsentinel.app.sdr.Uniden.say("")
            if (address.isNotEmpty()) {
                val port = com.rfsentinel.app.sdr.UnidenWifi(address, prepare = com.rfsentinel.app.sdr.UnidenWifi.overWifi(context.applicationContext))
                val reader = com.rfsentinel.app.sdr.UnidenReader(port, wifi = true)
                scanners += WIFI_SCANNER
                read(WIFI_SCANNER, port, com.rfsentinel.app.util.HwLogs.uniden, reader::stop, reader::run)
            }
        }
        for (d in boards) {
            val scanner = isUniden(d)
            val say: (String) -> Unit = if (scanner) com.rfsentinel.app.sdr.Uniden::say else ::setStatus
            if (running.containsKey(d.deviceName)) continue
            if (!mgr.hasPermission(d)) {
                say(if (scanner) "Uniden scanner found - allow USB access on the prompt" else "ESP32 found - allow USB access on the prompt")
                if (!ask) continue
                val pi = PendingIntent.getBroadcast(
                    context, 0, Intent(ACTION_PERMISSION).setPackage(context.packageName),
                    PendingIntent.FLAG_MUTABLE
                )
                runCatching { mgr.requestPermission(d, pi) }
                continue
            }
            val conn = mgr.openDevice(d) ?: continue
            val port = SerialPort.open(conn, d)
            if (port == null) {
                runCatching { conn.close() }
                val storage = (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == android.hardware.usb.UsbConstants.USB_CLASS_MASS_STORAGE }
                say(if (!scanner) "ESP32: couldn't open its USB serial port"
                    else if (storage) "Uniden scanner is in storage mode. Unplug it, plug it in again and choose serial mode on its screen"
                    else "Uniden scanner: couldn't open its USB serial port")
                continue
            }
            if (scanner) {
                val reader = com.rfsentinel.app.sdr.UnidenReader(port)
                scanners += d.deviceName
                read(d.deviceName, port, com.rfsentinel.app.util.HwLogs.uniden, reader::stop, reader::run)
                continue
            }
            com.rfsentinel.app.util.HwLogs.esp.log("ESP32 %04x:%04x: serial port open (${SerialPort.chipOf(d.vendorId, d.productId) ?: "generic"})".format(d.vendorId, d.productId))
            OwnBoards.usbSerial(context, runCatching { conn.serial }.getOrNull())
            val freeWili = SerialPort.chipOf(d.vendorId, d.productId) == SerialPort.Chip.FREEWILI
            val reader = EspReader(port, ::setStatus, freeWili, context.applicationContext) { list -> onSightings?.invoke(list) }
            read(d.deviceName, port, com.rfsentinel.app.util.HwLogs.esp, reader::stop, reader::run)
        }
    }

    private fun read(name: String, port: SerialPort, log: com.rfsentinel.app.util.HwLog, stop: () -> Unit, run: () -> Unit) {
        val t = Thread({
            runCatching(run).onFailure { log.log("${log.title} stopped: ${com.rfsentinel.app.util.HwLog.describe(it)}") }
            runCatching { port.close() }
            synchronized(this) { running.remove(name, stop); threads.remove(name, Thread.currentThread()) }
        }, "serial-$name")
        running[name] = stop
        threads[name] = t
        t.start()
    }

    @Synchronized
    private fun stopBoard(name: String) {
        // Any USB device unplugged lands here (an SDR, a WiFi adapter): only an ESP32 that was running counts.
        val stop = running.remove(name) ?: return
        stop()
        if (scanners.remove(name)) return
        if (running.keys.all { it in scanners }) {
            setStatus("ESP32 disconnected")
            if (!OuiSpyBle.connected) HeardBy.esp.clear()
        }
    }

    private fun setStatus(s: String) {
        com.rfsentinel.app.util.HwLogs.esp.logStatus("ESP32", s)
        status = s
        onStatusChanged?.invoke()
    }
}
