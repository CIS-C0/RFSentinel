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

    /** The setup, or null when a field doesn't fit what the board takes. */
    fun setup(wifi: String, wifiPassword: String, broker: MqttRelay.Broker, user: String, password: String, topic: ByteArray): ByteArray? {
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
        return out.toByteArray()
    }

    /** What Settings want on the board now. */
    fun wanted(c: Context): ByteArray {
        if (!LinkStore.boardNetOn(c)) return OFF
        val key = LinkStore.groupKey(c) ?: return OFF
        val broker = MqttRelay.parse(LinkStore.mqttBroker(c)) ?: return OFF
        return setup(LinkStore.boardWifi(c), LinkStore.boardWifiPassword(c), broker, LinkStore.mqttUser(c),
            LinkStore.mqttPassword(c).orEmpty(), MqttRelay.topicBytes(key)) ?: OFF
    }

    fun command(setup: ByteArray) = byteArrayOf(CMD_NET.toByte()) + setup

    /** One network the board could join, from the phone's own scan. */
    class Seen(val name: String, val freq: Int, val rssi: Int, val capabilities: String)

    /** What the board can join of [seen], strongest first, each name once: 2.4 GHz, and not a company network with a username. */
    fun choices(seen: List<Seen>): List<String> = seen
        .filter { it.freq in 2400..2500 && it.name.isNotBlank() && it.name.toByteArray().size <= 32 && "EAP" !in it.capabilities.replace("EAPOL", "") }
        .sortedByDescending { it.rssi }.map { it.name }.distinct()

    /** The board's own word on its last try ("netst" of its details). */
    fun stateText(word: String?): String = when (word) {
        "wait" -> "nothing sent yet"
        "ok" -> "last send worked"
        "nonet" -> "didn't find that WiFi: check its name, that it has 2.4 GHz, and that the board is close enough"
        "badpass" -> "found the WiFi, but its password was refused"
        "noip" -> "joined the WiFi, but got no address from the router"
        "nowifi" -> "couldn't join the WiFi: check its name and password (2.4 GHz only)"
        "nobroker" -> "joined the WiFi, couldn't reach the broker: likely a sign-in page on that network, or a wrong broker address"
        "refused" -> "the broker refused the username or password"
        "busy" -> "waiting: the board's own WiFi or Paxcounter is on"
        "nomemory" -> "not enough memory on this board"
        else -> ""
    }
}
