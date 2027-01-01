package com.rfsentinel.app.esp

import android.content.Context
import com.rfsentinel.app.link.LinkStore
import com.rfsentinel.app.detect.VendorDb
import com.rfsentinel.app.util.Prefs

/**
 * The user's own boards, by every address they transmit from: an ESP32 is listed like any device but never flagged, whatever
 * its maker's prefix or its probe requests look like (Flock cameras use the same chips).
 */
object OwnBoards {
    @Volatile private var known: Set<String> = emptySet()
    @Volatile private var readAt = 0L

    fun isOwn(context: Context, mac: String, now: Long): Boolean {
        if (now - readAt > 5_000 || now < readAt) {
            readAt = now
            val bluetooth = Prefs.boards(context).map { it.address } + Prefs.ouiSpyBoards(context) + listOfNotNull(LinkStore.meshNode(context))
            known = bluetooth.flatMap { family(it, -2, VendorDb.macVendor(it)) }.toSet() +
                Prefs.usbBoards(context).flatMap { family(it, 0, VendorDb.macVendor(it)) }
        }
        return mac.uppercase() in known
    }

    /**
     * An ESP32's addresses follow one another: WiFi, its own network, Bluetooth, Ethernet. [first] is how far the WiFi one is
     * from [address]. Chips given fewer addresses mark their own network's as locally administered. Another maker's: itself only.
     */
    internal fun family(address: String, first: Int, maker: String?): Set<String> {
        val n = address.replace(":", "").takeIf { it.length == 12 }?.toLongOrNull(16) ?: return emptySet()
        if (maker?.contains("espressif", ignoreCase = true) != true) return setOf(text(n))
        return (first..first + 3).flatMap { listOf(n + it, (n + it) or (2L shl 40)) }.map(::text).toSet()
    }

    /** The chip's own USB port gives its WiFi address as the serial number; a serial adapter chip gives something else. */
    fun usbSerial(context: Context, serial: String?) {
        val s = serial?.trim()?.uppercase()?.takeIf { SERIAL.matches(it) } ?: return
        val all = Prefs.usbBoards(context)
        if (s !in all) Prefs.setUsbBoards(context, (listOf(s) + all).take(MAX_USB))
    }

    private fun text(n: Long) = "%012X".format(n).chunked(2).joinToString(":")
    private val SERIAL = Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}")
    private const val MAX_USB = 8
}
