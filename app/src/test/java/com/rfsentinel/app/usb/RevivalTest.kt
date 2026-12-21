package com.rfsentinel.app.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RevivalTest {
    @Test
    fun aDeafRadioIsRestartedTwiceThenAskedToBeReplugged() {
        val lines = mutableListOf<String>(); val r = Revival("TEST", lines::add); var restarts = 0
        repeat(5) { r.deaf(15_000, { throw IllegalStateException("no answer") }) { restarts++; false } }
        assertEquals(2, restarts)
        assertTrue("says so once, whatever the registers", lines.last().contains("replug") && lines.count { it.contains("replug") } == 1)
        assertTrue(r.note.contains("plug it back in"))
        r.data() // hears again: the next silence starts over
        assertEquals("", r.note)
        r.deaf(15_000, { "" }) { restarts++; throw IllegalStateException("failed") }
        assertEquals(3, restarts)
        assertEquals("", r.note)
    }
}
