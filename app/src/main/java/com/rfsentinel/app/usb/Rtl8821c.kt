package com.rfsentinel.app.usb

/*
 * What Realtek's RTL8821C (RTL8811CU / RTL8821CU, one antenna path) does differently from the RTL8822B: power sequences,
 * FIFO layout, radio set-up, channel tuning, antenna switch and signal report. [Rtl8822buMonitor] runs both chips.
 * Receive only; transmit power, IQ calibration, beamforming and Bluetooth sharing are left out.
 *
 * Ported from the Linux rtw88 driver (rtw8821c.c, rtw8821c.h, mac.c, coex.c; Copyright (c) 2018-2019 Realtek Corporation,
 * GPL-2.0 OR BSD-3-Clause); the function each part comes from is named beside it. Not tried on an adapter yet.
 */

/** Register access to a Realtek "Jaguar2" chip (RTL8822B, RTL8821C), and what is built on it. */
internal interface JaguarRegs {
    fun r8(a: Int): Int
    fun r16(a: Int): Int
    fun r32(a: Int): Int
    fun w8(a: Int, v: Int)
    fun w16(a: Int, v: Int)
    fun w32(a: Int, v: Int)

    /** Masked BB / MAC register write (phy_set_bb_reg). */
    fun bb(a: Int, mask: Int, v: Int) {
        if (mask == -1) { w32(a, v); return }
        val s = Integer.numberOfTrailingZeros(mask)
        w32(a, (r32(a) and mask.inv()) or ((v shl s) and mask))
    }

    // --- RF registers: 3-wire LSSI write, direct read window ---
    fun rfWrite(path: Int, addr: Int, v: Int) {
        if (addr == 0xfe || addr == 0xffe) { try { Thread.sleep(50) } catch (_: InterruptedException) {}; return }
        w32(if (path == 0) 0x0C90 else 0x0E90, (((addr and 0xff) shl 20) or (v and 0xfffff)) and 0x0fffffff)
    }

    fun rfRead(path: Int, addr: Int): Int = r32((if (path == 0) 0x2800 else 0x2c00) + ((addr and 0xff) shl 2)) and 0xfffff

    fun rfSet(path: Int, addr: Int, mask: Int, v: Int) {
        val data = if (mask == 0xfffff) v else {
            val s = Integer.numberOfTrailingZeros(mask)
            (rfRead(path, addr) and mask.inv()) or ((v shl s) and mask)
        }
        rfWrite(path, addr, data)
    }
}

internal class Rtl8821c(private val r: JaguarRegs, private val cut: Int, val board: Board) {

    /** The efuse bytes that matter for receiving (rtw8821c_read_efuse); [efuse] gives a byte of the logical map, 0xFF when blank. */
    class Board(efuse: (Int) -> Int) {
        private val option = efuse(0xCA)
        /** A blank efuse counts as type 0 (rtw_chip_efuse_info_setup). */
        val rfe = if (option == 0xFF) 0 else option and 0x1f
        /** Package type for the register tables; 15 = none (rtw_phy_setup_phy_cond). */
        val pkg = if (option != 0xFF && option and 0x20 != 0) 1 else 15
        val crystal = efuse(0xB9).let { if (it == 0xFF) 0 else it and 0x3F }
        private val swing2g = efuse(0xC6)
        private val swing5g = efuse(0xC7)
        /** 2.4 GHz comes in through the Bluetooth side's amplifier. */
        val btg = rfe in intArrayOf(0x2, 0x4, 0x7, 0xa, 0xc, 0xf)
        /** Whether Linux's rtw8821c_rfe_defs knows this front-end; others get type 0's tables. */
        val known = rfe in intArrayOf(0, 2, 4, 6)

        /** rtw8821c_get_bb_swing */
        fun swing(ch: Int): Int {
            val s = (if (ch <= 14) swing2g else swing5g).let { if (it > 9) 0 else it }
            return intArrayOf(0x200, 0x16a, 0x101, 0x0b6)[s / 3]
        }

        /**
         * Antenna switch position for WiFi alone, 0xcb4[31:28] (rtw8821c_coex_cfg_rfe_type, rtw8821c_coex_cfg_ant_switch
         * switched by the baseband); null when the board has no switch.
         */
        fun antenna(is5g: Boolean): Int? {
            val type = if (rfe in 8..15) rfe - 8 else rfe
            if (type == 5 || type == 6) return null
            val inverse = type == 3 || type == 4
            val straight = if (inverse) 0x1 else 0x2; val crossed = if (inverse) 0x2 else 0x1
            return when {
                type == 2 || type == 7 -> if (rfe == 2) straight else 0x3 // to the shared 2.4 GHz / Bluetooth path
                type == 4 -> crossed
                is5g -> crossed
                else -> straight
            }
        }
    }

    /** 0xa24, 0xa28 and 0xaac as the tables left them (hal->ch_param): every channel but 14 uses them. */
    private var cck = IntArray(3)

    /** rtw8821c_phy_set_param, with rtw_phy_load_tables in the middle. */
    fun setParam(t: Rtl8822bTables.Data) {
        // The baseband's reset, off and on again.
        var en = r.r8(0x0002) or 0x40
        r.w8(0x0002, en)
        en = en or 0x03; r.w8(0x0002, en); r.w8(0x0002, en and 0x03.inv()); r.w8(0x0002, en)
        r.w8(0x001F, 0x07); r.w8(0x00EF, 0x07)
        r.bb(0x0808, 0x30000000, 0)
        fun walk(table: IntArray, write: (Int, Int) -> Unit) = Rtl8822bTables.walk(table, cut, board.rfe, board.pkg, write)
        walk(t.mac) { a, v -> r.w8(a, v and 0xff) }
        walk(t.phyReg) { a, v -> r.w32(a, v) } // no delay rows in the 8821C's tables
        walk(t.agcTab) { a, v -> r.w32(a, v) }
        if (board.rfe == 2 || board.rfe == 4) walk(t.agcBtg) { a, v -> r.w32(a, v) }
        walk(t.radioA) { a, v -> r.rfWrite(0, a, v) }
        r.bb(0x0024, 0x7e000000, board.crystal)
        r.bb(0x0028, 0x7e, board.crystal)
        r.w32(0x0a2c, r.r32(0x0a2c) and ((1 shl 18) or (1 shl 22)).inv())
        r.bb(0x0808, 0x30000000, 0x3)
        cck = intArrayOf(r.r32(0x0a24), r.r32(0x0a28), r.r32(0x0aac))
        r.w32(0x1C94, 0xAFFFAFFF.toInt())
    }

    /** rtw8821c_set_channel at 20 MHz: baseband, swing, MAC, radio, receive filter. */
    fun setChannel(ch: Int) {
        // rtw8821c_set_channel_bb
        if (ch <= 14) {
            r.bb(0x0808, 1 shl 28, 0x1)
            r.bb(0x0454, 1 shl 7, 0x0)
            r.bb(0x0a80, 1 shl 18, 0x0)
            r.bb(0x0814, 0xFC00, 15)
            r.bb(0x0c1c, 0xf00, 0x0)
            r.bb(0x0860, 0x1ffe0000, 0x96a)
            r.w32(0x0a24, if (ch == 14) 0x0000b81c else cck[0])
            r.bb(0x0a28, 0xffff, if (ch == 14) 0x0000 else cck[1] and 0xffff)
            r.w32(0x0aac, if (ch == 14) 0x00003667 else cck[2])
        } else {
            r.bb(0x0a80, 1 shl 18, 0x1)
            r.bb(0x0454, 1 shl 7, 0x1)
            r.bb(0x0808, 1 shl 28, 0x0)
            r.bb(0x0814, 0xFC00, 15)
            r.bb(0x0c1c, 0xf00, if (ch <= 64) 0x1 else if (ch <= 144) 0x2 else 0x3)
            r.bb(0x0860, 0x1ffe0000, if (ch <= 48) 0x494 else if (ch <= 64) 0x453 else if (ch <= 116) 0x452 else 0x412)
        }
        r.w32(0x08ac, (r.r32(0x08ac) and 0xffcffc00.toInt()) or 0x10010000)
        r.bb(0x08c4, 1 shl 30, 0x1)
        r.bb(0x0c1c, 0xffe00000.toInt(), board.swing(ch)) // rtw8821c_set_channel_bb_swing
        r.w32(0x0668, r.r32(0x0668) and 0x180.inv())      // rtw_set_channel_mac: 20 MHz
        // rtw8821c_set_channel_rf
        val rf18 = rf18For(r.rfRead(0, 0x18), ch)
        switchRf(ch)
        r.rfSet(0, 0xdf, 1 shl 6, if (ch <= 14) 1 else 0)
        if (ch <= 14) r.rfSet(0, 0x64, 0xf, 0xf)
        r.rfWrite(0, 0x18, rf18)
        r.rfSet(0, 0xb8, 1 shl 19, 0); r.rfSet(0, 0xb8, 1 shl 19, 1)
        // rtw8821c_set_channel_rxdfir
        r.bb(0x0948, 0x30000000, 0x2)
        r.bb(0x094c, 0x30000000, 0x2)
        r.bb(0x0c20, 1 shl 31, 0x1)
        r.bb(0x08f0, 1 shl 31, 0x0)
    }

    /** rtw8821c_switch_rf_set: which amplifier feeds the receiver. */
    private fun switchRf(ch: Int) {
        r.w32(0x1080, r.r32(0x1080) or (1 shl 16))
        r.w32(0x0000, r.r32(0x0000) or (1 shl 26))
        val reg = r.r32(0x0cb8) and RF_SWITCHES.inv()
        val set = when {
            ch > 14 -> WL_SWITCH or (1 shl 23)
            board.btg -> 1 shl 16
            else -> WL_SWITCH or (1 shl 21)
        }
        if (ch <= 14) {
            r.bb(0x0a84, 0xff0000, if (board.btg) 0x0e else 0x12)
            r.bb(0x0a80, 0xffff, if (board.btg) 0xfc84 else 0x7532)
        }
        r.w32(0x0cb8, reg or set)
    }

    /** rtw8821c_coex_cfg_ant_switch, COEX_SWITCH_CTRL_BY_BBSW: the antenna to WiFi on this band. */
    fun switchAntenna(is5g: Boolean) {
        val pos = board.antenna(is5g) ?: return
        r.bb(0x004c, 0x01800000, 0x2)
        r.bb(0x0cb4, 0xff, 0x77)
        r.bb(0x0cb4, 0xf0000000.toInt(), pos)
        r.w8(0x0067, r.r8(0x0067) or 0x30)
    }

    companion object {
        const val CHIP_ID = 0x09
        /** txff_size, rxff_size and rsvd_drv_pg_num of rtw8821c_hw_spec; it keeps no beamforming (CSI) pages. */
        const val TX_FIFO_SIZE = 65536
        const val RX_FIFO_SIZE = 16384
        const val DRV_PAGES = 8
        /** phy_efuse_size less ptct_efuse_size. */
        const val EFUSE_END = 512 - 96

        private const val WL_SWITCH = (1 shl 20) or (1 shl 22)
        private const val RF_SWITCHES = WL_SWITCH or (1 shl 16) or (1 shl 18) or (1 shl 21) or (1 shl 23)

        private const val PW = Rtl8822bTables.PW
        private const val PP = Rtl8822bTables.PP
        private const val PD = Rtl8822bTables.PD

        /** card_enable_flow_8821c, USB and all-interface rows: {offset, command, mask, value}. */
        val PWR_ON = arrayOf(
            intArrayOf(0x004A, PW, 0x01, 0), intArrayOf(0x0005, PW, 0x98, 0),
            intArrayOf(0x0020, PW, 0x01, 0x01), intArrayOf(0x0001, PD, 0, 1),
            intArrayOf(0x0000, PW, 0x20, 0), intArrayOf(0x0005, PW, 0x1C, 0),
            intArrayOf(0x0006, PP, 0x02, 0x02), intArrayOf(0x0006, PW, 0x01, 0x01),
            intArrayOf(0x0005, PW, 0x80, 0), intArrayOf(0x0005, PW, 0x18, 0),
            intArrayOf(0x10C3, PW, 0x01, 0x01), intArrayOf(0x0005, PW, 0x01, 0x01),
            intArrayOf(0x0005, PP, 0x01, 0), intArrayOf(0x0020, PW, 0x08, 0x08),
            intArrayOf(0x007C, PW, 0x02, 0)
        )

        /** card_disable_flow_8821c. */
        val PWR_OFF = arrayOf(
            intArrayOf(0x0093, PW, 0x08, 0), intArrayOf(0x001F, PW, 0xFF, 0),
            intArrayOf(0x0049, PW, 0x02, 0), intArrayOf(0x0006, PW, 0x01, 0x01),
            intArrayOf(0x0002, PW, 0x02, 0), intArrayOf(0x10C3, PW, 0x01, 0),
            intArrayOf(0x0005, PW, 0x02, 0x02), intArrayOf(0x0005, PP, 0x02, 0),
            intArrayOf(0x0020, PW, 0x08, 0), intArrayOf(0x0000, PW, 0x20, 0x20),
            intArrayOf(0x0007, PW, 0xFF, 0x20), intArrayOf(0x0067, PW, 0x20, 0),
            intArrayOf(0x004A, PW, 0x01, 0), intArrayOf(0x0081, PW, 0xC0, 0),
            intArrayOf(0x0005, PW, 0x18, 0x08), intArrayOf(0x0090, PW, 0x02, 0)
        )

        /** Queue to DMA channel map, REG_TXDMA_PQ_MAP, by number of bulk-OUT endpoints (rqpn_table_8821c). */
        fun queueMap(bulkOuts: Int): Int {
            val (hi, mg, bk) = when { bulkOuts <= 2 -> Triple(3, 3, 3); bulkOuts == 3 -> Triple(3, 3, 1); else -> Triple(3, 0, 1) }
            val be = if (bulkOuts <= 2) 2 else 1
            return (hi shl 14) or (mg shl 12) or (bk shl 10) or (be shl 8) or (2 shl 6) or (2 shl 4)
        }

        /** Transmit pages kept for the high, low, normal and extra queues (page_table_8821c). */
        fun queuePages(bulkOuts: Int): IntArray = when {
            bulkOuts <= 2 -> intArrayOf(16, 0, 16, 0)
            bulkOuts == 3 -> intArrayOf(16, 16, 16, 0)
            else -> intArrayOf(16, 16, 16, 14)
        }

        /** RF 0x18 for a 20 MHz channel (rtw8821c_set_channel_rf). */
        fun rf18For(cur: Int, ch: Int): Int {
            var v = cur and ((1 shl 16) or (1 shl 9) or (1 shl 8) or 0xff or (3 shl 17) or (3 shl 10)).inv()
            if (ch > 14) v = v or (1 shl 16) or (1 shl 8)
            v = v or (ch and 0xff)
            if (ch in 100..140) v = v or (1 shl 17) else if (ch > 140) v = v or (1 shl 18)
            return v or (3 shl 10)
        }

        /** Register 0x8ac for 10 MHz (rtw8821c_set_channel_bb, RTW_CHANNEL_WIDTH_10). */
        fun clock10(v: Int) = (v and 0xefcefc00.toInt()) or 0x300380

        private val LNA_0 = intArrayOf(22, 8, -6, -22, -31, -40, -46, -52)
        private val LNA_1 = intArrayOf(10, 6, 2, -2, -6, -10, -14, -17, -20, -24, -28, -31, -34, -37, -40, -44)

        /** Signal in dBm from the PHY status report at [at] (query_phy_status_page0 / _page1); null for an unknown page. */
        fun rxPower(b: ByteArray, at: Int, rfe: Int): IntArray? = when (b[at].toInt() and 0x0f) {
            0 -> { // CCK: amplifier step (bit 23 and bits 15-13 of the 4th word) and fine gain (bits 12-8)
                val lo = b[at + 13].toInt() and 0xff
                val lna = (lo shr 5) or (((b[at + 14].toInt() and 0x80) shr 7) shl 3)
                val gain = (if (rfe == 0) LNA_0 else LNA_1).getOrNull(lna)
                intArrayOf(gain?.let { minOf(0, it - 2 * (lo and 0x1f)) } ?: Rtl8822buMonitor.NO_SIGNAL)
            }
            1 -> intArrayOf((b[at + 1].toInt() and 0xff).takeIf { it in 1..110 }?.let { it - 110 } ?: Rtl8822buMonitor.NO_SIGNAL)
            else -> null
        }
    }
}
