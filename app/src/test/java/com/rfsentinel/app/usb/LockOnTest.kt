package com.rfsentinel.app.usb

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ln
import kotlin.math.log10

/** Lock-on ([LockOn]): holding a police hit's channel and reading its slope. */
class LockOnTest {
    @After fun reset() { LockOn.reset(); LockOn.enabled = true }

    /** Beacons every 100 ms (about nine of ten caught) over [secs] s, [db0] dBm at the start, [slope] dB/s, Rayleigh fading. */
    private fun beacons(secs: Double, db0: Double, slope: Double, seed: Long, t0: Long = 0L): Pair<LongArray, IntArray> {
        val r = java.util.Random(seed)
        val ts = ArrayList<Long>(); val ls = ArrayList<Int>()
        var t = 0.0
        while (t < secs) {
            if (r.nextDouble() < 0.9) {
                val fade = 10 * log10(-ln(1 - r.nextDouble()))  // Rayleigh power fading, dB
                ts += t0 + (t * 1000).toLong(); ls += Math.round(db0 + slope * t + fade).toInt()
            }
            t += 0.1024
        }
        return ts.toLongArray() to ls.toIntArray()
    }

    @Test
    fun approachingRecedingAndSteadyAreToldApart() {
        var right = 0; var trials = 0
        for (seed in 1L..40L) {
            for ((slope, want) in listOf(1.5 to 1, -1.5 to -1, 0.0 to 0)) {
                val (ts, ls) = beacons(6.0, -80.0, slope, seed * 7 + want)
                val a = LockOn.analyse(ts, ls, now = ts.last() + 50)
                trials++; if (a.direction == want) right++
            }
        }
        assertTrue("$right of $trials right", right >= trials * 0.85)
    }

    @Test
    fun slopeIsMeasuredInDbPerSecond() {
        val slopes = (1L..30L).map { seed ->
            val (ts, ls) = beacons(6.0, -85.0, 2.0, seed)
            val a = LockOn.analyse(ts, ls, now = ts.last() + 50)
            assertTrue("about nine readings a second: ${a.perSecond}", a.perSecond in 7.0..10.5)
            assertNotNull(a.level)
            a.slope!!
        }
        assertEquals("no bias", 2.0, slopes.average(), 0.3)
    }

    @Test
    fun hysteresisKeepsADirectionUntilTheSlopeFallsBack() {
        val ts = LongArray(50) { it * 100L }
        val mild = IntArray(50) { -80 + (it * 0.05).toInt() } // ~0.5 dB/s
        assertEquals(1, LockOn.analyse(ts, mild, 4_999, was = 1).direction)
        assertEquals(0, LockOn.analyse(ts, mild, 4_999, was = 0).direction)
    }

    @Test
    fun tooFewReadingsGiveNoSlope() {
        val a = LockOn.analyse(longArrayOf(0, 100, 200), intArrayOf(-80, -79, -81), now = 300)
        assertNull(a.slope)
        assertEquals(0, a.direction)
    }

    @Test
    fun offerHoldThenLetGoWhenItGoesQuiet() {
        assertTrue(LockOn.offer("00:25:DF:11:22:33", 157, "Axon", 2, now = 1_000))
        assertEquals("00:25:df:11:22:33", LockOn.mac)
        assertEquals(157, LockOn.heldChannel(2_000))
        LockOn.sample(-75, 3_000)
        assertEquals(157, LockOn.heldChannel(3_000 + LockOn.LOST_MS))
        assertEquals(0, LockOn.heldChannel(3_001 + LockOn.LOST_MS))
        assertNull(LockOn.target)
        // Still in the list for a few seconds after: not locked again straight away.
        assertFalse(LockOn.offer("00:25:DF:11:22:33", 157, "Axon", 2, now = 4_000 + LockOn.LOST_MS))
        assertTrue(LockOn.offer("00:25:DF:11:22:33", 157, "Axon", 2, now = 3_002 + LockOn.LOST_MS + LockOn.LOST_REST_MS))
    }

    @Test
    fun strongerLeadTakesOverAWeakerOne() {
        assertTrue(LockOn.offer("00:30:44:00:00:01", 1, "Cradlepoint", 1, now = 0))
        assertFalse("same rank waits", LockOn.offer("00:30:44:00:00:02", 6, "Cradlepoint", 1, now = 100))
        assertTrue(LockOn.offer("28:a3:31:00:00:03", 149, "AirLink", 2, now = 200))
        assertEquals(149, LockOn.heldChannel(300))
    }

    @Test
    fun dismissedIsNotLockedAgainForAWhile() {
        LockOn.offer("00:25:df:00:00:09", 149, "Axon", 2, now = 0)
        LockOn.release("dismissed", LockOn.DISMISS_MS, now = 1_000)
        assertFalse(LockOn.offer("00:25:df:00:00:09", 149, "Axon", 2, now = 2_000))
        assertTrue(LockOn.offer("00:25:df:00:00:09", 149, "Axon", 2, now = 1_001 + LockOn.DISMISS_MS))
    }

    @Test
    fun longLockRestsBeforeTheNext() {
        LockOn.offer("00:25:df:00:00:0a", 165, "Axon", 2, now = 0)
        var t = 0L
        while (t < LockOn.MAX_LOCK_MS) { t += 1_000; LockOn.sample(-70, t) }
        assertEquals(0, LockOn.heldChannel(LockOn.MAX_LOCK_MS + 1))
        assertFalse("resting", LockOn.offer("00:25:df:00:00:0b", 149, "Axon", 2, now = LockOn.MAX_LOCK_MS + 1_000))
        assertTrue(LockOn.offer("00:25:df:00:00:0b", 149, "Axon", 2, now = LockOn.MAX_LOCK_MS + LockOn.REST_MS + 2))
    }

    @Test
    fun offIsOff() {
        LockOn.enabled = false
        assertFalse(LockOn.offer("00:25:df:00:00:0c", 149, "Axon", 2, now = 0))
        assertNull(LockOn.target)
    }

    @Test
    fun readSaysPassedOnceWellBelowThePeak() {
        LockOn.offer("00:25:df:00:00:0d", 153, "Axon", 2, now = 0)
        var t = 0L
        // Rising to -60 over 6 s, read as it goes (the peak is the strongest second read).
        while (t < 6_000) { t += 100; LockOn.sample((-80 + t / 300).toInt(), t); if (t % 500 == 0L) LockOn.read(t) }
        // Then falling 3 dB/s for 6 s.
        while (t < 12_000) { t += 100; LockOn.sample((-60 - (t - 6_000) * 3 / 1000).toInt(), t); if (t % 500 == 0L) LockOn.read(t) }
        val r = LockOn.read(t)!!
        assertTrue("peak ${r.peak}, level ${r.level}", r.passed)
        assertEquals(-1, r.direction)
    }
}
