package com.rfsentinel.app.usb

/*
 * Receive-only monitor mode for MediaTek MT7921AU USB WiFi 6E adapters (e.g. ALFA
 * AWUS036AXML, Comfast CF-952AX, Netgear A8000 / A7500, TP-Link TXE50UH): 2.4, 5 and
 * 6 GHz, driven from userspace over Android's USB host API - no root, no kernel driver.
 * Loads MediaTek's ROM patch and RAM firmware (assets/usbwifi/WIFI_*MT7961*.bin, from
 * linux-firmware; licence in LICENCE.mediatek), puts the radio in sniffer mode, hops the
 * three bands (6 GHz on its 15 preferred scanning channels, where access points beacon)
 * and reports the access points and client devices it hears. It never transmits.
 *
 * Ported from mt76-usb-macos by Network Weather (https://github.com/Network-Weather/mt76-usb-macos,
 * BSD-3-Clause-Clear), a transcription of the MT7921 path of the Linux mt76 driver
 * (openwrt/mt76: Copyright (C) 2020-2023 MediaTek Inc., (C) 2018 Lorenzo Bianconi,
 * (C) 2016 Felix Fietkau; BSD-3-Clause-Clear). Changes here: Android USB host API instead
 * of IOKit, no USB port reset (Android apps can't; the WFSYS reset covers a re-run),
 * commands sent while receiving don't wait for their answer on the shared receive
 * endpoint (it's counted as it arrives), frames with a bad checksum are dropped (a
 * corrupted address would show up as a phantom device), and every transmit path
 * (frame injection, TX descriptors) was left out.
 *
 * Also the MT7925U (WiFi 7, e.g. Netgear A8500 / A9000), "c3" (connac3) below: the same USB set-up and firmware
 * download, with other command and receive descriptors, one unified command instead of the MT7921's calibration,
 * filter and channel ones, and no raw signals. After the same project's mt7925u.py and rxd_connac3.py
 * (BSD-3-Clause-Clear) and mt76's mt7925 (openwrt/mt76, BSD-3-Clause-Clear). Its firmware is downloaded after asking.
 */

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager

/** [c3]: an MT7925U. */
class Mt7921uMonitor(private val c3: Boolean = false) {
    private val tag = if (c3) "MT7925U" else "MT7921AU"
    @Volatile var running = false; private set
    @Volatile private var stop = false

    private val frames = MonitorFrames()
    /** What holds a channel (lock-on) and which one comes next. */
    private val hold = ChannelHold(frames) { numbers(HOP.filter { it !in avoid }) }

    private lateinit var conn: UsbDeviceConnection
    private lateinit var epRx: UsbEndpoint
    private lateinit var epCmd: UsbEndpoint
    private lateinit var epData: UsbEndpoint
    private var seq = 0
    /** Where a firmware answer carries its status byte. */
    private val statusAt = if (c3) C3_RXD_STATUS_OFFSET else RXD_STATUS_OFFSET
    @Volatile private var ctlErrors = 0
    private var cmdsSent = 0; private var cmdsAnswered = 0

    fun abort() { stop = true }

    /** [run] ended because the adapter hung: opening it again may bring it back ([UsbWifi]). */
    @Volatile var reopen = false; private set
    /** Register accesses failed in a row, each already tried 3 times. */
    private var ctlFailRun = 0
    private val hung get() = ctlFailRun >= HUNG_AFTER
    /** Channels that made this adapter drop off USB before ([DropGuard]): not visited. */
    private var avoid = emptySet<Pair<Int, Int>>()
    private val drops = DropGuard()

    fun run(ctx: Context, device: UsbDevice, chipName: String, onStatus: (String) -> Unit,
            onFrame: (List<MonitorSighting>) -> Unit) {
        if (running) return
        // [stop] stays as it is: an abort that came just before must not be lost, and each session has its own instance.
        running = true; reopen = false; frames.clear(); ctlErrors = 0; ctlFailRun = 0; seq = 0; cmdsSent = 0; cmdsAnswered = 0
        val mgr = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        val c = mgr.openDevice(device) ?: run { onStatus("$chipName: couldn't reopen adapter"); running = false; return }
        conn = c
        try {
            UsbWifi.log("=== $tag bring-up (mt76 ${if (c3) "mt7925u" else "mt7921u"}) ===")
            // The WiFi function is the vendor-class interface with 2 bulk IN and 6 bulk OUT endpoints
            // (the others on these adapters are Bluetooth); roles by position, as mt76u_set_endpoints.
            val intf = wifiInterface(device) ?: run {
                UsbWifi.log("$tag: no interface with class ff/ff/ff and 2 bulk IN + 6 bulk OUT endpoints")
                onStatus("$chipName: WiFi interface not found"); return
            }
            BulkRx.claim(tag, c, intf) { stop }
            val (ins, outs) = bulkEndpoints(intf)
            epRx = ins[0]; epCmd = outs[0]; epData = outs[1]
            UsbWifi.log("$tag: interface ${intf.id}, bulk IN [${ins.joinToString { "0x%02x".format(it.address) }}] " +
                "OUT [${outs.joinToString { "0x%02x".format(it.address) }}]")
            var t0 = System.currentTimeMillis()

            val id = rrChecked(HW_CHIPID)
            if (id == null) {
                UsbWifi.log("$tag: the adapter doesn't answer register reads")
                reopen = true; onStatus("$chipName: the adapter doesn't answer - unplug it and plug it back in"); return
            }
            val chip = id and 0xffff
            UsbWifi.log("$tag: chip 0x%04x rev 0x%08x".format(chip, rr(HW_REV)))
            if (chip != (if (c3) CHIP_ID_7925 else CHIP_ID_7961)) { onStatus("$chipName: not an ${if (c3) "MT7925" else "MT7921"} (chip %04x)".format(chip)); return }

            onStatus("$chipName · loading firmware…")
            var newer = newerFirmware(ctx) // Settings: MediaTek's newer build, while it starts
            var patch = newer?.first ?: Firmware.read(ctx, if (c3) "WIFI_MT7925_PATCH_MCU_1_1_hdr.bin" else "WIFI_MT7961_patch_mcu_1_2_hdr.bin")
            var stockRam = newer?.second ?: Firmware.read(ctx, if (c3) "WIFI_RAM_CODE_MT7925_1_1.bin" else "WIFI_RAM_CODE_MT7961_1.bin")
            // Raw signals: MediaTek's firmware with Mtk79ICAP's I/Q patch, made in memory from the checked file.
            val rest = !c3 && DropGuard.rawRests(UsbWifi.rawMode, DropGuard.rawHungAt(ctx), DropGuard.rawHangs(ctx), System.currentTimeMillis())
            if (rest) UsbWifi.log("$tag: raw signals paused for ${DropGuard.rawRestMs(DropGuard.rawHangs(ctx)) / 86_400_000} days - the adapter hung right after a raw capture; WiFi scanning carries on")
            fun iqOf(stock: ByteArray) = if (c3 || rest || UsbWifi.rawMode == com.rfsentinel.app.util.Prefs.WifiRaw.OFF) null else Mt7921Iq.patch(stock).also {
                UsbWifi.log("$tag: raw signals " + if (it != null) "on - I/Q firmware patched in memory" else "off - the RAM firmware isn't the build the I/Q patch is for")
            }
            var iqRam = iqOf(stockRam)
            var ram = iqRam ?: stockRam
            iqFw = iqRam != null; iqLoaded = iqFw; iq = Iq()
            avoid = DropGuard.starting(ctx, device)
            if (avoid.isNotEmpty()) UsbWifi.log("$tag: not visiting ${DropGuard.names(avoid)} - the adapter dropped off USB there before")
            radioRestarts = 0; restartRadio = false; fastHop = true
            while (true) {
                var err = bringUp(patch, ram)
                if (newer != null) {
                    if (err == null) UsbWifi.log("MT7921AU: running the newer firmware chosen in Settings")
                    else {
                        UsbWifi.log("MT7921AU: the newer firmware didn't start ($err) - back to the usual one")
                        newer = null; newerFailed = true
                        patch = Firmware.read(ctx, "WIFI_MT7961_patch_mcu_1_2_hdr.bin"); stockRam = Firmware.read(ctx, "WIFI_RAM_CODE_MT7961_1.bin")
                        iqRam = iqOf(stockRam); ram = iqRam ?: stockRam; iqFw = iqRam != null; iqLoaded = iqFw
                        UsbWifi.log("$tag: WFSYS reset ${if (wfsysReset()) "done" else "not confirmed"}")
                        err = bringUp(patch, ram)
                    }
                }
                if (err != null && iqFw) {
                    // Fallback: the adapter keeps working as a WiFi scanner with the unmodified firmware.
                    UsbWifi.log("$tag: the I/Q firmware didn't start ($err) - back to MediaTek's firmware, raw signals off")
                    iqFw = false; iqLoaded = false; ram = stockRam
                    UsbWifi.log("$tag: WFSYS reset ${if (wfsysReset()) "done" else "not confirmed"}")
                    err = bringUp(patch, ram)
                }
                UsbWifi.rawCapable(iqFw)
                if (err != null) { onStatus("$chipName: $err - unplug the adapter and plug it back in"); return }

                onStatus("$chipName · starting monitor mode…")
                val (sniffer, rxPath) = monitorOn(wait = true)
                if (!sniffer) UsbWifi.log("$tag: sniffer mode not acknowledged (continuing)")
                val (band0, ch0) = HOP[0]
                if (!c3) UsbWifi.log("$tag: receive path (both antennas) ${if (rxPath) "set" else "not acknowledged (continuing)"}")
                tune(band0, ch0, wait = true)
                UsbWifi.log("$tag: started in %d ms - CONN_ON_MISC 0x%08x WLCFG_0 0x%08x, USB errors %d - monitor live ch %d".format(
                    System.currentTimeMillis() - t0, rr(CONN_ON_MISC), rr(UDMA_WLCFG_0), ctlErrors, ch0))
                onStatus("$chipName · live · 2.4 + 5 + 6 GHz monitor")
                rxLoop(chipName, onFrame, onStatus)
                val unplugged = mgr.deviceList.values.none { it.deviceName == device.deviceName }
                if (unplugged) drops.dropped()?.let { DropGuard.note(device, it) }
                if (hung && !stop && !unplugged) {
                    val afterRaw = System.currentTimeMillis() - iq.badStopAt < RAW_HANG_MS
                    if (afterRaw) DropGuard.rawHung(ctx)
                    UsbWifi.log("$tag: the adapter hangs (register reads fail${if (afterRaw) ", right after a raw capture" else ""}) - opening it again")
                    reopen = true; onStatus("$chipName: the adapter stopped answering - unplug it and plug it back in"); return
                }
                // The radio heard only faint signals ([rxLoop]): start it again from scratch (bringUp resets it first).
                if (stop || !restartRadio) break
                val afterRaw = System.currentTimeMillis() - iq.badStopAt < RAW_HANG_MS
                restartRadio = false
                if (!afterRaw) { radioRestarts++; restartedAt = System.currentTimeMillis() }
                if (fastHop && !afterRaw) { fastHop = false; UsbWifi.log("$tag: hopping with full calibration from now on") }
                UsbWifi.log("$tag: restarting the radio" + if (afterRaw) " after a raw capture that didn't stop" else ", number $radioRestarts of this session")
                t0 = System.currentTimeMillis()
                onStatus("$chipName · restarting the radio…")
            }
        } catch (e: Exception) {
            UsbWifi.log("$tag: bring-up error - ${UsbWifi.describe(e)}")
            onStatus("$chipName: error · ${e.message}")
        } finally {
            // Scanning stopped, adapter still plugged in: radio and receiver off, so it stops drawing on the battery.
            // mt792xu_cleanup: the WiFi subsystem reset stops the firmware and the radio.
            if (stop && fwStarted && !hung) runCatching { UsbWifi.log("$tag: WiFi subsystem off (${if (wfsysReset()) "reset done" else "reset not confirmed"})") }
            fwStarted = false
            runCatching { c.close() }
            running = false
        }
    }

    /** The newer firmware (patch, RAM code) when it's chosen, here, and hasn't failed on this adapter since it was plugged in. */
    private fun newerFirmware(ctx: Context): Pair<ByteArray, ByteArray>? {
        if (c3 || newerFailed || !com.rfsentinel.app.util.Prefs.mt7921NewFw(ctx)) return null
        return runCatching { Firmware.MT7961_NEWER.map { Firmware.read(ctx, it.name) }.let { (p, r) -> p to r } }
            .onFailure { UsbWifi.log("MT7921AU: newer firmware chosen but not usable (${it.message}) - using the usual one") }.getOrNull()
    }
    private var newerFailed = false

    private var fwStarted = false
    /** The I/Q firmware runs: raw-signal dwells can be taken ([iqTick]); cleared for good after repeated failures. */
    @Volatile private var iqFw = false
    /** The I/Q firmware is loaded, dwells taken or not: a last block can still arrive, and must not count as an answer. */
    private var iqLoaded = false
    private var iq = Iq()
    /** [rxLoop] asks [run] to start the radio again from scratch; how often it did this session. */
    @Volatile private var restartRadio = false
    private var radioRestarts = 0
    private var restartedAt = 0L

    /**
     * Monitor: receive everything (other networks, control frames), sniffer on, then (__mt7921_start) the receive
     * antennas as a mask, before the first channel switch. [wait]: for the answers, at bring-up only (the receive
     * loop reads them itself). Sniffer and antennas acknowledged.
     */
    private fun monitorOn(wait: Boolean): Pair<Boolean, Boolean> {
        // mt7925_configure_filter: one filter command, no bitmap edit and no antenna command.
        if (c3) return (mcuUni(UNI_BAND_CONFIG, c3FilterPayload(MONITOR_FILTER), wait = wait) and
            mcuUni(UNI_SNIFFER, snifferEnablePayload(true), wait = wait)) to true
        mcuCmd(ceCmd(CE_SET_RX_FILTER), rxFilterPayload(MONITOR_FILTER, 0, 0), wait = false)
        mcuCmd(ceCmd(CE_SET_RX_FILTER), rxFilterPayload(0, FIF_BIT_CLR, MONITOR_DROP_CLEAR), wait = false)
        val sniffer = mcuUni(UNI_SNIFFER, snifferEnablePayload(true), wait = wait)
        val (band0, ch0) = HOP[0]
        return sniffer to (mcuCmd(extCmd(EXT_SET_RX_PATH), chanInfoPayload(band0, ch0, RX_ANTENNAS), wait = wait) != null)
    }

    private fun wifiInterface(d: UsbDevice): UsbInterface? = (0 until d.interfaceCount).map { d.getInterface(it) }.firstOrNull { i ->
        i.interfaceClass == 0xff && i.interfaceSubclass == 0xff && i.interfaceProtocol == 0xff &&
            bulkEndpoints(i).let { (ins, outs) -> ins.size >= 2 && outs.size >= 6 }
    }

    private fun bulkEndpoints(i: UsbInterface): Pair<List<UsbEndpoint>, List<UsbEndpoint>> {
        val ins = ArrayList<UsbEndpoint>(); val outs = ArrayList<UsbEndpoint>()
        for (k in 0 until i.endpointCount) {
            val ep = i.getEndpoint(k)
            if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
            if (ep.direction == UsbConstants.USB_DIR_IN) ins += ep else outs += ep
        }
        return ins to outs
    }

    // ---- bring-up (mt7921u_probe .. __mt7921_init_hardware) ----

    /** Null when the firmware runs, else what failed. */
    private fun bringUp(patch: ByteArray, ram: ByteArray): String? {
        val misc = rr(CONN_ON_MISC)
        UsbWifi.log("$tag: CONN_ON_MISC 0x%08x".format(misc))
        // Still running from an earlier session (no replug in between): reset the WiFi subsystem first.
        if (misc and FW_N9_RDY != 0) {
            val ok = wfsysReset()
            UsbWifi.log("$tag: WFSYS reset ${if (ok) "done" else "not confirmed"}, CONN_ON_MISC 0x%08x".format(rr(CONN_ON_MISC)))
        }
        ctl(TYPE_VENDOR, VEND_POWER_ON, 0, 1, null, 0)
        if (!poll(CONN_ON_MISC, FW_PWR_ON, FW_PWR_ON, 500)) return "MCU didn't power on"
        if (!dmaInit()) return "DMA didn't start"
        wr(SWDEF_MODE, 0) // normal operating mode, set before the firmware download
        setBits(UDMA_TX_QSEL, FW_DL_EN)
        mcuCmd(CMD_NIC_POWER_CTRL, byteArrayOf(1, 0, 0, 0), wait = false)
        if (!poll(CONN_ON_MISC, TOP_MISC_FW_STATE, FW_PWR_ON, 1000)) UsbWifi.log("$tag: MCU not reporting ready for download (continuing)")
        loadPatch(patch)?.let { return it }
        loadRam(ram)?.let { return it }
        if (!poll(CONN_ON_MISC, FW_N9_RDY, FW_N9_RDY, 1500)) return "firmware didn't start"
        clearBits(UDMA_TX_QSEL, FW_DL_EN)
        UsbWifi.log("$tag: firmware running")
        // 5 and 6 GHz stay silent until the firmware has the chip's calibration data.
        if (!(if (c3) mcuUni(UNI_CHIP_CONFIG, C3_CAPABILITY, wait = true) else mcuCmd(ceCmd(CE_GET_NIC_CAPAB), ByteArray(0), wait = true) != null))
            return "no answer to the capability query"
        if (!(if (c3) mcuUni(UNI_EFUSE_CTRL, C3_EFUSE, wait = true) else mcuCmd(extCmd(EXT_EFUSE_BUFFER_MODE), byteArrayOf(0, 1, 0, 0), wait = true) != null))
            return "calibration not accepted"
        UsbWifi.log("$tag: calibration (efuse) pushed")
        fwStarted = true
        // mt792x_mac_init_band: each frame's own signal level in its descriptor ("instantaneous signal reporting"),
        // not the chip's default mode. Logged before and after, to see from a tester's log what it changed.
        for (r in RSCR) {
            val before = rrChecked(r)
            rmw(r, RSCR_RCPI_MODE or RSCR_RCPI_PARAM, RSCR_RCPI_PARAM)
            UsbWifi.log("$tag: signal reporting register 0x%08x: 0x%08x -> 0x%08x".format(r, before ?: -1, rrChecked(r) ?: -1))
        }
        return null
    }

    private fun dmaInit(): Boolean {
        // WFDMA prefetch rings and DMA scheduler (mt792xu_dma_init / mt792x_wfdma_init).
        intArrayOf(0, 1, 2, 3, 4, 16, 17).zip(intArrayOf(0x080, 0x0C0, 0x100, 0x140, 0x180, 0x280, 0x2C0)).forEach { (idx, base) ->
            rmw(0x7C024000 + 0x600 + (idx shl 2), 0xFF or 0xFFFF0000.toInt(), 4 or ((base shl 16) and 0xFFFF0000.toInt()))
        }
        clearBits(UWFDMA0_GLO_CFG, GLO_OMIT_RX_INFO)
        setBits(UWFDMA0_GLO_CFG, GLO_OMIT_TX_INFO or GLO_OMIT_RX_INFO_PFET2 or GLO_FW_DWLD_BYPASS_DMASHDL or GLO_TX_DMA_EN or GLO_RX_DMA_EN)
        rmw(DMA_SHDL + 0x010, 0xFFFF0000.toInt(), 0xFFE00000.toInt())
        clearBits(DMA_SHDL + 0x00C, 1 shl 16)
        rmw(DMA_SHDL + 0x01C, 0x00000FFF or 0x0FFF0000, 1)
        for (i in 0 until 5) wr(DMA_SHDL + 0x020 + (i shl 2), 0x3 or (0xFFF shl 16))
        for (i in 5 until 16) wr(DMA_SHDL + 0x020 + (i shl 2), 0)
        wr(DMA_SHDL + 0x060, 0x32013201); wr(DMA_SHDL + 0x064, 0x32013201)
        wr(DMA_SHDL + 0x068, 0x55555444); wr(DMA_SHDL + 0x06C, 0x55555444)
        wr(DMA_SHDL + 0x070, 0x76540132); wr(DMA_SHDL + 0x074, 0xFEDCBA98.toInt())
        setBits(WFDMA_DUMMY_CR, WFDMA_NEED_REINIT)
        // USB DMA: one frame per transfer (no RX aggregation).
        clearBits(UDMA_WLCFG_0, WL_RX_FLUSH)
        setBits(UDMA_WLCFG_0, WL_RX_EN or WL_TX_EN or WL_RX_MPSZ_PAD0 or TICK_1US_EN)
        rmw(UDMA_WLCFG_1, WL_TX_TMOUT_LMT, (USB_TX_TIMEOUT_LIMIT shl 8) and WL_TX_TMOUT_LMT)
        setBits(UDMA_WLCFG_0, WL_TX_TMOUT_FUNC_EN)
        clearBits(UDMA_WLCFG_0, WL_RX_AGG_TO or WL_RX_AGG_LMT)
        clearBits(UDMA_WLCFG_1, WL_RX_AGG_PKT_LMT)
        // Firmware answers arrive on the frame endpoint (EP4) from here on.
        if (!poll(UWFDMA0_GLO_CFG, GLO_RX_DMA_BUSY, 0, 1000)) return false
        clearBits(UWFDMA0_GLO_CFG, GLO_RX_DMA_EN)
        setBits(WFDMA_HOST_CONFIG, HOST_CONFIG_USB_RXEVT_EP4_EN)
        setBits(UWFDMA0_GLO_CFG, GLO_RX_DMA_EN)
        epctlRstOpt(false)
        return true
    }

    private fun epctlRstOpt(reset: Boolean) {
        val mask = 0x3F0 or 0x700000
        uhwRmw(SSUSB_EPCTL_CSR_EP_RST_OPT, mask, if (reset) mask else 0)
    }

    /** mt792xu_wfsys_reset with the MT7921 descriptor, or the MT7925's: another register, and done when a status word reads its one value. */
    private fun wfsysReset(): Boolean {
        setBits(UDMA_WLCFG_0, WL_RX_FLUSH)
        poll(UDMA_WLCFG_0, WL_RX_BUSY or WL_TX_BUSY, 0, 1000)
        epctlRstOpt(false)
        if (c3) {
            uhwRmw(C3_WF_SUBSYS_RST, 0, WF_WHOLE_PATH)
            sleep(20)
            uhwRmw(C3_WF_SUBSYS_RST, WF_WHOLE_PATH, 0)
            repeat(10) { if (uhwRr(C3_WFSYS_INIT_DONE_ADDR) == C3_WFSYS_INIT_DONE) return true; sleep(100) }
            return false
        }
        uhwRmw(CBTOP_RGU_WF_SUBSYS_RST, 0, WF_WHOLE_PATH)
        sleep(1)
        uhwRmw(CBTOP_RGU_WF_SUBSYS_RST, WF_WHOLE_PATH, 0)
        uhwWr(UDMA_CONN_INFRA_STATUS_SEL, 0)
        repeat(2) {
            uhwRr(UDMA_CONN_INFRA_STATUS)?.let { if (it and UDMA_CONN_WFSYS_INIT_DONE != 0) return true }
            sleep(100)
        }
        return false
    }

    private fun loadPatch(blob: ByteArray): String? {
        val sem = mcuCmd(CMD_PATCH_SEM_CONTROL, le32Bytes(1), wait = true)?.let { it[statusAt].toInt() and 0xff } ?: -1
        if (sem == PATCH_IS_DL) { UsbWifi.log("$tag: ROM patch already applied"); return null }
        if (sem != PATCH_NOT_DL_SEM_SUCCESS) return "no ROM patch semaphore ($sem)"
        try {
            val secs = parsePatch(blob) ?: return "ROM patch file malformed"
            UsbWifi.log("$tag: ROM patch '${asciiz(blob, 0, 16)}', ${secs.size} section(s)")
            for (s in secs) {
                if (s.type and 0xFFFF != 0x2) return "ROM patch section type 0x%x".format(s.type)
                if (!initDownload(s.addr, s.len, patchDataMode(s.secInfo))) return "ROM patch download refused"
                if (!sendScatter(blob, s.offs, s.len)) return "ROM patch upload failed"
            }
            val st = mcuCmd(CMD_PATCH_FINISH_REQ, ByteArray(4), wait = true)?.let { it[statusAt].toInt() and 0xff } ?: -1
            if (st != 0) return "ROM patch not started ($st)"
            UsbWifi.log("$tag: ROM patch applied")
            return null
        } finally {
            mcuCmd(CMD_PATCH_SEM_CONTROL, le32Bytes(0), wait = true)
        }
    }

    private fun loadRam(blob: ByteArray): String? {
        val regions = parseRam(blob) ?: return "firmware file malformed"
        val t = blob.size - 36
        UsbWifi.log("$tag: firmware '${asciiz(blob, t + 7, 10)}' built '${asciiz(blob, t + 17, 15)}', ${regions.size} region(s)")
        var override = 0
        var offset = 0
        for (r in regions) {
            if (r.featureSet and (1 shl 5) != 0) override = r.addr // FW_FEATURE_OVERRIDE_ADDR
            if (r.featureSet and (1 shl 6) != 0) { offset += r.len; continue } // FW_FEATURE_NON_DL
            if (!initDownload(r.addr, r.len, ramDataMode(r.featureSet))) return "firmware download refused"
            if (!sendScatter(blob, offset, r.len)) return "firmware upload failed"
            offset += r.len
        }
        val option = if (override != 0) 1 else 0 // FW_START_OVERRIDE
        return if (mcuCmd(CMD_FW_START_REQ, le32Bytes(option) + le32Bytes(override), wait = true) == null) "firmware start not acknowledged" else null
    }

    private fun initDownload(addr: Int, len: Int, mode: Int): Boolean =
        mcuCmd(if (addr == PATCH_ADDR || c3 && addr == C3_PATCH_ADDR) CMD_PATCH_START_REQ else CMD_TARGET_ADDRESS_LEN_REQ,
            le32Bytes(addr) + le32Bytes(len) + le32Bytes(mode), wait = true) != null

    private fun sendScatter(blob: ByteArray, from: Int, len: Int): Boolean {
        var off = 0
        while (off < len) {
            val n = minOf(FW_SCATTER_MAX, len - off)
            val f = scatterFrame(blob, from + off, n)
            if (conn.bulkTransfer(epData, f, f.size, 3000) < 0) { UsbWifi.log("$tag: upload failed at $off of $len B"); return false }
            off += n
        }
        return true
    }

    // ---- MCU commands ----

    private fun nextSeq(): Int { seq = (seq + 1) and 0xF; if (seq == 0) seq = 1; return seq }

    /** Sends [cmd] (a plain command id, or an EXT / CE command word); with [wait], its answer or null. */
    private fun mcuCmd(cmd: Int, payload: ByteArray, wait: Boolean): ByteArray? {
        val s = nextSeq()
        val f = cmdFrame(cmd, payload, s, c3)
        cmdsSent++
        if (conn.bulkTransfer(epCmd, f, f.size, 3000) < 0) { ctlErrors++; return null }
        return if (wait) mcuWait(s) else EMPTY
    }

    private fun mcuUni(cid: Int, payload: ByteArray, wait: Boolean): Boolean {
        val s = nextSeq()
        val f = uniFrame(cid, payload, s, c3)
        cmdsSent++
        if (conn.bulkTransfer(epCmd, f, f.size, 3000) < 0) { ctlErrors++; return false }
        return !wait || mcuWait(s) != null
    }

    /** The firmware's answer to [s], read off the receive endpoint (frames arriving meanwhile are skipped). */
    private fun mcuWait(s: Int, timeoutMs: Long = 3000): ByteArray? {
        val buf = ByteArray(16384)
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val n = conn.bulkTransfer(epRx, buf, buf.size, 500)
            if (eventSeq(buf, n, c3) == s) { cmdsAnswered++; return buf.copyOf(n) }
        }
        UsbWifi.log("$tag: no answer to command seq $s")
        return null
    }

    /** Hops: the answers are counted as they arrive on the receive endpoint ([wait] only before receiving starts). */
    /**
     * Hops as Linux scans (mt7921_mcu_set_chan_info, off channel): without calibrating the transmitter's power amplifier on
     * each channel, which this receiver never uses. A switch with it took 150 ms, half of the scan's time, and drives the
     * amplifier: the likely current spike that dropped the adapter off a phone's USB. Off again if the radio hears
     * nothing or had to restart.
     */
    private var fastHop = true

    private fun tune(band: Int, ch: Int, wait: Boolean) {
        // mt7925_change_chanctx: on this chip the sniffer's own channel is the channel switch.
        if (c3) { if (mcuUni(UNI_SNIFFER, snifferConfigPayload(band, ch), wait)) drops.hop(band, ch, System.currentTimeMillis()); return }
        if (mcuCmd(extCmd(EXT_CHANNEL_SWITCH), chanInfoPayload(band, ch, reason = if (fastHop && !wait) CH_SWITCH_SCAN_BYPASS_DPD else CH_SWITCH_NORMAL), wait) != null) drops.hop(band, ch, System.currentTimeMillis())
        mcuUni(UNI_SNIFFER, snifferConfigPayload(band, ch), wait)
    }

    private class RxState(avoid: Set<Pair<Int, Int>>) {
        var round = 0
        /** The round's channels, as [MonitorFrames] takes them ([monitorChannel]). */
        var channels = numbers(UsbWifi.mostlyLow(HOP.filter { UsbWifi.inBand(it.first != 0) && it !in avoid }) { it.first == 0 })
        var hopAt = 0L; var lastRxAt = 0L; var lastCheck = 0L; var hopIdx = 0
        /** The last 802.11 frame (not a firmware answer), and how often monitor mode was put back on since ([DEAF_MS]). */
        var lastFrameAt = 0L; var deafTries = 0
        /** The strongest frame since [strongestSince], and whether the "only weak signals" warning is up ([WEAK_DBM]). */
        var strongest = -128; var strongestSince = 0L; var weakSaid = false
        /** 6 GHz channel number -> when a frame was last heard on it; the same for the 5 GHz radar channels. */
        val heard6 = HashMap<Int, Long>()
        val heardDfs = HashMap<Int, Long>()
        /** The channel held for the antenna check instead of hopping. */
        var locked: Pair<Int, Int>? = null
        val current get() = locked ?: BY_NUMBER.getValue(channels[hopIdx])
        /** Sequence number of the hop's last command until the firmware confirms it (-1: confirmed). */
        var pendingSeq = -1; var sentAt = 0L
        /** Channel switches in a row the firmware never confirmed: it hangs ([SILENT_SWITCHES]). */
        var silentRun = 0
        var switches = 0; var switchMsTotal = 0L; var switchMsMax = 0L; var unconfirmed = 0
        fun switchSummary(): String {
            val s = if (switches == 0) "channel switch: none confirmed" else
                "channel switch ${switchMsTotal / switches} ms avg, $switchMsMax ms max"
            return "$s, $unconfirmed unconfirmed".also { switches = 0; switchMsTotal = 0; switchMsMax = 0; unconfirmed = 0 }
        }
    }

    private fun rxLoop(chipName: String, onFrame: (List<MonitorSighting>) -> Unit, onStatus: (String) -> Unit) {
        val st = RxState(avoid)
        val t0 = System.currentTimeMillis(); st.hopAt = t0; st.lastRxAt = t0; st.lastCheck = t0; st.lastFrameAt = t0; st.strongestSince = t0
        val stats = BulkRx.Stats(tag)
        val total = BulkRx.run(tag, conn, epRx, 16, 16384, { stop || restartRadio || hung }, waitMs = { if (iq.state == IQ_IDLE) 100L else IQ_POLL_MS }, onData = onData@{ b, n ->
            stats.transfer(n)
            st.lastRxAt = System.currentTimeMillis(); drops.heard(st.lastRxAt)
            stats.sample("$n bytes, RXD", b, 0, if (c3) 32 else 24)
            // I/Q blocks are MCU events too: before the answer check.
            if (iqLoaded) Mt7921Iq.block(b, n)?.let { blk -> iqBlock(b, blk); return@onData }
            val ev = eventSeq(b, n, c3)
            if (ev != null) {
                cmdsAnswered++
                if (ev == st.pendingSeq) {
                    // the switch is done: the dwell on this channel starts now
                    val now = System.currentTimeMillis(); val ms = now - st.sentAt
                    st.switches++; st.switchMsTotal += ms; if (ms > st.switchMsMax) st.switchMsMax = ms
                    st.pendingSeq = -1; st.hopAt = now; st.silentRun = 0
                }
                return@onData
            }
            val bad = { crc: Boolean -> if (crc) stats.badChecksum++ else stats.malformed++; Unit }
            val f = (if (c3) parseRxC3(b, n, bad) else parseRx(b, n, bad)) ?: return@onData
            val (hopBand, hopCh) = st.current
            if (f.band == 2 && f.channel > 0) st.heard6[f.channel] = System.currentTimeMillis()
            else if (isDfs(f.band to f.channel)) st.heardDfs[f.channel] = System.currentTimeMillis()
            // The descriptor's channel, else the one tuned to.
            val ch = if (f.channel > 0) monitorChannel(f.band, f.channel) else monitorChannel(hopBand, hopCh)
            stats.frame(f.rssi)
            if (st.deafTries > 0) {
                UsbWifi.log("$tag: frames back after putting monitor mode back on ${st.deafTries}x")
                st.deafTries = 0; onStatus("$chipName · live · 2.4 + 5 + 6 GHz monitor")
            }
            st.lastFrameAt = System.currentTimeMillis()
            f.rssi?.let { if (it > st.strongest) st.strongest = it }
            frames.frame(b, f.start, f.end, ch, f.rssi, pathA = f.chain0, pathB = f.chain1)
        }) tick@{ now ->
            stats.maybeLog(now) {
                val (aps, clients) = frames.live(now, freshMs(st.channels.size))
                val (band, ch) = st.current
                "${listOf("2.4", "5", "6")[band]} GHz ch $ch, $aps access points, $clients devices, " +
                    "firmware answered $cmdsAnswered of $cmdsSent commands, ${st.switchSummary()}, USB errors $ctlErrors" + iq.summary()
            }
            // Raw-signal dwells hold the radio: no hop, and no command at all while the firmware streams.
            if (iqFw && iqTick(now, st, chipName, onStatus)) {
                frames.report(freshMs(st.channels.size), now, onFrame)
                return@tick
            }
            if (now - st.lastCheck > 3000) {
                st.lastCheck = now
                // Nothing arriving for a while (not even command answers): put the sniffer back on.
                if (now - st.lastRxAt > 10_000) {
                    UsbWifi.log("$tag: receive stalled (${(now - st.lastRxAt) / 1000} s) - restarting the sniffer")
                    runCatching { mcuUni(UNI_SNIFFER, snifferEnablePayload(true), wait = false) }
                    st.lastRxAt = now
                }
                // Half a minute of only faint frames: normally something nearby is far stronger. Seen with an RTL-SDR on the
                // same USB port (the adapter ~70 dB less sensitive): the adapter likely short of power.
                if (now - st.strongestSince > WEAK_WINDOW_MS) {
                    val weak = st.strongest in -127 until WEAK_DBM
                    val sdr = com.rfsentinel.app.sdr.SdrRadio.status.isNotBlank()
                    if (weak && sdr && radioRestarts < MAX_RESTARTS) {
                        // Started next to an SDR starting too: calibrated while short of power? Start again, the SDR now steady.
                        UsbWifi.log("$tag: only faint signals for ${WEAK_WINDOW_MS / 1000} s (strongest ${st.strongest} dBm) " +
                            "while an SDR runs too - restarting the radio")
                        restartRadio = true
                    } else if (weak && !st.weakSaid) {
                        st.weakSaid = true
                        UsbWifi.log("$tag: only faint signals for ${WEAK_WINDOW_MS / 1000} s (strongest ${st.strongest} dBm)" +
                            if (sdr) " while an SDR runs too: the adapter may be short of power on a shared USB port" else "")
                        onStatus("$chipName · live, hearing only faint signals" + if (sdr) " - with the SDR on the same USB port, try a powered USB hub" else "")
                    } else if (!weak && st.strongest > -128 && st.weakSaid) {
                        st.weakSaid = false
                        UsbWifi.log("$tag: strong signals again (${st.strongest} dBm)")
                        onStatus("$chipName · live · 2.4 + 5 + 6 GHz monitor")
                    }
                    st.strongest = -128; st.strongestSince = now
                }
                // Firmware answers arrive but not one frame: the radio isn't receiving (seen with an RTL-SDR on the same
                // port). Put monitor mode back on, up to 3 times, and say why in the log and the status.
                if (st.deafTries < DEAF_TRIES && now - st.lastFrameAt > DEAF_MS * (st.deafTries + 1)) {
                    st.deafTries++; fastHop = false
                    val sdr = com.rfsentinel.app.sdr.SdrRadio.status.isNotBlank()
                    UsbWifi.log(("$tag: no frames for %d s while the firmware answers (CONN_ON_MISC 0x%08x WLCFG_0 0x%08x, " +
                        "USB errors %d%s) - monitor mode on again, try %d of %d").format((now - st.lastFrameAt) / 1000,
                        rr(CONN_ON_MISC), rr(UDMA_WLCFG_0), ctlErrors, if (sdr) ", an SDR is running too" else "", st.deafTries, DEAF_TRIES))
                    runCatching { monitorOn(wait = false) }
                    if (st.deafTries == DEAF_TRIES && !mayRestart(radioRestarts, now - restartedAt)) onStatus("$chipName · live but hearing nothing" +
                        if (sdr) " - with the SDR on the same USB port, try a powered USB hub" else "")
                } else if (st.deafTries >= DEAF_TRIES && now - st.lastFrameAt > DEAF_MS * (DEAF_TRIES + 1) && mayRestart(radioRestarts, now - restartedAt)) {
                    // Monitor mode didn't bring it back: from scratch, SDR or not. Unplugging it by hand did just that.
                    UsbWifi.log("$tag: still no frames after ${(now - st.lastFrameAt) / 1000} s")
                    restartRadio = true
                }
            }
            frames.report(freshMs(st.channels.size), now, onFrame)
            // As the kernel does, a channel switch is only done once the firmware confirms it: the
            // dwell is counted from that answer, so slow switches don't eat the listening time.
            if (st.pendingSeq >= 0 && now - st.sentAt > SWITCH_TIMEOUT_MS) {
                st.unconfirmed++; st.pendingSeq = -1; st.hopAt = now
                // The firmware confirms nothing any more: the radio sits on one channel however often it is told to switch
                // (seen for 5 minutes, frames of that one channel still arriving). Start it again from scratch.
                if (++st.silentRun >= SILENT_SWITCHES) {
                    st.silentRun = 0
                    val chip = rrChecked(HW_CHIPID)
                    UsbWifi.log("$tag: $SILENT_SWITCHES channel switches in a row not confirmed (chip ${chip?.let { "0x%04x".format(it and 0xffff) } ?: "doesn't answer"})")
                    if (chip == null) ctlFailRun = HUNG_AFTER
                    else if (mayRestart(radioRestarts, now - restartedAt)) restartRadio = true
                }
            }
            // Antenna check: hold the reference's channel (once the firmware confirms the switch).
            val lock = AntennaCheck.lockChannel.let { l -> if (l == 0) null else HOP.firstOrNull { monitorChannel(it.first, it.second) == l } }
            if (lock != null && lock == st.locked && st.pendingSeq < 0) AntennaCheck.holding = AntennaCheck.lockChannel
            val next = if (lock != null || st.locked != null || st.pendingSeq >= 0) -1
                else hold.turn(st.channels, st.hopIdx, now - st.hopAt, DWELL_MS, now) {
                    st.round++
                    UsbWifi.arranged(numbers(roundPlan(st.round, st.heard6.filterValues { now - it < SIX_GHZ_ACTIVE_MS }.keys,
                        st.heardDfs.filterValues { now - it < SIX_GHZ_ACTIVE_MS }.keys, avoid)))
                }
            if (lock != st.locked || next >= 0) {
                if (next < 0) st.locked = lock
                else { st.channels = hold.plan; st.hopIdx = next }
                val (band, ch) = st.current
                UsbWifi.visiting(monitorChannel(band, ch))
                iq.hopsSince++
                runCatching { tune(band, ch, wait = false) }
                st.pendingSeq = seq; st.sentAt = now
                val (aps, clients) = frames.live(now, freshMs(st.channels.size))
                onStatus("$chipName · live · $aps access points · $clients devices · ${listOf("2.4", "5", "6")[band]} GHz ch $ch")
                st.hopAt = now
            }
        }
        // What follows is a reset of the whole WiFi subsystem or the end of the connection: no need to wait for the stop.
        if (iq.state == IQ_LIVE) runCatching { wr(Mt7921Iq.IQ_MODE, Mt7921Iq.IQ_MODE_STOP) }
        iq.state = IQ_IDLE
        frames.emit(freshMs(st.channels.size), onFrame)
        UsbWifi.log("$tag: RX loop stopped ($total B)" + iq.summary())
    }

    // ---- raw signals: I/Q dwells (Mt7921Iq, from Mtk79ICAP's iqstream.c) ----

    /** One adapter's raw-signal sweep: three 40 MHz dwells across 2.4 GHz, then one row for RawSignatures and the waterfall. */
    private class Iq {
        var state = IQ_IDLE; var since = 0L; var look = 0; var gen = 0; var hopsSince = 0
        var dwell: Mt7921Iq.Dwell? = null
        val raw = com.rfsentinel.app.sdr.RawSignatures.Watch("USB WiFi adapter (MT7921AU)")
        /** Registers the start changes, read just before it ([IQ_SAVE] order). */
        var saved = IntArray(0)
        val peaks = ArrayList<com.rfsentinel.app.sdr.SdrWaterfall.Segment>()
        val steadies = ArrayList<com.rfsentinel.app.sdr.SdrWaterfall.Segment>()
        var dwells = 0; var sweeps = 0L; var found = 0; var fails = 0; var failRun = 0
        var blocks = 0L; var malformed = 0; var stale = 0; var garbage = 0L; var late = 0L
        var statusAt = 0L
        /** Stopping: when it was asked, and the last look at the answer. Stops in a row the firmware never confirmed. */
        var polledAt = 0L; var stopFails = 0; var pausedUntil = 0L; var badStopAt = 0L
        /** Narrow signals that stayed on one channel for a while, since the last log line ([Mt7921Iq.Burst]). */
        val long = ArrayList<Mt7921Iq.Burst>(); var longLogAt = 0L
        val sweepBursts = ArrayList<Mt7921Iq.Burst>(); val sweepWide = ArrayList<Long>()
        /** The dwell being received, and the sweep's one with the longest new burst: swapped, never copied. */
        var store = ByteArray(0); var kept = ByteArray(0); var keptLen = 0; var keptMs = 0; var keptMhz = 0; var keptBlocks = 0
        /** Per reason, when its last recording was saved. */
        val savedAt = HashMap<String, Long>()
        /** The dwell just read into [store]: kept when it holds a longer burst than the sweep's others, of a signal that is new. */
        fun keep(d: Mt7921Iq.Dwell, bursts: List<Mt7921Iq.Burst>) {
            val ms = bursts.filter { raw.fresh(it.centerHz) }.maxOfOrNull { it.heldMs } ?: return
            if (ms <= keptMs || d.stored == 0) return
            val free = kept
            kept = store; store = free; keptLen = d.stored; keptMs = ms; keptMhz = d.look.centerMhz; keptBlocks = d.blocks
        }
        fun summary() = if (dwells == 0 && fails == 0) "" else
            ", raw: $sweeps sweeps, $dwells dwells, $blocks blocks, $found matches, $fails failed starts" +
                (if (malformed + stale > 0) ", $malformed malformed / $stale late blocks" else "") +
                (if (garbage > 0) ", $garbage non-sample words" else "") + (if (late > 0) ", firmware late $late" else "")
    }

    /** One IQB2 block off the receive endpoint: into the dwell when it's of the running stream, counted otherwise. */
    private fun iqBlock(b: ByteArray, blk: Mt7921Iq.Block) {
        val d = iq.dwell
        when {
            blk.len < 0 -> iq.malformed++
            d == null || blk.generation != iq.gen -> iq.stale++
            iq.state == IQ_STOPPING -> Unit // drained so the firmware can finish, no longer part of the dwell
            else -> { iq.blocks++; d.add(b, blk.from, blk.len, System.currentTimeMillis()) }
        }
    }

    /**
     * The raw-signal schedule, on the receive loop's tick. Dedicated ([UsbWifi.rawDedicated]): dwells back to back.
     * Shared: one dwell every [IQ_EVERY_HOPS] WiFi hops, so a full 2.4 GHz raw sweep every ~7 s next to the WiFi scan;
     * every [IQ_FOLLOW_HOPS] for the half minute after a signal that may be a slow hopper turned up, while all goes well.
     * Each dwell: tune to 40 MHz (and wait for the firmware's answer), start the stream, collect [IQ_DWELL_MS], stop it.
     * True while the dwell holds the radio (the caller then hops nowhere and sends no command).
     */
    private fun iqTick(now: Long, st: RxState, chipName: String, onStatus: (String) -> Unit): Boolean {
        val look = Mt7921Iq.LOOKS[iq.look]
        when (iq.state) {
            IQ_IDLE -> {
                if (st.locked != null || AntennaCheck.lockChannel != 0 || st.pendingSeq >= 0) return false
                if (now < iq.pausedUntil) return false
                val dedicated = UsbWifi.rawDedicated()
                if (!dedicated && hold.held != 0) return false // locked on a police signal: its channel first
                if (!dedicated && (iq.hopsSince < (if (iq.failRun == 0 && iq.stopFails == 0 && iq.raw.follow(now)) IQ_FOLLOW_HOPS else IQ_EVERY_HOPS) || now - st.hopAt < DWELL_MS)) return false
                val (control, center) = Mt7921Iq.channels(look.centerMhz)
                runCatching { tune40(control, center) }
                st.pendingSeq = seq; st.sentAt = now
                iq.state = IQ_TUNING; iq.since = now
                return true
            }
            IQ_TUNING -> {
                if (st.pendingSeq >= 0 && now - iq.since < SWITCH_TIMEOUT_MS) return true
                if (st.pendingSeq >= 0) { st.pendingSeq = -1; st.unconfirmed++ }
                val err = runCatching { iqStart() }.getOrElse { "error ${it.javaClass.simpleName}" }
                if (err != null) {
                    iq.fails++; iq.failRun++; iq.state = IQ_IDLE; iq.hopsSince = 0; st.hopAt = 0L
                    UsbWifi.log("MT7921AU: raw dwell at ${look.centerMhz} MHz not started - $err (${iq.failRun} in a row)")
                    if (iq.failRun >= IQ_MAX_FAILS) iqOff("$IQ_MAX_FAILS starts failed in a row", chipName, onStatus)
                    return false
                }
                iq.failRun = 0
                iq.since = System.currentTimeMillis()
                if (iq.store.isEmpty()) iq.store = ByteArray(IQ_STORE)
                iq.dwell = Mt7921Iq.Dwell(look, iq.since, IQ_DWELL_MS, iq.store)
                iq.state = IQ_LIVE
                return true
            }
            IQ_LIVE -> {
                if (now - iq.since < IQ_DWELL_MS) return true
                // Asked here, waited for on the following ticks: the firmware only gets to the stop once its last blocks are
                // taken off the USB pipe. Waiting for it here (the thread that empties the pipe) blocked both sides for good.
                wr(Mt7921Iq.IQ_MODE, Mt7921Iq.IQ_MODE_STOP)
                iq.state = IQ_STOPPING; iq.since = now; iq.polledAt = now
                return true
            }
            else -> {
                if (now - iq.polledAt < IQ_POLL_MS) return true
                iq.polledAt = now
                val acked = rrChecked(Mt7921Iq.IQ_ACK) == iq.gen
                if (!acked && now - iq.since < IQ_STOP_TIMEOUT_MS) return true
                runCatching { iqStopped(acked) }
                val d = iq.dwell; iq.dwell = null
                iq.state = IQ_IDLE; iq.hopsSince = 0; iq.dwells++
                if (acked) iq.stopFails = 0
                else if (++iq.stopFails >= IQ_MAX_FAILS) iqOff("the firmware didn't confirm $IQ_MAX_FAILS stops in a row", chipName, onStatus)
                else iq.pausedUntil = now + IQ_PAUSE_MS // its samples are good all the same: used below
                d?.let { iq.garbage += it.garbage }
                val seg = d?.finish()
                if (seg == null) UsbWifi.log("MT7921AU: raw dwell at ${look.centerMhz} MHz: no samples (${d?.blocks ?: 0} blocks)")
                else { iq.peaks += seg.first; seg.second?.let { iq.steadies += it }; iq.sweepWide += d.wide(); st.lastFrameAt = now
                    val bursts = d.bursts(IQ_DWELL_MS); iq.sweepBursts += bursts; iq.keep(d, bursts) }
                iq.look = (iq.look + 1) % Mt7921Iq.LOOKS.size
                if (iq.look == 0) iqSweepDone(now, chipName, onStatus)
                st.hopAt = 0L
                if (!acked) {
                    // Every hang in a week of logs came within 3 s of such a stop, and only unplugging helped then:
                    // reset the WiFi subsystem now, while the adapter still answers.
                    iq.badStopAt = System.currentTimeMillis()
                    val chip = rrChecked(HW_CHIPID)
                    UsbWifi.log("MT7921AU: after the unconfirmed stop the chip ${if (chip != null) "still answers" else "doesn't answer"}")
                    if (chip == null) ctlFailRun = HUNG_AFTER else restartRadio = true
                    return true
                }
                // Dedicated: straight on to the next dwell, no WiFi hop in between.
                return UsbWifi.rawDedicated()
            }
        }
    }

    /** A full sweep: one row for RawSignatures (its matches to the scan service) and the 2.4 GHz waterfall. */
    private fun iqSweepDone(now: Long, chipName: String, onStatus: (String) -> Unit) {
        val peaks = iq.peaks.toList(); val steadies = iq.steadies.toList()
        val bursts = iq.sweepBursts.toList(); val wide = iq.sweepWide.toList()
        iq.peaks.clear(); iq.steadies.clear(); iq.sweepBursts.clear(); iq.sweepWide.clear()
        logBursts(bursts, now)
        if (peaks.isEmpty()) { iq.keptMs = 0; return }
        if (iq.sweeps == 0L) { UsbWifi.log("MT7921AU: first raw sweep done, 2.4 GHz raw-signal checks on") }
        iq.sweeps++
        val matches = iq.raw.feed(peaks, steadies.takeIf { it.size == peaks.size }, now, bursts.map { it.centerHz to it.heldMs }, wide)
        matches.also { iq.found += it.size }.forEach { f ->
                UsbWifi.log("MT7921AU: raw match ${f.kind.name} at ${f.centerHz / 1_000_000} MHz, ${f.widthHz / 1000} kHz wide, ${f.snrDb} dB")
                com.rfsentinel.app.sdr.RawSignatures.onFound?.invoke(f)
            }
        when {
            matches.any { it.kind == com.rfsentinel.app.sdr.RawSignatures.Kind.HOPPER } -> saveRaw("hopper", now)
            // Moved across the band but left each channel sooner than a hopper should: the numbers may be wrong, not the signal.
            iq.raw.moved -> saveRaw("moving", now)
            matches.any { m -> m.kind == com.rfsentinel.app.sdr.RawSignatures.Kind.CARRIER &&
                bursts.any { it.heldMs == iq.keptMs && kotlin.math.abs(it.centerHz - m.centerHz) < 1_000_000L } } -> saveRaw("carrier", now)
        }
        iq.keptMs = 0
        com.rfsentinel.app.sdr.SdrWaterfall.background(com.rfsentinel.app.sdr.SdrWaterfall.Row(peaks, tuned = false, at = now, sweep = iq.sweeps))
        if (UsbWifi.rawDedicated() && now - iq.statusAt > 2000) {
            iq.statusAt = now
            val (aps, clients) = frames.live(now, 10_000L)
            onStatus("$chipName · raw signals · 2.4 GHz sweep ${iq.sweeps} · $aps access points · $clients devices")
        }
    }

    /**
     * The sweep's best dwell as it came off the adapter, to tune the checks with: on this phone only, [IQ_KEEP] per [why], one
     * every [IQ_SAVE_GAP_MS]. 8 KB blocks of 2048 samples (32-bit little-endian: I in bits 29:16, Q in 13:0) at 40 MS/s, with
     * gaps between blocks: the name gives the centre and how many blocks the 120 ms brought (the file may hold fewer).
     */
    private fun saveRaw(why: String, now: Long) {
        if (iq.keptMs == 0 || now - (iq.savedAt[why] ?: 0L) < IQ_SAVE_GAP_MS) return
        iq.savedAt[why] = now
        val bytes = iq.kept.copyOf(iq.keptLen)
        val name = "raw24_${why}_${java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date(now))}_${iq.keptMhz}MHz_40MSps_${iq.keptBlocks}blocks.iq"
        UsbWifi.log("MT7921AU: raw recording kept on this phone ($why, longest stay ${iq.keptMs} ms, ${bytes.size / 1024} KB)")
        val meta = com.rfsentinel.app.sdr.IqCapture.sigmf("rfs:u32_le_i29-16_q13-0", 40_000_000, iq.keptMhz * 1_000_000L, now, "MT7921AU",
            "$why, longest stay ${iq.keptMs} ms; 2048-sample blocks with gaps between, ${iq.keptBlocks} received").toString(1)
        // Off the thread that empties the USB pipe.
        kotlin.concurrent.thread(name = "raw24-save") { com.rfsentinel.app.util.HwLogs.usbWifi.keep(name, "raw24_${why}_", IQ_KEEP, bytes, meta) }
    }

    /** Raw signals off for the rest of the session; the adapter carries on as a WiFi scanner. */
    private fun iqOff(why: String, chipName: String, onStatus: (String) -> Unit) {
        iqFw = false; UsbWifi.rawCapable(false)
        UsbWifi.log("MT7921AU: raw signals off for this session - $why; WiFi scanning carries on" + iq.summary())
        onStatus("$chipName · live · raw signals off ($why)")
    }

    /** 40 MHz on 2.4 GHz, control channel [control], centre [center]: as a hop, the answer counted by the receive loop. */
    private fun tune40(control: Int, center: Int) {
        if (mcuCmd(extCmd(EXT_CHANNEL_SWITCH), chanInfoPayload(0, control, center = center, bw = CBW_40), wait = false) != null) drops.hop(0, control, System.currentTimeMillis())
        mcuUni(UNI_SNIFFER, snifferConfigPayload(0, control, center), wait = false)
    }

    private fun tx0Idle() = rr(Mt7921Iq.IQ_TX0_BASE) == Mt7921Iq.IQ_TX0_BOOT_BASE && rr(Mt7921Iq.IQ_TX0_BASE + 4) == 4 &&
        rr(Mt7921Iq.IQ_TX0_BASE + 8) == 2 && rr(Mt7921Iq.IQ_TX0_BASE + 12) == 2

    /** mt7921_iqs_fw_start, DENSE40 on chain 0, 64 KiB ring: null once the firmware streams, else what failed (all undone). */
    private fun iqStart(): String? {
        val busy = rrChecked(Mt7921Iq.IQ_MODE) ?: return "register read failed"
        if (busy == Mt7921Iq.IQ_MODE_STREAM || busy == Mt7921Iq.IQ_MODE_STOP) wr(Mt7921Iq.IQ_MODE, 0) // left by a stop that wasn't confirmed
        if (busy != 0) return "stream register busy ($busy)"
        if (!tx0Idle()) return "firmware TX ring not idle"
        val saved = IntArray(IQ_SAVE.size)
        for (i in IQ_SAVE.indices) saved[i] = rrChecked(IQ_SAVE[i]) ?: return "register read failed"
        iq.saved = saved
        wr(Mt7921Iq.IQ_TRIGGER_ORDER, 1); wr(Mt7921Iq.IQ_CUSTOM_RANGE, 1)
        if (mcuCmd(extCmd(Mt7921Iq.EXT_SPECTRUM_CTRL), Mt7921Iq.spectrumCtrl(Mt7921Iq.CTRL_SET_PARAM, true), wait = false) == null) {
            iqRestore(); return "arm command not sent"
        }
        fun undo(why: String): String { iqDisarm(); iqRestore(); return why }
        val armBy = System.currentTimeMillis() + IQ_ARM_TIMEOUT_MS
        while (!(rr(Mt7921Iq.IQ_ARM_A) == 0 && rr(Mt7921Iq.IQ_ICAP_END) == Mt7921Iq.IQ_ICAP_END_16K &&
                (rr(Mt7921Iq.IQ_ARM_B) and 0x4f1) == 0x4f1 && rr(Mt7921Iq.IQ_TRIGGER_MARKER) == 1)) {
            if (System.currentTimeMillis() > armBy || stop) return undo("capture didn't arm")
            sleep(5)
        }
        wr(Mt7921Iq.IQ_ICAP_END, Mt7921Iq.RING_END)
        if (rr(Mt7921Iq.IQ_ICAP_END) != Mt7921Iq.RING_END) return undo("ring size not taken")
        // Arming rewrites the packing register: the dense layout goes on top of the armed value, packer bits cleared.
        wr(Mt7921Iq.IQ_ICAP_PACK, rr(Mt7921Iq.IQ_ICAP_PACK) and Mt7921Iq.PACK_BITS.inv())
        val mode = Mt7921Iq.denseMode(rr(Mt7921Iq.IQ_DFE_MODE)); val mux = Mt7921Iq.denseMux(rr(Mt7921Iq.IQ_DFE_MUX))
        wr(Mt7921Iq.IQ_DFE_MODE, mode); wr(Mt7921Iq.IQ_DFE_MUX, mux)
        if (rr(Mt7921Iq.IQ_DFE_MODE) != mode || rr(Mt7921Iq.IQ_DFE_MUX) != mux) return undo("dense capture mode not taken")
        sleep(2) // the writer laps the ring once in the new layout before the builder follows it
        var gen: Int
        do { gen = kotlin.random.Random.nextInt() and 0x7fffffff } while (gen == 0 || gen == iq.gen)
        for (i in 8 until 18) wr(Mt7921Iq.IQ_CTL + 4 * i, 0)
        Mt7921Iq.ctlBlock(gen).forEachIndexed { i, v ->
            wr(Mt7921Iq.IQ_CTL + 4 * i, v)
            if (rr(Mt7921Iq.IQ_CTL + 4 * i) != v) return undo("control block word $i not taken")
        }
        iq.gen = gen
        wr(Mt7921Iq.IQ_GEN, gen)
        wr(Mt7921Iq.IQ_SER_ENABLE, iq.saved[SAVE_SER] and 0xff.inv())
        wr(Mt7921Iq.IQ_MODE, Mt7921Iq.IQ_MODE_STREAM)
        if (mcuCmd(extCmd(Mt7921Iq.EXT_SPECTRUM_CTRL), Mt7921Iq.spectrumCtrl(Mt7921Iq.CTRL_DUMP, false), wait = false) == null) {
            wr(Mt7921Iq.IQ_MODE, 0); return undo("stream command not sent")
        }
        val startBy = System.currentTimeMillis() + IQ_START_TIMEOUT_MS
        var state = 0
        while (System.currentTimeMillis() < startBy) { state = rr(Mt7921Iq.IQ_CTL_STATE); if (state != 0) break; sleep(1) }
        if (state == Mt7921Iq.IQ_CTL_STATE_BADCTL) { wr(Mt7921Iq.IQ_MODE, 0); return undo("firmware rejected the stream") }
        return null
    }

    /** mt7921_iqs_builder_stop + fw_stop once the firmware confirmed the stop ([acked]) or the wait ran out: register writes first. */
    private fun iqStopped(acked: Boolean) {
        if (!acked) {
            // The firmware may still be streaming: its capture registers are left alone, the radio restart resets them.
            wr(Mt7921Iq.IQ_MODE, 0)
            UsbWifi.log("MT7921AU: the firmware didn't confirm the stream stop within ${IQ_STOP_TIMEOUT_MS / 1000} s")
            return
        }
        rrChecked(Mt7921Iq.IQ_CTL_LATE)?.let { iq.late += it.toLong() and 0xffffffffL }
        wr(Mt7921Iq.IQ_MODE, 0)
        wr(Mt7921Iq.IQ_SER_ENABLE, iq.saved[SAVE_SER]); wr(Mt7921Iq.IQ_ICAP_PACK, iq.saved[SAVE_PACK])
        if (!tx0Idle()) UsbWifi.log("MT7921AU: firmware TX ring not back in its boot state after the raw dwell")
        iqDisarm()
        iqRestore()
    }

    /** What stayed on one narrow channel, twice a minute at most: the numbers to tune the slow-hopper check from a real drive. */
    private fun logBursts(found: List<Mt7921Iq.Burst>, now: Long) {
        iq.long += found
        if (now - iq.longLogAt < 30_000) return
        iq.longLogAt = now
        if (iq.long.isEmpty()) return
        UsbWifi.log("MT7921AU: raw, narrow signals of ${Mt7921Iq.LONG_BURST_MS} ms or more: ${iq.long.size} on " +
            "${iq.long.map { it.centerHz / 1_000_000 }.toSet().size} MHz, ${iq.long.count { it.heldMs >= com.rfsentinel.app.sdr.RawSignatures.HELD_MS }} held a channel ${com.rfsentinel.app.sdr.RawSignatures.HELD_MS} ms or more, longest: " +
            iq.long.sortedByDescending { it.heldMs }.take(6).joinToString { "%.1f MHz %d ms, held %d ms, %d dB".format(java.util.Locale.US, it.centerHz / 1e6, it.ms, it.heldMs, it.snrDb) })
        iq.long.clear()
    }

    private fun iqDisarm() { mcuCmd(extCmd(Mt7921Iq.EXT_SPECTRUM_CTRL), Mt7921Iq.spectrumCtrl(Mt7921Iq.CTRL_SET_PARAM, false), wait = false) }
    private fun iqRestore() { if (iq.saved.size == IQ_SAVE.size) IQ_SAVE.forEachIndexed { i, a -> wr(a, iq.saved[i]) } }

    // ---- register access (mt76 usb.c: 32-bit address split over wValue / wIndex) ----

    private fun ctl(type: Int, req: Int, value: Int, index: Int, data: ByteArray?, len: Int): Int {
        repeat(if (hung) 1 else 3) {
            val r = conn.controlTransfer(type, req, value, index, data, len, CTL_TIMEOUT_MS)
            if (r >= 0) { ctlFailRun = 0; return r }
            sleep(5)
        }
        ctlErrors++; ctlFailRun++
        return -1
    }
    private fun rr(addr: Int): Int = rrChecked(addr) ?: -1
    private fun rrChecked(addr: Int): Int? {
        val b = ByteArray(4)
        return if (ctl(DIR_IN or TYPE_VENDOR, VEND_READ_EXT, (addr ushr 16) and 0xffff, addr and 0xffff, b, 4) == 4) le32(b, 0) else null
    }
    private fun wr(addr: Int, v: Int) {
        ctl(TYPE_VENDOR, VEND_WRITE_EXT, (addr ushr 16) and 0xffff, addr and 0xffff, le32Bytes(v), 4)
    }
    private fun uhwRr(addr: Int): Int? {
        val b = ByteArray(4)
        return if (ctl(DIR_IN or TYPE_UHW_VENDOR, VEND_DEV_MODE, (addr ushr 16) and 0xffff, addr and 0xffff, b, 4) == 4) le32(b, 0) else null
    }
    private fun uhwWr(addr: Int, v: Int) {
        ctl(TYPE_UHW_VENDOR, VEND_WRITE, (addr ushr 16) and 0xffff, addr and 0xffff, le32Bytes(v), 4)
    }
    /** Read-modify-write; skipped when the read fails (writing back garbage would be worse). */
    private fun rmw(addr: Int, mask: Int, v: Int) { rrChecked(addr)?.let { wr(addr, (it and mask.inv()) or v) } }
    private fun setBits(addr: Int, bits: Int) = rmw(addr, 0, bits)
    private fun clearBits(addr: Int, bits: Int) = rmw(addr, bits, 0)
    private fun uhwRmw(addr: Int, mask: Int, v: Int) { uhwRr(addr)?.let { uhwWr(addr, (it and mask.inv()) or v) } }

    private fun poll(addr: Int, mask: Int, expect: Int, ms: Int): Boolean {
        val end = System.currentTimeMillis() + ms
        while (true) {
            // A failed read never counts as the expected value.
            rrChecked(addr)?.let { if (it and mask == expect) return true }
            if (System.currentTimeMillis() > end) return false
            sleep(10)
        }
    }

    companion object {

        /** TXD words 0-1 (length, command type, MCU port; long format, command header) and the inner length. [c3]: the header type sits elsewhere, no long format. */
        private fun txdHead(f: ByteArray, at: Int, total: Int, c3: Boolean) {
            putLe32(f, at, (total and 0xffff) or (2 shl 23) or (0x20 shl 25))
            putLe32(f, at + 4, if (c3) 1 shl 14 else (1 shl 31) or (1 shl 16))
            putLe16(f, at + 32, total - 32)
        }

        /** Optional RXD groups: bit in the group mask and size, in reading order (4, 1, 2, 3, 5). */
        private val GROUPS = listOf(8 to 16, 1 to 16, 2 to 8, 4 to 8, 16 to 72)

        /** The same on the MT7925. */
        private val C3_GROUPS = listOf(8 to 16, 1 to 16, 2 to 16, 4 to 16, 16 to 96)

        /** Band (0 = 2.4, 1 = 5, 2 = 6 GHz) and channel of each hop. 6 GHz: the preferred scanning channels. */
        internal val HOP: List<Pair<Int, Int>> =
            UsbWifi.HOP_24.map { 0 to it } +
            listOf(36, 40, 44, 48, 52, 56, 60, 64, 100, 104, 108, 112, 116, 120, 124, 128, 132, 136, 140, 144,
                149, 153, 157, 161, 165).map { 1 to it } +
            listOf(5, 21, 37, 53, 69, 85, 101, 117, 133, 149, 165, 181, 197, 213, 229).map { 2 to it }
        /** Channels as [MonitorFrames] takes them, and back to band and number. */
        internal fun numbers(hops: List<Pair<Int, Int>>) = IntArray(hops.size) { monitorChannel(hops[it].first, hops[it].second) }
        internal val BY_NUMBER = HOP.associateBy { monitorChannel(it.first, it.second) }
        private const val DWELL_MS = 150L
        private const val IQ_IDLE = 0; private const val IQ_TUNING = 1; private const val IQ_LIVE = 2; private const val IQ_STOPPING = 3
        /** Shared with WiFi: one raw dwell every this many hops (~12% of the time, a full raw sweep every ~7 s); while following a signal. */
        private const val IQ_EVERY_HOPS = 6
        private const val IQ_FOLLOW_HOPS = 2
        private const val IQ_DWELL_MS = 120L
        /** Raw recordings: bytes of a dwell kept at most (384 blocks), files per reason, and the gap between two of a reason. */
        private const val IQ_STORE = 3 * 1024 * 1024; private const val IQ_KEEP = 2; private const val IQ_SAVE_GAP_MS = 600_000L
        private const val IQ_MAX_FAILS = 4
        private const val IQ_ARM_TIMEOUT_MS = 2000L; private const val IQ_STOP_TIMEOUT_MS = 2000L; private const val IQ_START_TIMEOUT_MS = 100L
        /** How often a stopping stream is looked at, and the pause after a stop the firmware never confirmed. */
        private const val IQ_POLL_MS = 5L; private const val IQ_PAUSE_MS = 30_000L
        /** Register accesses failed in a row (3 tries each) before the adapter counts as hung; unconfirmed switches in a row. */
        private const val HUNG_AFTER = 4; private const val SILENT_SWITCHES = 8
        /** CHANNEL_SWITCH bandwidth code for 40 MHz (CMD_CBW_40MHZ). */
        private const val CBW_40 = 1
        /** Saved before each start, put back after: trigger order, custom range, SER, packing, ring end, DFE mode and mux. */
        private val IQ_SAVE = intArrayOf(Mt7921Iq.IQ_TRIGGER_ORDER, Mt7921Iq.IQ_CUSTOM_RANGE, Mt7921Iq.IQ_SER_ENABLE,
            Mt7921Iq.IQ_ICAP_PACK, Mt7921Iq.IQ_ICAP_END, Mt7921Iq.IQ_DFE_MODE, Mt7921Iq.IQ_DFE_MUX)
        private const val SAVE_SER = 2; private const val SAVE_PACK = 3
        /** Each 6 GHz channel is visited every this many rounds, unless something was heard on it lately. */
        private const val SIX_GHZ_EVERY = 3
        /** A 6 GHz channel that carried a frame this recently is visited every round. */
        private const val SIX_GHZ_ACTIVE_MS = 90_000L

        /** 5 GHz radar (DFS) channels: fewer networks than on 36-48, so they rotate like 6 GHz. */
        internal fun isDfs(hop: Pair<Int, Int>) = hop.first == 1 && hop.second in 52..144

        /**
         * The channels of hop round [round]: all of 2.4 GHz and the common 5 GHz channels, and a rotating third of
         * the 6 GHz and of the 5 GHz radar channels, plus any of those heard lately ([active6], [activeDfs]).
         * 6 GHz switches are the slowest (often the full timeout) and most places have little there yet; a full
         * pass of both every round would stretch the loop by about half for nothing, and each 2.4 GHz channel is
         * only heard for its dwell once a round. Every channel is still visited every 3 rounds.
         */
        internal fun roundPlan(round: Int, active6: Set<Int>, activeDfs: Set<Int> = emptySet(),
                               avoid: Set<Pair<Int, Int>> = emptySet()): List<Pair<Int, Int>> {
            val six = HOP.filter { it.first == 2 }
            val dfs = HOP.filter { isDfs(it) }
            return (HOP.filter { it.first != 2 && !isDfs(it) } +
                dfs.filterIndexed { i, (_, ch) -> i % SIX_GHZ_EVERY == round % SIX_GHZ_EVERY || ch in activeDfs } +
                six.filterIndexed { i, (_, ch) -> i % SIX_GHZ_EVERY == round % SIX_GHZ_EVERY || ch in active6 })
                .filter { UsbWifi.inBand(it.first != 0) && it !in avoid }.let { plan ->
                // With other adapters running, only this one's share of the channels.
                val mine = UsbWifi.share(HOP.map { monitorChannel(it.first, it.second) }).toSet()
                plan.filter { monitorChannel(it.first, it.second) in mine }.ifEmpty { plan }
            }.ifEmpty { HOP }.let { plan -> UsbWifi.mostlyLow(plan) { it.first == 0 } }
        }
        /** Both antennas as a mask (SET_RX_PATH), and as a count (CHANNEL_SWITCH): mt7921_mcu_set_chan_info sends each its own. */
        private const val RX_ANTENNAS = 0x3
        private const val RX_STREAMS = 2
        /** MT_WTBLOFF_TOP_RSCR per band: RCPI mode (bits 31-30) and parameter (25-24). */
        private val RSCR = intArrayOf(0x820e9008.toInt(), 0x820f9008.toInt())
        private const val RSCR_RCPI_MODE = 3 shl 30; private const val RSCR_RCPI_PARAM = 3 shl 24
        private const val CH_SWITCH_NORMAL = 0; private const val CH_SWITCH_SCAN_BYPASS_DPD = 9
        private const val SWITCH_TIMEOUT_MS = 500L
        /** No frame for this long (then twice, three times as long) while the firmware answers: monitor mode on again. */
        private const val DEAF_MS = 15_000L
        private const val DEAF_TRIES = 3
        /** A window ([WEAK_WINDOW_MS]) whose strongest frame is fainter than this: the adapter hears badly. */
        private const val WEAK_DBM = -80
        private const val WEAK_WINDOW_MS = 30_000L
        /** Radio restarts one after the other; then one every [RESTART_AGAIN_MS] for a radio that stays silent. */
        private const val MAX_RESTARTS = 2
        /** A hang or restart this soon after a raw capture that did not stop is blamed on it. */
        private const val RAW_HANG_MS = 15_000L
        internal const val RESTART_AGAIN_MS = 5 * 60_000L
        internal fun mayRestart(restarts: Int, sinceLastMs: Long) = restarts < MAX_RESTARTS || sinceLastMs >= RESTART_AGAIN_MS
        /** A full round of [hops] (at least every channel once), allowing ~150 ms per channel switch on top of the dwell. */
        private fun freshMs(hops: Int) = (maxOf(HOP.size, hops) * (DWELL_MS + 150) * 9 / 5).coerceAtLeast(3000L)

        // ---- USB vendor requests (mt76 usb.c) ----
        private const val CTL_TIMEOUT_MS = 300             // MT_VEND_REQ_TOUT_MS
        private const val TYPE_VENDOR = 0x40 or 0x1F       // MT_USB_TYPE_VENDOR
        private const val TYPE_UHW_VENDOR = 0x40 or 0x1E   // MT_USB_TYPE_UHW_VENDOR
        private const val DIR_IN = 0x80
        private const val VEND_DEV_MODE = 0x01; private const val VEND_WRITE = 0x02; private const val VEND_POWER_ON = 0x04
        private const val VEND_READ_EXT = 0x63; private const val VEND_WRITE_EXT = 0x66

        // ---- registers (mt792x_regs.h) ----
        private const val HW_CHIPID = 0x70010200; private const val HW_REV = 0x70010204
        private const val CHIP_ID_7961 = 0x7961; private const val CHIP_ID_7925 = 0x7925
        private const val CONN_ON_MISC = 0x7C0600F0
        private const val TOP_MISC_FW_STATE = 0x7; private const val FW_PWR_ON = 1 shl 0; private const val FW_N9_RDY = 0x3
        private const val UDMA_TX_QSEL = 0x74000008; private const val FW_DL_EN = 1 shl 3
        private const val UDMA_WLCFG_0 = 0x74000018; private const val UDMA_WLCFG_1 = 0x7400000C
        private const val WL_RX_EN = 1 shl 22; private const val WL_TX_EN = 1 shl 23; private const val WL_RX_FLUSH = 1 shl 19
        private const val WL_RX_AGG_PKT_LMT = 0xFF; private const val WL_TX_TMOUT_LMT = 0x0FFFFF00
        private const val WL_RX_AGG_TO = 0xFF; private const val WL_RX_AGG_LMT = 0xFF00
        private const val WL_TX_TMOUT_FUNC_EN = 1 shl 16; private const val WL_RX_MPSZ_PAD0 = 1 shl 18; private const val TICK_1US_EN = 1 shl 20
        private const val USB_TX_TIMEOUT_LIMIT = 50000
        private const val WL_RX_BUSY = 1 shl 30; private const val WL_TX_BUSY = 1 shl 31
        private const val UDMA_CONN_INFRA_STATUS = 0x74000A20; private const val UDMA_CONN_WFSYS_INIT_DONE = 1 shl 22
        private const val UDMA_CONN_INFRA_STATUS_SEL = 0x74000A24
        private const val SSUSB_EPCTL_CSR_EP_RST_OPT = 0x74011800 + 0x090
        private const val UWFDMA0_GLO_CFG = 0x7C024000 + 0x208
        private const val GLO_TX_DMA_EN = 1 shl 0; private const val GLO_RX_DMA_EN = 1 shl 2; private const val GLO_RX_DMA_BUSY = 1 shl 3
        private const val GLO_FW_DWLD_BYPASS_DMASHDL = 1 shl 9; private const val GLO_OMIT_RX_INFO_PFET2 = 1 shl 21
        private const val GLO_OMIT_RX_INFO = 1 shl 27; private const val GLO_OMIT_TX_INFO = 1 shl 28
        private const val WFDMA_DUMMY_CR = 0x54000000 + 0x120; private const val WFDMA_NEED_REINIT = 1 shl 1
        private const val WFDMA_HOST_CONFIG = 0x7C027030; private const val HOST_CONFIG_USB_RXEVT_EP4_EN = 1 shl 6
        private const val DMA_SHDL = 0x7C026000
        private const val CBTOP_RGU_WF_SUBSYS_RST = 0x70002000 + 0x600; private const val WF_WHOLE_PATH = 1 shl 0
        // MT7925 (mt792x_regs.h, mt792x_usb.c): its WiFi subsystem reset, and the word that reads INIT_DONE after it.
        private const val C3_WF_SUBSYS_RST = 0x70028600; private const val C3_WFSYS_INIT_DONE_ADDR = 0x184C1604; private const val C3_WFSYS_INIT_DONE = 0x00001D1E
        private const val SWDEF_MODE = 0x41F200 + 0x3C

        // ---- MCU (mt76_connac_mcu.h, mt7921/mcu.c) ----
        internal const val CMD_TARGET_ADDRESS_LEN_REQ = 0x01; internal const val CMD_FW_START_REQ = 0x02
        internal const val CMD_NIC_POWER_CTRL = 0x04; internal const val CMD_PATCH_START_REQ = 0x05
        internal const val CMD_PATCH_FINISH_REQ = 0x07; internal const val CMD_PATCH_SEM_CONTROL = 0x10
        private const val CMD_FIELD_QUERY = 1 shl 16; private const val CMD_FIELD_CE = 1 shl 18; private const val CMD_FIELD_WA = 1 shl 19
        private const val EXT_CID = 0xED
        internal fun extCmd(id: Int) = EXT_CID or ((id shl 8) and 0xFF00)
        internal fun ceCmd(id: Int) = CMD_FIELD_CE or (id and 0xFF)
        internal const val EXT_CHANNEL_SWITCH = 0x08; internal const val EXT_SET_RX_PATH = 0x4E; internal const val EXT_EFUSE_BUFFER_MODE = 0x21
        internal const val CE_GET_NIC_CAPAB = 0x8A; internal const val CE_SET_RX_FILTER = 0x0A
        internal const val UNI_SNIFFER = 0x24
        // MT7925 (mt7925/mcu.c): capability query, whole-efuse calibration and receive filter as unified commands.
        internal const val UNI_BAND_CONFIG = 0x08; internal const val UNI_CHIP_CONFIG = 0x0E; internal const val UNI_EFUSE_CTRL = 0x2D
        /** | 4 reserved | le16 tag | le16 length from the tag on | body |: NIC_CAPA (3); BUFFER_MODE (2) with efuse mode 0, whole format 1. */
        internal val C3_CAPABILITY = byteArrayOf(0, 0, 0, 0, 3, 0, 4, 0)
        internal val C3_EFUSE = byteArrayOf(0, 0, 0, 0, 2, 0, 8, 0, 0, 1, 0, 0)
        private const val MCU_TXD_LEN = 64; private const val UNI_TXD_LEN = 48
        private const val MCU_PKT_ID = 0xA0; private const val Q_QUERY = 0; private const val Q_SET = 1; private const val Q_NA = 3
        private const val S2D_H2N = 0; private const val S2D_H2C = 2
        private const val UNI_EXT_ACK = 0x07
        private const val MCU_RXD_LEN = 36; private const val RXD_SEQ_OFFSET = 29; private const val RXD_STATUS_OFFSET = 32
        private const val PATCH_IS_DL = 1; private const val PATCH_NOT_DL_SEM_SUCCESS = 2
        private const val FW_SCATTER_MAX = 4096
        private const val PATCH_ADDR = 0x900000; private const val C3_PATCH_ADDR = 0xE0002800.toInt()
        /** MT7925: a longer receive descriptor before the same answer header. */
        private const val C3_MCU_RXD_LEN = 44; private const val C3_RXD_SEQ_OFFSET = 37; private const val C3_RXD_STATUS_OFFSET = 40

        // Monitor filters (mt7921/main.c configure_filter, mt76_connac2 RFCR bits).
        /** Enable | pass FCS failures | control | other BSS - frames with a bad checksum are still dropped in [parseRx]. */
        internal const val MONITOR_FILTER = (1 shl 31) or (1 shl 2) or (1 shl 5) or (1 shl 6)
        internal const val FIF_BIT_CLR = 1 shl 1
        /** Every RFCR "drop" bit a monitor clears (not FCS failures). */
        internal const val MONITOR_DROP_CLEAR = (1 shl 0) or (1 shl 3) or (1 shl 4) or (1 shl 5) or (1 shl 6) or (1 shl 7) or
            (1 shl 8) or (1 shl 9) or (1 shl 10) or (1 shl 11) or (1 shl 13) or (1 shl 16) or (1 shl 17) or (1 shl 18) or
            (1 shl 19) or (1 shl 21)

        // ---- RX descriptor (mt76_connac2_mac.h) ----
        private const val PKT_TYPE_NORMAL = 2; private const val PKT_TYPE_RX_EVENT = 7; private const val PKT_FLAG_NORMAL_MCU = 1
        private const val RXD1_FCS_ERR = 1 shl 27
        private const val RXD2_HDR_TRANS = 1 shl 13; private const val RXD2_AMSDU_ERR = 1 shl 23; private const val RXD2_MAX_LEN_ERROR = 1 shl 24

        private const val C3_RXD3_FCS_ERR = 1 shl 24; private const val C3_RXD2_HDR_TRANS = 1 shl 7

        // ---- firmware ----

        internal data class PatchSection(val type: Int, val offs: Int, val addr: Int, val len: Int, val secInfo: Int)
        internal data class RamRegion(val addr: Int, val len: Int, val featureSet: Int)

        /** ROM patch: a 96-byte header, then one 64-byte descriptor per section (big-endian). Null when malformed. */
        internal fun parsePatch(b: ByteArray): List<PatchSection>? {
            if (b.size < 96) return null
            val n = be32(b, 44)
            if (n !in 1..16 || 96 + n * 64 > b.size) return null
            return (0 until n).map { i ->
                val s = 96 + i * 64
                PatchSection(be32(b, s), be32(b, s + 4), be32(b, s + 12), be32(b, s + 16), be32(b, s + 20))
            }.takeIf { secs -> secs.all { it.offs >= 0 && it.len >= 0 && it.offs.toLong() + it.len <= b.size } }
        }

        /** RAM firmware: regions described in a trailer (36 bytes, preceded by 40 per region, little-endian). Null when malformed. */
        internal fun parseRam(b: ByteArray): List<RamRegion>? {
            if (b.size < 36) return null
            val t = b.size - 36
            val n = b[t + 2].toInt() and 0xff
            if (n !in 1..32 || 36 + n * 40 > b.size) return null
            val regions = (0 until n).map { i ->
                val r = t - (n - i) * 40
                RamRegion(le32(b, r + 16), le32(b, r + 20), b[r + 24].toInt() and 0xff)
            }
            val payload = b.size.toLong() - 36 - n * 40
            return regions.takeIf { rs -> rs.all { it.len >= 0 } && rs.sumOf { it.len.toLong() } <= payload }
        }

        internal fun patchDataMode(secInfo: Int): Int {
            var mode = 1 shl 31 // DL_MODE_NEED_RSP
            if (secInfo == -1) return mode // PATCH_SEC_NOT_SUPPORT
            when ((secInfo ushr 24) and 0xff) {
                1 -> mode = mode or 1 or (((secInfo and 0x0F) shl 1) and 0x6) or (1 shl 3) // AES: encrypt, key index, reset IV
                2 -> mode = mode or 1 or (1 shl 6) or (1 shl 3) // scramble
            }
            return mode
        }

        internal fun ramDataMode(featureSet: Int): Int {
            var mode = 1 shl 31
            if (featureSet and 1 != 0) mode = mode or 1 or (1 shl 3)
            if (featureSet and (1 shl 4) != 0) mode = mode or (1 shl 6)
            return mode or (((featureSet and 0x6) shr 1) shl 1)
        }

        private val EMPTY = ByteArray(0)

        /** Frame on the wire: | le32 length | 64-byte MCU TXD | payload | padding to 4 + 4 zero bytes |. */
        internal fun cmdFrame(cmd: Int, payload: ByteArray, s: Int, c3: Boolean = false): ByteArray {
            val cid = cmd and 0xFF
            val ext = (cmd ushr 8) and 0xFF
            val setQuery = if (ext != 0 || cmd and CMD_FIELD_CE != 0) (if (cmd and CMD_FIELD_QUERY != 0) Q_QUERY else Q_SET) else Q_NA
            val s2d = if (cmd and CMD_FIELD_WA != 0) S2D_H2C else S2D_H2N
            val total = MCU_TXD_LEN + payload.size
            val f = ByteArray(padded(4 + total))
            putLe32(f, 0, total and 0xffff)
            txdHead(f, 4, total, c3)
            putLe16(f, 4 + 34, (1 shl 15) or (0x20 shl 10)) // port MCU, queue RX_Q0
            f[4 + 36] = cid.toByte(); f[4 + 37] = MCU_PKT_ID.toByte(); f[4 + 38] = setQuery.toByte(); f[4 + 39] = s.toByte()
            f[4 + 41] = ext.toByte(); f[4 + 42] = s2d.toByte(); f[4 + 43] = (if (ext != 0) 1 else 0).toByte()
            System.arraycopy(payload, 0, f, 4 + MCU_TXD_LEN, payload.size)
            return f
        }

        /** A unified command: | le32 length | 48-byte UNI TXD | payload | padding |. */
        internal fun uniFrame(cid: Int, payload: ByteArray, s: Int, c3: Boolean = false): ByteArray {
            val total = UNI_TXD_LEN + payload.size
            val f = ByteArray(padded(4 + total))
            putLe32(f, 0, total and 0xffff)
            txdHead(f, 4, total, c3)
            putLe16(f, 4 + 34, cid)
            f[4 + 37] = MCU_PKT_ID.toByte(); f[4 + 39] = s.toByte(); f[4 + 42] = S2D_H2N.toByte()
            // mt7925_mcu_fill_message: the chip-config answer is its data, no acknowledgement asked.
            f[4 + 43] = (if (c3 && cid == UNI_CHIP_CONFIG) UNI_EXT_ACK and 1.inv() else UNI_EXT_ACK).toByte()
            System.arraycopy(payload, 0, f, 4 + UNI_TXD_LEN, payload.size)
            return f
        }

        /** A firmware chunk for the data endpoint: | le32 length | data | padding |. */
        internal fun scatterFrame(src: ByteArray, from: Int, len: Int): ByteArray {
            val f = ByteArray(padded(4 + len))
            putLe32(f, 0, len and 0xffff)
            System.arraycopy(src, from, f, 4, len)
            return f
        }

        private fun padded(len: Int) = ((len + 3) and 3.inv()) + 4

        internal fun rxFilterPayload(fif: Int, bitOp: Int, bitmap: Int): ByteArray {
            val p = ByteArray(68)
            p[4] = (if (fif != 0) 1 else 2).toByte()
            putLe32(p, 8, fif); putLe32(p, 12, bitmap); p[16] = bitOp.toByte()
            return p
        }

        /** MT7925 SET_MAC80211_RX_FILTER: band 0, tag, length, mode 0 (a whole filter), the filter; no bitmap edit. */
        internal fun c3FilterPayload(fif: Int): ByteArray {
            val p = ByteArray(72)
            putLe16(p, 4, 0x0C); putLe16(p, 6, 68); putLe32(p, 12, fif)
            return p
        }

        internal fun snifferEnablePayload(on: Boolean): ByteArray {
            val p = ByteArray(12)
            putLe16(p, 4, 0); putLe16(p, 6, 8); p[8] = (if (on) 1 else 0).toByte()
            return p
        }

        /**
         * CHANNEL_SWITCH / SET_RX_PATH: 20 MHz on [ch] in [band] (0 = 2.4, 1 = 5, 2 = 6 GHz), two streams. [rx] is
         * "mask or num" in mt7921_mcu_set_chan_info: the antenna mask (0x3) in SET_RX_PATH, and for CHANNEL_SWITCH
         * Linux turns it into the number of antennas (hweight8: 2), which is also what mt76-usb-macos sends.
         */
        internal fun chanInfoPayload(band: Int, ch: Int, rx: Int = RX_STREAMS, center: Int = ch, bw: Int = 0,
                                     reason: Int = CH_SWITCH_NORMAL): ByteArray {
            val p = ByteArray(76)
            p[0] = ch.toByte(); p[1] = center.toByte(); p[2] = bw.toByte(); p[3] = 2; p[4] = rx.toByte(); p[5] = reason.toByte(); p[10] = band.toByte()
            return p
        }

        /**
         * Sniffer config TLV: control channel [ch], firmware drops frames with errors. 40 MHz: [center] two channels
         * away, the secondary channel above (SCA, 1) or below (SCB, 3) as mt7921_mcu_config_sniffer; bw stays 0 up to 40 MHz.
         */
        internal fun snifferConfigPayload(band: Int, ch: Int, center: Int = ch): ByteArray {
            val p = ByteArray(20)
            putLe16(p, 4, 1); putLe16(p, 6, 16)
            val sco = if (ch < center) 1 else if (ch > center) 3 else 0
            p[10] = (band + 1).toByte(); p[11] = 0; p[12] = ch.toByte(); p[13] = sco.toByte(); p[14] = center.toByte(); p[16] = 1
            return p
        }

        // ---- receive ----

        /**
         * Where the 802.11 frame sits in a transfer, its signal in dBm (strongest antenna; null when the
         * descriptor has none) and the band (0 / 1 / 2) and channel it was received on.
         */
        internal data class Rx(val start: Int, val end: Int, val rssi: Int?, val band: Int, val channel: Int,
                               val chain0: Int? = null, val chain1: Int? = null)

        /** The sequence number of a firmware answer (event) in this transfer, or null for anything else. */
        internal fun eventSeq(b: ByteArray, n: Int, c3: Boolean = false): Int? {
            if (n < (if (c3) C3_MCU_RXD_LEN else MCU_RXD_LEN)) return null
            val rxd0 = le32(b, 0)
            val type = (rxd0 ushr 27) and 0x1F
            val flag = (rxd0 ushr 16) and 0xF
            if (type != PKT_TYPE_RX_EVENT || flag == PKT_FLAG_NORMAL_MCU || c3 && c3SwFrame(rxd0)) return null
            return b[if (c3) C3_RXD_SEQ_OFFSET else RXD_SEQ_OFFSET].toInt() and 0xff
        }

        /**
         * One transfer: | RXD (24) | optional groups 4, 1, 2, 3, 5 | header offset (2 x n) | 802.11 frame |,
         * ending at the RXD's own length. Null for anything but a received frame, a bad checksum or
         * a malformed descriptor ([onBad] says whether it was the checksum).
         */
        internal fun parseRx(b: ByteArray, n: Int, onBad: (Boolean) -> Unit = {}): Rx? {
            if (n < 24 || n > b.size) { onBad(false); return null }
            val rxd0 = le32(b, 0); val rxd1 = le32(b, 4); val rxd2 = le32(b, 8); val rxd3 = le32(b, 12)
            val type = (rxd0 ushr 27) and 0x1F
            val flag = (rxd0 ushr 16) and 0xF
            if (type != PKT_TYPE_NORMAL && !(type == PKT_TYPE_RX_EVENT && flag == PKT_FLAG_NORMAL_MCU)) return null
            if (rxd1 and RXD1_FCS_ERR != 0) { onBad(true); return null }
            if (rxd2 and (RXD2_AMSDU_ERR or RXD2_MAX_LEN_ERROR or RXD2_HDR_TRANS) != 0) { onBad(false); return null }
            val dmaLen = rxd0 and 0xffff
            // One frame per transfer: a descriptor longer than the transfer is a piece of something else.
            if (dmaLen > n) { onBad(false); return null }
            val end = if (dmaLen in 1 until n) dmaLen else n
            // Groups in the order mt7921_mac_fill_rx reads them; group 5 needs group 3.
            val mask = (rxd1 ushr 11) and 31
            if (mask and 16 != 0 && mask and 4 == 0) { onBad(false); return null }
            var off = 24
            var g3 = -1; var g5 = -1
            for ((bit, size) in GROUPS) {
                if (mask and bit == 0) continue
                if (off + size > end) { onBad(false); return null }
                if (bit == 4) g3 = off
                if (bit == 16) g5 = off
                off += size
            }
            // Signal: RCPI per antenna (group 5 word 6, else group 3 word 1), to dBm as mt76's to_rssi;
            // an antenna that heard nothing reports 0 (or 255) and is left out.
            val rcpiWord = when { g5 >= 0 -> le32(b, g5 + 24); g3 >= 0 -> le32(b, g3 + 4); else -> null }
            // Two antennas: the word's other two bytes are not chains on this chip (Linux only counts those in its antenna mask).
            val rssi = rcpiWord?.let { w -> (0 until 2).mapNotNull { chainDbm(w, it) }.maxOrNull() }
            val start = off + 2 * ((rxd2 ushr 14) and 0x3)
            if (end - start < 10) { onBad(false); return null }
            val (band, ch) = bandChannel((rxd3 ushr 8) and 0xff)
            return Rx(start, end, rssi, band, ch, rcpiWord?.let { chainDbm(it, 0) }, rcpiWord?.let { chainDbm(it, 1) })
        }

        /** Antenna [c]'s level in an RCPI word, in dBm (mt76's to_rssi); null when it heard nothing. */
        private fun chainDbm(w: Int, c: Int): Int? = ((w ushr (8 * c)) and 0xff).takeIf { it in 1..254 }?.let { it / 2 - 110 }?.takeIf { it < 0 }

        /** The descriptor's channel code as band and channel. */
        private fun bandChannel(chfreq: Int) = when {
            chfreq > 180 -> 2 to (chfreq - 181) * 4 + 1
            chfreq > 14 -> 1 to chfreq
            else -> 0 to chfreq
        }

        /** MT7925: a software-type descriptor that is a received frame too (mt7925_queue_rx_skb). */
        private fun c3SwFrame(rxd0: Int) = (rxd0 ushr 16) and 0x380F == 0x3801

        /** [parseRx] for the MT7925 (mt7925_mac_fill_rx): | RXD (32) | optional groups 4, 1, 2, 3, 5 | header offset | frame |. */
        internal fun parseRxC3(b: ByteArray, n: Int, onBad: (Boolean) -> Unit = {}): Rx? {
            if (n < 32 || n > b.size) { onBad(false); return null }
            val rxd0 = le32(b, 0); val rxd1 = le32(b, 4); val rxd2 = le32(b, 8); val rxd3 = le32(b, 12)
            val type = (rxd0 ushr 27) and 0x1F
            val flag = (rxd0 ushr 16) and 0xF
            if (type != PKT_TYPE_NORMAL && !(type == PKT_TYPE_RX_EVENT && flag == PKT_FLAG_NORMAL_MCU) && !c3SwFrame(rxd0)) return null
            if (rxd3 and C3_RXD3_FCS_ERR != 0) { onBad(true); return null }
            if (rxd2 and (RXD2_AMSDU_ERR or RXD2_MAX_LEN_ERROR or C3_RXD2_HDR_TRANS) != 0) { onBad(false); return null }
            val dmaLen = rxd0 and 0xffff
            if (dmaLen > n) { onBad(false); return null }
            val end = if (dmaLen in 1 until n) dmaLen else n
            // Group 5 (rate details) is only there with group 3 (the signal levels).
            val mask = (rxd1 ushr 16) and 31
            if (mask and 16 != 0 && mask and 4 == 0) { onBad(false); return null }
            var off = 32
            var g3 = -1
            for ((bit, size) in C3_GROUPS) {
                if (mask and bit == 0) continue
                if (off + size > end) { onBad(false); return null }
                if (bit == 4) g3 = off
                off += size
            }
            val rcpiWord = if (g3 >= 0) le32(b, g3 + 12) else null
            val start = off + 2 * ((rxd2 ushr 13) and 0x7)
            if (end - start < 10) { onBad(false); return null }
            val (band, ch) = bandChannel((rxd3 ushr 8) and 0xff)
            val c0 = rcpiWord?.let { chainDbm(it, 0) }; val c1 = rcpiWord?.let { chainDbm(it, 1) }
            return Rx(start, end, listOfNotNull(c0, c1).maxOrNull(), band, ch, c0, c1)
        }

        /** The channel as [MonitorFrames] takes it: the number on 2.4 / 5 GHz, MHz on 6 GHz (its numbers overlap theirs). */
        internal fun monitorChannel(band: Int, ch: Int) = if (band == 2) 5950 + 5 * ch else ch

        private fun le32Bytes(v: Int) = ByteArray(4).also { putLe32(it, 0, v) }
        private fun putLe32(b: ByteArray, i: Int, v: Int) { b[i] = v.toByte(); b[i + 1] = (v ushr 8).toByte(); b[i + 2] = (v ushr 16).toByte(); b[i + 3] = (v ushr 24).toByte() }
        private fun putLe16(b: ByteArray, i: Int, v: Int) { b[i] = v.toByte(); b[i + 1] = (v ushr 8).toByte() }
        private fun le32(b: ByteArray, i: Int) = (b[i].toInt() and 0xff) or ((b[i + 1].toInt() and 0xff) shl 8) or
            ((b[i + 2].toInt() and 0xff) shl 16) or ((b[i + 3].toInt() and 0xff) shl 24)
        private fun be32(b: ByteArray, i: Int) = ((b[i].toInt() and 0xff) shl 24) or ((b[i + 1].toInt() and 0xff) shl 16) or
            ((b[i + 2].toInt() and 0xff) shl 8) or (b[i + 3].toInt() and 0xff)
        private fun asciiz(b: ByteArray, off: Int, max: Int): String {
            val n = minOf(max, b.size - off).coerceAtLeast(0)
            return String(b, off, n, Charsets.US_ASCII).substringBefore('\u0000').trim()
        }
        private fun sleep(ms: Int) = try { Thread.sleep(ms.toLong()) } catch (_: InterruptedException) {}
    }
}
