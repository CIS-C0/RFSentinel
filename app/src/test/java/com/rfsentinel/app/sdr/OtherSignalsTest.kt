package com.rfsentinel.app.sdr

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/** Recorded channels that hold other systems must give no ship and no SmartNet site. Runs where RFS_IQ names folders (separated by |) of 48 kHz I/Q WAV files. */
class OtherSignalsTest {
    @Test fun recordingsOfOtherSystemsGiveNothing() {
        val files = System.getenv("RFS_IQ").orEmpty().split('|').filter { it.isNotEmpty() }.flatMap { File(it).listFiles().orEmpty().toList() }
            .filter { it.name.endsWith(".wav") }
        assumeTrue(files.isNotEmpty())
        var words = 0; var locks = 0; var ships = 0; var seconds = 0.0; val t0 = System.nanoTime()
        for (f in files) {
            val b = f.readBytes(); val n = (b.size - 44) / 4
            if (n <= 0) continue
            fun at(k: Int) = (b[44 + 2 * k].toInt() and 0xff) or (b[45 + 2 * k].toInt() shl 8)
            var top = 1; for (k in 0 until 2 * n) top = maxOf(top, abs(at(k)))
            val iq = ByteArray(2 * n) { (127.5 + at(it) * 120.0 / top).toInt().toByte() }
            val smart = SmartNet.Demod(0, P25Record.RATE) { }
            smart.feed(iq, n); Ais.Demod(0, P25Record.RATE) { ships++ }.feed(iq, n)
            words += smart.good; if (smart.good >= 4) locks++; seconds += n / P25Record.RATE.toDouble()
        }
        println("CPU other systems: ${files.size} recordings, %.0f s, $words SmartNet words, $locks locks, $ships ships, %.0f ms".format(java.util.Locale.US, seconds, (System.nanoTime() - t0) / 1e6))
        assertEquals("SmartNet locks", 0, locks); assertEquals("ships", 0, ships)
    }
}
