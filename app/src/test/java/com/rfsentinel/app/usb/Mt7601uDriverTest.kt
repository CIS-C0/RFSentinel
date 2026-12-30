package com.rfsentinel.app.usb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

/** MT7601U: USB IDs, firmware image, tables, receive parsing and the bring-up's register writes; no adapter involved. */
class Mt7601uDriverTest {

    /** 32-bit registers, with radio and baseband registers behind their access registers. Nothing is ever busy. */
    private class FakeRegs {
        val mem = HashMap<Int, Int>()
        val written = ArrayList<Pair<Int, Int>>()
        val rf = HashMap<Int, Int>()
        val bbp = HashMap<Int, Int>().also { it[0] = 0x76 }
        val commands = ArrayList<List<Int>>()
        val efuse = HashMap<Int, Int>()

        fun rd(a: Int) = mem[a] ?: 0
        fun wr(a: Int, v: Int) {
            written += a to v
            mem[a] = v
            when (a) {
                0x0500 -> { // bank and register in bits 8 to 16
                    val r = (v ushr 8) and 0x1ff
                    if (v and (1 shl 30) != 0) rf[r] = v and 0xff
                    mem[a] = rf[r] ?: 0
                }
                0x101c -> if (v and (1 shl 17) != 0) {
                    val r = (v ushr 8) and 0xff
                    if (v and (1 shl 16) == 0) bbp[r] = v and 0xff
                    mem[a] = if (r == 159) 0x0c else bbp[r] ?: 0 // 159: receiver calibration done
                }
                0x0024 -> {
                    mem[a] = v and (1 shl 30).inv()
                    val block = (v ushr 16) and 0x3f0
                    for (i in 0 until 4) mem[0x28 + 4 * i] = efuse[block + 4 * i] ?: -1
                }
            }
        }
        fun mcu(id: Int, p: ByteArray) { commands.add(listOf(id) + (p.indices step 4).map { Rtl8822bTables.le32(p, it) }) }
    }

    private fun radio(r: FakeRegs) = Mt7601uRadio(r::rd, r::wr, r::mcu) {}

    @Test
    fun usbIdsAndFirmware() {
        assertEquals(UsbWifi.Driver.MT7601U, UsbWifi.chipOf(0x148f, 0x7601)?.driver)
        assertEquals("shared ID keeps its driver", UsbWifi.Driver.MT7610U, UsbWifi.chipOf(0x148f, 0x760a)?.driver)
        assertEquals(Mt7601uMonitor.FIRMWARE, Firmware.needed(UsbWifi.Driver.MT7601U).single().name)
        val fw = File("src/full/assets/usbwifi/${Mt7601uMonitor.FIRMWARE}").readBytes()
        assertEquals(fw.size - 32 - 64, Mt7601uMonitor.codeLength(fw))
        for (n in intArrayOf(0, 31, 96, fw.size - 1)) assertThrows(IOException::class.java) { Mt7601uMonitor.codeLength(fw.copyOf(n)) }
    }

    @Test
    fun commandsAreFramed() {
        val b = Mt7601uMonitor.command(31, Mt7601uMonitor.words(6, 0x10001))
        assertArrayEquals(byteArrayOf(8, 0, 0xf0.toByte(), 0x51, 6, 0, 0, 0, 1, 0, 1, 0, 0, 0, 0, 0), b)
    }

    @Test
    fun tablesAreWhole() {
        val t = Mt7601uTables
        assertEquals(67 * 2, t.MAC.size); assertEquals(150 * 2, t.BBP.size)
        assertEquals(44 * 2, t.RF0.size); assertEquals(60 * 2, t.RF4.size); assertEquals(59 * 2, t.RF5.size)
        assertTrue((t.MAC.indices step 2).all { t.MAC[it] in 0x200..0x1fff && t.MAC[it] and 3 == 0 })
        for (r in listOf(t.BBP, t.RF0, t.RF4, t.RF5)) assertTrue(r.all { it in 0..0xff })
        for (r in listOf(t.RF0, t.RF4, t.RF5)) assertTrue((r.indices step 2).all { r[it] < 0x40 }) // 6-bit register numbers
        assertEquals(14, t.CHANNELS.size); assertTrue(t.CHANNELS.all { c -> c.size == 4 && c.all { it in 0..0xff } })
        assertTrue(UsbWifi.HOP_24.all { it in 1..14 })
        val mac = (t.MAC.indices step 2).associate { t.MAC[it] to t.MAC[it + 1] }
        assertEquals("auto-responder off", 0, mac[0x1404]!! and 1)
        assertEquals("nothing on before the set-up is done", 0, mac[0x1004])
    }

    @Test
    fun bringUpListensAndNeverAnswers() {
        val r = FakeRegs()
        r.efuse[0x38] = 0x00150000; r.efuse[0x44] = 0xff040002.toInt() // crystal 0x15; amplifier 2, signal offset 4
        val radio = radio(r)
        radio.readEeprom()
        assertEquals(listOf(0x15, 2, 4), listOf(radio.crystal, radio.lna, radio.rssiOffset))
        radio.start(1)
        assertEquals("receiver on", 0x8, r.rd(0x1004) and 0x8)
        assertEquals("monitor filter kept after the MAC table", 0x0001ff13, r.rd(0x1400))
        assertTrue("auto-responder never on", r.written.none { (a, v) -> a == 0x1404 && v and 1 != 0 })
        assertEquals("beacon and timers off", 0, r.rd(0x1114) and 0x00190000)
        assertEquals("crystal trim", 0x15, r.rf[12])
        assertTrue("USB receive on", r.rd(0x0238) and (1 shl 22) != 0)
        assertFalse("no transmitter calibration", r.commands.any { it[0] == 31 && it[1] in listOf(4, 5, 8, 9) })
        for (ch in 1..13) {
            radio.tune(ch)
            assertEquals(Mt7601uTables.CHANNELS[ch - 1].toList(), (17..20).map { r.rf[it] })
            assertEquals("20 MHz", 0, r.bbp[4]!! and 0x18)
            assertEquals(0x35, r.bbp[62])
        }
        radio.off()
        assertEquals(0, r.rd(0x1004)); assertEquals(0x30, r.commands.last()[1])
    }

    @Test
    fun aBlankEepromGivesDefaults() {
        val radio = radio(FakeRegs())
        radio.readEeprom()
        assertEquals(0, radio.crystal); assertEquals(0, radio.lna)
        assertNull(radio.signal(0)); assertNull(radio.signal(255))
        assertTrue(radio.signal(50)!! in -70..-50)
    }

    /** One received frame as the chip lays it out: DMA header, 28-byte receive header, frame (padded after its header when asked), trailer. */
    private fun packet(len: Int, pad: Boolean = false, crc: Boolean = false, claim: Int = len, rssi: Int = 40, fc: Int = 0x80): ByteArray {
        val frame = ByteArray(len) { it.toByte() }.also { if (len > 0) it[0] = fc.toByte() }
        val body = if (pad) frame.copyOf(24) + ByteArray(2) + frame.copyOfRange(24, len) else frame
        val wi = Mt7601uMonitor.words((if (pad) 1 shl 14 else 0) or (if (crc) 1 shl 8 else 0), claim shl 16, 0, rssi, 0, 0, 0)
        val dma = (wi.size + body.size + 3) / 4 * 4
        return Mt7601uMonitor.words(dma) + wi + body.copyOf(dma - wi.size) + ByteArray(4)
    }

    private class Parsed(val frames: List<ByteArray>, val rssi: List<Int>, val crc: Int, val bad: Int)
    private fun parse(whole: ByteArray, n: Int = whole.size): Parsed {
        val b = whole.copyOf(n) // reading past the transfer throws
        val got = ArrayList<ByteArray>(); val rssi = ArrayList<Int>(); var crc = 0; var bad = 0
        Mt7601uMonitor.forEachFrame(b, n, { if (it) crc++ else bad++ }) { s, e, r -> got += b.copyOfRange(s, e); rssi += r }
        return Parsed(got, rssi, crc, bad)
    }

    @Test
    fun severalFramesInOneTransfer() {
        val p = parse(packet(61) + packet(50, pad = true, rssi = 200) + packet(40, crc = true) + packet(24))
        assertEquals(listOf(61, 50, 24), p.frames.map { it.size })
        for (f in p.frames) assertArrayEquals("header and body joined", ByteArray(f.size) { it.toByte() }.also { it[0] = 0x80.toByte() }, f)
        assertEquals(listOf(40, 200, 40), p.rssi)
        assertEquals(1, p.crc); assertEquals(0, p.bad)
        assertEquals("zeros after the last frame", 0, parse(packet(61) + ByteArray(64)).bad)
    }

    @Test
    fun damagedTransfersStayInBounds() {
        fun onlyBad(b: ByteArray) = parse(b).let { assertTrue(it.frames.isEmpty()); assertEquals(1, it.bad) }
        onlyBad(ByteArray(10)); onlyBad(ByteArray(64))
        onlyBad(packet(60, claim = 0xfff)); onlyBad(packet(60, claim = 5))
        onlyBad(packet(60).also { it[0] = (it[0] + 1).toByte() })  // length not a multiple of 4
        onlyBad(packet(60).also { it[1] = 0x3f })                  // longer than the transfer
        onlyBad(packet(16))                                        // a management frame cut short
        assertEquals("an ACK is skipped, not damaged", 0, parse(packet(10, fc = 0xd4)).bad)
        val whole = packet(60) + packet(50, pad = true)
        for (n in 0..whole.size) assertTrue(parse(whole, n).frames.size <= 2)
        for (i in 0 until 36) for (v in 0..255) parse(whole.copyOf().also { it[i] = v.toByte() })
    }
}
