package com.rfsentinel.app.esp

import com.rfsentinel.app.link.MeshCodec
import com.rfsentinel.app.link.MeshProto
import com.rfsentinel.app.oui.OuiEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.File

/**
 * The two sides of the board protocol against each other. app_to_board.txt: bytes made by this app's code, given to the
 * firmware's code by firmware/test/bench/module_test.cpp. board_to_app.txt: what the firmware answered, read here.
 * After a wanted change: run with -Dgolden.write=1 on this side, bench.py host --golden on the other, and commit both.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class FirmwareGoldenTest {
    private val dir = listOf(File("../firmware/test/golden"), File("firmware/test/golden")).first { it.isDirectory }
    private val group = ByteArray(32) { it.toByte() }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private fun bytes(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun theBytesTheFirmwareIsTestedWithAreThisApps() {
        val setup = BoardAlone.setup(group, "Test board", listOf(
            OuiEntry("02:01:02", "Test cameras", category = "ALPR", score = 90),
            OuiEntry("name:Flock", "Flock camera", category = "ALPR", score = 80),
            OuiEntry("AA:BB:CC:DD:EE:FF", "My own", confidence = "custom"),
        ), listOf(BoardAlone.Ignore(5, "Home WiFi")), hops = 2)
        val lora = bytes("080138fa01400350015801") // a node's LoRa settings as read, region not set
        val text = buildString {
            fun line(name: String, b: ByteArray) { append(name).append(' ').append(hex(b)).append('\n') }
            line("config", SentinelBoardProtocol.config(wifi = true, ble = true, unixS = 1_790_000_000L))
            line("pause", SentinelBoardProtocol.PAUSE)
            line("info", SentinelBoardProtocol.INFO_REQUEST)
            line("flash", SentinelBoardProtocol.FLASH)
            line("serial", SentinelBoardProtocol.serial(SentinelBoardProtocol.INFO_REQUEST))
            BoardAlone.chunks(setup).forEach { line("setup", it) }
            append("hash ").append(BoardAlone.hash(setup)).append('\n')
            line("key", MeshCodec.messageKey(group))
            line("off", BoardAlone.chunks(BoardAlone.OFF).single())
            line("lora", lora)
            line("region", MeshProto.setRegion(lora, 3))
            line("channel", MeshProto.setChannel(1, MeshCodec.CHANNEL_NAME, MeshCodec.channelKey(group)))
        }
        val file = File(dir, "app_to_board.txt")
        if (System.getProperty("golden.write") != null || !file.exists()) file.writeText(text)
        assertEquals(file.readText().replace("\r", ""), text)
    }

    @Test fun theAppReadsWhatTheFirmwareSends() {
        val lines = File(dir, "board_to_app.txt").readLines().filter { it.isNotBlank() }.map { it.substringBefore(' ') to it.substringAfter(' ') }
        val records = lines.filter { it.first == "records" }.flatMap { (_, h) ->
            val b = bytes(h)
            assertTrue(SentinelBoardProtocol.wholeRecords(b))
            SentinelBoardProtocol.decode(b)
        }
        val wifi = records.filterIsInstance<SentinelBoardProtocol.Wifi>().single()
        assertEquals(-51, wifi.rssi)
        assertEquals("golden", String(wifi.b, wifi.at + 38, 6))
        val ble = records.filterIsInstance<SentinelBoardProtocol.Ble>().single()
        assertEquals("c20504030201", hex(ble.addr.reversedArray()))
        assertEquals(-61, ble.rssi)
        val status = records.filterIsInstance<SentinelBoardProtocol.Status>().first()
        assertTrue(status.flags and SentinelBoardProtocol.ST_WIFI_ON != 0 && status.flags and SentinelBoardProtocol.ST_BLE_ON != 0)
        assertTrue(records.filterIsInstance<SentinelBoardProtocol.Note>().any { it.text.startsWith("last start: power on") })
        val info = SentinelBoardProtocol.info(records.filterIsInstance<SentinelBoardProtocol.Info>().single().text)
        assertEquals("1", info["reset"])
        assertEquals(lines.first { it.first == "hash" }.second, info["alone"])
        assertTrue(BoardAlone.stateText(info).startsWith("ready"))

        val key = MeshCodec.messageKey(group)
        val packets = lines.filter { it.first == "packet" }.map { requireNotNull(MeshCodec.open(key, bytes(it.second))) }
        val flock = packets.flatMap { it.devices }.first { it.name == "Flock-1" }
        assertEquals("02:77:00:00:00:01", flock.mac)
        assertEquals("Flock camera", flock.hits.single().label)
        assertTrue(packets.flatMap { it.devices }.none { it.name == "Home WiFi" }) // the whitelist
        assertEquals("Test board", packets.first().name)
        assertTrue(packets.any { p -> p.refs.any { it.id == MeshCodec.shortId("02:77:00:00:00:01") } })
        assertEquals(packets.map { it.counter }.distinct().size, packets.size)
    }
}
