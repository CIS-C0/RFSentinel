package com.rfsentinel.app.util

import android.app.Application
import android.content.DialogInterface
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.rfsentinel.app.R
import org.junit.After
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

/** First run: online services and the update check are one question, with nothing on by default. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class OnlineAskTest {
    private fun screen() = Robolectric.buildActivity(AppCompatActivity::class.java)
        .also { it.get().setTheme(R.style.Theme_RFSentinel) }.setup()

    @After fun reset() = Online.setForTest(emptySet())

    /** Turning the phone closes the screen without dismissing its question: the next screen must still be able to ask. */
    @Test
    fun aQuestionLostWithItsScreenCanBeAskedAgain() {
        for (ask in listOf<(AppCompatActivity) -> Unit>({ Online.askAll(it) }, { Online.ask(it, Online.Service.MAP) })) {
            val first = screen()
            ask(first.get())
            shadowOf(Looper.getMainLooper()).idle()
            val lost = ShadowDialog.getLatestDialog()
            first.pause().stop().destroy()
            var on = false
            val second = screen()
            Online.ask(second.get(), Online.Service.MAP) { on = true }
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            assertTrue(dialog !== lost)
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(on && Online.allowed(Online.Service.MAP))
            Online.set(second.get(), Online.Service.MAP, false)
        }
    }

    @Test
    fun oneDialogCoversTheUpdateCheckTooAllOff() {
        val activity = Robolectric.buildActivity(AppCompatActivity::class.java)
            .also { it.get().setTheme(R.style.Theme_RFSentinel) }.setup().get()
        Online.askAll(activity)
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val list = dialog.listView
        assertEquals(Online.Service.entries.size + 1, list.adapter.count)
        assertTrue((0 until list.adapter.count).none { list.isItemChecked(it) })
        val save = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        assertFalse("nothing ticked: nothing to save", save.isEnabled)
        shadowOf(list).performItemClick(0)
        assertTrue(save.isEnabled)
        shadowOf(list).performItemClick(0)
        assertFalse(save.isEnabled)
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(Prefs.updateCheckAsked(activity))
        assertFalse(Prefs.autoUpdateCheck(activity))
    }
}
