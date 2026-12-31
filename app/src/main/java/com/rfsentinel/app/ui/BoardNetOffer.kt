package com.rfsentinel.app.ui

import android.app.Activity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.rfsentinel.app.esp.BoardNet
import com.rfsentinel.app.esp.SentinelBoard
import com.rfsentinel.app.link.BoardControl
import com.rfsentinel.app.link.LinkStore
import com.rfsentinel.app.link.MqttRelay
import com.rfsentinel.app.link.PhoneLink
import com.rfsentinel.app.service.ScanForegroundService
import com.rfsentinel.app.util.Prefs

/** The board sends over WiFi to the broker, but this phone's own internet relay is off: it would never see any of it. */
object BoardNetOffer {
    const val STATUS = "RFS-32 board: it sends over WiFi, but this phone's internet relay is off"

    fun missing(on: Boolean, relayOn: Boolean, grouped: Boolean) = on && !relayOn && grouped

    /** [missing], and no board linked right now: what it hears isn't reaching this phone. */
    fun wanted(a: Activity) = missing(LinkStore.boardNetOn(a), LinkStore.mqttOn(a), LinkStore.hasGroup(a)) && SentinelBoard.links.none { it.linkedId != null }

    /** The board's card while it is on its own: whether what it hears gets here, or why not. Null: no such board, or it's linked. */
    fun apart(a: Activity): String? {
        if (!LinkStore.boardNetOn(a) || !LinkStore.mqttOn(a) || !LinkStore.hasGroup(a) || SentinelBoard.links.any { it.linkedId != null }) return null
        val last = lastOf(Prefs.boards(a).mapNotNull { LinkStore.ownBoard(a, it.address) },
            LinkStore.members(a).map { it.id }.filter { BoardControl.isBoard(a, it) }, PhoneLink.lastHeardNet)
        return apartText(Prefs.boardAlone(a), MqttRelay.ready, last?.let { System.currentTimeMillis() - it }, LinkStore.boardNetEvery(a), BoardNet.trouble(LinkStore.boardNetWord(a)))
    }

    /** When this phone's [own] boards were last heard: the silent one counts, not another phone's board. None known: the latest of [all]. */
    fun lastOf(own: List<Long>, all: List<Long>, heard: Map<Long, Long>): Long? =
        if (own.isEmpty()) all.mapNotNull { heard[it] }.maxOrNull() else own.minOf { heard[it] ?: 0L }.takeIf { it > 0 }

    /** [agoMs]: since a board was last heard through the relay, null when never; [everyS]: how often it sends; [trouble]: why its last try failed. */
    fun apartText(alone: Boolean, relayReady: Boolean, agoMs: Long?, everyS: Int, trouble: String? = null): String = "RFS-32 board: " + when {
        !alone -> "it sends nothing by itself, Keep watching without the phone is off"
        !relayReady -> "waiting for this phone's internet relay to connect"
        agoMs == null && trouble != null -> "last WiFi try, ${trouble.substringBefore(". ")}"
        agoMs == null -> "waiting for its first send over WiFi, it can take ${maxOf(1, (everyS + 59) / 60)} min or more"
        agoMs < 60_000 -> "on its own, heard over the internet just now"
        else -> "on its own, heard over the internet ${agoMs / 60_000} min ago"
    }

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
