package com.rfsentinel.app.usb

/*
 * Receive-only monitor mode for Realtek RTL8852AU / RTL8832AU (WiFi 6, "rtw89") USB adapters, driven from
 * userspace over Android's USB host API - no root, no kernel driver. Hops the 2.4 and 5 GHz channels and
 * reports the access points and client devices it hears. It never transmits 802.11 frames: the only
 * bulk-OUT traffic is the firmware download and firmware commands (offload config, RF table pages).
 *
 * Ported from the Linux rtw89 driver (drivers/net/wireless/realtek/rtw89, GPL-2.0 OR BSD-3-Clause), in its
 * init order: core.c rtw89_core_start, mac.c (power, DLE / HFC, DMAC / CMAC), fw.c (firmware download, H2C),
 * phy.c (BB / RF / NCTL tables, PHY status, DIG), coex.c (antenna grant), rtw8852a.c (channel), usb.c (register access, RX).
 * Steps that only matter for transmitting (TX power, TSSI, calibrations for TX) are left out; each place
 * says "Deviation:". Experimental: every stage logs lengths and flags only, never frame contents.
 */

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import java.io.IOException

class Rtl8852auMonitor {
    @Volatile var running = false; private set
    @Volatile private var stop = false

    private val frames = MonitorFrames()
    private val ppdu = PpduQueue()
    /** A round of [hops] channels (at least the full cycle), with margin. */
    private fun freshMs(hops: Int) = maxOf(hopCycle(0).size, hops) * DWELL_MS * 9 / 5
    /** What holds a channel (lock-on) and which one comes next. */
    private val hold = ChannelHold(frames) { HOP_24 + HOP_5 + HOP_DFS }

    fun abort() { stop = true }

    fun run(ctx: Context, device: UsbDevice, label: String, onStatus: (String) -> Unit,
            onFrame: (List<MonitorSighting>) -> Unit) {
        // A previous session that was just told to stop gets a moment to power the chip down.
        val wait = System.currentTimeMillis() + 3000
        while (running && System.currentTimeMillis() < wait) sleep(50)
        if (running) { onStatus("$label: previous session still stopping, replug the adapter"); return }
        running = true; stop = false; frames.clear(); ppdu.clear()
        val mgr = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        val conn = mgr.openDevice(device) ?: run { onStatus("$label: couldn't open the adapter"); running = false; return }
        var chip: Chip? = null
        try {
            val intf = (0 until device.interfaceCount).map { device.getInterface(it) }
                .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC } ?: device.getInterface(0)
            if (!BulkRx.claim(label, conn, intf) { stop }) throw IOException("couldn't claim the USB interface")
            val ins = ArrayList<UsbEndpoint>(); val outs = ArrayList<UsbEndpoint>()
            for (i in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(i)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == UsbConstants.USB_DIR_IN) ins += ep else outs += ep
            }
            val rx = ins.firstOrNull() ?: throw IOException("no bulk-IN endpoint")
            // usb.c keeps bulk-OUT pipes in endpoint order; firmware and H2C go to pipe 2 (rtw8852a_usb_info.bulkout_id).
            val h2c = outs.getOrNull(H2C_PIPE) ?: throw IOException("adapter has ${outs.size} bulk-OUT endpoints, needs ${H2C_PIPE + 1}")
            val usb3 = rx.maxPacketSize >= 1024
            UsbWifi.log("=== $label bring-up (rtw89 8852A) === RX EP 0x%02x, H2C EP 0x%02x, %d OUT EPs, USB %s"
                .format(rx.address, h2c.address, outs.size, if (usb3) "3" else "2"))
            val tables = Rtl8852aTables.load(ctx)
            val c = Chip(conn, h2c, tables, onStatus, label, usb3)
            chip = c
            c.bringUp(hopCycle(0)[0])
            // A stalled bulk-IN endpoint never delivers frames (CLEAR_FEATURE ENDPOINT_HALT).
            conn.controlTransfer(0x02, 0x01, 0, rx.address, null, 0, 500)
            onStatus("$label · live · 2.4 + 5 GHz monitor")
            rxLoop(conn, rx, c, label, onFrame, onStatus)
        } catch (e: Exception) {
            UsbWifi.log("$label: stopped — ${e.message}")
            onStatus("$label: error · ${e.message}")
        } finally {
            chip?.let { if (it.powered) runCatching { it.powerOff() } }
            runCatching { conn.close() }
            running = false
        }
    }

    private class RxState(val label: String) {
        var total = 0L; var bufs = 0L; var lastLog = 0L; var hopAt = 0L
        var cycle = 0; var hopIdx = 0; var plan = UsbWifi.hops(hopCycle(0))
        /** Register accesses that failed in a row; the adapter is gone or wedged past a limit. */
        var ioFailures = 0
        /** A channel held by a debug command instead of hopping (0 = hopping). */
        var parked = 0
        /** [parked] was set by the antenna check (released when the check ends). */
        var checkParked = false
        /** Times the chip was brought up again because nothing arrived; 0 again once data flows. */
        var revivals = 0
        var lastStats = ""
        val channel get() = if (parked > 0) parked else plan[hopIdx]
        fun start() { val t = System.currentTimeMillis(); lastLog = t; hopAt = t }
    }

    private fun rxTick(chip: Chip, now: Long, st: RxState,
                       onFrame: (List<MonitorSighting>) -> Unit, onStatus: (String) -> Unit) {
        // A restart that failed half-way leaves the chip off: end here, [UsbWifi] opens the adapter afresh.
        if (!chip.up) throw IOException("restart failed")
        // The debug command receiver in UsbWifi feeds one shared queue for the Realtek drivers.
        while (true) {
            val c = Rtl8822buMonitor.commands.poll() ?: break
            try { command(chip, st, c) } catch (e: Exception) { UsbWifi.log("${st.label}: command '$c' failed — ${e.message}") }
        }
        if (now - st.lastLog > 3000) {
            if (st.parked > 0) frames.window().forEach { UsbWifi.log("${st.label}:   $it") }
            val (aps, clients) = frames.live(now, freshMs(st.plan.size))
            UsbWifi.log("${st.label}: RX ${st.bufs} bufs / ${st.total} B ch ${st.channel} | ${ppdu.stats()} | ${aps + clients} live ($aps AP · $clients client, ${frames.tracked} tracked)")
            st.lastLog = now
        }
        frames.report(freshMs(st.plan.size), now, onFrame)
        // Antenna check: hold the reference's channel, then go back to hopping.
        val lock = AntennaCheck.lockChannel.takeIf { it in HOP_24 || it in HOP_5 || it in HOP_DFS }
        if (lock != null && lock != st.parked) {
            st.parked = lock; st.checkParked = true
            chipIo(st) { chip.tune(lock) }
            val (aps, clients) = frames.live(now, freshMs(st.plan.size))
            onStatus("${st.label} · live · $aps access points · $clients devices · ch $lock (${if (lock > 14) "5 GHz" else "2.4 GHz"})")
        } else if (lock == null && st.checkParked) {
            st.parked = 0; st.checkParked = false; st.hopAt = 0L
        }
        if (lock != null && st.parked == lock) AntennaCheck.holding = lock
        if (st.parked == 0) {
            val next = hold.turn(st.plan, st.hopIdx, now - st.hopAt, DWELL_MS, now) { UsbWifi.hops(hopCycle(++st.cycle)) }
            if (next < 0) return
            st.plan = hold.plan; st.hopIdx = next
            chipIo(st) { chip.tune(st.channel) }
            ppdu.flush(frames, st.channel) // frames of the last channel never get their PPDU status now
            val (aps, clients) = frames.live(now, freshMs(st.plan.size))
            val band = if (st.channel > 14) "5 GHz" else "2.4 GHz"
            onStatus("${st.label} · live · $aps access points · $clients devices · ch ${st.channel} ($band)")
            st.hopAt = System.currentTimeMillis() // the dwell starts once the retune is done
        }
    }

    private fun command(chip: Chip, st: RxState, line: String) {
        val a = line.trim().split(Regex("\\s+"))
        fun h(i: Int) = java.lang.Long.decode(if (a[i].startsWith("0x")) a[i] else "0x" + a[i]).toInt()
        val l = st.label
        when (a[0]) {
            "park" -> { st.parked = a[1].toInt(); st.checkParked = false; chip.tune(st.parked); frames.window(); UsbWifi.log("$l: parked on ch ${st.parked}") }
            "hop" -> { st.parked = 0; UsbWifi.log("$l: hopping") }
            "stats" -> frames.window().forEach { UsbWifi.log("$l:   $it") }
            "rd" -> UsbWifi.log("$l: [0x%05x] = 0x%08x".format(h(1), chip.r32(h(1))))
            "w8" -> chip.w8(h(1), h(2))
            "w32" -> chip.w32(h(1), h(2))
            "bb" -> { chip.phyMask(h(1), h(2), h(3)); UsbWifi.log("$l: BB [0x%04x] now 0x%08x".format(h(1), chip.phyRead(h(1)))) }
            "bbrd" -> UsbWifi.log("$l: BB [0x%04x] = 0x%08x".format(h(1), chip.phyRead(h(1))))
            "rfrd" -> UsbWifi.log("$l: RF%s 0x%02x = 0x%05x".format(if (h(1) == 0) "A" else "B", h(2), chip.rfRead(h(1), h(2))))
            "rf" -> { chip.rfWrite(h(1), h(2), h(3), h(4)); UsbWifi.log("$l: RF%s 0x%02x now 0x%05x".format(if (h(1) == 0) "A" else "B", h(2), chip.rfRead(h(1), h(2)))) }
            "dump" -> UsbWifi.log("$l: ${chip.dump()}")
            else -> UsbWifi.log("$l: unknown command '$line'")
        }
    }

    private inline fun chipIo(st: RxState, op: () -> Unit) {
        try { op(); st.ioFailures = 0 } catch (e: IOException) {
            if (++st.ioFailures % 10 == 1) UsbWifi.log("${st.label}: register access failed (${st.ioFailures}) — ${e.message}")
            if (st.ioFailures >= MAX_IO_FAILURES) throw IOException("adapter stopped responding (unplug the adapter and plug it back in)")
        }
    }

    private fun rxLoop(conn: UsbDeviceConnection, epRx: UsbEndpoint, chip: Chip, label: String,
                       onFrame: (List<MonitorSighting>) -> Unit, onStatus: (String) -> Unit) {
        // RX aggregation is set to 16 KB (mac post-init), so one transfer always fits a buffer.
        val st = RxState(label).apply { start() }
        BulkRx.run(label, conn, epRx, 16, 16384, { stop }, { b, n ->
            st.total += n; st.bufs++
            if (st.revivals > 0) st.revivals = 0
            parseRxBuf(b, n, st.channel, frames, ppdu)
        }, syncTimeoutMs = 100, onDeaf = { ms -> revive(chip, ms, st, onStatus) }) { now -> rxTick(chip, now, st, onFrame, onStatus) }
        frames.emit(freshMs(st.plan.size), onFrame)
        UsbWifi.log("$label: RX loop stopped (${st.total} B)")
    }

    /** Nothing arrived for a while: log the state, then bring the chip up again (a few times) before asking for a replug. */
    private fun revive(chip: Chip, silentMs: Long, st: RxState, onStatus: (String) -> Unit) {
        st.revivals++
        if (st.revivals > MAX_REVIVALS + 1) return // already said so
        val regs = runCatching { chip.dump() }.getOrDefault("registers unreadable")
        if (st.revivals > MAX_REVIVALS) {
            UsbWifi.log("${st.label}: still nothing received after $MAX_REVIVALS restarts ($regs) — asking for a replug")
            onStatus("${st.label}: no data from the adapter · unplug the adapter and plug it back in")
            return
        }
        UsbWifi.log("${st.label}: nothing received for ${silentMs / 1000} s ($regs) — bringing the chip up again (${st.revivals} of $MAX_REVIVALS)")
        runCatching { chip.bringUp(st.channel) }.onFailure { UsbWifi.log("${st.label}: restart failed — ${it.message}") }
        ppdu.clear()
        st.hopAt = System.currentTimeMillis()
    }

    /**
     * One RTL8852A behind a USB connection: register access, power, firmware, MAC / BB / RF bring-up and
     * channel tuning. Used only from the driver's RX thread.
     */
    private inner class Chip(private val conn: UsbDeviceConnection, private val epOut: UsbEndpoint,
                             private val t: Rtl8852aTables.Data, private val onStatus: (String) -> Unit,
                             private val label: String, private val usb3: Boolean) {
        var up = false; private set
        var powered = false; private set
        /** Chip cut (CHIP_CAV 0, CBV 1, CCV 2, CDV 3). */
        var cv = 0; private set
        private var rfe = 0
        private var h2cSeq = 0
        private var fw: Rtl8852aTables.Fw? = null
        private var txfirCh14: Boolean? = null

        // --- register access (usb.c __rtw89_usb_vendorreq: request 0x05, wValue = address 15:0, wIndex = 23:16) ---
        private val io = ByteArray(4)

        private fun vendorRead(addr: Int, len: Int): Int {
            repeat(IO_ATTEMPTS) {
                if (conn.controlTransfer(0xC0, 0x05, addr and 0xffff, (addr ushr 16) and 0xff, io, len, 500) == len) return when (len) {
                    1 -> io[0].toInt() and 0xff
                    2 -> (io[0].toInt() and 0xff) or ((io[1].toInt() and 0xff) shl 8)
                    else -> Rtl8852aTables.le32(io, 0)
                }
            }
            throw IOException("register read 0x%05x failed (unplugged?)".format(addr))
        }

        private fun write(addr: Int, v: Int, len: Int) {
            val b = ByteArray(len) { (v ushr (8 * it)).toByte() }
            repeat(IO_ATTEMPTS) { if (conn.controlTransfer(0x40, 0x05, addr and 0xffff, (addr ushr 16) and 0xff, b, len, 500) == len) return }
            throw IOException("register write 0x%05x failed (unplugged?)".format(addr))
        }

        /** usb.c rtw89_usb_read_cmac: CMAC registers read 0xdeadbeef while its clock is gated; enable it and read again. */
        private fun read(addr: Int, len: Int): Int {
            if (addr !in R_AX_CMAC_REG_START..R_AX_CMAC_REG_END) return vendorRead(addr, len)
            val a32 = addr and 3.inv()
            var v = vendorRead(a32, 4)
            var n = 0
            while (v == R32_DEAD && n < MAC_REG_POOL_COUNT) { w32(R_AX_CK_EN, B_AX_CMAC_ALLCKEN); v = vendorRead(a32, 4); n++ }
            val s = (v ushr ((addr and 3) * 8))
            return when (len) { 1 -> s and 0xff; 2 -> s and 0xffff; else -> s }
        }

        fun r8(a: Int) = read(a, 1)
        fun r16(a: Int) = read(a, 2)
        fun r32(a: Int) = read(a, 4)
        fun w8(a: Int, v: Int) = write(a, v, 1)
        fun w16(a: Int, v: Int) = write(a, v, 2)
        fun w32(a: Int, v: Int) = write(a, v, 4)

        private fun shiftOf(mask: Int) = Integer.numberOfTrailingZeros(mask)
        fun w32Mask(a: Int, mask: Int, v: Int) {
            if (mask == -1) { w32(a, v); return }
            w32(a, (r32(a) and mask.inv()) or ((v shl shiftOf(mask)) and mask))
        }
        fun w16Mask(a: Int, mask: Int, v: Int) = w16(a, (r16(a) and mask.inv()) or ((v shl shiftOf(mask)) and mask))
        fun w8Mask(a: Int, mask: Int, v: Int) = w8(a, (r8(a) and mask.inv()) or ((v shl shiftOf(mask)) and mask))
        fun r32Mask(a: Int, mask: Int) = (r32(a) and mask) ushr shiftOf(mask)
        fun set32(a: Int, bits: Int) = w32(a, r32(a) or bits)
        fun clr32(a: Int, bits: Int) = w32(a, r32(a) and bits.inv())
        fun set8(a: Int, bits: Int) = w8(a, r8(a) or bits)
        fun clr8(a: Int, bits: Int) = w8(a, r8(a) and bits.inv())

        // --- BB (PHY) registers sit at cr_base 0x10000 (phy.c rtw89_phy_gen_ax) ---
        fun phyRead(a: Int) = r32(a + PHY_CR_BASE)
        fun phyWrite(a: Int, v: Int) = w32(a + PHY_CR_BASE, v)
        fun phyMask(a: Int, mask: Int, v: Int) = w32Mask(a + PHY_CR_BASE, mask, v)
        fun phySet(a: Int, bits: Int) = set32(a + PHY_CR_BASE, bits)
        fun phyClr(a: Int, bits: Int) = clr32(a + PHY_CR_BASE, bits)

        // --- RF registers: direct window per path (rtw89_phy_read_rf / rtw89_phy_write_rf, rf_base_addr) ---
        private fun rfAddr(path: Int, addr: Int) = (if (path == 0) RF_BASE_A else RF_BASE_B) + ((addr and 0xff) shl 2)
        fun rfRead(path: Int, addr: Int) = (phyRead(rfAddr(path, addr)) and RFREG_MASK)
        fun rfWrite(path: Int, addr: Int, mask: Int, v: Int) {
            phyMask(rfAddr(path, addr), mask and RFREG_MASK, v)
        }

        fun dump() = "SYS_CFG1 0x%08x DMAC 0x%08x CMAC 0x%08x RX_FLTR 0x%08x PPDU_STAT 0x%08x HCI 0x%08x FWDL 0x%02x RF18 0x%05x"
            .format(r32(R_AX_SYS_CFG1), r32(R_AX_DMAC_FUNC_EN), r32(R_AX_CMAC_FUNC_EN), r32(R_AX_RX_FLTR_OPT),
                r32(R_AX_PPDU_STAT), r32(R_AX_HCI_FUNC_EN), r8(R_AX_WCPU_FW_CTRL), rfRead(0, RR_CFGCH))

        private fun checkStop() { if (stop) throw IOException("stopped") }

        private fun poll(what: String, timeoutMs: Long, ok: () -> Boolean) {
            val end = System.currentTimeMillis() + timeoutMs
            while (!ok()) {
                if (System.currentTimeMillis() > end) throw IOException("$what didn't complete")
                checkStop()
            }
        }

        // --- bring-up (core.c rtw89_core_start) ---
        fun bringUp(ch: Int) {
            up = false; txfirCh14 = null
            onStatus("$label · powering on…")
            readChipVersion()
            powerOn()
            onStatus("$label · loading firmware…")
            macInit()
            checkStop()
            readEfuse()
            // rtw89_chip_reset_bb_rf: disable, then enable BB / RF.
            disableBbRf(); enableBbRf()
            onStatus("$label · loading radio tables…")
            initBbReg()
            checkStop()
            initRfReg()
            checkStop()
            dmInit()
            grantAntennaToWifi()
            // Deviation: rtw89_mac_set_edcca_mode_bands / cfg_phy_rpt_bands are empty on AX chips; RTS threshold is TX only.
            cfgPpduStatus(true)
            enterMonitor()
            setChannel(ch)
            up = true
            UsbWifi.log("$label: monitor live ch $ch — ${dump()}")
        }

        private fun readChipVersion() {
            val v = r32(R_AX_SYS_CFG1)
            UsbWifi.log("$label: SYS_CFG1 0x%08x".format(v))
            if (v == 0 || v == -1) throw IOException("chip not responding (SYS_CFG1 0x%08x)".format(v))
            cv = (v and B_AX_CHIP_VER_MASK) ushr shiftOf(B_AX_CHIP_VER_MASK)
            // rtw89_read_chip_ver: an 8852A that reports cut B or below is cut A when GPIO0_7_FUNC_SEL reads 0xdeadbeef.
            if (cv <= CHIP_CBV) cv = if (r32(R_AX_GPIO0_7_FUNC_SEL) == R32_DEAD) CHIP_CAV else CHIP_CBV
            UsbWifi.log("$label: 8852A cut ${"ABCD".getOrElse(cv) { '?' }} (cv $cv)")
        }

        // --- power (mac.c rtw89_mac_pwr_on / rtw89_mac_power_switch) ---
        private fun powerOn() {
            if (!powerSwitch(true)) {
                UsbWifi.log("$label: power-on failed, power cycling once")
                powerSwitch(false)
                if (!powerSwitch(true)) throw IOException("power-on didn't complete (unplug the adapter and plug it back in)")
            }
            powered = true
        }

        fun powerOff() {
            powerSwitch(false)
            powered = false; up = false
        }

        private fun powerSwitch(on: Boolean): Boolean {
            // rtw89_mac_power_switch_boot_mode: USB adapters can come up in boot mode.
            if (r32Mask(R_AX_GPIO_MUXCFG, B_AX_BOOT_MODE) != 0) {
                UsbWifi.log("$label: boot mode set, clearing it")
                clr32(R_AX_SYS_PW_CTRL, B_AX_APFN_ONMAC)
                clr32(R_AX_SYS_STATUS1, B_AX_AUTO_WLPON)
                clr32(R_AX_GPIO_MUXCFG, B_AX_BOOT_MODE)
                clr32(R_AX_RSV_CTRL, B_AX_R_DIS_PRST)
            }
            if (on && r32Mask(R_AX_IC_PWR_STATE, B_AX_WLMAC_PWR_STE_MASK) == MAC_AX_MAC_ON) {
                // rtw89_mac_reset_pwr_state_ax: still on from a previous session (or storage mode): power off, then on.
                UsbWifi.log("$label: MAC already on, power cycling")
                return false
            }
            val ok = runPwrSeq(if (on) Rtl8852aTables.PWR_ON else Rtl8852aTables.PWR_OFF)
            if (!ok) return false
            // rtw89_mac_update_scoreboard (btc_sb = R_AX_SCOREBOARD) tells the Bluetooth side the WiFi state.
            w8(R_AX_SCOREBOARD + 3, if (on) MAC_AX_NOTIFY_TP_MAJOR else MAC_AX_NOTIFY_PWR_MAJOR)
            UsbWifi.log("$label: power ${if (on) "on" else "off"}")
            return true
        }

        /** rtw89_mac_sub_pwr_seq for USB rows of this cut. */
        private fun runPwrSeq(seq: Array<IntArray>): Boolean {
            val cut = 1 shl cv
            for (s in seq) {
                if (s[2] and cut == 0) continue
                val addr = s[1]; val msk = s[3]; val v = s[4]
                when (s[0]) {
                    Rtl8852aTables.PW -> w8(addr, (r8(addr) and msk.inv()) or (v and msk))
                    Rtl8852aTables.PD -> sleep(maxOf(1, addr / 1000))
                    Rtl8852aTables.PP -> {
                        val end = System.currentTimeMillis() + PWR_POLL_MS
                        while ((r8(addr) xor v) and msk != 0) {
                            if (System.currentTimeMillis() > end) {
                                UsbWifi.log("$label: power poll 0x%04x mask 0x%02x timed out".format(addr, msk))
                                return false
                            }
                            sleep(1)
                        }
                    }
                }
            }
            return true
        }

        // --- MAC init (mac.c rtw89_mac_init) ---
        private fun macInit() {
            var ok = false
            for (attempt in 1..FWDL_ATTEMPTS) {
                checkStop()
                if (attempt > 1) {
                    UsbWifi.log("$label: firmware didn't start — power cycle, try $attempt/$FWDL_ATTEMPTS")
                    powerSwitch(false); powerOn()
                }
                if (partialInit()) { ok = true; break }
            }
            if (!ok) throw IOException("firmware didn't start (unplug the adapter and plug it back in)")
            enableBbRf()
            sysInit()
            trxInit()
            // feat_init: nothing for BA CAM v0 (8852A).
            usbPostInit()
            // No early H2C is queued at this point.
            h2c(H2C_CAT_MAC, H2C_CL_MAC_FW_OFLD, H2C_FUNC_OFLD_CFG, OFLD_CFG, rack = false, dack = true)
            UsbWifi.log("$label: MAC ready")
        }

        /** rtw89_mac_partial_init: DMA on, DLE / HFC for the firmware download, USB pre-init, download. */
        private fun partialInit(): Boolean {
            set32(R_AX_HCI_FUNC_EN, B_AX_HCI_TXDMA_EN or B_AX_HCI_RXDMA_EN)
            // rtw89_mac_dmac_pre_init (AX)
            w32(R_AX_DMAC_FUNC_EN, B_AX_MAC_FUNC_EN or B_AX_DMAC_FUNC_EN or B_AX_DISPATCHER_EN or B_AX_PKT_BUF_EN)
            w32(R_AX_DMAC_CLK_EN, B_AX_DISPATCHER_CLK_EN)
            dleInit(dlfw = true)
            hfcInitH2cOnly()
            usbPreInit()
            return downloadFirmware()
        }

        private fun usbPreInit() {
            set32(R_AX_USB_HOST_REQUEST_2, B_AX_R_USBIO_MODE)
            clr32(R_AX_USB_WLAN0_1, B_AX_USBRX_RST or B_AX_USBTX_RST)
            var v = r32(R_AX_HCI_FUNC_EN)
            v = v and (B_AX_HCI_RXDMA_EN or B_AX_HCI_TXDMA_EN).inv()
            w32(R_AX_HCI_FUNC_EN, v)
            w32(R_AX_HCI_FUNC_EN, v or B_AX_HCI_RXDMA_EN or B_AX_HCI_TXDMA_EN)
        }

        private fun usbPostInit() {
            clr32(R_AX_USB3_MAC_NPI_CONFIG_INTF_0, B_AX_SSPHY_LFPS_FILTER)
            w8(R_AX_RXDMA_SETTING, if (usb3) USB3_BULKSIZE else USB2_BULKSIZE)
            for (ep in 5..12) {
                if (ep == 8) continue
                w8Mask(R_AX_USB_ENDPOINT_0, B_AX_EP_IDX, ep)
                w8(R_AX_USB_ENDPOINT_2 + 1, NUMP)
            }
            // rtw89_usb_rx_agg_cfg_v1. Deviation: BUF_SZ_4K 4 (16 KB) instead of 5 (20 KB), so an aggregate always
            // fits one 16 KB transfer (larger ones fail on some Android hosts).
            w32(R_AX_RXAGG_0, B_AX_RXAGG_0_EN or fieldPrep(B_AX_RXAGG_0_NUM_TH, 0) or
                fieldPrep(B_AX_RXAGG_0_TIME_32US_TH, 32) or fieldPrep(B_AX_RXAGG_0_BUF_SZ_4K, RXAGG_BUF_4K))
        }

        // --- DLE (mac.c dle_init) ---
        private fun dleInit(dlfw: Boolean) {
            checkMacEn(cmac = false)
            clr32(R_AX_DMAC_FUNC_EN, B_AX_DLE_WDE_EN or B_AX_DLE_PLE_EN)
            set32(R_AX_DMAC_CLK_EN, B_AX_DLE_WDE_CLK_EN or B_AX_DLE_PLE_CLK_EN)
            val wdeLnk = if (dlfw) 0 else 768; val wdeUnlnk = if (dlfw) 4096 else 0
            val pleLnk = if (dlfw) 64 else 3184
            // dle_mix_cfg: WDE 64 B pages, PLE 128 B pages placed after the WDE.
            var v = r32(R_AX_WDE_PKTBUF_CFG)
            v = replace(v, B_AX_WDE_PAGE_SEL_MASK, S_AX_WDE_PAGE_SEL_64)
            v = replace(v, B_AX_WDE_START_BOUND_MASK, 0)
            v = replace(v, B_AX_WDE_FREE_PAGE_NUM_MASK, wdeLnk)
            w32(R_AX_WDE_PKTBUF_CFG, v)
            v = r32(R_AX_PLE_PKTBUF_CFG)
            v = replace(v, B_AX_PLE_PAGE_SEL_MASK, S_AX_PLE_PAGE_SEL_128)
            v = replace(v, B_AX_PLE_START_BOUND_MASK, (wdeLnk + wdeUnlnk) * 64 / DLE_BOUND_UNIT)
            v = replace(v, B_AX_PLE_FREE_PAGE_NUM_MASK, pleLnk)
            w32(R_AX_PLE_PKTBUF_CFG, v)
            // Quotas (dle_mem_usb): min in bits 11:0, max in 27:16.
            if (dlfw) {
                // DLFW: WDE all 0 except the WCPU minimum taken from the SCC table (ext_wde_min_qt_wcpu); PLE {0,0,16,48,0..}.
                for ((i, q) in intArrayOf(0, 196, -1, 0, 0).withIndex()) if (q >= 0) w32(R_AX_WDE_QTA0_CFG + 4 * i, quota(q, 0))
                for ((i, q) in intArrayOf(0, 0, 16, 48, 0, 0, 0, 0, 0, 0, 0).withIndex()) w32(R_AX_PLE_QTA0_CFG + 4 * i, quota(q, q))
            } else {
                for ((i, q) in intArrayOf(512, 196, -1, 0, 60).withIndex()) if (q >= 0) w32(R_AX_WDE_QTA0_CFG + 4 * i, quota(q, q))
                val min = intArrayOf(1536, 0, 16, 48, 13, 13, 360, 0, 32, 40, 8)
                val max = intArrayOf(2654, 0, 1134, 48, 64, 13, 1478, 0, 64, 128, 120)
                for (i in min.indices) w32(R_AX_PLE_QTA0_CFG + 4 * i, quota(min[i], max[i]))
            }
            set32(R_AX_DMAC_FUNC_EN, B_AX_DLE_WDE_EN or B_AX_DLE_PLE_EN)
            poll("WDE init", 20) { r32(R_AX_WDE_INI_STATUS) and WDE_MGN_INI_RDY == WDE_MGN_INI_RDY }
            poll("PLE init", 20) { r32(R_AX_PLE_INI_STATUS) and PLE_MGN_INI_RDY == PLE_MGN_INI_RDY }
        }

        private fun quota(min: Int, max: Int) = (min and 0xfff) or ((max and 0xfff) shl 16)

        // --- HCI flow control (mac.c rtw89_mac_hfc_init, USB parameters) ---
        private fun hfcFuncEn(en: Boolean, h2cEn: Boolean) {
            var v = r32(R_AX_HCI_FC_CTRL)
            v = if (en) v or B_AX_HCI_FC_EN else v and B_AX_HCI_FC_EN.inv()
            v = if (h2cEn) v or B_AX_HCI_FC_CH12_EN else v and B_AX_HCI_FC_CH12_EN.inv()
            w32(R_AX_HCI_FC_CTRL, v)
        }

        /** hfc_init(reset, en = false, h2c_en = true): only the firmware-command channel. */
        private fun hfcInitH2cOnly() {
            checkMacEn(cmac = false)
            hfcFuncEn(false, false)
            w32(R_AX_CH_PAGE_CTRL, fieldPrep(B_AX_PREC_PAGE_CH12_MASK, HFC_H2C_PREC))
            w32(R_AX_HCI_FC_CTRL, replace(r32(R_AX_HCI_FC_CTRL), B_AX_HCI_FC_CH12_FULL_COND_MASK, 1))
            hfcFuncEn(false, true)
        }

        /** hfc_init(reset, en = true, h2c_en = true) with hfc_param_ini_usb. */
        private fun hfcInitFull() {
            checkMacEn(cmac = false)
            hfcFuncEn(false, false)
            for (ch in 0 until 12) {
                // rtw8852a_hfc_chcfg_usb: {22, 402} on ACH0/2/4/6, B0MG, B1MG, group 0
                val v = if (ch % 2 == 0) fieldPrep(B_AX_MIN_PG_MASK, 22) or fieldPrep(B_AX_MAX_PG_MASK, 402) else 0
                w32(R_AX_ACH0_PAGE_CTRL + 4 * ch, v)
            }
            // hfc_pub_ctrl: group 0 512, group 1 0, WP threshold 104
            w32(R_AX_PUB_PAGE_CTRL1, fieldPrep(B_AX_PUBPG_G0_MASK, 512) or fieldPrep(B_AX_PUBPG_G1_MASK, 0))
            w32(R_AX_WP_PAGE_CTRL2, fieldPrep(B_AX_WP_THRD_MASK, 104))
            w32(R_AX_CH_PAGE_CTRL, fieldPrep(B_AX_PREC_PAGE_CH011_MASK, 11) or fieldPrep(B_AX_PREC_PAGE_CH12_MASK, HFC_H2C_PREC))
            w32(R_AX_PUB_PAGE_CTRL2, fieldPrep(B_AX_PUBPG_ALL_MASK, 512))
            w32(R_AX_WP_PAGE_CTRL1, fieldPrep(B_AX_PREC_PAGE_WP_CH07_MASK, 76) or fieldPrep(B_AX_PREC_PAGE_WP_CH811_MASK, 25))
            var v = r32(R_AX_HCI_FC_CTRL)
            v = replace(v, B_AX_HCI_FC_MODE_MASK, RTW89_HCIFC_STF)
            v = replace(v, B_AX_HCI_FC_WD_FULL_COND_MASK, 1)
            v = replace(v, B_AX_HCI_FC_CH12_FULL_COND_MASK, 1)
            v = replace(v, B_AX_HCI_FC_WP_CH07_FULL_COND_MASK, 1)
            v = replace(v, B_AX_HCI_FC_WP_CH811_FULL_COND_MASK, 1)
            w32(R_AX_HCI_FC_CTRL, v)
            hfcFuncEn(true, true)
        }

        private fun checkMacEn(cmac: Boolean) {
            val (r, bits) = if (cmac) r32(R_AX_CMAC_FUNC_EN) to B_AX_CMAC_EN else r32(R_AX_DMAC_FUNC_EN) to (B_AX_MAC_FUNC_EN or B_AX_DMAC_FUNC_EN)
            if (r == R32_EA || r == R32_DEAD || r and bits != bits)
                throw IOException("${if (cmac) "CMAC" else "DMAC"} not enabled (0x%08x)".format(r))
        }

        // --- firmware download (fw.c __rtw89_fw_download, AX) ---
        private fun downloadFirmware(): Boolean {
            val f = fw ?: Rtl8852aTables.selectFw(t.fwFile, cv).also {
                fw = it
                UsbWifi.log("$label: firmware ${it.version} for cut ${it.cv}, ${it.sections.size} sections (${it.sections.joinToString { s -> "${s[1]} B" }})")
            }
            disableCpu()
            enableCpu()
            if (!pollOk(3200) { r8(R_AX_WCPU_FW_CTRL) and B_AX_H2C_PATH_RDY != 0 }) {
                UsbWifi.log("$label: firmware path not ready (FW_CTRL 0x%02x)".format(r8(R_AX_WCPU_FW_CTRL))); return false
            }
            // Header with PART_SIZE (w7 15:0) set to the chunk size, as an H2C without sequence bump.
            val hdr = f.header.copyOf()
            val w7 = (Rtl8852aTables.le32(hdr, 28) and 0xffff.inv()) or FWDL_SECTION_PER_PKT_LEN
            putLe32(hdr, 28, w7)
            val pkt = ByteArray(8 + hdr.size)
            putLe32(pkt, 0, H2C_CAT_MAC or (H2C_CL_MAC_FWDL shl 2) or (H2C_FUNC_MAC_FWHDR_DL shl 8) or ((h2cSeq and 0xff) shl 24))
            putLe32(pkt, 4, (hdr.size + 8) and 0x3fff)
            System.arraycopy(hdr, 0, pkt, 8, hdr.size)
            if (!sendFwcmd(pkt, 0, pkt.size, fwDl = false)) { UsbWifi.log("$label: firmware header not sent"); return false }
            if (!pollOk(3200) { r8(R_AX_WCPU_FW_CTRL) and B_AX_FWDL_PATH_RDY != 0 }) {
                UsbWifi.log("$label: firmware header not accepted (FW_CTRL 0x%02x)".format(r8(R_AX_WCPU_FW_CTRL))); return false
            }
            w32(R_AX_HALT_H2C_CTRL, 0)
            w32(R_AX_HALT_C2H_CTRL, 0)
            for ((i, s) in f.sections.withIndex()) {
                var off = s[0]; var left = s[1]
                while (left > 0) {
                    checkStop()
                    val n = minOf(left, FWDL_SECTION_PER_PKT_LEN)
                    if (!sendFwcmd(t.fwFile, off, n, fwDl = true)) {
                        // A failed chunk is sent once more before the whole download is retried.
                        if (!sendFwcmd(t.fwFile, off, n, fwDl = true)) { UsbWifi.log("$label: firmware section $i chunk at $off failed"); return false }
                    }
                    off += n; left -= n
                }
            }
            h2cSeq = 0
            sleep(5)
            var sts = 0
            val ok = pollOk(400) { sts = (r8(R_AX_WCPU_FW_CTRL) and B_AX_WCPU_FWDL_STS_MASK) ushr shiftOf(B_AX_WCPU_FWDL_STS_MASK); sts == FWDL_WCPU_FW_INIT_RDY }
            if (!ok) { UsbWifi.log("$label: firmware not running (status $sts, FW_CTRL 0x%02x)".format(r8(R_AX_WCPU_FW_CTRL))); return false }
            UsbWifi.log("$label: firmware ${f.version} running")
            return true
        }

        private fun pollOk(timeoutMs: Long, ok: () -> Boolean): Boolean {
            val end = System.currentTimeMillis() + timeoutMs
            while (!ok()) { if (System.currentTimeMillis() > end) return false; checkStop() }
            return true
        }

        /** rtw89_mac_disable_cpu_ax */
        private fun disableCpu() {
            clr32(R_AX_PLATFORM_ENABLE, B_AX_WCPU_EN)
            clr32(R_AX_WCPU_FW_CTRL, B_AX_WCPU_FWDL_EN or B_AX_H2C_PATH_RDY or B_AX_FWDL_PATH_RDY)
            clr32(R_AX_SYS_CLK_CTRL, B_AX_CPU_CLK_EN)
            // rtw89_disable_fw_watchdog: CPU-local registers through the indirect window (rtw89_mac_mem_write).
            w32(R_AX_FILTER_MODEL_ADDR, CPU_LOCAL_BASE_ADDR + R_AX_WDT_CTRL)
            w32(R_AX_INDIR_ACCESS_ENTRY, WDT_CTRL_ALL_DIS)
            w32(R_AX_FILTER_MODEL_ADDR, CPU_LOCAL_BASE_ADDR + R_AX_WDT_STATUS)
            w32(R_AX_INDIR_ACCESS_ENTRY, (r32(R_AX_INDIR_ACCESS_ENTRY) or B_AX_FS_WDT_INT) and B_AX_FS_WDT_INT_MSK.inv())
            clr32(R_AX_PLATFORM_ENABLE, B_AX_PLATFORM_EN)
            set32(R_AX_PLATFORM_ENABLE, B_AX_PLATFORM_EN)
        }

        /** rtw89_mac_enable_cpu_ax(boot_reason 0, dlfw true) */
        private fun enableCpu() {
            if (r32(R_AX_PLATFORM_ENABLE) and B_AX_WCPU_EN != 0) throw IOException("firmware CPU already running")
            for (r in intArrayOf(R_AX_UDM1, R_AX_UDM2, R_AX_HALT_H2C_CTRL, R_AX_HALT_C2H_CTRL, R_AX_HALT_H2C, R_AX_HALT_C2H)) w32(r, 0)
            set32(R_AX_SYS_CLK_CTRL, B_AX_CPU_CLK_EN)
            var v = r32(R_AX_WCPU_FW_CTRL)
            v = v and (B_AX_WCPU_FWDL_EN or B_AX_H2C_PATH_RDY or B_AX_FWDL_PATH_RDY).inv()
            v = replace(v, B_AX_WCPU_FWDL_STS_MASK, 0)
            w32(R_AX_WCPU_FW_CTRL, v or B_AX_WCPU_FWDL_EN)
            w16Mask(R_AX_BOOT_REASON, B_AX_BOOT_REASON_MASK, 0)
            set32(R_AX_PLATFORM_ENABLE, B_AX_WCPU_EN)
        }

        /**
         * One firmware command on the H2C pipe: 24-byte TX descriptor (DMA channel 12, [fwDl]) + data
         * (usb.c tx write for RTW89_TXCH_CH12). A transfer of a multiple of 512 B gets 4 zero bytes so
         * it ends with a short packet.
         */
        private fun sendFwcmd(src: ByteArray, from: Int, len: Int, fwDl: Boolean): Boolean {
            var size = len
            if ((size + TXWD_BODY_SIZE) % 512 == 0) size += 4
            val f = ByteArray(TXWD_BODY_SIZE + size)
            putLe32(f, 0, (CH_DMA_H2C shl 16) or (if (fwDl) 1 shl 20 else 0))
            putLe32(f, 8, size and 0x3fff)
            System.arraycopy(src, from, f, TXWD_BODY_SIZE, len)
            return conn.bulkTransfer(epOut, f, f.size, 1000) == f.size
        }

        /** fw.c rtw89_h2c_pkt_set_hdr + rtw89_h2c_tx: 8-byte header, then [payload]. */
        private fun h2c(cat: Int, cls: Int, func: Int, payload: ByteArray, rack: Boolean, dack: Boolean, from: Int = 0, len: Int = payload.size): Boolean {
            val b = ByteArray(8 + len)
            val r = rack || h2cSeq % 4 == 0
            putLe32(b, 0, (cat and 3) or ((cls and 0x3f) shl 2) or ((func and 0xff) shl 8) or ((h2cSeq and 0xff) shl 24))
            putLe32(b, 4, ((len + 8) and 0x3fff) or (if (r) 1 shl 14 else 0) or (if (dack) 1 shl 15 else 0))
            h2cSeq++
            System.arraycopy(payload, from, b, 8, len)
            val ok = sendFwcmd(b, 0, b.size, fwDl = false)
            if (!ok) UsbWifi.log("$label: H2C cat $cat class $cls func $func ($len B) not sent")
            return ok
        }

        private fun enableBbRf() {
            set8(R_AX_SYS_FUNC_EN, B_AX_FEN_BBRSTB or B_AX_FEN_BB_GLB_RSTN)
            set32(R_AX_WLRF_CTRL, B_AX_WLRF1_CTRL_7 or B_AX_WLRF1_CTRL_1 or B_AX_WLRF_CTRL_7 or B_AX_WLRF_CTRL_1)
            set8(R_AX_PHYREG_SET, PHYREG_SET_ALL_CYCLE)
        }

        private fun disableBbRf() {
            clr8(R_AX_SYS_FUNC_EN, B_AX_FEN_BBRSTB or B_AX_FEN_BB_GLB_RSTN)
            clr32(R_AX_WLRF_CTRL, B_AX_WLRF1_CTRL_7 or B_AX_WLRF1_CTRL_1 or B_AX_WLRF_CTRL_7 or B_AX_WLRF_CTRL_1)
            clr8(R_AX_PHYREG_SET, PHYREG_SET_ALL_CYCLE)
        }

        /** sys_init_ax: DMAC and CMAC 0 functions and clocks, OCP L1. */
        private fun sysInit() {
            w32(R_AX_DMAC_FUNC_EN, B_AX_MAC_FUNC_EN or B_AX_DMAC_FUNC_EN or B_AX_MAC_SEC_EN or B_AX_DISPATCHER_EN or
                B_AX_DLE_CPUIO_EN or B_AX_PKT_IN_EN or B_AX_DMAC_TBL_EN or B_AX_PKT_BUF_EN or B_AX_STA_SCH_EN or
                B_AX_TXPKT_CTRL_EN or B_AX_WD_RLS_EN or B_AX_MPDU_PROC_EN or B_AX_DMAC_CRPRT)
            w32(R_AX_DMAC_CLK_EN, B_AX_MAC_SEC_CLK_EN or B_AX_DISPATCHER_CLK_EN or B_AX_DLE_CPUIO_CLK_EN or B_AX_PKT_IN_CLK_EN or
                B_AX_STA_SCH_CLK_EN or B_AX_TXPKT_CTRL_CLK_EN or B_AX_WD_RLS_CLK_EN or B_AX_BBRPT_CLK_EN)
            set32(R_AX_CK_EN, B_AX_CMAC_CKEN or B_AX_PHYINTF_CKEN or B_AX_CMAC_DMA_CKEN or B_AX_PTCLTOP_CKEN or
                B_AX_SCHEDULER_CKEN or B_AX_TMAC_CKEN or B_AX_RMAC_CKEN)
            set32(R_AX_CMAC_FUNC_EN, B_AX_CMAC_EN or B_AX_CMAC_TXEN or B_AX_CMAC_RXEN or B_AX_PHYINTF_EN or
                B_AX_CMAC_DMA_EN or B_AX_PTCLTOP_EN or B_AX_SCHEDULER_EN or B_AX_TMAC_EN or B_AX_RMAC_EN or B_AX_CMAC_CRPRT)
            set32(R_AX_SPS_DIG_ON_CTRL0, B_AX_OCP_L1_MASK)
        }

        /** trx_init_ax: DMAC (DLE, HFC, scheduler, MPDU, security engine), then CMAC 0. */
        private fun trxInit() {
            dleInit(dlfw = false)
            // preload_init: not on 8852A.
            hfcInitFull()
            // sta_sch_init_ax
            checkMacEn(cmac = false)
            set8(R_AX_SS_CTRL, B_AX_SS_EN)
            poll("STA scheduler init", 20) { r32(R_AX_SS_CTRL) and B_AX_SS_INIT_DONE_1 != 0 }
            set32(R_AX_SS_CTRL, B_AX_SS_WARM_INIT_FLG)
            clr32(R_AX_SS_CTRL, B_AX_SS_NONEMPTY_SS2FINFO_EN)
            // mpdu_proc_init_ax
            w32(R_AX_ACTION_FWD0, TRXCFG_MPDU_PROC_ACT_FRWD)
            w32(R_AX_TF_FWD, TRXCFG_MPDU_PROC_TF_FRWD)
            set32(R_AX_MPDU_PROC, B_AX_APPEND_FCS or B_AX_A_ICV_ERR)
            w32(R_AX_CUT_AMSDU_CTRL, TRXCFG_MPDU_PROC_CUT_CTRL)
            // sec_eng_init_ax
            var v = r32(R_AX_SEC_ENG_CTRL)
            v = v or B_AX_CLK_EN_CGCMP or B_AX_CLK_EN_WAPI or B_AX_CLK_EN_WEP_TKIP or B_AX_SEC_TX_ENC or B_AX_SEC_RX_DEC or B_AX_MC_DEC or B_AX_BC_DEC
            w32(R_AX_SEC_ENG_CTRL, v and B_AX_TX_PARTIAL_MODE.inv())
            set32(R_AX_SEC_MPDU_PROC, B_AX_APPEND_ICV or B_AX_APPEND_MIC)
            cmacInit()
            // Deviation: the DMAC / CMAC error interrupt masks (enable_imr_ax, err_imr_ctrl_ax) only route error
            // reports to the firmware; they are left at their defaults.
            // set_host_rpr_ax (USB)
            w32Mask(R_AX_WDRLS_CFG, B_AX_WDRLS_MODE_MASK, RTW89_RPR_MODE_STF)
            clr32(R_AX_RLSRPT0_CFG0, B_AX_RLSRPT0_FLTR_MAP_MASK)
            w32Mask(R_AX_RLSRPT0_CFG1, B_AX_RLSRPT0_AGGNUM_MASK, 30)
            w32Mask(R_AX_RLSRPT0_CFG1, B_AX_RLSRPT0_TO_MASK, 255)
        }

        /** cmac_init_ax for MAC 0 (scheduler, address CAM, RX filter, CCA, NAV, SR, TMAC, TRX protocol, RMAC, common, PTCL). */
        private fun cmacInit() {
            checkMacEn(cmac = true)
            w32Mask(R_AX_PREBKF_CFG_1, B_AX_SIFS_MACTXEN_T1_MASK, SIFS_MACTXEN_T1)
            clr32(R_AX_CCA_CFG_0, B_AX_BTCCA_EN)
            w32Mask(R_AX_PREBKF_CFG_0, B_AX_PREBKF_TIME_MASK, SCH_PREBKF_24US)
            // addr_cam_init_ax
            w32(R_AX_ADDR_CAM_CTRL, r32(R_AX_ADDR_CAM_CTRL) or fieldPrep(B_AX_ADDR_CAM_RANGE_MASK, 0x7f) or B_AX_ADDR_CAM_CLR or B_AX_ADDR_CAM_EN)
            poll("address CAM reset", 20) { r16(R_AX_ADDR_CAM_CTRL) and B_AX_ADDR_CAM_CLR == 0 }
            // rx_fltr_init_ax: management, control and data frames to the host.
            for (r in intArrayOf(R_AX_MGNT_FLTR, R_AX_CTRL_FLTR, R_AX_DATA_FLTR)) w32(r, RX_FLTR_FRAME_TO_HOST)
            w32(R_AX_RX_FLTR_OPT, DEFAULT_AX_RX_FLTR)
            w16(R_AX_PLCP_HDR_FLTR, B_AX_CCK_CRC_CHK or B_AX_CCK_SIG_CHK or B_AX_LSIG_PARITY_CHK_EN or B_AX_SIGA_CRC_CHK or
                B_AX_VHT_SU_SIGB_CRC_CHK or B_AX_VHT_MU_SIGB_CRC_CHK or B_AX_HE_SIGB_CRC_CHK)
            // cca_ctrl_init_ax
            var v = r32(R_AX_CCA_CONTROL)
            v = v or B_AX_TB_CHK_BASIC_NAV or B_AX_TB_CHK_BTCCA or B_AX_TB_CHK_EDCCA or B_AX_TB_CHK_CCA_P20 or B_AX_SIFS_CHK_BTCCA or
                B_AX_SIFS_CHK_CCA_P20 or B_AX_CTN_CHK_INTRA_NAV or B_AX_CTN_CHK_BASIC_NAV or B_AX_CTN_CHK_BTCCA or B_AX_CTN_CHK_EDCCA or
                B_AX_CTN_CHK_CCA_S80 or B_AX_CTN_CHK_CCA_S40 or B_AX_CTN_CHK_CCA_S20 or B_AX_CTN_CHK_CCA_P20
            v = v and (B_AX_TB_CHK_TX_NAV or B_AX_TB_CHK_CCA_S80 or B_AX_TB_CHK_CCA_S40 or B_AX_TB_CHK_CCA_S20 or B_AX_SIFS_CHK_CCA_S80 or
                B_AX_SIFS_CHK_CCA_S40 or B_AX_SIFS_CHK_CCA_S20 or B_AX_CTN_CHK_TXNAV or B_AX_SIFS_CHK_EDCCA).inv()
            w32(R_AX_CCA_CONTROL, v)
            // _patch_dis_resp_chk (8852A)
            w32(R_AX_RSP_CHK_SIG, r32(R_AX_RSP_CHK_SIG) and (B_AX_RSP_CHK_TXNAV or B_AX_RSP_CHK_INTRA_NAV or B_AX_RSP_CHK_BASIC_NAV).inv())
            w32(R_AX_TRXPTCL_RESP_0, r32(R_AX_TRXPTCL_RESP_0) and (B_AX_RSP_CHK_SEC_CCA_80 or B_AX_RSP_CHK_SEC_CCA_40 or
                B_AX_RSP_CHK_SEC_CCA_20 or B_AX_RSP_CHK_BTCCA or B_AX_RSP_CHK_EDCCA or B_AX_RSP_CHK_CCA).inv())
            // nav_ctrl_init_ax
            set32(R_AX_WMAC_NAV_CTL, B_AX_WMAC_PLCP_UP_NAV_EN or B_AX_WMAC_TF_UP_NAV_EN or B_AX_WMAC_NAV_UPPER_EN)
            w32Mask(R_AX_WMAC_NAV_CTL, B_AX_WMAC_NAV_UPPER_MASK, NAV_25MS)
            // spatial_reuse_init_ax
            clr8(R_AX_RX_SR_CTRL, B_AX_SR_EN)
            set8(R_AX_BSSID_SRC_CTRL, B_AX_PLCP_SRC_EN)
            // tmac_init_ax
            clr32(R_AX_MAC_LOOPBACK, B_AX_MACLBK_EN)
            w32Mask(R_AX_TCR0, B_AX_TCR_UDF_THSD_MASK, TCR_UDF_THSD)
            w32Mask(R_AX_TXD_FIFO_CTRL, B_AX_TXDFIFO_HIGH_MCS_THRE_MASK, TXDFIFO_HIGH_MCS_THRE)
            w32Mask(R_AX_TXD_FIFO_CTRL, B_AX_TXDFIFO_LOW_MCS_THRE_MASK, TXDFIFO_LOW_MCS_THRE)
            // trxptcl_init_ax
            v = r32(R_AX_TRXPTCL_RESP_0)
            v = replace(v, B_AX_WMAC_SPEC_SIFS_CCK_MASK, WMAC_SPEC_SIFS_CCK)
            v = replace(v, B_AX_WMAC_SPEC_SIFS_OFDM_MASK, WMAC_SPEC_SIFS_OFDM_52A)
            w32(R_AX_TRXPTCL_RESP_0, v)
            set32(R_AX_RXTRIG_TEST_USER_2, B_AX_RXTRIG_FCSCHK_EN)
            w32Mask(R_AX_TRXPTCL_RRSR_CTL_0, B_AX_WMAC_RESP_REF_RATE_SEL, 0)
            w32Mask(R_AX_TRXPTCL_RRSR_CTL_0, B_AX_WMAC_RESP_RSC_MASK, 2)
            // rmac_init_ax
            w32Mask(R_AX_RESPBA_CAM_CTRL, B_AX_BACAM_RST_MASK, S_AX_BACAM_RST_ALL)
            if (!pollOk(2) { r32Mask(R_AX_RESPBA_CAM_CTRL, B_AX_BACAM_RST_MASK) == 0 }) UsbWifi.log("$label: BA CAM reset didn't finish")
            set8(R_AX_RESPBA_CAM_CTRL, B_AX_SSN_SEL)
            var d = r16(R_AX_DLK_PROTECT_CTL)
            d = replace(d, B_AX_RX_DLK_DATA_TIME_MASK, TRXCFG_RMAC_DATA_TO)
            d = replace(d, B_AX_RX_DLK_CCA_TIME_MASK, TRXCFG_RMAC_CCA_TO)
            w16(R_AX_DLK_PROTECT_CTL, d)
            w8Mask(R_AX_RCR, B_AX_CH_EN_MASK, 0x1)
            // RX MPDU limit: min(cma0_dma quota 360, 127 pages) x 128 B, capped at 11454 + 512, in 512 B units.
            w32Mask(R_AX_RX_FLTR_OPT, B_AX_RX_MPDU_MAX_LEN_MASK, minOf(127 * 128, 11454 + 512) / 512)
            if (cv == CHIP_CBV) {
                w16Mask(R_AX_DLK_PROTECT_CTL, B_AX_RX_DLK_CCA_TIME_MASK, 0)
                w16(R_AX_RCR, r16(R_AX_RCR) or (1 shl 12))
            }
            clr8(R_AX_PLCP_HDR_FLTR, B_AX_VHT_SU_SIGB_CRC_CHK)
            // cmac_com_init_ax
            v = r32(R_AX_TX_SUB_CARRIER_VALUE)
            v = replace(replace(replace(v, B_AX_TXSC_20M_MASK, 0), B_AX_TXSC_40M_MASK, 0), B_AX_TXSC_80M_MASK, 0)
            w32(R_AX_TX_SUB_CARRIER_VALUE, v)
            w32Mask(R_AX_PTCL_RRSR1, B_AX_RRSR_RATE_EN_MASK, RRSR_OFDM_CCK_EN)
            // ptcl_init_ax (USB, MAC 0)
            set8(R_AX_PTCL_COMMON_SETTING_0, B_AX_CMAC_TX_MODE_0 or B_AX_CMAC_TX_MODE_1)
            clr8(R_AX_PTCL_COMMON_SETTING_0, B_AX_PTCL_TRIGGER_SS_EN_0 or B_AX_PTCL_TRIGGER_SS_EN_1 or B_AX_PTCL_TRIGGER_SS_EN_UL)
            w8Mask(R_AX_PTCLRPT_FULL_HDL, B_AX_SPE_RPT_PATH_MASK, FWD_TO_WLCPU)
            w32Mask(R_AX_AGG_LEN_VHT_0, B_AX_AMPDU_MAX_LEN_VHT_MASK, 0x3FF80)
            // cmac_dma_init_ax: 8852B family only.
        }

        // --- efuse (efuse.c rtw89_parse_efuse_map_ax, 8852A: no power-cut steps, WiFi bank) ---
        private fun readEfuse() {
            // Linux only warns when autoload isn't flagged, then reads the map anyway.
            if (r16(R_AX_SYS_WL_EFUSE_CTRL) and B_AX_AUTOLOAD_SUS == 0) UsbWifi.log("$label: efuse autoload not flagged")
            if (r32Mask(R_AX_EFUSE_CTRL_1, B_AX_EF_CELL_SEL_MASK) != RTW89_EFUSE_BANK_WIFI) {
                w32Mask(R_AX_EFUSE_CTRL_1, B_AX_EF_CELL_SEL_MASK, RTW89_EFUSE_BANK_WIFI)
            }
            var reads = 0
            val cache = HashMap<Int, Int>()
            fun phy(addr: Int): Int = cache.getOrPut(addr) {
                reads++
                w32(R_AX_EFUSE_CTRL, fieldPrep(B_AX_EF_ADDR_MASK, addr) and B_AX_EF_RDY.inv())
                var v = 0
                poll("efuse read", 1000) { v = r32(R_AX_EFUSE_CTRL); v and B_AX_EF_RDY != 0 }
                v and 0xff
            }
            var log: ByteArray? = null
            for (attempt in 1..5) {
                cache.clear()
                log = runCatching { Rtl8852aTables.logicalEfuse(::phy) }.onFailure {
                    UsbWifi.log("$label: efuse dump $attempt failed — ${it.message}")
                }.getOrNull()
                if (log != null) break
            }
            val v = log?.get(Rtl8852aTables.EFUSE_RFE_TYPE)?.toInt()?.and(0xff)
            rfe = if (v == null || v == 0xff) 1 else v
            UsbWifi.log("$label: efuse $reads bytes read, board type ${v ?: "unreadable"}${if (rfe != v) " — using $rfe" else ""}")
        }

        // --- BB / RF tables (phy.c rtw89_phy_init_bb_reg, rtw89_phy_init_rf_reg) ---
        private fun walk(name: String, table: IntArray, config: (Int, Int) -> Unit): Boolean {
            var rows = 0
            var ok = Rtl8852aTables.walk(table, rfe, cv) { a, d -> rows++; config(a, d) }
            if (!ok && rows == 0 && rfe != 1) {
                // Fallback: an unknown board type has no branch in this table; the common board's branch beats nothing.
                UsbWifi.log("$label: $name has no branch for board type $rfe — using board type 1")
                ok = Rtl8852aTables.walk(table, 1, cv) { a, d -> rows++; config(a, d) }
            }
            UsbWifi.log("$label: $name ${if (ok) "loaded" else "stopped early"} ($rows rows)")
            return ok
        }

        private fun configBbReg(a: Int, d: Int) {
            when (a) {
                0xfe -> sleep(50); 0xfd -> sleep(5); 0xfc -> sleep(1)
                0xfb, 0xfa, 0xf9 -> {} // microsecond delays: a USB transfer takes longer
                else -> if (d != BYPASS_CR_DATA) phyWrite(a, d)
            }
        }

        private fun initBbReg() {
            walk("BB table", t.bb, ::configBbReg)
            // Deviation: init_txpwr_unit (TX power registers) skipped; there is no BB gain table on 8852A.
            bbReset()
        }

        /** rtw8852a_bb_reset */
        private fun bbReset() {
            phySet(R_P0_TXPW_RSTB, B_P0_TXPW_RSTB_MANON); phySet(R_P0_TSSI_TRK, B_P0_TSSI_TRK_EN)
            phySet(R_P1_TXPW_RSTB, B_P1_TXPW_RSTB_MANON); phySet(R_P1_TSSI_TRK, B_P1_TSSI_TRK_EN)
            bbResetAll()
            phyClr(R_P0_TXPW_RSTB, B_P0_TXPW_RSTB_MANON); phyClr(R_P0_TSSI_TRK, B_P0_TSSI_TRK_EN)
            phyClr(R_P1_TXPW_RSTB, B_P1_TXPW_RSTB_MANON); phyClr(R_P1_TSSI_TRK, B_P1_TSSI_TRK_EN)
        }

        private fun bbResetAll() {
            phyMask(R_RSTB_ASYNC, B_RSTB_ASYNC_ALL, 1)
            phyMask(R_RSTB_ASYNC, B_RSTB_ASYNC_ALL, 0)
            phyMask(R_RSTB_ASYNC, B_RSTB_ASYNC_ALL, 1)
        }

        private fun initRfReg() {
            for ((path, table) in listOf(t.radioA, t.radioB).withIndex()) {
                // rtw89_phy_config_rf_reg: write each value and keep (addr << 20 | data) for the firmware.
                val store = IntArray(RF_PAGE_SIZE * RF_PAGE_NUM)
                var n = 0; var dropped = 0
                walk("radio ${"AB"[path]} table", table) { a, d ->
                    when (a) {
                        0xfe -> sleep(50); 0xfd -> sleep(5); 0xfc -> sleep(1)
                        0xfb, 0xfa, 0xf9 -> {}
                        else -> {
                            rfWrite(path, a, RFREG_MASK, d)
                            if (n < store.size) store[n++] = (a shl 20) or d else dropped++
                        }
                    }
                }
                if (dropped > 0) {
                    UsbWifi.log("$label: radio ${"AB"[path]}: $dropped values over the firmware's limit — not sent")
                    continue // rtw89_phy_config_rf_reg_fw refuses an oversized set
                }
                var page = 0; var i = 0
                while (i < n && page < RF_PAGE_NUM) {
                    val len = minOf(RF_PAGE_SIZE, n - i)
                    val bytes = ByteArray(len * 4)
                    for (k in 0 until len) putLe32(bytes, k * 4, store[i + k])
                    h2c(H2C_CAT_OUTSRC, if (path == 0) H2C_CL_OUTSRC_RF_REG_A else H2C_CL_OUTSRC_RF_REG_B, page, bytes, rack = false, dack = false)
                    i += len; page++
                }
                UsbWifi.log("$label: radio ${"AB"[path]}: $n values sent to the firmware in $page pages")
            }
        }

        // --- dynamic mechanisms (phy.c rtw89_phy_dm_init), the parts that set hardware for RX ---
        private fun dmInit() {
            bbSetHw()
            phystsParsingInit()
            digReset()
            // cfo_init only stores the crystal value; bb_wrap_init and rfe_gpio are empty on 8852A; EDCCA and
            // TX-side settings are left out.
            initRfNctl()
            // Deviation: rtw8852a_rfk_init (RCK, DACK, RX DCK), set_txpwr_ctrl and power_trim skipped: calibration
            // code not ported yet. RX works uncalibrated, with a few dB less sensitivity.
            UsbWifi.log("$label: calibrations skipped (not ported)")
        }

        /** rtw8852a_bb_sethw */
        private fun bbSetHw() {
            phyClr(R_P0_EN_SOUND_WO_NDP, B_P0_EN_SOUND_WO_NDP)
            phyClr(R_P1_EN_SOUND_WO_NDP, B_P1_EN_SOUND_WO_NDP)
            if (cv <= CHIP_CCV) {
                phySet(R_RSTB_WATCH_DOG, B_P0_RSTB_WATCH_DOG)
                phyWrite(R_BRK_ASYNC_RST_EN_1, 0x864FA000.toInt())
                phyWrite(R_BRK_ASYNC_RST_EN_2, 0x43F)
                phyWrite(R_BRK_ASYNC_RST_EN_3, 0x7FFF)
                phySet(R_SPOOF_ASYNC_RST, B_SPOOF_ASYNC_RST)
                phySet(R_P0_TXPW_RSTB, B_P0_TXPW_RSTB_MANON)
                phySet(R_P1_TXPW_RSTB, B_P1_TXPW_RSTB_MANON)
                phySet(R_PLCP_HISTOGRAM, B_STS_PARSING_TIME)
            }
            phyMask(R_CFO_TRK0, B_CFO_TRK_MSK, 0x1f)
            phyMask(R_CFO_TRK1, B_CFO_TRK_MSK, 0x0c)
            phyMask(R_MAC_SEL, B_MAC_SEL_MOD, 0x0) // PHY 1 copy only with DBCC
            phyClr(R_NDP_BRK0, B_NDP_RU_BRK)
            phySet(R_NDP_BRK1, B_NDP_RU_BRK)
            // Deviation: bb_macid_ctrl_init (128 TX power limit entries) skipped, TX only.
        }

        /**
         * __rtw89_physts_parsing_init in monitor mode (dm_init runs it, entering monitor runs it again with the
         * monitor IEs; one pass with them ends in the same state).
         */
        private fun phystsParsingInit() {
            val mu = (1 shl RTW89_PHYSTS_IE09_FTR_0) or (1 shl RTW89_PHYSTS_IE10_FTR_PLCP_EXT)
            val su = 1 shl RTW89_PHYSTS_IE09_FTR_0
            phySet(R_PLCP_HISTOGRAM, B_STS_DIS_TRIG_BY_FAIL)
            phySet(R_PLCP_HISTOGRAM, B_STS_DIS_TRIG_BY_BRK)
            for (i in 0 until RTW89_EHT_PKT) {
                if (i == RTW89_RSVD_9) continue
                val addr = R_PHY_STS_BITMAP_ADDR_START + ((if (i > RTW89_RSVD_9) i - 1 else i) shl 2)
                var v = phyRead(addr)
                if (i == RTW89_HE_MU || i == RTW89_VHT_MU) {
                    v = v or (1 shl RTW89_PHYSTS_IE13_DL_MU_DEF) or mu
                } else if (i == RTW89_TRIG_BASE_PPDU) {
                    v = v or (1 shl RTW89_PHYSTS_IE13_DL_MU_DEF) or (1 shl RTW89_PHYSTS_IE01_CMN_OFDM)
                } else if (i >= RTW89_CCK_PKT) {
                    v = v and genmask(RTW89_PHYSTS_IE07_CMN_EXT_PATH_D, RTW89_PHYSTS_IE04_CMN_EXT_PATH_A).inv()
                    if (i == RTW89_CCK_PKT) v = v or (1 shl RTW89_PHYSTS_IE01_CMN_OFDM)
                    else if (i >= RTW89_HT_PKT) v = v or (1 shl RTW89_PHYSTS_IE20_DBG_OFDM_FD_USER_SEG_0)
                }
                if (i == RTW89_HE_PKT || i == RTW89_VHT_PKT) v = v or su
                phyWrite(addr, v and B_PHY_STS_BITMAP_MSK_52A)
            }
        }

        /**
         * rtw89_phy_dig_init -> dig_reset with no link: default gain (LNA 6, TIA 1, RXB 31 on cut A / B),
         * packet detection at its lowest threshold. Deviation: no dynamic gain control afterwards (Linux
         * adjusts it from the connected AP's signal, which a monitor doesn't have).
         */
        private fun digReset() {
            if (cv <= CHIP_CBV) {
                phyMask(R_PATH0_LNA_INIT, B_PATH0_LNA_INIT_IDX_MSK, 6); phyMask(R_PATH1_LNA_INIT, B_PATH1_LNA_INIT_IDX_MSK, 6)
                phyMask(R_PATH0_TIA_INIT, B_PATH0_TIA_INIT_IDX_MSK, 1); phyMask(R_PATH1_TIA_INIT, B_PATH1_TIA_INIT_IDX_MSK, 1)
                phyMask(R_PATH0_RXB_INIT, B_PATH0_RXB_INIT_IDX_MSK, 31); phyMask(R_PATH1_RXB_INIT, B_PATH1_RXB_INIT_IDX_MSK, 31)
            }
            phyMask(R_SEG0R_PD, B_SEG0R_PD_LOWER_BOUND_MSK, 0)
            phyMask(R_SEG0R_PD, B_SEG0R_PD_SPATIAL_REUSE_EN_MSK, 0)
            if (cv > CHIP_CBV) {
                phyMask(R_BMODE_PDTH_EN_V1, B_BMODE_PDTH_LIMIT_EN_MSK_V1, 0)
                phyMask(R_BMODE_PDTH_V1, B_BMODE_PDTH_LOWER_BOUND_MSK_V1, -111 and (B_BMODE_PDTH_LOWER_BOUND_MSK_V1 ushr shiftOf(B_BMODE_PDTH_LOWER_BOUND_MSK_V1)))
            }
            phyMask(R_PATH0_P20_FOLLOW_BY_PAGCUGC, B_PATH0_P20_FOLLOW_BY_PAGCUGC_EN_MSK, 0)
            phyMask(R_PATH0_S20_FOLLOW_BY_PAGCUGC, B_PATH0_S20_FOLLOW_BY_PAGCUGC_EN_MSK, 0)
            phyMask(R_PATH1_P20_FOLLOW_BY_PAGCUGC, B_PATH1_P20_FOLLOW_BY_PAGCUGC_EN_MSK, 0)
            phyMask(R_PATH1_S20_FOLLOW_BY_PAGCUGC, B_PATH1_S20_FOLLOW_BY_PAGCUGC_EN_MSK, 0)
        }

        /** rtw89_phy_init_rf_nctl: IQK / DPK clocks, NCTL ready poll, NCTL table. */
        private fun initRfNctl() {
            phySet(R_IOQ_IQK_DPK, 0x3)
            phySet(R_GNT_BT_WGT_EN, 0x1)
            phySet(R_P0_PATH_RST, 0x8000000)
            phySet(R_P1_PATH_RST, 0x8000000)
            phyWrite(R_NCTL_CFG, 0x8)
            val ready = pollOk(10) { phyWrite(0x8080, 0x4); phyRead(0x8080) == 0x4 }
            if (!ready) UsbWifi.log("$label: NCTL block didn't answer (0x%08x)".format(phyRead(0x8080)))
            walk("NCTL table", t.nctl, ::configBbReg)
        }

        // --- antenna shared with the chip's Bluetooth (coex.c rtw89_btc_ntfy_init, WiFi-only mode) ---

        /**
         * After power-on the Bluetooth side owns the antenna switch, and WiFi path B can share its 2.4 GHz antenna.
         * As Linux's _action_wl_only: WiFi takes the switch and holds the grant, Bluetooth's is off.
         * Deviation: the rest of rtw89_mac_coex_init and the firmware's time slots only arbitrate between the two
         * radios, which a fixed grant leaves nothing to do for.
         */
        private fun grantAntennaToWifi() {
            set8(R_AX_GPIO_MUXCFG, B_AX_ENBT)
            set8(R_AX_BT_COEX_CFG_2 + 1, B_AX_GNT_BT_POLARITY ushr 8)
            lteWrite(R_AX_LTE_SW_CFG_2, lteRead(R_AX_LTE_SW_CFG_2) and B_AX_WL_RX_CTRL)
            for (path in 0..1) rfWrite(path, RR_WLSEL, RFREG_MASK, 0) // RF grant debug off
            lteWrite(R_AX_LTE_SW_CFG_1, GNT_WIFI_ONLY)
            set8(R_AX_SYS_SDIO_CTRL + 3, B_AX_LTE_MUX_CTRL_PATH ushr 24) // rtw89_mac_cfg_ctrl_path(wl)
            UsbWifi.log("$label: antenna granted to WiFi (0x%08x, switch 0x%08x)".format(lteRead(R_AX_LTE_SW_CFG_1), r32(R_AX_SYS_SDIO_CTRL)))
        }

        /** The grant registers sit behind an indirect window; like Linux, a window that isn't ready is reported, then used anyway. */
        private fun lteReady() {
            if (!pollOk(50) { r8(R_AX_LTE_CTRL + 3) and 0x20 != 0 }) UsbWifi.log("$label: antenna grant registers not ready")
        }
        private fun lteRead(a: Int): Int { lteReady(); w32(R_AX_LTE_CTRL, 0x800f0000.toInt() or a); return r32(R_AX_LTE_RDATA) }
        private fun lteWrite(a: Int, v: Int) { lteReady(); w32(R_AX_LTE_WDATA, v); w32(R_AX_LTE_CTRL, 0xc00f0000.toInt() or a) }

        /** rtw89_mac_cfg_ppdu_status_ax: a PHY status report (signal strength) after each received PPDU. */
        private fun cfgPpduStatus(on: Boolean) {
            checkMacEn(cmac = true)
            if (!on) { clr32(R_AX_PPDU_STAT, B_AX_PPDU_STAT_RPT_EN); return }
            w32(R_AX_PPDU_STAT, B_AX_PPDU_STAT_RPT_EN or B_AX_APP_MAC_INFO_RPT or B_AX_APP_PLCP_HDR_RPT or B_AX_PPDU_STAT_RPT_CRC32)
            w32Mask(R_AX_HW_RPT_FWD, B_AX_FWD_PPDU_STAT_MASK, RTW89_PRPT_DEST_HOST)
        }

        /** Monitor RX filter (rtw89_ops_configure_filter in monitor mode + rtw89_mac_set_rx_fltr). */
        private fun enterMonitor() {
            val fltr = (DEFAULT_AX_RX_FLTR and (B_AX_A_MC or B_AX_A_A1_MATCH or B_AX_A_BCN_CHK_EN or B_AX_A_BC or
                B_AX_A_BC_CAM_MATCH or B_AX_A_UC_CAM_MATCH).inv()) or B_AX_SNIFFER_MODE
            w32(R_AX_RX_FLTR_OPT, (r32(R_AX_RX_FLTR_OPT) and B_AX_RX_FLTR_CFG_MASK.inv()) or (fltr and B_AX_RX_FLTR_CFG_MASK))
        }

        // --- channel (core.c rtw89_set_channel -> rtw8852a_set_channel_help / rtw8852a_set_channel), 20 MHz ---
        fun tune(ch: Int) = setChannel(ch)

        private fun setChannel(ch: Int) {
            // set_channel_help(enter). Deviation: the TX scheduler stop / resume is TX only.
            cfgPpduStatus(false)
            phyMask(R_UPD_P0, B_UPD_P0_EN, 0)          // dfs_en(false)
            tssiContEn(false)
            phyMask(R_ADC_FIFO, B_ADC_FIFO_RST, 0xf)   // adc_en(false)
            phyMask(R_RSTB_ASYNC, B_RSTB_ASYNC_ALL, 0) // bb_reset_en(false)
            setChannelMac(ch)
            setChannelBb(ch)
            // set_channel_help(exit)
            cfgPpduStatus(true)
            phyMask(R_ADC_FIFO, B_ADC_FIFO_RST, 0)
            phyMask(R_UPD_P0, B_UPD_P0_EN, 1)
            tssiContEn(true)
            phyMask(R_RSTB_ASYNC, B_RSTB_ASYNC_ALL, 1)
            // Deviation: rfk_band_changed (TSSI, TX only) skipped.
        }

        private fun tssiContEn(en: Boolean) {
            val v = if (en) 0 else 1
            for (base in intArrayOf(0x5800, 0x7800)) { phyMask(base + 0xdc, 1 shl 30, v); phyMask(base + 0x18, 1 shl 30, v) }
        }

        private fun setChannelMac(ch: Int) {
            clr8(R_AX_WMAC_RFMOD, B_AX_WMAC_RFMOD_MASK)
            w32(R_AX_TX_SUB_CARRIER_VALUE, 0)
            if (ch > 14) set8(R_AX_TXRATE_CHK, B_AX_CHECK_CCK_EN or B_AX_RTS_LIMIT_IN_OFDM6)
            else clr8(R_AX_TXRATE_CHK, B_AX_CHECK_CCK_EN or B_AX_RTS_LIMIT_IN_OFDM6)
        }

        private fun setChannelBb(ch: Int) {
            val g2 = ch <= 14
            if (g2) { // rtw8852a_ctrl_sco_cck, 20 MHz
                phyMask(R_RXSCOBC, B_RXSCOBC_TH, SCO_BARKER_TH[ch - 1])
                phyMask(R_RXSCOCCK, B_RXSCOCCK_TH, SCO_CCK_TH[ch - 1])
            }
            // rtw8852a_ctrl_ch
            chSetting(ch, 0)
            phyMask(R_PATH0_TIA_ERR_G1, B_PATH0_TIA_ERR_G1_SEL, if (g2) 1 else 0)
            chSetting(ch, 1)
            phyMask(R_P1_MODE, B_P1_MODE_SEL, if (g2) 1 else 0)
            phyMask(R_FC0_BW, B_FC0_BW_INV, scoMapping(ch))
            phyMask(R_BANDEDGE, B_BANDEDGE_EN, if (g2) 1 else 0)
            // CCK TX filter: only rewritten when it changes (TX only, but kept as Linux sets it).
            if (txfirCh14 != (ch == 14)) {
                val c = if (ch == 14) TXFIR_CH14 else TXFIR_OTHER
                for (k in TXFIR_REGS.indices) phyMask(TXFIR_REGS[k], TXFIR_MASKS[k], c[k])
                txfirCh14 = ch == 14
            }
            // rtw8852a_ctrl_bw, 20 MHz
            phyMask(R_FC0_BW, B_FC0_BW_SET, 0)
            phyMask(R_CHBW_MOD, B_CHBW_MOD_SBW, 0)
            phyMask(R_CHBW_MOD, B_CHBW_MOD_PRICH, 0)
            for (path in 0..1) bwSetting(path)
            if (g2) phyMask(R_RXCCA, B_RXCCA_DIS, 0)
            else { phyMask(R_RXCCA, B_RXCCA_DIS, 1); bbrstForRfk() }
            spurElimination(ch)
            phyMask(R_MAC_PIN_SEL, B_CH_IDX_SEG0, ch)
            bbResetAll()
        }

        private fun chSetting(ch: Int, path: Int) {
            var v = rfRead(path, RR_CFGCH)
            v = (v and 0x303ff.inv()) or ch
            if (ch > 14) v = v or (1 shl 16) or (1 shl 8)
            rfWrite(path, RR_CFGCH, RFREG_MASK, v)
        }

        private fun bwSetting(path: Int) {
            val adcSel = if (path == 0) 0x12d0 else 0x32d0
            val wbadcSel = if (path == 0) 0x12ec else 0x32ec
            var v = rfRead(path, RR_CFGCH) and ((1 shl 11) or (1 shl 10)).inv()
            phyMask(adcSel, 0x6000, 0x0)
            phyMask(wbadcSel, 0x30, 0x2)
            v = v or (1 shl 11) or (1 shl 10)
            rfWrite(path, RR_CFGCH, RFREG_MASK, v)
        }

        private fun bbrstForRfk() {
            phySet(R_P0_TSSI_TRK, B_P0_TSSI_TRK_EN); phySet(R_P1_TSSI_TRK, B_P1_TSSI_TRK_EN)
            bbResetAll()
            phyClr(R_P0_TSSI_TRK, B_P0_TSSI_TRK_EN); phyClr(R_P1_TSSI_TRK, B_P1_TSSI_TRK_EN)
        }

        private fun spurElimination(ch: Int) {
            val (nbi, csi) = when (ch) { 153 -> 0x210 to 0x7c0; 151 -> 0x210 to 0x40; 155 -> 0x2d0 to 0x740; else -> 0 to -1 }
            if (csi >= 0) {
                phyMask(R_P0_NBIIDX, B_P0_NBIIDX_VAL, nbi); phyMask(R_P1_NBIIDX, B_P1_NBIIDX_VAL, nbi)
                phyMask(R_SEG0CSI, B_SEG0CSI_IDX, csi)
            }
            val en = if (csi >= 0) 1 else 0
            phyMask(R_P0_NBIIDX, B_P0_NBIIDX_NOTCH_EN, en); phyMask(R_P1_NBIIDX, B_P1_NBIIDX_NOTCH_EN, en)
            phyMask(R_SEG0CSI_EN, B_SEG0CSI_EN, en)
        }
    }

    /**
     * Frames wait for the PPDU status report that follows them (core.c rtw89_core_rx: management and data
     * frames are queued per PPDU counter; the report with the same counter gives their signal strength).
     */
    internal class PpduQueue {
        private class Pending(val bytes: ByteArray, val rate: Int, val bw: Int)
        private val q = ArrayList<Pending>()
        var cnt = -1
        private var withRssi = 0L; private var without = 0L; private var reports = 0L

        fun clear() { q.clear(); cnt = -1 }

        fun add(b: ByteArray, from: Int, to: Int, rate: Int, bw: Int, sink: MonitorFrames, ch: Int) {
            if (q.size >= MAX_PENDING) flush(sink, ch)
            q += Pending(b.copyOfRange(from, to), rate, bw)
        }

        /** Delivers every waiting frame without a signal strength. */
        fun flush(sink: MonitorFrames, ch: Int) {
            val now = System.currentTimeMillis()
            for (p in q) sink.frame(p.bytes, 0, p.bytes.size, ch, null, now, null, null)
            without += q.size; q.clear()
        }

        /** A PPDU status for counter [c]: frames with the same rate and width get [rssi] (best, A, B). */
        fun report(c: Int, rate: Int, bw: Int, rssi: IntArray?, sink: MonitorFrames, ch: Int) {
            reports++
            val now = System.currentTimeMillis()
            for (p in q) {
                val match = rssi != null && c == cnt && p.rate == rate && p.bw == bw
                val best = if (match) rssi!![0].takeIf { it != NO_SIGNAL } else null
                if (best != null) withRssi++ else without++
                sink.frame(p.bytes, 0, p.bytes.size, ch, best, now,
                    if (match) rssi!![1].takeIf { it != NO_SIGNAL } else null, if (match) rssi!![2].takeIf { it != NO_SIGNAL } else null)
            }
            q.clear()
        }

        fun direct() { without++ }
        fun stats() = "PPDU reports $reports, frames with signal $withRssi, without $without"

        companion object { const val MAX_PENDING = 64 }
    }

    companion object {
        /** 2.4 GHz channels, every cycle. */
        internal val HOP_24 = UsbWifi.HOP_24
        /** 5 GHz channels without radar rules, every cycle. */
        internal val HOP_5 = intArrayOf(36, 40, 44, 48, 149, 153, 157, 161, 165)
        /** 5 GHz radar (DFS) channels, two per cycle. */
        internal val HOP_DFS = intArrayOf(52, 56, 60, 64, 100, 104, 108, 112, 116, 120, 124, 128, 132, 136, 140, 144)

        /** Channels of hop cycle [k]: all of 2.4 GHz, the common 5 GHz ones and two radar channels in turn. */
        internal fun hopCycle(k: Int): IntArray {
            val n = HOP_DFS.size
            val i = Math.floorMod(2 * k, n)
            return HOP_24 + HOP_5 + intArrayOf(HOP_DFS[i], HOP_DFS[(i + 1) % n])
        }

        private const val DWELL_MS = 200L
        private const val MAX_IO_FAILURES = 30
        private const val MAX_REVIVALS = 2
        private const val IO_ATTEMPTS = 10
        private const val FWDL_ATTEMPTS = 5
        private const val PWR_POLL_MS = 2000L
        /** rtw8852a_usb_info.bulkout_id[RTW89_DMA_H2C] */
        private const val H2C_PIPE = 2
        private const val RXAGG_BUF_4K = 4

        internal const val NO_SIGNAL = Int.MIN_VALUE
        private const val FCS_LEN = 4

        // --- RX (core.c rtw89_core_query_rxdesc, usb.c rtw89_usb_rx_handler) ---

        internal class RxDesc(val pktLen: Int, val type: Int, val macInfo: Boolean, val ppduCnt: Int, val rate: Int,
                              val bw: Int, val crcErr: Boolean, val long: Boolean, val frameType: Int, val dataAt: Int)

        internal fun rxDesc(b: ByteArray, off: Int): RxDesc {
            val d0 = Rtl8852aTables.le32(b, off); val d1 = Rtl8852aTables.le32(b, off + 4); val d3 = Rtl8852aTables.le32(b, off + 12)
            val long = d0 ushr 31 != 0
            val drv = ((d0 ushr 28) and 7) * 8
            // Linux leaves the shift field unused: the packet starts after the driver info and the descriptor.
            val rxd = if (long) RXD_LONG else RXD_SHORT
            return RxDesc(d0 and 0x3fff, (d0 ushr 24) and 0xf, (d0 ushr 23) and 1 != 0, (d1 ushr 4) and 7,
                (d1 ushr 16) and 0x1ff, (d1 ushr 30) and 3, (d3 ushr 9) and 1 != 0, long,
                if (long && off + 20 <= b.size) Rtl8852aTables.le32(b, off + 16) and 3 else -1, off + drv + rxd)
        }

        internal const val RXD_SHORT = 16
        internal const val RXD_LONG = 32
        private const val RX_TYPE_WIFI = 0
        private const val RX_TYPE_PPDU_STAT = 1

        /**
         * Signal strength from a PPDU status packet [b] [at, at + len): best of the two paths, path A, path B in
         * dBm (NO_SIGNAL when absent), or null when the report isn't usable (core.c rtw89_core_rx_process_*_ppdu).
         */
        internal fun ppduRssi(b: ByteArray, at: Int, len: Int, macInfo: Boolean): IntArray? {
            val end = at + len
            var p = at
            if (macInfo) {
                if (len < 8) return null
                val w0 = Rtl8852aTables.le32(b, at); val w1 = Rtl8852aTables.le32(b, at + 4)
                val usr = w0 and 0xf
                if (usr > PPDU_MAX_USR) return null
                p = at + 8 + usr * 4 + (if (usr and 1 != 0) 4 else 0) + (if ((w0 ushr 29) and 1 != 0) 96 else 0) + ((w1 ushr 16) and 0xff) * 8
            }
            if (p + 8 > end) return null
            val h0 = Rtl8852aTables.le32(b, p); val h1 = Rtl8852aTables.le32(b, p + 4)
            if ((h0 ushr 7) and 1 == 0) return null
            if (((h0 ushr 8) and 0xff) * 8 != end - p) return null
            fun dbm(raw: Int) = if (raw == 0) NO_SIGNAL else (raw ushr 1) - 110
            val a = h1 and 0xff; val bb = (h1 ushr 8) and 0xff
            return intArrayOf(dbm(maxOf(a, bb)), dbm(a), dbm(bb))
        }

        private const val PPDU_MAX_USR = 4

        internal fun parseRxBuf(b: ByteArray, n: Int, ch: Int, sink: MonitorFrames, pend: PpduQueue) {
            var off = 0
            while (off + RXD_SHORT <= n) {
                val d = rxDesc(b, off)
                if (d.pktLen == 0) break
                val end = d.dataAt + d.pktLen
                if (end > n) break // never report a frame cut at the end of a transfer
                when (d.type) {
                    RX_TYPE_WIFI -> {
                        if (d.ppduCnt != pend.cnt) { pend.flush(sink, ch); pend.cnt = d.ppduCnt }
                        if (!d.crcErr && d.pktLen >= 24 + FCS_LEN) {
                            val fe = end - FCS_LEN // the MAC appends the FCS
                            // Management and data frames wait for their PPDU status (PPDU_FILTER_BITMAP).
                            if (d.long && (d.frameType == 0 || d.frameType == 2)) pend.add(b, d.dataAt, fe, d.rate, d.bw, sink, ch)
                            else { pend.direct(); sink.frame(b, d.dataAt, fe, ch, null, System.currentTimeMillis(), null, null) }
                        }
                    }
                    RX_TYPE_PPDU_STAT -> pend.report(d.ppduCnt, d.rate, d.bw, ppduRssi(b, d.dataAt, d.pktLen, d.macInfo), sink, ch)
                }
                off += (end - off + 7) and 7.inv() // usb.c: next packet 8-byte aligned
            }
        }

        // --- channel tables (rtw8852a.c) ---

        private val SCO_BARKER_TH = intArrayOf(0x1cfea, 0x1d0e1, 0x1d1d7, 0x1d2cd, 0x1d3c3, 0x1d4b9, 0x1d5b0,
            0x1d6a6, 0x1d79c, 0x1d892, 0x1d988, 0x1da7f, 0x1db75, 0x1ddc4)
        private val SCO_CCK_TH = intArrayOf(0x27de3, 0x27f35, 0x28088, 0x281da, 0x2832d, 0x2847f, 0x285d2,
            0x28724, 0x28877, 0x289c9, 0x28b1c, 0x28c6e, 0x28dc1, 0x290ed)

        internal fun scoMapping(ch: Int) = when (ch) {
            1 -> 109; in 2..6 -> 108; in 7..10 -> 107; in 11..14 -> 106
            36, 38 -> 51; in 40..58 -> 50; in 60..64 -> 49; 100, 102 -> 48
            in 104..126 -> 47; in 128..151 -> 46; in 153..177 -> 45; else -> 0
        }

        private val TXFIR_REGS get() = intArrayOf(R_TXFIR0, R_TXFIR2, R_TXFIR4, R_TXFIR6, R_TXFIR8, R_TXFIRA, R_TXFIRC, R_TXFIRE)
        private val TXFIR_MASKS get() = intArrayOf(B_TXFIR_C01, B_TXFIR_C23, B_TXFIR_C45, B_TXFIR_C67, B_TXFIR_C89, B_TXFIR_CAB, B_TXFIR_CCD, B_TXFIR_CEF)
        private val TXFIR_CH14 = intArrayOf(0x3b13ff, 0x1c42de, 0xfdb0ad, 0xf60f6e, 0xfd8f92, 0x2d011, 0x1c02c, 0xfff00a)
        private val TXFIR_OTHER = intArrayOf(0x3d23ff, 0x29b354, 0xfc1c8, 0xfdb053, 0xf86f9a, 0xfaef92, 0xfe5fcc, 0xffdff5)

        // --- driver constants ---
        private const val PHY_CR_BASE = 0x10000
        private const val RF_BASE_A = 0xc000
        private const val RF_BASE_B = 0xd000
        private const val RFREG_MASK = 0xfffff
        private const val RR_CFGCH = 0x18
        private const val RR_WLSEL = 0x02
        /** rtw89_mac_cfg_gnt, both paths, RF and BB: WiFi's grant forced on, Bluetooth's forced off (LTE_SW_CFG_1). */
        internal const val GNT_WIFI_ONLY = 0x77007700
        private const val R32_DEAD = 0xdeadbeef.toInt()
        private const val R32_EA = 0xeaeaeaea.toInt()
        private const val MAC_REG_POOL_COUNT = 10
        private const val CHIP_CAV = 0
        private const val CHIP_CBV = 1
        private const val CHIP_CCV = 2
        private const val BYPASS_CR_DATA = 0xbabecafe.toInt()
        private const val RF_PAGE_SIZE = 500
        private const val RF_PAGE_NUM = 3
        private const val TXWD_BODY_SIZE = 24
        private const val CH_DMA_H2C = 12
        private const val FWDL_SECTION_PER_PKT_LEN = 2020
        private const val FWDL_WCPU_FW_INIT_RDY = 7
        private const val HFC_H2C_PREC = 32
        private const val H2C_CAT_MAC = 1
        private const val H2C_CL_MAC_FWDL = 3
        private const val H2C_FUNC_MAC_FWHDR_DL = 0
        private const val H2C_CL_MAC_FW_OFLD = 9
        private const val H2C_FUNC_OFLD_CFG = 0x14
        private const val H2C_CAT_OUTSRC = 2
        private const val H2C_CL_OUTSRC_RF_REG_A = 8
        private const val H2C_CL_OUTSRC_RF_REG_B = 9
        /** fw.c rtw89_fw_h2c_set_ofld_cfg */
        private val OFLD_CFG = byteArrayOf(0x09, 0x00, 0x00, 0x00, 0x5e, 0x00, 0x00, 0x00)
        private const val MAC_AX_NOTIFY_PWR_MAJOR = 0x80
        private const val MAC_AX_NOTIFY_TP_MAJOR = 0x81
        private const val MAC_AX_MAC_ON = 1
        private const val RTW89_EFUSE_BANK_WIFI = 0
        private const val TRXCFG_RMAC_CCA_TO = 32
        private const val TRXCFG_RMAC_DATA_TO = 15

        internal fun putLe32(b: ByteArray, i: Int, v: Int) {
            b[i] = v.toByte(); b[i + 1] = (v ushr 8).toByte(); b[i + 2] = (v ushr 16).toByte(); b[i + 3] = (v ushr 24).toByte()
        }

        internal fun genmask(h: Int, l: Int) = ((-1 ushr (31 - h)) ushr l) shl l
        internal fun fieldPrep(mask: Int, v: Int) = (v shl Integer.numberOfTrailingZeros(mask)) and mask
        internal fun replace(v: Int, mask: Int, f: Int) = (v and mask.inv()) or fieldPrep(mask, f)

        private fun sleep(ms: Int) = try { Thread.sleep(ms.toLong()) } catch (_: InterruptedException) {}
    }
}

// GENERATED-REGS-BEGIN (genconst.py from Linux rtw89 reg.h / mac.h / phy.h)
private const val B_ADC_FIFO_RST = 0xff000000.toInt()
private const val B_AX_ADDR_CAM_CLR = 0x100
private const val B_AX_ADDR_CAM_EN = 0x1
private const val B_AX_ADDR_CAM_RANGE_MASK = 0xff0000
private const val B_AX_AMPDU_MAX_LEN_VHT_MASK = 0xfffff
private const val B_AX_APFN_ONMAC = 0x100
private const val B_AX_APPEND_FCS = 0x1
private const val B_AX_APPEND_ICV = 0x2
private const val B_AX_APPEND_MIC = 0x1
private const val B_AX_APP_MAC_INFO_RPT = 0x2
private const val B_AX_APP_PLCP_HDR_RPT = 0x8
private const val B_AX_AUTOLOAD_SUS = 0x20
private const val B_AX_AUTO_WLPON = 0x400
private const val B_AX_A_A1_MATCH = 0x2
private const val B_AX_A_BC = 0x4
private const val B_AX_A_BCN_CHK_EN = 0x80
private const val B_AX_A_BC_CAM_MATCH = 0x20
private const val B_AX_A_ICV_ERR = 0x2
private const val B_AX_A_MC = 0x8
private const val B_AX_A_UC_CAM_MATCH = 0x10
private const val B_AX_BACAM_RST_MASK = 0x3
private const val B_AX_BBRPT_CLK_EN = 0x20000
private const val B_AX_BC_DEC = 0x4
private const val B_AX_BOOT_MODE = 0x80000
private const val B_AX_BOOT_REASON_MASK = 0x7
private const val B_AX_BTCCA_EN = 0x20
private const val B_AX_CCK_CRC_CHK = 0x1
private const val B_AX_CCK_SIG_CHK = 0x2
private const val B_AX_CHECK_CCK_EN = 0x1
private const val B_AX_CHIP_VER_MASK = 0xf000
private const val B_AX_CH_EN_MASK = 0xf
private const val B_AX_CLK_EN_CGCMP = 0x400
private const val B_AX_CLK_EN_WAPI = 0x200
private const val B_AX_CLK_EN_WEP_TKIP = 0x100
private const val B_AX_CMAC_ALLCKEN = 0xffffffff.toInt()
private const val B_AX_CMAC_CKEN = 0x40000000
private const val B_AX_CMAC_CRPRT = 0x80000000.toInt()
private const val B_AX_CMAC_DMA_CKEN = 0x10
private const val B_AX_CMAC_DMA_EN = 0x10
private const val B_AX_CMAC_EN = 0x40000000
private const val B_AX_CMAC_RXEN = 0x10000000
private const val B_AX_CMAC_TXEN = 0x20000000
private const val B_AX_CMAC_TX_MODE_0 = 0x1
private const val B_AX_CMAC_TX_MODE_1 = 0x2
private const val B_AX_CPU_CLK_EN = 0x4000
private const val B_AX_CTN_CHK_BASIC_NAV = 0x40
private const val B_AX_CTN_CHK_BTCCA = 0x20
private const val B_AX_CTN_CHK_CCA_P20 = 0x1
private const val B_AX_CTN_CHK_CCA_S20 = 0x2
private const val B_AX_CTN_CHK_CCA_S40 = 0x4
private const val B_AX_CTN_CHK_CCA_S80 = 0x8
private const val B_AX_CTN_CHK_EDCCA = 0x10
private const val B_AX_CTN_CHK_INTRA_NAV = 0x80
private const val B_AX_CTN_CHK_TXNAV = 0x100
private const val B_AX_DISPATCHER_CLK_EN = 0x40000
private const val B_AX_DISPATCHER_EN = 0x40000
private const val B_AX_DLE_CPUIO_CLK_EN = 0x80000
private const val B_AX_DLE_CPUIO_EN = 0x80000
private const val B_AX_DLE_PLE_CLK_EN = 0x800000
private const val B_AX_DLE_PLE_EN = 0x800000
private const val B_AX_DLE_WDE_CLK_EN = 0x4000000
private const val B_AX_DLE_WDE_EN = 0x4000000
private const val B_AX_DMAC_CRPRT = 0x80000000.toInt()
private const val B_AX_DMAC_FUNC_EN = 0x20000000
private const val B_AX_DMAC_TBL_EN = 0x200000
private const val B_AX_EF_ADDR_MASK = 0x7ff0000
private const val B_AX_EF_CELL_SEL_MASK = 0x300
private const val B_AX_EF_RDY = 0x20000000
private const val B_AX_ENBT = 0x20
private const val B_AX_EP_IDX = 0xf
private const val B_AX_FEN_BBRSTB = 0x1
private const val B_AX_FEN_BB_GLB_RSTN = 0x2
private const val B_AX_FS_WDT_INT = 0x100
private const val B_AX_FS_WDT_INT_MSK = 0x1
private const val B_AX_FWDL_PATH_RDY = 0x4
private const val B_AX_FWD_PPDU_STAT_MASK = 0x3
private const val B_AX_GNT_BT_POLARITY = 0x100
private const val B_AX_H2C_PATH_RDY = 0x2
private const val B_AX_HCI_FC_CH12_EN = 0x8
private const val B_AX_HCI_FC_CH12_FULL_COND_MASK = 0xc00
private const val B_AX_HCI_FC_EN = 0x1
private const val B_AX_HCI_FC_MODE_MASK = 0x6
private const val B_AX_HCI_FC_WD_FULL_COND_MASK = 0x30
private const val B_AX_HCI_FC_WP_CH07_FULL_COND_MASK = 0xc0
private const val B_AX_HCI_FC_WP_CH811_FULL_COND_MASK = 0x300
private const val B_AX_HCI_RXDMA_EN = 0x2
private const val B_AX_HCI_TXDMA_EN = 0x1
private const val B_AX_HE_SIGB_CRC_CHK = 0x40
private const val B_AX_LSIG_PARITY_CHK_EN = 0x4
private const val B_AX_LTE_MUX_CTRL_PATH = 0x4000000
private const val B_AX_MACLBK_EN = 0x1
private const val B_AX_MAC_FUNC_EN = 0x40000000
private const val B_AX_MAC_SEC_CLK_EN = 0x10000
private const val B_AX_MAC_SEC_EN = 0x10000
private const val B_AX_MAX_PG_MASK = 0x1fff0000
private const val B_AX_MC_DEC = 0x8
private const val B_AX_MIN_PG_MASK = 0x1fff
private const val B_AX_MPDU_PROC_EN = 0x10000000
private const val B_AX_OCP_L1_MASK = 0xe000
private const val B_AX_PHYINTF_CKEN = 0x20
private const val B_AX_PHYINTF_EN = 0x20
private const val B_AX_PKT_BUF_EN = 0x400000
private const val B_AX_PKT_IN_CLK_EN = 0x100000
private const val B_AX_PKT_IN_EN = 0x100000
private const val B_AX_PLATFORM_EN = 0x1
private const val B_AX_PLCP_SRC_EN = 0x1
private const val B_AX_PLE_FREE_PAGE_NUM_MASK = 0x1fff0000
private const val B_AX_PLE_PAGE_SEL_MASK = 0x3
private const val B_AX_PLE_START_BOUND_MASK = 0x3f00
private const val B_AX_PPDU_STAT_RPT_CRC32 = 0x20
private const val B_AX_PPDU_STAT_RPT_EN = 0x1
private const val B_AX_PREBKF_TIME_MASK = 0x1f
private const val B_AX_PREC_PAGE_CH011_MASK = 0x1ff
private const val B_AX_PREC_PAGE_CH12_MASK = 0x1ff0000
private const val B_AX_PREC_PAGE_WP_CH07_MASK = 0x1ff
private const val B_AX_PREC_PAGE_WP_CH811_MASK = 0x1ff0000
private const val B_AX_PTCLTOP_CKEN = 0x8
private const val B_AX_PTCLTOP_EN = 0x8
private const val B_AX_PTCL_TRIGGER_SS_EN_0 = 0x4
private const val B_AX_PTCL_TRIGGER_SS_EN_1 = 0x8
private const val B_AX_PTCL_TRIGGER_SS_EN_UL = 0x10
private const val B_AX_PUBPG_ALL_MASK = 0x1fff
private const val B_AX_PUBPG_G0_MASK = 0x1fff
private const val B_AX_PUBPG_G1_MASK = 0x1fff0000
private const val B_AX_RLSRPT0_AGGNUM_MASK = 0xff
private const val B_AX_RLSRPT0_FLTR_MAP_MASK = 0xf000000
private const val B_AX_RLSRPT0_TO_MASK = 0xff0000
private const val B_AX_RMAC_CKEN = 0x1
private const val B_AX_RMAC_EN = 0x1
private const val B_AX_RRSR_RATE_EN_MASK = 0xf00
private const val B_AX_RSP_CHK_BASIC_NAV = 0x200000
private const val B_AX_RSP_CHK_BTCCA = 0x2000000
private const val B_AX_RSP_CHK_CCA = 0x800000
private const val B_AX_RSP_CHK_EDCCA = 0x1000000
private const val B_AX_RSP_CHK_INTRA_NAV = 0x100000
private const val B_AX_RSP_CHK_SEC_CCA_20 = 0x4000000
private const val B_AX_RSP_CHK_SEC_CCA_40 = 0x8000000
private const val B_AX_RSP_CHK_SEC_CCA_80 = 0x10000000
private const val B_AX_RSP_CHK_TXNAV = 0x80000
private const val B_AX_RTS_LIMIT_IN_OFDM6 = 0x2
private const val B_AX_RXAGG_0_BUF_SZ_4K = 0xff
private const val B_AX_RXAGG_0_EN = 0x80000000.toInt()
private const val B_AX_RXAGG_0_NUM_TH = 0xff0000
private const val B_AX_RXAGG_0_TIME_32US_TH = 0xff00
private const val B_AX_RXTRIG_FCSCHK_EN = 0x100000
private const val B_AX_RX_DLK_CCA_TIME_MASK = 0xff00
private const val B_AX_RX_DLK_DATA_TIME_MASK = 0xf0
private const val B_AX_RX_FLTR_CFG_MASK = 0xffc0ffff.toInt()
private const val B_AX_RX_MPDU_MAX_LEN_MASK = 0x3f0000
private const val B_AX_R_DIS_PRST = 0x40
private const val B_AX_R_USBIO_MODE = 0x10
private const val B_AX_SCHEDULER_CKEN = 0x4
private const val B_AX_SCHEDULER_EN = 0x4
private const val B_AX_SEC_RX_DEC = 0x2
private const val B_AX_SEC_TX_ENC = 0x1
private const val B_AX_SIFS_CHK_BTCCA = 0x200000
private const val B_AX_SIFS_CHK_CCA_P20 = 0x10000
private const val B_AX_SIFS_CHK_CCA_S20 = 0x20000
private const val B_AX_SIFS_CHK_CCA_S40 = 0x40000
private const val B_AX_SIFS_CHK_CCA_S80 = 0x80000
private const val B_AX_SIFS_CHK_EDCCA = 0x100000
private const val B_AX_SIFS_MACTXEN_T1_MASK = 0x7f
private const val B_AX_SIGA_CRC_CHK = 0x8
private const val B_AX_SNIFFER_MODE = 0x1
private const val B_AX_SPE_RPT_PATH_MASK = 0x30
private const val B_AX_SR_EN = 0x1
private const val B_AX_SSN_SEL = 0x4
private const val B_AX_SSPHY_LFPS_FILTER = 0x80000000.toInt()
private const val B_AX_SS_EN = 0x1
private const val B_AX_SS_INIT_DONE_1 = 0x80000000.toInt()
private const val B_AX_SS_NONEMPTY_SS2FINFO_EN = 0x10000000
private const val B_AX_SS_WARM_INIT_FLG = 0x20000000
private const val B_AX_STA_SCH_CLK_EN = 0x1000000
private const val B_AX_STA_SCH_EN = 0x1000000
private const val B_AX_TB_CHK_BASIC_NAV = 0x40000000
private const val B_AX_TB_CHK_BTCCA = 0x20000000
private const val B_AX_TB_CHK_CCA_P20 = 0x1000000
private const val B_AX_TB_CHK_CCA_S20 = 0x2000000
private const val B_AX_TB_CHK_CCA_S40 = 0x4000000
private const val B_AX_TB_CHK_CCA_S80 = 0x8000000
private const val B_AX_TB_CHK_EDCCA = 0x10000000
private const val B_AX_TB_CHK_TX_NAV = 0x80000000.toInt()
private const val B_AX_TCR_UDF_THSD_MASK = 0x7f0000
private const val B_AX_TMAC_CKEN = 0x2
private const val B_AX_TMAC_EN = 0x2
private const val B_AX_TXDFIFO_HIGH_MCS_THRE_MASK = 0xf000
private const val B_AX_TXDFIFO_LOW_MCS_THRE_MASK = 0xf00
private const val B_AX_TXPKT_CTRL_CLK_EN = 0x2000000
private const val B_AX_TXPKT_CTRL_EN = 0x2000000
private const val B_AX_TXSC_20M_MASK = 0xf
private const val B_AX_TXSC_40M_MASK = 0xf0
private const val B_AX_TXSC_80M_MASK = 0xf00
private const val B_AX_TX_PARTIAL_MODE = 0x800
private const val B_AX_USBRX_RST = 0x200
private const val B_AX_USBTX_RST = 0x100
private const val B_AX_VHT_MU_SIGB_CRC_CHK = 0x20
private const val B_AX_VHT_SU_SIGB_CRC_CHK = 0x10
private const val B_AX_WCPU_EN = 0x2
private const val B_AX_WCPU_FWDL_EN = 0x1
private const val B_AX_WCPU_FWDL_STS_MASK = 0xe0
private const val B_AX_WDE_FREE_PAGE_NUM_MASK = 0x1fff0000
private const val B_AX_WDE_PAGE_SEL_MASK = 0x3
private const val B_AX_WDE_START_BOUND_MASK = 0x3f00
private const val B_AX_WDRLS_MODE_MASK = 0x3
private const val B_AX_WD_RLS_CLK_EN = 0x8000000
private const val B_AX_WD_RLS_EN = 0x8000000
private const val B_AX_WLMAC_PWR_STE_MASK = 0x300
private const val B_AX_WLRF1_CTRL_1 = 0x200
private const val B_AX_WLRF1_CTRL_7 = 0x8000
private const val B_AX_WLRF_CTRL_1 = 0x2
private const val B_AX_WLRF_CTRL_7 = 0x80
private const val B_AX_WL_RX_CTRL = 0x100
private const val B_AX_WMAC_NAV_UPPER_EN = 0x4000000
private const val B_AX_WMAC_NAV_UPPER_MASK = 0xff00
private const val B_AX_WMAC_PLCP_UP_NAV_EN = 0x20000
private const val B_AX_WMAC_RESP_REF_RATE_SEL = 0x200
private const val B_AX_WMAC_RESP_RSC_MASK = 0xc00
private const val B_AX_WMAC_RFMOD_MASK = 0x3
private const val B_AX_WMAC_SPEC_SIFS_CCK_MASK = 0xff
private const val B_AX_WMAC_SPEC_SIFS_OFDM_MASK = 0xff00
private const val B_AX_WMAC_TF_UP_NAV_EN = 0x10000
private const val B_AX_WP_THRD_MASK = 0x1fff
private const val B_BANDEDGE_EN = 0x40000000
private const val B_BMODE_PDTH_LIMIT_EN_MSK_V1 = 0x40000000
private const val B_BMODE_PDTH_LOWER_BOUND_MSK_V1 = 0xff000000.toInt()
private const val B_CFO_TRK_MSK = 0x7c00
private const val B_CHBW_MOD_PRICH = 0xf00
private const val B_CHBW_MOD_SBW = 0x3000
private const val B_CH_IDX_SEG0 = 0xff0000
private const val B_FC0_BW_INV = 0x7f
private const val B_FC0_BW_SET = 0xc0000000.toInt()
private const val B_MAC_SEL_MOD = 0x1c
private const val B_NDP_RU_BRK = 0x1
private const val B_P0_EN_SOUND_WO_NDP = 0x2
private const val B_P0_NBIIDX_NOTCH_EN = 0x1000
private const val B_P0_NBIIDX_VAL = 0xfff
private const val B_P0_RSTB_WATCH_DOG = 0x1
private const val B_P0_TSSI_TRK_EN = 0x40000000
private const val B_P0_TXPW_RSTB_MANON = 0x40000000
private const val B_P1_EN_SOUND_WO_NDP = 0x2
private const val B_P1_MODE_SEL = 0xc0000000.toInt()
private const val B_P1_NBIIDX_NOTCH_EN = 0x1000
private const val B_P1_NBIIDX_VAL = 0xfff
private const val B_P1_TSSI_TRK_EN = 0x40000000
private const val B_P1_TXPW_RSTB_MANON = 0x40000000
private const val B_PATH0_LNA_INIT_IDX_MSK = 0x7000000
private const val B_PATH0_P20_FOLLOW_BY_PAGCUGC_EN_MSK = 0x20
private const val B_PATH0_RXB_INIT_IDX_MSK = 0x3e0
private const val B_PATH0_S20_FOLLOW_BY_PAGCUGC_EN_MSK = 0x20
private const val B_PATH0_TIA_ERR_G1_SEL = 0xc0000000.toInt()
private const val B_PATH0_TIA_INIT_IDX_MSK = 0x20000
private const val B_PATH1_LNA_INIT_IDX_MSK = 0x7000000
private const val B_PATH1_P20_FOLLOW_BY_PAGCUGC_EN_MSK = 0x20
private const val B_PATH1_RXB_INIT_IDX_MSK = 0x3e0
private const val B_PATH1_S20_FOLLOW_BY_PAGCUGC_EN_MSK = 0x20
private const val B_PATH1_TIA_INIT_IDX_MSK = 0x20000
private const val B_PHY_STS_BITMAP_MSK_52A = 0x337cff3f
private const val B_RSTB_ASYNC_ALL = 0x2
private const val B_RXCCA_DIS = 0x80000000.toInt()
private const val B_RXSCOBC_TH = 0x7ffff
private const val B_RXSCOCCK_TH = 0x7ffff
private const val B_SEG0CSI_EN = 0x800000
private const val B_SEG0CSI_IDX = 0x7ff
private const val B_SEG0R_PD_LOWER_BOUND_MSK = 0x7c0
private const val B_SEG0R_PD_SPATIAL_REUSE_EN_MSK = 0x20000000
private const val B_SPOOF_ASYNC_RST = 0x8000
private const val B_STS_DIS_TRIG_BY_BRK = 0x4
private const val B_STS_DIS_TRIG_BY_FAIL = 0x8
private const val B_STS_PARSING_TIME = 0xf0000
private const val B_TXFIR_C01 = 0xffffff
private const val B_TXFIR_C23 = 0xffffff
private const val B_TXFIR_C45 = 0xffffff
private const val B_TXFIR_C67 = 0xffffff
private const val B_TXFIR_C89 = 0xffffff
private const val B_TXFIR_CAB = 0xffffff
private const val B_TXFIR_CCD = 0xffffff
private const val B_TXFIR_CEF = 0xffffff
private const val B_UPD_P0_EN = 0x80000000.toInt()
private const val CPU_LOCAL_BASE_ADDR = 0x18003000
private const val DEFAULT_AX_RX_FLTR = 0x30044be
private const val DLE_BOUND_UNIT = 0x2000
private const val FWD_TO_WLCPU = 0x1
private const val NAV_25MS = 0xc4
private const val NUMP = 0x1
private const val PHYREG_SET_ALL_CYCLE = 0x8
private const val PLE_MGN_INI_RDY = 0x3
private const val RRSR_OFDM_CCK_EN = 0x3
private const val RTW89_CCK_PKT = 0xb
private const val RTW89_DMA_H2C = 0xc
private const val RTW89_EHT_PKT = 0x10
private const val RTW89_HCIFC_STF = 0x1
private const val RTW89_HE_MU = 0x6
private const val RTW89_HE_PKT = 0xf
private const val RTW89_HT_PKT = 0xd
private const val RTW89_PHYSTS_IE01_CMN_OFDM = 0x1
private const val RTW89_PHYSTS_IE04_CMN_EXT_PATH_A = 0x4
private const val RTW89_PHYSTS_IE07_CMN_EXT_PATH_D = 0x7
private const val RTW89_PHYSTS_IE09_FTR_0 = 0x9
private const val RTW89_PHYSTS_IE10_FTR_PLCP_EXT = 0xa
private const val RTW89_PHYSTS_IE13_DL_MU_DEF = 0xd
private const val RTW89_PHYSTS_IE20_DBG_OFDM_FD_USER_SEG_0 = 0x14
private const val RTW89_PRPT_DEST_HOST = 0x1
private const val RTW89_RPR_MODE_STF = 0x1
private const val RTW89_RSVD_9 = 0x9
private const val RTW89_TRIG_BASE_PPDU = 0xa
private const val RTW89_TXCH_CH12 = 0xc
private const val RTW89_VHT_MU = 0x7
private const val RTW89_VHT_PKT = 0xe
private const val RX_FLTR_FRAME_TO_HOST = 0x55555555
private const val R_ADC_FIFO = 0x20fc
private const val R_AX_ACH0_PAGE_CTRL = 0x8a10
private const val R_AX_ACTION_FWD0 = 0x9c04
private const val R_AX_ADDR_CAM_CTRL = 0xce34
private const val R_AX_AGG_LEN_VHT_0 = 0xc618
private const val R_AX_BOOT_REASON = 0x1e6
private const val R_AX_BSSID_SRC_CTRL = 0xce4b
private const val R_AX_BT_COEX_CFG_2 = 0xda34
private const val R_AX_CCA_CFG_0 = 0xc340
private const val R_AX_CCA_CONTROL = 0xc390
private const val R_AX_CH_PAGE_CTRL = 0x8a04
private const val R_AX_CK_EN = 0xc004
private const val R_AX_CMAC_FUNC_EN = 0xc000
private const val R_AX_CMAC_REG_END = 0xffff
private const val R_AX_CMAC_REG_START = 0xc000
private const val R_AX_CTRL_FLTR = 0xce24
private const val R_AX_CUT_AMSDU_CTRL = 0x9c40
private const val R_AX_DATA_FLTR = 0xce2c
private const val R_AX_DLK_PROTECT_CTL = 0xce02
private const val R_AX_DMAC_CLK_EN = 0x8404
private const val R_AX_DMAC_FUNC_EN = 0x8400
private const val R_AX_EFUSE_CTRL = 0x30
private const val R_AX_EFUSE_CTRL_1 = 0x38
private const val R_AX_FILTER_MODEL_ADDR = 0xc04
private const val R_AX_GPIO0_7_FUNC_SEL = 0x2d0
private const val R_AX_GPIO_MUXCFG = 0x40
private const val R_AX_HALT_C2H = 0x16c
private const val R_AX_HALT_C2H_CTRL = 0x164
private const val R_AX_HALT_H2C = 0x168
private const val R_AX_HALT_H2C_CTRL = 0x160
private const val R_AX_HCI_FC_CTRL = 0x8a00
private const val R_AX_HCI_FUNC_EN = 0x8380
private const val R_AX_HW_RPT_FWD = 0x9c18
private const val R_AX_IC_PWR_STATE = 0x3f0
private const val R_AX_INDIR_ACCESS_ENTRY = 0x40000
private const val R_AX_LTE_CTRL = 0xdaf0
private const val R_AX_LTE_RDATA = 0xdaf8
private const val R_AX_LTE_SW_CFG_1 = 0x38
private const val R_AX_LTE_SW_CFG_2 = 0x3c
private const val R_AX_LTE_WDATA = 0xdaf4
private const val R_AX_MAC_LOOPBACK = 0xcc20
private const val R_AX_MGNT_FLTR = 0xce28
private const val R_AX_MPDU_PROC = 0x9c00
private const val R_AX_PHYREG_SET = 0x8040
private const val R_AX_PLATFORM_ENABLE = 0x88
private const val R_AX_PLCP_HDR_FLTR = 0xce04
private const val R_AX_PLE_INI_STATUS = 0x9100
private const val R_AX_PLE_PKTBUF_CFG = 0x9008
private const val R_AX_PLE_QTA0_CFG = 0x9040
private const val R_AX_PPDU_STAT = 0xce40
private const val R_AX_PREBKF_CFG_0 = 0xc338
private const val R_AX_PREBKF_CFG_1 = 0xc33c
private const val R_AX_PTCLRPT_FULL_HDL = 0xc660
private const val R_AX_PTCL_COMMON_SETTING_0 = 0xc600
private const val R_AX_PTCL_RRSR1 = 0xc090
private const val R_AX_PUB_PAGE_CTRL1 = 0x8a90
private const val R_AX_PUB_PAGE_CTRL2 = 0x8a94
private const val R_AX_RCR = 0xce00
private const val R_AX_RESPBA_CAM_CTRL = 0xce3c
private const val R_AX_RLSRPT0_CFG0 = 0x9410
private const val R_AX_RLSRPT0_CFG1 = 0x9414
private const val R_AX_RSP_CHK_SIG = 0xcc00
private const val R_AX_RSV_CTRL = 0x1c
private const val R_AX_RXAGG_0 = 0x8900
private const val R_AX_RXDMA_SETTING = 0x8908
private const val R_AX_RXTRIG_TEST_USER_2 = 0xccb0
private const val R_AX_RX_FLTR_OPT = 0xce20
private const val R_AX_RX_SR_CTRL = 0xce4a
private const val R_AX_SCOREBOARD = 0xac
private const val R_AX_SEC_ENG_CTRL = 0x9d00
private const val R_AX_SEC_MPDU_PROC = 0x9d04
private const val R_AX_SPS_DIG_ON_CTRL0 = 0x200
private const val R_AX_SS_CTRL = 0x9e10
private const val R_AX_SYS_CFG1 = 0xf0
private const val R_AX_SYS_CLK_CTRL = 0x8
private const val R_AX_SYS_FUNC_EN = 0x2
private const val R_AX_SYS_PW_CTRL = 0x4
private const val R_AX_SYS_SDIO_CTRL = 0x70
private const val R_AX_SYS_STATUS1 = 0xf4
private const val R_AX_SYS_WL_EFUSE_CTRL = 0xa
private const val R_AX_TCR0 = 0xca00
private const val R_AX_TF_FWD = 0x9c14
private const val R_AX_TRXPTCL_RESP_0 = 0xcc04
private const val R_AX_TRXPTCL_RRSR_CTL_0 = 0xcc08
private const val R_AX_TXD_FIFO_CTRL = 0xca1c
private const val R_AX_TXRATE_CHK = 0xc628
private const val R_AX_TX_SUB_CARRIER_VALUE = 0xc088
private const val R_AX_UDM1 = 0x1f4
private const val R_AX_UDM2 = 0x1f8
private const val R_AX_USB3_MAC_NPI_CONFIG_INTF_0 = 0x1114
private const val R_AX_USB_ENDPOINT_0 = 0x1060
private const val R_AX_USB_ENDPOINT_2 = 0x1068
private const val R_AX_USB_HOST_REQUEST_2 = 0x1078
private const val R_AX_USB_WLAN0_1 = 0x1174
private const val R_AX_WCPU_FW_CTRL = 0x1e0
private const val R_AX_WDE_INI_STATUS = 0x8d00
private const val R_AX_WDE_PKTBUF_CFG = 0x8c08
private const val R_AX_WDE_QTA0_CFG = 0x8c40
private const val R_AX_WDRLS_CFG = 0x9408
private const val R_AX_WDT_CTRL = 0x40
private const val R_AX_WDT_STATUS = 0x44
private const val R_AX_WLRF_CTRL = 0x2f0
private const val R_AX_WMAC_NAV_CTL = 0xcc80
private const val R_AX_WMAC_RFMOD = 0xc010
private const val R_AX_WP_PAGE_CTRL1 = 0x8aa0
private const val R_AX_WP_PAGE_CTRL2 = 0x8aa4
private const val R_BANDEDGE = 0x4498
private const val R_BMODE_PDTH_EN_V1 = 0x4b74
private const val R_BMODE_PDTH_V1 = 0x4b64
private const val R_BRK_ASYNC_RST_EN_1 = 0xdc0
private const val R_BRK_ASYNC_RST_EN_2 = 0xdc4
private const val R_BRK_ASYNC_RST_EN_3 = 0xdc8
private const val R_CFO_TRK0 = 0x4404
private const val R_CFO_TRK1 = 0x440c
private const val R_CHBW_MOD = 0x4978
private const val R_FC0_BW = 0x4974
private const val R_GNT_BT_WGT_EN = 0xc6c
private const val R_IOQ_IQK_DPK = 0xc60
private const val R_MAC_PIN_SEL = 0x734
private const val R_MAC_SEL = 0x9a4
private const val R_NCTL_CFG = 0x8000
private const val R_NDP_BRK0 = 0xda0
private const val R_NDP_BRK1 = 0xda4
private const val R_P0_EN_SOUND_WO_NDP = 0xd7c
private const val R_P0_NBIIDX = 0x469c
private const val R_P0_PATH_RST = 0x58ac
private const val R_P0_TSSI_TRK = 0x5818
private const val R_P0_TXPW_RSTB = 0x58dc
private const val R_P1_EN_SOUND_WO_NDP = 0x2d7c
private const val R_P1_MODE = 0x4718
private const val R_P1_NBIIDX = 0x4770
private const val R_P1_PATH_RST = 0x78ac
private const val R_P1_TSSI_TRK = 0x7818
private const val R_P1_TXPW_RSTB = 0x78dc
private const val R_PATH0_LNA_INIT = 0x4668
private const val R_PATH0_P20_FOLLOW_BY_PAGCUGC = 0x46a0
private const val R_PATH0_RXB_INIT = 0x4658
private const val R_PATH0_S20_FOLLOW_BY_PAGCUGC = 0x46a4
private const val R_PATH0_TIA_ERR_G1 = 0x4644
private const val R_PATH0_TIA_INIT = 0x4674
private const val R_PATH1_LNA_INIT = 0x473c
private const val R_PATH1_P20_FOLLOW_BY_PAGCUGC = 0x4774
private const val R_PATH1_RXB_INIT = 0x472c
private const val R_PATH1_S20_FOLLOW_BY_PAGCUGC = 0x4778
private const val R_PATH1_TIA_INIT = 0x4748
private const val R_PHY_STS_BITMAP_ADDR_START = 0x73c
private const val R_PLCP_HISTOGRAM = 0x738
private const val R_RSTB_ASYNC = 0x704
private const val R_RSTB_WATCH_DOG = 0xc
private const val R_RXCCA = 0x2344
private const val R_RXSCOBC = 0x23b0
private const val R_RXSCOCCK = 0x23b4
private const val R_SEG0CSI = 0x42ac
private const val R_SEG0CSI_EN = 0x42c4
private const val R_SEG0R_PD = 0x481c
private const val R_SPOOF_ASYNC_RST = 0xd84
private const val R_TXFIR0 = 0x2300
private const val R_TXFIR2 = 0x2304
private const val R_TXFIR4 = 0x2308
private const val R_TXFIR6 = 0x230c
private const val R_TXFIR8 = 0x2310
private const val R_TXFIRA = 0x2314
private const val R_TXFIRC = 0x2318
private const val R_TXFIRE = 0x231c
private const val R_UPD_P0 = 0x0
private const val SCH_PREBKF_24US = 0x18
private const val SIFS_MACTXEN_T1 = 0x47
private const val S_AX_BACAM_RST_ALL = 0x2
private const val S_AX_PLE_PAGE_SEL_128 = 0x1
private const val S_AX_WDE_PAGE_SEL_64 = 0x0
private const val TCR_UDF_THSD = 0x6
private const val TRXCFG_MPDU_PROC_ACT_FRWD = 0x2a95a95
private const val TRXCFG_MPDU_PROC_CUT_CTRL = 0x10e05f0
private const val TRXCFG_MPDU_PROC_TF_FRWD = 0xaa55
private const val TXDFIFO_HIGH_MCS_THRE = 0x7
private const val TXDFIFO_LOW_MCS_THRE = 0x7
private const val USB2_BULKSIZE = 0x1
private const val USB3_BULKSIZE = 0x0
private const val WDE_MGN_INI_RDY = 0x3
private const val WDT_CTRL_ALL_DIS = 0x0
private const val WMAC_SPEC_SIFS_CCK = 0xa
private const val WMAC_SPEC_SIFS_OFDM_52A = 0x15
// GENERATED-REGS-END
