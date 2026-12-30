package com.rfsentinel.app.usb

/*
 * Receive-only monitor mode for Realtek's 2.4 GHz RTL8188EU / RTL8188EUS, RTL8188FU and RTL8192EU, from the OpenBSD
 * drivers sys/dev/usb/if_urtwn.c and sys/dev/ic/rtwn.c with r92creg.h (Copyright (c) 2010 Damien Bergamini, 2014 Kevin Lo,
 * 2015 Stefan Sperling, 2016 Nathanial Sloss; ISC licence, see NOTICE.md). The transmitter is never enabled, its queues
 * stay paused, and transmit power, rates and the IQ calibration (which sends test tones) are left out.
 */

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import java.io.IOException

/** The chips of this family: their files' prefix, firmware (and its signature), receive chains, and the packet memory's layout. */
internal enum class Rtl8188Chip(val label: String, val tables: String, val firmware: String, val signature: Int, val paths: Int,
                                val highPages: Int, val lowPages: Int, val normalPages: Int, val txPages: Int, val rxBytes: Int) {
    RTL8188EU("RTL8188EU", "rtl8188e", "rtlwifi_rtl8188eufw.bin", 0x88e, 1, 0, 9, 0, 168, 0x2400),
    RTL8188FU("RTL8188FU", "rtl8188f", "rtlwifi_rtl8188fufw.bin", 0x88f, 1, 12, 2, 2, 247, 0x3f80),
    RTL8192EU("RTL8192EU", "rtl8192e", "rtlwifi_rtl8192eu_nic.bin", 0x92e, 2, 16, 16, 16, 248, 0x3fc0)
}

internal class Rtl8188eMonitor(private val chip: Rtl8188Chip) {
    @Volatile var running = false; private set
    @Volatile private var stop = false

    private val tag = chip.label
    private val frames = MonitorFrames()
    private var hop = UsbWifi.HOP_24
    private val freshMs get() = (hop.size * DWELL_MS * 9 / 5).coerceAtLeast(3000L)

    fun abort() { stop = true }

    /** Registers over USB: Realtek's vendor request 0x05, the address in wValue. A failed transfer throws, so a read-modify-write never writes back a made-up value. */
    private inner class Regs(private val conn: UsbDeviceConnection) : JaguarRegs {
        private fun read(a: Int, n: Int): Int {
            val b = ByteArray(n)
            if (conn.ctl3(0xC0, 0x05, a, 0, b, n, 500) != n) { errors++; throw IOException("register read 0x%04x failed (unplugged?)".format(a)) }
            return b.indices.sumOf { (b[it].toInt() and 0xff) shl (8 * it) }
        }
        private fun write(a: Int, v: Int, n: Int) = block(a, ByteArray(n) { (v ushr (8 * it)).toByte() })
        fun block(a: Int, b: ByteArray) {
            if (conn.ctl3(0x40, 0x05, a, 0, b, b.size, 500) != b.size) { errors++; throw IOException("register write 0x%04x failed (unplugged?)".format(a)) }
        }
        override fun r8(a: Int) = read(a, 1)
        override fun r16(a: Int) = read(a, 2)
        override fun r32(a: Int) = read(a, 4)
        override fun w8(a: Int, v: Int) = write(a, v, 1)
        override fun w16(a: Int, v: Int) = write(a, v, 2)
        override fun w32(a: Int, v: Int) = write(a, v, 4)
    }

    /** Failed register reads / writes (an unplugged or stalled adapter), for the log. */
    @Volatile private var errors = 0

    fun run(ctx: Context, device: UsbDevice, chipName: String, onStatus: (String) -> Unit, onFrame: (List<MonitorSighting>) -> Unit) {
        if (running) return
        running = true; stop = false; frames.clear(); errors = 0
        val mgr = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        val conn = mgr.openDevice(device) ?: run { onStatus("$chipName: couldn't reopen adapter"); running = false; return }
        val regs = Regs(conn)
        try {
            val intf = BulkRx.wifiInterface(device)
            BulkRx.claim(tag, conn, intf) { stop }
            val rx = BulkRx.inEndpoint(intf) ?: run { UsbWifi.log("$tag: no bulk-IN endpoint"); onStatus("$chipName: no RX endpoint"); return }
            val outs = (0 until intf.endpointCount).map { intf.getEndpoint(it) }
                .count { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_OUT }
            UsbWifi.log("=== $tag bring-up (urtwn) === RX EP=0x%02x, %d bytes a packet, %d bulk-OUT".format(rx.address, rx.maxPacketSize, outs))
            val t0 = System.currentTimeMillis()
            fun table(name: String) = "${chip.tables}_$name.txt".let { Rtl8822bTables.parseTable(Firmware.read(ctx, it).decodeToString(), it) }
            val radio = Rtl8188eRadio(chip, regs, regs::block, Rtl8188eRadio.Tables(Firmware.read(ctx, chip.firmware), table("mac"), table("phy_reg"),
                table("agc_tab"), List(chip.paths) { table(if (it == 0) "radioa" else "radiob") }), outs, rx.maxPacketSize >= 512)
            radio.readCrystal()
            radio.bringUp { if (stop) throw IOException("stopped") else onStatus("$chipName · $it…") }
            radio.tune(hop[0])
            UsbWifi.log("$tag: started in ${System.currentTimeMillis() - t0} ms - ${radio.state()}, USB errors $errors - monitor live ch ${hop[0]}")
            onStatus("$chipName · live · 2.4 GHz monitor")
            rxLoop(conn, rx, radio, chipName, onFrame, onStatus)
        } catch (e: Exception) {
            if (stop) UsbWifi.log("$tag: stopped during bring-up")
            else {
                UsbWifi.log("$tag: bring-up error - ${UsbWifi.describe(e)}")
                onStatus("$chipName: error · ${e.message} - unplug the adapter and plug it back in")
            }
        } finally {
            // Scanning stopped, adapter still plugged in: receiver and radio off, so it stops drawing on the battery.
            if (stop && !UsbCtl.gone) runCatching { regs.w16(Rtl8188eRadio.CR, 0); regs.w8(Rtl8188eRadio.RF_CTRL, 0) }
            runCatching { conn.close() }
            running = false
        }
    }

    private fun rxLoop(conn: UsbDeviceConnection, ep: UsbEndpoint, radio: Rtl8188eRadio, chipName: String,
                       onFrame: (List<MonitorSighting>) -> Unit, onStatus: (String) -> Unit) {
        var at = 0
        var hopAt = System.currentTimeMillis()
        var missedTunes = 0
        val stats = BulkRx.Stats(tag)
        val revival = Revival(tag)
        val total = BulkRx.run(tag, conn, ep, 8, RX_SIZE, { stop || UsbCtl.gone }, { b, n ->
            stats.transfer(n); revival.data()
            stats.sample("$n bytes, descriptor + signal report", b, 0, minOf(n, DESC + 8))
            forEachFrame(chip, b, n, onBad = { crc -> if (crc) stats.badChecksum++ else stats.malformed++ }) { s, e, rssi ->
                stats.frame(rssi)
                frames.frame(b, s, e, hop[at], rssi)
            }
        }, onDeaf = { ms ->
            revival.deaf(ms, { radio.state() }) { radio.bringUp { }; radio.tune(hop[at]); true }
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
        UsbWifi.log("$tag: RX loop stopped ($total B)")
    }

    companion object {
        private const val DWELL_MS = 350L
        /** The size the chips' receive aggregation is set up for (URTWN_RXBUFSZ). */
        private const val RX_SIZE = 16 * 1024
        internal const val DESC = 24
        /** Longest 802.11 frame kept (an A-MSDU); anything longer is a damaged descriptor. */
        private const val MAX_FRAME = 11454

        /**
         * Frames in one bulk transfer: | descriptor (24) | signal report | 802.11 frame, no checksum |, each aligned to 128 bytes
         * (RTL8188EU) or 8. [onFrame] gets the frame's [start, end) and its signal, null without a reading; [onBad] hears
         * about the skipped ones: true for a bad checksum, false for a malformed one.
         */
        internal fun forEachFrame(chip: Rtl8188Chip, b: ByteArray, n: Int, onBad: (Boolean) -> Unit = {}, onFrame: (Int, Int, Int?) -> Unit) {
            val newer = chip != Rtl8188Chip.RTL8188EU
            val align = if (newer) 7 else 127
            var off = 0
            var left = if (n >= DESC) (le32(b, 8) ushr 16) and 0xff else 0
            do {
                if (off + DESC > n) { if (off == 0) onBad(false); return }
                val d0 = le32(b, off); val d2 = le32(b, off + 8); val d3 = le32(b, off + 12)
                if (if (newer) d2 and 0x10000000 != 0 else d3 and 0xc000 != 0) return // the firmware's own report, not a frame
                val len = d0 and 0x3fff
                val info = ((d0 ushr 16) and 0xf) * 8
                val start = off + DESC + info
                if (len == 0) { if (off == 0) onBad(false); return }
                if (start + len > n) { onBad(false); return }
                when {
                    d0 and 0x4000 != 0 -> onBad(true)
                    len < 24 || len > MAX_FRAME -> onBad(false)
                    else -> onFrame(start, start + len, if (d0 and 0x04000000 != 0 && info >= 6)
                        signal(chip, d3 and (if (newer) 0x7f else 0x3f), b[off + DESC + 4].toInt() and 0xff, b[off + DESC + 5].toInt() and 0xff) else null)
                }
                off = (start + len + align) and align.inv()
            } while (--left > 0)
        }

        /** dBm out of the signal report's quality ([sq], OFDM) or gain ([agc], the 802.11b [rate]s 0-3) byte (rtwn_r88e_get_rssi, rtwn_r88f_get_rssi). */
        internal fun signal(chip: Rtl8188Chip, rate: Int, sq: Int, agc: Int): Int? {
            if (rate > 3) return ((sq shr 1) and 0x7f) - 110
            val lna = agc shr 5; val vga = agc and 0x1f
            if (chip == Rtl8188Chip.RTL8188FU) return when (lna) {
                7 -> if (vga > 27) -100 else -46 - 2 * vga
                5 -> -32 - 2 * vga
                3 -> -20 - 2 * vga
                1 -> -6 - 2 * vga
                else -> null
            }
            // The baseband tables set the high-power 802.11b front end (0x824 bit 9): 6 dB more on gain step 2.
            return if (vga > 27) -94 else CCK_GAIN[lna] - 2 * vga + if (lna == 2) 6 else 0
        }
        private val CCK_GAIN = intArrayOf(20, 14, 10, -4, -16, -22, -38, -40)

        private fun le32(b: ByteArray, i: Int) = Rtl8822bTables.le32(b, i)
    }
}

/** The chip's set-up and channel tuning over its registers ([r]; [block] writes a run of firmware bytes). */
internal class Rtl8188eRadio(private val chip: Rtl8188Chip, private val r: JaguarRegs, private val block: (Int, ByteArray) -> Unit,
                             private val t: Tables, private val bulkOuts: Int, private val highSpeed: Boolean,
                             private val log: (String) -> Unit = UsbWifi::log) {

    /** [mac], [phyReg], [agcTab] and each chain's [radio]: register, value, register, value... */
    class Tables(val firmware: ByteArray, val mac: IntArray, val phyReg: IntArray, val agcTab: IntArray, val radio: List<IntArray>)

    private val tag = chip.label
    private val is88e = chip == Rtl8188Chip.RTL8188EU
    private val is88f = chip == Rtl8188Chip.RTL8188FU
    private val is92e = chip == Rtl8188Chip.RTL8192EU
    private var crystal = 0x20
    /** RF register 0x18 (channel and bandwidth) as the tables leave it, per chain. */
    private val chnlbw = IntArray(chip.paths)

    private fun or8(a: Int, v: Int) = r.w8(a, r.r8(a) or v)
    private fun and8(a: Int, v: Int) = r.w8(a, r.r8(a) and v)
    private fun or16(a: Int, v: Int) = r.w16(a, r.r16(a) or v)
    private fun clear16(a: Int, v: Int) = r.w16(a, r.r16(a) and v.inv())
    private fun or32(a: Int, v: Int) = r.w32(a, r.r32(a) or v)
    private fun clear32(a: Int, v: Int) = r.w32(a, r.r32(a) and v.inv())

    private fun await(what: String, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + 500
        do { if (ok()) return; sleep(1) } while (System.currentTimeMillis() < end)
        throw IOException("$what timed out")
    }

    /** The board's crystal trim, from its efuse (rtwn_efuse_read): only once, before the first power-on. */
    fun readCrystal() {
        val map = runCatching {
            if (is88e) or16(SYS_ISO, 0x8000)               // efuse supply
            if (is88f) clear32(EFUSE_TEST, 0x300)          // the WiFi bank, not Bluetooth's
            Rtl8812auMonitor.Companion.EfuseMap.read(r::r8, r::w8)
        }.onFailure { log("$tag: efuse unreadable - ${UsbWifi.describe(it)}") }.getOrNull()
        crystal = Rtl8812auMonitor.Companion.EfuseMap.crystal(map)
        log("$tag: SYS_CFG 0x%08x, efuse %s, crystal 0x%02x".format(r.r32(SYS_CFG), if (map == null || map.all { it == 0xFF }) "blank" else "read", crystal))
    }

    /** rtwn_init, receive side only. [onStage] hears the steps, and may throw to give up. */
    fun bringUp(onStage: (String) -> Unit) {
        onStage("powering on")
        powerOn()
        dmaInit()
        r.w8(RX_DRVINFO_SZ, 4) // the 32-byte signal report before each frame
        interrupts()
        r.w8(MSR, r.r8(MSR) and 3.inv()) // no network
        rxAggregation()
        r.w16(BCN_CTRL, 0x1010) // clock not taken from beacons
        onStage("loading firmware")
        if (!loadFirmware() && !loadFirmware()) throw IOException("firmware didn't start")
        onStage("starting radio")
        pairs(t.mac) { a, v -> r.w8(a, v) }
        rxFilter() // after the MAC table, which writes the filter's low bytes
        baseband()
        for (path in 0 until chip.paths) radio(path)
        r.w8(TXPAUSE, 0xff)
        r.w16(CR, (r.r16(CR) or CR_MACRXEN) and CR_MACTXEN.inv()) // receiver on, transmitter off: no ACK either
        or32(FPGA0_RFMOD, 0x03000000) // 802.11b and OFDM receivers
        r.w32(CAMCMD, 0xC0000000.toInt()) // no keys
        // LC calibration (rtwn_lc_calib) of the synthesizer.
        rfWrite(0, RF_CHNLBW, rfRead(0, RF_CHNLBW) or 0x08000)
        sleep(100)
        and8(GPIO_MUXCFG, 0x20.inv())
        if (is92e) r.w8(ACLK_MON, 0)
    }

    fun state() = "CR 0x%04x RCR 0x%08x MCUFWDL 0x%08x RFMOD 0x%08x RF0 0x%05x RF18 0x%05x".format(
        r.r16(CR), r.r32(RCR), r.r32(MCUFWDL), r.r32(FPGA0_RFMOD), rfRead(0, 0), rfRead(0, RF_CHNLBW))

    // ---- power (urtwn_r88e_power_on, urtwn_r88f_power_on, urtwn_r92e_power_on) ----

    private fun powerOn() {
        when (chip) {
            Rtl8188Chip.RTL8188EU -> {
                await("power-up") { r.r32(FSMCO) and 0x20000 != 0 }
                and8(SYS_FUNC_EN, 0x03.inv()) // baseband reset
                or8(AFE_XTAL + 2, 0x80)
                clear16(FSMCO, 0x8000)
                clear16(FSMCO, 0x1800)
            }
            Rtl8188Chip.RTL8188FU -> {
                clear16(FSMCO, 0x1800)
                and8(0xc4, 0x10.inv())
                clear16(FSMCO, 0x0400)
                await("power-up") { r.r32(FSMCO) and 0x20000 != 0 }
                clear16(FSMCO, 0x8000)
                clear16(FSMCO, 0x0800)
            }
            Rtl8188Chip.RTL8192EU -> {
                if (r.r32(SYS_CFG) and 0x01000000 != 0) r.w8(LDO_SWR, 0xc3)
                else { r.w32(SWR_CTRL2, (r.r32(SWR_CTRL2) and 0x00f00000.inv()) or 0x00500000); r.w8(LDO_SWR, 0x83) }
                and8(AFE_PLL, 0xfb); clear32(AFE_XTAL_EXT, 0x00000380) // 40 MHz crystal
                and8(AFE_PLL, 0xbf); clear32(AFE_XTAL_EXT, 0x00200000)
                clear16(FSMCO, 0x8000)
                await("power-up") { r.r32(FSMCO) and 0x20000 != 0 }
                clear16(FSMCO, 0x1800)
                or32(FSMCO, 0x10000)
            }
        }
        or16(FSMCO, 0x0100) // MAC on
        await("MAC power-on") { r.r16(FSMCO) and 0x0100 == 0 }
        if (is88e) and8(LPLDO, 0x10.inv())
        if (is88f) r.w8(AFE_LDO, 0x35)
        r.w16(CR, 0)
        or16(CR, 0x063f) // DMA, protocol, scheduler, security and calibration timer blocks
    }

    /** urtwn_dma_init: the packet memory's page list and its split between transmit queues and receive. */
    private fun dmaInit() {
        val boundary = chip.txPages + 1
        if (is88e) {
            fun llt(page: Int, next: Int) {
                r.w32(LLT_INIT, 0x40000000 or (page shl 8) or next)
                await("page list") { r.r32(LLT_INIT) ushr 30 == 0 }
            }
            for (i in 0 until chip.txPages) llt(i, i + 1)
            llt(chip.txPages, 0xff) // end of list
            for (i in boundary until LAST_PAGE_88E) llt(i, i + 1)
            llt(LAST_PAGE_88E, boundary)
        } else {
            or32(AUTO_LLT, 0x10000)
            await("page list") { r.r32(AUTO_LLT) and 0x10000 == 0 }
        }
        val low = if (bulkOuts >= 3) chip.lowPages else 0
        val normal = if (bulkOuts >= 2) chip.normalPages else 0
        r.w8(RQPN_NPQ, normal)
        r.w32(RQPN, 0x80000000.toInt() or ((chip.txPages - low - normal - chip.highPages) shl 16) or (low shl 8) or chip.highPages)
        for (a in intArrayOf(BCNQ_BDNY, MGQ_BDNY, LBK_BF_HD, TRXFF_BNDY, TDECTRL + 1)) r.w8(a, boundary)
        r.w16(TRXDMA_CTRL, (r.r16(TRXDMA_CTRL) and 0x000f) or when { bulkOuts >= 3 -> 0xf5b0; bulkOuts == 2 -> 0xfaf0; else -> 0xfff0 })
        r.w16(TRXFF_BNDY + 2, chip.rxBytes - 1)
        if (!is92e) r.w8(PBP, if (is88f) 0x22 else 0x11) // 256- or 128-byte pages
    }

    /** rtwn_enable_intr: the USB error and power events the chip's own logic waits on; none on the others. */
    private fun interrupts() {
        if (is88f) return
        r.w32(HISR, -1)
        if (is92e) { r.w32(HISRE, -1); r.w32(HIMR, 0); r.w32(HIMRE, 0); return }
        r.w32(HIMR, 0x24000300); r.w32(HIMRE, 0x00000f00)
        or8(USB_SPECIAL_OPTION, 0x10)
    }

    /** urtwn_aggr_init and urtwn_burstlen_init, receive part: several frames in one USB transfer. */
    private fun rxAggregation() {
        if (!is88e) r.w8(RXDMA_PRO, (r.r8(RXDMA_PRO) and 0x30.inv()) or if (highSpeed) 0x1e else 0x2e)
        if (is88f) {
            r.w8(RX_PKT_LIMIT, 0x18)
            r.w8(USTIME_TSF, 0x28); r.w8(USTIME_EDCA, 0x28)
            or8(RSV_CTRL, 0x60) // a USB bus reset leaves the MAC alone
        }
        or8(TRXDMA_CTRL, 0x04)
        r.w8(RXDMA_AGG_PG_TH, if (is88e) 48 else if (is88f) 5 else 6)
        r.w8(RXDMA_AGG_PG_TH + 1, if (is88e) 4 else 32)
    }

    /** Every management and data frame with a good checksum, whoever it's for; no control frames (ACK, RTS, CTS...), which don't say who sent them. */
    private fun rxFilter() {
        r.w32(RCR, RCR_MONITOR)
        r.w32(MAR, -1); r.w32(MAR + 4, -1)
        r.w16(RXFLTMAP0, 0xffff); r.w16(RXFLTMAP1, 0); r.w16(RXFLTMAP2, 0xffff)
    }

    // ---- firmware (rtwn_load_firmware) ----

    private fun loadFirmware(): Boolean {
        val fw = t.firmware
        if (fw.size <= FW_HEADER) throw IOException("${chip.firmware} is damaged")
        val u16 = { i: Int -> (fw[i].toInt() and 0xff) or ((fw[i + 1].toInt() and 0xff) shl 8) }
        if (u16(0) ushr 4 != chip.signature || fw.size - FW_HEADER > FW_PAGES * FW_PAGE) throw IOException("${chip.firmware} isn't ${chip.label} firmware")
        if (r.r8(MCUFWDL) and 0x80 != 0) { r.w8(MCUFWDL, 0); resetCpu() } // running already
        if (is88f) or16(SYS_FUNC_EN, CPUEN)
        or8(MCUFWDL, 0x01)
        clear32(MCUFWDL, 0x80000)
        or8(MCUFWDL, 0x04) // checksum report cleared
        sleep(1)
        val chunk = if (is92e) 254 else 196
        var at = FW_HEADER
        var page = 0
        while (at < fw.size) {
            r.bb(MCUFWDL, 0x70000, page++)
            val end = minOf(at + FW_PAGE, fw.size)
            var to = FW_START
            while (at < end) {
                val n = when { end - at >= chunk -> chunk; end - at >= 4 -> 4; else -> 1 }
                block(to, fw.copyOfRange(at, at + n))
                at += n; to += n
            }
        }
        if (runCatching { await("checksum") { r.r32(MCUFWDL) and 0x04 != 0 } }.isFailure) { log("$tag: firmware checksum refused, MCUFWDL 0x%08x".format(r.r32(MCUFWDL))); return false }
        and8(MCUFWDL, 0x01.inv())
        if (is88e) r.w8(MCUFWDL + 1, 0)
        r.w32(MCUFWDL, (r.r32(MCUFWDL) and 0x40.inv()) or 0x02)
        resetCpu()
        if (runCatching { await("firmware") { r.r32(MCUFWDL) and 0x40 != 0 } }.isFailure) { log("$tag: firmware not ready, MCUFWDL 0x%08x".format(r.r32(MCUFWDL))); return false }
        if (is88f) r.w8(HMETFR, 0x0f)
        log("$tag: firmware ${u16(4)}.${fw[6].toInt() and 0xff} running")
        return true
    }

    /** rtwn_r88e_fw_reset: the chip's 8051 off and on. */
    private fun resetCpu() {
        val io = if (is88e) 0x0800 else 0x0100
        if (!is88f) and8(RSV_CTRL, 0x02.inv())
        clear16(RSV_CTRL, io)
        clear16(SYS_FUNC_EN, CPUEN)
        if (!is88f) and8(RSV_CTRL, 0x02.inv())
        or16(RSV_CTRL, io)
        or16(SYS_FUNC_EN, CPUEN)
    }

    // ---- baseband and radio (urtwn_bb_init, rtwn_rf_init) ----

    private fun baseband() {
        or16(SYS_FUNC_EN, 0x2003)
        r.w8(RF_CTRL, 0x07)
        r.w8(SYS_FUNC_EN, 0x17)
        pairs(t.phyReg) { a, v -> r.w32(a, v) }
        pairs(t.agcTab) { a, v -> r.w32(a, v) }
        val gain = if (is92e) 0x00040020 else 0x69553420
        r.w32(AGCCORE1, gain or 0x02); sleep(1)
        r.w32(AGCCORE1, gain); sleep(1)
        val trim = crystal or (crystal shl 6)
        if (is92e) { r.bb(AFE_CTRL3, 0x00fff000, trim); r.w32(AFE_XTAL, 0x000f81fb) }
        else r.bb(AFE_XTAL, 0x007ff800, trim)
    }

    private fun radio(path: Int) {
        val sw = 0x870 + 4 * (path / 2); val shift = 16 * (path % 2)
        val oe = 0x860 + 4 * path; val hssi = 0x824 + 8 * path
        val type = (r.r32(sw) ushr shift) and 0x10
        or32(oe, 0x100000); or32(oe, 0x10)
        clear32(hssi, 0x400); clear32(hssi, 0x800)
        pairs(t.radio[path]) { a, v ->
            when (a) {
                0xfe, 0xffe -> sleep(50)
                0xfd -> sleep(5)
                in 0xf9..0xfc -> sleep(1)
                else -> rfWrite(path, a, v)
            }
        }
        r.w32(sw, (r.r32(sw) and (0x10 shl shift).inv()) or (type shl shift))
        chnlbw[path] = rfRead(path, RF_CHNLBW)
        if (chnlbw[path] == 0 || chnlbw[path] == 0xfffff) log("$tag: radio ${'A' + path} doesn't answer (RF18 0x%05x)".format(chnlbw[path]))
    }

    private fun rfWrite(path: Int, addr: Int, v: Int) {
        if (is92e) clear32(POWER_SAVE, 0x20000)
        r.w32(0x840 + 4 * path, ((addr and 0xff) shl 20) or (v and 0xfffff))
        if (is92e) or32(POWER_SAVE, 0x20000)
    }

    private fun rfRead(path: Int, addr: Int): Int {
        val edge = 0x80000000.toInt()
        val first = r.r32(0x824)
        val own = if (path == 0) first else r.r32(0x824 + 8 * path)
        r.w32(0x824, first and edge.inv()); sleep(1)
        r.w32(0x824 + 8 * path, (own and 0x7f800000.inv()) or (addr shl 23) or edge); sleep(1)
        if (!is88e) { r.w32(0x824, first or edge); sleep(1) }
        return r.r32((if (r.r32(0x820 + 8 * path) and 0x100 != 0) 0x8b8 else 0x8a0) + 4 * path) and 0xfffff
    }

    /** rtwn_set_chan, 20 MHz, without the transmit power. */
    fun tune(ch: Int) {
        if (is92e) { clear16(TRXPTCL_CTL, 0x0180); r.w8(DATA_SC, 0) }
        else if (is88e) or8(BWOPMODE, 0x04)
        clear32(FPGA0_RFMOD, 1); clear32(FPGA1_RFMOD, 1)
        if (is88f) { r.bb(FPGA0_RFMOD, 0x00000700, 7); r.bb(FPGA0_RFMOD, 0x00007000, 5) }
        if (!is88e) clear32(PSDO_NOISE, 0xc0000000.toInt())
        if (is88f) {
            or32(PSDO_NOISE, 0x30000000)
            or32(RXAFE, 0x30000000)
            clear32(RX_DFIR, 0x00080000)
            r.w32(RX_DFIR, (r.r32(RX_DFIR) and 0x00f00000.inv()) or 0x00018000)
        }
        for (path in 0 until chip.paths) {
            rfWrite(path, RF_CHNLBW, (chnlbw[path] and 0xfff.inv()) or ch or 0x0c00)
            if (is88f) { rfWrite(path, 0x87, 0x65); rfWrite(path, 0x1c, 0); rfWrite(path, 0xdf, 0x0140); rfWrite(path, 0x1b, 0x1c6c) }
        }
    }

    private inline fun pairs(t: IntArray, each: (Int, Int) -> Unit) { for (i in 0 until t.size - 1 step 2) each(t[i], t[i + 1]) }
    private fun sleep(ms: Int) = try { Thread.sleep(ms.toLong()) } catch (_: InterruptedException) {}

    companion object {
        internal const val CR = 0x100; internal const val RF_CTRL = 0x1f; internal const val RCR = 0x608
        internal const val CR_MACTXEN = 0x40; internal const val CR_MACRXEN = 0x80
        /** All, own, multicast and broadcast addresses; data and management frames; signal report, ICV and MIC kept. No bad checksums. */
        internal const val RCR_MONITOR = 0x7000680f
        private const val LAST_PAGE_88E = 176
        private const val CPUEN = 0x0400
        private const val FW_HEADER = 32; private const val FW_START = 0x1000; private const val FW_PAGE = 4096; private const val FW_PAGES = 8

        private const val SYS_ISO = 0x00; private const val SYS_FUNC_EN = 0x02; private const val FSMCO = 0x04; private const val SWR_CTRL2 = 0x14
        private const val RSV_CTRL = 0x1c; private const val LPLDO = 0x23; private const val AFE_XTAL = 0x24; private const val AFE_LDO = 0x27
        private const val AFE_PLL = 0x28; private const val AFE_CTRL3 = 0x2c; private const val EFUSE_TEST = 0x34; private const val ACLK_MON = 0x3e
        private const val GPIO_MUXCFG = 0x40; private const val AFE_XTAL_EXT = 0x78; private const val LDO_SWR = 0x7c; private const val MCUFWDL = 0x80
        private const val HIMR = 0xb0; private const val HISR = 0xb4; private const val HIMRE = 0xb8; private const val HISRE = 0xbc
        private const val SYS_CFG = 0xf0; private const val MSR = 0x102; private const val PBP = 0x104; private const val TRXDMA_CTRL = 0x10c
        private const val TRXFF_BNDY = 0x114; private const val HMETFR = 0x1cc; private const val LLT_INIT = 0x1e0; private const val RQPN = 0x200
        private const val TDECTRL = 0x208; private const val RQPN_NPQ = 0x214; private const val AUTO_LLT = 0x224
        private const val RXDMA_AGG_PG_TH = 0x280; private const val RXDMA_PRO = 0x290
        private const val BCNQ_BDNY = 0x424; private const val MGQ_BDNY = 0x425; private const val LBK_BF_HD = 0x45d; private const val DATA_SC = 0x483
        private const val TXPAUSE = 0x522; private const val BCN_CTRL = 0x550; private const val USTIME_TSF = 0x55c; private const val BWOPMODE = 0x603
        private const val RX_PKT_LIMIT = 0x60c; private const val RX_DRVINFO_SZ = 0x60f; private const val MAR = 0x620; private const val USTIME_EDCA = 0x638
        private const val TRXPTCL_CTL = 0x668; private const val CAMCMD = 0x670
        private const val RXFLTMAP0 = 0x6a0; private const val RXFLTMAP1 = 0x6a2; private const val RXFLTMAP2 = 0x6a4
        private const val FPGA0_RFMOD = 0x800; private const val POWER_SAVE = 0x818; private const val FPGA1_RFMOD = 0x900
        private const val RX_DFIR = 0x954; private const val RXAFE = 0xc10; private const val AGCCORE1 = 0xc50; private const val PSDO_NOISE = 0xce4
        private const val USB_SPECIAL_OPTION = 0xfe55
        private const val RF_CHNLBW = 0x18
    }
}
