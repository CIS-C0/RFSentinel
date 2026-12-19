package com.rfsentinel.app.online

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FaaTfrTest {

    private fun avx(body: String) = "<Avx>$body</Avx>"

    @Test
    fun listGivesIdsAndTypes() {
        val l = FaaTfr.parseList("""[{"notam_id":"6/3916","type":"VIP","facility":"ZLA"},{"type":"x"}]""")
        assertEquals(listOf("6/3916" to "VIP"), l)
    }

    @Test
    fun circleAndPolygonAreas() {
        val xml = "<txtLocalName>Test VIP</txtLocalName><dateExpire>2026-12-22T22:00:00</dateExpire>" +
            "<valDistVerUpper>180</valDistVerUpper><uomDistVerUpper>FL</uomDistVerUpper>" +
            "<Abd>" + avx("<codeType>CIR</codeType><geoLat>32.5N</geoLat><geoLong>117.25W</geoLong><valRadiusArc>5.0</valRadiusArc><uomRadiusArc>NM</uomRadiusArc>") + "</Abd>" +
            "<Abd>" + listOf("25.9N" to "097.1W", "26.0N" to "097.2W", "26.1N" to "096.9W").joinToString("") { (a, o) ->
                avx("<codeType>GRC</codeType><geoLat>$a</geoLat><geoLong>$o</geoLong>") } + "</Abd>"
        val t = FaaTfr.parseDetail("6/3916", "VIP", xml)
        assertEquals("Test VIP", t.name)
        assertEquals("180 FL", t.upper)
        assertTrue(t.security)
        assertEquals(2, t.areas.size)
        val (lat, lon) = t.areas[0][0]
        assertEquals(32.5 + 5 * 1852 / 111_320.0, lat, 0.01) // first circle point is due north, 5 NM out
        assertEquals(-117.25, lon, 0.01)
        assertEquals(listOf(25.9 to -97.1, 26.0 to -97.2, 26.1 to -96.9), t.areas[1])
    }

    @Test
    fun clockwiseArcBulgesOutward() {
        // Square-ish corner with an arc from north of the centre to east of it, clockwise: passes north-east.
        val xml = "<Abd>" +
            avx("<codeType>CWA</codeType><geoLat>1.0N</geoLat><geoLong>0.0E</geoLong><geoLatArc>0.0N</geoLatArc><geoLongArc>0.0E</geoLongArc><valRadiusArc>111.32</valRadiusArc><uomRadiusArc>KM</uomRadiusArc>") +
            avx("<codeType>GRC</codeType><geoLat>0.0N</geoLat><geoLong>1.0E</geoLong>") +
            avx("<codeType>GRC</codeType><geoLat>0.0N</geoLat><geoLong>0.0E</geoLong>") + "</Abd>"
        val ring = FaaTfr.parseDetail("x", "SPECIAL", xml).areas.single()
        val mid = ring[ring.size / 2 - 1]
        assertTrue("arc point $mid should be north-east", mid.first > 0.5 && mid.second > 0.5)
    }
}
