package com.rfsentinel.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanCopiesTest {
    private val ms = 1_000_000L

    @Test
    fun theOtherScansCopyIsDroppedOnce() {
        val c = ScanCopies()
        assertFalse(c.isCopy("AA:00:00:00:00:01", -60, 1000 * ms, false))
        assertTrue(c.isCopy("AA:00:00:00:00:01", -60, 1001 * ms, true))
        // The next channel's report, 1 ms later, again to both.
        assertFalse(c.isCopy("AA:00:00:00:00:01", -60, 1002 * ms, true))
        assertTrue(c.isCopy("AA:00:00:00:00:01", -60, 1002 * ms, false))
    }

    @Test
    fun separateReportsAllCount() {
        val c = ScanCopies()
        val kept = listOf(
            c.isCopy("AA:00:00:00:00:01", -60, 0, false),
            c.isCopy("AA:00:00:00:00:01", -60, 1 * ms, false),   // same scan again
            c.isCopy("AA:00:00:00:00:02", -60, 1 * ms, true),    // another device
            c.isCopy("AA:00:00:00:00:01", -61, 1 * ms, true),    // another signal
            c.isCopy("AA:00:00:00:00:01", -61, 40 * ms, false)   // later
        )
        assertEquals(List(5) { false }, kept)
    }
}
