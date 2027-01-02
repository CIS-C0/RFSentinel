package com.rfsentinel.app.link

import com.rfsentinel.app.detect.Advert
import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.detect.Hit
import com.rfsentinel.app.online.PoliceAircraft
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Sentinel Link over Meshtastic: what one Sentinel heard, packed into one LoRa packet (233 bytes at most).
 *
 * Clear header `[0x52][version][group tag 4][origin 8][counter 4]`, then AES-256-GCM of the body with a key made
 * from the group key (nonce = origin + counter, which never repeats: the counter is kept across restarts).
 * Body: flags, time, the Sentinel's position once for all its devices, its name now and then, then one record per
 * device (address, radio, signal, age, name, and up to two matches). An aircraft packet (version [AIRCRAFT], which
 * older versions drop) starts the same way, then has one record per aircraft instead. A hardware packet (version
 * [HARDWARE], also dropped by older versions) has no position or name, only [LinkHardware]'s records. A place packet
 * (version [PLACE], dropped by older versions) has Watch this place's reports ([PlaceNote]) instead of devices. A live
 * packet (version [LIVE], from an RFS-32 0.4.0 board alone, also dropped by older versions) has only the [shortId] and
 * signal of devices sent in full before ([LiveRefs]). A voice packet ([VOICE], [sealVoice]) fits a LoRa packet only with
 * [MeshVoice]'s frames; with AMR-WB's it goes over Bluetooth and the internet relay. An alert packet (version [ALERT],
 * dropped by older versions) has what isn't a device in the list: transmissions, scanner and radar detector alerts... ([AirNote]).
 */
object MeshCodec {
    /** The Meshtastic channel RF Sentinel adds to the node; its key comes from the group key. */
    const val CHANNEL_NAME = "RFSentinel"
    private const val MAGIC = 0x52
    private const val VERSION = 1
    private const val AIRCRAFT = 2
    private const val HARDWARE = 3
    private const val PLACE = 4
    private const val LIVE = 5
    /** A command to a board, and a board's state ([BoardControl]). Older versions drop both. */
    private const val COMMAND = 6
    private const val BOARD = 7
    /** Part of a push to talk clip. [open] doesn't know it, like older versions: [openVoice] does, so it never goes out as readable JSON. */
    private const val VOICE = 8
    private const val ALERT = 9
    private const val HEADER = 18
    private const val GCM_TAG = 16
    /** Room for the body in one packet. */
    const val MAX_BODY = MeshProto.MAX_PAYLOAD - HEADER - GCM_TAG - 3
    private const val NAME_MAX = 24
    private const val LABEL_MAX = 32
    private const val CALLSIGN_MAX = 8
    private const val REG_MAX = 10
    private const val TYPE_MAX = 4
    private const val NO_POS = Int.MIN_VALUE

    private val SALT = "RF Sentinel mesh".toByteArray()
    fun messageKey(groupKey: ByteArray) = LinkCrypto.hkdf(groupKey, SALT, "message key")
    fun channelKey(groupKey: ByteArray) = LinkCrypto.hkdf(groupKey, SALT, "channel key")
    fun groupTag(key: ByteArray) = LinkCrypto.hmac(key, "group".toByteArray()).copyOf(4)

    /** One device as it goes over the mesh. */
    class Device(val mac: String, val source: Advert.Source, val rssi: Int, val ageSec: Int, val name: String?, val hits: List<Hit>)

    class Message(
        val origin: Long, val counter: Int, val time: Long,
        /** Where that Sentinel was, NaN when unknown. */
        val lat: Double, val lon: Double,
        val name: String?, val devices: List<Device>,
        val planes: List<PoliceAircraft.Plane> = emptyList(),
        /** That Sentinel's external hardware: only in a hardware packet. */
        val hardware: List<LinkHardware.Item>? = null,
        /** What its Watch this place reported: only in a place packet. */
        val place: List<PlaceNote>? = null,
        /** Devices sent in full before, still heard: only in a live packet. */
        val refs: List<Ref> = emptyList(),
        /** How an RFS-32 board is: only in a board packet. */
        val board: BoardControl.State? = null,
        /** Alerts that aren't about a device: only in an alert packet. */
        val air: List<AirNote>? = null,
    ) {
        fun with(time: Long, devices: List<Device>) = Message(origin, counter, time, lat, lon, name, devices, planes, hardware, place, refs, board, air)
    }

    /** A device by its [shortId], with its signal now. */
    data class Ref(val id: Int, val rssi: Int)

    /** 16 bits of an address (FNV-1a, folded), as the board makes them (firmware/src/RfsPlan.h); null when it isn't one. */
    fun shortId(mac: String): Int? {
        var h = 0x811c9dc5.toInt()
        for (b in macBytes(mac) ?: return null) h = (h xor (b.toInt() and 0xFF)) * 0x01000193
        return (h xor (h ushr 16)) and 0xFFFF
    }

    /** A live packet, as the board makes it. */
    fun sealRefs(key: ByteArray, origin: Long, counter: Int, timeMs: Long, lat: Double, lon: Double, name: String?, refs: List<Ref>): ByteArray {
        val body = base(timeMs, lat, lon, name)
        val fit = refs.take(minOf(255, (MAX_BODY - body.size() - 1) / 3))
        body.write(fit.size)
        for (r in fit) { body.write(r.id shr 8); body.write(r.id); body.write(r.rssi.coerceIn(-128, 127)) }
        return close(key, LIVE, origin, counter, body)
    }

    /**
     * One Watch this place report: [kind] ([PLACE_GONE]...), the device's address, signal and [value] (as in
     * [com.rfsentinel.app.service.PlaceWatch.Event]) and its name; a [PLACE_STATUS] has only [text].
     */
    class PlaceNote(val kind: Int, val mac: String?, val rssi: Int, val value: Int, val text: String?)

    const val PLACE_GONE = 1
    const val PLACE_BACK = 2
    const val PLACE_MOVED = 3
    const val PLACE_STATUS = 4

    /** Bytes one place report takes in a body, or null for one that can't go (an address that isn't one). */
    fun size(n: PlaceNote): Int? {
        if (n.mac != null && macBytes(n.mac) == null) return null
        return 1 + (if (n.mac != null) 9 else 0) + (n.text?.let { 1 + utf8(it, LABEL_MAX).size } ?: 0)
    }

    fun sealPlace(key: ByteArray, origin: Long, counter: Int, timeMs: Long, lat: Double, lon: Double, name: String?,
                  notes: List<PlaceNote>): ByteArray {
        val body = base(timeMs, lat, lon, name)
        for (n in notes) {
            val mac = n.mac?.let { macBytes(it) ?: continue }
            body.write((n.kind and 0x3F) or (if (mac != null) 0x80 else 0) or (if (n.text != null) 0x40 else 0))
            if (mac != null) {
                body.write(mac)
                body.write(n.rssi.coerceIn(-128, 127))
                body.write(ByteBuffer.allocate(2).putShort(n.value.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()).array())
            }
            n.text?.let { text(body, it, LABEL_MAX) }
        }
        return close(key, PLACE, origin, counter, body)
    }

    /** Bytes one [AirNote] takes in a body. */
    fun size(n: AirNote): Int = 9 + utf8(n.text, LABEL_MAX).size

    fun sealAir(key: ByteArray, origin: Long, counter: Int, timeMs: Long, lat: Double, lon: Double, name: String?, notes: List<AirNote>): ByteArray {
        val body = base(timeMs, lat, lon, name)
        for (n in notes) {
            body.write(ByteBuffer.allocate(8).put(n.kind.toByte()).put(n.sub.toByte()).put(n.strength.coerceIn(-128, 127).toByte())
                .put(n.confidence.coerceIn(0, 100).toByte()).putInt((n.hz / AirNote.HZ_STEP).toInt()).array())
            text(body, n.text, LABEL_MAX)
        }
        return close(key, ALERT, origin, counter, body)
    }

    /** Bytes one device takes in a body. */
    fun size(d: Device): Int =
        6 + 3 + (d.name?.let { 1 + utf8(it, NAME_MAX).size } ?: 0) +
            d.hits.take(2).sumOf { 1 + utf8(it.category.name, 20).size + 1 + 1 + utf8(it.label, LABEL_MAX).size }

    /** Bytes the body takes before the devices. */
    fun baseSize(hasPosition: Boolean, name: String?) = 5 + (if (hasPosition) 8 else 0) + (name?.let { 1 + utf8(it, NAME_MAX).size } ?: 0)

    fun seal(key: ByteArray, origin: Long, counter: Int, timeMs: Long, lat: Double, lon: Double, name: String?,
             devices: List<Device>): ByteArray {
        val body = base(timeMs, lat, lon, name)
        for (d in devices) {
            val mac = macBytes(d.mac) ?: continue
            if (body.size() + size(d) > MAX_BODY) break
            body.write(mac)
            val hits = d.hits.take(2)
            body.write((if (d.source == Advert.Source.WIFI) 1 else 0) or (if (d.name != null) 2 else 0) or (hits.size shl 2))
            body.write(d.rssi.coerceIn(-128, 127))
            body.write(d.ageSec.coerceIn(0, 255))
            d.name?.let { text(body, it, NAME_MAX) }
            for (h in hits) {
                text(body, h.category.name, 20)
                body.write(h.confidence.coerceIn(0, 100))
                text(body, h.label, LABEL_MAX)
            }
        }
        return close(key, VERSION, origin, counter, body)
    }

    /** Bytes one aircraft takes in a body; null when its address isn't 6 hex digits, such as a made-up one (it isn't sent). */
    fun size(p: PoliceAircraft.Plane): Int? {
        if (icao(p.hex) == null) return null
        fun t(s: String?, max: Int) = s?.let { 1 + utf8(it, max).size } ?: 0
        return 12 + (if (p.altitudeFt != null) 2 else 0) + (if (p.speedKt != null) 2 else 0) + (if (p.trackDeg != null) 1 else 0) +
            t(p.callsign, CALLSIGN_MAX) + t(p.registration, REG_MAX) + t(p.type, TYPE_MAX) + t(p.owner, NAME_MAX)
    }

    /** The first of [planes] that fit in [room] bytes. */
    fun fit(planes: List<PoliceAircraft.Plane>, room: Int): List<PoliceAircraft.Plane> {
        var used = 0
        val out = ArrayList<PoliceAircraft.Plane>()
        for (p in planes) {
            val n = size(p) ?: continue
            if (used + n > room) break
            used += n
            out += p
        }
        return out
    }

    /** An aircraft packet with as many of [planes] as fit. */
    fun sealAircraft(key: ByteArray, origin: Long, counter: Int, timeMs: Long, lat: Double, lon: Double, name: String?,
                     planes: List<PoliceAircraft.Plane>): ByteArray {
        val body = base(timeMs, lat, lon, name)
        for (p in planes) {
            val hex = icao(p.hex) ?: continue
            if (body.size() + size(p)!! > MAX_BODY) break
            body.write(byteArrayOf((hex shr 16).toByte(), (hex shr 8).toByte(), hex.toByte()))
            body.write((if (p.military) 1 else 0) or (if (p.callsign != null) 2 else 0) or (if (p.registration != null) 4 else 0) or
                (if (p.type != null) 8 else 0) or (if (p.owner != null) 16 else 0) or (if (p.altitudeFt != null) 32 else 0) or
                (if (p.speedKt != null) 64 else 0) or (if (p.trackDeg != null) 128 else 0))
            body.write(ByteBuffer.allocate(8).putInt(Math.round(p.lat * 1e5).toInt()).putInt(Math.round(p.lon * 1e5).toInt()).array())
            p.altitudeFt?.let { body.write(ByteBuffer.allocate(2).putShort((it / 2).coerceIn(-32768, 32767).toShort()).array()) }
            p.speedKt?.let { body.write(ByteBuffer.allocate(2).putShort(Math.round(it).toInt().coerceIn(0, 32767).toShort()).array()) }
            p.trackDeg?.let { body.write(Math.round(it / 360.0 * 256).toInt() and 0xFF) }
            p.callsign?.let { text(body, it, CALLSIGN_MAX) }
            p.registration?.let { text(body, it, REG_MAX) }
            p.type?.let { text(body, it, TYPE_MAX) }
            p.owner?.let { text(body, it, NAME_MAX) }
        }
        return close(key, AIRCRAFT, origin, counter, body)
    }

    /** Which external hardware runs on this Sentinel ([LinkHardware]): a few bytes, no position or name. */
    fun sealHardware(key: ByteArray, origin: Long, counter: Int, timeMs: Long, items: List<LinkHardware.Item>): ByteArray {
        val body = base(timeMs, Double.NaN, Double.NaN, null)
        LinkHardware.write(body, items)
        return close(key, HARDWARE, origin, counter, body)
    }

    /** [command] for the board [target]; [seq] must be above the last one it took ([BoardControl]). */
    fun sealCommand(key: ByteArray, origin: Long, counter: Int, timeMs: Long, seq: Long, target: Long, command: Int): ByteArray {
        val body = base(timeMs, Double.NaN, Double.NaN, null)
        body.write(ByteBuffer.allocate(13).putInt(seq.toInt()).putLong(target).put(command.toByte()).array())
        return close(key, COMMAND, origin, counter, body)
    }

    /** The sender, number and time of a command of this group, for the phone that passes it on to the mesh; null for anything else. */
    fun openCommand(key: ByteArray, bytes: ByteArray): Triple<Long, Int, Long>? = runCatching {
        if (bytes.size < HEADER + GCM_TAG || bytes[0].toInt() != MAGIC || bytes[1].toInt() != COMMAND) return null
        val header = bytes.copyOfRange(0, HEADER)
        val body = unseal(key, header, bytes) ?: return null
        body.get()
        val hb = ByteBuffer.wrap(header, 6, 12)
        Triple(hb.long, hb.int, (body.int.toLong() and 0xFFFFFFFFL) * 1000)
    }.getOrNull()

    private const val VOICE_HEAD = 7
    /** The longest voice packet. */
    const val MAX_VOICE = HEADER + GCM_TAG + 5 + VOICE_HEAD + TalkCodec.PART_BYTES

    /** One part of a clip: clip number, codec, which part of how many, then its frames. */
    fun sealVoice(key: ByteArray, p: TalkPart): ByteArray {
        val body = base(p.time, Double.NaN, Double.NaN, null)
        body.write(ByteBuffer.allocate(VOICE_HEAD).putInt(p.clip).put(if (p.mesh) CODEC_MESH else CODEC_AMR_WB).put(p.index.toByte()).put(p.count.toByte()).array())
        body.write(p.frames)
        return close(key, VOICE, p.origin, p.counter, body)
    }
    private const val CODEC_AMR_WB: Byte = 1
    private const val CODEC_MESH: Byte = 2

    fun isVoice(bytes: ByteArray) = bytes.size in HEADER + GCM_TAG..MAX_VOICE && bytes[0].toInt() == MAGIC && bytes[1].toInt() == VOICE

    /** Null when it isn't a voice packet of this group's, or its codec is a newer version's. */
    fun openVoice(key: ByteArray, bytes: ByteArray): TalkPart? = runCatching {
        if (!isVoice(bytes)) return null
        val header = bytes.copyOfRange(0, HEADER)
        val body = unseal(key, header, bytes) ?: return null
        body.get()
        val time = (body.int.toLong() and 0xFFFFFFFFL) * 1000
        val clip = body.int
        val codec = body.get()
        if (codec != CODEC_AMR_WB && codec != CODEC_MESH) return null
        val index = body.get().toInt()
        val count = body.get().toInt()
        val hb = ByteBuffer.wrap(header, 6, 12)
        TalkPart(hb.long, hb.int, time, clip, index, count, ByteArray(body.remaining()).also { body.get(it) }, codec == CODEC_MESH)
    }.getOrNull()

    /** Flags, time, position and name: how every body starts. */
    private fun base(timeMs: Long, lat: Double, lon: Double, name: String?): ByteArrayOutputStream {
        val hasPos = !lat.isNaN() && !lon.isNaN()
        val body = ByteArrayOutputStream()
        body.write((if (hasPos) 1 else 0) or (if (name != null) 2 else 0))
        body.write(ByteBuffer.allocate(4).putInt((timeMs / 1000).toInt()).array())
        if (hasPos) body.write(ByteBuffer.allocate(8).putInt(Math.round(lat * 1e5).toInt()).putInt(Math.round(lon * 1e5).toInt()).array())
        name?.let { text(body, it, NAME_MAX) }
        return body
    }

    private fun close(key: ByteArray, version: Int, origin: Long, counter: Int, body: ByteArrayOutputStream): ByteArray {
        val header = ByteBuffer.allocate(HEADER).put(MAGIC.toByte()).put(version.toByte()).put(groupTag(key))
            .putLong(origin).putInt(counter).array()
        return header + cipher(Cipher.ENCRYPT_MODE, key, header).doFinal(body.toByteArray())
    }

    private fun icao(hex: String): Int? = hex.takeIf { it.length == 6 }?.toIntOrNull(16)

    /** The body, null when the tag is another group's; throws when it was changed on the way. */
    private fun unseal(key: ByteArray, header: ByteArray, bytes: ByteArray): ByteBuffer? =
        if (!header.copyOfRange(2, 6).contentEquals(groupTag(key))) null
        else ByteBuffer.wrap(cipher(Cipher.DECRYPT_MODE, key, header).doFinal(bytes, HEADER, bytes.size - HEADER))

    /** Null when it isn't this group's (or was changed on the way). */
    fun open(key: ByteArray, bytes: ByteArray): Message? = runCatching {
        if (bytes.size < HEADER + GCM_TAG || bytes[0].toInt() != MAGIC) return null
        val version = bytes[1].toInt()
        if (version != VERSION && version != AIRCRAFT && version != HARDWARE && version != PLACE && version != LIVE && version != BOARD && version != ALERT) return null
        val header = bytes.copyOfRange(0, HEADER)
        val body = unseal(key, header, bytes) ?: return null
        val hb = ByteBuffer.wrap(header, 6, 12)
        val origin = hb.long
        val counter = hb.int
        val flags = body.get().toInt()
        val time = (body.int.toLong() and 0xFFFFFFFFL) * 1000
        var lat = Double.NaN
        var lon = Double.NaN
        if (flags and 1 != 0) {
            val la = body.int
            val lo = body.int
            if (la != NO_POS) { lat = la / 1e5; lon = lo / 1e5 }
        }
        val name = if (flags and 2 != 0) text(body) else null
        if (version == AIRCRAFT) return Message(origin, counter, time, lat, lon, name, emptyList(), planes(body))
        if (version == HARDWARE) return Message(origin, counter, time, lat, lon, name, emptyList(), hardware = LinkHardware.read(body))
        if (version == PLACE) {
            val notes = ArrayList<PlaceNote>()
            while (body.hasRemaining()) {
                val k = body.get().toInt() and 0xFF
                var mac: String? = null
                var rssi = 0
                var value = 0
                if (k and 0x80 != 0) {
                    mac = ByteArray(6).also { body.get(it) }.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
                    rssi = body.get().toInt()
                    value = body.short.toInt()
                }
                notes += PlaceNote(k and 0x3F, mac, rssi, value, if (k and 0x40 != 0) text(body) else null)
            }
            return Message(origin, counter, time, lat, lon, name, emptyList(), place = notes)
        }
        if (version == ALERT) {
            val notes = ArrayList<AirNote>()
            while (body.hasRemaining()) notes += AirNote(body.get().toInt(), body.get().toInt() and 0xFF, body.get().toInt(),
                body.get().toInt().coerceIn(0, 100), (body.int.toLong() and 0xFFFFFFFFL) * AirNote.HZ_STEP, text(body))
            return Message(origin, counter, time, lat, lon, name, emptyList(), air = notes)
        }
        if (version == BOARD) return Message(origin, counter, time, lat, lon, name, emptyList(), board = BoardControl.read(body))
        if (version == LIVE) return Message(origin, counter, time, lat, lon, name, emptyList(),
            refs = List(body.get().toInt() and 0xFF) { Ref(body.short.toInt() and 0xFFFF, body.get().toInt()) })
        val devices = ArrayList<Device>()
        while (body.remaining() >= 9) {
            val mac = ByteArray(6).also { body.get(it) }.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
            val b = body.get().toInt()
            val rssi = body.get().toInt()
            val age = body.get().toInt() and 0xFF
            val dName = if (b and 2 != 0) text(body) else null
            val hits = (0 until ((b shr 2) and 3)).mapNotNull {
                val cat = text(body)
                val conf = body.get().toInt() and 0xFF
                val label = text(body)
                runCatching { Category.valueOf(cat) }.getOrNull()?.let {
                    Hit(it, label, conf.coerceAtMost(100), "Matched by a linked Sentinel", "Sentinel Link")
                }
            }
            devices += Device(mac, if (b and 1 != 0) Advert.Source.WIFI else Advert.Source.BLE, rssi, age, dName, hits)
        }
        Message(origin, counter, time, lat, lon, name, devices)
    }.getOrNull()

    private fun planes(body: ByteBuffer): List<PoliceAircraft.Plane> {
        val out = ArrayList<PoliceAircraft.Plane>()
        while (body.remaining() >= 12) {
            val hex = "%02x%02x%02x".format(body.get(), body.get(), body.get())
            val f = body.get().toInt() and 0xFF
            val lat = body.int / 1e5
            val lon = body.int / 1e5
            val alt = if (f and 32 != 0) body.short * 2 else null
            val speed = if (f and 64 != 0) body.short.toDouble() else null
            val track = if (f and 128 != 0) (body.get().toInt() and 0xFF) * 360.0 / 256 else null
            val callsign = if (f and 2 != 0) text(body) else null
            val reg = if (f and 4 != 0) text(body) else null
            val type = if (f and 8 != 0) text(body) else null
            val owner = if (f and 16 != 0) text(body) else null
            out += PoliceAircraft.Plane(hex, callsign, reg, type, owner, lat, lon, alt, speed, track, f and 1 != 0)
        }
        return out
    }

    /** A message as a Sentinel Link batch: seq kept apart from Bluetooth batches' (negative), already one hop away. */
    /**
     * [m] as readable JSON, for the MQTT relay's <topic>/json: what the packet carries. A packet with no position of its
     * own (the hardware heartbeat) takes [lat]/[lon], the sending phone's fix; null when there's none.
     */
    fun json(m: Message, lat: Double = Double.NaN, lon: Double = Double.NaN): String = org.json.JSONObject().apply {
        fun num(d: Double) = if (d.isNaN()) org.json.JSONObject.NULL else d
        val own = !m.lat.isNaN() && !m.lon.isNaN()
        put("origin", "%x".format(m.origin)); put("time", m.time)
        put("lat", num(if (own) m.lat else lat)); put("lon", num(if (own) m.lon else lon)); put("name", m.name ?: org.json.JSONObject.NULL)
        if (m.devices.isNotEmpty()) put("devices", org.json.JSONArray(m.devices.map { d ->
            org.json.JSONObject().put("mac", d.mac).put("source", d.source.name).put("rssi", d.rssi).put("ageSec", d.ageSec)
                .put("name", d.name ?: org.json.JSONObject.NULL)
                .put("hits", org.json.JSONArray(d.hits.map { h ->
                    org.json.JSONObject().put("category", h.category.name).put("label", h.label).put("confidence", h.confidence)
                        .put("evidence", h.evidence).put("source", h.source)
                }))
        }))
        if (m.planes.isNotEmpty()) put("planes", org.json.JSONArray(m.planes.map { p ->
            org.json.JSONObject().put("hex", p.hex).put("callsign", p.callsign).put("registration", p.registration).put("type", p.type)
                .put("owner", p.owner).put("lat", p.lat).put("lon", p.lon).put("altitudeFt", p.altitudeFt).put("speedKt", p.speedKt)
                .put("trackDeg", p.trackDeg).put("military", p.military)
        }))
        m.air?.let { a -> put("alerts", org.json.JSONArray(a.map { n ->
            org.json.JSONObject().put("kind", n.name).put("hz", n.hz).put("strength", n.strength).put("confidence", n.confidence).put("text", n.text)
        })) }
        m.hardware?.let { hw -> put("hardware", org.json.JSONArray(hw.map { it.status })) }
        m.place?.let { pl -> put("place", org.json.JSONArray(pl.map { n ->
            org.json.JSONObject().put("kind", when (n.kind) { PLACE_GONE -> "gone"; PLACE_BACK -> "back"; PLACE_MOVED -> "moved"; else -> "status" })
                .put("mac", n.mac).put("rssi", n.rssi).put("value", n.value).put("text", n.text)
        })) }
    }.toString()

    fun toBatch(m: Message): LinkCodec.Batch = LinkCodec.Batch(
        m.origin, m.counter or Int.MIN_VALUE, 1, m.time, m.lat, m.lon,
        m.devices.map { d ->
            LinkCodec.Sighting(LinkCodec.KIND_PHONE, Advert(d.mac, d.source, d.rssi, name = d.name,
                timestamp = m.time - d.ageSec * 1000L), hits = d.hits)
        },
        emptyList(), m.planes
    )

    private fun cipher(mode: Int, key: ByteArray, header: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG * 8, header.copyOfRange(6, HEADER)))
            updateAAD(header)
        }

    private fun macBytes(mac: String): ByteArray? {
        val parts = mac.split(':')
        if (parts.size != 6) return null
        return ByteArray(6) { i -> parts[i].toIntOrNull(16)?.toByte() ?: return null }
    }

    /** UTF-8, cut to [max] bytes without splitting a character. */
    fun utf8(s: String, max: Int): ByteArray {
        var t = s
        var b = t.toByteArray(Charsets.UTF_8)
        while (b.size > max) {
            t = t.dropLast(if (t.length >= 2 && t[t.length - 1].isLowSurrogate()) 2 else 1)
            b = t.toByteArray(Charsets.UTF_8)
        }
        return b
    }

    private fun text(out: ByteArrayOutputStream, s: String, max: Int) {
        val b = utf8(s, max)
        out.write(b.size)
        out.write(b)
    }

    private fun text(b: ByteBuffer): String {
        val n = b.get().toInt() and 0xFF
        return String(ByteArray(n).also { b.get(it) }, Charsets.UTF_8)
    }
}
