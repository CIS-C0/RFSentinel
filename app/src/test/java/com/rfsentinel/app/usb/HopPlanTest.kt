package com.rfsentinel.app.usb

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Settings › USB WiFi bands › Police channels first ([HopPlan]). */
class HopPlanTest {
    private val h24 = UsbWifi.HOP_24.toList()
    private val h5 = listOf(36, 40, 44, 48, 149, 153, 157, 161, 165)
    private val dfs = intArrayOf(52, 56, 60, 64, 100, 104, 108, 112, 116, 120, 124, 128, 132, 136, 140, 144)
    private val all = (h24 + h5 + dfs.toList()).toSet()

    @After fun clear() = HopPlan.clearHot()

    @Test
    fun policeChannelsGetMostVisits() {
        val c = HopPlan.police(0, all, dfs).toList()
        assertEquals(4, c.count { it == 149 })
        assertEquals(3, c.count { it == 157 })
        for (ch in listOf(153, 161, 165)) assertEquals("ch $ch", 2, c.count { it == ch })
        for (ch in listOf(1, 6, 11)) assertEquals("ch $ch", 1, c.count { it == ch })
        assertEquals(20, c.size)
    }

    @Test
    fun twoBandChangesACycle() {
        for (k in 0 until 20) {
            val c = HopPlan.police(k, all, dfs).toList()
            val changes = (c + c.first()).zipWithNext().count { (a, b) -> (a <= 14) != (b <= 14) }
            assertEquals("cycle $k", 2, changes)
        }
    }

    @Test
    fun everyChannelComesRound() {
        val seen = (0 until 80).flatMap { HopPlan.police(it, all, dfs).toList() }.toSet()
        assertEquals(all, seen)
    }

    @Test
    fun gapsAndShares() {
        val cycles = (0 until 80).map { HopPlan.police(it, all, dfs) }
        val gap = HopPlan.longestGapMs(cycles, 116, 40)
        assertTrue("149 every ${gap[149]} ms", gap.getValue(149) <= 1_000)
        for (ch in listOf(153, 157, 161, 165)) assertTrue("ch $ch every ${gap[ch]} ms", gap.getValue(ch) <= 1_500)
        for (ch in listOf(1, 6, 11)) assertTrue("ch $ch every ${gap[ch]} ms", gap.getValue(ch) <= 3_000)
        for (ch in h24) assertTrue("ch $ch every ${gap[ch]} ms", gap.getValue(ch) <= 30_000)
        val slots = cycles.flatMap { it.toList() }
        val u3 = slots.count { it >= 149 }.toDouble() / slots.size
        assertTrue("UNII-3 share $u3", u3 in 0.6..0.7)
    }

    @Test
    fun hotChannelGetsAnExtraVisit() {
        val before = HopPlan.police(0, all, dfs).count { it == 40 }
        HopPlan.markHot(40, 1_000L)
        assertEquals(listOf(40), HopPlan.hotChannels(2_000L))
        val after = HopPlan.police(0, all, dfs, HopPlan.hotChannels(2_000L)).count { it == 40 }
        assertEquals(before + 1, after)
        assertTrue("cools off", HopPlan.hotChannels(1_000L + HopPlan.HOT_MS + 1).isEmpty())
    }

    @Test
    fun adapterWithoutSomeChannelsSkipsThem() {
        val noDfs = (h24 + h5).toSet()
        val c = HopPlan.police(3, noDfs, IntArray(0)).toList()
        assertTrue(c.all { it in noDfs })
        assertEquals(4, c.count { it == 149 })
        val only24 = h24.toSet()
        assertEquals(setOf(1, 6, 11, HopPlan.OTHER_24[3]), HopPlan.police(3, only24, IntArray(0)).toSet())
    }

    @Test
    fun gapIncludesTheWrap() {
        val g = HopPlan.longestGapMs(listOf(intArrayOf(149, 1, 6)), 100, 0)
        assertEquals(300L, g[149])
    }
}
