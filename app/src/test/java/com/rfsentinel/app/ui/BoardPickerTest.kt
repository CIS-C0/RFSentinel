package com.rfsentinel.app.ui

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.CheckedTextView
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.rfsentinel.app.esp.SavedBoard
import com.rfsentinel.app.util.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class, qualifiers = "w320dp-h640dp-mdpi")
class BoardPickerTest {
    private fun list(v: View): ListView? =
        v as? ListView ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { list(g.getChildAt(it)) } }

    /** On a narrow phone with large text: a row is as tall as its lines, and a tap stops using the board. */
    @Test fun aChosenBoardIsListedAndATapRemovesIt() {
        org.robolectric.RuntimeEnvironment.setFontScale(2f)
        val activity = Robolectric.buildActivity(AppCompatActivity::class.java).also { it.get().setTheme(com.rfsentinel.app.R.style.Theme_RFSentinel) }
            .setup().get()
        Prefs.setBoards(activity, listOf(SavedBoard("AA:BB:CC:00:00:01", "Relay one with quite a long name"), SavedBoard("AA:BB:CC:00:00:02", "Two")))
        var changes = 0
        BoardPicker.show(activity) { changes++ }
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        shadowOf(Looper.getMainLooper()).idle()
        val list = list(dialog.window!!.decorView)!!
        assertTrue((list.adapter.getView(0, null, list) as TextView).text.contains("Bluetooth is on")) // it's off here: said, not silent
        assertEquals(3, list.adapter.count)
        val row = list.adapter.getView(1, null, list) as CheckedTextView
        assertTrue(row.isChecked)
        assertTrue(row.text.toString(), row.text.contains("connects while scanning"))
        row.measure(View.MeasureSpec.makeMeasureSpec(280, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        assertTrue(row.measuredHeight >= row.lineHeight * row.lineCount && row.lineCount >= 2)

        list.performItemClick(row, 1, 1L)
        assertEquals(listOf("Two"), Prefs.boards(activity).map { it.name })
        assertEquals(1, changes)
        assertFalse((list.adapter.getView(1, null, list) as CheckedTextView).isChecked) // still there, to tick again
        dialog.dismiss()
    }
}
