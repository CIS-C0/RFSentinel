package com.rfsentinel.app.util

import com.rfsentinel.app.esp.V2x
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PreemptionLogTest {
    private fun msg(kind: V2x.Kind, preempt: Boolean = false) = V2x.Message("02:00:00:00:00:01", kind, null, 1.5, 2.5,
        usRole = 13, intersection = 4321, preempt = preempt)

    @Test fun saysWhatWasHeardNeverWhereOrWho() {
        val line = PreemptionLog.line(msg(V2x.Kind.SRM))!!
        for (secret in listOf("02:00", "4321", "1.5", "2.5")) assertEquals(false, secret in line)
        assertNull(PreemptionLog.line(msg(V2x.Kind.BSM)))
        assertNull(PreemptionLog.line(msg(V2x.Kind.SPAT)))
        assertEquals("SPaT light preempted", PreemptionLog.line(msg(V2x.Kind.SPAT, preempt = true)))
    }

    @Test fun aRepeatedLineIsLoggedOnceAMinute() {
        val out = ArrayList<String>()
        for (now in longArrayOf(1_000, 1_100, 30_000, 62_000)) PreemptionLog.note("repeat test", now) { out += it }
        assertEquals(2, out.size)
    }
}
