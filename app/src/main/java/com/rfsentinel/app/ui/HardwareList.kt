package com.rfsentinel.app.ui

import android.content.Intent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.text.bold
import androidx.core.text.buildSpannedString
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.rfsentinel.app.esp.EspBoards
import com.rfsentinel.app.esp.MeshBle
import com.rfsentinel.app.esp.OuiSpyBle
import com.rfsentinel.app.esp.RadarDetector
import com.rfsentinel.app.link.PhoneLink
import com.rfsentinel.app.sdr.SdrRadio
import com.rfsentinel.app.settings.SettingsActivity
import com.rfsentinel.app.usb.UsbBluetooth
import com.rfsentinel.app.usb.UsbWifi

/** Tools › Hardware: what the app works with and how each is doing, picked from a list; a tap opens where it's set up. */
object HardwareList {
    /** [status]: what it says now, blank when it isn't there; [hint]: what it adds or how to connect it. */
    class Item(val name: String, val hint: String, val status: String, val section: String?)

    internal fun items() = listOf(
        Item("USB WiFi adapter", "Hears farther, and devices on a network. Plug it in while scanning", UsbWifi.status, SettingsActivity.SECTION_USB_WIFI),
        Item("USB Bluetooth adapter", "Hears body cameras and trackers farther. Plug it in while scanning", UsbBluetooth.status, SettingsActivity.SECTION_USB_BT),
        Item("RTL-SDR or HackRF", "Two-way radios, aircraft and pagers. Plug it in while scanning", SdrRadio.status, SettingsActivity.SECTION_RADIO),
        Item("RFS-32, Meshtastic or MeshCore board", "A receiver of its own that can also link phones far apart", MeshBle.status, SettingsActivity.SECTION_BOARDS),
        Item("ESP32 board with OUI-SPY or similar", "A small extra receiver, on USB or over Bluetooth",
            listOf(OuiSpyBle.status, EspBoards.status).filter { it.isNotBlank() }.joinToString("\n"), SettingsActivity.SECTION_OUISPY),
        Item("Radar detector", "Valentine One, Uniden R4, R8 or R9w, Radenso DS1, older Cobra iRadar: its alerts in the app and the car", RadarDetector.status, SettingsActivity.SECTION_V1),
        Item("Uniden scanner", "The police, fire and EMS calls it receives, by USB or WiFi", com.rfsentinel.app.sdr.Uniden.status, SettingsActivity.SECTION_SCANNER),
        Item("Wear OS watch", "What is flagged on your wrist, with a vibration for alerts", com.rfsentinel.app.link.WatchLink.status, SettingsActivity.SECTION_WATCH),
        Item("Another phone with RF Sentinel", "Share what each phone hears with Sentinel Link", PhoneLink.status, null)
    )

    fun show(activity: AppCompatActivity) {
        // What's connected first: that's what you came to check.
        val items = items().sortedBy { it.status.isBlank() }
        MaterialAlertDialogBuilder(activity)
            .setTitle("What do you want to connect?")
            .setItems(items.map { i -> buildSpannedString {
                bold { append(i.name) }
                append("\n" + (i.status.ifBlank { null }?.let { "● " + HardwareHelp.words(it) } ?: i.hint))
            } }.toTypedArray<CharSequence>()) { _, n ->
                val i = items[n]
                activity.startActivity(if (i.section == null) Intent(activity, SentinelLinkActivity::class.java)
                    else Intent(activity, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SECTION, i.section))
            }
            .setNegativeButton("Close", null)
            .show()
    }
}
