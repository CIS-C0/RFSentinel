package com.rfsentinel.app.sdr

import org.junit.Assert.assertEquals
import org.junit.Test

class SignalLogTest {
    @Test fun findsBurstsAboveNoise() {
        val db = FloatArray(101) { -90f }
        for (i in 20..24) db[i] = -60f
        db[22] = -50f
        db[80] = -70f
        val (noise, b) = SignalLog.bursts(SdrWaterfall.Segment(2_400_000_000L, 2_500_000_000L, db, "2.4 GHz"))
        assertEquals(-90f, noise)
        assertEquals(2, b.size)
        assertEquals(Triple(2_420_000_000L, 2_424_000_000L, -50f), b[0])
        assertEquals(2_480_000_000L, b[1].first)
    }

    @Test fun quietOrEmptyHasNone() {
        assertEquals(0, SignalLog.bursts(SdrWaterfall.Segment(0, 100, FloatArray(50) { -90f }, null)).second.size)
        assertEquals(0, SignalLog.bursts(SdrWaterfall.Segment(0, 100, FloatArray(3) { -20f }, null)).second.size)
    }
}
