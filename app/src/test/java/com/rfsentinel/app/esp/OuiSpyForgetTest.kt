package com.rfsentinel.app.esp

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.rfsentinel.app.util.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class OuiSpyForgetTest {

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val board = "AA:BB:CC:DD:EE:01"

    @Test
    fun forgettingAnOfflineBoardStopsItsReconnectsAndKeepsOtherRadios() {
        Prefs.setOuiSpyBoards(app, listOf(board))
        Prefs.setBoards(app, listOf(SavedBoard("AA:BB:CC:DD:EE:02")))
        // Bluetooth is off here, so the board can't be reached: it waits to retry.
        OuiSpyBle.start(app, listOf(board), relayEverything = true) {}
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(OuiSpyBle.connected)
        assertTrue(OuiSpyBle.status.isNotBlank())

        OuiSpyBle.forget(app)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(emptyList<String>(), Prefs.ouiSpyBoards(app))
        assertEquals("AA:BB:CC:DD:EE:02", Prefs.boards(app).single().address)
        assertFalse(OuiSpyBle.connected)
        assertEquals("", OuiSpyBle.status)

        // The pending reconnect never fires, even if the board comes back.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
        assertFalse(OuiSpyBle.connected)
        assertEquals("", OuiSpyBle.status)
    }

    @Test
    fun twoBoardsEachHaveTheirLineAndOneCanGoAlone() {
        val other = "AA:BB:CC:DD:EE:03"
        Prefs.setOuiSpyBoards(app, listOf(board, other, board))
        assertEquals(listOf(board, other), Prefs.ouiSpyBoards(app))
        OuiSpyBle.start(app, Prefs.ouiSpyBoards(app), relayEverything = true) {}
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("OUI-SPY 1", "OUI-SPY 2"), OuiSpyBle.statuses.map { it.substringBefore(":") })

        // Dropping the first keeps the second, now the only one: no number.
        OuiSpyBle.start(app, listOf(other), relayEverything = true) {}
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("OUI-SPY"), OuiSpyBle.statuses.map { it.substringBefore(":") })

        // Still looked for after the first one's retry time.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
        assertTrue(OuiSpyBle.connected)
        OuiSpyBle.forget(app)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(OuiSpyBle.connected)
    }

    @Test
    fun oneBoardSavedByAnOlderVersionIsRead() {
        app.getSharedPreferences("rf_sentinel_prefs", 0).edit().putString("ouispy_board", board).commit()
        assertEquals(listOf(board), Prefs.ouiSpyBoards(app))
    }
}
