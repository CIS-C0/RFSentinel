package com.rfsentinel.app.sdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class P25TurnsTest {
    private val min = 60_000L
    private val a = P25Hunt.Lock(770_000_000L, 0x111)
    private val b = P25Hunt.Lock(155_000_000L, 0x222)
    private val c = P25Hunt.Lock(860_000_000L, 0x333)

    @Test
    fun eachSystemGetsItsTurnLongestAgoFirst() {
        val t = P25Turns()
        t.start(0); t.heard(1, a, listOf(771_000_000L), 0)
        assertFalse(t.due(2 * min, 3 * min))
        assertFalse(t.due(9 * min, 0)) // off
        assertTrue(t.due(3 * min, 3 * min)) // never searched for another one yet
        t.scanned(3 * min)
        assertFalse(t.due(4 * min, 3 * min)) // alone, and searched: stays
        t.start(4 * min); t.heard(2, b, emptyList(), 4 * min)
        t.start(7 * min); t.heard(3, c, emptyList(), 7 * min)
        assertTrue(t.due(10 * min, 3 * min))
        assertEquals(listOf(a, b), t.others())
        t.lost(a)
        assertEquals(listOf(b), t.others())
        t.stay(10 * min)
        assertFalse(t.due(12 * min, 3 * min))
        assertTrue(t.scanDue(18 * min))
    }

    @Test
    fun anotherSiteOfTheSameSystemIsNotAnotherSystem() {
        val t = P25Turns()
        t.start(0); t.heard(1, a, listOf(771_000_000L), 0)
        val site2 = P25Hunt.Lock(772_000_000L, 0x112)
        t.start(min); t.heard(1, site2, emptyList(), min)
        assertEquals(emptyList<P25Hunt.Lock>(), t.others())
        assertEquals(setOf(770_000_000L, 771_000_000L, 772_000_000L), t.channels().toSet())
    }
}
