package com.rfsentinel.app.util

import android.app.Application
import android.content.DialogInterface
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.rfsentinel.app.R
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
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(Prefs.updateCheckAsked(activity))
        assertFalse(Prefs.autoUpdateCheck(activity))
    }
}
