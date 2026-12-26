package com.rfsentinel.app.sdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class AnalogVoiceTest {
    private val rate = P25Demod.SAMPLE_RATE

    /** An aircraft radio at [hz] talking (a 1 kHz tone, 60 % AM) while [on] (seconds) says so. */
    private fun aircraft(hz: Long, depth: Double = 0.6, amp: Double = 12.0, on: (Double) -> Boolean): (Long, Long) -> Pair<Double, Double> = { tuned, t ->
        val f = hz - tuned; val s = t.toDouble() / rate
        if (abs(f) > 950_000 || !on(s)) 0.0 to 0.0 else {
            val a = amp * (1 + depth * sin(2 * PI * 1_000 * s)); val p = 2 * PI * ((f * s) % 1.0)
            a * cos(p) to a * sin(p)
        }
    }

    private fun turn(d: SignalDongle, seconds: Double, log: (String) -> Unit = {}) = SdrTurn(d, { false }, { d.t > seconds * rate }, {}, log)

    @Test fun amPlaysTheVoiceAndEndsWhenItStops() {
        val d = SignalDongle(aircraft(120_000_600) { it < 2.0 })
        val pcm = ArrayList<Short>(); var opened = 0
        val t0 = System.nanoTime()
        val h = AnalogVoice(turn(d, 20.0), "test").play(120_000_000, AudioDemod.Mode.AM, 0.5, 1.0, 10.0, 297, { opened++ }) { b, n -> for (k in 0 until n) pcm += b[k] }
        println("played with the test signal's own cost: %.0f ms".format((System.nanoTime() - t0) / 1e6))
        assertEquals(1, opened)
        assertTrue("${h.seconds} s", h.seconds in 1.7..2.3)
        assertTrue(!h.bare && !h.steady)
        // The tone, by its zero crossings, in the middle of the voice; silence at the end.
        val a = pcm.subList(30_000 / 2, 30_000 * 3 / 2)
        val hz = a.zipWithNext().count { (x, y) -> x < 0 && y >= 0 }
        assertTrue("$hz Hz", hz in 960..1_040)
        assertTrue(pcm.takeLast(5_000).all { it.toInt() == 0 })
    }

    @Test fun noiseAndABareCarrierPlayNothing() {
        val quiet = SignalDongle({ _, _ -> 0.0 to 0.0 })
        val h = AnalogVoice(turn(quiet, 20.0), "test").play(120_000_000, AudioDemod.Mode.AM, 1.0, 1.0, 10.0, 297) { b, n -> assertTrue((0 until n).all { b[it].toInt() == 0 }) }
        assertEquals(0.0, h.seconds, 0.0)
        val spur = SignalDongle(aircraft(120_000_000, depth = 0.0, amp = 40.0) { true })
        assertTrue(AnalogVoice(turn(spur, 20.0), "test").play(120_000_000, AudioDemod.Mode.AM, 1.0, 1.0, 10.0, 297) { _, _ -> }.bare)
    }

    @Test fun theBandIsSearchedAndAChannelThatNeverStopsIsLeftAlone() {
        val always = aircraft(127_500_000, amp = 40.0) { true }; val talk = aircraft(123_025_000) { it % 6 > 2 }
        val d = SignalDongle({ tuned, t -> val a = always(tuned, t); val b = talk(tuned, t); a.first + b.first to a.second + b.second })
        val played = ArrayList<Long>(); val logs = ArrayList<String>()
        val turn = SdrTurn(d, { false }, { played.size >= 3 || d.t > 60L * rate }, {}, { logs += it; println(it) })
        AirbandWatch(turn, { emptyList() }) { hz, _ ->
            played += AirbandWatch.channel(hz)
            AnalogVoice.Heard(1.0, 20, bare = false, steady = AirbandWatch.channel(hz) == 127_500_000L)
        }.run()
        assertEquals(listOf(127_500_000L, 123_025_000L, 123_025_000L), played)
        assertTrue("no frequency in the log", logs.none { it.contains("123.") || it.contains("127.") })
    }

    @Test fun typedFrequenciesOnly() {
        assertEquals(123_025_000L, AirbandWatch.channel(123_026_100L)); assertEquals(118_008_333L, AirbandWatch.channel(118_008_300L))
        val centres = AirbandWatch.centres(listOf(119_000_000L, 119_300_000L, 125_000_000L))
        assertEquals(listOf(118_750_000L, 124_750_000L), centres)
        val w = AirbandWatch(turn(SignalDongle({ _, _ -> 0.0 to 0.0 }), 0.0), { emptyList() }) { _, _ -> error("not played") }
        val found = listOf(P25Hunt.Candidate(123_028_000L, 15f), P25Hunt.Candidate(130_000_000L, 40f))
        assertEquals(123_025_000L, w.pick(found, listOf(123_025_000L))?.hz)
        assertEquals(130_000_000L, w.pick(found, emptyList())?.hz)
    }
}
