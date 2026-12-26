package com.rfsentinel.app.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairListTest {
    private fun PairList<String>.names(now: Long) = now(now).map { it.name }

    @Test
    fun aPhoneShowsOnceAndKeepsItsPlaceAndName() {
        val l = PairList<String>()
        l.heard(1, "addr1", null, -80, 0) // the name comes in a second answer
        l.heard(2, "addr2", "Tablet", -40, 100)
        l.heard(1, "addr1b", "Phone", -50, 200) // a new Bluetooth address, still the same phone
        l.heard(1, "addr1b", null, -51, 300)
        assertEquals(listOf("Phone", "Tablet"), l.names(400))
        assertEquals("addr1b", l.find(1)!!.device)
        assertEquals(-51, l.now(400).first().rssi)
    }

    @Test
    fun aPhoneWhoseScreenWasClosedGoesAway() {
        val l = PairList<String>()
        l.heard(1, "a", "Phone", -50, 0)
        l.heard(2, "b", "Tablet", -50, 5_000)
        assertEquals(listOf("Tablet"), l.names(PairList.GONE_MS + 1))
        assertNull(l.find(1))
    }

    @Test
    fun hostileNamesAndFloodsStaySmall() {
        val l = PairList<String>()
        l.heard(0, "a", "A\u202E\nB\u0000" + "x".repeat(500), -50, 0)
        for (i in 1..1000) l.heard(i, "a", "n$i", -50, 0)
        assertEquals("AB" + "x".repeat(PairList.NAME_MAX - 2), l.names(0).first())
        assertEquals(PairList.MAX, l.now(0).size)
    }

    @Test
    fun theNameFitsTheAdvert() {
        // A scan response holds 31 bytes, 4 of them the field's own.
        assertTrue(MeshCodec.utf8("é".repeat(40), PairList.NAME_MAX).size <= 27)
    }
}
