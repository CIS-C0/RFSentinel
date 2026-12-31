package com.rfsentinel.app.esp

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.rfsentinel.app.usb.UsbAttachActivity
import com.rfsentinel.app.util.HwLogs
import java.io.IOException
import com.rfsentinel.app.esp.SentinelBoardProtocol as P

/**
 * Updates the ESP32 board plugged into the phone, or installs RFS-32 on it. Runs on its own thread and keeps its [state] here,
 * so leaving or turning the screen doesn't stop it halfway.
 */
object BoardFlash {
    enum class Step { START, WORKING, READY, DONE, FAILED }

    /** [percent]: null while there is no telling how long. [now]: the version the board runs, null: other firmware. */
    data class State(
        val step: Step = Step.START, val text: String = "", val percent: Int? = null,
        val boards: List<BoardFirmware.Board> = emptyList(), val board: BoardFirmware.Board? = null, val now: String? = null
    )

    @Volatile var state = State()
        private set
    var onChanged: (() -> Unit)? = null
    private val main by lazy { Handler(Looper.getMainLooper()) }

    internal fun set(s: State) { state = s; main.post { onChanged?.invoke() } }
    private fun working(text: String, percent: Int? = null) {
        if (state.step != Step.WORKING || state.text != text || state.percent != percent) set(state.copy(step = Step.WORKING, text = text, percent = percent))
    }

    fun choose(b: BoardFirmware.Board) { if (state.step != Step.WORKING) set(state.copy(step = Step.READY, board = b, text = "")) }

    /** Which board is plugged in and what there is for it. */
    fun find(context: Context) {
        val last = state.board.takeIf { state.step == Step.FAILED } // cut off halfway, it can't say what it is
        run(context, "Looking for the board…") { cable -> look(cable, last) }
    }

    private fun look(cable: Cable, last: BoardFirmware.Board?) {
        val info = cable.open().io.let { p -> try { ask(p) } finally { p.close() } }
        working("Getting the list of firmware…")
        val boards = BoardFirmware.boards()
        val board = boards.firstOrNull { it.env == (info?.get("env") ?: last?.env) }
        log("Flash: the board runs " + (info?.let { "RFS-32 ${it["fw"]} (${it["env"]})" } ?: "other firmware, or none"))
        set(State(Step.READY, boards = boards, board = board, now = info?.get("fw")))
    }

    fun install(context: Context) {
        val board = state.board ?: return
        run(context, "Downloading ${board.version}…") { cable ->
            val parts = BoardFirmware.parts(board)
            working("Starting the board's update mode…")
            log("Flash: RFS-32 ${board.version} (${board.env})")
            EspFlasher(cable, ::log, { working("Writing ${board.version}. Keep the cable in.", it) }).flash(parts)
            set(state.copy(step = Step.DONE, percent = null, now = board.version,
                text = "Firmware ${board.version} is on the board. It restarts now. If it stays silent, press its reset button or unplug it and plug it in again."))
        }
    }

    @Synchronized
    private fun run(context: Context, first: String, work: (Cable) -> Unit) {
        if (state.step == Step.WORKING) return
        val app = context.applicationContext
        working(first)
        Thread({
            val cable = Cable(app)
            try {
                EspBoards.hold()
                work(cable)
            } catch (e: Throwable) {
                log("Flash stopped: ${com.rfsentinel.app.util.HwLog.describe(e)}")
                set(state.copy(step = Step.FAILED, percent = null, text = words(e)))
            } finally {
                cable.close()
                EspBoards.release(app)
            }
        }, "board-flash").start()
    }

    private fun log(s: String) = HwLogs.esp.log(s)

    private fun words(e: Throwable): String {
        val why = (e as? IOException)?.message ?: "it stopped unexpectedly"
        return when (e) {
            is EspFlasher.Refused -> why.replaceFirstChar(Char::uppercase) + "."
            is java.net.UnknownHostException, is java.net.SocketTimeoutException, is java.net.ConnectException -> "The firmware couldn't be downloaded: no internet connection."
            else -> "It didn't work: $why.\n\nTry again: it picks up where it stopped. If it fails again, hold the board's BOOT button while you plug it in, let go, and try once more."
        }
    }

    /** Its RFS-32 details, or null when it runs something else. */
    private fun ask(port: SerialPort): Map<String, String>? {
        var info: Map<String, String>? = null
        val frames = MeshFrames(meshtastic = true, relay = { p -> P.decode(p).firstNotNullOfOrNull { it as? P.Info }?.let { info = P.info(it.text) } })
        val buf = ByteArray(4096)
        repeat(3) {
            port.write(P.serial(P.INFO_REQUEST))
            val until = SystemClock.elapsedRealtime() + 1_500
            while (info == null && SystemClock.elapsedRealtime() < until) { val n = port.read(buf, 200); if (n > 0) frames.feed(buf, n) }
        }
        return info
    }

    /** The user has something to do first: plug the board in, allow it. */
    private class NotReady(message: String) : EspFlasher.Refused(message)

    private class Cable(private val context: Context) : EspFlasher.Line {
        private val usb = context.getSystemService(UsbManager::class.java) ?: throw NotReady("this phone has no USB port for boards")
        private var name: String? = null
        private val denied = java.util.concurrent.atomic.AtomicBoolean()
        private val answers = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { if (!i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) denied.set(true) }
        }

        init { ContextCompat.registerReceiver(context, answers, IntentFilter(ACTION), ContextCompat.RECEIVER_NOT_EXPORTED) }

        fun close() { runCatching { context.unregisterReceiver(answers) } }

        private fun boards() = runCatching { usb.deviceList.values.filter { kind(it) != null } }.getOrDefault(emptyList())

        private fun kind(d: UsbDevice): EspFlasher.Kind? = when (SerialPort.chipOf(d.vendorId, d.productId)) {
            SerialPort.Chip.CP210X, SerialPort.Chip.CH34X, SerialPort.Chip.CDC_BRIDGE -> EspFlasher.Kind.BRIDGE
            // Not the nRF52, RP2040 and Flipper that share this port type, save Seeed's id: their XIAO is an ESP32-S3 too.
            SerialPort.Chip.NATIVE_USB -> when (d.vendorId) { 0x303A -> EspFlasher.Kind.ESPRESSIF; 0x2886 -> EspFlasher.Kind.OTHER_USB; else -> null }
            else -> null
        }

        override fun same() = boards().any { it.deviceName == name }

        override fun open(): EspFlasher.Port {
            val came = name != null
            val d = await(if (came) 10_000 else 3_000) { boards().firstOrNull() } ?: throw NotReady(
                if (came) "the board left the USB port. Unplug it, plug it in again and try once more"
                else "no ESP32 board on the USB port. Plug it in with a cable that carries data and try again")
            if (boards().size > 1) throw NotReady("more than one board is plugged in. Leave only the one to update")
            if (!usb.hasPermission(d)) allow(d, fresh = came && d.deviceName != name)
            name = d.deviceName
            val conn = usb.openDevice(d) ?: throw IOException("Android didn't open the board's port")
            val port = SerialPort.open(conn, d) ?: run { runCatching { conn.close() }; throw IOException("the board's port didn't open") }
            return EspFlasher.Port(port, kind(d)!!)
        }

        /** [fresh]: it just came back as a new device, and Android's own "Open RF Sentinel?" prompt comes first. */
        private fun allow(d: UsbDevice, fresh: Boolean) {
            val before = state
            working("Allow RF Sentinel to use the board on Android's prompt.")
            if (!fresh || await(UsbAttachActivity.ATTACH_GRACE_MS) { true.takeIf { usb.hasPermission(d) } } == null) {
                denied.set(false)
                usb.requestPermission(d, PendingIntent.getBroadcast(context, 1, Intent(ACTION).setPackage(context.packageName), PendingIntent.FLAG_MUTABLE))
                await(60_000) { true.takeIf { usb.hasPermission(d) || denied.get() } }
            }
            if (!usb.hasPermission(d)) throw NotReady("RF Sentinel needs access to the board. Try again and allow it")
            working(before.text, before.percent)
        }

        private fun <T> await(ms: Long, look: () -> T?): T? {
            val until = SystemClock.elapsedRealtime() + ms
            while (true) {
                look()?.let { return it }
                if (SystemClock.elapsedRealtime() >= until) return null
                Thread.sleep(150)
            }
        }
    }

    private const val ACTION = "com.rfsentinel.app.BOARD_FLASH_USB"
}
