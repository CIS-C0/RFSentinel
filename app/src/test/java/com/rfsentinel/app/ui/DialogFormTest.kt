package com.rfsentinel.app.ui

import android.app.Application
import android.content.DialogInterface
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/** The board's WiFi dialog on a small screen, large text, the keyboard open: every field reachable, the buttons on screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DialogFormTest {
    private fun all(v: View): List<View> = listOf(v) + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { all(g.getChildAt(it)) } } ?: emptyList())

    @Test fun theBoardWifiDialogKeepsItsButtonsAndScrollsToEveryField() {
        RuntimeEnvironment.setFontScale(1.5f)
        val activity = Robolectric.buildActivity(SentinelLinkActivity::class.java).setup().get()
        SentinelLinkActivity::class.java.getDeclaredMethod("boardWifi", MaterialButton::class.java).apply { isAccessible = true }
            .invoke(activity, MaterialButton(activity))
        shadowOf(Looper.getMainLooper()).idle()
        // With no network set, the list to choose it from opens over the form.
        val list = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals("Type its name", list.getButton(DialogInterface.BUTTON_NEUTRAL).text.toString())
        list.dismiss()
        val dialog = ShadowDialog.getShownDialogs().filterIsInstance<AlertDialog>().single { d -> all(d.window!!.decorView).any { it is EditText } }
        val decor = dialog.window!!.decorView as ViewGroup
        val height = 380 // about what a keyboard leaves of 640
        decor.measure(View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST))
        decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
        /** What the views around it leave of [view]. */
        fun seen(view: View): Int {
            val r = Rect(0, 0, view.width, view.height); var v = view
            while (v !== decor) {
                val p = v.parent as ViewGroup
                r.offset(v.left - p.scrollX, v.top - p.scrollY)
                if (!r.intersect(0, 0, p.width, p.height)) return 0
                v = p
            }
            return r.height()
        }

        for (b in listOf(DialogInterface.BUTTON_POSITIVE, DialogInterface.BUTTON_NEGATIVE)) dialog.getButton(b).let {
            assertTrue("${it.text}: ${seen(it)} of ${it.height}", it.height > 0 && seen(it) == it.height)
        }
        assertEquals("the keyboard shrinks it", WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
            dialog.window!!.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST)
        val fields = all(decor).filterIsInstance<EditText>()
        assertEquals(2, fields.size)
        for (f in fields) {
            val scroll = generateSequence(f.parent) { it.parent }.filterIsInstance<ScrollView>().firstOrNull()
            scroll?.scrollTo(0, 0)
            scroll?.scrollTo(0, Rect(0, 0, f.width, f.height).also { scroll.offsetDescendantRectToMyCoords(f, it) }.top)
            assertTrue("${f.hint}: ${seen(f)} of ${f.height}", seen(f) >= f.height - 1)
        }
        dialog.dismiss()
    }
}
