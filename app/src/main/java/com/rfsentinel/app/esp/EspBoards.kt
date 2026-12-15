package com.rfsentinel.app.esp

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat

/**
 * ESP32 boards on USB (OTG cable), used alongside the phone's own radios while
 * scanning. Supports OUI-Spy (Flock-You, Detector, Sky Spy), GhostESP and ESP32
 * Marauder (including ESP32-C5 boards: 2.4 + 5 GHz), directly or through a Flipper
 * Zero's USB-UART bridge (e.g. the BFFB board).
 * Android asks once per board for permission; plugging a board in while
 * scanning starts it.
 */
object EspBoards {

    private const val ACTION_PERMISSION = "com.rfsentinel.app.ESP_USB_PERMISSION"

    private val running = HashMap<String, EspReader>()
    private var receiver: BroadcastReceiver? = null
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private var onSightings: ((List<EspSighting>) -> Unit)? = null

    /** Latest status per board, for Settings and the notification. */
    @Volatile var status: String = ""
        private set
    var onStatusChanged: (() -> Unit)? = null

    fun isEsp32(d: UsbDevice) = SerialPort.chipOf(d.vendorId, d.productId) != null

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
                            deviceOf(intent)?.let { stopBoard(it.deviceName) }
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
    }

    private fun deviceOf(intent: Intent): UsbDevice? =
        if (android.os.Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)

    /** [ask]: false right after a plug-in, while Android's own prompt may still give access. */
    @Synchronized
    private fun connectAll(context: Context, ask: Boolean = true) {
        val mgr = context.getSystemService(UsbManager::class.java) ?: return
        val boards = runCatching { mgr.deviceList.values.filter { isEsp32(it) } }.getOrDefault(emptyList())
        if (boards.isEmpty() && running.isEmpty()) setStatus("")
        for (d in boards) {
            if (running.containsKey(d.deviceName)) continue
            if (!mgr.hasPermission(d)) {
                setStatus("ESP32 found - allow USB access on the prompt")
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
            if (port == null) { runCatching { conn.close() }; setStatus("ESP32: couldn't open its USB serial port"); continue }
            com.rfsentinel.app.util.HwLogs.esp.log("ESP32 %04x:%04x: serial port open (${SerialPort.chipOf(d.vendorId, d.productId) ?: "generic"})".format(d.vendorId, d.productId))
            val freeWili = SerialPort.chipOf(d.vendorId, d.productId) == SerialPort.Chip.FREEWILI
            val reader = EspReader(port, ::setStatus, freeWili, context.applicationContext) { list -> onSightings?.invoke(list) }
            val t = Thread({
                runCatching { reader.run() }.onFailure { com.rfsentinel.app.util.HwLogs.esp.log("ESP32 stopped: ${com.rfsentinel.app.util.HwLog.describe(it)}") }
                runCatching { port.close() }
                synchronized(this) { running.remove(d.deviceName) }
            }, "esp32-${d.deviceName}")
            running[d.deviceName] = reader
            t.start()
        }
    }

    @Synchronized
    private fun stopBoard(name: String) {
        // Any USB device unplugged lands here (an SDR, a WiFi adapter): only an ESP32 that was running counts.
        val reader = running.remove(name) ?: return
        reader.stop()
        if (running.isEmpty()) {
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
