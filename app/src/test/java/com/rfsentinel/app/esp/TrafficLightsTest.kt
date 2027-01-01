package com.rfsentinel.app.esp

import com.rfsentinel.app.esp.SignalMessages.Phase
import com.rfsentinel.app.esp.SignalMessages.Turn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A made-up junction at 10° N, 20° E, written field by field as the standard lays it out (UPER). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = android.app.Application::class)
class TrafficLightsTest {
    private class W {
        val bits = StringBuilder()
        fun n(v: Long, width: Int) = apply { for (i in width - 1 downTo 0) bits.append(if ((v shr i) and 1L == 1L) '1' else '0') }
        fun n(v: Int, width: Int) = n(v.toLong(), width)
        fun bytes(): ByteArray {
            val s = bits.toString().let { it + "0".repeat((8 - it.length % 8) % 8) }
            return ByteArray(s.length / 8) { i -> s.substring(i * 8, i * 8 + 8).toInt(2).toByte() }
        }
    }

    private class M(val group: Int, val phase: Int, val min: Int? = null, val max: Int? = null, val likely: Int? = null)

    /** [sec]: ms into the minute, [minute] of the year. */
    private fun spat(vararg moves: M, sec: Int? = null, minute: Int? = null): ByteArray {
        val w = W().n(0, 4).n(0, 5)
        w.n(0, 1).n(0, 1).n(if (minute != null) 1 else 0, 1).n(if (sec != null) 1 else 0, 1).n(0, 3)
        w.n(1, 1).n(7, 16).n(1234, 16).n(5, 7).n(0, 16)
        minute?.let { w.n(it, 20) }; sec?.let { w.n(it, 16) }
        w.n(moves.size - 1, 8)
        for (m in moves) {
            w.n(0, 4).n(m.group, 8).n(0, 4)
            w.n(0, 1).n(if (m.min != null) 1 else 0, 1).n(0, 2).n(m.phase, 4)
            if (m.min != null) {
                w.n(0, 1).n(if (m.max != null) 1 else 0, 1).n(if (m.likely != null) 1 else 0, 1).n(1, 1).n(0, 1)
                w.n(m.min, 16); m.max?.let { w.n(it, 16) }; m.likely?.let { w.n(it, 16) }
                w.n(9, 4)
            }
        }
        return w.bytes()
    }

    /** Lane 1 from the south (straight, group 2) and a lane 2 beside it, 3.5 m west (left, group 5); lane 3 from the east (group 4); lane 4 leads out. */
    private fun map(): ByteArray {
        val w = W().n(0, 1).n(0x10, 8).n(3, 7).n(0, 5)
        w.n(0, 1).n(0x08, 5).n(1, 1).n(7, 16).n(1234, 16).n(3, 7)
        w.n(0, 3).n(1_000_000_000L, 31).n(2_000_000_000L, 32).n(350, 15)
        w.n(3, 8)
        fun head(id: Int, approach: Int, ingress: Boolean) = w.n(0, 1).n(if (ingress) 0x24 else 0x20, 7).n(id, 8).n(approach, 4).n(0, 1).n(if (ingress) 2 else 1, 2)
            .n(0, 10).n(0, 1).n(0, 3).n(0, 1).n(0, 8).n(0, 1)
        fun node(x: Int, y: Int, stopLine: Boolean = false) {
            w.n(0, 1).n(if (stopLine) 1 else 0, 1).n(5, 3).n(x + 32_768, 16).n(y + 32_768, 16)
            if (stopLine) w.n(0, 1).n(0x40, 7).n(0, 3).n(0, 1).n(1, 4)
        }
        fun to(group: Int, turns: Int) = w.n(0, 4).n(0x4, 4).n(1, 1).n(4, 8).n(turns, 12).n(group, 8)
        head(1, 1, true).n(0, 1).n(1, 6); node(200, -1_000, true); node(0, -10_000); node(0, -10_000); to(2, 0x800)
        head(2, 1, true).n(1, 1).n(0, 5).n(1, 8).n(0, 1).n(-350 + 2_047, 12).n(0, 1).n(2_047, 12); to(5, 0x400)
        head(3, 2, true).n(0, 1).n(0, 6); node(1_000, 200, true); node(15_000, 0); to(4, 0xA00)
        head(4, 3, false).n(0, 1).n(0, 6); node(200, 1_000); node(0, 9_000)
        return w.bytes()
    }

    private val lat = 10.0
    private val lon = 20.0
    private fun north(m: Double) = lat + m / 111_319.49
    private fun east(m: Double) = lon + m / (111_319.49 * Math.cos(Math.toRadians(lat)))

    /** The clock of these tests: 10 minutes into the hour. */
    private val utc = 1_000 * 3_600_000L + 600_000L
    private fun mark(sec: Int) = 6_000 + sec * 10

    @Before fun fresh() = TrafficLights.clear()
    @After fun leaveNothing() = TrafficLights.clear()

    private fun hear(vararg m: M, now: Long = 0) {
        TrafficLights.onJunctions(SignalMessages.junctions(map(), 0), now)
        TrafficLights.onStates(SignalMessages.states(spat(*m), 0), now, utc)
    }

    @Test fun readsTheLanesAndTheirSignals() {
        val j = SignalMessages.junctions(map(), 0).single()
        assertEquals(SignalMessages.JunctionId(7, 1234), j.id)
        assertEquals(10.0, j.lat, 1e-6); assertEquals(20.0, j.lon, 1e-6)
        assertEquals(listOf(1, 2, 3), j.lanes.map { it.id }) // not the one leading out
        assertEquals(listOf(-1_000, -11_000, -21_000), j.lanes[0].ys.toList())
        assertEquals(listOf(-150, -150, -150), j.lanes[1].xs.toList()) // the lane beside it, moved 3.5 m
        assertEquals(setOf(Turn.STRAIGHT, Turn.RIGHT), j.lanes[2].out.single().turns)
    }

    @Test fun countsDownTheLightAheadForEachLaneOfYourRoad() {
        hear(M(2, 3, mark(20), mark(20)), M(5, 3, mark(8)), M(4, 6, mark(5), mark(5)))
        val a = TrafficLights.ahead(north(-60.0), east(2.0), 5.0, 2_000)!!
        assertEquals(50.0, a.meters, 1.0)
        assertEquals(listOf("Left: red, green in 6 s or more", "Straight: red, green in 18 s"), a.signals.map { TrafficLights.words(it) })
        val b = TrafficLights.ahead(north(2.0), east(80.0), 270.0, 0)!!
        assertEquals(listOf("Straight and right: green, 5 s left"), b.signals.map { TrafficLights.words(it) })
    }

    @Test fun signalsThatAgreeAreOneLineAndTheLastSecondsSayLookUp() {
        hear(M(2, 3, mark(20), mark(20)), M(5, 3, mark(20), mark(20)))
        assertEquals("Left and straight: red, green in 20 s", TrafficLights.words(TrafficLights.ahead(north(-60.0), lon, 0.0, 0)!!.signals.single()))
        assertEquals("Left and straight: red, about to change", TrafficLights.words(TrafficLights.ahead(north(-60.0), lon, 0.0, 17_500)!!.signals.single()))
    }

    @Test fun onlyYourOwnRoadOnlyBeforeTheLineOnlyFacingIt() {
        hear(M(2, 3, mark(20)), M(5, 3, mark(20)))
        assertNull(TrafficLights.ahead(north(-60.0), lon, 180.0, 0)) // driving away
        assertNull(TrafficLights.ahead(north(-60.0), east(40.0), 0.0, 0)) // the next street
        assertNull(TrafficLights.ahead(north(0.0), lon, 0.0, 0)) // past the line
        assertNull(TrafficLights.ahead(north(2.0), east(80.0), 270.0, 0)) // that road's signal wasn't heard
        assertTrue(TrafficLights.ahead(north(-12.0), lon, 359.0, 0) != null) // stopped at the line
    }

    @Test fun aStateOutlivesASilenceOnlyAsLongAsItWasPromised() {
        hear(M(2, 3, mark(10), mark(25)), M(5, 6))
        fun at(now: Long) = TrafficLights.ahead(north(-60.0), lon, 0.0, now)?.signals?.map { TrafficLights.words(it) }
        assertEquals(listOf("Left: green", "Straight: red, green in 8 s or more"), at(2_000))
        assertEquals(listOf("Straight: red, green in 5 s or more"), at(5_000)) // no time was promised for the left
        assertNull(at(11_000))
    }

    @Test fun theLightsOwnClockCounts() {
        fun seconds(sec: Int?, minute: Int?, phone: Long): Int? {
            TrafficLights.clear()
            TrafficLights.onJunctions(SignalMessages.junctions(map(), 0), 0)
            TrafficLights.onStates(SignalMessages.states(spat(M(2, 3, mark(20), mark(20)), sec = sec, minute = minute), 0), 0, phone)
            return TrafficLights.ahead(north(-60.0), lon, 0.0, 0)!!.signals.single().seconds
        }
        assertEquals(20, seconds(0, 60 * 24 + 10, utc - 7_000)) // the phone is 7 s slow
        assertEquals(20, seconds(0, null, utc - 7_000)) // it only said the second: the minute nearest the phone's
        assertEquals(25, seconds(55_000, null, utc + 2_000)) // 55 s into the minute before
        assertEquals(20, seconds(null, null, utc))
    }

    @Test fun acrossTheHourAndAfterTheChange() {
        TrafficLights.onJunctions(SignalMessages.junctions(map(), 0), 0)
        fun at(sec: Int, minute: Int): TrafficLights.Signal {
            TrafficLights.onStates(SignalMessages.states(spat(M(2, 3, 50, 50), sec = sec, minute = minute), 0), 0, utc)
            return TrafficLights.ahead(north(-60.0), lon, 0.0, 0)!!.signals.single()
        }
        assertEquals(15, at(50_000, 59).seconds) // 59:50 to 00:05
        assertEquals(0, at(6_000, 60).seconds)
    }

    @Test fun unknownTimesAndStatesAreNotMadeUp() {
        hear(M(2, 3, 36_001, 36_000), M(5, 0))
        val s = TrafficLights.ahead(north(-60.0), lon, 0.0, 0)!!.signals.single()
        assertNull(s.seconds); assertEquals("Straight: red", TrafficLights.words(s))
        assertEquals("Flashing red, stop first", TrafficLights.words(TrafficLights.Signal(emptySet(), Phase.STOP_THEN_GO, 12, false)))
        assertEquals("Yellow", TrafficLights.words(TrafficLights.Signal(emptySet(), Phase.YELLOW, 4, false)))
    }

    @Test fun aCutFrameGivesWhatCameWhole() {
        val m = map(); val s = spat(M(2, 3, mark(20)), M(5, 3, mark(20)), M(4, 6, mark(5)))
        assertEquals(listOf(1, 2), SignalMessages.junctions(m.copyOf(m.size - 30), 0).single().lanes.map { it.id })
        assertEquals(listOf(2, 5), SignalMessages.states(s.copyOf(s.size - 3), 0).single().movements.map { it.group })
        for (n in 0..m.size) SignalMessages.junctions(m.copyOf(n), 0)
        for (n in 0..s.size) SignalMessages.states(s.copyOf(n), 0)
        // A shorter copy never replaces the whole one.
        TrafficLights.onJunctions(SignalMessages.junctions(m, 0), 0)
        TrafficLights.onJunctions(SignalMessages.junctions(m.copyOf(m.size - 30), 0), 1_000)
        TrafficLights.onStates(SignalMessages.states(s, 0), 1_000, utc)
        assertTrue(TrafficLights.ahead(north(2.0), east(80.0), 270.0, 1_000) != null)
    }

    @Test fun noiseNeverThrows() {
        val r = java.util.Random(1)
        repeat(3_000) { val b = ByteArray(r.nextInt(300)).also(r::nextBytes); SignalMessages.junctions(b, 0); SignalMessages.states(b, 0) }
    }

    private val llc = byteArrayOf(0xAA.toByte(), 0xAA.toByte(), 3, 0, 0, 0)

    /** North America: WSMP, then the message's id and length. */
    private fun us(id: Int, body: ByteArray) = ByteArray(24) + llc + byteArrayOf(0x88.toByte(), 0xDC.toByte(), 3, 0, 0x20, 12, 0, id.toByte()) +
        (if (body.size < 128) byteArrayOf(body.size.toByte()) else byteArrayOf((0x80 or (body.size shr 8)).toByte(), body.size.toByte())) + body

    /** Europe: GeoNetworking single-hop broadcast, BTP to [port], the ITS header. */
    private fun eu(port: Int, id: Int, body: ByteArray): ByteArray {
        val common = byteArrayOf(0x20, 0x50, 0, 0, 0, 100, 1, 0)
        return ByteArray(24) + llc + byteArrayOf(0x89.toByte(), 0x47, 0x11, 0, 0x1a, 1) + common + ByteArray(28) +
            byteArrayOf((port shr 8).toByte(), port.toByte(), 0, 0) + byteArrayOf(2, id.toByte(), 0, 0, 0, 1) + body
    }

    @Test fun bothContinentsFramesGetThere() {
        val s = spat(M(2, 3, mark(20)))
        for (f in listOf(us(J2735.SPAT, s), eu(2004, 4, s))) {
            val m = V2x.decode(f)!!
            assertEquals(2, m.states.single().movements.single().group)
            assertNull(V2x.hit(m)) // an ordinary light is no alert
        }
        for (f in listOf(us(SignalMessages.MAP, map()), eu(2003, 5, map()))) assertEquals(3, V2x.decode(f)!!.junctions.single().lanes.size)
        assertEquals(2, V2x.decode(us(SignalMessages.MAP, map()).let { it.copyOf(it.size - 30) })!!.junctions.single().lanes.size)
    }
}
