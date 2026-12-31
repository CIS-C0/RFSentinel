package com.rfsentinel.app.ui

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.rfsentinel.app.esp.BoardFirmware
import com.rfsentinel.app.esp.BoardFlash
import com.rfsentinel.app.esp.BoardFlash.State
import com.rfsentinel.app.esp.BoardFlash.Step
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** Each step of updating a board: what it says and what can be tapped. Narrow phone, large text. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w320dp-h640dp-mdpi")
@ConscryptMode(ConscryptMode.Mode.OFF)
class BoardFlashScreenTest {
    @After fun tearDown() = BoardFlash.set(State())

    private fun views(v: View): List<View> = listOf(v) + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { views(g.getChildAt(it)) } } ?: emptyList())

    @Test fun eachStep() {
        RuntimeEnvironment.setFontScale(2f)
        val screen = Robolectric.buildActivity(BoardFlashActivity::class.java).setup().get()
        fun shown() = views(screen.window.decorView).filter { it.isShown }
        fun buttons(s: State): List<String> {
            BoardFlash.set(s)
            shadowOf(Looper.getMainLooper()).idle()
            val b = shown().filterIsInstance<MaterialButton>()
            // Whole words on screen, one under the other.
            b.forEach { assertTrue("${it.text}", it.left >= 0 && it.right <= (it.parent as View).width && it.layout.height <= it.height) }
            b.zipWithNext().forEach { (x, y) -> assertTrue(x.bottom <= y.top) }
            return b.map { it.text.toString() }
        }
        fun says(s: String) = assertTrue(s, shown().filterIsInstance<TextView>().any { s in it.text })
        val v3 = BoardFirmware.Board("heltec-v3", "Heltec WiFi LoRa 32 V3", "0.5.5", "m.json")

        assertEquals(listOf("Find my board"), buttons(State()))
        says("GitHub sees your IP address")
        assertEquals(emptyList<String>(), buttons(State(Step.WORKING, "Writing 0.5.5. Keep the cable in.", 42)))
        says("42%")
        assertEquals(42, shown().filterIsInstance<LinearProgressIndicator>().single().progress)
        assertEquals(emptyList<String>(), buttons(State(Step.WORKING, "Looking for the board…")))
        assertTrue(shown().filterIsInstance<LinearProgressIndicator>().single().isIndeterminate)
        assertEquals(listOf("Choose the board"), buttons(State(Step.READY, boards = listOf(v3))))
        assertEquals(listOf("Install 0.5.5", "Another board model"), buttons(State(Step.READY, boards = listOf(v3), board = v3, now = "0.5.4")))
        says("It runs 0.5.4")
        assertEquals(listOf("Install 0.5.5 again", "Another board model"), buttons(State(Step.READY, boards = listOf(v3), board = v3, now = "0.5.5")))
        assertEquals(listOf("Try again"), buttons(State(Step.FAILED, "It didn't work", board = v3)))
        assertEquals(listOf("Update another board"), buttons(State(Step.DONE, "Firmware 0.5.5 is on the board.", board = v3)))
    }

    @Test fun nothingPluggedInIsSaidSo() {
        val screen = Robolectric.buildActivity(BoardFlashActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        views(screen.window.decorView).filterIsInstance<MaterialButton>().first { it.isShown }.performClick()
        val until = System.nanoTime() + 20_000_000_000
        while (BoardFlash.state.step == Step.WORKING && System.nanoTime() < until) { shadowOf(Looper.getMainLooper()).idle(); android.os.SystemClock.sleep(100); Thread.sleep(5) }
        assertEquals(Step.FAILED, BoardFlash.state.step)
        assertTrue(BoardFlash.state.text, BoardFlash.state.text.startsWith("No ESP32 board on the USB port"))
    }
}
