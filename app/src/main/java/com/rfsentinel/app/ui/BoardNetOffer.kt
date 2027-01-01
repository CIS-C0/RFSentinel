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

    /** A phone heard this recently is sending now; a board quiet for this long isn't. */
    private const val PHONE_MS = 3 * 60_000L
    private const val LATE_MS = 5 * 60_000L
    private const val SILENT_MS = 30 * 60_000L

    fun missing(on: Boolean, relayOn: Boolean, grouped: Boolean) = on && !relayOn && grouped

    /** [missing], and no board linked right now: what it hears isn't reaching this phone. */
    fun wanted(a: Activity) = missing(LinkStore.boardNetOn(a), LinkStore.mqttOn(a), LinkStore.hasGroup(a)) && SentinelBoard.links.none { it.linkedId != null }

    /** The cards of the boards on their own: whether what each hears gets here, or why not. Empty: no such board. */
    fun apart(a: Activity): List<String> {
        if (!LinkStore.boardNetOn(a) || !LinkStore.mqttOn(a) || !LinkStore.hasGroup(a)) return emptyList()
        val here = SentinelBoard.links.mapNotNull { it.linkedId }
        val members = LinkStore.members(a)
        val all = members.map { it.id }.filter { BoardControl.isBoard(a, it) }
        val shown = shownIds(a, all, here)
        val now = System.currentTimeMillis()
        val phone = members.filter { it.id !in all }.mapNotNull { m -> PhoneLink.lastHeardNet[m.id]?.let { m.name to now - it } }.minByOrNull { it.second }
        fun text(id: Long?) = apartText(Prefs.boardAlone(a), MqttRelay.ready, id?.let { PhoneLink.lastHeardNet[it] }?.let { now - it },
            LinkStore.boardNetEvery(a), BoardNet.trouble(LinkStore.boardNetWord(a)), members.firstOrNull { it.id == id }?.name?.takeIf { all.size > 1 }, phone)
        return shown.map(::text).ifEmpty { if (here.isEmpty()) listOf(text(null)) else emptyList() }
    }

    private fun shownIds(a: Activity, all: List<Long>, here: List<Long>) =
        apartIds(Prefs.boards(a).mapNotNull { LinkStore.ownBoard(a, it.address) }, all, here, PhoneLink.lastHeardNet)

    /** Who else's data comes in through the relay: the group's other phones and boards, without those that have a card or a link here. Null: nobody lately. */
    fun sources(a: Activity): String? {
        if (!LinkStore.mqttOn(a) || !LinkStore.hasGroup(a)) return null
        val here = SentinelBoard.links.mapNotNull { it.linkedId }
        val members = LinkStore.members(a)
        val cards = if (LinkStore.boardNetOn(a)) shownIds(a, members.map { it.id }.filter { BoardControl.isBoard(a, it) }, here) else emptyList()
        val not = (here + cards + PhoneLink.linked.map { it.id }).toSet()
        val now = System.currentTimeMillis()
        return sourcesText(members.filter { it.id !in not }.mapNotNull { m -> PhoneLink.lastHeardNet[m.id]?.let { m.name to now - it } })
    }

    /** [heard]: each one's name and how long ago. */
    fun sourcesText(heard: List<Pair<String, Long>>): String? {
        val on = heard.filter { it.second < SILENT_MS }.sortedBy { it.second }.ifEmpty { return null }
        return "From the internet: " + on.take(3).joinToString(" · ") { (name, ago) -> "$name " + if (ago < 60_000) "just now" else "${ago / 60_000} min ago" } +
            if (on.size > 3) " · ${on.size - 3} more" else ""
    }

    /**
     * Which boards get a card, each with its own time: this phone's [own], or with none known (USB only) those of the group
     * [heard] last. Not the ones linked [here]; with one linked, another only if it was heard, or a spare in a drawer would show.
     */
    fun apartIds(own: List<Long>, all: List<Long>, here: List<Long>, heard: Map<Long, Long>): List<Long> =
        own.ifEmpty { all.filter { it in heard }.sortedByDescending { heard[it] }.take(3) }
            .filter { it !in here && (here.isEmpty() || it in heard) }

    /**
     * [agoMs]: since a board was last heard through the relay, null when never; [everyS]: how often it sends; [trouble]: why its last try failed; [name]: when there are several;
     * [phone]: the group's phone heard last through the relay, and how long ago. A board linked to a phone goes quiet: that phone sends what it hears. */
    fun apartText(alone: Boolean, relayReady: Boolean, agoMs: Long?, everyS: Int, trouble: String? = null, name: String? = null, phone: Pair<String, Long>? = null): String = "${name ?: "RFS-32 board"}: " + when {
        !alone -> "it sends nothing by itself, Keep watching without the phone is off"
        !relayReady -> "waiting for this phone's internet relay to connect"
        phone != null && phone.second < PHONE_MS && (agoMs == null || agoMs > maxOf(LATE_MS, everyS * 2_000L)) ->
            (when { // amber when late: whether the board is linked to that phone isn't known here
                agoMs == null -> "waiting for its first send by itself"
                agoMs > maxOf(SILENT_MS, everyS * 3_000L) -> "waiting, nothing from it by itself for ${Answer.time(agoMs)}"
                else -> "last sent by itself ${Answer.time(agoMs)} ago"
            }) + ". ${phone.first} is sending: if the board is connected to it, what it hears comes through there"
        agoMs == null && trouble != null -> "last WiFi try, ${trouble.substringBefore(". ")}"
        agoMs == null -> "waiting for its first send over WiFi, it can take ${maxOf(1, (everyS + 59) / 60)} min or more"
        agoMs < 60_000 -> "on its own, heard over the internet just now"
        agoMs > maxOf(SILENT_MS, everyS * 3_000L) -> "waiting, nothing from it over the internet for ${Answer.time(agoMs)}. While a phone is connected to it, that phone sends for it"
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
