package com.rfsentinel.app.usb

/*
 * What Realtek's RTL8822C (RTL8812CU / RTL8822CU, "Jaguar3", two antenna paths) does differently from the RTL8822B: power
 * sequences, radio registers, DAC calibration, channel tuning, false alarm counts and signal report. [Rtl8822buMonitor]
 * runs both. Receive only: transmit power and its trims, IQK, DPK, GAPK (Linux runs those only before transmitting),
 * beamforming, Bluetooth sharing and the narrow V2X channels are left out.
 *
 * Ported from the Linux rtw88 driver (rtw8822c.c, rtw8822c.h, mac.c, phy.c, coex.c; Copyright (c) 2018-2019 Realtek
 * Corporation, GPL-2.0 OR BSD-3-Clause); the function each part comes from is named beside it. Not tried on an adapter yet.
 */

internal class Rtl8822c(private val r: JaguarRegs, private val cut: Int, private val rfe: Int, private val log: (String) -> Unit) {

    // CCK amplifier step bounds for the signal report, as the tables left them.
    private var lower = 0
    private var upper = 0

    fun power(b: ByteArray, at: Int): IntArray? = rxPower(b, at, lower, upper)

    // --- RF registers (rtw_phy_read_rf, rtw_phy_write_rf_reg_mix): a direct window, but register 0 through the 3-wire ---
    fun rfRead(path: Int, addr: Int): Int = r.r32(window(path, addr)) and 0xfffff

    fun rfWrite(path: Int, addr: Int, v: Int) {
        if (addr == 0xfe || addr == 0xffe) { nap(50); return }
        if (addr and 0xff == 0) r.w32(if (path == 0) 0x1808 else 0x4108, v and 0xfffff)
        else r.bb(window(path, addr), 0xfffff, v)
    }

    private fun window(path: Int, addr: Int) = (if (path == 0) 0x3c00 else 0x4c00) + ((addr and 0xff) shl 2)

    private fun rfSet(path: Int, addr: Int, mask: Int, v: Int) = r.rfSet(path, addr, mask, v)

    private fun nap(ms: Long) { try { Thread.sleep(ms) } catch (_: InterruptedException) {} }

    /** rtw8822c_phy_set_param, with rtw_phy_load_tables in the middle. */
    fun setParam(t: Rtl8822bTables.Data, crystal: Int) {
        r.w8(0x0002, r.r8(0x0002) or 0x03)
        r.w8(0x001F, r.r8(0x001F) or 0x07)
        r.w32(0x00EC, r.r32(0x00EC) or (0x7 shl 24))
        r.bb(0x0a70, 0x3ff, 0x3ff)
        headerFileInit(pre = true)
        fun walk(table: IntArray, write: (Int, Int) -> Unit) = Rtl8822bTables.walk(table, cut, rfe, write = write)
        for (table in listOf(t.phyReg, t.agcTab)) walk(table) { a, v ->
            when (a) {
                0xfe -> nap(50)
                0xfd -> nap(5)
                0xfc -> nap(1)
                0xfb, 0xfa, 0xf9 -> {} // microsecond delays: a USB round trip is longer
                else -> r.w32(a, v)
            }
        }
        walk(t.radioA) { a, v -> rfWrite(0, a, v) }
        walk(t.radioB) { a, v -> rfWrite(1, a, v) }
        r.bb(0x1040, 0x00fffc00, crystal or (crystal shl 7))
        headerFileInit(pre = false)
        rxBothPaths()
        upper = (((r.r32(0x1a98) ushr 14) and 0x3) shl 4) or ((r.r32(0x1aa8) ushr 16) and 0xf)
        lower = (((r.r32(0x1a98) ushr 6) and 0x3) shl 4) or ((r.r32(0x1a70) ushr 24) and 0xf)
        log("tables applied (rfe $rfe), CCK gain bounds $lower..$upper")
        dacCalibration()
        x2Check()
    }

    private fun headerFileInit(pre: Boolean) {
        for (a in intArrayOf(0x180c, 0x410c)) {
            r.w32(a, r.r32(a) or 0x3)
            r.w32(a, r.r32(a) or (1 shl 28))
        }
        val v = r.r32(0x1c3c)
        r.w32(0x1c3c, if (pre) v and 0x3.inv() else v or 0x3)
    }

    /** The receive half of rtw8822c_config_trx_mode, both antennas. */
    private fun rxBothPaths() {
        r.bb(0x1800, 0xfffff, 0x33312)
        r.bb(0x4100, 0xfffff, 0x33312)
        r.bb(0x1a2c, 0x00600000, 0x1)
        r.bb(0x1a2c, 0x00060000, 0x1)
        r.bb(0x1a04, 0x0f000000, 0x1)
        r.bb(0x1d30, 0x300, 0x1)
        r.bb(0x1d30, 0x600000, 0x1)
        r.bb(0x0c44, 1 shl 17, 0x1)
        r.bb(0x0c54, 1 shl 20, 0x1)
        r.bb(0x0c38, 1 shl 24, 0x1)
        r.bb(0x0824, 0x0f000000, 0x3)
        r.bb(0x0824, 0x000f0000, 0x3)
        // rtw8822c_bb_reset
        r.w16(0x0002, r.r16(0x0002) or 0x1)
        r.w16(0x0002, r.r16(0x0002) and 0x1.inv())
        r.w16(0x0002, r.r16(0x0002) or 0x1)
        toggleIgi()
    }

    fun gain(v: Int) { r.bb(0x1d70, 0x7f, v); r.bb(0x1d70, 0x7f00, v) }

    fun toggleIgi() {
        val v = r.r32(0x1d70) and 0x7f
        gain(v - 2); gain(v)
    }

    // ---- DAC calibration (rtw8822c_rf_dac_cal; Linux's saved-result shortcut is left out, so it runs at each start) ----

    private fun dacCalibration() {
        val regs = intArrayOf(0x180c, 0x1810, 0x410c, 0x4110, 0x1c3c, 0x1c24, 0x1d70, 0x9b4,
            0x1a00, 0x1a14, 0x1d58, 0x1c38, 0x1e24, 0x1e28, 0x1860, 0x4160)
        val saved = IntArray(regs.size) { r.r32(regs[it]) }
        val rf8f = IntArray(2) { rfRead(it, 0x8f) }
        // rtw8822c_dac_bb_setting
        r.bb(0x1d58, 0xff8, 0x1ff)
        r.bb(0x1a00, 0x3, 0x2)
        r.bb(0x1a14, 0x300, 0x3)
        r.w32(0x1d70, 0x7e7e7e7e)
        r.bb(0x180c, 0x3, 0x0)
        r.bb(0x410c, 0x3, 0x0)
        r.w32(0x1b00, 0x00000008); r.w8(0x1bcc, 0x3f)
        r.w32(0x1b00, 0x0000000a); r.w8(0x1bcc, 0x3f)
        r.bb(0x1e24, 1 shl 31, 0x0)
        r.bb(0x1e28, 0xf, 0x3)
        for (path in 0..1) {
            val base = if (path == 0) 0x1800 else 0x4100
            val adck = dacAdc(path, base)
            var left = 0 to 0
            for (i in 0 until 10) {
                dacStep1(path, base, adck.third)
                val (ic, qc) = dacStep2(base)
                left = dacStep3(base, adck.first, adck.second, ic, qc)
                if (left.first < 5 && left.second < 5) break
            }
            // rtw8822c_dac_cal_step4
            r.w32(base + 0x68, 0)
            r.w32(base + 0x10, 0x02d508c4)
            r.bb(base + 0xbc, 0x1, 0x0)
            r.bb(base + 0x30, 1 shl 30, 0x1)
            log("DAC calibration path ${if (path == 0) "A" else "B"}: offset left ${left.first} / ${left.second}")
        }
        r.w32(0x1b00, 0x00000008)
        r.bb(0x4130, 1 shl 30, 0x1)
        r.w8(0x1bcc, 0x0)
        r.w32(0x1b00, 0x0000000a); r.w8(0x1bcc, 0x0)
        for (i in regs.indices) r.w32(regs[i], saved[i])
        for (path in 0..1) rfWrite(path, 0x8f, rf8f[path])
    }

    /** 100 I / Q samples' offsets (rtw8822c_dac_cal_rf_mode). */
    private fun dacSample(): Pair<Int, Int> {
        val iv = IntArray(SAMPLES); val qv = IntArray(SAMPLES)
        var n = 0; var tries = 0
        while (n < SAMPLES && tries++ < 2000) {
            val v = r.r32(0x2dbc) and 0x3fffff
            iv[n] = (v ushr 12) and 0x3ff; qv[n] = v and 0x3ff
            if (inRange(iv[n]) && inRange(qv[n])) n++
        }
        if (n < SAMPLES) throw java.io.IOException("DAC calibration got only $n of $SAMPLES samples")
        // Outliers at either end are replaced while the spread stays wide.
        for (i in 0..100) {
            val wide = spread(iv) > 5 || spread(qv) > 5
            sortSigned(iv); sortSigned(qv)
            if (!wide) break
            for (end in intArrayOf(0, SAMPLES - 1)) {
                val v = r.r32(0x2dbc) and 0x3fffff
                iv[end] = (v ushr 12) and 0x3ff; qv[end] = v and 0x3ff
            }
        }
        return offset(iv) to offset(qv)
    }

    /** rtw8822c_dac_cal_adc: the ADC's own offset. Returns it (I, Q) and the value written for it. */
    private fun dacAdc(path: Int, base: Int): Triple<Int, Int, Int> {
        val sel = if (path == 0) 0xa0000 else 0x80000
        var adcI = 0; var adcQ = 0; var written = 0
        r.bb(base + 0x30, 1 shl 30, 0x0)
        if (path == 1) r.w32(base + 0x30, 0x30db8041)
        r.w32(base + 0x60, 0xf0040ff0.toInt())
        r.w32(base + 0x0c, 0xdff00220.toInt())
        r.w32(base + 0x10, 0x02dd08c4)
        r.w32(base + 0x0c, 0x10000260)
        rfWrite(0, 0x0, 0x10000)
        rfWrite(1, 0x0, 0x10000)
        for (i in 0 until 10) {
            r.w32(0x1c3c, sel + 0x8003)
            r.w32(0x1c24, 0x00010002)
            var (ic, qc) = dacSample()
            if (ic != 0) { ic = 0x400 - ic; adcI = ic }
            if (qc != 0) { qc = 0x400 - qc; adcQ = qc }
            written = (ic and 0x3ff) or ((qc and 0x3ff) shl 10)
            r.w32(base + 0x68, written)
            r.w32(0x1c3c, sel + 0x8103)
            val (ri, rq) = dacSample()
            if (magnitude(ri) < 5 && magnitude(rq) < 5) break
        }
        r.w32(0x1c3c, 0x00000003)
        r.w32(base + 0x0c, 0x10000260)
        r.w32(base + 0x10, 0x02d508c4)
        rfSet(path, 0x8f, 1 shl 13, 0x1) // releases the pull-low switch on the IQ path
        return Triple(adcI, adcQ, written)
    }

    private fun writes(base: Int, vararg pairs: Long) {
        for (i in pairs.indices step 2) r.w32(base + pairs[i].toInt(), pairs[i + 1].toInt())
    }

    private fun waitFor(a: Int, mask: Int, v: Int, what: String) {
        val s = Integer.numberOfTrailingZeros(mask)
        for (i in 0 until 50) if ((r.r32(a) and mask) ushr s == v) return
        log("DAC calibration: $what not confirmed (0x%04x = 0x%08x), continuing".format(a, r.r32(a)))
    }

    private fun readBase(base: Int) = if (base == 0x1800) 0x2800 else 0x4500

    private fun dacStep1(path: Int, base: Int, adck: Int) {
        writes(base, 0x68, adck.toLong(), 0x0c, 0xdff00220)
        if (path == 0) { r.w32(base + 0x60, 0xf0040ff0.toInt()); r.w32(0x1c38, -1) }
        r.w32(base + 0x10, 0x02d508c5)
        r.w32(0x9b4, 0xdb66db00.toInt())
        writes(base, 0xb0, 0x0a11fb88, 0xbc, 0x0008ff81, 0xc0, 0x0003d208, 0xcc, 0x0a11fb88,
            0xd8, 0x0008ff81, 0xdc, 0x0003d208, 0xb8, 0x60000000)
        nap(2); r.w32(base + 0xbc, 0x000aff8d); nap(2)
        writes(base, 0xb0, 0x0a11fb89, 0xcc, 0x0a11fb89)
        nap(1); writes(base, 0xb8, 0x62000000, 0xd4, 0x62000000); nap(20)
        waitFor(readBase(base) + 0x08, 0x7fff80, 0xffff, "ready I")
        waitFor(readBase(base) + 0x34, 0x7fff80, 0xffff, "ready Q")
        r.w32(base + 0xb8, 0x02000000)
        nap(1); r.w32(base + 0xbc, 0x0008ff87)
        r.w32(0x9b4, 0xdb6db600.toInt())
        writes(base, 0x10, 0x02d508c5, 0xbc, 0x0008ff87, 0x60, 0xf0000000)
    }

    private fun dacStep2(base: Int): Pair<Int, Int> {
        r.bb(base + 0xbc, 0xf0000000.toInt(), 0x0)
        r.bb(base + 0xc0, 0xf, 0x8)
        r.bb(base + 0xd8, 0xf0000000.toInt(), 0x0)
        r.bb(base + 0xdc, 0xf, 0x8)
        r.w32(0x1b00, 0x00000008); r.w8(0x1bcc, 0x3f)
        writes(base, 0x0c, 0xdff00220, 0x10, 0x02d508c5)
        r.w32(0x1c3c, 0x00088103)
        val (i, q) = dacSample()
        return vector(i) to vector(q)
    }

    /** Writes the correction, then measures what offset is left (returned as magnitudes). */
    private fun dacStep3(base: Int, adcI: Int, adcQ: Int, ic: Int, qc: Int): Pair<Int, Int> {
        writes(base, 0x0c, 0xdff00220, 0x10, 0x02d508c5)
        r.w32(0x9b4, 0xdb66db00.toInt())
        writes(base, 0xb0, 0x0a11fb88, 0xbc, 0xc008ff81, 0xc0, 0x0003d208)
        r.bb(base + 0xbc, 0xf0000000.toInt(), ic and 0xf)
        r.bb(base + 0xc0, 0xf, (ic and 0xf0) shr 4)
        writes(base, 0xcc, 0x0a11fb88, 0xd8, 0xe008ff81, 0xdc, 0x0003d208)
        r.bb(base + 0xd8, 0xf0000000.toInt(), qc and 0xf)
        r.bb(base + 0xdc, 0xf, (qc and 0xf0) shr 4)
        r.w32(base + 0xb8, 0x60000000)
        nap(2); r.bb(base + 0xbc, 0xe, 0x6); nap(2)
        writes(base, 0xb0, 0x0a11fb89, 0xcc, 0x0a11fb89)
        nap(1); writes(base, 0xb8, 0x62000000, 0xd4, 0x62000000); nap(20)
        waitFor(readBase(base) + 0x24, 0x07f80000, ic, "vector I")
        waitFor(readBase(base) + 0x50, 0x07f80000, qc, "vector Q")
        r.w32(base + 0xb8, 0x02000000)
        nap(1); r.bb(base + 0xbc, 0xe, 0x3)
        r.w32(0x9b4, 0xdb6db600.toInt())
        r.w32(base + 0x68, ((adcI + 0x10) and 0x3ff) or (((adcQ + 0x10) and 0x3ff) shl 10))
        writes(base, 0x10, 0x02d508c5, 0x60, 0xf0000000)
        val (i, q) = dacSample()
        return magnitude((i - 0x10) and 0x3ff) to magnitude((q - 0x10) and 0x3ff)
    }

    /** rtw8822c_rf_x2_check */
    private fun x2Check() {
        nap(1)
        if (rfRead(0, 0xb8) and (1 shl 15) == 0) return
        rfWrite(0, 0xb8, 0xC4440); rfWrite(0, 0xba, 0x6840D); rfWrite(0, 0xb8, 0x80440)
        nap(1)
    }

    /** rtw8822c_set_channel at 20 MHz: baseband, MAC, radio. */
    fun setChannel(ch: Int) {
        if (ch <= 14) {
            r.bb(0x1a14, 0x300, 0)
            r.bb(0x1a9c, 1 shl 20, 1)
            r.bb(0x0454, 1 shl 7, 0)
            r.bb(0x1a80, 1 shl 18, 0)
            r.bb(0x1c80, 0x3F000000, 0xF)
            for (a in intArrayOf(0x18ac, 0x41ac)) { r.bb(a, 0xF000, 0x5); r.bb(a, 0x1F0, 0x6) }
            r.bb(0x0c30, 0xfff, if (ch >= 13) 0x969 else if (ch >= 11) 0x96a else 0x9aa)
            val f = if (ch == 14) CCK_FILTER_14 else CCK_FILTER
            r.bb(0x1a20, 0xffff0000.toInt(), f[0]); r.w32(0x1a24, f[1]); r.bb(0x1a28, 0xffff, f[2])
            r.bb(0x1a98, 0xffff0000.toInt(), f[3]); r.bb(0x1a9c, 0xffff, f[4])
            r.w32(0x1aa0, f[5]); r.w32(0x1aac, f[6]); r.w32(0x1ab0, f[7])
            r.bb(0x0808, 0x70, if (ch == 13) 0x3 else 0x1)
        } else {
            r.bb(0x1a80, 1 shl 18, 1)
            r.bb(0x0454, 1 shl 7, 1)
            r.bb(0x1a14, 0x300, 0x3)
            r.bb(0x1a9c, 1 shl 20, 0)
            r.bb(0x1c80, 0x3F000000, 0x22)
            r.bb(0x0808, 0x70, 0x3)
            for (a in intArrayOf(0x18ac, 0x41ac)) r.bb(a, 0x1F0, if (ch <= 64) 0x1 else if (ch <= 144) 0x2 else 0x3)
            r.bb(0x0c30, 0xfff, scoTracking(ch))
        }
        // 20 MHz
        r.bb(0x0810, 0x3ff0, 0x19B)
        r.bb(0x09b0, 0xf, 0x0)
        r.bb(0x09b0, 0xffc0, 0x0)
        r.bb(0x09b4, 0x700, 0x7)
        r.bb(0x09b4, 0x700000, 0x6)
        r.bb(0x1abc, 1 shl 30, 0x0)
        r.bb(0x088c, 0xf000, 0x1)
        r.bb(0x0cbc, 1 shl 21, 0x0)
        r.w32(0x0668, r.r32(0x0668) and 0x180.inv()) // rtw_set_channel_mac: 20 MHz
        // rtw8822c_set_channel_rf
        val rf18 = rf18For(rfRead(0, 0x18), ch)
        r.bb(0x1c90, 1 shl 8, 0x0) // 3-wire held in reset while the radio is written
        for (path in 0..1) {
            rfSet(path, 0xee, 0x04, 0x01)
            rfSet(path, 0x33, 0x1f, 0x12)
            rfWrite(path, 0x3f, 0x18)
            rfSet(path, 0xee, 0x04, 0x00)
        }
        rfWrite(0, 0x18, rf18)
        rfWrite(1, 0x18, rf18)
        r.bb(0x1c90, 1 shl 8, 0x1)
        r.bb(0x1830, 1 shl 29, 0x1)
        r.bb(0x4130, 1 shl 29, 0x1)
        toggleIgi()
    }

    /** rtw8822c_false_alarm_statistics: the count since the last call, then the counters start over. */
    fun falseAlarms(): Int {
        val cck = if (r.r32(0x1c3c) and 0x2 != 0) r.r16(0x1a5c) else 0
        fun lo(v: Int) = v and 0xffff
        fun hi(v: Int) = v ushr 16
        val c2 = r.r32(0x2d08); val c4 = r.r32(0x2d10); val c5 = r.r32(0x2d20)
        val ofdm = hi(r.r32(0x2d04)) + lo(c2) + hi(c2) + lo(r.r32(0x2d0c)) + lo(c4) + hi(c4) + lo(c5) + hi(c5)
        for (mask in intArrayOf(0xC000, 0x3000)) { r.bb(0x1a2c, mask, 0); r.bb(0x1a2c, mask, 2) }
        r.bb(0x1d2c, 1 shl 31, 0)
        r.bb(0x1eb4, 1 shl 25, 1); r.bb(0x1eb4, 1 shl 25, 0)
        r.bb(0x1d2c, 1 shl 31, 1)
        return ofdm + cck
    }

    companion object {
        const val CHIP_ID = 0x13
        /** log_efuse_size, and phy_efuse_size less ptct_efuse_size. */
        const val EFUSE_MAP = 768
        const val EFUSE_END = 512 - 124
        private const val SAMPLES = 100
        /** 0x1a20 upper half, 0x1a24, 0x1a28 lower half, 0x1a98 upper, 0x1a9c lower, 0x1aa0, 0x1aac, 0x1ab0. */
        private val CCK_FILTER = intArrayOf(0x5284, 0x3e18fec8, 0x0a88, 0xacc4, 0xc8b2, 0x00faf0de, 0x00122344, 0x0fffffff)
        private val CCK_FILTER_14 = intArrayOf(0x3da0, 0x4962c931, 0x6aa3, 0xaa7b, 0xf3d7, 0x00000000, 0xff012455.toInt(), 0x0000ffff)

        private const val PW = Rtl8822bTables.PW
        private const val PP = Rtl8822bTables.PP

        /** card_enable_flow_8822c, USB and all-interface rows: {offset, command, mask, value}. */
        val PWR_ON = arrayOf(
            intArrayOf(0x002E, PW, 0x04, 0x04), intArrayOf(0x002D, PW, 0x01, 0),
            intArrayOf(0x007F, PW, 0x80, 0), intArrayOf(0x004A, PW, 0x01, 0),
            intArrayOf(0x0005, PW, 0x98, 0), intArrayOf(0x0000, PW, 0x20, 0),
            intArrayOf(0x0005, PW, 0x1C, 0), intArrayOf(0x0006, PP, 0x02, 0x02),
            intArrayOf(0xFF1A, PW, 0xFF, 0), intArrayOf(0x002E, PW, 0x08, 0),
            intArrayOf(0x0006, PW, 0x01, 0x01), intArrayOf(0x0005, PW, 0x18, 0),
            intArrayOf(0x1018, PW, 0x04, 0x04), intArrayOf(0x0005, PW, 0x01, 0x01),
            intArrayOf(0x0005, PP, 0x01, 0), intArrayOf(0x001F, PW, 0xC0, 0x80),
            intArrayOf(0x00EF, PW, 0xC0, 0x80), intArrayOf(0x1045, PW, 0x10, 0x10),
            intArrayOf(0x0010, PW, 0x04, 0x04), intArrayOf(0x1064, PW, 0x02, 0x02)
        )

        /** card_disable_flow_8822c. */
        val PWR_OFF = arrayOf(
            intArrayOf(0x0093, PW, 0x08, 0), intArrayOf(0x001F, PW, 0xFF, 0),
            intArrayOf(0x00EF, PW, 0xFF, 0), intArrayOf(0x1045, PW, 0x10, 0),
            intArrayOf(0xFF1A, PW, 0xFF, 0x30), intArrayOf(0x0049, PW, 0x02, 0),
            intArrayOf(0x0006, PW, 0x01, 0x01), intArrayOf(0x0002, PW, 0x02, 0),
            intArrayOf(0x0005, PW, 0x02, 0x02), intArrayOf(0x0005, PP, 0x02, 0),
            intArrayOf(0x0000, PW, 0x20, 0x20), intArrayOf(0x0007, PW, 0xFF, 0),
            intArrayOf(0x0067, PW, 0x20, 0), intArrayOf(0x004A, PW, 0x01, 0),
            intArrayOf(0x0081, PW, 0xC0, 0), intArrayOf(0x0090, PW, 0x02, 0),
            intArrayOf(0x0005, PW, 0x18, 0x08)
        )

        /** Transmit pages kept for the high, low, normal and extra queues (page_table_8822c). */
        fun queuePages(bulkOuts: Int): IntArray = when {
            bulkOuts <= 2 -> intArrayOf(64, 0, 64, 0)
            bulkOuts == 3 -> intArrayOf(64, 64, 64, 0)
            else -> intArrayOf(64, 64, 64, 64)
        }

        /** RF 0x18 for a 20 MHz channel (rtw8822c_set_channel_rf). */
        fun rf18For(cur: Int, ch: Int): Int {
            var v = cur and ((1 shl 16) or (1 shl 9) or (1 shl 8) or 0xff or (3 shl 17) or (3 shl 12)).inv()
            if (ch > 14) v = v or (1 shl 16) or (1 shl 8)
            v = v or (ch and 0xff)
            if (ch in 100..144) v = v or (1 shl 17) else if (ch >= 149) v = v or (1 shl 18)
            return v or (3 shl 12)
        }

        /** 0xc30 per 5 GHz channel (rtw8822c_set_channel_bb). */
        fun scoTracking(ch: Int) = when {
            ch <= 51 -> 0x494
            ch <= 55 -> 0x493
            ch <= 111 -> 0x453
            ch <= 119 -> 0x452
            ch <= 172 -> 0x412
            else -> 0x411
        }

        // --- DAC calibration arithmetic: 10-bit two's complement samples ---
        fun signed(v: Int) = if (v >= 0x200) v - 0x400 else v
        fun magnitude(v: Int) = Math.abs(signed(v))
        fun inRange(v: Int) = magnitude(v) <= 0x64
        fun spread(v: IntArray) = v.maxOf { signed(it) } - v.minOf { signed(it) }
        fun sortSigned(v: IntArray) = v.map { signed(it) }.sorted().forEachIndexed { i, s -> v[i] = s and 0x3ff }
        /** Mean of sorted samples without the ten at each end (rtw8822c_dac_iq_offset). */
        fun offset(v: IntArray) = ((10 until v.size - 10).sumOf { signed(v[it]) } / (v.size - 20)) and 0x3ff
        /** The correction to try for a measured offset (rtw8822c_dac_cal_step2). */
        fun vector(measured: Int): Int {
            val c = if (measured != 0) 0x400 - measured else 0
            return if (c < 0x300) c * 2 * 6 / 5 + 0x80 else 0x7f - (0x400 - c) * 2 * 6 / 5
        }

        /**
         * Signal per antenna in dBm from the PHY status report at [at] (query_phy_status_page0 / _page1); CCK reports are
         * corrected by how far the amplifier step is outside [lower]..[upper]. Null for an unknown page.
         */
        fun rxPower(b: ByteArray, at: Int, lower: Int, upper: Int): IntArray? {
            fun byte(i: Int) = b[at + i].toInt() and 0xff
            fun dbm(raw: Int) = (raw - 110).takeIf { raw != 0 && it in -109..0 } ?: Rtl8822buMonitor.NO_SIGNAL
            fun cck(pwr: Int, gain: Int) = if (pwr == 0) Rtl8822buMonitor.NO_SIGNAL else
                dbm(pwr + if (gain < lower) (lower - gain) * 2 else if (gain > upper) -(gain - upper) * 2 else 0)
            return when (byte(0) and 0x0f) {
                0 -> intArrayOf(cck(byte(1), byte(2) and 0x3f), cck(byte(16), byte(19) and 0x3f))
                1 -> intArrayOf(dbm(byte(1)), dbm(byte(2)))
                else -> null
            }
        }
    }
}
