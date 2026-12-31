package com.rfsentinel.app.esp

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface

/** A USB serial line to an ESP32 board or a scanner (115200 8N1). */
interface SerialPort {
    fun write(text: String)
    fun write(bytes: ByteArray)
    /** Bytes read into [buf], 0 on timeout, negative on error. */
    fun read(buf: ByteArray, timeoutMs: Int): Int
    fun close()
    /** Another speed than 115200, where the port can. */
    fun setBaud(baud: Int) {}
    /** The DTR and RTS lines, where the port has them: they restart an ESP32 into its update mode ([EspFlasher]). */
    fun setLines(dtr: Boolean, rts: Boolean) {}

    /** The USB-serial chips found on ESP32 boards; FREEWILI is the FREE-WiLi 2's console (CDC-ACM), UNIDEN a Uniden scanner. */
    enum class Chip { NATIVE_USB, CP210X, CH34X, CDC_BRIDGE, FREEWILI, UNIDEN }

    companion object {
        fun chipOf(vid: Int, pid: Int): Chip? = when {
            vid == 0x303A -> Chip.NATIVE_USB                                    // Espressif native USB (S2, S3, C3, C5, C6...)
            vid == 0x239A || vid == 0x2886 || vid == 0x2E8A -> Chip.NATIVE_USB  // nRF52 / RP2040 mesh radios (RAK, Heltec T114, T-Echo, Seeed)
            vid == 0x0483 && pid == 0x5740 -> Chip.NATIVE_USB                   // Flipper Zero (USB-UART bridge to its ESP32 board)
            vid == 0x10C4 && pid == 0xEA60 -> Chip.CP210X                       // Silicon Labs CP2102 / CP2104
            vid == 0x1A86 && pid in setOf(0x7523, 0x5523) -> Chip.CH34X         // WCH CH340 / CH341
            vid == 0x1A86 && pid in setOf(0x55D3, 0x55D4) -> Chip.CDC_BRIDGE    // WCH CH343 / CH9102: plain CDC ACM, as Linux drives them
            vid == 0x093C && pid == 0x205A -> Chip.FREEWILI                     // FREE-WiLi 2 console (its ESP32-C5 does WiFi)
            // The SDS and BCDx36HP scanners show up as two devices: 0x0019 is their radio chip's debug port, never opened.
            vid == 0x1965 -> Chip.UNIDEN.takeIf { pid != 0x0019 }
            else -> null
        }

        /** Opens [device] at 115200 baud, or returns null. */
        fun open(conn: UsbDeviceConnection, device: UsbDevice): SerialPort? =
            when (chipOf(device.vendorId, device.productId)) {
                Chip.NATIVE_USB, Chip.UNIDEN -> CdcAcmPort(conn, device).takeIf { it.open() }
                Chip.FREEWILI, Chip.CDC_BRIDGE -> CdcAcmPort(conn, device, raiseDtr = false).takeIf { it.open() } // DTR low: no auto-reset
                Chip.CP210X -> Cp210xPort(conn, device).takeIf { it.open() }
                Chip.CH34X -> Ch34xPort(conn, device).takeIf { it.open() }
                null -> null
            }
    }
}

/** Shared bulk-endpoint handling. */
abstract class BulkPort(protected val conn: UsbDeviceConnection) : SerialPort {
    protected var epIn: UsbEndpoint? = null
    protected var epOut: UsbEndpoint? = null
    private val claimed = mutableListOf<UsbInterface>()

    protected fun claim(intf: UsbInterface): Boolean = conn.claimInterface(intf, true).also { if (it) claimed += intf }

    protected fun findBulk(intf: UsbInterface) {
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN) epIn = ep else epOut = ep
            }
        }
    }

    override fun write(text: String) = write(text.toByteArray())

    override fun write(bytes: ByteArray) {
        val out = epOut ?: return
        conn.bulkTransfer(out, bytes, bytes.size, 1000)
    }

    override fun read(buf: ByteArray, timeoutMs: Int): Int {
        val inp = epIn ?: return -1
        val began = android.os.SystemClock.elapsedRealtime()
        val n = conn.bulkTransfer(inp, buf, buf.size, timeoutMs)
        // A quiet port fails after the timeout, a broken one at once: a poll loop must not spin on it.
        if (n < 0 && android.os.SystemClock.elapsedRealtime() - began < timeoutMs / 2) android.os.SystemClock.sleep(50)
        return n.coerceAtLeast(0)
    }

    override fun close() {
        claimed.forEach { runCatching { conn.releaseInterface(it) } }
        runCatching { conn.close() }
    }
}

/**
 * USB CDC-ACM: ESP32-S2/S3/C3/C6 native USB. DTR is raised so the firmware sees a host
 * ([raiseDtr] false for the FREE-WiLi 2, whose console is opened without it).
 */
class CdcAcmPort(conn: UsbDeviceConnection, private val device: UsbDevice, private val raiseDtr: Boolean = true) : BulkPort(conn) {
    private var control = 0

    fun open(): Boolean {
        var comm: UsbInterface? = null
        var data: UsbInterface? = null
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            when (intf.interfaceClass) {
                UsbConstants.USB_CLASS_COMM -> if (comm == null) comm = intf
                UsbConstants.USB_CLASS_CDC_DATA -> if (data == null) data = intf
            }
        }
        val d = data ?: return false
        if (comm != null && !claim(comm)) return false
        if (!claim(d)) return false
        findBulk(d)
        if (epIn == null || epOut == null) return false
        control = (comm ?: d).id
        setBaud(115_200)
        setLines(raiseDtr, false)
        return true
    }

    /** SET_CONTROL_LINE_STATE. */
    override fun setLines(dtr: Boolean, rts: Boolean) {
        conn.controlTransfer(0x21, 0x22, (if (dtr) 1 else 0) or (if (rts) 2 else 0), control, null, 0, 1000)
    }

    /** SET_LINE_CODING, 8N1. */
    override fun setBaud(baud: Int) {
        val coding = byteArrayOf(baud.toByte(), (baud shr 8).toByte(), (baud shr 16).toByte(), 0, 0, 0, 8)
        conn.controlTransfer(0x21, 0x20, 0, control, coding, coding.size, 1000)
    }
}

/** Silicon Labs CP210x. DTR / RTS stay low so the board's auto-reset circuit leaves it running. */
class Cp210xPort(conn: UsbDeviceConnection, private val device: UsbDevice) : BulkPort(conn) {
    fun open(): Boolean {
        val intf = device.getInterface(0)
        if (!claim(intf)) return false
        findBulk(intf)
        if (epIn == null || epOut == null) return false
        port = intf.id
        conn.controlTransfer(0x41, 0x00, 0x0001, port, null, 0, 1000)                    // IFC_ENABLE
        setBaud(115_200)
        conn.controlTransfer(0x41, 0x03, 0x0800, port, null, 0, 1000)                     // SET_LINE_CTL 8N1
        setLines(false, false)
        return true
    }

    private var port = 0

    /** SET_BAUDRATE. */
    override fun setBaud(baud: Int) {
        val b = byteArrayOf(baud.toByte(), (baud shr 8).toByte(), (baud shr 16).toByte(), 0)
        conn.controlTransfer(0x41, 0x1E, 0, port, b, b.size, 1000)
    }

    /** SET_MHS, both lines at once. */
    override fun setLines(dtr: Boolean, rts: Boolean) {
        conn.controlTransfer(0x41, 0x07, 0x0300 or (if (dtr) 1 else 0) or (if (rts) 2 else 0), port, null, 0, 1000)
    }
}

/**
 * WCH CH340 / CH341, with the vendor requests the Linux ch341 driver uses.
 * DTR / RTS stay released so the ESP32 isn't held in reset.
 */
class Ch34xPort(conn: UsbDeviceConnection, private val device: UsbDevice) : BulkPort(conn) {
    fun open(): Boolean {
        val intf = device.getInterface(0)
        if (!claim(intf)) return false
        findBulk(intf)
        if (epIn == null || epOut == null) return false
        conn.controlTransfer(0xC0, 0x5F, 0, 0, ByteArray(2), 2, 1000)  // read version
        out(0xA1, 0, 0)                                               // serial init
        setBaud(115_200)
        out(0x9A, 0x2518, 0xC3)                                       // LCR: RX + TX on, 8N1
        setBaud(115_200)
        setLines(false, false)
        return true
    }

    private fun out(request: Int, value: Int, index: Int) =
        conn.controlTransfer(0x40, request, value, index, null, 0, 1000)

    /** Modem control: a line is raised by a 0. */
    override fun setLines(dtr: Boolean, rts: Boolean) { out(0xA4, 0xFF and ((if (dtr) 0x20 else 0) or (if (rts) 0x40 else 0)).inv(), 0) }

    /** 115200 baud and up. */
    override fun setBaud(baud: Int) {
        // ch341: factor = 0x10000 - 1532620800 / baud with divisor 3 (+0x80 = don't wait for a full buffer).
        val factor = 0x10000 - (1532620800L / baud).toInt()
        out(0x9A, 0x1312, (factor and 0xFF00) or 0x83)
        out(0x9A, 0x0F2C, factor and 0xFF)
    }
}
