package com.rfsentinel.app.link

import java.io.ByteArrayOutputStream

/**
 * The few messages of the Meshtastic phone API (ToRadio / FromRadio protobufs) Sentinel Link uses, written by hand
 * with the field numbers of meshtastic/protobufs (mesh.proto, channel.proto, admin.proto, config.proto), so the
 * official firmware needs nothing added. Unknown fields are skipped, as protobuf readers do.
 */
object MeshProto {
    /** Meshtastic's port for apps' own data: RF Sentinel's messages, which other apps leave alone. */
    const val PORT_PRIVATE_APP = 256
    const val PORT_ADMIN_APP = 6
    const val BROADCAST = 0xFFFFFFFFL
    /** want_config_id asking for the node's config and channels without its node list (much shorter). */
    const val CONFIG_ONLY = 69420
    /** want_config_id asking for the node list without the config. */
    const val NODES_ONLY = 69421
    const val PORT_POSITION_APP = 3
    const val PORT_NODEINFO_APP = 4
    const val PORT_TELEMETRY_APP = 67
    /** Largest payload of one packet (Constants.DATA_PAYLOAD_LEN). */
    const val MAX_PAYLOAD = 233
    const val PRIORITY_BACKGROUND = 10
    const val PRIORITY_DEFAULT = 64
    const val PRIORITY_RELIABLE = 70
    const val ROLE_DISABLED = 0
    const val ROLE_SECONDARY = 2

    // ------------------------------------------------------------------ to the node

    fun wantConfig(nonce: Int): ByteArray = W().apply { uint(3, nonce.toLong() and 0xFFFFFFFFL) }.bytes()

    /** Keeps the serial API open: the radio drops a client that's silent for 15 minutes. */
    fun heartbeat(): ByteArray = W().apply { bytes(7, ByteArray(0)) }.bytes()

    /** A MeshPacket for the node to send (ToRadio.packet). */
    fun packet(to: Long, channel: Int, port: Int, payload: ByteArray, id: Long, hopLimit: Int, priority: Int): ByteArray =
        W().apply {
            msg(1) {
                fixed32(2, to)
                uint(3, channel.toLong())
                msg(4) { uint(1, port.toLong()); bytes(2, payload) }
                fixed32(6, id)
                uint(9, hopLimit.toLong())
                uint(11, priority.toLong())
            }
        }.bytes()

    /** AdminMessage.set_channel: a secondary channel with this name and key, no MQTT. */
    fun setChannel(index: Int, name: String, psk: ByteArray): ByteArray = W().apply {
        msg(33) {
            uint(1, index.toLong())
            msg(2) { bytes(2, psk); string(3, name) }
            uint(3, ROLE_SECONDARY.toLong())
        }
    }.bytes()

    /** AdminMessage.set_channel that empties slot [index]. */
    fun clearChannel(index: Int): ByteArray = W().apply { msg(33) { uint(1, index.toLong()); msg(2) {} } }.bytes()

    /** LoRaConfig.modem_preset, by the names the Meshtastic app shows. */
    private val PRESETS = listOf("LongFast", "LongSlow", "VeryLongSlow", "MediumSlow", "MediumFast", "ShortSlow", "ShortFast", "LongModerate", "ShortTurbo", "LongTurbo")
    /** "US, LongFast": what two nodes must have in common to hear each other. */
    fun radioName(lora: From.Lora): String = (REGIONS[lora.region]?.substringBefore(" (") ?: "region ${lora.region}") + ", " +
        if (lora.usePreset) PRESETS.getOrElse(lora.preset) { "preset ${lora.preset}" } else "custom preset"

    /**
     * AdminMessage.set_module_config with ModuleConfig.external_notification: the node's own settings as read
     * ([From.ExtNotif]), only "enabled" changed. Every field is a varint; zeros are proto3 defaults, left out.
     */
    fun setExtNotif(fields: Map<Int, Long>, enabled: Boolean): ByteArray = W().apply {
        msg(35) {
            msg(3) {
                (fields + (EXTNOTIF_ENABLED to if (enabled) 1L else 0L)).toSortedMap()
                    .forEach { (f, v) -> if (v != 0L) uint(f, v) }
            }
        }
    }.bytes()

    /**
     * AdminMessage.set_config with Config.lora: the node's LoRa settings exactly as read ([From.Lora.raw]), then the
     * region. A field sent twice takes its last value, so nothing else changes. The node saves it and restarts.
     */
    fun setRegion(loraRaw: ByteArray, region: Int): ByteArray = W().apply {
        msg(34) { msg(6) { raw(loraRaw); uint(LORA_REGION, region.toLong()) } }
    }.bytes()

    const val LORA_REGION = 7

    /**
     * Config.LoRaConfig.RegionCode, by value: the LoRa bands each region allows. Picked by the user (the law is theirs to
     * know); [regionFor] only suggests one.
     */
    val REGIONS = linkedMapOf(1 to "US (902-928 MHz)", 3 to "EU 868 MHz", 2 to "EU 433 MHz", 6 to "Australia / NZ 915 MHz",
        11 to "New Zealand 865 MHz", 22 to "Australia / NZ 433 MHz", 26 to "Brazil 902 MHz", 5 to "Japan", 7 to "Korea", 8 to "Taiwan",
        4 to "China", 10 to "India", 9 to "Russia", 15 to "Ukraine 868 MHz", 14 to "Ukraine 433 MHz", 12 to "Thailand",
        17 to "Malaysia 919 MHz", 16 to "Malaysia 433 MHz", 18 to "Singapore 923 MHz", 21 to "Philippines 915 MHz",
        20 to "Philippines 868 MHz", 19 to "Philippines 433 MHz", 24 to "Kazakhstan 863 MHz", 23 to "Kazakhstan 433 MHz",
        25 to "Nepal 865 MHz", 13 to "2.4 GHz (worldwide, LoRa 2.4 boards only)")

    /** A suggestion from a two-letter country code (the SIM's or the phone's), or null when there is no clear one. */
    fun regionFor(country: String?): Int? = when (country?.uppercase()) {
        null, "" -> null
        "US", "CA", "MX", "PR" -> 1
        "AU", "NZ" -> 6
        "BR" -> 26
        "JP" -> 5; "KR" -> 7; "TW" -> 8; "CN" -> 4; "IN" -> 10; "RU" -> 9; "UA" -> 15; "TH" -> 12
        "MY" -> 17; "SG" -> 18; "PH" -> 21; "KZ" -> 24; "NP" -> 25
        in EU_868 -> 3
        else -> null
    }

    private val EU_868 = setOf("AT", "BE", "BG", "HR", "CY", "CZ", "DK", "EE", "FI", "FR", "DE", "GR", "HU", "IE", "IT", "LV", "LT",
        "LU", "MT", "NL", "PL", "PT", "RO", "SK", "SI", "ES", "SE", "GB", "NO", "CH", "IS", "LI")

    /** ExternalNotificationConfig.enabled (module_config.proto). */
    const val EXTNOTIF_ENABLED = 1

    // ------------------------------------------------------------------ from the node

    sealed class From {
        data class MyInfo(val nodeNum: Long) : From()
        class ChannelInfo(val index: Int, val role: Int, val name: String, val psk: ByteArray) : From()
        /** LoRaConfig: hop limit (0 = the firmware's default), region (0 = not set: the radio stays off); [raw] as sent, to write back. */
        class Lora(val hopLimit: Int, val region: Int, val txEnabled: Boolean, val raw: ByteArray = ByteArray(0),
                   val usePreset: Boolean = true, val preset: Int = 0) : From()
        data class ConfigComplete(val id: Long) : From()
        /** [hops]: how many nodes passed it on (null when the sender's firmware doesn't say). */
        class Packet(val from: Long, val to: Long, val channel: Int, val port: Int, val payload: ByteArray, val rxRssi: Int, val viaMqtt: Boolean = false,
                     val snr: Float? = null, val hops: Int? = null) : From()
        /** An entry of the radio's node list. */
        class NodeInfo(val num: Long, val name: String, val position: Pair<Double, Double>?, val lastHeard: Long, val viaMqtt: Boolean,
                       val snr: Float? = null, val hops: Int? = null, val metrics: Metrics? = null) : From()
        data class Queue(val res: Int, val free: Int) : From()
        /** The external notification (buzzer, LED) settings, field to value; null when a field isn't a varint
         *  (a newer firmware's): then they can't be written back unchanged, so they're left alone. */
        class ExtNotif(val fields: Map<Int, Long>?) : From() {
            val enabled get() = fields?.get(EXTNOTIF_ENABLED)?.let { it != 0L } == true
        }
        object Rebooted : From()
        object Other : From()
    }

    fun readFromRadio(b: ByteArray): From {
        var out: From = From.Other
        val r = R(b)
        r.fields { f, w ->
            when {
                f == 2 && w == 2 -> { out = readPacket(r.bytes()); true }
                f == 3 && w == 2 -> { out = readMyInfo(r.bytes()); true }
                f == 4 && w == 2 -> { out = readNode(r.bytes()); true }
                f == 5 && w == 2 -> { out = readConfig(r.bytes()); true }
                f == 7 && w == 0 -> { out = From.ConfigComplete(r.varint() and 0xFFFFFFFFL); true }
                f == 8 && w == 0 -> { if (r.varint() != 0L) out = From.Rebooted; true }
                f == 9 && w == 2 -> { out = readModuleConfig(r.bytes()); true }
                f == 10 && w == 2 -> { out = readChannel(r.bytes()); true }
                f == 11 && w == 2 -> { out = readQueue(r.bytes()); true }
                else -> false
            }
        }
        return out
    }

    private fun readPacket(b: ByteArray): From {
        var from = 0L; var to = 0L; var channel = 0; var port = -1; var payload = ByteArray(0); var rssi = 0; var mqtt = false
        var snr: Float? = null; var hopLimit = 0; var hopStart = 0
        val r = R(b)
        r.fields { f, w ->
            when {
                f == 1 && w == 5 -> { from = r.fixed32(); true }
                f == 2 && w == 5 -> { to = r.fixed32(); true }
                f == 3 && w == 0 -> { channel = r.varint().toInt(); true }
                f == 4 && w == 2 -> {
                    val d = R(r.bytes())
                    d.fields { df, dw ->
                        when {
                            df == 1 && dw == 0 -> { port = d.varint().toInt(); true }
                            df == 2 && dw == 2 -> { payload = d.bytes(); true }
                            else -> false
                        }
                    }
                    true
                }
                f == 8 && w == 5 -> { snr = r.float(); true }
                f == 9 && w == 0 -> { hopLimit = r.varint().toInt(); true }
                f == 12 && w == 0 -> { rssi = r.varint().toInt(); true }
                f == 14 && w == 0 -> { mqtt = r.varint() != 0L; true }
                f == 15 && w == 0 -> { hopStart = r.varint().toInt(); true }
                else -> false
            }
        }
        val hops = (hopStart - hopLimit).takeIf { hopStart > 0 && it >= 0 }
        return From.Packet(from, to, channel, port, payload, rssi, mqtt, snr, hops)
    }

    private fun readNode(b: ByteArray): From {
        var num = 0L; var name = ""; var spot: Pair<Double, Double>? = null; var heard = 0L; var mqtt = false
        var snr: Float? = null; var hops: Int? = null; var metrics: Metrics? = null
        val r = R(b)
        r.fields { f, w ->
            when {
                f == 1 && w == 0 -> { num = r.varint() and 0xFFFFFFFFL; true }
                f == 2 && w == 2 -> { name = userName(r.bytes()); true }
                f == 3 && w == 2 -> { spot = position(r.bytes()); true }
                f == 4 && w == 5 -> { snr = r.float(); true }
                f == 5 && w == 5 -> { heard = r.fixed32(); true }
                f == 6 && w == 2 -> { metrics = deviceMetrics(r.bytes()); true }
                f == 8 && w == 0 -> { mqtt = r.varint() != 0L; true }
                f == 9 && w == 0 -> { hops = r.varint().toInt(); true }
                else -> false
            }
        }
        return From.NodeInfo(num, name, spot, heard, mqtt, snr, hops, metrics)
    }

    /**
     * What a node reports about itself (telemetry.proto). Battery 101 means it runs on outside power. Only the fields
     * it sent are set.
     */
    data class Metrics(
        val battery: Int? = null, val voltage: Float? = null, val channelUtil: Float? = null, val airUtilTx: Float? = null,
        val uptimeS: Long? = null, val temperatureC: Float? = null, val humidity: Float? = null, val pressureHpa: Float? = null,
    ) {
        /** These, updated with what [newer] has. */
        fun with(newer: Metrics) = Metrics(newer.battery ?: battery, newer.voltage ?: voltage, newer.channelUtil ?: channelUtil,
            newer.airUtilTx ?: airUtilTx, newer.uptimeS ?: uptimeS, newer.temperatureC ?: temperatureC, newer.humidity ?: humidity,
            newer.pressureHpa ?: pressureHpa)
    }

    /** DeviceMetrics: battery, voltage, channel use, its own air time, uptime. */
    fun deviceMetrics(b: ByteArray): Metrics {
        var m = Metrics()
        val r = R(b)
        r.fields { f, w ->
            when {
                f == 1 && w == 0 -> { m = m.copy(battery = r.varint().toInt()); true }
                f == 2 && w == 5 -> { m = m.copy(voltage = r.float()); true }
                f == 3 && w == 5 -> { m = m.copy(channelUtil = r.float()); true }
                f == 4 && w == 5 -> { m = m.copy(airUtilTx = r.float()); true }
                f == 5 && w == 0 -> { m = m.copy(uptimeS = r.varint() and 0xFFFFFFFFL); true }
                else -> false
            }
        }
        return m
    }

    /** A TELEMETRY_APP payload: device metrics and / or environment metrics (temperature, humidity, pressure). */
    fun telemetry(b: ByteArray): Metrics {
        var m = Metrics()
        val r = R(b)
        r.fields { f, w ->
            when {
                f == 2 && w == 2 -> { m = m.with(deviceMetrics(r.bytes())); true }
                f == 3 && w == 2 -> {
                    val e = R(r.bytes())
                    e.fields { ef, ew ->
                        when {
                            ef == 1 && ew == 5 -> { m = m.copy(temperatureC = e.float()); true }
                            ef == 2 && ew == 5 -> { m = m.copy(humidity = e.float()); true }
                            ef == 3 && ew == 5 -> { m = m.copy(pressureHpa = e.float()); true }
                            else -> false
                        }
                    }
                    true
                }
                else -> false
            }
        }
        return m
    }

    /** A User message's long name, or its short name. */
    fun userName(b: ByteArray): String {
        var long = ""; var short = ""
        val r = R(b)
        r.fields { f, w ->
            when {
                f == 2 && w == 2 -> { long = String(r.bytes(), Charsets.UTF_8); true }
                f == 3 && w == 2 -> { short = String(r.bytes(), Charsets.UTF_8); true }
                else -> false
            }
        }
        return cleanName(long.ifEmpty { short })
    }

    /** Node names come off the air: no control characters, and no longer than the firmware allows. */
    fun cleanName(s: String) = s.filter { !it.isISOControl() }.take(40)

    /** A position off the air, or null when there is no fix or it isn't a place on Earth (the map would refuse it). */
    fun spot(lat: Double, lon: Double): Pair<Double, Double>? =
        if ((lat == 0.0 && lon == 0.0) || lat !in -90.0..90.0 || lon !in -180.0..180.0) null else lat to lon

    /** A Position message as latitude to longitude, or null without a fix. */
    fun position(b: ByteArray): Pair<Double, Double>? {
        var lat = 0; var lon = 0
        val r = R(b)
        r.fields { f, w ->
            when {
                f == 1 && w == 5 -> { lat = r.fixed32().toInt(); true }
                f == 2 && w == 5 -> { lon = r.fixed32().toInt(); true }
                else -> false
            }
        }
        return spot(lat / 1e7, lon / 1e7)
    }

    private fun readMyInfo(b: ByteArray): From {
        var num = 0L
        val r = R(b)
        r.fields { f, w -> if (f == 1 && w == 0) { num = r.varint() and 0xFFFFFFFFL; true } else false }
        return From.MyInfo(num)
    }

    /** ModuleConfig: only external_notification (3) is read. */
    internal fun readModuleConfig(b: ByteArray): From {
        var out: From = From.Other
        val r = R(b)
        r.fields { f, w ->
            if (f == 3 && w == 2) {
                val e = R(r.bytes())
                val fields = HashMap<Int, Long>()
                var plain = true
                e.fields { ef, ew -> if (ew == 0) { fields[ef] = e.varint(); true } else { plain = false; false } }
                out = From.ExtNotif(if (plain) fields else null)
                true
            } else false
        }
        return out
    }

    private fun readConfig(b: ByteArray): From {
        var out: From = From.Other
        val r = R(b)
        r.fields { f, w ->
            if (f == 6 && w == 2) {
                var hop = 0; var region = 0; var tx = false; var use = false; var preset = 0
                val raw = r.bytes()
                val l = R(raw)
                l.fields { lf, lw ->
                    when {
                        lf == 1 && lw == 0 -> { use = l.varint() != 0L; true }
                        lf == 2 && lw == 0 -> { preset = l.varint().toInt(); true }
                        lf == 7 && lw == 0 -> { region = l.varint().toInt(); true }
                        lf == 8 && lw == 0 -> { hop = l.varint().toInt(); true }
                        lf == 9 && lw == 0 -> { tx = l.varint() != 0L; true }
                        else -> false
                    }
                }
                out = From.Lora(hop, region, tx, raw, use, preset)
                true
            } else false
        }
        return out
    }

    private fun readChannel(b: ByteArray): From {
        var index = 0; var role = 0; var name = ""; var psk = ByteArray(0)
        val r = R(b)
        r.fields { f, w ->
            when {
                f == 1 && w == 0 -> { index = r.varint().toInt(); true }
                f == 2 && w == 2 -> {
                    val st = R(r.bytes())
                    st.fields { sf, sw ->
                        when {
                            sf == 2 && sw == 2 -> { psk = st.bytes(); true }
                            sf == 3 && sw == 2 -> { name = String(st.bytes(), Charsets.UTF_8); true }
                            else -> false
                        }
                    }
                    true
                }
                f == 3 && w == 0 -> { role = r.varint().toInt(); true }
                else -> false
            }
        }
        return From.ChannelInfo(index, role, name, psk)
    }

    private fun readQueue(b: ByteArray): From {
        var res = 0; var free = 0
        val r = R(b)
        r.fields { f, w ->
            when {
                f == 1 && w == 0 -> { res = r.varint().toInt(); true }
                f == 2 && w == 0 -> { free = r.varint().toInt(); true }
                else -> false
            }
        }
        return From.Queue(res, free)
    }

    // ------------------------------------------------------------------ wire format

    /** Protobuf writer: zero / false / empty values are left out, as proto3 does. */
    class W {
        private val out = ByteArrayOutputStream()
        fun bytes(): ByteArray = out.toByteArray()
        private fun varint(value: Long) {
            var v = value
            while (v and 0x7FL.inv() != 0L) { out.write(((v and 0x7F) or 0x80).toInt()); v = v ushr 7 }
            out.write(v.toInt())
        }
        private fun tag(field: Int, wire: Int) = varint(((field shl 3) or wire).toLong())
        fun uint(field: Int, v: Long) { if (v != 0L) { tag(field, 0); varint(v) } }
        /** A signed int32 (negative ones take 10 bytes, sign-extended). */
        fun int32(field: Int, v: Int) { if (v != 0) { tag(field, 0); varint(v.toLong()) } }
        fun bool(field: Int, v: Boolean) { if (v) { tag(field, 0); varint(1) } }
        fun fixed32(field: Int, v: Long) {
            tag(field, 5)
            for (i in 0 until 4) out.write(((v ushr (8 * i)) and 0xFF).toInt())
        }
        fun bytes(field: Int, b: ByteArray) { tag(field, 2); varint(b.size.toLong()); out.write(b) }
        fun string(field: Int, s: String) { if (s.isNotEmpty()) bytes(field, s.toByteArray(Charsets.UTF_8)) }
        fun msg(field: Int, block: W.() -> Unit) = bytes(field, W().apply(block).bytes())
        /** Already-encoded fields, as they are. */
        fun raw(b: ByteArray) = out.write(b)
    }

    /** Protobuf reader; throws on malformed input. */
    class R(private val b: ByteArray) {
        private var pos = 0
        fun varint(): Long {
            var shift = 0
            var r = 0L
            while (true) {
                require(pos < b.size && shift < 64) { "bad varint" }
                val x = b[pos++].toInt() and 0xFF
                r = r or ((x and 0x7F).toLong() shl shift)
                if (x and 0x80 == 0) return r
                shift += 7
            }
        }
        fun fixed32(): Long {
            require(pos + 4 <= b.size) { "short fixed32" }
            var v = 0L
            for (i in 0 until 4) v = v or ((b[pos + i].toLong() and 0xFF) shl (8 * i))
            pos += 4
            return v
        }
        fun float(): Float = Float.fromBits(fixed32().toInt())
        fun bytes(): ByteArray {
            val n = varint()
            require(n >= 0 && pos + n <= b.size) { "short bytes" }
            return b.copyOfRange(pos, pos + n.toInt()).also { pos += n.toInt() }
        }
        private fun skip(wire: Int) {
            when (wire) {
                0 -> varint()
                1 -> pos += 8
                2 -> bytes()
                5 -> pos += 4
                else -> throw IllegalArgumentException("wire type $wire")
            }
            require(pos <= b.size) { "short field" }
        }
        /** Each field in turn: [f] reads it and returns true, or returns false to skip it. */
        fun fields(f: (field: Int, wire: Int) -> Boolean) {
            while (pos < b.size) {
                val key = varint()
                val field = (key ushr 3).toInt()
                val wire = (key and 7).toInt()
                if (!f(field, wire)) skip(wire)
            }
        }
    }
}
