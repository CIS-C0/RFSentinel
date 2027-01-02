package com.rfsentinel.app.usb

import com.rfsentinel.app.util.Prefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Every driver's way round its channels ([ChannelHold]): hopping, locked on to a police signal, the antenna check. */
class ChannelHoldTest {
    private val police = "02:00:00:00:00:01"
    private val even = UsbWifi.HOP_24 + intArrayOf(36, 40, 44, 48, 149, 153, 157, 161, 165)

    @Before fun setUp() = tearDown()
    @After fun tearDown() {
        LockOn.reset(); LockOn.enabled = true; AntennaCheck.unlock(); HopPlan.clearHot(); UsbWifi.band = Prefs.WifiBand.ALL
    }

    private var now = 1_000_000L

    /** An adapter with access points ([aps]: address to channel) beaconing ten times a second around it. */
    private inner class Adapter(val dwell: Long, val can: IntArray = even + Rtl8822buMonitor.HOP_DFS, val tuneMs: Long = 20L,
                                val round: () -> IntArray) {
        val frames = MonitorFrames()
        val hold = ChannelHold(frames) { can }
        var hop = round(); var at = 0; var hopAt = now
        val channel get() = hop[at]
        /** Each visit: when, and where to. */
        val visits = ArrayList<Pair<Long, Int>>()
        var heard = 0
        fun freshMs() = (hop.size * dwell * 9 / 5).coerceAtLeast(3_000L)
        fun tick(aps: Map<String, Int>) {
            val next = hold.turn(hop, at, now - hopAt, dwell, now, round)
            if (next >= 0) { hop = hold.plan; at = next; hopAt = now + tuneMs; visits += now to channel }
            if (now >= hopAt) for ((mac, ch) in aps) if (ch == channel && now % 100 == mac.last().code % 10 * 10L) {
                if (mac == police) heard++
                frames.frame(beacon(mac, ch), 0, 41, ch, -70, now)
            }
        }
    }

    private fun beacon(mac: String, ch: Int): ByteArray {
        val m = mac.split(':').map { it.toInt(16).toByte() }.toByteArray()
        val h = ByteArray(36); h[0] = 0x80.toByte(); for (i in 4..9) h[i] = 0xFF.toByte(); m.copyInto(h, 10); m.copyInto(h, 16)
        return h + byteArrayOf(0, 0, 3, 1, ch.toByte())
    }

    private fun run(ms: Long, aps: Map<String, Int>, vararg adapters: Adapter) {
        val end = now + ms
        while (now < end) { now += 10; adapters.forEach { it.tick(aps) } }
    }

    private fun lock(ch: Int) = LockOn.offer(police, ch, "Possible police car network", 2, now)

    @Test
    fun hopsTheWholePlanInOrderWithoutALock() {
        var rounds = 0
        val a = Adapter(200) { rounds++; even }
        run(20_000, emptyMap(), a)
        assertTrue(rounds > 3)
        assertEquals(even.drop(1) + even.toList(), a.visits.take(even.size * 2 - 1).map { it.second })
    }

    /** All the dwell times our drivers have, slow and fast. */
    @Test
    fun lockedOnItStaysOnTheChannelAndStillVisitsEveryOther() {
        for (dwell in listOf(125L, 150L, 200L, 350L, 500L)) {
            tearDown()
            val plan = if (dwell >= 500) UsbWifi.HOP_24 else even
            val ch = if (dwell >= 500) 6 else 157
            val a = Adapter(dwell) { plan }
            run(7_000, emptyMap(), a)
            assertTrue(lock(ch))
            a.heard = 0; a.visits.clear()
            val t0 = now
            run(40_000, mapOf(police to ch), a)
            val away = LockOn.LOOK_SLOTS * (dwell + 20)
            val want = 10.0 * LockOn.HOLD_MS / (LockOn.HOLD_MS + away + 20)
            assertEquals("readings a second at $dwell ms", want, a.heard / 40.0, 1.0)
            assertEquals("its share of the time at $dwell ms", want / 10, LockOn.share, 0.06)
            assertEquals("every other channel too at $dwell ms", plan.toSet(), a.visits.map { it.second }.toSet())
            // In order, from where the plan was: nothing waits longer than a whole way round.
            for (c in plan.toSet() - ch) {
                val times = a.visits.filter { it.second == c }.map { it.first }
                val gap = (listOf(t0) + times + listOf(now)).zipWithNext().maxOf { (x, y) -> y - x }
                assertTrue("channel $c at $dwell ms waited $gap ms", gap <= (plan.size / 2 + 2) * (LockOn.HOLD_MS + away + 40))
            }
        }
    }

    @Test
    fun aRadarChannelThatIsNotInTheNextRoundIsHeldAllTheSame() {
        var k = 0
        val a = Adapter(200) { UsbWifi.hops(Rtl8822buMonitor.hopCycle(k++)) }
        val radar = Rtl8822buMonitor.hopCycle(0).last()
        run(1_000, emptyMap(), a)
        assertTrue(lock(radar))
        run(60_000, mapOf(police to radar), a)
        assertTrue("rounds went by", k > 3)
        assertEquals(radar, LockOn.target?.channel)
        assertTrue("${a.heard}", a.heard > 60 * 6)
        // Let go: back to plain rounds, the extra channel gone with the round it was added to.
        LockOn.release("test")
        run(20_000, emptyMap(), a)
        assertTrue(a.hop.size == Rtl8822buMonitor.hopCycle(0).size)
    }

    @Test
    fun letGoThePlanGoesOnWhereItWas() {
        val a = Adapter(200) { even }
        run(2_000, emptyMap(), a)
        val before = a.visits.last().second
        lock(157)
        run(500, mapOf(police to 157), a)
        assertEquals(157, a.channel)
        LockOn.release("test"); a.visits.clear()
        run(1_000, emptyMap(), a)
        assertEquals(even[(even.indexOf(before) + 1) % even.size], a.visits.first().second)
    }

    @Test
    fun oneAdapterHoldsAndTheOtherGoesOnScanning() {
        // Two adapters sharing the channels: each has its own part of them.
        val one = Adapter(200) { intArrayOf(1, 6, 36, 157, 11, 44, 149, 161) }
        val two = Adapter(200) { intArrayOf(2, 7, 40, 153, 12, 48, 165, 3) }
        run(1_000, emptyMap(), one, two)
        lock(157)
        two.visits.clear()
        run(10_000, mapOf(police to 157), one, two)
        assertTrue("the one that has the channel", one.hold.held == 157 && two.hold.held == 0)
        assertTrue("the other never stops: ${two.visits.size}", two.visits.size in 40..50)
        // It is unplugged: after a moment the other one, which can tune the channel too, takes over.
        run(8_000, mapOf(police to 157), two)
        assertEquals(157, two.hold.held)
        assertEquals(157, LockOn.target?.channel)
    }

    @Test
    fun anAdapterThatCannotTuneTheChannelKeepsHopping() {
        val low = Adapter(350, UsbWifi.HOP_24) { UsbWifi.HOP_24 }
        run(1_000, emptyMap(), low)
        lock(157)
        run(5_000, emptyMap(), low)
        assertEquals(0, low.hold.held)
        assertTrue(low.hop.contentEquals(UsbWifi.HOP_24))
        run(5_000, emptyMap(), low)
        assertNull("nobody hears it: the lock ends", LockOn.target)
    }

    @Test
    fun theAntennaCheckGoesFirst() {
        val a = Adapter(200) { even }
        run(1_000, emptyMap(), a)
        lock(157)
        run(2_000, mapOf(police to 157), a)
        AntennaCheck.lock("02:00:00:00:00:09", 11)
        run(3_000, mapOf(police to 157), a)
        assertEquals(11, a.channel); assertEquals(11, AntennaCheck.holding)
        AntennaCheck.unlock()
        run(300, mapOf(police to 157), a)
        assertEquals("then back to the police signal", 157, a.channel)
    }

    @Test
    fun onePlannedChannelAloneIsFine() {
        val a = Adapter(200, intArrayOf(6)) { intArrayOf(6) }
        run(1_000, emptyMap(), a)
        lock(6)
        run(5_000, mapOf(police to 6), a)
        assertEquals(6, a.channel); assertEquals(6, a.hold.held)
        assertEquals(1, a.hop.size)
    }

    @Test
    fun whatTheOtherChannelsHaveStaysListedWhileLockedOnAndLeavesOnceNotHeard() {
        val others = mapOf("02:00:00:00:00:12" to 11, "02:00:00:00:00:13" to 44, "02:00:00:00:00:14" to 165)
        val a = Adapter(200) { even }
        run(8_000, others, a)
        lock(157)
        val gone = ArrayList<Long>()
        repeat(40) { run(1_000, others + (police to 157), a); if (a.frames.drain(now, a.freshMs()).size != 4) gone += now }
        assertEquals("never off the list while it is still there", emptyList<Long>(), gone)
        // One drives off: gone as soon as its channel was listened to twice without it.
        val left = now; val rest = others - "02:00:00:00:00:13"
        while (a.frames.drain(now, a.freshMs()).any { it.mac.endsWith("13") }) {
            run(500, rest + (police to 157), a); assertTrue(now - left < 60_000)
        }
        assertTrue("${now - left}", a.visits.count { it.first > left && it.second == 44 } <= 2)
        // Let go: the others stay while the plan comes round to them again.
        LockOn.release("test")
        repeat(15) { run(1_000, rest, a); assertEquals(2, a.frames.drain(now, a.freshMs()).count { !it.mac.equals(police, true) }) }
    }

    @Test
    fun aSignalDrivenPastIsLetGoThenRests() {
        fun second(level: Int) { repeat(9) { now += 100; LockOn.sample(level, now) }; now += 100 }
        lock(157)
        for (v in -85..-60 step 3) { second(v); LockOn.tick(now) }
        for (v in -63 downTo -80 step 3) { second(v); LockOn.tick(now) }
        assertTrue(LockOn.read(now)!!.passed)
        val from = now
        while (LockOn.target != null) { second(-82); LockOn.tick(now); assertTrue(now - from < 20_000) }
        assertTrue("some seconds of 'past it' first: ${now - from}", now - from >= 4_000)
        assertFalse("not again at once", lock(157))
        now += LockOn.PASSED_REST_MS + 1_000
        assertTrue("one that comes back is", lock(157))
    }

    // ---- the order of a round ([UsbWifi.arranged])

    /** Share of the visits on 149 to 165, and the visits to every channel, over [rounds] rounds. */
    private fun visits(rounds: Int, plan: (Int) -> IntArray) = (0 until rounds).flatMap { UsbWifi.hops(plan(it)).toList() }

    @Test
    fun policeChannelsFirstOnEveryAdapterAndNothingLeftOut() {
        val plans = mapOf<String, (Int) -> IntArray>(
            "two radar channels a round" to { Rtl8822buMonitor.hopCycle(it) },
            "all channels" to { _ -> Rtl8822buMonitor.ALL_CHANNELS + intArrayOf(169, 173) },
            "MT7921AU" to { k -> Mt7921uMonitor.roundPlan(k, emptySet()).map { Mt7921uMonitor.monitorChannel(it.first, it.second) }.toIntArray() })
        for ((name, plan) in plans) {
            UsbWifi.band = Prefs.WifiBand.ALL
            val before = visits(48, plan)
            UsbWifi.band = Prefs.WifiBand.POLICE
            val after = visits(48, plan)
            fun share(l: List<Int>) = l.count { it in 149..165 }.toDouble() / l.size
            assertTrue("$name: ${share(before)} to ${share(after)}", share(after) > 2 * share(before))
            assertEquals("$name: every channel still", before.toSet(), after.toSet())
        }
        // A 2.4 GHz-only adapter hops as ever.
        assertTrue(UsbWifi.hops(UsbWifi.HOP_24).contentEquals(UsbWifi.HOP_24))
    }

    @Test
    fun aChannelWithAPoliceHitLatelyComesRoundTwiceARound() {
        HopPlan.markHot(157); HopPlan.markHot(6); HopPlan.markHot(100)
        val plan = UsbWifi.hops(even).toList()
        assertEquals(even.size + 2, plan.size)
        for (c in even) assertEquals("channel $c", if (c == 157 || c == 6) 2 else 1, plan.count { it == c })
        assertTrue("apart, not one after the other", kotlin.math.abs(plan.indexOf(157) - plan.lastIndexOf(157)) in 8..16)
    }

    @Test
    fun theMt7921TunesEveryChannelItIsToldTo() {
        for (k in 0..11) for (c in UsbWifi.arranged(Mt7921uMonitor.numbers(Mt7921uMonitor.roundPlan(k, emptySet()))))
            assertEquals(c, Mt7921uMonitor.BY_NUMBER.getValue(c).let { Mt7921uMonitor.monitorChannel(it.first, it.second) })
    }
}
