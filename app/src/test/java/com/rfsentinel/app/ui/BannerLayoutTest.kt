package com.rfsentinel.app.ui

import android.app.Application
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import com.rfsentinel.app.R
import com.rfsentinel.app.databinding.ActivityMapBinding
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The map's status line at 320 dp with large text, and the Night Drive header under the title bar. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w320dp-h640dp-mdpi")
class BannerLayoutTest {
    private fun context() = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_RFSentinel)

    private fun exactly(px: Int) = View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY)
    private val free = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)

    @Test
    fun theLongStatusLineWrapsInFullAndItsXIsCentred() {
        RuntimeEnvironment.setFontScale(1.5f)
        val b = ActivityMapBinding.inflate(LayoutInflater.from(context()))
        for (text in listOf("Scanning", "Couldn't download the cameras for this area (map server busy or offline) - retrying")) {
            b.statusText.text = text
            b.statusText.setPaddingRelative(12, 8, 48, 8)
            b.statusDismiss.visibility = View.VISIBLE
            val box = b.statusText.parent as View
            box.measure(exactly(300), free)
            box.layout(0, 0, 300, box.measuredHeight)
            val t = b.statusText
            val x = b.statusDismiss
            assertEquals((t.top + t.bottom) / 2.0, (x.top + x.bottom) / 2.0, 1.0)
            assertEquals(t.layout.text.length, t.layout.getLineEnd(t.layout.lineCount - 1))
            assert(t.height >= t.layout.height + t.paddingTop + t.paddingBottom)
        }
    }

    @Test
    fun theMapOffButtonShowsItsWholeTextUnderTheStatusLine() {
        for (scale in listOf(1f, 2f)) {
            RuntimeEnvironment.setFontScale(scale)
            val b = ActivityMapBinding.inflate(LayoutInflater.from(context()))
            b.statusText.text = "Scanning"
            b.mapOffButton.visibility = View.VISIBLE
            b.statusBox.measure(exactly(300), free)
            b.statusBox.layout(0, 0, 300, b.statusBox.measuredHeight)
            val m = b.mapOffButton
            assert(m.top >= (b.statusText.parent as View).bottom && m.height >= 48)
            assertEquals(0, m.layout.getEllipsisCount(m.layout.lineCount - 1))
            assertEquals(m.text.length, m.layout.getLineEnd(m.layout.lineCount - 1))
            assert(m.height >= m.layout.height)
        }
    }

    @Test
    fun nightDriveHeaderGrowsOnlyWhenTheTitleBarLiesOverIt() {
        fun height(topMargin: Int): Int {
            val c = context()
            val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
            val header = ThemeHeaderView(c).apply { style = ThemeHeaderView.Style.HUD }
            box.addView(header)
            box.layoutParams = LinearLayout.LayoutParams(320, -2).apply { this.topMargin = topMargin }
            box.measure(exactly(320), free)
            return header.measuredHeight
        }
        assertEquals(70, height(0))
        assertEquals(92, height(-56))
    }

    /** Paper's title ran under the search and mute buttons: a title level with the bar ends before its buttons. */
    @Test
    fun headerTitlesClearTheTitleBarsButtons() {
        val styles = mapOf(ThemeHeaderView.Style.MASTHEAD to "The RF Sentinel", ThemeHeaderView.Style.BLUEPRINT to "RF SENTINEL",
            ThemeHeaderView.Style.STENCIL to "RF-SENTINEL", ThemeHeaderView.Style.SUNSET to "RF SENTINEL", ThemeHeaderView.Style.CRT to "RFSENTINEL")
        for ((look, text) in styles) {
            val c = context()
            val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
            val header = ThemeHeaderView(c).apply { style = look }
            box.addView(header)
            box.layoutParams = LinearLayout.LayoutParams(320, -2).apply { topMargin = -56 }
            box.measure(exactly(320), free)
            box.layout(0, 0, 320, box.measuredHeight)
            header.draw(android.graphics.Canvas(android.graphics.Bitmap.createBitmap(320, 200, android.graphics.Bitmap.Config.ARGB_8888)))
            assertEquals("$look", 128f, header.topWidth, 0f)
            val w = header.title.measureText(text)
            assert(w > 0 && w <= header.topWidth) { "$look title $w wide, ${header.topWidth} free" }
        }
    }

    @Test
    fun theTrafficLightCardShowsEverySignalInFull() {
        for (scale in listOf(1f, 2f)) {
            RuntimeEnvironment.setFontScale(scale)
            val b = ActivityMapBinding.inflate(LayoutInflater.from(context()))
            b.lightCard.visibility = View.VISIBLE
            b.lightContext.text = "Traffic light · ~120 m"
            b.lightSignals.text = "● Left: red, green in 48 s or more\n● Straight and right: green, 12 s left or more"
            b.statusBox.measure(exactly(300), free)
            b.statusBox.layout(0, 0, 300, b.statusBox.measuredHeight)
            val t = b.lightSignals
            assertEquals(t.text.length, t.layout.getLineEnd(t.layout.lineCount - 1))
            assert(t.height >= t.layout.height && t.bottom <= b.lightCard.height)
        }
    }
}
