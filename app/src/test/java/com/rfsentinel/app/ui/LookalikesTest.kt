package com.rfsentinel.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LookalikesTest {
    private fun row(mac: String, title: String, rssi: Int = -80, alert: Boolean = false) =
        DeviceRow(mac, title, mac, "", "WIFI", 0, if (alert) 1 else null, alert, alert, rssi = rssi)
    private val cams = (1..12).map { row("cam$it", "Wyze camera, hub or recorder", rssi = -90 + it) }
    private val quiet = { r: DeviceRow -> r.highlight == null }

    @Test fun twelveAlikeBecomeOneAndOpenInPlace() {
        val rows = listOf(DeviceRow.header("c", "Cameras · 13"), row("a", "Dashcam")) + cams
        val folded = Lookalikes.fold(rows, emptySet(), quiet)
        assertEquals(listOf("Cameras · 13", "Dashcam", "12 × Wyze camera, hub or recorder"), folded.map { it.title })
        assertEquals("the closest one's signal", -78, folded.last().rssi)
        val open = Lookalikes.fold(rows, setOf(folded.last().mac), quiet)
        assertEquals("nothing is lost", rows.size + 1, open.size)
        assertTrue(open.containsAll(rows))
    }

    @Test fun aFlaggedOneIsNeverFoldedAway() {
        val rows = listOf(row("x", cams[0].title, alert = true)) + cams
        val out = Lookalikes.fold(rows, emptySet(), quiet)
        assertEquals(listOf("x", Lookalikes.ROW + cams[0].title), out.map { it.mac })
    }

    @Test fun aFewStayAsTheyAre() = cams.take(3).let { assertEquals(it, Lookalikes.fold(it, emptySet(), quiet)) }
}
