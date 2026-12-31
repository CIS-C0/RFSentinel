package com.rfsentinel.app.esp

import com.rfsentinel.app.esp.SentinelBoardProtocol as P
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** Records laid out like push() in firmware/src/RFSentinelModule.cpp (made-up values). */
class SentinelBoardProtocolTest {

    private fun rec(type: Int, payload: ByteArray) = byteArrayOf(type.toByte(), (payload.size and 0xff).toByte(), (payload.size shr 8).toByte()) + payload
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun le32(v: Long) = bytes((v and 0xff).toInt(), ((v shr 8) and 0xff).toInt(), ((v shr 16) and 0xff).toInt(), ((v shr 24) and 0xff).toInt())

    private val beacon = ByteArray(60) { it.toByte() }.also { it[0] = 0x80.toByte(); it[1] = 0 }

    @Test fun decodesEveryKindInOneNotification() {
        val out = ByteArrayOutputStream()
        out.write(rec(0x01, bytes(6, -61, 1) + beacon))
        out.write(rec(0x02, bytes(1, 0x11, 0x22, 0x33, 0x44, 0x55, 0xC6, -70, 3, 2, 1, 6)))
        out.write(rec(0x03, le32(3600) + le32(5000) + le32(400) + le32(900) + le32(300) + le32(7) + bytes(120, 0, 11, 0x0B)))
        out.write(rec(0x04, "WiFi listening\u0007".toByteArray()))
        val r = P.decode(out.toByteArray())
        assertEquals(4, r.size)

        val w = r[0] as P.Wifi
        assertEquals(6, w.channel); assertEquals(-61, w.rssi); assertTrue(w.cut)
        assertArrayEquals(beacon, w.b.copyOfRange(w.at, w.end))

        val b = r[1] as P.Ble
        assertEquals(1, b.addrType); assertEquals(-70, b.rssi); assertEquals(3, b.pduType); assertEquals(false, b.connectable)
        assertArrayEquals(bytes(0x11, 0x22, 0x33, 0x44, 0x55, 0xC6), b.addr)
        assertArrayEquals(bytes(2, 1, 6), b.data)
        // HCI order: the report's MAC reads most significant byte first.
        assertEquals("C6:55:44:33:22:11", com.rfsentinel.app.usb.UsbBluetooth.Report(b.addr, b.addrType, b.rssi, b.data, b.connectable, null).mac)

        val s = r[2] as P.Status
        assertEquals(3600L, s.uptimeS); assertEquals(5000L, s.wifiHeard); assertEquals(7L, s.dropped)
        assertEquals(120, s.freeHeapKb); assertEquals(11, s.channel)
        assertEquals(P.ST_WIFI_ON or P.ST_BLE_ON or P.ST_LORA, s.flags)

        assertEquals("WiFi listening", (r[3] as P.Note).text) // control characters dropped
    }

    @Test fun stopsAtARecordCutByTheLink() {
        val whole = rec(0x02, bytes(0, 1, 2, 3, 4, 5, 6, -50, 0))
        val cut = rec(0x01, bytes(1, -40, 0) + beacon).copyOf(20)
        val r = P.decode(whole + cut)
        assertEquals(1, r.size)
        assertTrue((r[0] as P.Ble).connectable)
        assertEquals(0, (r[0] as P.Ble).data.size)
    }

    @Test fun skipsUnknownAndTooShortRecords() {
        val r = P.decode(rec(0x7F, bytes(1, 2, 3)) + rec(0x01, bytes(1, -40, 0, 1, 2)) + rec(0x02, bytes(1, 2)) + rec(0x04, ByteArray(0)))
        assertEquals(1, r.size)
        assertEquals("", (r[0] as P.Note).text)
        assertEquals(0, P.decode(ByteArray(0)).size)
        assertEquals(0, P.decode(bytes(1, 0xff)).size)
    }

    @Test fun configMatchesTheFirmwareCommand() {
        assertArrayEquals(bytes(0x01, 0x17, 15, 0xff, 0x1f, 0x78, 0x56, 0x34, 0x12), P.config(wifi = true, ble = true, unixS = 0x12345678))
        assertArrayEquals(bytes(0x01, 0x12, 5, 0x21, 0x04, 0, 0, 0, 0), P.config(wifi = false, ble = true, data = false, dwellMs = 20, channels = 0x421, unixS = 0))
        assertArrayEquals(bytes(0x01, 0x35, 100, 0, 0, 1, 0, 0, 0), P.config(wifi = true, ble = false, dwellMs = 5000, channels = 0xE000, unixS = 1, fresh = true))
    }

    @Test fun readsTheInfoLine() {
        val m = P.info("rfs=1;fw=0.1.0;mesh=2.7.26.54e0d8d;env=seeed-xiao-s3;lora=0;wifi=1;".toByteArray())
        assertEquals("0.1.0", m["fw"]); assertEquals("seeed-xiao-s3", m["env"]); assertEquals("0", m["lora"]); assertEquals(6, m.size)
        assertEquals(0, P.info(ByteArray(0)).size)
    }

    @Test fun usbFramesShareTheLineWithMeshtasticAndLogText() {
        val records = rec(0x05, "rfs=1;fw=0.1.0;mesh=;env=esp32c5;bands=2.4+5;".toByteArray()) + rec(0x04, "hi".toByteArray())
        val relayFrame = bytes(0x94, 0xC5, 0, records.size) + records
        // Looks like a relay frame but its payload is not whole records: skipped, the real frame after it still read.
        val fake = bytes(0x94, 0xC5, 0, 4, 1, 9, 0, 0)
        val wire = "I boot\n".toByteArray() + MeshFrames.meshtastic(bytes(1, 2, 3)) + fake + relayFrame + "log".toByteArray()
        val relayed = ArrayList<ByteArray>()
        val f = MeshFrames(meshtastic = true) { relayed += it }
        val mesh = f.feed(wire, 20) + f.feed(wire.copyOfRange(20, wire.size), wire.size - 20)
        assertEquals(listOf(listOf<Byte>(1, 2, 3)), mesh.map { it.toList() })
        assertEquals(1, relayed.size)
        val r = P.decode(relayed[0])
        assertEquals("esp32c5", P.info((r[0] as P.Info).text)["env"])
        assertEquals("hi", (r[1] as P.Note).text)
        // Without a relay listener the frames are ignored, as before.
        assertTrue(MeshFrames(meshtastic = true).feed(relayFrame, relayFrame.size).isEmpty())
    }

    @Test fun subGhzSignalsAndTheBuildName() {
        val r = P.decode(rec(0x06, le32(2) + le32(3))).single() as P.SubGhz
        assertEquals("5 signals heard on 315 / 433 MHz", P.subGhzText(r))
        assertTrue(P.decode(rec(0x06, le32(2))).isEmpty())
        assertEquals("ESP32-DIV V2", P.buildName("esp32div"))
        assertEquals("heltec-v3", P.buildName("heltec-v3"))
    }

    @Test fun theSignInAddressComesInPieces() {
        val r = P.decode(rec(0x07, bytes(0, 2) + "https://login.te".toByteArray()) + rec(0x07, bytes(1, 2) + "st/?a=1;b".toByteArray()) +
            rec(0x07, bytes(0, 1)) + rec(0x07, bytes(0))).map { it as P.Link }
        assertEquals(listOf(0, 1, 0), r.map { it.part }); assertEquals(listOf(2, 2, 1), r.map { it.parts })
        assertEquals("https://login.test/?a=1;b", r[0].text + r[1].text); assertEquals("", r[2].text)
    }

    @Test fun usbCommandsAreFramedLikeTheFirmwareReadsThem() {
        assertArrayEquals(bytes(0x94, 0xC5, 0, 1, 4), P.serial(P.INFO_REQUEST))
        val c = P.serial(P.config(wifi = true, ble = false))
        assertArrayEquals(bytes(0x94, 0xC5, 0, 9), c.copyOf(4))
        assertTrue(P.wholeRecords(rec(0x04, bytes(65)) + rec(0x04, ByteArray(0))))
        assertEquals(false, P.wholeRecords(rec(0x04, bytes(65)).copyOf(3)))
        assertEquals(false, P.wholeRecords(ByteArray(0)))
    }

    @Test fun vehicleRadioIsAskedForOnlyWhenChosen() {
        assertEquals(0x17, P.config(true, true)[1].toInt())
        assertEquals(0x1f, P.config(true, true, v2x = true)[1].toInt())
    }
}
