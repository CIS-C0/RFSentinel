package com.rfsentinel.app.ui

import android.app.Application
import android.view.View
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import com.rfsentinel.app.R
import com.rfsentinel.app.data.DetectionEntity
import com.rfsentinel.app.online.WazePolice
import com.rfsentinel.app.util.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Settings › Appearance › List size: what each size shows, for alerting rows too, and sizes switching back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ListSizeTest {
    private lateinit var activity: AppCompatActivity
    private lateinit var parent: FrameLayout

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(AppCompatActivity::class.java).create().get()
        activity.setTheme(R.style.Theme_RFSentinel)
        parent = FrameLayout(activity)
    }

    private fun row(highlight: Int? = null, tag: String? = "BODY CAM · strong 90%") = DeviceRow(
        mac = "00:25:DF:12:34:56", title = "Axon body camera", subtitle = "00:25:DF:12:34:56 · Axon", meta = "-62 dBm · 12 s ago",
        tag = tag, tagColor = 0xFF1E88E5.toInt(), highlight = highlight, flashing = false, bold = false, heardByPhone = true, confidence = 90
    )

    /** An ordinary device from a linked phone. */
    private fun quiet(age: String = "2s ago", mac: String = "00:25:DF:12:34:56") = DeviceRow(
        mac = mac, title = "Kitchen camera with quite a long name", subtitle = "$mac · Some Maker Inc",
        meta = "Nearby -73 dBm · $age · Wyze camera, hub or recorder", tag = "WIFI", tagColor = DeviceRows.WIFI_TAG_COLOR, highlight = null,
        flashing = false, bold = false, heardByPeer = "PHONE-A146U · internet", rssi = -73
    )

    private fun height(h: DeviceAdapter.VH, widthDp: Int): Int {
        val w = (widthDp * activity.resources.displayMetrics.density).toInt()
        h.itemView.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        h.itemView.layout(0, 0, w, h.itemView.measuredHeight)
        return h.itemView.measuredHeight
    }

    private fun bind(adapter: DeviceAdapter, r: DeviceRow, holder: DeviceAdapter.VH? = null): DeviceAdapter.VH {
        adapter.submitList(listOf(r))
        val h = holder ?: adapter.onCreateViewHolder(parent, 0) as DeviceAdapter.VH
        adapter.onBindViewHolder(h, 0)
        return h
    }

    @Test
    fun regularKeepsEveryLine() {
        val h = bind(DeviceAdapter({}, {}), row())
        assertEquals(View.VISIBLE, h.binding.tagText.visibility)
        assertEquals("-62 dBm · 12 s ago", h.binding.factsText.text.toString())
        assertEquals("Axon body camera", h.binding.titleText.text.toString())
        assertTrue(h.binding.sourceText.text.toString().endsWith("00:25:DF:12:34:56 · Axon"))
    }

    @Test
    fun compactPutsTheTagInTheTitle() {
        val a = DeviceAdapter({}, {}).apply { size = Prefs.ListSize.COMPACT }
        val h = bind(a, row())
        assertEquals(View.GONE, h.binding.tagText.visibility)
        assertTrue(h.binding.titleText.text.toString().contains("BODY CAM · strong 90%"))
        assertTrue(h.binding.titleText.text.toString().endsWith("Axon body camera"))
        assertEquals(View.VISIBLE, h.binding.sourceText.visibility)
        assertEquals(1, h.binding.titleText.maxLines)
    }

    @Test
    fun denseMergesAddressAndDetails() {
        val a = DeviceAdapter({}, {}).apply { size = Prefs.ListSize.DENSE }
        val h = bind(a, row())
        assertEquals(View.GONE, h.binding.sourceText.visibility)
        val line = h.binding.factsText.text.toString()
        assertTrue(line, line.startsWith("INTERNAL") && line.contains("-62 dBm") && line.endsWith("00:25:DF:12:34:56 · Axon"))
        assertEquals(1, h.binding.factsText.maxLines)
        assertTrue(h.binding.rowBox.minimumHeight >= (48 * activity.resources.displayMetrics.density).toInt())
    }

    @Test
    fun theDirectionComesFirstAtEverySize() {
        val r = row(highlight = 0xFFD0503C.toInt()).copy(badges = listOf("▲ AHEAD 82%" to 0xFFA85B00.toInt(), "STILL" to 0xFF555555.toInt()))
        for (size in Prefs.ListSize.entries) {
            val facts = bind(DeviceAdapter({}, {}).apply { this.size = size }, r).binding.factsText.text.toString().trim()
            // Before the other facts: never at an end that is cut off.
            assertTrue(facts, facts.startsWith("▲ AHEAD 82%") && facts.contains("STILL") && facts.contains("-62 dBm"))
        }
        // Gone from the row again, nothing of it stays.
        val h = bind(DeviceAdapter({}, {}), r); bind(DeviceAdapter({}, {}).also { it.onCreateViewHolder(parent, 0) }, row(), h)
        assertFalse(h.binding.factsText.text.contains("AHEAD"))
    }

    @Test
    fun alertingRowTakesTheSizeToo() {
        val a = DeviceAdapter({}, {}).apply { size = Prefs.ListSize.DENSE }
        val h = bind(a, row(highlight = 0xFFD0503C.toInt()))
        assertEquals(View.GONE, h.binding.tagText.visibility)
        assertEquals(View.GONE, h.binding.sourceText.visibility)
        assertTrue(h.binding.titleText.text.toString().endsWith("Axon body camera"))
    }

    @Test
    fun recycledRowGoesBackToRegular() {
        val a = DeviceAdapter({}, {}).apply { size = Prefs.ListSize.DENSE }
        val h = bind(a, row())
        a.size = Prefs.ListSize.REGULAR
        bind(a, row(), h)
        assertEquals(View.VISIBLE, h.binding.sourceText.visibility)
        assertEquals(View.VISIBLE, h.binding.tagText.visibility)
        assertEquals(2, h.binding.titleText.maxLines)
        assertEquals(activity.resources.getDimension(R.dimen.text_subtitle), h.binding.titleText.textSize, 0.01f)
    }

    @Test
    fun aQuietRowKeepsItsTagInItsLineAndItsHeight() {
        val a = DeviceAdapter({}, {}).apply { visual = true }
        val h = bind(a, quiet())
        assertEquals("no line of its own for the radio", View.GONE, h.binding.tagText.visibility)
        val facts = h.binding.factsText.text.toString()
        assertTrue(facts, facts.startsWith("WIFI") && facts.contains("Nearby · 2s ago"))
        assertTrue("the number is under the bars, once", "-73" !in facts && h.binding.signalText.text.toString() == "-73")
        assertTrue(h.binding.sourceText.text.toString().startsWith("VIA PHONE-A146U · INTERNET"))
        for (dp in listOf(296, 336, 600)) {
            val before = height(bind(a, quiet(), h), dp)
            for (age in listOf("now", "59s ago", "12 min ago")) assertEquals("$dp dp, $age", before, height(bind(a, quiet(age), h), dp))
            assertTrue("the words stop before the signal", (h.binding.factsText.parent as View).right <= h.binding.signalBox.left)
        }
    }

    @Test
    fun thePictureStandsForTheRadioInVisualStyleOnly() {
        val r = quiet().copy(icon = R.drawable.ic_row_wifi)
        val h = bind(DeviceAdapter({}, {}).apply { visual = true }, r)
        assertEquals(View.VISIBLE, h.binding.kindIcon.visibility)
        assertEquals("WIFI", h.binding.kindIcon.contentDescription)
        assertTrue("WIFI" !in h.binding.factsText.text.toString())
        val text = bind(DeviceAdapter({}, {}), r)
        assertEquals(View.GONE, text.binding.kindIcon.visibility)
        assertTrue(text.binding.factsText.text.toString().startsWith("WIFI"))
    }

    @Test
    fun theTimeSitsUnderTheSignalAndIsNeverLost() {
        val r = quiet("12s ago").copy(ageSec = 12)
        val h = bind(DeviceAdapter({}, {}).apply { visual = true }, r)
        assertEquals("12s", h.binding.ageText.text.toString())
        assertFalse("12s ago" in h.binding.factsText.text)
        // Text style and Dense have no place for it there: it stays in the line.
        assertTrue("12s ago" in bind(DeviceAdapter({}, {}), r).binding.factsText.text)
        val dense = bind(DeviceAdapter({}, {}).apply { visual = true; size = Prefs.ListSize.DENSE }, r)
        assertTrue("12s ago" in dense.binding.factsText.text)
        assertEquals(View.GONE, dense.binding.ageText.visibility)
    }

    @Test
    fun aRowFadesAsItGoesQuiet() {
        assertEquals(1f, DeviceRows.freshness(0, false), 0f)
        assertTrue(DeviceRows.freshness(15, false) < DeviceRows.freshness(15, true))
        assertEquals("never gone", 0.35f, DeviceRows.freshness(600, false), 0f)
    }

    @Test
    fun internalShowsOnlyWhenItTellsSomethingApart() {
        val a = DeviceAdapter({}, {}).apply { phoneLabel = false }
        assertFalse("INTERNAL" in bind(a, row()).binding.sourceText.text)
        val b = DeviceAdapter({}, {}).apply { phoneLabel = false }
        assertTrue("INTERNAL" in bind(b, row().copy(heardByEsp = true)).binding.sourceText.text)
    }

    @Test
    fun aRowDoesNotRepeatItsTitle() {
        assertTrue(DeviceRows.repeats("Axon body camera", "Axon Enterprise, Inc."))
        assertTrue(DeviceRows.repeats("Flock Safety camera", "Flock Safety"))
        assertFalse(DeviceRows.repeats("Mobile printer", "Zebra Technologies"))
        assertFalse(DeviceRows.repeats("Axon body camera", null))
    }

    @Test
    fun aFoldedRowKeepsItsArrowInEverySize() {
        val fold = Lookalikes.fold(List(5) { quiet(mac = "00:25:DF:00:00:0$it") }, emptySet()) { true }.single()
        for (size in Prefs.ListSize.entries) {
            val h = bind(DeviceAdapter({}, {}).apply { this.size = size }, fold)
            assertTrue(size.name, h.binding.titleText.text.toString().startsWith("▸"))
            assertTrue(size.name, "VIA PHONE-A146U · INTERNET" in h.binding.factsText.text.toString() + h.binding.sourceText.text)
        }
    }

    @Test
    fun historyDenseMergesTheLines() {
        val a = DetectionAdapter({}).apply { size = Prefs.ListSize.DENSE }
        a.submitList(listOf(DetectionEntity(mac = "00:25:DF:12:34:56", label = "Axon body camera", category = "BODY_CAM",
            confidence = 90, rssi = -62, timestamp = 1_700_000_000_000L, source = "BLE")))
        val h = a.onCreateViewHolder(parent, 0)
        a.onBindViewHolder(h, 0)
        assertEquals(View.GONE, h.binding.macText.visibility)
        assertTrue(h.binding.metaText.text.toString().startsWith("00:25:DF:12:34:56"))
        a.size = Prefs.ListSize.REGULAR
        a.onBindViewHolder(h, 0)
        assertEquals(View.VISIBLE, h.binding.macText.visibility)
        assertFalse(h.binding.metaText.text.toString().startsWith("00:25:DF:12:34:56"))
    }

    @Test
    fun aReusedRowIsBoldOnlyWhenItsNewDeviceIs() {
        val h = bind(DeviceAdapter({}, {}), row().copy(bold = true))
        // The test fonts only know their style, not isBold; without a bold font Android thickens the plain one.
        fun bold() = h.binding.titleText.let { ((it.typeface?.style ?: 0) and android.graphics.Typeface.BOLD) != 0 || it.paint.isFakeBoldText }
        assertTrue(bold())
        // A second list, as submitList only applies its first rows at once; it needs a row of its own to be set up.
        val second = DeviceAdapter({}, {}).apply { onCreateViewHolder(parent, 0) }
        bind(second, row().copy(mac = "00:25:DF:12:34:57"), h)
        assertFalse(bold())
    }

    @Test
    fun flashIsOneBeatFromTheClock() {
        val low = 0x26D0503C; val high = 0xE6D0503C.toInt()
        assertEquals(low, DeviceAdapter.flashColor(low, high, 0))
        assertEquals(high, DeviceAdapter.flashColor(low, high, DeviceAdapter.FLASH_MS))
        assertEquals(low, DeviceAdapter.flashColor(low, high, 2 * DeviceAdapter.FLASH_MS))
        // Rising and falling meet at the same shade; any row at the same moment gets the same one.
        assertEquals(DeviceAdapter.flashColor(low, high, 200), DeviceAdapter.flashColor(low, high, 2 * DeviceAdapter.FLASH_MS - 200))
        assertEquals(DeviceAdapter.flashColor(low, high, 1_700_000_000_123L), DeviceAdapter.flashColor(low, high, 1_700_000_000_123L))
        val mid = DeviceAdapter.flashColor(low, high, DeviceAdapter.FLASH_MS / 2)
        assertTrue(mid != low && mid != high)
    }

    @Test
    fun wazeRowSaysHowLongAgoAndHowManyReports() {
        val now = 1_700_000_000_000L
        fun r(published: Long?, thumbs: Int) = WazePolice.Report("a", 0.0, 0.0, published, null, null, thumbs, null)
        assertEquals("12 min ago · 3 reports", WazePolice.reportsText(r(now - 12 * 60_000, 2), now))
        assertEquals("just now · 1 report", WazePolice.reportsText(r(now - 20_000, 0), now))
        assertEquals("1 h 5 min ago · 1 report", WazePolice.reportsText(r(now - 65 * 60_000, 0), now))
        // No time from Waze: left out rather than a wrong "just now".
        assertEquals("2 reports", WazePolice.reportsText(r(null, 1), now))
        // A clock a little ahead of the phone's.
        assertEquals("just now · 1 report", WazePolice.reportsText(r(now + 30_000, 0), now))
    }
}
