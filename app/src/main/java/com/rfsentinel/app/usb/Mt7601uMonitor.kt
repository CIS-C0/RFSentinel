package com.rfsentinel.app.usb

/*
 * Receive-only monitor mode for MediaTek's 2.4 GHz MT7601U, from the OpenBSD driver sys/dev/usb/if_mtw.c with if_mtwvar.h
 * and sys/dev/ic/mtwreg.h (Copyright (c) 2007-2010 Damien Bergamini, 2013-2014 Kevin Lo, 2021 James Hastings; ISC licence,
 * see NOTICE.md). No frame is ever queued, the auto-responder and the beacon timer stay off, and transmit power, rates, keys
 * and the calibrations of the transmitter are left out.
 */

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import java.io.IOException

internal class Mt7601uMonitor {
    @Volatile var running = false; private set
    @Volatile private var stop = false

    private val frames = MonitorFrames()
    private var hop = UsbWifi.HOP_24
    private val freshMs get() = (hop.size * DWELL_MS * 9 / 5).coerceAtLeast(3000L)

    fun abort() { stop = true }

    /** Registers and the chip's processor over USB. A failed transfer throws, so a read-modify-write never writes back a made-up value. */
    private inner class Link(private val conn: UsbDeviceConnection, private val cmd: UsbEndpoint) {
        private fun check(ok: Boolean, what: String) { if (!ok) { errors++; throw IOException("$what failed (unplugged?)") } }
        fun request(req: Int, value: Int, index: Int, data: ByteArray? = null) =
            check(conn.ctl3(0x40, req, value, index, data, data?.size ?: 0, 1000) == (data?.size ?: 0), "request 0x%02x at 0x%04x".format(req, index))
        private fun read(req: Int, a: Int): Int {
            val b = ByteArray(4)
            check(conn.ctl3(0xC0, req, 0, a, b, 4, 1000) == 4, "register read 0x%04x".format(a))
            return Rtl8822bTables.le32(b, 0)
        }
        fun rd(a: Int) = read(READ_REGION, a)
        /** Low half first: the bit that starts a radio or baseband access is in the high half. */
        fun wr(a: Int, v: Int) { request(WRITE_2, v and 0xffff, a); request(WRITE_2, v ushr 16, a + 2) }
        fun cfgRd(a: Int) = read(READ_CFG, a)
        fun cfgWr(a: Int, v: Int) = request(WRITE_CFG, 0, a, words(v))
        fun send(b: ByteArray) = check(conn.bulkTransfer(cmd, b, b.size, 2000) == b.size, "bulk transfer of ${b.size} B")
    }

    /** Failed register accesses and bulk transfers (an unplugged or stalled adapter), for the log. */
    @Volatile private var errors = 0

    fun run(ctx: Context, device: UsbDevice, chipName: String, onStatus: (String) -> Unit, onFrame: (List<MonitorSighting>) -> Unit) {
        if (running) return
        running = true; stop = false; frames.clear(); errors = 0
        val mgr = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        val conn = mgr.openDevice(device) ?: run { onStatus("$chipName: couldn't reopen adapter"); running = false; return }
        var radio: Mt7601uRadio? = null
        try {
            val intf = BulkRx.wifiInterface(device)
            BulkRx.claim(TAG, conn, intf) { stop }
            val rx = BulkRx.inEndpoint(intf)
            val cmd = (0 until intf.endpointCount).map { intf.getEndpoint(it) }
                .firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_OUT }
            if (rx == null || cmd == null) { UsbWifi.log("$TAG: bulk endpoints missing"); onStatus("$chipName: no RX / command endpoint"); return }
            UsbWifi.log("=== $TAG bring-up (mtw) === RX EP=0x%02x, command EP=0x%02x".format(rx.address, cmd.address))
            val t0 = System.currentTimeMillis()
            val link = Link(conn, cmd)
            val r = Mt7601uRadio(link::rd, link::wr, { id, payload -> link.send(command(id, payload)) }).also { radio = it }

            onStatus("$chipName · powering on…")
            val ver = r.chip()
            UsbWifi.log("$TAG: ASIC_VERSION 0x%08x".format(ver))
            if (ver ushr 16 != 0x7601) { onStatus("$chipName: this MediaTek chip (%04x) isn't supported yet".format(ver ushr 16)); return }
            r.wlanOn()

            onStatus("$chipName · loading firmware…")
            val fw = Firmware.read(ctx, FIRMWARE)
            // A first upload can stall right after plug-in; the second goes through after a reset, as on the MT7612U.
            val first = runCatching { loadFirmware(link, fw) }
            if (first.isFailure) {
                if (stop) throw IOException("stopped")
                UsbWifi.log("$TAG: firmware didn't load - ${UsbWifi.describe(first.exceptionOrNull()!!)} - resetting and trying again")
                runCatching { link.request(RESET, 1, 0) }
                r.sleep(1000); r.wlanOn()
                loadFirmware(link, fw)
            }

            onStatus("$chipName · starting radio…")
            r.readEeprom()
            if (stop) throw IOException("stopped")
            r.start(hop[0])
            UsbWifi.log("$TAG: started in ${System.currentTimeMillis() - t0} ms - ${r.state()}, USB errors $errors - monitor live ch ${hop[0]}")
            onStatus("$chipName · live · 2.4 GHz monitor")
            rxLoop(conn, rx, r, chipName, onFrame, onStatus)
        } catch (e: Exception) {
            if (stop) UsbWifi.log("$TAG: stopped during bring-up")
            else {
                UsbWifi.log("$TAG: bring-up error - ${UsbWifi.describe(e)}")
                onStatus("$chipName: error · ${e.message} - unplug the adapter and plug it back in")
            }
        } finally {
            // Scanning stopped, adapter still plugged in: receiver and radio off, so it stops drawing on the battery.
            if (stop && !UsbCtl.gone) runCatching { radio?.off() }
            runCatching { conn.close() }
            running = false
        }
    }

    /** mtw_load_microcode: the image (its interrupt vectors apart) in blocks, then the vectors, which start it. */
    private fun loadFirmware(link: Link, fw: ByteArray) {
        val len = codeLength(fw)
        if (link.cfgRd(DMA_ADDR) == 1) { UsbWifi.log("$TAG: firmware already running"); return }
        link.wr(FCE_PDMA, 0); link.wr(FCE_PSE_CTRL, 0)
        link.wr(Mt7601uRadio.USB_DMA_CFG, Mt7601uRadio.USB_TX_EN or Mt7601uRadio.USB_RX_EN)
        link.wr(FCE_PSE_CTRL, 1); link.wr(TX_CPU_FCE_BASE, 0x400230); link.wr(TX_CPU_FCE_MAX_COUNT, 1)
        link.wr(MCU_FW_IDX, 1); link.wr(FCE_PDMA, 0x44); link.wr(FCE_SKIP_FS, 3)
        var at = 0
        while (at < len) {
            if (stop) throw IOException("stopped")
            val n = minOf(len - at, FW_BLOCK)
            link.cfgWr(DMA_ADDR, IVB + at); link.cfgWr(DMA_LEN, n shl 16)
            link.send(packet(TO_MCU, fw.copyOfRange(FW_HEADER + IVB + at, FW_HEADER + IVB + at + n)))
            link.wr(MCU_FW_IDX, link.rd(MCU_FW_IDX) + 1) // counted up, as Mt7612uMonitor: the source writes it back unchanged
            at += n
        }
        link.request(RESET, 0x12, 0, fw.copyOfRange(FW_HEADER, FW_HEADER + IVB))
        val end = System.currentTimeMillis() + 3000
        while (link.cfgRd(DMA_ADDR) and 1 == 0) {
            if (stop) throw IOException("stopped")
            if (System.currentTimeMillis() > end) throw IOException("firmware didn't start")
            try { Thread.sleep(20) } catch (_: InterruptedException) {}
        }
        val v = Rtl8822bTables.le32(fw, 8)
        UsbWifi.log("$TAG: firmware running, $len B, build %04x version %04x".format(v and 0xffff, v ushr 16))
    }

    private fun rxLoop(conn: UsbDeviceConnection, ep: UsbEndpoint, radio: Mt7601uRadio, chipName: String,
                       onFrame: (List<MonitorSighting>) -> Unit, onStatus: (String) -> Unit) {
        var at = 0
        var hopAt = System.currentTimeMillis()
        var missedTunes = 0
        val stats = BulkRx.Stats(TAG)
        val revival = Revival(TAG)
        val total = BulkRx.run(TAG, conn, ep, 8, RX_SIZE, { stop || UsbCtl.gone }, { b, n ->
            stats.transfer(n); revival.data()
            stats.sample("$n bytes, DMA header + RXWI", b, 0, minOf(n, DMA_HEADER + 16))
            forEachFrame(b, n, onBad = { crc -> if (crc) stats.badChecksum++ else stats.malformed++ }) { s, e, raw ->
                val rssi = radio.signal(raw)
                stats.frame(rssi)
                frames.frame(b, s, e, hop[at], rssi)
            }
        }, onDeaf = { ms ->
            revival.deaf(ms, { radio.state() }) { radio.start(hop[at]); true }
            hopAt = System.currentTimeMillis()
        }) { now ->
            stats.maybeLog(now) {
                val (aps, clients) = frames.live(now, freshMs)
                "ch ${hop[at]}, $aps access points, $clients devices, USB errors $errors, missed tunes $missedTunes"
            }
            frames.report(freshMs, now, onFrame)
            val lock = AntennaCheck.lockIndex(hop) // antenna check: hold the reference's channel
            if (lock >= 0 && lock == at) AntennaCheck.holding = hop[lock]
            if (if (lock >= 0) lock != at else now - hopAt > DWELL_MS) {
                if (lock < 0 && at + 1 >= hop.size) hop = UsbWifi.hops(UsbWifi.HOP_24) // its share, with other adapters running
                at = if (lock >= 0) lock else (at + 1) % hop.size
                runCatching { radio.tune(hop[at]) }.onFailure { missedTunes++ }
                val (aps, clients) = frames.live(now, freshMs)
                onStatus("$chipName · live · $aps access points · $clients devices · ch ${hop[at]}${revival.note}")
                hopAt = System.currentTimeMillis() // the dwell starts once the retune is done
            }
        }
        frames.emit(freshMs, onFrame)
        UsbWifi.log("$TAG: RX loop stopped ($total B)")
    }

    companion object {
        private const val TAG = "MT7601U"
        internal const val FIRMWARE = "mt7601u.bin"
        private const val DWELL_MS = 350L
        private const val RX_SIZE = 16 * 1024

        // Vendor requests.
        private const val RESET = 0x01; private const val WRITE_2 = 0x02; private const val READ_REGION = 0x07
        private const val WRITE_CFG = 0x46; private const val READ_CFG = 0x47

        // Firmware upload.
        private const val DMA_ADDR = 0x0230; private const val DMA_LEN = 0x0234
        private const val FCE_PSE_CTRL = 0x0800; private const val TX_CPU_FCE_BASE = 0x09a0; private const val TX_CPU_FCE_MAX_COUNT = 0x09a4
        private const val MCU_FW_IDX = 0x09a8; private const val FCE_PDMA = 0x09c4; private const val FCE_SKIP_FS = 0x0a6c
        private const val FW_HEADER = 32; private const val IVB = 0x40; private const val FW_BLOCK = 0x2000

        /** Where a packet goes (mtw_txd flags): the chip's processor, as data or as a command. */
        private const val TO_MCU = 2 shl 11; private const val COMMAND = 1 shl 14

        internal const val DMA_HEADER = 4; private const val RXWI = 28; private const val TRAILER = 4
        private const val CRC_ERROR = 1 shl 8; private const val L2_PAD = 1 shl 14

        internal fun words(vararg w: Int) = ByteArray(w.size * 4) { (w[it / 4] ushr (8 * (it % 4))).toByte() }

        /** | length, flags | payload | 4 bytes of padding |. */
        private fun packet(flags: Int, payload: ByteArray) = words(payload.size or (flags shl 16)) + payload + ByteArray(4)
        /** mtw_mcu_cmd: sequence number 0, so the processor sends no answer. */
        internal fun command(id: Int, payload: ByteArray) = packet(COMMAND or TO_MCU or (id shl 4), payload)

        /** Bytes of code after the header and the interrupt vectors; throws when [fw] isn't a whole MT7601U image. */
        internal fun codeLength(fw: ByteArray): Int {
            if (fw.size <= FW_HEADER + IVB) throw IOException("$FIRMWARE is damaged")
            val ilm = Rtl8822bTables.le32(fw, 0); val dlm = Rtl8822bTables.le32(fw, 4)
            if (ilm <= IVB || dlm != 0 || ilm != fw.size - FW_HEADER) throw IOException("$FIRMWARE is damaged")
            return ilm - IVB
        }

        /**
         * Frames in one bulk transfer, each | DMA header (4: length) | RXWI (28) | 802.11 header | pad (2, when flagged) | body | 4 bytes |.
         * The pad is removed in place (the header moves up 2 bytes). [onFrame] gets the frame's [start, end) and the raw signal
         * byte; [onBad] hears about the skipped ones: true for a bad checksum, false for a malformed one.
         */
        internal fun forEachFrame(b: ByteArray, n: Int, onBad: (Boolean) -> Unit = {}, onFrame: (Int, Int, Int) -> Unit) {
            if (n < DMA_HEADER + RXWI + TRAILER) { onBad(false); return }
            var off = 0
            while (n - off > DMA_HEADER + TRAILER) {
                val dma = Rtl8822bTables.le32(b, off) and 0x3fff
                if (dma == 0 && off > 0) return // padding after the last frame
                if (dma == 0 || dma and 3 != 0 || off + DMA_HEADER + dma + TRAILER > n) { onBad(false); return }
                frame(b, off + DMA_HEADER, dma, onBad, onFrame)
                off += DMA_HEADER + dma + TRAILER
            }
        }

        private fun frame(b: ByteArray, wi: Int, dma: Int, onBad: (Boolean) -> Unit, onFrame: (Int, Int, Int) -> Unit) {
            if (dma < RXWI + 10) { onBad(false); return }
            val flags = Rtl8822bTables.le32(b, wi)
            if (flags and CRC_ERROR != 0) { onBad(true); return }
            val len = (Rtl8822bTables.le32(b, wi + 4) ushr 16) and 0xfff
            val pad = if (flags and L2_PAD != 0) 2 else 0
            var at = wi + RXWI
            if (len < 10 || RXWI + len + pad > dma) { onBad(false); return }
            // ACK, CTS, RTS, PS-Poll: no sender worth showing. Anything else this short is damaged.
            if (len < 24) { if ((b[at].toInt() shr 2) and 3 != 1) onBad(false); return }
            if (pad != 0) {
                System.arraycopy(b, at, b, at + pad, Mt7612uMonitor.headerLength(b, at).coerceAtMost(len))
                at += pad
            }
            onFrame(at, at + len, b[wi + 12].toInt() and 0xff)
        }
    }
}

/** The chip's set-up and channel tuning over its registers ([rd], [wr]) and commands to its processor ([mcu]: number, payload). */
internal class Mt7601uRadio(private val rd: (Int) -> Int, private val wr: (Int, Int) -> Unit, private val mcu: (Int, ByteArray) -> Unit,
                            private val log: (String) -> Unit = UsbWifi::log) {

    /** From the adapter's EEPROM: crystal trim, amplifier gain and signal offset (dB). */
    var crystal = 0; private set
    var lna = 0; private set
    var rssiOffset = 0; private set

    private fun set(a: Int, clear: Int, bits: Int) = wr(a, (rd(a) and clear.inv()) or bits)

    private fun await(what: String, tries: Int, stepMs: Int, ok: () -> Boolean) {
        repeat(tries) { if (ok()) return; sleep(stepMs) }
        throw IOException("$what timed out")
    }

    /** ASIC version once the chip answers; the last answer if it never does. */
    fun chip(): Int {
        var v = 0
        for (i in 0 until 100) { v = rd(ASIC_VER); if (v != 0 && v != -1) break; sleep(10) }
        return v
    }

    /** mtw_wlan_enable. */
    fun wlanOn() {
        val v = (rd(WLAN_CTRL) and 0x2.inv()) or 0x1
        wr(WLAN_CTRL, v); sleep(2)
        wr(WLAN_CTRL, v or 0x2); sleep(2) // clock
        set(OSC_CTRL, 0, 1 shl 31)
        set(OSC_CTRL, 0, 1 shl 30) // calibrate the oscillator
    }

    fun readEeprom() {
        fun signed(v: Int) = v.toByte().toInt()
        runCatching {
            crystal = (efuse(0x3a) and 0xff).let { if (it == 0xff) 0 else it }
            lna = (efuse(0x44) and 0xff).let { if (it == 0xff) 0 else signed(it) }
            rssiOffset = signed(efuse(0x46)).takeIf { it in -10..10 } ?: 0
        }.onFailure { log("$TAG: EEPROM unreadable - ${UsbWifi.describe(it)} (continuing with defaults)") }
        log("$TAG: crystal 0x%02x, LNA gain %d, signal offset %d".format(crystal, lna, rssiOffset))
    }

    /** mtw_efuse_read_2: the 16-bit word at byte address [a]; 0xffff when unwritten. */
    private fun efuse(a: Int): Int {
        wr(EFUSE_CTRL, (rd(EFUSE_CTRL) and 0x03ff00c0.inv()) or ((a and 0xf.inv()) shl 16) or (1 shl 30))
        var v = 0
        await("EEPROM", 100, 1) { v = rd(EFUSE_CTRL); v and (1 shl 30) == 0 }
        if (v and 0x3f == 0x3f) return 0xffff
        return (rd(EFUSE_DATA0 + (a and 0xc)) ushr (8 * (a and 2))) and 0xffff
    }

    /** mtw_init and mtw_txrx_enable, receive side: the radio up and listening on [ch]. Also run again when nothing is heard. */
    fun start(ch: Int) {
        set(WPDMA_GLO_CFG, 0x5, 0) // still on when the radio is brought up again
        await("DMA idle", 100, 1) { rd(WPDMA_GLO_CFG) and 0x0a == 0 }
        wr(WPDMA_GLO_CFG, (rd(WPDMA_GLO_CFG) and 0xff0) or TX_WB_DDONE)
        wr(MAC_SYS_CTRL, 0x3) // MAC and baseband reset
        wr(USB_DMA_CFG, 0)
        wr(MAC_SYS_CTRL, 0)
        pairs(Mt7601uTables.MAC, wr)
        await("MAC idle", 100, 1) { rd(MAC_STATUS) and 0x3 == 0 }
        wr(PROT_AUTO_TX_CFG, 0x00830083)
        set(FCE_L2_STUFF, 0x10, 0)
        wr(BBP_CSR, 0); wr(H2M_MAILBOX, 0)
        set(BCN_TIME_CFG, 0x00190000, 0) // beacon and its timers off
        set(US_CYC_CNT, 0xff, 0x1e)
        set(CMB_CTRL, (1 shl 18) or (1 shl 14), 0)
        val clear = (1 shl 19) or (1 shl 20) or (1 shl 25)
        wr(USB_DMA_CFG, USB_TX_EN or USB_RX_EN or USB_RX_AGG_EN or clear); sleep(50)
        set(USB_DMA_CFG, clear, 0)
        mcu(CMD_RADIO, Mt7601uMonitor.words(0x31, 0, 0, 0)) // radio on

        pairs(Mt7601uTables.RF0) { a, v -> rfWrite(0, a, v) }
        pairs(Mt7601uTables.RF4) { a, v -> rfWrite(4, a, v) }
        pairs(Mt7601uTables.RF5) { a, v -> rfWrite(5, a, v) }
        rfWrite(0, 12, crystal)
        await("baseband", 20, 1) { bbpRead(0).let { it != 0 && it != 0xff } }
        bbpWrite(3, 0); bbpWrite(105, 0)
        pairs(Mt7601uTables.BBP) { a, v -> bbpWrite(a, v) }

        // mt7601_rf_setup without calibrations 4, 5, 8 and 9: those are the transmitter's, or use its test tones.
        calibrate(1, 0); sleep(100)
        vco()
        rxDc()
        calibrate(6, 1); calibrate(6, 0)
        set(LDO_CFG0, 1 shl 4, 1 shl 2)
        rxDc()
        tune(ch)

        wr(MAC_SYS_CTRL, MAC_TX_EN)
        await("DMA idle", 200, 1) { rd(WPDMA_GLO_CFG) and 0x0a == 0 }
        set(WPDMA_GLO_CFG, 0, 0x5 or TX_WB_DDONE)
        // Several frames in one USB transfer: up to 2 KB, or after 128 x 33 ns.
        wr(USB_DMA_CFG, USB_TX_EN or USB_RX_EN or USB_RX_AGG_EN or (2 shl 8) or 128)
        // Every management and data frame with a good checksum, whoever it's for; no control frames.
        wr(RX_FILTER, RX_FILTER_MONITOR)
        // As the driver and this app's other MediaTek ones: both halves on. With nothing queued and the auto-responder off, only the receiver works.
        wr(MAC_SYS_CTRL, MAC_TX_EN or MAC_RX_EN)
    }

    /** Receiver and radio off. */
    fun off() {
        set(WPDMA_GLO_CFG, 0x5, 0)
        wr(USB_DMA_CFG, USB_TX_EN) // the last command still has to get through
        wr(MAC_SYS_CTRL, 0)
        mcu(CMD_RADIO, Mt7601uMonitor.words(0x30, 1, 0, 0)); sleep(10)
    }

    fun state() = "SYS_CTRL 0x%08x RX_FILTER 0x%08x AUTO_RSP 0x%08x USB_DMA 0x%08x WPDMA 0x%08x MAC_STATUS 0x%08x".format(
        rd(MAC_SYS_CTRL), rd(RX_FILTER), rd(AUTO_RSP_CFG), rd(USB_DMA_CFG), rd(WPDMA_GLO_CFG), rd(MAC_STATUS))

    /** mtw_set_chan, 20 MHz, without the transmit power. The band part is set again each time, as the driver does. */
    fun tune(ch: Int) {
        set(TX_BAND_CFG, 0x7, 0x4)
        set20MHz()
        bbpWrite(69, 0x12); bbpWrite(91, 0x07)
        bbpIndexed(0x23, 0x17); bbpIndexed(0x24, 0x06); bbpIndexed(0x81, 0x12); bbpIndexed(0x83, 0x17)
        rfWrite(5, 8, 0)
        calibrate(6, 0x10001)
        bbpWrite(66, 0x14); bbpIndexed(0x87, 0x18) // gain control's start

        Mt7601uTables.CHANNELS[ch - 1].forEachIndexed { i, v -> rfWrite(0, 17 + i, v) }
        for (a in 62..64) bbpWrite(a, (0x37 - lna) and 0xff)
        vco()
        set20MHz()
        bbpWrite(178, 0xff)
        sleep(1)
    }

    private fun set20MHz() = bbpWrite(4, (bbpRead(4) and 0x18.inv()) or 0x40)
    private fun bbpIndexed(i: Int, v: Int) { bbpWrite(195, i); bbpWrite(196, v) }
    /** The synthesizer finds its frequency. */
    private fun vco() { rfWrite(0, 4, 0x0a); rfWrite(0, 5, 0x20); rfWrite(0, 4, rfRead(0, 4) or 0x80) }
    private fun calibrate(what: Int, v: Int) = mcu(CMD_CALIBRATE, Mt7601uMonitor.words(what, v))

    /** mt7601_rxdc_cal: the receiver's DC offset, with only the receiver on. */
    private fun rxDc() {
        val before = rd(MAC_SYS_CTRL)
        wr(MAC_SYS_CTRL, MAC_RX_EN)
        bbpWrite(158, 0x8d); bbpWrite(159, 0xfc); bbpWrite(158, 0x8c); bbpWrite(159, 0x4c)
        val done = (0 until 20).any { sleep(1); bbpWrite(158, 0x8c); bbpRead(159) == 0x0c }
        if (!done) log("$TAG: receiver DC calibration didn't finish (continuing)")
        wr(MAC_SYS_CTRL, 0)
        bbpWrite(158, 0x8d); bbpWrite(159, 0xe0)
        wr(MAC_SYS_CTRL, before)
    }

    /** dBm out of the RXWI's signal byte (mtw_rssi2dbm); null without a believable reading. */
    fun signal(raw: Int): Int? = if (raw == 0) null else (-12 - rssiOffset + lna - raw).takeIf { it in -110..0 }

    // ---- radio and baseband registers, through their access registers ----

    private fun free(csr: Int, busy: Int) = await(if (csr == RF_CSR) "radio access" else "baseband access", 100, 1) { rd(csr) and busy == 0 }

    private fun rfWrite(bank: Int, reg: Int, v: Int) { free(RF_CSR, RF_KICK); wr(RF_CSR, RF_KICK or (1 shl 30) or (bank shl 14) or (reg shl 8) or v) }
    private fun rfRead(bank: Int, reg: Int): Int {
        free(RF_CSR, RF_KICK); wr(RF_CSR, RF_KICK or (bank shl 14) or (reg shl 8)); free(RF_CSR, RF_KICK)
        return rd(RF_CSR) and 0xff
    }
    private fun bbpWrite(reg: Int, v: Int) { free(BBP_CSR, BBP_KICK); wr(BBP_CSR, BBP_KICK or (reg shl 8) or v) }
    private fun bbpRead(reg: Int): Int {
        free(BBP_CSR, BBP_KICK); wr(BBP_CSR, BBP_KICK or (1 shl 16) or (reg shl 8)); free(BBP_CSR, BBP_KICK)
        return rd(BBP_CSR) and 0xff
    }

    private inline fun pairs(t: IntArray, each: (Int, Int) -> Unit) { for (i in 0 until t.size - 1 step 2) each(t[i], t[i + 1]) }
    fun sleep(ms: Int) = try { Thread.sleep(ms.toLong()) } catch (_: InterruptedException) {}

    companion object {
        private const val TAG = "MT7601U"
        private const val ASIC_VER = 0x0000; private const val CMB_CTRL = 0x0020; private const val EFUSE_CTRL = 0x0024; private const val EFUSE_DATA0 = 0x0028
        private const val OSC_CTRL = 0x0038; private const val LDO_CFG0 = 0x006c; private const val WLAN_CTRL = 0x0080
        private const val WPDMA_GLO_CFG = 0x0208; internal const val USB_DMA_CFG = 0x0238; private const val US_CYC_CNT = 0x02a4
        private const val RF_CSR = 0x0500; private const val FCE_L2_STUFF = 0x080c
        internal const val MAC_SYS_CTRL = 0x1004; private const val BBP_CSR = 0x101c; private const val BCN_TIME_CFG = 0x1114
        private const val MAC_STATUS = 0x1200; private const val TX_BAND_CFG = 0x132c
        internal const val RX_FILTER = 0x1400; internal const val AUTO_RSP_CFG = 0x1404
        private const val PROT_AUTO_TX_CFG = 0x1648; private const val H2M_MAILBOX = 0x7010

        private const val TX_WB_DDONE = 0x40
        private const val MAC_TX_EN = 0x4; private const val MAC_RX_EN = 0x8
        internal const val USB_TX_EN = 1 shl 23; internal const val USB_RX_EN = 1 shl 22; private const val USB_RX_AGG_EN = 1 shl 21
        private const val RF_KICK = 1 shl 31; private const val BBP_KICK = 1 shl 17
        /** Dropped: bad checksums and PHY errors, other protocol versions, control frames. */
        internal const val RX_FILTER_MONITOR = 0x0001ff13
        private const val CMD_RADIO = 20; private const val CMD_CALIBRATE = 31
    }
}
