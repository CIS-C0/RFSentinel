package com.rfsentinel.app.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class FindMyChainTest {

    private val min = 60_000L

    /** One tag hopping to a new address every 4 min while you drive ~1 km per 4 min. */
    @Test
    fun hoppingTagThatTravelsWithYouIsOneClone() {
        val c = FindMyChain()
        var found: FindMyChain.Clone? = null
        for (hop in 0 until 6) for (s in 0 until 4) {
            val t = (hop * 4 + s) * min
            found = found ?: c.heard("mac$hop", 0x10, -60, t, 45.0 + (hop * 4 + s) * 0.0025, 0.0)
        }
        assertNotNull(found)
        assertEquals(listOf("mac0", "mac1", "mac2", "mac3"), found!!.addresses.take(4))
    }

    @Test
    fun strangersTagsAtOnePlaceAreNotAChain() {
        val c = FindMyChain()
        for (i in 0 until 30) assertNull(c.heard("m$i", 0x10, -60, i * 2 * min, 45.0, 0.0))
    }

    @Test
    fun twoCandidatesMeansNoLink() {
        val c = FindMyChain(minAddresses = 2, minPlaces = 1, minSpanMs = 0)
        c.heard("a", 0x10, -60, 0, 45.0, 0.0)
        c.heard("b", 0x10, -62, 0, 45.0, 0.0)
        assertNull(c.heard("new", 0x10, -61, 5_000, 45.0, 0.0)) // a crowd: can't say which one it continues
    }

    @Test
    fun differentStatusByteIsAnotherTag() {
        val c = FindMyChain(minAddresses = 2, minPlaces = 1, minSpanMs = 0)
        c.heard("a", 0x10, -60, 0, 45.0, 0.0)
        assertNull(c.heard("b", 0x50, -60, 5_000, 45.0, 0.0))
    }
}
