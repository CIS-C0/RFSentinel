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
        assertEquals(rows.map { it.mac }, open.map { it.mac } - folded.last().mac)
        assertEquals("only the alike ones are set in", cams.map { it.mac }, open.filter { it.inFold }.map { it.mac })
    }

    @Test fun aFlaggedOneIsNeverFoldedAway() {
        val rows = listOf(row("x", cams[0].title, alert = true)) + cams
        val out = Lookalikes.fold(rows, emptySet(), quiet)
        assertEquals(listOf("x", Lookalikes.ROW + cams[0].title), out.map { it.mac })
    }

    @Test fun aFewStayAsTheyAre() = cams.take(3).let { assertEquals(it, Lookalikes.fold(it, emptySet(), quiet)) }

    private fun where(vararg peers: String?) = Lookalikes.fold(peers.mapIndexed { i, p -> cams[i].copy(heardByPeer = p, heardByPhone = p == null) },
        emptySet(), quiet).single().let { r -> r.badges.map { it.first } to r.heardByPhone }

    @Test fun aFoldSaysWhereItsDevicesWereHeard() {
        val net = "Pixel 7 · internet"
        assertEquals(listOf("VIA PIXEL 7 · INTERNET") to false, where(net, net, net, net))
        assertEquals(listOf("3 OF 5 VIA PIXEL 7 · INTERNET") to true, where(net, null, net, net, null))
        assertEquals("one phone, two ways", listOf("VIA PIXEL 7") to false, where(net, "Pixel 7 · mesh", net, net))
        assertEquals(listOf("3 OF 4 VIA 2 LINKED PHONES") to true, where(net, "Pixel 9", net, null))
        assertEquals(emptyList<String>() to true, where(null, null, null, null))
    }
}
