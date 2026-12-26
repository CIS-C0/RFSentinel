package com.rfsentinel.app.usb

/*
 * Receive-only monitor mode for Realtek RTL8812AU USB WiFi adapters (2 x 2 dual band 802.11ac, e.g. ALFA
 * AWUS036ACH), driven from userspace over Android's USB host API - no root, no kernel driver. Hops the 2.4 and
 * 5 GHz channels and reports the access points (beacons, probe responses) and client devices (probe requests,
 * data frames) it hears. It never transmits.
 *
 * Follows the Realtek rtl8812au Linux driver as maintained in aircrack-ng/rtl8812au (GPL-2.0): the card enable
 * flow, MAC / baseband / AGC / radio A and B tables (Rtl8812auTables), the RFE pin set-up read from the adapter's
 * efuse, and the band, channel and 20 MHz bandwidth switching. The USB plumbing and 802.11 frame handling are those
 * of the RTL8811AU / 8821AU driver (Wardrive Go by RocketGod, GPL-3.0). Transmit, firmware download, power tracking
 * and calibration for sending are left out: nothing is ever sent. Used under the GNU GPL v3.
 */

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager

class Rtl8812auMonitor {
    @Volatile var running = false; private set
    @Volatile private var stop = false

    private val frames = MonitorFrames()
    /** Hop round [k]: 2.4 GHz, the common 5 GHz channels and two radar (DFS) ones in turn, as the RTL8822BU driver. */
    private fun round(k: Int) = UsbWifi.hops(Rtl8822buMonitor.hopCycle(k))
    private var HOP = Rtl8822buMonitor.hopCycle(0)
    /** The board type the efuse says (which antenna switch and LNA lines the baseband drives); 0 when it can't be read. */
    private var rfe = 0
    /** The board's crystal trim ([readBoard]). */
    private var crystal = 0x20
    /** The chip's revision: 0 = A, 1 = B, 2 = C... */
    private var cut = 0

    private val FRESH_MS get() = (HOP.size * DWELL_MS * 9 / 5).coerceAtLeast(3000L)

    /** What was last written to each radio register, per path: reading one back through the baseband is slow. */
    private val rfShadow = arrayOf(HashMap<Int, Int>(), HashMap<Int, Int>())

    fun abort() { stop = true }

    fun run(ctx: Context, device: UsbDevice, onStatus: (String) -> Unit,
            onFrame: (List<MonitorSighting>) -> Unit) {
        if (running) return
        HOP = round(0)
        running = true; stop = false; frames.clear(); rfShadow.forEach { it.clear() }
        val mgr = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        val conn = mgr.openDevice(device) ?: run { onStatus("RTL8812AU: couldn't reopen adapter"); running = false; return }
        try {
            val intf = BulkRx.wifiInterface(device)
            BulkRx.claim("RTL8812AU", conn, intf) { stop }
            val rx = BulkRx.inEndpoint(intf) ?: run { UsbWifi.log("RTL8812AU: no bulk-IN endpoint"); onStatus("RTL8812AU: no RX endpoint"); return }
            UsbWifi.log("=== RTL8812AU bring-up (rtl8812au) ===")
            UsbWifi.log("RTL8812AU: RX EP=0x%02x".format(rx.address))

            if (!bringUp(conn, HOP[0], onStatus)) return
            onStatus("RTL8812AU · live · 2.4 + 5 GHz monitor")

            rxLoop(conn, rx, onFrame, onStatus)
        } catch (e: Exception) {
            UsbWifi.log("RTL8812AU: bring-up error — ${e.message}")
            onStatus("RTL8812AU: error · ${e.message}")
        } finally {
            // Scanning stopped, adapter still plugged in: radio and receiver off, so it stops drawing on the battery.
            if (stop && !UsbCtl.gone) runCatching { w16(conn, Rtl8812auTables.REG_CR, 0x0000); w8(conn, REG_RF_CTRL, 0x00); w8(conn, REG_RF_B_CTRL, 0x00) }
            runCatching { conn.close() }
            running = false
        }
    }

    /** Power-on and MAC / BB / RF set-up, tuned to [ch]; false when the MAC didn't come on. Run again by [revive]. */
    private fun bringUp(conn: UsbDeviceConnection, ch: Int, onStatus: (String) -> Unit): Boolean {
        rfShadow.forEach { it.clear() } // the radio is reloaded from its tables
        tunedBand = null
        onStatus("RTL8812AU · powering on…")
        if (!powerOn(conn)) UsbWifi.log("RTL8812AU: power-on poll timed out (continuing)")
        w16(conn, Rtl8812auTables.REG_CR, 0x0000)
        w16(conn, Rtl8812auTables.REG_CR, Rtl8812auTables.CR_INIT16)
        w16(conn, Rtl8812auTables.REG_RXFF_BNDY, Rtl8812auTables.RX_DMA_BOUNDARY)
        w16(conn, Rtl8812auTables.REG_CR, r16(conn, Rtl8812auTables.REG_CR) or Rtl8812auTables.CR_MACEN8)
        val cr = r16(conn, Rtl8812auTables.REG_CR)
        cut = (r32(conn, REG_SYS_CFG) ushr 12) and 0xF
        UsbWifi.log("RTL8812AU: MAC on, REG_CR=0x%04x, chip revision %d".format(cr, cut))
        if (cr == 0xEAEA) { onStatus("RTL8812AU: MAC didn't power on - unplug the adapter and plug it back in"); return false }
        readBoard(conn)
        UsbWifi.log("RTL8812AU: board type (RFE) $rfe, crystal trim 0x%02x".format(crystal))

        onStatus("RTL8812AU · loading MAC/BB/RF…")
        applyTable(conn, Rtl8812auTables.MAC_REG, Kind.MAC)
        // The baseband and both radio paths on (PHY_BBConfig8812).
        run { val v = r8(conn, REG_SYS_FUNC_EN); w8(conn, REG_SYS_FUNC_EN, v or FEN_USBA); w8(conn, REG_SYS_FUNC_EN, v or FEN_USBA or FEN_BB_GLB_RSTN or FEN_BBRSTB) }
        w8(conn, REG_RF_CTRL, 0x07)
        w8(conn, REG_RF_B_CTRL, 0x07)
        sleep(1)
        applyTable(conn, Rtl8812auTables.PHY_REG, Kind.BB)
        applyTable(conn, Rtl8812auTables.AGC_TAB, Kind.BB)
        // rtw88xxa_set_crystal_cap: without it the radio sits off frequency and loses weak frames.
        bbMask(conn, 0x2C, 0x7FF80000, crystal or (crystal shl 6))
        applyTable(conn, Rtl8812auTables.RADIOA, Kind.RF_A)
        applyTable(conn, Rtl8812auTables.RADIOB, Kind.RF_B)

        w8(conn, REG_RX_DRVINFO_SZ, 0x04)
        w32(conn, Rtl8812auTables.REG_RCR, Rtl8812auTables.RCR_MONITOR or RCR_APP_PHYST_RXFF)
        w16(conn, Rtl8812auTables.REG_RXFLTMAP0, Rtl8812auTables.RXFLTMAP_ALL)
        w16(conn, Rtl8812auTables.REG_RXFLTMAP1, Rtl8812auTables.RXFLTMAP_ALL)
        w16(conn, Rtl8812auTables.REG_RXFLTMAP2, Rtl8812auTables.RXFLTMAP_ALL)
        // The first channel: the band is switched by the tune itself.
        channelTune(conn, ch)
        UsbWifi.log("RTL8812AU: RCR=0x%08x BB(0x800)=0x%08x — monitor live ch $ch".format(
            r32(conn, Rtl8812auTables.REG_RCR), r32(conn, 0x800)))
        return true
    }

    private enum class Kind { MAC, BB, RF_A, RF_B }

    /** A table of (address, value) pairs; a [Rtl8812auTables.DELAY] address pauses for the value in milliseconds. */
    private fun applyTable(conn: UsbDeviceConnection, tab: IntArray, kind: Kind) {
        var i = 0
        while (i + 1 < tab.size) {
            val a = tab[i]; val v = tab[i + 1]; i += 2
            if (a == Rtl8812auTables.DELAY) { sleep(v); continue }
            when (kind) {
                Kind.MAC -> w8(conn, a, v)
                Kind.BB -> w32(conn, a, v)
                Kind.RF_A -> rfWrite(conn, 0, a, v)
                Kind.RF_B -> rfWrite(conn, 1, a, v)
            }
        }
    }

    private fun powerOn(conn: UsbDeviceConnection): Boolean {
        var ok = true
        for (st in Rtl8812auTables.PWR_ON) {
            val cmd = st[0]; val off = st[1]; val msk = st[2]; val v = st[3]
            when (cmd) {
                Rtl8812auTables.E -> return ok
                Rtl8812auTables.D -> sleep(v)
                Rtl8812auTables.W -> { val cur = r8(conn, off); w8(conn, off, (cur and msk.inv()) or (v and msk)) }
                Rtl8812auTables.P -> {
                    var hit = false; val end = System.currentTimeMillis() + 500
                    while (System.currentTimeMillis() < end) { if ((r8(conn, off) and msk) == (v and msk)) { hit = true; break }; sleep(1) }
                    if (!hit) ok = false
                }
            }
        }
        return ok
    }

    /** The band the radio is in (true: 5 GHz); null: set it up whatever it was. */
    private var tunedBand: Boolean? = null

    /** As rtw88xxa_set_channel, the band's registers (more than half of them all) only when the band changes. */
    private fun channelTune(conn: UsbDeviceConnection, ch: Int) {
        val band = tunedBand != (ch > 14)
        for (op in Rtl8812auTables.channelTune(ch, rfe, cut, band = band)) {
            val kind = op[0]; val addr = op[1]; val mask = op[2]; val v = op[3]
            when (kind) {
                Rtl8812auTables.RF -> rfMask(conn, 0, addr, mask, v)
                Rtl8812auTables.RFB -> rfMask(conn, 1, addr, mask, v)
                Rtl8812auTables.MAC8 -> macMask(conn, addr, mask, v, 1)
                Rtl8812auTables.MAC16 -> macMask(conn, addr, mask, v, 2)
                else -> bbMask(conn, addr, mask, v)
            }
        }
        tunedBand = ch > 14
    }

    /**
     * The board's RFE type (logical byte 0xCA, as Hal_ReadRFEType_8812A: which antenna switch and LNA lines the baseband
     * drives) and crystal trim, from the adapter's efuse. An empty efuse is type 0, and a type with bit 7 set (the PA /
     * LNA flags are elsewhere in the efuse) is taken as 4.
     */
    private fun readBoard(conn: UsbDeviceConnection) {
        val map = runCatching { EfuseMap.read({ r8(conn, it) }, { a, v -> w8(conn, a, v) }) }.getOrNull()
        val v = map?.get(0xCA) ?: 0xFF
        rfe = when {
            v == 0xFF -> 0
            v and 0x80 != 0 -> 4
            else -> v and 0x3F
        }
        crystal = EfuseMap.crystal(map)
    }

    private class RxState {
        var total = 0L; var bufs = 0L; var lastLog = 0L; var hopAt = 0L; var hopIdx = 0; var round = 0
        var frames = 0L
        /** Times the chip was brought up again because nothing arrived ([revive]); 0 again once data flows. */
        var revivals = 0
        fun start() { val t = System.currentTimeMillis(); lastLog = t; hopAt = t }
    }

    private fun rxTick(conn: UsbDeviceConnection, now: Long, st: RxState,
                       onFrame: (List<MonitorSighting>) -> Unit, onStatus: (String) -> Unit) {
        if (now - st.lastLog > 3000) {
            val (aps, clients) = frames.live(now, FRESH_MS)
            UsbWifi.log("RTL8812AU: RX ${st.bufs} bufs / ${st.total} B ch ${HOP[st.hopIdx]} | ${aps + clients} live ($aps AP · $clients client, ${frames.tracked} tracked)")
            st.lastLog = now
        }
        frames.report(FRESH_MS, now, onFrame)
        val lock = AntennaCheck.lockIndex(HOP) // antenna check: hold the reference's channel
        if (lock >= 0 && lock == st.hopIdx) AntennaCheck.holding = HOP[lock]
        if (if (lock >= 0) lock != st.hopIdx else now - st.hopAt > DWELL_MS) {
            if (lock < 0 && st.hopIdx + 1 >= HOP.size) { // same length every round
                HOP = round(++st.round)
                tunedBand = null // once a round the band is written again, should a write have been lost
            }
            val ni = if (lock >= 0) lock else (st.hopIdx + 1) % HOP.size
            if (ni != st.hopIdx) { st.hopIdx = ni; runCatching { channelTune(conn, HOP[st.hopIdx]) } }
            val (aps, clients) = frames.live(now, FRESH_MS)
            onStatus("RTL8812AU · live · $aps access points · $clients devices · ch ${HOP[st.hopIdx]}" +
                if (st.revivals > MAX_REVIVALS) " · nothing heard: if WiFi networks are around, unplug the adapter for 5 s and plug it back in" else "")
            st.hopAt = System.currentTimeMillis() // the dwell starts once the retune is done
        }
    }

    private fun rxLoop(conn: UsbDeviceConnection, epRx: UsbEndpoint,
                       onFrame: (List<MonitorSighting>) -> Unit, onStatus: (String) -> Unit) {
        val st = RxState().apply { start() }
        BulkRx.run("RTL8812AU", conn, epRx, 24, 16384, { stop || UsbCtl.gone }, { b, n ->
            st.total += n; st.bufs++; st.revivals = 0
            st.frames += parseRxBuf(b, n, HOP[st.hopIdx])
        }, syncTimeoutMs = 500, onDeaf = { ms -> revive(conn, ms, st, onStatus) }) { now -> rxTick(conn, now, st, onFrame, onStatus) }
        frames.emit(FRESH_MS, onFrame)
        UsbWifi.log("RTL8812AU: RX loop stopped (${st.total} B)")
    }

    /**
     * Nothing at all from the adapter for [silentMs] (as the RTL8821AU after a quick half-unplug and replug, tester log
     * 2.45.0). Brings the chip up again, twice at most; after that the status asks for a real replug.
     */
    private fun revive(conn: UsbDeviceConnection, silentMs: Long, st: RxState, onStatus: (String) -> Unit) {
        st.revivals++
        if (st.revivals > MAX_REVIVALS + 1) return // already said so
        val regs = runCatching {
            "CR 0x%04x RCR 0x%08x SYS_FUNC 0x%02x RF_CTRL 0x%02x/0x%02x RXPKT 0x%08x".format(r16(conn, Rtl8812auTables.REG_CR),
                r32(conn, Rtl8812auTables.REG_RCR), r8(conn, REG_SYS_FUNC_EN), r8(conn, REG_RF_CTRL), r8(conn, REG_RF_B_CTRL),
                r32(conn, REG_RXPKT_NUM))
        }.getOrDefault("registers unreadable")
        if (st.revivals > MAX_REVIVALS) {
            UsbWifi.log("RTL8812AU: still nothing received after $MAX_REVIVALS restarts ($regs) - asking for a replug")
            return
        }
        UsbWifi.log("RTL8812AU: nothing received for ${silentMs / 1000} s ($regs) - bringing the chip up again (${st.revivals} of $MAX_REVIVALS)")
        runCatching { bringUp(conn, HOP[st.hopIdx], onStatus) }.onFailure { UsbWifi.log("RTL8812AU: restart failed — ${it.message}") }
        st.hopAt = System.currentTimeMillis()
    }

    /** Parses one USB buffer; returns how many good frames it held. */
    private fun parseRxBuf(b: ByteArray, n: Int, ch: Int): Int {
        val size = Rtl8812auTables.RXDESC_SIZE
        var off = 0
        var good = 0
        while (off + size <= n) {
            val d0 = le32(b, off)
            val pkt = d0 and 0x3fff
            // up to the largest 802.11ac MPDU (11454 B), as the 8814AU parser allows
            if (pkt == 0 || pkt > MAX_PKT) break
            val crc = (d0 ushr 14) and 1
            val drv = ((d0 ushr 16) and 0xf) * 8
            val shift = (d0 ushr 24) and 3
            val fs = off + size + drv + shift
            // A frame cut off at the end of the transfer isn't reported: its tail (and so a
            // complete header / IEs) is missing, and what follows in the next transfer isn't a descriptor.
            if (fs + pkt > n) break
            val fe = fs + pkt - FCS_LEN // RCR appends the checksum; its bytes aren't part of the frame
            val physt = (d0 ushr 26) and 1 != 0
            if (crc == 0 && fe - fs >= 24) {
                val rate = b[off + 12].toInt() and 0x7f
                // Only a PHY status the chip filled (bit 26): on other frames of an aggregate those bytes aren't a signal report.
                val phy = physt && drv >= 8
                val rssi = if (phy) rtlRssi(b, off + size, rate) else null
                // OFDM reports also carry each path's power (antenna check); CCK only one value.
                val ofdm = phy && rate > 3
                frames.frame(b, fs, fe, ch, rssi, pathA = if (ofdm) pathPower(b, off + size) else null,
                    pathB = if (ofdm) pathPower(b, off + size + 1) else null)
                good++
            }
            off += (size + drv + shift + pkt + 7) and 7.inv()
        }
        return good
    }

    private fun rtlRssi(b: ByteArray, di: Int, rate: Int): Int {
        fun u8(i: Int) = b[i].toInt() and 0xff
        return if (rate <= 3) {
            val agc = u8(di + 5)
            Rtl8812auTables.cckRssi((agc and 0xE0) shr 5, agc and 0x1F)
        } else {
            ((u8(di + 4) shr 1) and 0x7f) - 110
        }
    }

    private fun r(conn: UsbDeviceConnection, addr: Int, len: Int): ByteArray {
        val b = ByteArray(len)
        return if (conn.ctl3(IN_VENDOR, VREQ, addr, 0, b, len, 500) == len) b else ByteArray(len)
    }
    private fun w(conn: UsbDeviceConnection, addr: Int, data: ByteArray) {
        conn.ctl3(OUT_VENDOR, VREQ, addr, 0, data, data.size, 500)
    }
    private fun r8(conn: UsbDeviceConnection, a: Int) = r(conn, a, 1)[0].toInt() and 0xff
    private fun r16(conn: UsbDeviceConnection, a: Int): Int { val b = r(conn, a, 2); return (b[0].toInt() and 0xff) or ((b[1].toInt() and 0xff) shl 8) }
    private fun r32(conn: UsbDeviceConnection, a: Int) = le32(r(conn, a, 4), 0)
    private fun w8(conn: UsbDeviceConnection, a: Int, v: Int) = w(conn, a, byteArrayOf(v.toByte()))
    private fun w16(conn: UsbDeviceConnection, a: Int, v: Int) = w(conn, a, byteArrayOf(v.toByte(), (v ushr 8).toByte()))
    private fun w32(conn: UsbDeviceConnection, a: Int, v: Int) = w(conn, a, byteArrayOf(v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte()))

    private fun bbMask(conn: UsbDeviceConnection, a: Int, mask: Int, v: Int) {
        val cur = r32(conn, a); w32(conn, a, (cur and mask.inv()) or ((v shl sh(mask)) and mask))
    }
    private fun macMask(conn: UsbDeviceConnection, a: Int, mask: Int, v: Int, width: Int) {
        val s = sh(mask)
        if (width == 1) { val cur = r8(conn, a); val m = mask and 0xff; w8(conn, a, (cur and m.inv()) or ((v shl s) and m)) }
        else { val cur = r16(conn, a); val m = mask and 0xffff; w16(conn, a, (cur and m.inv()) or ((v shl s) and m)) }
    }

    /** [path] 0 = radio A, 1 = radio B. */
    private fun rfWrite(conn: UsbDeviceConnection, path: Int, addr: Int, v: Int) {
        val d = v and 0xfffff
        w32(conn, if (path == 0) rA_LSSIWrite else rB_LSSIWrite, (((addr and 0xff) shl 20) or d) and 0x0fffffff)
        rfShadow[path][addr] = d
    }
    private fun rfRead(conn: UsbDeviceConnection, path: Int, addr: Int): Int {
        rfShadow[path][addr]?.let { return it }
        bbMask(conn, rHSSIRead, 0xff, addr and 0xff); sleep(1)
        return r32(conn, if (path == 0) rA_PIRead else rB_PIRead) and 0xfffff
    }
    private fun rfMask(conn: UsbDeviceConnection, path: Int, addr: Int, mask: Int, v: Int) {
        val cur = rfRead(conn, path, addr); rfWrite(conn, path, addr, (cur and mask.inv()) or ((v shl sh(mask)) and mask))
    }

    companion object {
        private const val MAX_PKT = 12000
        private const val DWELL_MS = 350L
        /** Chip restarts when nothing arrives ([revive]) before asking for a replug. */
        private const val MAX_REVIVALS = 2
        /** RX packet count and RX DMA state (REG_RXPKT_NUM), logged when the receiver is deaf. */
        private const val REG_RXPKT_NUM = 0x284
        private const val FCS_LEN = 4

        private const val OUT_VENDOR = 0x40; private const val IN_VENDOR = 0xC0
        private const val VREQ = 0x05
        private const val REG_RX_DRVINFO_SZ = 0x060F; private const val RCR_APP_PHYST_RXFF = 0x10000000
        private const val REG_SYS_FUNC_EN = 0x02; private const val FEN_USBA = 0x04; private const val FEN_BB_GLB_RSTN = 0x02; private const val FEN_BBRSTB = 0x01
        private const val FEN_ELDR = 0x1000
        private const val REG_RF_CTRL = 0x1F; private const val REG_RF_B_CTRL = 0x76
        private const val REG_SYS_CLKR = 0x08; private const val LOADER_CLK_EN = 0x20; private const val ANA8M = 0x02
        private const val REG_SYS_CFG = 0xF0
        private const val REG_EFUSE_CTRL = 0x30; private const val REG_EFUSE_ACCESS = 0xCF

        private const val rA_LSSIWrite = 0xC90; private const val rB_LSSIWrite = 0xE90
        private const val rHSSIRead = 0x8B0; private const val rA_PIRead = 0xD04; private const val rB_PIRead = 0xD44

        /** The efuse's logical map out of its raw bytes (Hal_EfuseReadEFuse8812A): headers say which words follow. */
        internal object EfuseMap {
            /** The adapter's own logical map, over its registers: efuse power (access key, loader and its clock) on, then byte by byte. */
            fun read(r8: (Int) -> Int, w8: (Int, Int) -> Unit): IntArray {
                w8(REG_EFUSE_ACCESS, 0x69)
                w8(REG_SYS_FUNC_EN + 1, r8(REG_SYS_FUNC_EN + 1) or (FEN_ELDR shr 8))
                w8(REG_SYS_CLKR, r8(REG_SYS_CLKR) or LOADER_CLK_EN or ANA8M)
                try {
                    return logical(512) { addr ->
                        w8(REG_EFUSE_CTRL + 1, addr and 0xFF)
                        w8(REG_EFUSE_CTRL + 2, ((addr shr 8) and 0x03) or (r8(REG_EFUSE_CTRL + 2) and 0xFC))
                        w8(REG_EFUSE_CTRL + 3, r8(REG_EFUSE_CTRL + 3) and 0x7F)
                        var tries = 0
                        while ((r8(REG_EFUSE_CTRL + 3) and 0x80) == 0 && tries < 100) { sleep(1); tries++ }
                        if (tries < 100) r8(REG_EFUSE_CTRL) else 0xFF
                    }
                } finally {
                    w8(REG_EFUSE_ACCESS, 0x00)
                }
            }

            /** Crystal trim (logical byte 0xB9); 0x20 when blank or unreadable, as rtw88xxa_read_efuse. */
            fun crystal(map: IntArray?): Int = (map?.get(0xB9) ?: 0xFF).let { if (it == 0xFF) 0x20 else it and 0x3F }

            fun logical(rawLen: Int, raw: (Int) -> Int): IntArray {
                val words = IntArray(64 * 4) { 0xFFFF }
                var addr = 0
                var h = raw(addr)
                if (h == 0xFF) return IntArray(512) { 0xFF }
                addr++
                while (h != 0xFF && addr < rawLen) {
                    val offset: Int; var wren: Int
                    if ((h and 0x1F) == 0x0F) {
                        val low = (h and 0xE0) shr 5
                        h = raw(addr)
                        if ((h and 0x0F) == 0x0F) {
                            addr++
                            h = raw(addr)
                            if (h != 0xFF && addr < rawLen) addr++
                            continue
                        }
                        offset = ((h and 0xF0) shr 1) or low
                        wren = h and 0x0F
                        addr++
                    } else {
                        offset = (h shr 4) and 0x0F
                        wren = h and 0x0F
                    }
                    for (i in 0 until 4) {
                        if ((wren and 1) == 0) {
                            val lo = raw(addr); addr++
                            if (addr >= rawLen) break
                            val hi = raw(addr); addr++
                            if (offset < 64) words[offset * 4 + i] = lo or (hi shl 8)
                            if (addr >= rawLen) break
                        }
                        wren = wren shr 1
                    }
                    h = raw(addr)
                    if (h != 0xFF && addr < rawLen) addr++
                }
                return IntArray(512) { i -> val w = words[i / 2]; if (i % 2 == 0) w and 0xFF else (w shr 8) and 0xFF }
            }
        }

        /** One RF path's receive power from a jaguar PHY status (gain_trsw[i], as phydm reads it), null when empty. */
        internal fun pathPower(b: ByteArray, at: Int): Int? = ((b[at].toInt() and 0x7f) - 110).takeIf { it in -109..-1 }

        private fun sh(mask: Int) = Integer.numberOfTrailingZeros(mask)
        private fun le32(b: ByteArray, i: Int) = (b[i].toInt() and 0xff) or ((b[i+1].toInt() and 0xff) shl 8) or ((b[i+2].toInt() and 0xff) shl 16) or ((b[i+3].toInt() and 0xff) shl 24)
        private fun sleep(ms: Int) = try { Thread.sleep(ms.toLong()) } catch (_: InterruptedException) {}
    }
}
