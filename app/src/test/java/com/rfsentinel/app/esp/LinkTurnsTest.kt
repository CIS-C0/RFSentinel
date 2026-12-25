package com.rfsentinel.app.esp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkTurnsTest {
    private val gap = LinkTurns.GAP_MS

    @Test fun oneAtATimeInTheOrderChosen() {
        val t = LinkTurns()
        t.add("a", 0); t.add("b", 0); t.add("c", 0)
        assertEquals("a", t.next(0))
        assertNull(t.next(5_000)) // a is at it, whatever the time
        assertNull(t.wait(5_000))
        t.connected("a", 5_000)
        assertNull(t.next(5_000))
        assertEquals(gap, t.wait(5_000))
        assertEquals("b", t.next(5_000 + gap))
        t.connected("b", 6_500)
        assertEquals("c", t.next(6_500 + gap))
        t.connected("c", 9_000)
        assertNull(t.wait(1_000_000)) // all connected: nothing to do
    }

    @Test fun aMissingBoardWaitsLongerAndNeverHoldsTheOthersUp() {
        val t = LinkTurns()
        t.add("gone", 0); t.add("here", 0)
        assertEquals("gone", t.next(0))
        assertTrue(t.othersDue("gone", 15_000))
        assertEquals(2_000L, t.failed("gone", 15_000))
        assertEquals("here", t.next(17_500)) // both are due: the one that didn't fail first
        t.connected("here", 18_000)
        var now = 20_000L
        val waits = (1..6).map { assertEquals("gone", t.next(now)); t.failed("gone", now).also { w -> now += w + gap } }
        assertEquals(listOf(2_000L, 10_000L, 20_000L, 40_000L, 60_000L, 60_000L), waits)
        assertTrue(!t.othersDue("gone", now)) // the connected one isn't waiting
    }

    @Test fun aLinkThatHeldStartsOverOneThatDropsAtOnceDoesNot() {
        val t = LinkTurns()
        t.add("a", 0)
        repeat(4) { i -> assertEquals("a", t.next(i * 100_000L)); t.failed("a", i * 100_000L) }
        t.next(400_000); t.connected("a", 400_000)
        assertEquals(40_000L, t.failed("a", 401_000).also { assertEquals(60_000L, LinkTurns.delay(6)) })
        t.next(500_000); t.connected("a", 500_000)
        assertEquals(2_000L, t.failed("a", 500_000 + LinkTurns.STEADY_MS))
    }

    @Test fun aDropWhileAnotherConnectsLeavesItItsTurn() {
        val t = LinkTurns()
        t.add("a", 0); t.add("b", 0)
        t.next(0); t.connected("a", 0)
        assertEquals("b", t.next(gap))
        t.failed("a", 2_000)
        assertEquals("b", t.holder)
        assertNull(t.next(10_000))
    }

    @Test fun bluetoothOffIsNoFailureAndARemovedBoardGivesItsTurnUp() {
        val t = LinkTurns()
        t.add("a", 0); t.add("b", 0)
        t.next(0); t.later("a", 0, 10_000)
        assertEquals("b", t.next(gap))
        t.remove("b", 2_000)
        assertNull(t.holder)
        assertEquals("a", t.next(10_000))
        assertEquals(2_000L, t.failed("a", 10_000)) // counted from the first real failure
    }
}
