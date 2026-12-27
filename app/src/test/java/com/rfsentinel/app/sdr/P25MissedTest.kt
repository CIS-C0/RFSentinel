package com.rfsentinel.app.sdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class P25MissedTest {
    private fun call(encrypted: Boolean = false, phase2: Boolean = false) =
        P25History.Call(0, 100, null, null, 1, 851_000_000, false, encrypted, null, phase2)

    @Test
    fun saysWhyCallsWerentPlayed() {
        val m = P25Missed().apply { start(1_000) }
        val played = call()
        m.calls(listOf(played), played)
        assertNull(m.line(61_000))
        m.calls(listOf(call(), call(), call(encrypted = true), call(phase2 = true)), null)
        assertEquals("Not played: 2 while another call was on · 1 Phase 2, not supported yet · 1 encrypted", m.line(61_000))
        m.away(30_000)
        assertEquals("50 % of the time on calls, new ones missed meanwhile: a second SDR avoids that", m.line(61_000)!!.lines()[1])
        m.start(70_000)
        assertNull(m.line(70_000))
    }
}
