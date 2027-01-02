package com.rfsentinel.app.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max

/** [AheadBehind] on made-up drives with a known answer: straight road, 60 mph unless said otherwise, one reading a second. */
class AheadBehindTest {
    private val v = 27.0

    /** What the adapter would report for something [along] metres ahead and [across] to the side, null when it is too weak. */
    private fun level(r: Random, along: Double, across: Double, loud: Double = -74.0): Double? {
        val d = max(hypot(along, across), 7.0)
        val x = loud - 21 * log10(d / 100) + 2 * along / d + 2.5 * r.nextGaussian()
        return if (x < -90) null else max(x, -86 + 0.4 * r.nextGaussian())
    }

    /** Drives [seconds] with the other one at [other] (metres along the road at time t); returns the odds each second. */
    private fun drive(seed: Long, seconds: Int, across: Double, loud: Double = -74.0, speed: (Int) -> Double = { v }, other: (Int) -> Double): List<AheadBehind.Odds?> {
        val r = Random(seed); val f = AheadBehind(AheadBehind.USB_5, seed); var x = 0.0
        return (0 until seconds).map { t ->
            val s = speed(t); if (t > 0) x += s
            f.step(AheadBehind.Second(1.0, x, 0.0, 1.0, 0.0, s, level(r, other(t) - x, across, loud), readings = 6))
        }
    }

    @Test fun parkedIsAheadThenBehind() {
        // Parked 700 m up the road, 12 m off it: passed at second 26.
        val runs = (1L..12L).map { drive(it, 45, 12.0) { 700.0 } }
        val before = runs.count { r -> r[22]!!.ahead > 0.6 }
        val after = runs.count { r -> r[30]!!.behind > 0.8 }
        assertTrue("ahead 4 s before the pass in $before of 12", before >= 10)
        assertTrue("behind 4 s after it in $after of 12", after >= 11)
        assertTrue("never with you", runs.none { r -> r.any { it != null && it.with > 0.85 } })
    }

    @Test fun oncomingIsAheadThenBehind() {
        // Coming the other way at 60 mph from 1,100 m: passes at about second 20.
        val runs = (1L..12L).map { drive(it, 32, 8.0) { t -> 1_100.0 - v * t } }
        assertTrue(runs.count { r -> r[17]!!.ahead > 0.6 } >= 10)
        assertTrue(runs.count { r -> r[25]!!.behind > 0.8 } >= 11)
    }

    @Test fun oneThatKeepsItsDistanceIsWithYou() {
        // 60 m behind you, a little nearer and farther all the time, for two minutes.
        val runs = (1L..12L).map { drive(it, 120, 3.0) { t -> v * t - 60 + 15 * kotlin.math.sin(t / 9.0) } }
        assertTrue(runs.count { r -> r[110]!!.with > 0.85 } >= 10)
        // Not on the first readings: it takes driving on to tell.
        assertTrue(runs.none { r -> r[1]!!.with > 0.5 })
    }

    @Test fun oneThatPullsOutAfterYouPassedIsBehindAndWithYou() {
        // Parked 500 m up the road; pulls out as you pass and settles 70 m behind you.
        val runs = (1L..12L).map { drive(it, 110, 6.0) { t -> if (t < 20) 500.0 else max(500.0, v * t - 70 - max(0.0, 90.0 - 6 * (t - 20))) } }
        val ok = runs.count { r -> val o = r[100]!!; o.with > 0.8 && o.withAhead / o.with < 0.3 }
        assertTrue("with you, behind in $ok of 12", ok >= 10)
    }

    @Test fun nothingUntilTheFirstReading() {
        val f = AheadBehind(AheadBehind.USB_5)
        assertNull(f.step(AheadBehind.Second(1.0, 0.0, 0.0, 1.0, 0.0, v, null)))
        assertTrue(!f.started)
        val o = f.step(AheadBehind.Second(1.0, v, 0.0, 1.0, 0.0, v, -84.0))!!
        // At speed, what is heard for the first time is most likely ahead; not a certainty.
        assertTrue(o.ahead in 0.7..0.92)
        assertEquals(1.0, o.ahead + o.behind, 0.1)
    }

    @Test fun standingStillTheFirstReadingSaysNothing() {
        val o = AheadBehind(AheadBehind.USB_5).step(AheadBehind.Second(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, -84.0))!!
        assertTrue(abs(o.ahead - o.behind) < 0.12)
        assertTrue(o.with < 0.3)
    }

    @Test fun sameDriveSameAnswer() {
        val a = drive(5, 40, 10.0) { 600.0 }; val b = drive(5, 40, 10.0) { 600.0 }
        assertEquals(a.map { it?.ahead }, b.map { it?.ahead })
        assertEquals(a.map { it?.with }, b.map { it?.with })
    }

    @Test fun twoAntennasSayItAtOnce() {
        // Something that keeps its distance: one antenna can't tell its side, the front and rear pair can.
        for (side in listOf(1, -1)) {
            val f = AheadBehind(AheadBehind.USB_5_BOTH, 3); val r = Random(4); var o: AheadBehind.Odds? = null
            for (t in 0 until 8) o = f.step(AheadBehind.Second(1.0, v * t, 0.0, 1.0, 0.0, v, -76 + r.nextGaussian(), 6, frontRear = side * 13 + 3 * r.nextGaussian()))
            assertTrue(if (side > 0) o!!.ahead > 0.9 else o!!.behind > 0.9)
        }
    }

    @Test fun turningOffLeavesAParkedOneBehind() {
        // Parked 150 m ahead on the road you turn off, 60 m before reaching it.
        val runs = (1L..10L).map { seed ->
            val r = Random(seed); val f = AheadBehind(AheadBehind.USB_5, seed); var x = 0.0; var y = 0.0; var o: AheadBehind.Odds? = null
            for (t in 0 until 40) {
                val straight = x < 90; val s = 12.0
                if (t > 0) { if (straight) x += s else y += s }
                val ux = if (straight) 1.0 else 0.0; val uy = 1 - ux
                val along = (150 - x) * ux + (0 - y) * uy; val across = -(150 - x) * uy + (0 - y) * ux
                o = f.step(AheadBehind.Second(1.0, x, y, ux, uy, s, level(r, along, across), 6)) ?: o
            }
            o!!
        }
        assertTrue(runs.count { it.behind > 0.7 } >= 8)
    }

    @Test fun oneOddCourseIsNoTurn() {
        // Something with you for a mile; then a single second in which GPS has you going sideways, against a real turn.
        fun with(seed: Long, sideways: Int): Double {
            val r = Random(seed); val f = AheadBehind(AheadBehind.USB_5, seed); var x = 0.0; var o: AheadBehind.Odds? = null
            repeat(80) { x += v; o = f.step(AheadBehind.Second(1.0, x, 0.0, 1.0, 0.0, v, level(r, 50.0, 3.0), readings = 6)) }
            repeat(4) { t -> val side = t < sideways; x += 5.0; o = f.step(AheadBehind.Second(1.0, x, 0.0, if (side) 0.0 else 1.0, if (side) 1.0 else 0.0, 5.0, null, listening = 0.0)) }
            return o!!.with
        }
        for (seed in 1L..8L) {
            val straight = with(seed, 0)
            assertEquals(straight, with(seed, 1), 0.03)
            assertTrue("$straight", with(seed, 4) < 0.65 * straight)
        }
    }
}
