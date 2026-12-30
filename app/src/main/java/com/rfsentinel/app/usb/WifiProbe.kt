package com.rfsentinel.app.usb

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection

/**
 * Any USB WiFi adapter, not only the listed USB IDs. Unlike Bluetooth there is no standard USB class for WiFi, so an
 * unlisted adapter (a rebranded dongle) is recognised by its chip instead: once USB access is allowed, a few register
 * reads (reads only, nothing written) ask the chip what it is, the way each driver checks its own chip at start-up.
 * A chip with a driver here runs on it; a known chip without one is named in the status. Found chips are remembered
 * by USB ID so the next plug-in needs no probe.
 *
 * Not probed: AR9271 (answers only after its firmware is loaded) and RTL8187 (older register layout); those
 * still need their listed IDs.
 */
object WifiProbe {

    /** A vendor-specific interface with a bulk IN and at least two bulk OUT endpoints: every WiFi chip here. SDRs,
     *  serial adapters and ESP32 boards have one OUT at most, so they're never probed or asked about. */
    fun looksLikeWifi(d: UsbDevice): Boolean = (0 until d.interfaceCount).map { d.getInterface(it) }.any { i ->
        val eps = (0 until i.endpointCount).map { i.getEndpoint(it) }.filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
        i.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC &&
            eps.any { it.direction == UsbConstants.USB_DIR_IN } && eps.count { it.direction == UsbConstants.USB_DIR_OUT } >= 2
    }

    /** What a probe found: a chip with a driver here, or only its name. */
    data class Found(val chip: UsbWifi.Chip?, val name: String)

    /** Realtek: the hardware chip id in REG_SYS_CFG2 (0xFC), from Realtek's halmac (0x50: 8852A, Realtek's AX driver). */
    internal fun realtek(id: Int): Found? = when (id) {
        0x04 -> Found(UsbWifi.Chip("RTL8812AU", UsbWifi.Driver.RTL8812AU), "RTL8812AU")
        0x05 -> Found(UsbWifi.Chip("RTL8811AU / 8821AU", UsbWifi.Driver.RTL88XXAU), "RTL8811AU / 8821AU")
        0x08 -> Found(UsbWifi.Chip("RTL8814AU", UsbWifi.Driver.RTL8814AU), "RTL8814AU")
        0x0A -> Found(UsbWifi.Chip("RTL8812BU / 8822BU", UsbWifi.Driver.RTL88X2BU), "RTL8812BU / 8822BU")
        0x50 -> Found(UsbWifi.Chip("RTL8832AU / 8852AU", UsbWifi.Driver.RTL8852AU), "RTL8832AU / 8852AU")
        0x02 -> Found(UsbWifi.Chip("RTL8188EU / EUS", UsbWifi.Driver.RTL8188EU), "RTL8188EU / EUS")
        0x06 -> Found(null, "RTL8723BU"); 0x07 -> Found(UsbWifi.Chip("RTL8192EU", UsbWifi.Driver.RTL8192EU), "RTL8192EU")
        0x09 -> Found(UsbWifi.Chip("RTL8811CU / 8821CU", UsbWifi.Driver.RTL8821CU), "RTL8811CU / 8821CU")
        0x13 -> Found(UsbWifi.Chip("RTL8812CU / 8822CU", UsbWifi.Driver.RTL8822CU), "RTL8812CU / 8822CU")
        0x0C -> Found(UsbWifi.Chip("RTL8188FU", UsbWifi.Driver.RTL8188FU), "RTL8188FU")
        0x0D -> Found(null, "RTL8192FU")
        0x0F -> Found(null, "RTL8723DU")
        else -> null
    }

    /** MediaTek MT76x0 / MT76x2: ASIC_VERSION (0x0000), the chip number in its top half. */
    internal fun mediatek(asic: Int): Found? = when (asic ushr 16) {
        0x7612, 0x7632, 0x7662 -> Found(UsbWifi.Chip("MT7612U", UsbWifi.Driver.MT7612U), "MT7612U")
        0x7610, 0x7630, 0x7650 -> Found(UsbWifi.Chip("MT7610U", UsbWifi.Driver.MT7610U), "MT7610U")
        0x7601 -> Found(UsbWifi.Chip("MT7601U", UsbWifi.Driver.MT7601U), "MT7601U")
        else -> null
    }

    /** Ralink: MAC_CSR0 (0x1000), the chip number in its top half (the RT3070 driver runs the RT3070 and RT5370 families). */
    internal fun ralink(csr0: Int): Found? = when (csr0 ushr 16) {
        0x3070 -> Found(UsbWifi.Chip("RT3070", UsbWifi.Driver.RT3070), "RT3070")
        0x5390, 0x5392 -> Found(UsbWifi.Chip("RT5370", UsbWifi.Driver.RT3070), "RT5370")
        0x3071, 0x3072, 0x3090, 0x3572, 0x3593, 0x5592 -> Found(null, "RT%04X".format(csr0 ushr 16))
        else -> null
    }

    /** MediaTek MT7921 and later: HW_CHIPID (0x70010200). */
    internal fun mt7921(id: Int): Found? = when (id and 0xffff) {
        0x7961 -> Found(UsbWifi.Chip("MT7921AU", UsbWifi.Driver.MT7921U), "MT7921AU")
        0x7925 -> Found(UsbWifi.Chip("MT7925U", UsbWifi.Driver.MT7925U), "MT7925U")
        0x6639 -> Found(null, "MT7927")
        else -> null
    }

    /** Asks the chip on [conn] what it is: reads only, short timeouts. Null: no chip this app knows answered. */
    fun identify(conn: UsbDeviceConnection, vendorId: Int, log: (String) -> Unit): Found? {
        fun read(request: Int, value: Int, index: Int): Int? {
            val b = ByteArray(4)
            return if (conn.controlTransfer(IN_VENDOR, request, value, index, b, 4, TIMEOUT_MS) == 4)
                (b[0].toInt() and 0xff) or ((b[1].toInt() and 0xff) shl 8) or ((b[2].toInt() and 0xff) shl 16) or ((b[3].toInt() and 0xff) shl 24)
            else null
        }
        val rtl = {
            // Two reads must agree and SYS_CFG (0xF0) must hold something: a stray answer from another chip isn't taken for Realtek's.
            val a = read(RTL_READ, 0x00FC, 0); val b = read(RTL_READ, 0x00FC, 0); val cfg = read(RTL_READ, 0x00F0, 0)
            if (a == null || a != b || cfg == null || cfg == 0 || cfg == -1) null
            else { log("probe: Realtek chip id 0x%02x, SYS_CFG 0x%08x".format(a and 0xff, cfg)); realtek(a and 0xff) }
        }
        val mtk = {
            read(MULTI_READ, 0, 0x0000)?.let { v -> log("probe: ASIC_VERSION 0x%08x".format(v)); mediatek(v) }
                ?: read(MULTI_READ, 0, 0x1000)?.let { v -> log("probe: MAC_CSR0 0x%08x".format(v)); ralink(v) ?: mediatek(v) }
        }
        val mt21 = { read(VEND_READ_EXT, 0x7001, 0x0200)?.let { v -> log("probe: HW_CHIPID 0x%08x".format(v)); mt7921(v) } }
        // The chip makers' own IDs ask their chip first; rebranded ones try each in turn.
        val order = when (vendorId) {
            0x0bda -> listOf(rtl, mt21, mtk)
            0x0e8d -> listOf(mt21, mtk, rtl)
            0x148f -> listOf(mtk, mt21, rtl)
            else -> listOf(rtl, mt21, mtk)
        }
        for (p in order) runCatching { p() }.getOrNull()?.let { return it }
        return null
    }

    private const val IN_VENDOR = 0xC0
    private const val RTL_READ = 0x05
    private const val MULTI_READ = 0x07
    private const val VEND_READ_EXT = 0x63
    private const val TIMEOUT_MS = 300

    /** "0bda:1234=RTL8812AU" pairs found earlier: chip name and driver, so later plug-ins skip the probe. */
    fun remembered(context: Context): Map<Pair<Int, Int>, UsbWifi.Chip> =
        com.rfsentinel.app.util.Prefs.usbWifiProbed(context).mapNotNull { line ->
            val (id, rest) = line.split('=', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
            val (v, p) = id.split(':').mapNotNull { it.toIntOrNull(16) }.takeIf { it.size == 2 } ?: return@mapNotNull null
            val (driver, name) = rest.split('|', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
            val d = UsbWifi.Driver.entries.firstOrNull { it.name == driver } ?: return@mapNotNull null
            (v to p) to UsbWifi.Chip(name, d)
        }.toMap()

    fun remember(context: Context, vendorId: Int, productId: Int, chip: UsbWifi.Chip) {
        val key = "%04x:%04x".format(vendorId, productId)
        val kept = com.rfsentinel.app.util.Prefs.usbWifiProbed(context).filterNot { it.startsWith("$key=") }
        com.rfsentinel.app.util.Prefs.setUsbWifiProbed(context, (kept + "$key=${chip.driver.name}|${chip.name}").toSet())
    }
}
