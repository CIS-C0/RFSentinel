package com.rfsentinel.app.esp

import com.rfsentinel.app.sdr.RadioWatch
import com.rfsentinel.app.sdr.SdrRadio
import com.rfsentinel.app.sdr.SdrWaterfall

/**
 * ESP-SDR firmware (github.com/ESPARGOS/esp-sdr, GPL-3.0): an ESP32's Wi-Fi radio read past its Wi-Fi modem, as short
 * raw I/Q snapshots over USB. Drawn in the waterfall's 2.4 GHz view: every signal there, not only what the phone's
 * own Wi-Fi and Bluetooth decode. Receive-only.
 */
object EspSdr {
    @Volatile var connected = false
    @Volatile var status = ""

    /** The waterfall is open and no SDR draws 2.4 GHz itself (none running, or one that can't tune there). */
    val wanted get() = SdrWaterfall.listener != null && (!SdrRadio.running || SdrRadio.phoneBand)

    /** Snapshot centres (MHz): 16 MS/s, the middle ±8 MHz of each kept, 2404-2484 MHz. */
    val CENTERS_MHZ = intArrayOf(2412, 2428, 2444, 2460, 2476)
    const val HALF_HZ = 8e6
    const val SAMPLES = 4096

    /** Its `INFO` answer, e.g. `S3SDR 6 burst 16380`. */
    private val INFO = Regex("\\b[A-Z0-9]*SDR \\d+ ")
    fun recognises(text: String) = INFO.containsMatchIn(text)

    /** Rate code and samples per second from a `LIMITS {...}` line: 16 or 20 MS/s when offered (protocol.md's rate table). */
    fun pickRate(limits: String): Pair<Int, Int> {
        val offered = Regex("\"rates\":\\[([0-9,]*)]").find(limits)?.groupValues?.get(1)?.split(',')?.mapNotNull { it.toIntOrNull() }.orEmpty()
        val hz = listOf(16_000_000, 20_000_000, 10_000_000, 8_000_000).firstOrNull { it in offered } ?: 16_000_000
        return CODES.getValue(hz) to hz
    }
    private val CODES = mapOf(80_000_000 to 0, 40_000_000 to 1, 20_000_000 to 2, 10_000_000 to 3, 8_000_000 to 4, 16_000_000 to 6)

    /** `DATA <samples> <crc32-hex> <µs>` -> samples and CRC. */
    fun header(line: String): Pair<Int, Long>? {
        val p = line.trim().split(' ')
        if (p.size < 3 || p[0] != "DATA") return null
        return (p[1].toIntOrNull() ?: return null) to (p[2].toLongOrNull(16) ?: return null)
    }

    /** CAP16 bytes, (I, -Q) signed 8-bit, as the power spectrum ([RadioWatch.powerSpectrum] takes unsigned I/Q). */
    fun spectrum(data: ByteArray, samples: Int): FloatArray {
        val u = ByteArray(samples * 2)
        for (k in 0 until samples) {
            u[2 * k] = (data[2 * k] + 128).toByte()
            u[2 * k + 1] = (128 - data[2 * k + 1]).coerceIn(0, 255).toByte()
        }
        return RadioWatch.powerSpectrum(u, samples)
    }
}
