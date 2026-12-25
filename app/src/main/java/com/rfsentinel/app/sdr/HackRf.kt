package com.rfsentinel.app.sdr

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface

/**
 * Userspace driver for the HackRF One (Great Scott Gadgets) over USB, receive only: the vendor
 * requests libhackrf sends (hackrf.c, GPL-2.0), with nothing that transmits. The transceiver is
 * only ever switched to RECEIVE or OFF; the RF amplifier and the antenna port's bias power stay off unless Settings
 * turn them on ([manual], [setBiasTee]).
 *
 * The HackRF delivers signed 8-bit I/Q at its own scale; [HackRfRx] sets the gain by it and hands out the RTL-SDR's
 * unsigned format, so the same decoders read both.
 */
class HackRf internal constructor(private val conn: UsbDeviceConnection, private val device: UsbDevice, private val log: (String) -> Unit,
                                  manual: () -> HackRfRx.Gains?) : SdrDevice {

    override val label = "HackRF"
    override var sampleRate = 0; private set
    override var ctlErrors = 0; private set
    @Volatile override var lost = false; private set
    override var tunerWriteFails = 0; private set
    /** The HackRF keeps streaming through a retune: two reads (64 KB) may hold the old frequency, the third sets the gain
     *  ([HackRfRx]), and two more may hold the old gain. At the full rate a read is half that: twice the reads, or the first
     *  2 ms of a look came at the old gain. */
    override val settleReads get() = if (rx.halved) 5 else 9

    private var intf: UsbInterface? = null
    private var bulk: UsbBulkIn? = null
    private var ctlFailRun = 0
    private val rx = HackRfRx(log, manual, set = ::sendGains)
    private var wide = ByteArray(0)
    /** The USB API version (bcdDevice): from 1.06 the firmware counts the samples it dropped. */
    private var api = 0
    private var tunes = 0; private var tuneFails = 0; private var shortReads = 0
    private var began = 0L; private var summaryAt = 0L
    private val mode = HackRfMode({ setTransceiver(if (it) MODE_RECEIVE else MODE_OFF) }, ::m0State,
        { try { Thread.sleep(it) } catch (_: InterruptedException) { Thread.currentThread().interrupt() } }, log)
    private val pulse = HackRfPulse({ rx.rawRate }, { rx.queued })
    /** When the sample clock was last set again because it ran too fast. */
    private var clockFixedAt = 0L
    @Volatile override var fault: String? = null; private set

    override fun open(): Boolean {
        val i = (0 until device.interfaceCount).map { device.getInterface(it) }.firstOrNull { f ->
            (0 until f.endpointCount).any { f.getEndpoint(it).let { e -> e.type == UsbConstants.USB_ENDPOINT_XFER_BULK && e.direction == UsbConstants.USB_DIR_IN } }
        } ?: run { log("HackRF: no bulk IN endpoint"); return false }
        if (!conn.claimInterface(i, true)) { log("HackRF: couldn't claim the USB interface"); return false }
        intf = i
        bulk = UsbBulkIn(conn, (0 until i.endpointCount).map { i.getEndpoint(it) }
            .first { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_IN }, label, log) { lost = true }
        api = runCatching { conn.rawDescriptors }.getOrNull()?.takeIf { it.size >= 14 }?.let { (it[13].toInt() and 0xff shl 8) or (it[12].toInt() and 0xff) } ?: 0
        val id = ByteArray(1)
        val board = if (ctlIn(BOARD_ID_READ, 0, 0, id) == 1) id[0].toInt() and 0xff else -1
        val ver = ByteArray(64).let { b -> val n = ctlIn(VERSION_STRING_READ, 0, 0, b); if (n > 0) String(b, 0, n, Charsets.US_ASCII) else "?" }
        log("HackRF: board ${BOARDS[board] ?: "id $board"}, firmware $ver, USB API ${"%x.%02x".format(api shr 8, api and 0xff)}")
        if (board < 0) return false
        mode.stop()
        ctlOut(AMP_ENABLE, 0, 0)       // RF amplifier off: protects the front end from strong signals nearby
        ctlOut(ANTENNA_ENABLE, 0, 0)   // no bias power on the antenna port
        setSampleRate(2_048_000)
        setGain(297)
        tune(100_000_000L)
        mode.start()
        began = System.nanoTime(); summaryAt = began + 5_000_000_000L
        if (ctlErrors + tunerWriteFails > 0) log("HackRF: $ctlErrors requests failed and $tunerWriteFails settings not taken while starting")
        return !lost
    }

    override fun close() {
        if (lost) return
        logSummary()
        powerDown()
        intf?.let { runCatching { conn.releaseInterface(it) } }
    }

    private fun powerDown() {
        mode.stop()
        if (ampOn) ctlOut(AMP_ENABLE, 0, 0)
        if (biasTee) setBiasTee(false) // no power left on the antenna once the scan is over
    }

    /**
     * Sample rate in Hz, with the baseband filter set to the widest that fits it. The chip's floor is 2 MS/s and its
     * narrowest filter 1.75 MHz: under 8 MS/s it runs at twice the rate and [HackRfRx] filters and halves it.
     */
    override fun setSampleRate(rate: Int) = mode.whileOff {
        val twice = rate < 8_000_000
        val raw = (if (twice) rate * 2 else rate).coerceIn(2_000_000, 20_000_000)
        val out = if (twice) raw / 2 else raw
        val p = ByteArray(8)
        le32(p, 0, raw); le32(p, 4, 1) // freq_hz, divider
        val ok = ctlOutData(SAMPLE_RATE_SET, 0, 0, p) == p.size
        val bw = FILTERS.lastOrNull { it <= out * 3L / 4 } ?: FILTERS.first()
        val filter = ctlOut(BASEBAND_FILTER_BANDWIDTH_SET, bw and 0xffff, bw ushr 16) >= 0
        if (sampleRate != out || !ok || !filter) log("HackRF: $out S/s from $raw${if (ok) "" else " - not taken"}, filter $bw Hz${if (filter) "" else " - not taken"}")
        if (ok) { sampleRate = out; rx.halved = twice; rx.rawRate = raw * 2; rx.restart(); pulse.restart() }
    }

    @Volatile override var ppm = 0.0

    /** The antenna port's 3.3 V (libhackrf's hackrf_set_antenna_enable). */
    override fun setBiasTee(on: Boolean): Boolean {
        val ok = ctlOut(ANTENNA_ENABLE, if (on) 1 else 0, 0) >= 0
        if (ok) biasTee = on
        return ok
    }
    private var biasTee = false

    override fun tune(hz: Long): Boolean {
        if (hz !in MIN_HZ..MAX_HZ) return false
        val at = SdrDevice.corrected(hz, ppm)
        val p = ByteArray(8)
        le32(p, 0, (at / 1_000_000).toInt()); le32(p, 4, (at % 1_000_000).toInt())
        val ok = ctlOutData(SET_FREQ, 0, 0, p) == p.size
        tunes++
        if (ok) rx.tuned(hz) else { tunerWriteFails++; if (++tuneFails <= 5) log("HackRF: a retune failed") }
        return ok
    }

    /** A wish on the RTL-SDR's scale: [HackRfRx] finds the HackRF's own gain, higher or lower by as much as this is. */
    override fun setGain(tenthsDb: Int) = rx.request(tenthsDb)
    override fun gainDb(tenthsDb: Int) = (rx.gains?.db ?: (tenthsDb / 10)).toDouble()

    private fun sendGains(g: HackRfRx.Gains): Boolean {
        val r = ByteArray(1)
        val lna = ctlIn(SET_LNA_GAIN, 0, g.lna, r) == 1 && r[0].toInt() != 0
        val vga = ctlIn(SET_VGA_GAIN, 0, g.vga, r) == 1 && r[0].toInt() != 0
        val amp = g.amp == ampOn || ctlOut(AMP_ENABLE, if (g.amp) 1 else 0, 0) >= 0
        if (amp) ampOn = g.amp
        return (lna && vga && amp).also { if (!it) tunerWriteFails++ }
    }
    private var ampOn = false

    override fun resetBuffer() {
        mode.stop()
        mode.start()
        rx.restart(); pulse.restart()
    }

    /** After every read, [n] its raw bytes. A silent stream is restarted, then opened again from scratch (it used to be waited on for minutes). */
    private fun check(n: Int) {
        if (lost) return
        val now = System.nanoTime()
        when (pulse.read(n, now)) {
            HackRfPulse.Fault.SILENT -> { log("HackRF: no samples for 3 s - restarting its receiver"); resetBuffer() }
            HackRfPulse.Fault.DEAD -> { log("HackRF: no samples for 10 s - starting over"); logSummary(); powerDown(); lost = true }
            HackRfPulse.Fault.FAST -> {
                val again = clockFixedAt != 0L && now - clockFixedAt < 10_000_000_000L
                log("HackRF: samples come faster than the rate asked for, its sample clock is wrong - " + if (again) "giving up until it's opened again" else "setting it again")
                if (again) { fault = "its sample clock is wrong · unplug it and plug it back in"; logSummary(); powerDown(); lost = true }
                else { clockFixedAt = now; setSampleRate(sampleRate) }
            }
            null -> {}
        }
    }

    override fun read(buf: ByteArray, len: Int): Int {
        val b = bulk ?: return -1
        val want = if (rx.halved) len * 2 else len
        if (wide.size < want) wide = ByteArray(want)
        val n = b.read(wide, want)
        check(n)
        if (n <= 0) { shortReads++; return n }
        summaryDue()
        return rx.process(wide, n, buf)
    }

    /** At 7.7 MB/s the HackRF's own buffers last a few ms: with one read at a time, samples went missing whenever the phone was late. */
    override fun openStream(size: Int): SdrDevice.Stream? {
        if (lost) return null
        val count = if (size <= 16_384) 32 else 8
        val s = bulk?.openStream(size, count) ?: return null
        rx.queued = size * count
        val raw = ByteArray(size)
        return object : SdrDevice.Stream {
            override fun read(buf: ByteArray): Int {
                var got = 0
                repeat(if (rx.halved) 2 else 1) {
                    val n = s.read(raw)
                    check(n)
                    if (n <= 0) { shortReads++; return if (n < 0) n else got }
                    got += rx.process(raw, n, buf, got)
                }
                summaryDue()
                return got
            }
            override fun close() { rx.queued = 0; s.close() }
        }
    }

    private fun summaryDue() {
        val now = System.nanoTime()
        if (now < summaryAt) return
        summaryAt = now + 60_000_000_000L
        logSummary()
    }

    /** One line that tells no signal, overload, lost samples and refused settings apart. */
    private fun logSummary() {
        log("HackRF after ${(System.nanoTime() - began) / 1_000_000_000L} s: $sampleRate S/s, ${rx.summary()}, $tunes retunes ($tuneFails failed), " +
            "$shortReads reads without samples, ${pulse.percent()}% of the samples due lately, $ctlErrors requests failed, $tunerWriteFails settings not taken, ${dropped()}")
    }

    /** What the firmware says it dropped (hackrf_get_m0_state) since the stream last started. */
    private fun dropped(): String {
        val b = m0() ?: return "this firmware doesn't count dropped samples"
        return "${u32(b, 16)} gaps in the samples, the longest ${u32(b, 20)} bytes"
    }

    /** The firmware's own view of the sample stream (hackrf_get_m0_state), read from its memory only: safe at any time. */
    private fun m0(): ByteArray? = ByteArray(40).takeIf { api >= 0x0106 && conn.controlTransfer(IN, GET_M0_STATE, 0, 0, it, it.size, TIMEOUT) == it.size }
    private fun m0State() = m0()?.let { HackRfMode.State(u32(it, 4), u32(it, 8)) }
    private fun u32(b: ByteArray, at: Int) = (0..3).sumOf { (b[at + it].toLong() and 0xff) shl (8 * it) }

    private fun setTransceiver(mode: Int) { ctlOut(SET_TRANSCEIVER_MODE, mode, 0) }

    /** Counts failed control transfers; a long unbroken run of them means the HackRF is gone. */
    private fun ctl(result: Int): Int {
        if (result < 0) { ctlErrors++; if (++ctlFailRun >= LOST_AFTER_FAILS) lost = true } else ctlFailRun = 0
        return result
    }
    private fun ctlOut(req: Int, value: Int, index: Int) = ctl(conn.controlTransfer(OUT, req, value, index, null, 0, TIMEOUT))
    private fun ctlOutData(req: Int, value: Int, index: Int, data: ByteArray) =
        ctl(conn.controlTransfer(OUT, req, value, index, data, data.size, TIMEOUT))
    private fun ctlIn(req: Int, value: Int, index: Int, data: ByteArray) =
        ctl(conn.controlTransfer(IN, req, value, index, data, data.size, TIMEOUT))

    private fun le32(b: ByteArray, at: Int, v: Int) {
        b[at] = v.toByte(); b[at + 1] = (v shr 8).toByte(); b[at + 2] = (v shr 16).toByte(); b[at + 3] = (v shr 24).toByte()
    }

    companion object {
        /** HackRF One, Jawbreaker and rad1o (Great Scott Gadgets' USB vendor ID). */
        private val IDS = setOf(0x1d50 to 0x6089, 0x1d50 to 0x604b, 0x1d50 to 0xcc15)
        fun isHackRf(vid: Int, pid: Int) = (vid to pid) in IDS

        /** A PortaPack in its own menu (Mayhem firmware's USB serial port): a HackRF only once HackRF mode is chosen on it. */
        fun isPortaPackMenu(vid: Int, pid: Int) = vid == 0x1d50 && pid == 0x6018

        const val MIN_HZ = 1_000_000L
        const val MAX_HZ = 6_000_000_000L

        // libhackrf vendor requests (hackrf_vendor_request).
        private const val SET_TRANSCEIVER_MODE = 1
        private const val SAMPLE_RATE_SET = 6
        private const val BASEBAND_FILTER_BANDWIDTH_SET = 7
        private const val BOARD_ID_READ = 14
        private const val VERSION_STRING_READ = 15
        private const val SET_FREQ = 16
        private const val AMP_ENABLE = 17
        private const val SET_LNA_GAIN = 19
        private const val SET_VGA_GAIN = 20
        private const val ANTENNA_ENABLE = 23
        private const val GET_M0_STATE = 41
        private const val MODE_OFF = 0
        private const val MODE_RECEIVE = 1

        private const val OUT = 0x40 // vendor, host to device
        private const val IN = 0xC0  // vendor, device to host
        private const val TIMEOUT = 500
        private const val LOST_AFTER_FAILS = 6

        /** MAX2837 baseband filter bandwidths (libhackrf max2837_ft). */
        private val FILTERS = listOf(1_750_000, 2_500_000, 3_500_000, 5_000_000, 5_500_000, 6_000_000, 7_000_000, 8_000_000,
            9_000_000, 10_000_000, 12_000_000, 14_000_000, 15_000_000, 20_000_000, 24_000_000, 28_000_000)
        private val BOARDS = mapOf(0 to "Jellybean", 1 to "Jawbreaker", 2 to "HackRF One", 3 to "rad1o",
            4 to "HackRF One r9", 5 to "HackRF Pro")
    }
}
