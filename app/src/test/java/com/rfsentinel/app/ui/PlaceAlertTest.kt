package com.rfsentinel.app.ui

import android.app.Application
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import com.rfsentinel.app.data.AlertLog
import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.detect.Hit
import com.rfsentinel.app.util.Prefs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class PlaceAlertTest {
    @Test fun oneTapLearnsAgainOrStops() {
        val a = Robolectric.buildActivity(BoardFlashActivity::class.java).setup().get()
        fun alert(key: String) = AlertLog.add(a, key, null, Hit(Category.CUSTOM, "Back: A device", 70, "It is back.", "test"), null, false, null, null)
        fun tap(key: String, button: Int?): AlertDialog {
            PlaceAlert.show(a, AlertLog.recent(a).first { it.key == key }) {}
            val d = ShadowDialog.getLatestDialog() as AlertDialog
            button?.let { d.getButton(it).performClick(); shadowOf(Looper.getMainLooper()).idle() }
            return d
        }
        AlertLog.resetForTest()
        Prefs.setPlaceWatch(a, true)
        val since = Prefs.placeWatchSince(a)
        alert("place:BACK:1"); alert("place:MOVED:2"); alert("place:77:2:3"); alert("cell:x")
        Thread.sleep(5)
        tap("place:BACK:1", AlertDialog.BUTTON_POSITIVE)
        assertTrue(Prefs.placeWatch(a) && Prefs.placeWatchSince(a) > since)
        assertEquals("only this watch's own go", listOf("cell:x", "place:77:2:3"), AlertLog.recent(a).map { it.key })
        alert("place:BACK:1")
        tap("place:BACK:1", AlertDialog.BUTTON_NEUTRAL)
        assertFalse(Prefs.placeWatch(a))
        // Another phone's watch can't be stopped from here: nothing pretends to.
        assertFalse(tap("place:77:2:3", null).getButton(AlertDialog.BUTTON_POSITIVE).isShown)
    }
}
