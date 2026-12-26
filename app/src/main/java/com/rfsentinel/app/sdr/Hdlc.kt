package com.rfsentinel.app.sdr

/** HDLC bits (AIS, APRS) to frames: flags, bit stuffing, bytes low bit first; only those whose CRC-16 held, without it. */
class Hdlc(private val minBits: Int, private val maxBits: Int, private val onFrame: (ByteArray) -> Unit) {
    private var recent = 0; private var ones = 0
    private val bits = BooleanArray(maxBits); private var n = -1

    fun bit(b: Boolean) {
        recent = (recent shl 1 or (if (b) 1 else 0)) and 0xff
        if (recent == 0x7e) { // a flag: its first seven bits are already in
            if (n - 7 >= minBits) close(n - 7)
            n = 0; ones = 0; return
        }
        if (n < 0) return
        if (b) { if (++ones > 6) { n = -1; return } }
        else { val stuffed = ones == 5; ones = 0; if (stuffed) return }
        if (n == maxBits) { n = -1; return }
        bits[n++] = b
    }

    private fun close(len: Int) {
        if (len % 8 != 0) return
        val b = ByteArray(len / 8) { k -> var x = 0; for (i in 0 until 8) if (bits[8 * k + i]) x = x or (1 shl i); x.toByte() }
        var crc = 0xffff
        for (x in b) { crc = crc xor (x.toInt() and 0xff); repeat(8) { crc = if (crc and 1 == 1) crc shr 1 xor 0x8408 else crc shr 1 } }
        if (crc == 0xf0b8) onFrame(b.copyOf(b.size - 2))
    }
}
