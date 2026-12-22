package com.rfsentinel.app.ui

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Menu › Help: the questions new users ask, answered on the phone, with the full guide and the Discord one tap further. */
object HelpDialog {

    private const val GUIDE = "https://cis-c0.github.io/RFSentinel/qa.html"
    private const val BUY = "https://cis-c0.github.io/RFSentinel/hardware.html#buy"

    /** Question to answer, the most asked first. */
    internal val QUESTIONS = listOf(
        "What is all this in the list?" to
            "Everything your phone hears: neighbours' WiFi, phones, headphones, cars. That's normal, and none of it alerts.\n\n" +
            "Tap Flagged above the list to see only the matches: police gear, plate cameras, trackers, drones. " +
            "Tap a device to see what it is and why it matched.",
        "I passed a police car and got no alert" to
            "Often normal. Many cars and officers carry nothing that says so over Bluetooth or WiFi, and some change their address all the time.\n\n" +
            "• The phone alone hears a body camera at tens of metres, less through a car body.\n" +
            "• Android scans WiFi only every 30 s, so a car driving past can be missed. Settings › Scanning shows how to go faster.\n" +
            "• A weak match is listed but doesn't alert below your level: Settings › Alerts.\n" +
            "• Turn on your country: Settings › What to detect › Watchlist presets. Not listed? Global covers the common gear.\n" +
            "• In much of Europe police radios use TETRA, which needs an RTL-SDR.\n\n" +
            "No alert never means nobody is there.",
        "Do I need an antenna or other hardware?" to
            "No, the phone alone works. Hardware hears farther:\n\n" +
            "• USB WiFi adapter: the best first buy. Farther, faster, and it hears devices connected to a network.\n" +
            "• USB Bluetooth dongle: body cameras and trackers from farther away.\n" +
            "• RTL-SDR: police radios nearby, aircraft, pagers. A phone can't hear those at all.\n" +
            "• ESP32 board: a small extra receiver, on USB or over Bluetooth.\n\n" +
            "Where to buy lists the ones that work.",
        "My USB hardware does nothing" to
            "1. Start scanning, then plug it in and allow USB access when Android asks.\n" +
            "2. Read the hardware's line above the list: it says what is missing.\n" +
            "3. A splitter cable has two plugs: the one marked USB goes in the phone. The one with a lightning bolt only charges.\n" +
            "4. On some phones OTG has its own switch in Android's settings, and it turns itself off after a while.\n" +
            "5. It keeps dropping out? Usually power: use a powered hub or an OTG cable with power delivery, and plug the power in first.\n" +
            "6. An ESP32 with OUI-Spy on USB sends only its own matches, so 0 can be right. Over Bluetooth, " +
            "Settings › External hardware can relay everything it hears.\n\n" +
            "Wired Android Auto uses the phone's only USB port: use it wirelessly with USB hardware.\n\n" +
            "Still nothing? Export the hardware log in Settings › External hardware.",
        "It keeps alerting on something harmless" to
            "Long-press it in the list:\n\n" +
            "• Whitelist: this one device, for good.\n" +
            "• Ignore all like this: every device with the same match, such as a store's printers or your internet provider's routers.\n" +
            "• False alert: saves it and mutes this one device only.\n\n" +
            "A whole kind can be turned off in Settings › What to detect.",
        "My own device isn't in the list" to
            "A Bluetooth device connected to a phone, like a watch, earbuds or a Meshtastic node, usually stops announcing itself. " +
            "Disconnect it and it shows up.\n\nPhones and laptops on a WiFi network only show with a USB WiFi adapter.",
        "Is anything I scan uploaded?" to
            "Not on its own. Scans, history and positions stay on this phone. WiGLE is only searched, never sent your scans, and " +
            "Sentinel Link shares with your other phones only once you set it up.\n\n" +
            "Maps, routes, camera lists and the online sources you turn on do contact their servers."
    )

    fun show(a: AppCompatActivity) {
        MaterialAlertDialogBuilder(a)
            .setTitle("Help")
            .setItems(QUESTIONS.map { it.first }.toTypedArray()) { _, i -> answer(a, i) }
            .setPositiveButton("Full guide") { _, _ -> open(a, GUIDE) }
            .setNeutralButton("Ask on Discord") { _, _ -> open(a, AboutDialog.DISCORD) }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun answer(a: AppCompatActivity, i: Int) {
        val (question, text) = QUESTIONS[i]
        MaterialAlertDialogBuilder(a)
            .setTitle(question)
            .setMessage(text)
            .setPositiveButton("OK", null)
            .setNegativeButton("Back") { _, _ -> show(a) }
            .apply { if ("Where to buy" in text) setNeutralButton("Where to buy") { _, _ -> open(a, BUY) } }
            .show()
    }

    private fun open(a: AppCompatActivity, url: String) {
        runCatching { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            .onFailure { Toast.makeText(a, url, Toast.LENGTH_LONG).show() }
    }
}
