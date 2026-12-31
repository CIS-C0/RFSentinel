package com.rfsentinel.app.esp

import java.util.UUID

/**
 * What the RFS-32 board firmware (Meshtastic plus the relay module, or the ESP32-C5 relay; firmware/ in this
 * repository) sends over Bluetooth or USB. Keep in step with firmware/src/RfsWire.h.
 *
 * Each notification or USB frame holds whole records: [type u8][length u16 LE][payload]. Over USB, commands and
 * record batches are framed [0x94][0xC5][length u16 BE][...], next to Meshtastic's own 0x94 0xC3 frames.
 */
object SentinelBoardProtocol {
    val SERVICE: UUID = UUID.fromString("e5f0b000-5246-5345-4e54-494e454c0000")
    val INFO: UUID = UUID.fromString("e5f0b001-5246-5345-4e54-494e454c0000")
    val CONTROL: UUID = UUID.fromString("e5f0b002-5246-5345-4e54-494e454c0000")
    val FRAMES: UUID = UUID.fromString("e5f0b003-5246-5345-4e54-494e454c0000")

    private const val REC_WIFI = 0x01
    private const val REC_BLE = 0x02
    private const val REC_STATUS = 0x03
    private const val REC_NOTE = 0x04
    private const val REC_INFO = 0x05
    private const val REC_SUBGHZ = 0x06
    private const val REC_LINK = 0x07
    private const val REC_WIFI_LEVEL = 0x08
    private const val REC_BLE_LEVEL = 0x09
    private const val STATUS_SIZE = 28
    /** The channel a relay board gives for what it hears at 5.9 GHz ([V2x]). */
    const val V2X_CHANNEL = 180

    const val ST_WIFI_ON = 0x01
    const val ST_BLE_ON = 0x02
    const val ST_WIFI_BLOCKED = 0x04
    const val ST_LORA = 0x08
    const val ST_5GHZ = 0x10 // the board also hears 5 GHz (ESP32-C5 relay)
    const val ST_ALONE = 0x20 // the board keeps watching on its own when no phone is linked ([BoardAlone])

    sealed class Record
    /** One 802.11 frame (no checksum) in [b] from [at] to [end]; [cut] when the board kept only its start. */
    class Wifi(val channel: Int, val rssi: Int, val cut: Boolean, val b: ByteArray, val at: Int, val end: Int) : Record()
    /** One advertising report; [addr] least significant byte first, as HCI gives it. */
    class Ble(val addrType: Int, val addr: ByteArray, val rssi: Int, val pduType: Int, val data: ByteArray) : Record() {
        /** ADV_IND and ADV_DIRECT_IND can be connected to. */
        val connectable get() = pduType == 0 || pduType == 1
        val device get() = device(addrType, addr, 0)
        /** When it, or a level of it, last counted as heard ([com.rfsentinel.app.detect.Advert.again]). */
        var countedAt = 0L
    }
    /** The sender of a WiFi frame ([mac] as [com.rfsentinel.app.usb.MonitorFrames] writes it) heard again: nothing new but its level. */
    class WifiLevel(val channel: Int, val mac: String, val rssi: Int) : Record()
    /** The same for a Bluetooth device; [device]: its [Ble.device]. */
    class BleLevel(val device: Long, val rssi: Int) : Record()
    class Status(val uptimeS: Long, val wifiHeard: Long, val wifiSent: Long, val bleHeard: Long, val bleSent: Long,
                 val dropped: Long, val freeHeapKb: Int, val channel: Int, val flags: Int) : Record()
    class Note(val text: String) : Record()
    /** Signals the board's sub-GHz radio heard since it started: strength only, nothing decoded. */
    class SubGhz(val on315: Long, val on433: Long) : Record()
    /** The board's details, as the INFO characteristic gives them; the answer to [INFO_REQUEST] over USB. */
    class Info(val text: String) : Record()
    /** Piece [part] of [parts] of the sign-in page's address the board's WiFi gave ("" = none); the answer to [LOOK], after an [Info]. */
    class Link(val part: Int, val parts: Int, val text: String) : Record()

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xff
    private fun u16(b: ByteArray, i: Int) = u8(b, i) or (u8(b, i + 1) shl 8)
    private fun u32(b: ByteArray, i: Int) = u16(b, i).toLong() or (u16(b, i + 2).toLong() shl 16)

    /** A Bluetooth address and its type as one number. */
    private fun device(type: Int, b: ByteArray, at: Int) = (0 until 6).fold(type.toLong()) { n, i -> (n shl 8) or u8(b, at + i).toLong() }

    /** The records in one notification. A record cut off by the link ends the list (it can't be told apart from noise). */
    fun decode(b: ByteArray): List<Record> {
        val out = ArrayList<Record>()
        var p = 0
        while (p + 3 <= b.size) {
            val type = u8(b, p); val len = u16(b, p + 1); val d = p + 3
            if (d + len > b.size) break
            when (type) {
                REC_WIFI -> if (len >= 3 + 24) out += Wifi(u8(b, d), b[d + 1].toInt(), (u8(b, d + 2) and 1) != 0, b, d + 3, d + len)
                REC_BLE -> if (len >= 9) out += Ble(u8(b, d), b.copyOfRange(d + 1, d + 7), b[d + 7].toInt(), u8(b, d + 8),
                    b.copyOfRange(d + 9, d + len))
                REC_WIFI_LEVEL -> if (len >= 8) out += WifiLevel(u8(b, d), com.rfsentinel.app.usb.MonitorFrames.mac(b, d + 1), b[d + 7].toInt())
                REC_BLE_LEVEL -> if (len >= 8) out += BleLevel(device(u8(b, d), b, d + 1), b[d + 7].toInt())
                REC_STATUS -> if (len >= STATUS_SIZE) out += Status(u32(b, d), u32(b, d + 4), u32(b, d + 8), u32(b, d + 12),
                    u32(b, d + 16), u32(b, d + 20), u16(b, d + 24), u8(b, d + 26), u8(b, d + 27))
                REC_NOTE -> out += Note(String(b, d, len, Charsets.US_ASCII).filter { it in ' '..'~' })
                REC_SUBGHZ -> if (len >= 8) out += SubGhz(u32(b, d), u32(b, d + 4))
                REC_LINK -> if (len >= 2) out += Link(u8(b, d), u8(b, d + 1), String(b, d + 2, len - 2, Charsets.US_ASCII))
                REC_INFO -> out += Info(String(b, d, len, Charsets.US_ASCII))
            }
            p = d + len
        }
        return out
    }

    /**
     * Listen for WiFi and/or Bluetooth; [data] adds WiFi clients talking to their router; [channels] bit 0 = channel 1;
     * [v2x] part of the time on 5.9 GHz instead of WiFi (ESP32-C5 relay, others ignore it);
     * [unixS] the phone's clock, for a board that has none (older firmware ignores it);
     * [fresh] this app has nothing from the board yet: it sends everything whole again. What the app has comes as levels
     * (0x10, firmware 0.6.0; older ones ignore both).
     */
    fun config(wifi: Boolean, ble: Boolean, data: Boolean = true, dwellMs: Int = 150, channels: Int = 0x1fff,
               unixS: Long = System.currentTimeMillis() / 1000, v2x: Boolean = false, fresh: Boolean = false): ByteArray {
        val flags = (if (wifi) 1 else 0) or (if (ble) 2 else 0) or (if (data) 4 else 0) or (if (v2x) 8 else 0) or 0x10 or (if (fresh) 0x20 else 0)
        return byteArrayOf(0x01, flags.toByte(), (dwellMs / 10).coerceIn(5, 100).toByte(),
            (channels and 0xff).toByte(), ((channels shr 8) and 0x1f).toByte(),
            unixS.toByte(), (unixS shr 8).toByte(), (unixS shr 16).toByte(), (unixS shr 24).toByte())
    }

    val PAUSE = byteArrayOf(0x02)
    val INFO_REQUEST = byteArrayOf(0x04)
    /** Flash the board's LEDs: an alert on something it heard. Older firmware ignores it. */
    val FLASH = byteArrayOf(0x06)
    /** Join the WiFi of [BoardNet] now and look for a sign-in page (0.5.2 and later). */
    val LOOK = byteArrayOf(0x09)

    /** A [com.rfsentinel.app.link.BoardControl] command over the board's own link; it answers with its details. */
    fun control(command: Int) = byteArrayOf(0x07, command.toByte())

    /** USB: one command framed for the serial line. */
    fun serial(command: ByteArray) =
        byteArrayOf(0x94.toByte(), 0xC5.toByte(), (command.size ushr 8).toByte(), command.size.toByte()) + command

    /** A USB frame's payload is exactly a chain of whole records; anything else is noise that looked like a frame. */
    fun wholeRecords(b: ByteArray): Boolean {
        var p = 0
        while (p + 3 <= b.size) p += 3 + u16(b, p + 1)
        return b.isNotEmpty() && p == b.size
    }

    /** Worded like the SDR's line for the same bands. */
    fun subGhzText(s: SubGhz) = (s.on315 + s.on433).let {
        if (it == 0L) "nothing heard yet on 315 / 433 MHz" else "$it signals heard on 315 / 433 MHz"
    }

    /** A board's build name, spelled out where it is a product of its own. */
    fun buildName(env: String?) = if (env == "esp32div") "ESP32-DIV V2" else env ?: "?"

    /** "rfs=1;fw=0.1.0;mesh=2.7.26;env=heltec-v3;lora=1;wifi=1;" → map. */
    fun info(b: ByteArray): Map<String, String> = info(String(b, Charsets.US_ASCII))

    fun info(text: String): Map<String, String> = text.split(';').mapNotNull {
        val i = it.indexOf('='); if (i <= 0) null else it.substring(0, i).trim() to it.substring(i + 1).trim()
    }.toMap()
}
