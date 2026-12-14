package com.rfsentinel.app.usb

import android.content.Context
import java.io.IOException

/**
 * Firmware and radio tables for [Rtl8852auMonitor] (Realtek RTL8852A: RTL8852AU / RTL8832AU), ported from the
 * Linux rtw89 driver (drivers/net/wireless/realtek/rtw89, GPL-2.0 OR BSD-3-Clause): the multi-firmware file
 * (fw.c rtw89_mfw_recognize + rtw89_fw_hdr_parser_v0), the conditional register tables (phy.c
 * rtw89_phy_sel_headline + rtw89_phy_init_reg) and the USB power sequences (rtw8852a.c rtw8852a_pwron/pwroff).
 */
object Rtl8852aTables {

    const val FW_NAME = "rtw8852a_fw-1.bin"

    class Data(val fwFile: ByteArray, val bb: IntArray, val radioA: IntArray, val radioB: IntArray, val nctl: IntArray)

    fun load(ctx: Context): Data {
        fun words(n: String) = Rtl8822bTables.parseTable(Firmware.read(ctx, "rtl8852a_$n.txt").decodeToString(), "rtl8852a_$n.txt")
        return Data(Firmware.read(ctx, FW_NAME), words("bb"), words("radioa"), words("radiob"), words("nctl"))
    }

    fun le32(b: ByteArray, i: Int) = Rtl8822bTables.le32(b, i)

    // --- Firmware (rtw89_mfw_hdr: sig 0xff, fw_nr, 16 B info per image: cv, type, mp, rsvd, shift, size) ---

    /** RTW89_FW_NORMAL. */
    private const val FW_NORMAL = 1
    /** FWDL_SECTION_CHKSUM_LEN. */
    private const val SECTION_CHKSUM_LEN = 8

    /** One firmware image: the chip cut it is for, its header and its sections as (offset, length) in the file. */
    class Fw(val cv: Int, val header: ByteArray, val sections: List<IntArray>, val version: String)

    /** The normal (not MP) image for the closest cut at or below [cv], as rtw89_mfw_recognize picks it. */
    fun selectFw(b: ByteArray, cv: Int): Fw {
        if (b.size < 16 || (b[0].toInt() and 0xff) != 0xff) throw IOException("$FW_NAME is damaged (not a multi-firmware file)")
        val nr = b[1].toInt() and 0xff
        var pick = -1; var pickCv = -1
        for (i in 0 until nr) {
            val o = 16 + i * 16
            if (o + 16 > b.size) throw IOException("$FW_NAME is damaged")
            val fcv = b[o].toInt() and 0xff; val type = b[o + 1].toInt() and 0xff; val mp = b[o + 2].toInt() and 0xff
            if (type != FW_NORMAL || mp != 0 || fcv > cv) continue
            if (pick < 0 || pickCv < fcv) { pick = i; pickCv = fcv }
        }
        if (pick < 0) throw IOException("$FW_NAME has no firmware for chip cut $cv")
        val o = 16 + pick * 16
        val shift = le32(b, o + 4); val size = le32(b, o + 8)
        if (shift < 0 || size < 32 || shift.toLong() + size > b.size) throw IOException("$FW_NAME is damaged")
        return parseFw(b, shift, size, pickCv)
    }

    /** rtw89_fw_hdr_parser_v0: 32 B header + 16 B per section, then the sections back to back. */
    internal fun parseFw(b: ByteArray, at: Int, size: Int, cv: Int): Fw {
        val w1 = le32(b, at + 4); val w3 = le32(b, at + 12); val w6 = le32(b, at + 24); val w7 = le32(b, at + 28)
        if ((w3 ushr 24) and 0xff != 0) throw IOException("unsupported RTL8852A firmware header v${(w3 ushr 24) and 0xff}")
        if ((w7 ushr 16) and 1 != 0) throw IOException("unsupported RTL8852A firmware (dynamic header)")
        val secs = (w6 ushr 8) and 0xff
        val hdrLen = 32 + secs * 16
        if (secs == 0 || secs > 10 || hdrLen > size) throw IOException("$FW_NAME is damaged (sections)")
        var bin = at + hdrLen
        val list = ArrayList<IntArray>()
        for (s in 0 until secs) {
            val h = at + 32 + s * 16
            val s1 = le32(b, h + 4)
            var len = s1 and 0xffffff
            if ((s1 ushr 28) and 1 != 0) len += SECTION_CHKSUM_LEN
            // A security section with signatures (MSSC) needs the secure-boot key handling the 8852A never uses.
            if ((s1 ushr 24) and 0xf == 9 && le32(b, h + 8) != 0) throw IOException("unsupported RTL8852A firmware (signed)")
            list += intArrayOf(bin, len)
            bin += len
        }
        if (bin != at + size) throw IOException("$FW_NAME is damaged (size)")
        val version = "${w1 and 0xff}.${(w1 ushr 8) and 0xff}.${(w1 ushr 16) and 0xff}.${(w1 ushr 24) and 0xff}"
        return Fw(cv, b.copyOfRange(at, at + hdrLen), list, version)
    }

    // --- Conditional tables (rtw89_phy_init_reg) ---

    /**
     * Index of the headline that applies to [rfe] and [cv] (rtw89_phy_sel_headline): exact match, then
     * the RFE with any cut, then the RFE's highest cut, then any RFE's highest cut. -1 if none; 0 without headlines.
     */
    fun selectHeadline(t: IntArray, rfe: Int, cv: Int): Int {
        val n = headlines(t)
        if (n == 0) return 0
        fun target(i: Int) = t[2 * i] and 0x0fffffff
        for (c in intArrayOf((rfe shl 16) or cv, (rfe shl 16) or 0xff))
            for (i in 0 until n) if (target(i) == c) return i
        for (r in intArrayOf(rfe, 0xff)) {
            var best = -1; var max = 0
            for (i in 0 until n) {
                val tr = (t[2 * i] ushr 16) and 0xff; val tc = t[2 * i] and 0xff
                if (tr == r && tc >= max) { max = tc; best = i }
            }
            if (best >= 0) return best
        }
        return -1
    }

    /** How many leading rows are headlines (address bits 31:28 = 0xf). */
    fun headlines(t: IntArray): Int {
        var n = 0
        while (2 * n < t.size && (t[2 * n] ushr 28) == 0xf) n++
        return n
    }

    /**
     * Calls [config] with every (address, value) row of [t] that applies to [rfe] and [cv]. Returns false when
     * the table has no branch for this board (Linux then skips the whole table) or a branch was missing (Linux stops there).
     */
    inline fun walk(t: IntArray, rfe: Int, cv: Int, config: (Int, Int) -> Unit): Boolean {
        val head = selectHeadline(t, rfe, cv)
        if (head < 0) return false
        val n = headlines(t)
        val cfgTarget = if (n == 0) 0 else t[2 * head] and 0x0fffffff
        var matched = true; var found = false; var target = 0
        var i = n
        while (2 * i + 1 < t.size) {
            val addr = t[2 * i]; val data = t[2 * i + 1]
            when (addr ushr 28) {
                0x8, 0x9 -> target = addr and 0x0fffffff // IF, ELIF
                0xa -> { matched = false; if (!found) return false } // ELSE
                0xb -> { matched = true; found = false } // END
                0x4 -> if (found) matched = false else { matched = target == cfgTarget; found = matched } // CHECK
                else -> if (matched) config(addr, data)
            }
            i++
        }
        return true
    }

    // --- USB power sequences (rtw8852a_pwron / rtw8852a_pwroff, rows for USB): {command, address, cut mask, mask, value} ---
    const val PW = 0; const val PP = 1; const val PD = 2

    val PWR_ON = arrayOf(
        intArrayOf(PW, 0x0005, 0xff, 0x18, 0x00), intArrayOf(PW, 0x0005, 0xff, 0x80, 0x00),
        intArrayOf(PW, 0x0005, 0xff, 0x04, 0x00), intArrayOf(PP, 0x0006, 0xff, 0x02, 0x02),
        intArrayOf(PW, 0x0006, 0xff, 0x01, 0x01), intArrayOf(PW, 0x0005, 0xff, 0x01, 0x01),
        intArrayOf(PP, 0x0005, 0xff, 0x01, 0x00), intArrayOf(PW, 0x106d, 0x06, 0x40, 0x00),
        intArrayOf(PW, 0x0088, 0xff, 0x01, 0x01), intArrayOf(PW, 0x0088, 0xff, 0x01, 0x00),
        intArrayOf(PW, 0x0088, 0xff, 0x01, 0x01), intArrayOf(PW, 0x0088, 0xff, 0x01, 0x00),
        intArrayOf(PW, 0x0088, 0xff, 0x01, 0x01), intArrayOf(PW, 0x0083, 0xff, 0x40, 0x00),
        intArrayOf(PW, 0x0080, 0xff, 0x20, 0x20), intArrayOf(PW, 0x0024, 0xff, 0x1f, 0x00),
        intArrayOf(PW, 0x02a0, 0xff, 0x02, 0x02), intArrayOf(PW, 0x02a2, 0xff, 0xe0, 0x00),
        intArrayOf(PW, 0x02a0, 0x01, 0xc0, 0x00)
    )

    val PWR_OFF = arrayOf(
        intArrayOf(PW, 0x02f0, 0xff, 0xff, 0x00), intArrayOf(PW, 0x02f1, 0xff, 0xff, 0x00),
        intArrayOf(PW, 0x0006, 0xff, 0x01, 0x01), intArrayOf(PW, 0x0002, 0xff, 0x03, 0x00),
        intArrayOf(PW, 0x0082, 0xff, 0x03, 0x00), intArrayOf(PW, 0x106d, 0x06, 0x40, 0x40),
        intArrayOf(PW, 0x0005, 0xff, 0x02, 0x02), intArrayOf(PP, 0x0005, 0xff, 0x02, 0x00),
        intArrayOf(PW, 0x0007, 0xff, 0x10, 0x00), intArrayOf(PW, 0x0005, 0x7c, 0x18, 0x08)
    )

    // --- Efuse (efuse.c rtw89_dump_logical_efuse_map, rtw8852a_efuse layout) ---

    const val EFUSE_PHYSICAL_SIZE = 1216
    const val EFUSE_LOGICAL_SIZE = 1536
    private const val EFUSE_SEC_CTRL_SIZE = 4
    /** rtw8852a_efuse.rfe_type: the board's front-end type, which picks the radio table branch. */
    const val EFUSE_RFE_TYPE = 0x2de

    /**
     * Builds the logical efuse map from physical bytes read on demand by [phy] (2-byte block headers, then the
     * words the header's enable bits name). Stops at the first empty header, as Linux does.
     */
    fun logicalEfuse(phy: (Int) -> Int): ByteArray {
        val log = ByteArray(EFUSE_LOGICAL_SIZE) { 0xff.toByte() }
        var p = EFUSE_SEC_CTRL_SIZE
        val end = EFUSE_PHYSICAL_SIZE - EFUSE_SEC_CTRL_SIZE
        while (p < end) {
            val h1 = phy(p); val h2 = phy(p + 1)
            if (h1 == 0xff || h2 == 0xff) break
            val blk = ((h2 and 0xf0) ushr 4) or ((h1 and 0x0f) shl 4)
            val wordEn = h2 and 0xf
            p += 2
            for (i in 0 until 4) {
                if (wordEn and (1 shl i) != 0) continue
                val l = (blk shl 3) + (i shl 1)
                if (p + 1 > end - 1 || l + 2 > EFUSE_LOGICAL_SIZE) throw IOException("efuse map is damaged")
                log[l] = phy(p).toByte(); log[l + 1] = phy(p + 1).toByte()
                p += 2
            }
        }
        return log
    }
}
