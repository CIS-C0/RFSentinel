package com.rfsentinel.app.esp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EspSdrTest {
    @Test fun recognisesInfo() {
        assertTrue(EspSdr.recognises("S3SDR 6 burst 16380\n"))
        assertTrue(!EspSdr.recognises("xtal: 9617 ppb (stored)"))
    }

    @Test fun picksSixteenOrTwenty() {
        // From esp-sdr's ESP32 and ESP32-S31 LIMITS replies.
        assertEquals(6 to 16_000_000, EspSdr.pickRate("""LIMITS {"gain":[0,63,1],"bandwidth":[1,40,1,0],"rates":[80000000,40000000,16000000],"bits":[8,10]}"""))
        assertEquals(2 to 20_000_000, EspSdr.pickRate("""LIMITS {"rates":[80000000,40000000,20000000,10000000],"bits":[8,10]}"""))
    }

    @Test fun readsDataHeader() {
        assertEquals(4096 to 0xdeadbeefL, EspSdr.header("DATA 4096 deadbeef 256"))
        assertNull(EspSdr.header("ERR busy"))
    }

    @Test fun toneLandsOnItsSideOfCentre() {
        // A tone at +2 MHz (16 MS/s) sent as (I, -Q): after undoing the sign it must sit above the centre bin.
        val n = 4096; val data = ByteArray(n * 2)
        for (k in 0 until n) {
            val a = 2 * Math.PI * 2e6 / 16e6 * k
            data[2 * k] = (100 * Math.cos(a)).toInt().toByte()
            data[2 * k + 1] = (-100 * Math.sin(a)).toInt().toByte()
        }
        val s = EspSdr.spectrum(data, n)
        val peak = s.indices.maxByOrNull { s[it] }!!
        assertEquals(640.0, peak.toDouble(), 2.0)
    }
}
