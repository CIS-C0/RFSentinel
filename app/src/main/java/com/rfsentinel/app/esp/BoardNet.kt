package com.rfsentinel.app.esp

import android.content.Context
import com.rfsentinel.app.link.LinkStore
import com.rfsentinel.app.link.MqttRelay
import java.io.ByteArrayOutputStream

/**
 * The RFS-32 board (0.5.0 and later) joins the user's WiFi for a moment, sends what it heard to the group's MQTT broker and
 * leaves again: the setup the phone gives it. Off until turned on. The packets are the sealed ones it sends over LoRa; the
 * network and the broker see the board's IP address.
 */
object BoardNet {
    private const val CMD_NET = 0x08
    val OFF = byteArrayOf(1, 0)

    /** How often it may send, in seconds: what the slider offers. A board before 0.5.4 stays at the last one. */
    val EVERY_S = listOf(10, 30, 60, 120, 300)

    /** The setup, or null when a field doesn't fit what the board takes. */
    fun setup(wifi: String, wifiPassword: String, broker: MqttRelay.Broker, user: String, password: String, topic: ByteArray,
              everyS: Int = EVERY_S.last()): ByteArray? {
        val out = ByteArrayOutputStream()
        fun text(s: String, max: Int): Boolean { val b = s.toByteArray(); if (b.size > max) return false; out.write(b.size); out.write(b); return true }
        out.write(1); out.write(1)
        if (wifi.isEmpty() || broker.port !in 1..65535 || topic.size != 8) return null
        if (!text(wifi, 32) || !text(wifiPassword, 63)) return null
        out.write(if (broker.tls) 1 else 0)
        if (!text(broker.host, 64)) return null
        out.write(broker.port and 0xff); out.write(broker.port shr 8)
        if (!text(user, 64) || !text(password, 64)) return null
        out.write(topic)
        if (everyS != EVERY_S.last()) out.write((everyS / 10).coerceIn(1, 255)) // older firmware doesn't look past the topic
        return out.toByteArray()
    }

    /** What Settings want on the board now. */
    fun wanted(c: Context): ByteArray {
        if (!LinkStore.boardNetOn(c)) return OFF
        val key = LinkStore.groupKey(c) ?: return OFF
        val broker = MqttRelay.parse(LinkStore.mqttBroker(c)) ?: return OFF
        return setup(LinkStore.boardWifi(c), LinkStore.boardWifiPassword(c), broker, LinkStore.mqttUser(c),
            LinkStore.mqttPassword(c).orEmpty(), MqttRelay.topicBytes(key), LinkStore.boardNetEvery(c)) ?: OFF
    }

    /** The WiFi address a router shows for the board: two below its Bluetooth one ([bluetooth]), as Espressif numbers its chips. */
    fun routerMac(bluetooth: String): String? {
        val last = bluetooth.takeLast(2).toIntOrNull(16)?.takeIf { bluetooth.length == 17 } ?: return null
        return bluetooth.dropLast(2).uppercase() + "%02X".format((last - 2) and 0xff)
    }

    fun command(setup: ByteArray) = byteArrayOf(CMD_NET.toByte()) + setup

    /** One network the board could join, from the phone's scan or the board's own ears. */
    class Seen(val name: String, val freq: Int, val rssi: Int, val capabilities: String)

    /** What the board can join of [seen], strongest first, each name once: 2.4 GHz, and not a company network with a username. */
    fun choices(seen: List<Seen>): List<String> = seen
        .filter { it.freq in 2400..2500 && it.name.isNotBlank() && it.name.toByteArray().size <= 32 && "EAP" !in it.capabilities.replace("EAPOL", "") }
        .sortedByDescending { it.rssi }.map { it.name }.distinct()

    /** The network of [names] that [typed] most likely means: the same but for capitals, spaces and signs. Null when it's there as typed. */
    fun meant(typed: String, names: List<String>): String? {
        fun key(s: String) = s.filter { it.isLetterOrDigit() }.lowercase()
        return if (typed in names || key(typed).isEmpty()) null else names.firstOrNull { key(it) == key(typed) }
    }

    /** The board's own word on its last try ("netst" of its details). */
    fun stateText(word: String?): String = when (word) {
        "wait" -> "nothing sent yet"
        "ok" -> "last send worked"
        "open" -> "online, nothing sent since"
        "portal" -> "that WiFi asks to sign in first"
        "noweb" -> "joined the WiFi, but nothing on the internet answered"
        "nonet" -> "didn't find that WiFi. In Sentinel Link, Board sends over your WiFi, choose it from the networks nearby: the board only sees 2.4 GHz. If it has no password, leave that empty"
        "badpass" -> "found the WiFi, but its password was refused"
        "noip" -> "joined the WiFi, but got no address from the router"
        "nowifi" -> "couldn't join the WiFi: check its name and password (2.4 GHz only)"
        "nobroker" -> "joined the WiFi, couldn't reach the broker: likely a sign-in page on that network, or a wrong broker address"
        "refused" -> "the broker refused the username or password"
        "busy" -> "waiting: the board's own WiFi or Paxcounter is on"
        "nomemory" -> "not enough free memory on this board. Without extra memory, as on a Heltec V3, it needs a broker that takes connections without TLS: what it sends stays encrypted for your group"
        "noflash" -> "its flash memory can't be written: restart it, or install its firmware again"
        else -> ""
    }

    /** [word] in words when it's a failure the user can do something about, else null. */
    fun trouble(word: String?) = stateText(word).takeIf { it.isNotEmpty() && word !in setOf("wait", "ok", "open", "busy") }

    /** Under the phone's own relay status, which says nothing of the board's: how its last send went. "" when it has nothing to say. */
    fun line(on: Boolean, word: String?) = stateText(word).takeIf { on && it.isNotEmpty() }?.let { "\nBoard, last time on its own: $it" }.orEmpty()

    fun online(word: String?) = word == "open" || word == "ok"

    const val ASKING = "The board joins the WiFi for a moment to check it: up to a minute."

    /** The address the network gave for its sign-in page, when it is one a browser may open. It comes from a stranger. */
    fun signInPage(link: String?): String? {
        val url = link.orEmpty().trim().replace("&amp;", "&")
        val host = host(url)
        return url.takeIf { url.length <= 512 && url.all { it in '!'..'~' } && host.isNotEmpty() && '\\' !in url && host.all { it.isLetterOrDigit() || it in ".-:[]" } }
    }

    /** What stands between "https://" and the page: all of it, so nothing can pose as another site. "" when it's no web address. */
    fun host(url: String): String =
        if (Regex("^https?://", RegexOption.IGNORE_CASE).find(url) == null) "" else url.substringAfter("://").takeWhile { it !in "/?#\\" }

    /** What the sign-in window says once the board looked: [word] its answer (null: none came), [page] from [signInPage]. */
    fun signInText(word: String?, page: String?, opened: Boolean): String = when {
        online(word) -> "The board is online. It sends by itself when no phone is near."
        page != null -> (if (opened) "The network still asks the board to sign in. Finish on the page, or wait a minute and check again.\n\n" else "") +
            "The page is on ${host(page)}. It comes from this WiFi, not from RF Sentinel: check that name before you type a password. " +
            "The board never sees what you type." +
            (if (page.startsWith("https", ignoreCase = true)) "" else " This page isn't encrypted: others on the WiFi could read it.") +
            "\n\nIf it doesn't load, connect this phone to the same WiFi first."
        word == null -> "The board didn't answer. Keep it close and on, then check again. This needs firmware 0.5.2 or newer."
        word == "portal" -> "This WiFi asks to sign in, but gave no address for its page, so it can't be opened from here. Another WiFi or your phone's hotspot works."
        else -> "The board: ${stateText(word)}."
    }
}
