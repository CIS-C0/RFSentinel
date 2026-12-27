package com.rfsentinel.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.rfsentinel.app.esp.RadarAlert
import com.rfsentinel.app.esp.V1Protocol.Arrow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RadarDisplayViewTest {
    private val ka = RadarAlert("Ka", 34.7, setOf(Arrow.FRONT), 8)

    @Test
    fun theBandTakesTheColourOfItsStrength() {
        assertEquals(RadarDisplayView.levelColor(8), RadarDisplayView.bandColor(ka))
        assertEquals(RadarDisplayView.levelColor(1), RadarDisplayView.bandColor(ka.copy(strength = 1)))
        assertEquals("a laser is always urgent", RadarDisplayView.levelColor(8), RadarDisplayView.bandColor(RadarAlert("Laser", null, emptySet(), 1)))
        assertNotEquals(RadarDisplayView.levelColor(8), RadarDisplayView.bandColor(ka.copy(muted = true)))
    }

    @Test
    fun oneArrowOnly() {
        assertEquals(Arrow.FRONT, RadarDisplayView.arrow(ka.copy(arrows = setOf(Arrow.REAR, Arrow.FRONT))))
        assertEquals(Arrow.REAR, RadarDisplayView.arrow(ka.copy(arrows = setOf(Arrow.REAR))))
        assertNull(RadarDisplayView.arrow(ka.copy(arrows = emptySet())))
    }

    @Test
    fun itFitsANarrowRowAndDrawsEveryKind() {
        val v = RadarDisplayView(ApplicationProvider.getApplicationContext())
        for (a in listOf(ka, ka.copy(arrows = setOf(Arrow.SIDE)), ka.copy(arrows = setOf(Arrow.REAR), muted = true), RadarAlert("MRCD", 24.15, emptySet(), 0), RadarAlert("Laser", null, setOf(Arrow.FRONT), 8)))
            for (room in listOf(120, 600)) {
                v.set(a, small = false)
                v.measure(View.MeasureSpec.makeMeasureSpec(room, View.MeasureSpec.AT_MOST), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                assertTrue("${a.title} ${v.measuredWidth} in $room", v.measuredWidth in 1..room)
                v.layout(0, 0, v.measuredWidth, v.measuredHeight)
                v.draw(Canvas(Bitmap.createBitmap(v.measuredWidth, v.measuredHeight, Bitmap.Config.ARGB_8888)))
            }
    }
}
