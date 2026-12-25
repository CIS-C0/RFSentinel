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

    @After fun close() { SentinelBoard.links.toList().forEach { it.close() }; SentinelBoard.onBle = null }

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
        fun idle() = shadowOf(SentinelBoard.handler.looper).idle()
        one.feed(advert(-70, 2, 1, 6)); one.feed(advert(-72, 2, 1, 6)); idle()
        assertEquals(listOf(-70, -72), got) // alone, a board's reports pass as they are
        val two = SentinelBoard.open(b) {}
        got.clear()
        one.feed(advert(-70, 2, 1, 6)); two.feed(advert(-80, 2, 1, 6)); idle()
        assertEquals(listOf(-70), got)
        two.close(); two.feed(advert(-50, 2, 1, 6)); idle()
        assertEquals(listOf(-70), got) // nothing from a link that ended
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
