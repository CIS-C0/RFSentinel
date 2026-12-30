package com.rfsentinel.app.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MT7925U (WiFi 7), the "c3" side of [Mt7921uMonitor]: command and receive layouts as mt76-usb-macos (mt7925u.py,
 * rxd_connac3.py, run on a Netgear A9000) and mt76's mt7925 have them.
 */
class Mt7925uTest {

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun le32(b: ByteArray, at: Int, v: Int) { for (k in 0 until 4) b[at + k] = (v ushr (8 * k)).toByte() }
    private val m = Mt7921uMonitor

    @Test
    fun adaptersRouteToTheDriverAndItsFirmwareIsDownloaded() {
        for ((v, p) in listOf(0x0e8d to 0x7925, 0x0846 to 0x9050, 0x0846 to 0x9072)) assertEquals(UsbWifi.Driver.MT7925U, UsbWifi.chipOf(v, p)?.driver)
        assertNull("MT7927 needs other firmware", UsbWifi.chipOf(0x0e8d, 0x6639))
        val fw = Firmware.needed(UsbWifi.Driver.MT7925U)
        assertEquals(listOf("WIFI_MT7925_PATCH_MCU_1_1_hdr.bin", "WIFI_RAM_CODE_MT7925_1_1.bin"), fw.map { it.name })
        assertTrue(fw.all { it in Firmware.DOWNLOAD_ONLY && it !in Firmware.ALL })
    }

    @Test
    fun commandHeadersDifferFromTheMt7921sOnlyInTheirSecondWordAndOption() {
        val old = m.cmdFrame(m.CMD_PATCH_FINISH_REQ, ByteArray(4), 1); val new = m.cmdFrame(m.CMD_PATCH_FINISH_REQ, ByteArray(4), 1, c3 = true)
        assertEquals("00000180", hex(old.copyOfRange(8, 12)))
        assertEquals("command header type in bits 15:14, no long format", "00400000", hex(new.copyOfRange(8, 12)))
        assertEquals(old.indices.filter { it !in 8..11 }.map { old[it] }, new.indices.filter { it !in 8..11 }.map { new[it] })

        // Capability: | 4 | tag 3 | length 4 |, its data is the answer (no acknowledgement); the others ask for one.
        val cap = m.uniFrame(m.UNI_CHIP_CONFIG, m.C3_CAPABILITY, 5, c3 = true)
        assertEquals("0000000003000400", hex(cap.copyOfRange(52, 60)))
        assertEquals(0x0E, cap[38].toInt()); assertEquals(5, cap[43].toInt()); assertEquals(0x06, cap[47].toInt())
        val efuse = m.uniFrame(m.UNI_EFUSE_CTRL, m.C3_EFUSE, 6, c3 = true)
        assertEquals("000000000200080000010000", hex(efuse.copyOfRange(52, 64)))
        assertEquals(0x2D, efuse[38].toInt()); assertEquals(0x07, efuse[47].toInt())
    }

    @Test
    fun monitorFilterIsOneCommand() {
        val p = m.c3FilterPayload(m.MONITOR_FILTER)
        assertEquals(72, p.size)
        assertEquals("000000000c0044000000000064000080" + "00".repeat(56), hex(p))
    }

    // --- receive descriptors ---

    private fun beacon(): ByteArray = ByteArray(40).also {
        it[0] = 0x80.toByte()
        for (k in 0 until 6) { it[4 + k] = 0xff.toByte(); it[10 + k] = (0x02 + k).toByte(); it[16 + k] = (0x02 + k).toByte() }
    }

    /** | RXD (32) | groups 4, 1, 2, 3, 5 as [mask] says | header offset | frame |. */
    private fun rx(frame: ByteArray, chfreq: Int, mask: Int = 4, rcpi: Int = 120 or (110 shl 8), rxd2: Int = 0, rxd3: Int = 0, hdrOffset: Int = 0,
                   type: Int = 2, flag: Int = 0, trailing: Int = 8): ByteArray {
        var off = 32; var g3 = -1
        for ((bit, size) in listOf(8 to 16, 1 to 16, 2 to 16, 4 to 16, 16 to 96)) if (mask and bit != 0) { if (bit == 4) g3 = off; off += size }
        val len = off + 2 * hdrOffset + frame.size
        val b = ByteArray(len + trailing)
        le32(b, 0, len or (flag shl 16) or (type shl 27))
        le32(b, 4, mask shl 16)
        le32(b, 8, rxd2 or (hdrOffset shl 13))
        le32(b, 12, rxd3 or (chfreq shl 8))
        if (g3 >= 0) le32(b, g3 + 12, rcpi)
        System.arraycopy(frame, 0, b, off + 2 * hdrOffset, frame.size)
        return b
    }
    private fun parse(b: ByteArray, onBad: (Boolean) -> Unit = {}) = m.parseRxC3(b, b.size, onBad)

    @Test
    fun framesSignalAndChannelFromTheDescriptor() {
        val f = beacon()
        val r = parse(rx(f, 6))!!
        assertEquals(48, r.start); assertEquals("ends at the descriptor's length", 48 + f.size, r.end)
        assertEquals(0, r.band); assertEquals(6, r.channel)
        assertEquals(-50, r.rssi); assertEquals(-50, r.chain0); assertEquals(-55, r.chain1)
        assertEquals("every group before the frame", 32 + 16 * 4 + 96, parse(rx(f, 149, mask = 31))!!.start)
        assertEquals(1, parse(rx(f, 149))!!.band)
        val six = parse(rx(f, 181 + 13, hdrOffset = 1))!!
        assertEquals(2, six.band); assertEquals(53, six.channel); assertEquals(50, six.start)
        assertNull("no signal group", parse(rx(f, 6, mask = 0))!!.rssi)
        assertNotNull("an event flagged as a frame", parse(rx(f, 6, type = 7, flag = 1)))
    }

    @Test
    fun badFramesAndAnswersAreNotFrames() {
        val f = beacon(); val bad = ArrayList<Boolean>()
        assertNull(parse(rx(f, 6, rxd3 = 1 shl 24)) { bad += it })            // checksum
        assertNull(parse(rx(f, 6, rxd2 = 1 shl 23)) { bad += it })            // A-MSDU error
        assertNull(parse(rx(f, 6, rxd2 = 1 shl 7)) { bad += it })             // header translated
        assertNull(parse(rx(f, 6, mask = 16)) { bad += it })                  // group 5 without group 3
        val cut = rx(f, 6, trailing = 0)
        assertNull(m.parseRxC3(cut, cut.size - 1) { bad += it })              // longer than the transfer
        assertNull(m.parseRxC3(ByteArray(20), 20) { bad += it })
        assertEquals(listOf(true, false, false, false, false, false), bad)

        // An answer carries its sequence number behind the longer descriptor.
        val ev = ByteArray(64).also { le32(it, 0, 64 or (7 shl 27)); it[29] = 3; it[37] = 9 }
        assertEquals(9, m.eventSeq(ev, ev.size, c3 = true))
        assertNull(m.eventSeq(ev, 43, c3 = true)); assertNull(parse(ev))
        val frame = rx(f, 6, type = 7, flag = 1)
        assertNull(m.eventSeq(frame, frame.size, c3 = true))
    }
}
