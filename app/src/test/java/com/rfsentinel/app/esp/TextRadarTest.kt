package com.rfsentinel.app.esp

import com.rfsentinel.app.esp.V1Protocol.Arrow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Vectors are captured messages from the community protocol notes. */
class TextRadarTest {

    private fun alerts(text: String) = TextRadar.alerts(text.toByteArray())

    private fun one(text: String) = alerts(text)!!.single()

    @Test fun `names tell the brands apart`() {
        for (n in listOf("R4@0a", "R4W@1F", "R4w@1F", "R8@22", "R8W@C3", "R9W@44")) assertEquals(n, TextRadar.Brand.UNIDEN, TextRadar.brand(n))
        assertEquals(TextRadar.Brand.RADENSO, TextRadar.brand("DS1@7B"))
        for (n in listOf(null, "", "R8", "R8W@", "R8W@123", "DS1 7B", "V1C-LE")) assertNull(n, TextRadar.brand(n))
    }

    @Test fun `every band`() {
        assertEquals(RadarAlert("Ka", 34.676, setOf(Arrow.REAR), 8), one("1,00,KA,8,160,34.6760,R,1&0&0&0"))
        assertEquals(RadarAlert("K", 24.152, setOf(Arrow.SIDE), 8), one("1,00,K,8,164,24.1520,S,1&0&0&0"))
        assertEquals(RadarAlert("MRCD", 24.082, setOf(Arrow.REAR), 4), one("1,00,MRCD,4,43,24.0820,R,1&0&0&0"))
        assertEquals(RadarAlert("X", 10.523, setOf(Arrow.FRONT), 1), one("1,00,X,1,0,10.5230,F,1,&0&0&0"))
        // Laser: field 5 is the gun, never a frequency.
        assertEquals(RadarAlert("Laser", null, setOf(Arrow.FRONT), 5), alerts("1,01,LASER,5,127,16,F,1,0&0&0&0&0&0&0&0")!!.single())
        // A frequency outside its band is not shown.
        assertNull(one("1,00,K,5,1,34.7000,F,1&0&0&0").ghz)
    }

    @Test fun `mute values`() {
        fun state(a: RadarAlert) = a.muted to a.quiet
        assertEquals(false to false, state(one("1,00,K,5,119,24.2010,0,1&0&0&0")))
        assertEquals(true to false, state(one("1,00,K,5,119,24.2010,0,2&0&0&0")))
        assertEquals(true to true, state(one("0&0&0&0&1,00,K,2,81,24.1240,R,3,&0&0&0")))
        assertEquals(true to true, state(one("1,00,K,5,106,24.1510,0,4&0&0&0")))
        assertEquals(true to true, state(one("1,00,K,5,119,24.2010,0,5&0&0&0")))
        assertEquals(true to true, state(one("1,00,K,5,153,24.2000,F,6,&0&0&0&0&0&0&0")))
    }

    @Test fun `no direction, and several signals keep their own values`() {
        assertEquals(emptySet<Arrow>(), one("1,00,KA,5,122,34.6760,0,1&0&0&0").arrows)
        val three = alerts("1,01,LASER,8,165,1,0,1&1,00,KA,8,165,34.6750,S,1&1,00,K,8,164,24.1500,S,1&0")!!
        assertEquals(listOf("Laser", "Ka", "K"), three.map { it.band })
        assertEquals(listOf(null, 34.675, 24.150), three.map { it.ghz })
        // Two K signals on an R8w stay two.
        assertEquals(listOf(24.115, 24.150), alerts("1,00,K,8,136,24.1150,R,1&1,00,K,8,136,24.1500,R,1&0&0")!!.map { it.ghz })
    }

    @Test fun `R9w front and rear copies are one signal, muted only if every copy is`() {
        val ka = one2("1,00,KA,1,22,34.6740,R,2,&1,00,KA,1,22,34.6740,R,1&0&0&1,00,KA,1,39,34.6740,R,2,&0&0&0")
        assertEquals(listOf(RadarAlert("Ka", 34.674, setOf(Arrow.REAR), 1)), ka)
        // 1 MHz apart across the groups is one, the strongest kept.
        assertEquals(listOf(34.675), one2("1,00,KA,1,22,34.6740,R,1,&1,00,KA,1,22,34.6740,R,1&0&0&1,00,KA,1,49,34.6750,R,1,&0&0&0").map { it.ghz })
        val mixed = one2("1,00,KA,3,91,34.6750,F,3,&1,00,K,2,91,24.1410,F,1&0&0&1,00,KA,2,57,34.6750,F,1,&1,00,KA,2,57,34.6750,F,1&0&0")
        assertEquals(listOf("Ka", "K"), mixed.map { it.band })
        assertEquals(listOf(false, false), mixed.map { it.muted })
        val k = one2("1,00,K,2,65,24.1410,R,3,&1,00,K,2,65,24.1410,R,1&0&0&1,00,KA,2,57,34.6750,R,1,&0&0&0")
        assertEquals(listOf("K", "Ka"), k.map { it.band }.sorted())
    }

    private fun one2(text: String) = alerts(text)!!

    @Test fun `Radenso DS1`() {
        assertEquals(RadarAlert("K", 24.151, emptySet(), 5), one("1,00,K,5,102,24.1510,0,1&0&0&0"))
        assertEquals(RadarAlert("Ka", 34.676, emptySet(), 5, muted = true, quiet = true), one("1,00,KA,5,116,34.6760,0,3&0&0&0"))
        assertEquals(RadarAlert("Laser", null, emptySet(), 5), one("1,00,LASER,5,0,00.0000,0,1&0&0&0"))
    }

    @Test fun `all clear for four and eight slots, trailing NULs trimmed`() {
        assertEquals(emptyList<RadarAlert>(), alerts("0&0&0&0"))
        assertEquals(emptyList<RadarAlert>(), alerts("0&0&0&0&0&0&0&0"))
        assertEquals(emptyList<RadarAlert>(), alerts("0&0&0&0\u0000\u0000"))
    }

    @Test fun `cut, garbage and other messages are not an all clear`() {
        val whole = "1,00,KA,8,160,34.6760,R,1&0&0&0"
        for (i in 0 until whole.length) assertNull("cut at $i", alerts(whole.take(i)))
        for (t in listOf("R,1&0&0&0", "12.6&0&0,0,0,D&0&0&C&D", "RDrespACK", "&&&", "1,00,K,x,1,24.1,F,1&0&0&0", "1,00,K,5,1,NaN,F,1&0&0&0"))
            assertNull(t, alerts(t))
        assertNull(TextRadar.alerts(ByteArray(240) { 0xFF.toByte() }))
        // Two messages run together.
        assertNull(alerts(whole + whole))
    }
}
