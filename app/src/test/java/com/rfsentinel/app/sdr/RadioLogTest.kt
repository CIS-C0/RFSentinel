package com.rfsentinel.app.sdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RadioLogTest {

    private val band = RadioWatch.Band("UHF", 450_000_000L, 470_000_000L, RadioWatch.Kind.SHARED)

    @Test
    fun rowsSayWhatTheyDecodedAs() {
        RadioLog.clear()
        RadioLog.observe(RadioWatch.Event(468_312_500L, 60, band, 50), null, 0, 1_000L)
        assertNull(RadioLog.current(1_000L).single().digital)
        RadioLog.digital(468_312_500L, "digital radio (NXDN) · clear")
        RadioLog.observe(RadioWatch.Event(468_312_500L, 55, band, 50, repeat = true), null, 0, 2_000L)
        assertEquals("digital radio (NXDN) · clear", RadioLog.current(2_000L).single().digital)
        RadioLog.digital(462_562_500L, "digital radio (NXDN)") // not listed (a walkie-talkie): nothing added
        RadioLog.observe(RadioWatch.Event(806_000_000L, 40, band, 50, p25Nac = 0x293), null, 0, 3_000L)
        assertEquals("P25 digital radio", RadioLog.current(3_000L).first().digital)
        assertEquals(2, RadioLog.current(3_000L).size)
        RadioLog.observe(RadioWatch.Event(381_500_000L, 30, RadioWatch.TETRA_BAND, 65, tdma = true), null, 0, 4_000L)
        assertEquals("TETRA radio", RadioLog.current(4_000L).first().digital)
        RadioLog.clear()
    }

    @Test
    fun rawSignalsAreListedOneRowEachWithTheirSource() {
        RadioLog.clear()
        val ps = RawSignatures.Found(RawSignatures.Kind.PS49, 4_942_530_000L, 5_000_000L, 22, "HackRF")
        RadioLog.raw(ps, 1_000L)
        RadioLog.raw(ps.copy(centerHz = 4_942_560_000L, snrDb = 30), 2_000L) // same 100 kHz row
        val row = RadioLog.current(2_000L).single()
        assertEquals(4_942_500_000L, row.freqHz)
        assertEquals(30, row.peakSnrDb)
        assertEquals("heard by HackRF", row.digital)
        assertEquals(RawSignatures.Kind.PS49.label, row.bandLabel)
        // A hopper keeps one row wherever it is heard, so muting it holds.
        RadioLog.raw(RawSignatures.Found(RawSignatures.Kind.HOPPER, 2_412_000_000L, 1_000_000L, 0), 3_000L)
        RadioLog.raw(RawSignatures.Found(RawSignatures.Kind.HOPPER, 2_470_000_000L, 1_000_000L, 0), 4_000L)
        assertEquals(1, RadioLog.current(4_000L).count { it.freqHz == RadioLog.HOPPER_HZ })
        // One that can't be told keeps its own, and neither ever alerts.
        RadioLog.raw(RawSignatures.Found(RawSignatures.Kind.UNKNOWN, 2_440_000_000L, 1_000_000L, 0), 5_000L)
        assertEquals(RadioLog.LISTED_ONLY, RadioLog.current(5_000L).map { it.freqHz }.toSet() - 4_942_500_000L)
        RadioLog.clear()
    }
}
