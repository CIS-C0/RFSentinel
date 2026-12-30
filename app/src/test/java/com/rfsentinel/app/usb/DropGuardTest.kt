package com.rfsentinel.app.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DropGuardTest {
    private fun guard(vararg hops: Triple<Int, Int, Long>, heard: Long) = DropGuard().apply {
        hops.forEach { (b, c, at) -> hop(b, c, at) }; heard(heard)
    }

    @Test fun blamesTheChannelItWasOn() {
        assertEquals(2 to 197, guard(Triple(0, 10, 0), Triple(2, 197, 300), heard = 400).dropped())
        // Gone before the switch brought anything: still that channel.
        assertEquals(2 to 197, guard(Triple(0, 10, 0), Triple(2, 197, 300), heard = 290).dropped())
        // Just left it.
        assertEquals(2 to 197, guard(Triple(2, 197, 0), Triple(0, 5, 300), heard = 350).dropped())
    }

    @Test fun blamesNothingElse() {
        assertNull(DropGuard().dropped())
        assertNull(guard(Triple(0, 10, 0), Triple(0, 5, 300), heard = 400).dropped())       // 2.4 GHz only
        assertNull(guard(Triple(2, 197, 0), Triple(0, 5, 300), heard = 1_000).dropped())    // well past it
        assertNull(guard(Triple(0, 10, 0), Triple(2, 197, 9_000), heard = 100).dropped())   // silent long before: it hung
    }

    @Test fun twoDropsLeaveItOutForAMonth() {
        val day = 24 * 60 * 60_000L
        var s = DropGuard.add(emptyMap(), 2 to 197, 0)
        assertTrue(DropGuard.skipped(s, 1).isEmpty())
        s = DropGuard.add(s, 2 to 197, day)
        assertEquals(setOf(2 to 197), DropGuard.skipped(s, day))
        s = DropGuard.add(s, 2 to 213, day)                                                  // the next one needs two as well
        assertEquals(setOf(2 to 197), DropGuard.skipped(s, day))
        assertEquals(s, DropGuard.parse(DropGuard.format(s)))
        assertTrue(DropGuard.skipped(s, 32 * day).isEmpty())
        assertTrue(DropGuard.parse("junk;1,2").isEmpty() && DropGuard.parse(null).isEmpty())
    }

    @Test fun aHubGoingIsSeenByTheOthers() {
        assertTrue(DropGuard.together("/a", 5_000, mapOf("/a" to 5_000L, "/b" to 4_200L)))
        assertFalse(DropGuard.together("/a", 5_000, mapOf("/a" to 5_000L, "/b" to 1_000L)))
        assertFalse(DropGuard.together("/a", 5_000, mapOf("/a" to 5_000L)))
    }

    @Test fun aPulledPlugDoesNotCount() {
        assertTrue(DropGuard.byItself(1_000, 2_500))
        assertFalse(DropGuard.byItself(1_000, 60_000))
    }

    @Test fun leftOutOfEveryRound() {
        for (round in 1..6) assertFalse((2 to 197) in Mt7921uMonitor.roundPlan(round, setOf(197), emptySet(), setOf(2 to 197)))
        assertTrue((1..3).any { (2 to 197) in Mt7921uMonitor.roundPlan(it, emptySet()) })
    }
}
