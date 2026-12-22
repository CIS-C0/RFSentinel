package com.rfsentinel.app.usb

import com.rfsentinel.app.service.AdvertFactory
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** USB Bluetooth: advertising events, the Realtek epatch, and a report turned into an advert. */
class UsbBluetoothParseTest {

    private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    // Name "RFS" and maker 0x1234 data 01 02.
    private val ad = bytes(4, 0x09, 'R'.code, 'F'.code, 'S'.code, 5, 0xFF, 0x34, 0x12, 0x01, 0x02)

    @Test
    fun legacyReport() {
        val e = bytes(0x3E, 0, 0x02, 1, 0x00, 0x00, 0x66, 0x55, 0x44, 0x33, 0x22, 0x11, ad.size) + ad + bytes(0xC4)
        val r = UsbBluetooth.parse(e).single()
        assertEquals("11:22:33:44:55:66", r.mac)
        assertEquals(-60, r.rssi)
        assertTrue(r.connectable)
        assertEquals("LE 1M (legacy)", r.phy)
        assertArrayEquals(ad, r.data)
    }

    @Test
    fun extendedCodedReport() {
        val e = bytes(0x3E, 0, 0x0D, 1,
            0x00, 0x00,                         // event type: not connectable, data complete
            0x01,                               // random address
            0x06, 0x05, 0x04, 0x03, 0x02, 0xC1,
            0x03, 0x00, 0xFF, 0x7F, 0xB0,       // Coded primary, no secondary, SID, TX, RSSI -80
            0x00, 0x00, 0x00, 0, 0, 0, 0, 0, 0, // interval, direct address
            ad.size) + ad
        val r = UsbBluetooth.parse(e).single()
        assertEquals("C1:02:03:04:05:06", r.mac)
        assertEquals(-80, r.rssi)
        assertFalse(r.connectable)
        assertEquals("LE Coded (long range)", r.phy)
    }

    @Test
    fun truncatedEventIsDropped() {
        val e = bytes(0x3E, 0, 0x02, 1, 0x00, 0x00, 0x66, 0x55, 0x44, 0x33, 0x22, 0x11, 30, 1, 2)
        assertTrue(UsbBluetooth.parse(e).isEmpty())
    }

    @Test
    fun reportToAdvert() {
        val r = UsbBluetooth.Report(bytes(0x66, 0x55, 0x44, 0x33, 0x22, 0x11), 0, -60, ad, true, "LE 1M (legacy)")
        val a = AdvertFactory.fromHci(r, now = 1L)
        assertEquals("11:22:33:44:55:66", a.mac)
        assertEquals("RFS", a.name)
        assertArrayEquals(bytes(0x01, 0x02), a.manufacturerData[0x1234])
    }

    /** A one-patch v1 epatch for project 1 (RTL8723B), ROM version 1, with its 6-byte patch at offset 22. */
    private val epatch = "Realtech".toByteArray() +
        bytes(0x01, 0x02, 0x03, 0x04, 0x01, 0x00,  // fw_version, one patch
            0x02, 0x00, 0x06, 0x00, 22, 0, 0, 0,   // chip id (ROM + 1), length, offset
            0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0xFF,    // the patch
            0x01, 0x01, 0x00,                      // project 1 (read backwards: opcode 0, length 1)
            0x51, 0x04, 0xFD, 0x77)

    @Test
    fun realtekPatchGetsTheFileVersion() {
        assertArrayEquals(bytes(0xAA, 0xBB, 0x01, 0x02, 0x03, 0x04), BtRealtek.parse(epatch, 0x8723, 1))
    }

    @Test(expected = IOException::class)
    fun realtekWrongChipRefused() { BtRealtek.parse(epatch, 0x8821, 1) }

    @Test(expected = IOException::class)
    fun realtekNoPatchForRom() { BtRealtek.parse(epatch, 0x8723, 5) }

    @Test
    fun mt7921auBluetoothInterfaceOnlyWhenTheMakerLeftItOn() {
        val wifi = Triple(0xff, 0xff, 0xff)
        val bt = Triple(0xe0, 0x01, 0x01)
        fun hasBt(vid: Int, layout: List<Triple<Int, Int, Int>>) = layout.any { UsbBluetooth.isBtClass(vid, it.first, it.second, it.third) }
        // ALFA AWUS036AXML: Bluetooth on interfaces 0-2, WiFi on 3.
        assertTrue(hasBt(0x0e8d, listOf(bt, bt, bt, wifi)))
        // EDUP EP-AX1672 (same 0e8d:7961): WiFi alone on interface 0, Bluetooth turned off.
        assertFalse(hasBt(0x0e8d, listOf(wifi)))
        assertEquals("0 ff/ff/ff", UsbBluetooth.layout(listOf(wifi)))
        assertEquals("0 e0/01/01, 1 ff/ff/ff", UsbBluetooth.layout(listOf(bt, wifi)))
        assertEquals(UsbBluetooth.Vendor.MEDIATEK, UsbBluetooth.vendorOf(0x0e8d, 0x7961))
        // ff/01/01 counts only for the btusb_table vendors (Broadcom 0a5c), not MediaTek.
        assertTrue(UsbBluetooth.isBtClass(0x0a5c, 0xff, 0x01, 0x01))
        assertFalse(UsbBluetooth.isBtClass(0x0e8d, 0xff, 0x01, 0x01))
    }

    /** Feeds [packets] (16-byte endpoint) and gives the events that came out, and how many were cut short. */
    private fun assemble(vararg packets: ByteArray): Pair<List<ByteArray>, Int> {
        val out = ArrayList<ByteArray>(); var cut = 0
        val a = EventAssembler({ out += it }, { _, _ -> cut++ })
        packets.forEach { a.feed(it, it.size, it.size < 16) }
        return out to cut
    }
    private fun event(len: Int) = bytes(0x3E, len) + ByteArray(len) { 7 }

    @Test
    fun strayByteAfterAnEventIsDropped() {
        // 13-byte payload + header = 15 bytes, one stray byte fills the packet: the next event must stay in step.
        val (events, cut) = assemble(event(13) + bytes(0), event(4) + bytes(0), event(2))
        assertEquals(listOf(15, 6, 4), events.map { it.size })
        assertEquals(0, cut)
    }

    @Test
    fun eventSplitAfterItsFirstByteIsKept() {
        // Back to back: the packet's last byte is the next event's code.
        val next = event(5)
        val (events, cut) = assemble(event(13) + next.copyOf(1), next.copyOfRange(1, next.size))
        assertEquals(listOf(15, 7), events.map { it.size })
        assertEquals(0, cut)
    }

    @Test
    fun cutEventIsDroppedAtTheShortPacket() {
        val (events, cut) = assemble(event(30).copyOf(16), event(3).copyOf(5), event(3))
        assertEquals(1, events.count { it.size == 5 })
        assertEquals(1, cut)
    }

    @Test
    fun silentScanIsRestartedLessAndLessOften() {
        val w = UsbBluetooth.SilenceWatch(0)
        assertFalse(w.due(5, 0))
        assertFalse(w.due(5, 29_000))
        val at = (30_000L..4 * 3_600_000L step 500).filter { w.due(5, it) }
        assertEquals(listOf(30_000L, 90_000L, 210_000L), at.take(3))
        assertEquals(600_000L, at.last() - at[at.size - 2])
        assertFalse(w.due(6, 5 * 3_600_000L)) // heard something: starts over
        assertEquals(0, w.restarts)
        assertTrue(w.due(6, 5 * 3_600_000L + 30_000))
    }

    /** Runs a whole trial; [rate]: adverts a kind hears per turn. */
    private fun trial(rate: (UsbBluetooth.ScanKind) -> Int): Pair<UsbBluetooth.ScanKind, List<UsbBluetooth.ScanKind>> {
        val t = UsbBluetooth.ScanTrial(0, 100)
        var kind = UsbBluetooth.ScanKind.BOTH; var count = 100L; var now = 0L
        val used = mutableListOf(kind)
        while (!t.done) {
            now += UsbBluetooth.TRIAL_TURN_MS; count += rate(kind)
            assertEquals(null, t.next(count, now - 1))
            kind = t.next(count, now)!!; used += kind
        }
        assertEquals(null, t.next(count, now * 9))
        return kind to used
    }

    @Test
    fun theScanThatClearlyHearsMoreStays() {
        val k = UsbBluetooth.ScanKind.entries
        assertEquals(k + k.reversed() + k[2], trial { if (it == k[2]) 90 else 10 }.second)
        assertEquals(k[1], trial { if (it == k[1]) 40 else 12 }.first)
        assertEquals(k[0], trial { if (it == k[1]) 14 else 10 }.first)  // not clearly
        assertEquals(k[0], trial { if (it == k[2]) 3 else 0 }.first)    // too few to tell
        assertEquals(k[0], trial { 0 }.first)
    }
}
