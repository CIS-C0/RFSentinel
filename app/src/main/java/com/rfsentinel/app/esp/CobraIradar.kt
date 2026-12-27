package com.rfsentinel.app.esp

import java.util.UUID

/**
 * Older Cobra iRadar detectors over classic Bluetooth serial (bonded in the phone's settings first).
 * Packet layout as observed by the cobra-iradar-notifier project (facts only, it has no licence file):
 * 32 bytes, '$' first, type at 4, band letter at 5, bars as a digit at 6, MHz in 8..10, XOR of 1..29 at 30, 0x8D last.
 * Receive only: that project never writes to the detector, so there is no keepalive or ack. Pure: unit-tested.
 * Not the newer "iRAD" 0x55 framing, which wants an answer to every packet. Not thread-safe: one reader per link.
 */
object CobraIradar {
    val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    private const val SIZE = 32
    private const val START: Byte = 0x24
    private const val END = 0x8D.toByte()
    private const val ALERT = 'A'.code
    private const val CLEAR = 'N'.code
    private const val LASERS = "IBJGQLkMS"

    fun isDetector(name: String?): Boolean =
        name != null && (name.startsWith("iRadar", ignoreCase = true) || name in setOf("S120", "S125", "S155", "7800"))

    class Reader {
        private val buf = ByteArray(SIZE)
        private var n = 0

        /** One list per whole alert or all-clear packet in [b]; empty list = all clear. */
        fun feed(b: ByteArray, len: Int = b.size): List<List<RadarAlert>> {
            val out = ArrayList<List<RadarAlert>>()
            for (i in 0 until len) {
                if (n == 0 && b[i] != START) continue
                buf[n++] = b[i]
                if (n < SIZE) continue
                if (valid()) {
                    message()?.let(out::add)
                    n = 0
                } else {
                    // A false or damaged start: the real one may already be inside what was read.
                    var s = 1
                    while (s < SIZE && buf[s] != START) s++
                    buf.copyInto(buf, 0, s, SIZE)
                    n = SIZE - s
                }
            }
            return out
        }

        private fun valid(): Boolean {
            if (buf[SIZE - 1] != END) return false
            var sum = 0
            for (i in 1..29) sum = sum xor buf[i].toInt()
            return sum.toByte() == buf[30]
        }

        /** Null for what isn't radar or laser: settings, road hazards, detector-detectors, volume changes. */
        private fun message(): List<RadarAlert>? {
            if (buf[4].toInt() == CLEAR) return emptyList()
            if (buf[4].toInt() != ALERT) return null
            val c = buf[5].toInt().toChar()
            val band = when (c) {
                'A' -> "Ka"
                'K' -> "K"
                'X' -> "X"
                'U' -> "Ku"
                'P' -> "POP"
                else -> if (c in LASERS) "Laser" else return null
            }
            val mhz = (8..10).fold(0) { v, i -> (v shl 8) or (buf[i].toInt() and 0xFF) }
            // The detector counts 0 to 5 bars; RadarAlert counts 0 to 8.
            val bars = (buf[6] - '0'.code).coerceIn(0, 5)
            return listOf(RadarAlert(band, (mhz / 1000.0).takeIf { mhz > 0 && band != "Laser" }, emptySet(), (bars * 8 + 2) / 5))
        }
    }
}
