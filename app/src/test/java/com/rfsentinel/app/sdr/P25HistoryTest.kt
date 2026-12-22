package com.rfsentinel.app.sdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class P25HistoryTest {

    @Test
    fun lineRoundTripsAndSummaryCounts() {
        val day = 24 * 60 * 60_000L
        val now = 10 * day
        val a = P25History.Call(now - 1_000, 1234, null, 5001, 0x1A2, 851_012_500L, emergency = true, encrypted = false, site = "1A3-1-4")
        val b = P25History.Call(now - 3 * day, 1234, null, 5002, null, null, emergency = false, encrypted = true, site = null)
        val p = P25History.Call(now - 2_000, null, 777, 5003, 0x10, null, emergency = false, encrypted = false, site = null)
        assertEquals(a, P25History.parse(P25History.line(a)))
        assertEquals(b, P25History.parse(P25History.line(b)))
        assertNull(P25History.parse(P25History.HEADER))

        val s = P25History.summarize(listOf(b, p, a), now)
        val tg = s.first { it.tg == 1234 }
        assertEquals(1, tg.lastDay); assertEquals(2, tg.lastWeek); assertEquals(2, tg.all)
        assertEquals(2, tg.radios)
        assertTrue(tg.emergency && tg.encrypted)
        assertEquals(777, s.first { it.tg == null }.target)
        assertEquals(1234, s.first().tg) // most recent call first
    }

    private val min = 60_000L
    private val day = 24 * 60 * min
    private val now = 20 * day
    private fun call(t: Long, tg: Int, site: String? = "1A3-1-4") =
        P25History.Call(t, tg, null, 1, null, null, emergency = false, encrypted = false, site = site)
    /** [minutes] of listening that end at [end]. */
    private fun heard(end: Long, minutes: Int, site: String = "1A3-1-4") = (1..minutes).map { P25History.Listened(end - it * min, site, 60) }

    @Test
    fun unusualNeedsABaselineAndAClearRise() {
        // Heard 30 min at this hour on each of the 4 days before, and 30 min now. Talkgroup 100: 2 calls a day, 12 now.
        // 200: as busy as ever. 300: never heard before.
        val listened = (0..4).flatMap { d -> heard(now - d * day, 30) }
        val past = (1..4).flatMap { d -> (1..2).map { call(now - d * day - it * min, 100) } + (1..6).map { call(now - d * day - it * min, 200) } }
        val nowCalls = (1..12).map { call(now - it * min, 100) } + (1..6).map { call(now - it * min, 200) } + (1..7).map { call(now - it * min, 300) }
        val u = P25History.unusual(past + nowCalls, listened, now)
        assertEquals(listOf(100, 300), u.map { it.tg })
        assertEquals(2.0, u[0].usual, 0.001)
        assertEquals(30, u[0].minutes); assertEquals(4, u[0].days); assertEquals("1A3", u[0].system)
        assertTrue(!u[0].new && u[1].new)
        // Two days of listening before: no baseline yet.
        assertTrue(P25History.unusual(past + nowCalls, (0..2).flatMap { d -> heard(now - d * day, 30) }, now).isEmpty())
    }

    @Test
    fun hoursNotHeardAreNotQuietHours() {
        // 6 calls in 5 min now; the days before the SDR heard 5 min a day at other hours, 6 calls each: as busy as ever.
        val before = (1..4).map { now - it * day - 6 * 60 * min }
        val calls = before.flatMap { t -> (1..6).map { call(t - it * 40_000L, 100) } } + (1..6).map { call(now - it * 40_000L, 100) }
        assertTrue(P25History.unusual(calls, before.flatMap { heard(it, 5) } + heard(now, 5), now).isEmpty())
        // Calls logged before listening was kept, or none kept at all: nothing to compare with.
        assertTrue(P25History.unusual(calls, heard(now, 5), now).isEmpty())
        assertTrue(P25History.unusual(calls, emptyList(), now).isEmpty())
    }

    @Test
    fun aSiteNewToYouAndAnotherSystemsSameNumberDoNotCount() {
        val listened = (0..4).flatMap { d -> heard(now - d * day, 30) } + heard(now, 30, "1A3-1-9") + heard(now, 30, "2B4-1-1")
        // Site 9 was never heard before today; system 2B4 uses the same number.
        assertTrue(P25History.unusual((1..12).map { call(now - it * min, 100, "1A3-1-9") }, listened, now).isEmpty())
        assertTrue(P25History.unusual((1..12).map { call(now - it * min, 100, "2B4-1-1") }, listened, now).isEmpty())
        val known = (1..12).map { call(now - it * min, 100) }
        assertEquals(listOf(12), P25History.unusual(known + (1..12).map { call(now - it * min, 100, "2B4-1-1") }, listened, now).map { it.recent })
    }

    @Test
    fun listeningIsCountedPerSiteOnlyWhileMessagesCome() {
        val log = P25Log()
        val t = 1_000 * min
        log.add(P25Tsbk.Site(0xABCDE, 0x1A3, 1, 4, 0x10), t)
        for (s in 1..90) log.add(P25Tsbk.GrantUpdate(emptyList()), t + s * 1_000L)
        // Back after another scan's turn: the time away wasn't listening.
        log.add(P25Tsbk.GrantUpdate(emptyList()), t + 300_000L)
        log.add(P25Tsbk.GrantUpdate(emptyList()), t + 302_000L)
        val l = log.takeListened()
        assertEquals(92, l.sumOf { it.seconds })
        assertEquals(setOf("1A3-1-4"), l.map { it.site }.toSet())
        assertTrue(log.takeListened().isEmpty())
        assertEquals(l[0], P25History.parseListened("${l[0].time},${l[0].site},${l[0].seconds}"))
    }
}
