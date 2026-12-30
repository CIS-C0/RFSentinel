package com.rfsentinel.app.ui

import android.app.Activity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.rfsentinel.app.esp.SentinelBoard
import com.rfsentinel.app.link.LinkStore
import com.rfsentinel.app.service.ScanForegroundService

/** The board sends over WiFi to the broker, but this phone's own internet relay is off: it would never see any of it. */
object BoardNetOffer {
    const val STATUS = "RFS-32 board: it sends over WiFi, but this phone's internet relay is off"

    fun missing(on: Boolean, relayOn: Boolean, grouped: Boolean) = on && !relayOn && grouped

    /** [missing], and no board linked right now: what it hears isn't reaching this phone. */
    fun wanted(a: Activity) = missing(LinkStore.boardNetOn(a), LinkStore.mqttOn(a), LinkStore.hasGroup(a)) && SentinelBoard.links.none { it.linkedId != null }

    /** Asks first: the broker sees the phone's IP address. */
    fun show(a: Activity, done: () -> Unit) {
        MaterialAlertDialogBuilder(a)
            .setTitle("Get it on this phone too?")
            .setMessage("What the board sends over WiFi comes through the internet relay, and it's off on this phone: away from the board, " +
                "nothing it hears shows up here.\n\nTurning it on connects this phone to the same broker while you scan. The broker sees the phone's IP address; " +
                "the packets are encrypted.")
            .setPositiveButton("Turn on") { _, _ ->
                if (LinkStore.mqttBroker(a).isBlank()) LinkStore.setMqttBroker(a, LinkStore.MQTT_DEFAULT_BROKER)
                LinkStore.setMqttOn(a, true)
                ScanForegroundService.refreshLink(a)
                done()
            }
            .setNegativeButton("Not now", null)
            .show()
    }
}
