package com.rfsentinel.app.sdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SameTest {
    private val header = "ZCZC-CIV-LEW-000000-000001+0130-0010000-TEST/ONE-"

    private fun send(r: TestRadio, text: String, noise: Double = 14.0) {
        val bytes = List(16) { 0xAB } + text.map { it.code }
        val tones = bytes.flatMap { b -> (0 until 8).map { if (b shr it and 1 == 1) Same.MARK else Same.SPACE } }.toDoubleArray()
        r.add(P25Demod.SAMPLE_RATE, 0.0, 0.0, noise)
        // Crystal 3 kHz off.
        r.tones(tones, Same.BAUD, 28_000.0, 20.0, noise, 3_000.0)
    }

    @Test fun threeCopiesGiveOneAlert() {
        val radio = TestRadio(P25Demod.SAMPLE_RATE)
        repeat(3) { send(radio, header) }
        radio.add(P25Demod.SAMPLE_RATE, 0.0, 0.0, 14.0)
        val got = ArrayList<Same.Alert>()
        val demod = Same.Demod(25_000L) { got += it }
        radio.play("SAME, one channel", demod::feed)
        assertEquals("${demod.bursts} heard", listOf(Same.Alert("CIV", "LEW", 2, 90)), got)
        assertTrue(got[0].urgent)
        assertEquals("Law enforcement warning, for 1 h 30 min, 2 areas", got[0].words)
    }

    @Test fun aWrongLetterInEachCopyIsOutvoted() {
        val bad = listOf(6, 12, 40).map { header.substring(0, it) + "#" + header.substring(it + 1) }
        assertEquals(header, Same.vote(bad))
        assertNull(Same.parse("ZCZC-garbage"))
        assertEquals(false, Same.parse(header.replace("LEW", "TOR"))!!.urgent)
    }

    @Test fun noiseGivesNothing() {
        val got = ArrayList<Same.Alert>()
        val demod = Same.Demod(25_000L) { got += it }
        TestRadio(P25Demod.SAMPLE_RATE, 6).apply { add(20 * P25Demod.SAMPLE_RATE, 0.0, 0.0, 20.0) }.play("SAME on noise", demod::feed)
        assertEquals(emptyList<Same.Alert>(), got)
        assertEquals(0, demod.bursts)
    }
}
