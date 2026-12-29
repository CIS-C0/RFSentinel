package com.rfsentinel.app.util

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * One piece of hardware's log, for testers to export from Settings › External hardware: recent lines in memory and
 * files/[file] (the previous one kept as [file].1), so it survives a restart. Privacy-safe lines only: no nearby
 * device's address or name, no server name or IP address ([redact]).
 */
class HwLog(val title: String, val file: String, private val maxBytes: Long = 1_000_000L) {
    private val lines = ArrayDeque<String>()
    private val lastShape = ConcurrentHashMap<String, String>()
    /** Each line as it is logged (the SDR's go into traces and snapshots with time and position: [com.rfsentinel.app.service.SdrTrack]). */
    @Volatile var onLine: ((String) -> Unit)? = null

    fun log(line: String) {
        Log.d("HwLog", "$title: $line")
        synchronized(lines) {
            val now = Date()
            lines.addLast(SimpleDateFormat("HH:mm:ss", Locale.US).format(now) + "  " + line)
            while (lines.size > 300) lines.removeFirst()
            dir?.let { File(it, file) }?.let { f ->
                runCatching {
                    if (f.length() > maxBytes) { val old = File(f.path + ".1"); old.delete(); f.renameTo(old) }
                    f.appendText(SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(now) + "  " + line + "\n")
                }
            }
        }
        onLine?.let { runCatching { it(line) } }
    }

    /**
     * A status line, once per change: numbers in it (counts, levels) don't count as a change, so a live count doesn't
     * fill the log. An empty status logs "[who]: stopped" once.
     */
    fun logStatus(who: String, s: String) {
        // "1 node" and "12 nodes" are the same status.
        val shape = s.replace(Regex("\\d+(\\.\\d+)?"), "#").replace(Regex("(# \\w+?)s\\b"), "$1")
        val before = lastShape.put(who, shape)
        if (before == shape || (s.isEmpty() && before == null)) return
        log(s.ifEmpty { "$who: stopped" })
    }

    /** Saves [bytes] as files/[RAW_DIR]/[name] (left out of backups), the newest [max] of those starting with [prefix]. Listed in [report], never sent with it. [meta]: its sidecar. */
    fun keep(name: String, prefix: String, max: Int, bytes: ByteArray, meta: String? = null) {
        val at = dir?.let { File(it, RAW_DIR) } ?: return
        runCatching { save(at, name, prefix, max, bytes, meta) }.onFailure { File(at, name).delete(); log("recording not saved: ${describe(it)}") }
    }

    /** The lines in memory (this run only). */
    fun text(): String = synchronized(lines) { lines.joinToString("\n") }

    /** Whether there is anything to export. */
    fun isEmpty(context: Context): Boolean = synchronized(lines) { lines.isEmpty() } && files(context).isEmpty()

    private fun files(context: Context) =
        listOf(File(context.filesDir, "$file.1"), File(context.filesDir, file)).filter { it.exists() && it.length() > 0 }

    /** The text file to send: app, phone, [status], [extra] (the USB devices plugged in, say) and the log, oldest first. */
    fun report(context: Context, status: String, extra: String? = null): String {
        val sb = StringBuilder()
        sb.append("RF Sentinel - $title log\n")
        sb.append("App ${com.rfsentinel.app.BuildConfig.VERSION_NAME} (${com.rfsentinel.app.BuildConfig.VERSION_CODE})")
            .append(if (com.rfsentinel.app.BuildConfig.DEBUG) " debug\n" else "\n")
        sb.append("Phone ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})\n")
        sb.append("Exported ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())}\n")
        sb.append("Status: ${status.ifBlank { "not running" }}\n\n")
        if (extra != null) sb.append(extra).append('\n')
        sb.append("Log, oldest first:\n")
        val files = files(context)
        if (files.isEmpty()) sb.append(text().ifBlank { "(empty - connect it and start a scan first)" }).append('\n')
        else synchronized(lines) { files.forEach { f -> sb.append(runCatching { f.readText() }.getOrDefault("")) } }
        return sb.toString()
    }

    companion object {
        private const val RAW_DIR = com.rfsentinel.app.sdr.IqCapture.DIR
        internal fun save(at: File, name: String, prefix: String, max: Int, bytes: ByteArray, meta: String? = null) {
            at.mkdirs()
            File(at, name).writeBytes(bytes)
            if (meta != null) com.rfsentinel.app.sdr.IqCapture.sidecar(File(at, name)).writeText(meta)
            // By name (its date): two written in the same second must not swap places.
            recordings(at).filter { it.name.startsWith(prefix) }.sortedByDescending { it.name }.drop(max).forEach { it.delete(); com.rfsentinel.app.sdr.IqCapture.sidecar(it).delete() }
        }
        /** The raw 2.4 GHz recordings in [at], newest first. */
        fun recordings(at: File): List<File> = at.listFiles { f -> f.name.endsWith(".iq") }.orEmpty().sortedByDescending { it.lastModified() }
        fun recordings(context: Context): List<File> = recordings(File(context.filesDir, RAW_DIR))

        @Volatile private var dir: File? = null

        /** Where the log files go; set when the app starts. */
        fun init(context: Context) { dir = context.applicationContext.filesDir }

        /** An error for a log: its type, message and where it happened. */
        fun describe(e: Throwable): String =
            "${e.javaClass.simpleName}: ${e.message}" + (e.stackTrace.firstOrNull()?.let { " (${it.fileName}:${it.lineNumber})" } ?: "")

        /** [text] without a server's name or any IP address in it, for a log. */
        fun redact(text: String, host: String?): String =
            (if (host.isNullOrEmpty()) text else text.replace(host, "the server"))
                .replace(Regex("\\b\\d{1,3}(\\.\\d{1,3}){3}\\b"), "an IP address")
                .replace(Regex("\\[?[0-9a-fA-F]{0,4}(:[0-9a-fA-F]{0,4}){2,7}\\]?"), "an IP address")
    }
}

/** Each piece of hardware's own log. */
object HwLogs {
    // 4 MB a file: "Log everything" fills 1 MB in about 20 min of driving, this keeps a few hours.
    val usbWifi = HwLog("USB WiFi adapter", "usbwifi.log", 4_000_000L)
    val usbBt = HwLog("USB Bluetooth adapter", "usbbt.log")
    val sdr = HwLog("RTL-SDR / HackRF", "sdr.log")
    val esp = HwLog("ESP32 board", "esp32.log")
    val meshRadio = HwLog("Mesh radio (Meshtastic / MeshCore)", "meshradio.log")
    val ouiSpy = HwLog("OUI-SPY over Bluetooth", "ouispy.log")
    val radarDetector = HwLog("Radar detector", "valentineone.log")
    val uniden = HwLog("Uniden scanner", "uniden.log")
    val watch = HwLog("Watch", "watch.log")
    val meshNode = HwLog("Sentinel Link Meshtastic node", "meshnode.log")
    val link = HwLog("Sentinel Link Bluetooth", "link.log")
    val relay = HwLog("Sentinel Link internet relay", "relay.log")
    val phone = HwLog("Phone Bluetooth and WiFi", "phone.log")
    val preemption = HwLog("Traffic light preemption signals", "preemption.log")
    val all = listOf(preemption, phone, usbWifi, usbBt, sdr, esp, meshRadio, ouiSpy, radarDetector, uniden, watch, meshNode, link, relay)

    /** [log]'s hardware status now, for its report. */
    fun status(log: HwLog): String = when (log) {
        preemption, phone -> if (com.rfsentinel.app.service.ScanForegroundService.isRunning) "scanning" else ""
        usbWifi -> com.rfsentinel.app.usb.UsbWifi.status
        usbBt -> com.rfsentinel.app.usb.UsbBluetooth.status
        sdr -> com.rfsentinel.app.sdr.SdrRadio.status
        esp -> com.rfsentinel.app.esp.EspBoards.status
        meshRadio -> com.rfsentinel.app.esp.MeshBle.status
        ouiSpy -> com.rfsentinel.app.esp.OuiSpyBle.status
        radarDetector -> com.rfsentinel.app.esp.RadarDetector.status
        uniden -> com.rfsentinel.app.sdr.Uniden.status
        watch -> com.rfsentinel.app.link.WatchLink.status
        meshNode -> com.rfsentinel.app.link.MeshNode.status
        link -> com.rfsentinel.app.link.PhoneLink.status
        relay -> com.rfsentinel.app.link.MqttRelay.safeStatus
        else -> ""
    }

    /** [log] as Settings › Export a hardware log sends it, and adb reads it ([LogProvider]). */
    fun report(context: Context, log: HwLog): String =
        log.report(context, status(log), if (log in listOf(usbWifi, usbBt, sdr, esp, uniden)) com.rfsentinel.app.usb.UsbWifi.usbDevices(context) +
            (if (log == usbWifi) recordings(context) else "") else null)

    private fun recordings(context: Context): String {
        val files = HwLog.recordings(context)
        return if (files.isEmpty()) "" else "\nRaw 2.4 GHz recordings on this phone (not in this file):\n" + files.joinToString("") { "  ${it.name}, ${it.length() / 1024} KB\n" }
    }
}
