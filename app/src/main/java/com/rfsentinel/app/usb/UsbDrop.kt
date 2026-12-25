package com.rfsentinel.app.usb

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.BatteryManager
import android.os.SystemClock

/**
 * Why an adapter went away, as far as a phone can tell: Android reporting it off USB is the plug, cable, hub, power or
 * the OTG switch (no app can drop it); an adapter still listed that stops answering is its chip or driver. Hubs are
 * hidden from apps, so "everything left at once" is the only sign of one.
 */
object UsbDrop {
    private const val BACK_MS = 10_000L
    /** Classic "driver CD" adapters: WiFi chip makers whose stick shows up as a disk. */
    private val WIFI_MAKERS = setOf(0x0bda, 0x0e8d, 0x148f, 0x2357, 0x0cf3)
    /** USB devices seen at the last look, to tell one unplugged from all of them going. */
    @Volatile var seen = 0
    private val gone = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun cause(before: Int, after: Int): String = when {
        before > 1 && after == 0 -> "every USB device went at once: the hub, cable, power, or the phone switched OTG off"
        after > 0 -> "other USB devices stayed: check this adapter's plug and cable, or it got too little power"
        else -> "the phone lost it on USB: cable, hub, power, or OTG switched off"
    }

    fun storageMode(vendorId: Int, classes: List<Int>) =
        vendorId in WIFI_MAKERS && classes.isNotEmpty() && classes.all { it == android.hardware.usb.UsbConstants.USB_CLASS_MASS_STORAGE }

    private fun id(d: UsbDevice) = "%04x:%04x".format(d.vendorId, d.productId)

    fun left(d: UsbDevice, now: Long = SystemClock.elapsedRealtime()) { gone[id(d)] = now }

    /** A line for the log when [d] is back just after it went (null otherwise): a hand takes longer than a power dip. */
    fun back(d: UsbDevice, now: Long = SystemClock.elapsedRealtime()): String? {
        val away = now - (gone.remove(id(d)) ?: return null)
        return if (away in 0..BACK_MS) "${id(d)} is back after ${away / 1000} s: it lost power for a moment, or the plug is loose" else null
    }

    fun count(context: Context) = runCatching { context.getSystemService(UsbManager::class.java).deviceList.size }.getOrDefault(0)

    /** For the log line of a drop. */
    fun phoneState(context: Context): String {
        val battery = runCatching { context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        val charging = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        return "phone " + (if (charging) "charging" else "on battery") + ", Android Auto " + (if (com.rfsentinel.app.car.CarState.connected) "connected" else "not connected")
    }
}
