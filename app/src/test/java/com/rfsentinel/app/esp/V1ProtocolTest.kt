package com.rfsentinel.app.esp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V1ProtocolTest {

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    /** A frame from a checksum V1 (origin 0xEA) to everyone (0xD0... here the V1connection, 0xD6). */
    private fun fromV1(id: Int, vararg payload: Int): ByteArray {
        val head = listOf(0xAA, 0xD6, 0xEA, id, payload.size + 1) + payload.toList()
        return bytes(*(head + (head.sum() and 0xFF) + 0xAB).toIntArray())
    }

    @Test fun `start request to a checksum V1 and a plain one`() {
        // AA DA E6 41 01 cs AB, cs = (AA+DA+E6+41+01) & FF = 0xAC
        assertArrayEquals(bytes(0xAA, 0xDA, 0xE6, 0x41, 0x01, 0xAC, 0xAB), V1Protocol.request(V1Protocol.REQ_START_ALERTS, 0xA))
        assertArrayEquals(bytes(0xAA, 0xD9, 0xE6, 0x41, 0x00, 0xAB), V1Protocol.request(V1Protocol.REQ_START_ALERTS, 0x9))
    }

    @Test fun `display frame reads band, arrow, bars and mute`() {
        // Ka + FRONT in image 1, K blinking in image 2 only, 5 bars, not muted.
        val f = V1Protocol.frames(fromV1(0x31, 0, 0, 0x1F, 0x22, 0x04, 0, 0, 0)).single()
        assertTrue(f.fromV1)
        val d = V1Protocol.display(f.payload)!!
        assertEquals(setOf(V1Protocol.Band.KA, V1Protocol.Band.K), d.bands)
        assertEquals(setOf(V1Protocol.Arrow.FRONT), d.arrows)
        assertEquals(5, d.bars)
        assertEquals(false, d.muted)
        assertEquals(80 to "Radar detector: Ka, ahead", RadarAlert.headline(V1Protocol.alerts(d, null)))
    }

    @Test fun `a bad checksum or cut frame is dropped, two frames in one notification are split`() {
        val good = fromV1(0x31, 0, 0, 0, 0, 0, 0, 0, 0)
        val bad = good.copyOf().also { it[it.size - 2] = (it[it.size - 2] + 1).toByte() }
        assertTrue(V1Protocol.frames(bad).isEmpty())
        assertNull(V1Protocol.parse(good.copyOf(good.size - 1)))
        assertEquals(2, V1Protocol.frames(good + good).size)
    }

    @Test fun `alert table comes back together and the priority alert leads`() {
        val table = V1Protocol.AlertTable()
        // 2 alerts: #1 K 24.150 GHz junk, #2 Ka 34.700 GHz priority, rear.
        val a1 = V1Protocol.alert(bytes(0x12, 0x5E, 0x56, 0x90, 0x10, 0x24, 0x40))!!
        val a2 = V1Protocol.alert(bytes(0x22, 0x87, 0x8C, 0x80, 0xB0, 0x82, 0x80))!!
        assertNull(table.feed(a1))
        val t = table.feed(a2)!!
        assertEquals(listOf(24150, 34700), t.map { it.mhz })
        assertEquals(V1Protocol.Band.KA, t[1].band)
        assertEquals(setOf(V1Protocol.Arrow.REAR), t[1].arrows)
        val d = V1Protocol.Display(setOf(V1Protocol.Band.KA), setOf(V1Protocol.Arrow.REAR), 8, muted = true)
        assertEquals(80 to "Radar detector: Ka 34.700 GHz, behind, muted", RadarAlert.headline(V1Protocol.alerts(d, t)))
        // Junk only: nothing to show.
        assertNull(RadarAlert.headline(V1Protocol.alerts(d, listOf(a1))))
        // An empty table ends it.
        assertEquals(emptyList<V1Protocol.Alert>(), table.feed(V1Protocol.alert(bytes(0x00, 0, 0, 0, 0, 0, 0))!!))
    }

    @Test fun `nothing lit means no headline`() {
        assertNull(RadarAlert.headline(V1Protocol.alerts(V1Protocol.Display(emptySet(), emptySet(), 0, false), null)))
        assertNull(RadarAlert.headline(V1Protocol.alerts(null, null)))
    }
}
