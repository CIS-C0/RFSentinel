package com.rfsentinel.app.esp

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.rfsentinel.app.link.BoardControl
import com.rfsentinel.app.ui.BoardPicker
import com.rfsentinel.app.util.Prefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Several boards at once: their list, what they hear, what they're told. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class BoardsTogetherTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val a = "AA:BB:CC:00:00:01"
    private val b = "AA:BB:CC:00:00:02"

    @After fun close() { SentinelBoard.links.toList().forEach { it.close() }; SentinelBoard.onBle = null; SentinelBoard.onWifi = null }

    @Test fun strongestBoardSpeaksAndRepeatsAreDropped() {
        val m = BoardMerge<String>(5_000)
        assertEquals(-70, m.take("one", "x", -70, 1, 0))
        assertNull(m.take("two", "x", -80, 1, 100))          // the same advert, weaker
        assertEquals(-70, m.take("two", "x", -80, 2, 200))   // something the best one missed, at its signal
        assertEquals(-60, m.take("two", "x", -60, 1, 300))   // closer to the second now
        assertEquals(-60, m.take("one", "x", -70, 3, 400))
        assertEquals(-60, m.take("one", "x", -70, null, 500)) // WiFi: never dropped
        assertEquals(-85, m.take("one", "x", -85, 1, 5_300)) // the second went quiet
        m.forget("one")
        assertEquals(-90, m.take("two", "x", -90, 1, 5_301))
    }

    private fun advert(rssi: Int, vararg data: Byte): ByteArray {
        val body = byteArrayOf(0, 6, 5, 4, 3, 2, 1, rssi.toByte(), 0) + data
        return byteArrayOf(2, body.size.toByte(), 0) + body
    }

    @Test fun oneDeviceHeardByTwoBoardsComesThroughOnce() {
        val got = ArrayList<Int>()
        SentinelBoard.onBle = { got += it.rssi }
        val one = SentinelBoard.open(a) {}
        one.take(advert(-70, 2, 1, 6)); one.take(advert(-72, 2, 1, 6))
        assertEquals(listOf(-70, -72), got) // alone, a board's reports pass as they are
        val two = SentinelBoard.open(b) {}
        got.clear()
        one.take(advert(-70, 2, 1, 6)); two.take(advert(-80, 2, 1, 6))
        assertEquals(listOf(-70), got)
        two.close(); two.take(advert(-50, 2, 1, 6))
        assertEquals(listOf(-70), got) // nothing from a link that ended
    }

    /** A record as the board sends it. */
    private fun rec(type: Int, vararg b: Byte) = byteArrayOf(type.toByte(), b.size.toByte(), 0) + b

    @Test fun aLevelIsTheLastAdvertAgainAtItsSignal() {
        val got = ArrayList<Pair<Int, List<Byte>>>()
        val again = ArrayList<Boolean>()
        SentinelBoard.onBle = { got += it.rssi to it.data.toList(); again += it.again }
        val one = SentinelBoard.open(a) {}
        fun level(rssi: Int, type: Int = 0) = rec(9, type.toByte(), 6, 5, 4, 3, 2, 1, rssi.toByte())
        one.take(level(-60))
        assertEquals(0, got.size) // whose advert never came: the board sends it whole within 10 s
        one.take(advert(-70, 2, 1, 6) + level(-60))
        one.take(level(-50, type = 1)) // the same address of the other type is another device
        one.take(advert(-71, 2, 1, 5) + level(-61))
        assertEquals(listOf(-70 to listOf<Byte>(2, 1, 6), -60 to listOf<Byte>(2, 1, 6), -71 to listOf<Byte>(2, 1, 5), -61 to listOf<Byte>(2, 1, 5)), got)
        assertEquals(listOf(false, true, false, true), again) // the levels don't count as heard once more
    }

    @Test fun aNewNetworkShowsAtOnceAndItsLevelsFollow() {
        val got = ArrayList<com.rfsentinel.app.usb.MonitorSighting>()
        SentinelBoard.onWifi = { got += it }
        val one = SentinelBoard.open(a) {}
        val mac = byteArrayOf(2, 0, 0, 0, 0, 9)
        val beacon = byteArrayOf(0x80.toByte(), 0, 0, 0) + ByteArray(6) { -1 } + mac + mac + byteArrayOf(0, 0) + ByteArray(12) +
            byteArrayOf(0, 4) + "Test".toByteArray() + byteArrayOf(3, 1, 6)
        fun level(channel: Int, rssi: Int) = rec(8, channel.toByte(), *mac, rssi.toByte())
        one.take(level(6, -50))
        assertEquals(0, got.size)
        one.take(rec(1, 6, -70, 0, *beacon))
        assertEquals(listOf("Test" to -70), got.map { it.ssid to it.rssi })
        assertEquals(false, got.single().levelOnly)
        one.take(level(6, -80)); one.take(level(7, -95)); one.take(level(5, -75)) // weaker on a neighbouring channel: only leaking there
        assertEquals(listOf(-70, -80, -75), got.map { it.rssi })
        assertTrue(got.drop(1).all { it.levelOnly && it.ssid == "Test" && it.frequencyMhz == 2437 })
    }

    @Test fun onlyTheFirstSetupOfALinkAsksForEverythingAgain() {
        val one = SentinelBoard.open(a) {}
        fun asks() = one.repeat(app).last()[1].toInt() and 0x20 != 0
        assertEquals(listOf(true, false, false), listOf(asks(), asks(), asks()))
        assertTrue(SentinelBoard.open(b) {}.commands(app).first()[1].toInt() and 0x20 != 0)
    }

    @Test fun aCommandGoesToItsBoardOnly() {
        val one = SentinelBoard.open(a) {}
        val two = SentinelBoard.open(b) {}
        one.found(app, mapOf("fw" to "0.5.0", "id" to "0000000000000001", "ctl" to "1"))
        two.found(app, mapOf("fw" to "0.5.0", "id" to "0000000000000002", "ctl" to "1"))
        assertNull(BoardControl.send(app, 2L, BoardControl.STOP))
        val stop = SentinelBoardProtocol.control(BoardControl.STOP).toList()
        assertEquals(0, one.commands(app).count { it.toList() == stop })
        assertEquals(1, two.commands(app).count { it.toList() == stop })
        assertEquals(0, two.commands(app).count { it.toList() == stop }) // once
    }

    @Test fun onlyFirmwareThatKnowsItIsToldToRestart() {
        val board = SentinelBoard.open(a) {}
        val restart = SentinelBoardProtocol.control(BoardControl.RESTART).toList()
        fun sent(fw: String): Boolean {
            board.found(app, mapOf("fw" to fw, "id" to "0000000000000001", "ctl" to "1"))
            val why = BoardControl.send(app, 1L, BoardControl.RESTART)
            return board.commands(app).any { it.toList() == restart }.also { assertEquals(it, why == null) }
        }
        assertEquals(listOf(false, true, true, false), listOf("0.5.4", "0.5.5", "0.10.0", "?").map(::sent))
    }

    @Test fun theSignInAddressReachesTheWindow() {
        val link = com.rfsentinel.app.link.LinkStore
        val one = SentinelBoard.open(a) {}
        one.found(app, mapOf("fw" to "0.5.2", "id" to "0000000000000001", "net" to "1", "netst" to "portal"))
        assertNull(SentinelBoard.signInWanted(app)) // turned off on this phone
        link.setBoardNetOn(app, true)
        assertEquals(one, SentinelBoard.signInWanted(app))
        val got = ArrayList<Pair<String?, String?>>()
        one.look { word, url -> got += word to url }
        assertEquals(SentinelBoardProtocol.LOOK.toList(), one.commands(app).last().toList())
        assertTrue("a setup just sent has no result yet", one.netWord in setOf("wait", "off"))
        assertEquals(0, one.commands(app).count { it.toList() == SentinelBoardProtocol.LOOK.toList() }) // once
        fun rec(type: Int, b: ByteArray) = byteArrayOf(type.toByte(), b.size.toByte(), 0) + b
        fun piece(part: Int, parts: Int, s: String) = rec(7, byteArrayOf(part.toByte(), parts.toByte()) + s.toByteArray())
        one.take(piece(0, 3, "https://")); one.take(piece(2, 3, "test/")) // one was lost
        assertEquals(0, got.size)
        one.take(rec(5, "id=1;netst=portal;".toByteArray()) + piece(0, 2, "https://login.") + piece(1, 2, "test/?a=1;b"))
        one.take(piece(0, 1, "")) // nobody asked
        assertEquals(listOf<Pair<String?, String?>>("portal" to "https://login.test/?a=1;b"), got)
        one.take(rec(5, "id=1;netst=open;".toByteArray()))
        assertNull(SentinelBoard.signInWanted(app))
        link.setBoardNetOn(app, false)
    }

    @Test fun theSavedRadioCarriesOverAndEachKeepsItsFirmware() {
        app.getSharedPreferences("rf_sentinel_prefs", Context.MODE_PRIVATE).edit().putString("mesh_radio", a).putString("board_firmware", "0.4.0").commit()
        assertEquals(listOf(SavedBoard(a, "", "0.4.0")), Prefs.boards(app))
        Prefs.setBoards(app, BoardList.add(Prefs.boards(app), SavedBoard(b, "Two")))
        Prefs.setBoardFirmware(app, b, "0.5.0")
        assertEquals(listOf(SavedBoard(a, "", "0.4.0"), SavedBoard(b, "Two", "0.5.0")), Prefs.boards(app))
        Prefs.setBoards(app, emptyList())
        assertEquals(emptyList<SavedBoard>(), Prefs.boards(app))
    }

    @Test fun saysHowEachOneIs() {
        fun state(status: String, live: Boolean) = MeshBle.State(a, status, live, false)
        assertEquals("", MeshBle.summary(emptyList()))
        assertEquals("Mesh radio: connecting…", MeshBle.summary(listOf(state("Mesh radio: connecting…", false))))
        assertEquals("Boards · 1 of 2 connected", MeshBle.summary(listOf(state("Relay board · connected", true), state("Mesh radio: connecting…", false))))
        assertEquals("Boards: connecting, 0 of 2 connected", MeshBle.summary(listOf(state("x: y", false), state("x: y", false))))
        assertEquals("not used", BoardPicker.words(false, null, false, null))
        assertEquals("connects while scanning", BoardPicker.words(true, null, false, null))
        assertEquals("connected", BoardPicker.words(true, "Meshtastic radio · live · 3 nodes heard", true, null))
        assertEquals("out of reach - reconnecting…", BoardPicker.words(true, "Mesh radio: out of reach - reconnecting…", false, null))
        assertEquals("used by Sentinel Link", BoardPicker.words(true, "", false, null))
        assertEquals("no PIN was entered in time. Untick it, then tick it to try again",
            BoardPicker.words(true, null, false, "no PIN was entered in time - tap here to try again"))
        assertEquals("connected · -60 dBm · sends for Sentinel Link · $a", BoardPicker.detail("connected", -60, true, a))
    }

    /** Bluetooth is off here: every board waits, none holds the turn, and a removed one is gone. */
    @Test fun startsKeepsAndStopsTheChosenOnes() {
        shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION") // what the build adds for receivers
        fun idle() = shadowOf(Looper.getMainLooper()).idle()
        MeshBle.start(app, listOf(a, b), null) {}; idle()
        assertEquals(listOf(a, b), MeshBle.states.map { it.address })
        assertNull(MeshBle.turns.holder)
        MeshBle.start(app, listOf(b), null) {}; idle()
        assertEquals(listOf(b), MeshBle.states.map { it.address })
        MeshBle.stop(); idle()
        assertEquals("", MeshBle.status)
        assertEquals(emptyList<MeshBle.State>(), MeshBle.states)
    }
}
