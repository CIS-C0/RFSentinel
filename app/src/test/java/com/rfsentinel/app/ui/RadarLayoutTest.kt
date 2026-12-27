package com.rfsentinel.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import com.rfsentinel.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RadarLayoutTest {
    @Test
    fun seventyDotsKeepApart() {
        val taken = ArrayList<FloatArray>()
        for (i in 0 until 70) {
            val r = RadarLayout.fraction(-55 - i * 7 % 40)
            taken += floatArrayOf(RadarLayout.freeAngle(RadarLayout.startAngle("5A:00:00:00:00:$i"), r, taken), r)
        }
        val xy = taken.map { (a, r) -> r * cos(Math.toRadians(a.toDouble())) to r * sin(Math.toRadians(a.toDouble())) }
        val touching = xy.indices.sumOf { i -> (0 until i).count { j -> hypot(xy[i].first - xy[j].first, xy[i].second - xy[j].second) < 0.05 } }
        assertEquals(0, touching)
    }

    @Test
    fun alikeAddressesFillTheCircleEvenly() {
        for (n in listOf(8, 24, 70)) {
            val taken = ArrayList<FloatArray>()
            for (i in 0 until n) {
                val r = RadarLayout.fraction(-55 - i * 7 % 40)
                taken += floatArrayOf(RadarLayout.freeAngle(RadarLayout.startAngle("5A:00:00:00:00:$i"), r, taken), r)
            }
            for (quarter in 0 until 4) {
                val share = taken.count { (it[0] / 90f).toInt() == quarter } * 4f / n
                assertTrue("$n dots, quarter $quarter holds $share of its share", share in 0.7f..1.3f)
            }
        }
    }

    @Test
    fun aLoneDotStaysWhereItsAddressPutsIt() =
        assertEquals(123f, RadarLayout.freeAngle(123f, 0.5f, emptyList()), 0f)

    @Test
    fun labelsStayInsideAndOffEachOther() {
        val room = RectF(0f, 0f, 300f, 300f)
        val placed = ArrayList<RectF>()
        // Four alerts nearly on top of each other, and one at the right edge.
        for ((x, y) in listOf(150f to 150f, 152f to 153f, 149f to 148f, 151f to 150f, 295f to 20f)) {
            val box = RectF()
            if (RadarLayout.label(x, y, 90f, 30f, 11f, 0, room, placed, placed.size, box) >= 0) placed += box
        }
        assertTrue("${placed.size}", placed.size >= 4)
        for (i in placed.indices) {
            assertTrue(room.contains(placed[i]))
            for (j in 0 until i) assertTrue(!RectF.intersects(placed[i], placed[j]))
        }
    }

    @Test
    fun aLabelKeepsItsSide() =
        assertEquals(2, RadarLayout.label(150f, 150f, 90f, 30f, 11f, 2, RectF(0f, 0f, 300f, 300f), emptyList(), 0, RectF()))

    @Test
    fun aLabelBetweenDotsMovesBesideThem() {
        // Small phone: an alert above the signal, one on each side and you below it.
        val dots = listOf(160f to 391f, 233f to 398f, 103f to 423f, 160f to 461f).map { (x, y) -> RectF(x - 9, y - 9, x + 9, y + 9) }
        val box = RectF()
        assertEquals(4, RadarLayout.label(160f, 411f, 105f, 34f, 11f, 0, RectF(4f, 4f, 316f, 600f), dots, dots.size, box))
        assertTrue(dots.none { RectF.intersects(it, box) })
    }

    @Test
    fun aRadarDetectorsArrowsGoToTheirSideOfTheCar() {
        val f = com.rfsentinel.app.esp.V1Protocol.Arrow.FRONT; val s = com.rfsentinel.app.esp.V1Protocol.Arrow.SIDE; val r = com.rfsentinel.app.esp.V1Protocol.Arrow.REAR
        assertEquals(listOf(0f), RadarLayout.sideAngles(setOf(f), 0))
        assertEquals("which side isn't known: both", listOf(90f, -90f), RadarLayout.sideAngles(setOf(s), 0))
        assertEquals(listOf(0f, 180f), RadarLayout.sideAngles(setOf(r, f), 0))
        assertEquals(emptyList<Float>(), RadarLayout.sideAngles(emptySet(), 0))
        // The next ones on the same side stay on it, apart from each other.
        assertEquals(3, (0..2).map { RadarLayout.sideAngles(setOf(r), it).single() }.onEach { assertTrue("$it", it in 140f..220f) }.toSet().size)
    }

    /** A signal ahead is above the centre, one behind below, and "to the side" can be tapped on both sides. */
    @Test
    fun aRadarDetectorsSignalIsTappedOnItsSide() {
        val activity = Robolectric.buildActivity(AppCompatActivity::class.java).create().get()
        activity.setTheme(R.style.Theme_RFSentinel)
        val radar = RadarView(activity)
        radar.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY))
        radar.layout(0, 0, 400, 400)
        fun blip(a: com.rfsentinel.app.esp.V1Protocol.Arrow) = RadarView.Blip(a.name, -60, 0xFFB3261E.toInt(), true, null,
            source = RadarView.Source.DETECTOR, radar = com.rfsentinel.app.esp.RadarAlert("Ka", 34.7, setOf(a), 7))
        radar.setBlips(com.rfsentinel.app.esp.V1Protocol.Arrow.entries.map(::blip))
        radar.draw(Canvas(Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)))
        var hit: String? = null
        radar.onBlipClick = { hit = it.mac }
        fun tap(x: Float, y: Float): String? { hit = null; radar.onTouchEvent(MotionEvent.obtain(0, 0, MotionEvent.ACTION_UP, x, y, 0)); return hit }
        val r = 180 * RadarLayout.fraction(-60)
        assertEquals("FRONT", tap(200f, 185f - r)); assertEquals("REAR", tap(200f, 185f + r))
        assertEquals("SIDE", tap(200f + r, 185f)); assertEquals("SIDE", tap(200f - r, 185f))
    }

    /** Draws a crowd at several sizes, large text too, and a tap on an alert opens it, not an ordinary dot beside it. */
    @Test
    fun aCrowdDrawsAndAnAlertIsTappedFirst() {
        val activity = Robolectric.buildActivity(AppCompatActivity::class.java).create().get()
        activity.setTheme(R.style.Theme_RFSentinel)
        val radar = RadarView(activity)
        val blips = List(70) { RadarView.Blip("5A:00:00:00:00:$it", -40 - it % 60, 0, false, null, source = RadarView.Source.entries[it % 3]) } +
            RadarView.Blip("alert", -30, 0xFFB3261E.toInt(), true, "Axon body camera", bearing = 90f, distanceM = 20f, trend = 1) +
            RadarView.Blip("lost", -70, 0xFFB3261E.toInt(), true, "Some very long name of police equipment") +
            RadarView.Blip("cam", -60, 0xFFB3261E.toInt(), false, "Speed camera", 200f, 300f, source = RadarView.Source.CAMERA, facing = 20f)
        for ((w, h) in listOf(320 to 480, 400 to 150, 700 to 260)) {
            radar.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            radar.layout(0, 0, w, h)
            radar.setBlips(blips)
            radar.draw(Canvas(Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)))
        }
        assertTrue(radar.contentDescription.toString(), "Axon body camera ~20 m E · getting closer" in radar.contentDescription)
        var hit: String? = null
        radar.onBlipClick = { hit = it.mac }
        // Its dot is 8 % of the radius right of the centre: a tap in the middle is within reach.
        val t = MotionEvent.obtain(0, 0, MotionEvent.ACTION_UP, 350f, 115f, 0)
        radar.onTouchEvent(t)
        assertEquals("alert", hit)
    }
}
