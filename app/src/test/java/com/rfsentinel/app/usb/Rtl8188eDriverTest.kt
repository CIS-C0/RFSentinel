package com.rfsentinel.app.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** RTL8188EU / RTL8188FU / RTL8192EU: USB IDs, tables, receive parsing and the bring-up's register writes; no adapter involved. */
class Rtl8188eDriverTest {

    private val drivers = mapOf(
        Rtl8188Chip.RTL8188EU to UsbWifi.Driver.RTL8188EU,
        Rtl8188Chip.RTL8188FU to UsbWifi.Driver.RTL8188FU,
        Rtl8188Chip.RTL8192EU to UsbWifi.Driver.RTL8192EU
    )
    private val chips = drivers.keys

    /** Registers as bytes, with the chip's answers the bring-up waits for: power, page list, efuse, firmware, radio registers. */
    private class FakeRegs(private val chip: Rtl8188Chip) : JaguarRegs {
        val mem = HashMap<Int, Int>()
        val written = ArrayList<Pair<Int, Int>>()
        val radio = Array(2) { HashMap<Int, Int>() }
        private val asked = IntArray(2) // radio register being read
        private fun get(a: Int, n: Int) = (0 until n).fold(0) { v, i -> v or ((mem[a + i] ?: 0) shl (8 * i)) }
        private fun put(a: Int, v: Int, n: Int) {
            written += a to v
            // A radio read is taken on the rising read edge (0x824 bit 31).
            for (p in 0 until chip.paths) if (a == 0x824 + 8 * p && v < 0 && (p > 0 || get(a, 4) >= 0)) asked[p] = (v ushr 23) and 0xff
            for (i in 0 until n) mem[a + i] = (v ushr (8 * i)) and 0xff
            mem[0x05] = (mem[0x05] ?: 0) and 0x01.inv()         // MAC powered on
            mem[0x06] = (mem[0x06] ?: 0) or 0x02                // supply ready
            mem[0x1e3] = 0; mem[0x226] = 0                      // page list written
            mem[0x33] = 0x80; mem[0x30] = 0xff                  // efuse byte ready: blank
            if ((mem[0x80] ?: 0) and 0x02 != 0) mem[0x80] = mem[0x80]!! or 0x40 // firmware started
            for (p in 0 until chip.paths) if (a == 0x840 + 4 * p) radio[p][(v ushr 20) and 0xff] = v and 0xfffff
        }
        override fun r8(a: Int) = get(a, 1)
        override fun r16(a: Int) = get(a, 2)
        override fun r32(a: Int): Int {
            for (p in 0 until chip.paths) if (a == 0x8a0 + 4 * p || a == 0x8b8 + 4 * p) return radio[p][asked[p]] ?: 0
            return get(a, 4)
        }
        override fun w8(a: Int, v: Int) = put(a, v, 1)
        override fun w16(a: Int, v: Int) = put(a, v, 2)
        override fun w32(a: Int, v: Int) = put(a, v, 4)
    }

    private fun words(chip: Rtl8188Chip, name: String) =
        Rtl8822bTables.parseTable(File("src/main/assets/usbwifi/${chip.tables}_$name.txt").readText(), name)
    private fun tables(chip: Rtl8188Chip) = Rtl8188eRadio.Tables(File("src/full/assets/usbwifi/${chip.firmware}").readBytes(),
        words(chip, "mac"), words(chip, "phy_reg"), words(chip, "agc_tab"), List(chip.paths) { words(chip, if (it == 0) "radioa" else "radiob") })

    @Test
    fun usbIdsAndFirmware() {
        assertEquals(UsbWifi.Driver.RTL8188EU, UsbWifi.chipOf(0x2357, 0x010c)?.driver) // TL-WN722N v2 / v3
        assertEquals(UsbWifi.Driver.RTL8188FU, UsbWifi.chipOf(0x0bda, 0xf179)?.driver)
        assertEquals(UsbWifi.Driver.RTL8192EU, UsbWifi.chipOf(0x2357, 0x0109)?.driver) // TL-WN823N v2 / v3
        for ((chip, driver) in drivers) assertEquals(driver.name, chip.name) // how a driver picks its chip
        for ((chip, driver) in drivers) assertEquals(chip.firmware, Firmware.needed(driver).single().name)
    }

    @Test
    fun tablesAreWhole() {
        for (chip in chips) {
            val t = tables(chip)
            assertTrue((t.mac.indices step 2).all { t.mac[it] in 0..0xffff && t.mac[it + 1] in 0..0xff })
            assertTrue((t.phyReg.indices step 2).all { t.phyReg[it] in 0x800..0xfff })
            assertTrue((t.agcTab.indices step 2).all { t.agcTab[it] == 0xc78 })
            for (r in t.radio) assertTrue((r.indices step 2).all { r[it] in 0..0xff || r[it] == 0xffe })
            assertTrue(t.radio.all { r -> (r.indices step 2).any { r[it] == 0x18 } })
        }
        assertEquals(91 * 2, tables(Rtl8188Chip.RTL8188EU).mac.size); assertEquals(192 * 2, tables(Rtl8188Chip.RTL8188EU).phyReg.size)
        assertEquals(101 * 2, tables(Rtl8188Chip.RTL8188FU).mac.size); assertEquals(207 * 2, tables(Rtl8188Chip.RTL8188FU).phyReg.size)
        assertEquals(102 * 2, tables(Rtl8188Chip.RTL8192EU).mac.size); assertEquals(208 * 2, tables(Rtl8188Chip.RTL8192EU).phyReg.size)
    }

    @Test
    fun bringUpListensAndNeverTransmits() {
        for (chip in chips) {
            val regs = FakeRegs(chip)
            val sent = java.io.ByteArrayOutputStream()
            var last = 0
            val t = tables(chip)
            val radio = Rtl8188eRadio(chip, regs, { a, b -> assertTrue(a in 0x1000 until 0x2000); assertTrue(a + b.size <= 0x2000); last = a; sent.write(b) }, t, 3, true) {}
            radio.readCrystal()
            radio.bringUp { }
            assertTrue("whole firmware, without its header", sent.toByteArray().contentEquals(t.firmware.copyOfRange(32, t.firmware.size)))
            assertTrue(last > 0)
            assertEquals("${chip.label}: receiver on, transmitter off", 0x80, regs.r16(0x100) and 0xc0)
            assertTrue("${chip.label}: transmitter never on", regs.written.none { (a, v) -> a == 0x100 && v and 0x40 != 0 })
            assertEquals("${chip.label}: transmit queues paused", 0xff, regs.r8(0x522))
            assertEquals("${chip.label}: filter kept after the MAC table", 0x7000680f, regs.r32(0x608))
            assertEquals(0xffff, regs.r16(0x6a0)); assertEquals(0, regs.r16(0x6a2)); assertEquals(0xffff, regs.r16(0x6a4))
            for (ch in 1..13) {
                radio.tune(ch)
                for (p in 0 until chip.paths) {
                    assertEquals("${chip.label} ch $ch", ch, regs.radio[p][0x18]!! and 0x3ff)
                    assertEquals("20 MHz", 0x0c00, regs.radio[p][0x18]!! and 0x0c00)
                }
                assertEquals(0, regs.r32(0x800) and 1)
            }
        }
    }

    private fun le(v: Int) = ByteArray(4) { (v ushr (8 * it)).toByte() }

    /** One received frame as the chip lays it out: 24-byte descriptor, 32-byte signal report, frame. */
    private fun packet(len: Int, count: Int = 1, rate: Int = 4, sq: Int = 0, agc: Int = 0, flags: Int = 0, real: Int = len, d2: Int = 0, d3: Int = 0): ByteArray {
        val phy = ByteArray(32).also { it[4] = sq.toByte(); it[5] = agc.toByte() }
        return le(len or (4 shl 16) or 0x04000000 or flags) + le(0) + le((count shl 16) or d2) + le(rate or d3) + le(0) + le(0) + phy + ByteArray(real) { 0x55 }
    }

    private fun parse(chip: Rtl8188Chip, b: ByteArray, n: Int = b.size): Triple<List<Triple<Int, Int, Int?>>, Int, Int> {
        val got = ArrayList<Triple<Int, Int, Int?>>(); var crc = 0; var bad = 0
        Rtl8188eMonitor.forEachFrame(chip, b, n, { if (it) crc++ else bad++ }) { s, e, r -> assertTrue(s in 0..e && e <= n); got += Triple(s, e, r) }
        return Triple(got, crc, bad)
    }

    @Test
    fun severalFramesInOneTransfer() {
        for ((chip, unit) in listOf(Rtl8188Chip.RTL8188EU to 128, Rtl8188Chip.RTL8188FU to 8, Rtl8188Chip.RTL8192EU to 8)) {
            val first = packet(101, count = 2, sq = 120)
            val padded = first + ByteArray((unit - first.size % unit) % unit)
            val (got, crc, bad) = parse(chip, padded + packet(40, sq = 100))
            assertEquals(listOf(Triple(56, 157, -50 as Int?), Triple(padded.size + 56, padded.size + 96, -60 as Int?)), got)
            assertEquals(0, crc); assertEquals(0, bad)
        }
    }

    @Test
    fun damagedTransfersStayInBounds() {
        for (chip in chips) {
            assertEquals(Triple(emptyList<Any>(), 0, 1), parse(chip, ByteArray(10)))             // no descriptor
            assertEquals(Triple(emptyList<Any>(), 0, 1), parse(chip, ByteArray(64)))             // empty
            assertEquals(Triple(emptyList<Any>(), 0, 1), parse(chip, packet(1000, real = 200)))  // cut short
            assertEquals(Triple(emptyList<Any>(), 0, 1), parse(chip, packet(0x3fff, real = 200)))
            assertEquals(Triple(emptyList<Any>(), 0, 1), parse(chip, packet(10)))                // shorter than a header
            assertEquals(Triple(emptyList<Any>(), 1, 0), parse(chip, packet(60, flags = 0x4000))) // bad checksum
            assertEquals(1, parse(chip, packet(60, count = 200)).first.size)                     // claims more than it holds
            val whole = packet(60, count = 3)
            for (n in 0..whole.size) parse(chip, whole, n)
        }
        // The firmware's own reports are not frames.
        assertEquals(Triple(emptyList<Any>(), 0, 0), parse(Rtl8188Chip.RTL8188EU, packet(60, d3 = 0x4000)))
        for (chip in listOf(Rtl8188Chip.RTL8188FU, Rtl8188Chip.RTL8192EU))
            assertEquals(Triple(emptyList<Any>(), 0, 0), parse(chip, packet(60, d2 = 0x10000000)))
    }

    @Test
    fun signal() {
        val e = Rtl8188Chip.RTL8188EU; val f = Rtl8188Chip.RTL8188FU
        assertEquals(-60, Rtl8188eMonitor.signal(e, 4, 100, 0))
        assertEquals(-24, Rtl8188eMonitor.signal(e, 0, 0, (2 shl 5) or 20))  // 10 + 6 - 40
        assertEquals(-58, Rtl8188eMonitor.signal(e, 3, 0, (7 shl 5) or 9))
        assertEquals(-94, Rtl8188eMonitor.signal(e, 0, 0, (7 shl 5) or 28))
        assertEquals(-66, Rtl8188eMonitor.signal(f, 0, 0, (7 shl 5) or 10))
        assertEquals(-100, Rtl8188eMonitor.signal(f, 0, 0, (7 shl 5) or 28))
        assertNull(Rtl8188eMonitor.signal(f, 0, 0, 2 shl 5))
    }
}
