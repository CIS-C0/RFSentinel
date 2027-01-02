package com.rfsentinel.app.sdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class RadioWatchTest {

    private val rate = 2_048_000
    private val n = 1024
    private val binHz = rate.toDouble() / n

    /** A flat -60 dB spectrum with a signal [snr] dB up at each frequency of [signals]. */
    private fun psd(center: Long, vararg signals: Pair<Long, Int>): FloatArray {
        val p = FloatArray(n) { -60f }
        for ((f, snr) in signals) {
            val mid = n / 2 + ((f - center) / binHz).roundToInt()
            for (k in mid - 2..mid + 2) if (k in 0 until n) p[k] = -60f + snr
        }
        return p
    }

    private val center = 807_000_000L         // a chunk in the 800 MHz public-safety band
    private val tower = 806_500_000L          // always on
    private val radio = 807_312_500L          // a handheld keying up

    private fun learn(w: RadioWatch, sweeps: Int, t0: Long = 0L): Long {
        var t = t0
        repeat(sweeps) { w.analyze(center, psd(center, tower to 40), rate, t); w.sweepDone(); t += 2_500 }
        return t
    }

    @Test
    fun theDonglesCrystalHarmonicIsNotARadio() {
        val w = RadioWatch()
        val t = learn(w, 8)
        val spur = 806_397_000L // 28 × 28.8 MHz, a few kHz off (the crystal's error)
        val p = psd(center, tower to 40).also { val k = n / 2 + ((spur - center) / binHz).roundToInt(); it[k] = -60f + 30 }
        assertTrue(w.analyze(center, p, rate, t).none { kotlin.math.abs(it.freqHz - spur) < 20_000 })
        // A radio keying up on that same channel (several bins wide) still is.
        val ev = w.analyze(center, psd(center, tower to 40, 806_400_000L to 42), rate, t + 2_500)
        assertEquals(806_400_000L, ev.single().freqHz)
    }

    @Test
    fun alwaysOnChannelsAreLearnedAndIgnored() {
        val w = RadioWatch()
        val t = learn(w, 10)
        assertTrue(w.busyChannels >= 1)
        assertTrue(w.analyze(center, psd(center, tower to 45), rate, t).isEmpty())
    }

    @Test
    fun aStrongBurstOnAQuietChannelIsReported() {
        val w = RadioWatch()
        val t = learn(w, 8)
        val ev = w.analyze(center, psd(center, tower to 40, radio to 42), rate, t)
        assertEquals(1, ev.size)
        assertEquals(radio, ev[0].freqHz)
        assertEquals(75, ev[0].confidence)
        assertEquals(RadioWatch.Kind.PUBLIC_SAFETY_MOBILE, ev[0].band.kind)
        // the same channel isn't a new report right away - only a repeat, for the live list and trend
        val again = w.analyze(center, psd(center, radio to 42), rate, t + 2_500)
        assertTrue(again.all { it.repeat })
        assertEquals(radio, again.single().freqHz)
    }

    @Test
    fun nothingIsReportedWhileLearning() {
        val w = RadioWatch()
        learn(w, 2)
        assertTrue(w.analyze(center, psd(center, radio to 45), rate, 10_000).isEmpty())
    }

    @Test
    fun weakSignalsAndSplatterAreNotReportedTwice() {
        val w = RadioWatch()
        val t = learn(w, 8)
        assertTrue(w.analyze(center, psd(center, radio to 20), rate, t).isEmpty()) // too weak for an alert
        val ev = w.analyze(center, psd(center, radio to 42, radio + 12_500 to 35), rate, t + 200_000)
        assertEquals(1, ev.size)
    }

    @Test
    fun sharedBandsNeedAStrongerSignalAndSkipConsumerRadios() {
        val c = 462_600_000L
        val w = RadioWatch()
        var t = 0L
        repeat(8) { w.analyze(c, psd(c), rate, t); w.sweepDone(); t += 2_500 }
        assertTrue(RadioWatch.excluded(462_625_000L))  // FRS / GMRS
        assertTrue(w.analyze(c, psd(c, 462_625_000L to 50), rate, t).isEmpty())
        val ev = w.analyze(c, psd(c, 462_900_000L to 50), rate, t + 1)
        assertEquals(1, ev.size)
        assertEquals("taxis and guards talk here too", 45, ev[0].confidence)
        assertTrue(w.analyze(c, psd(c, 463_100_000L to 36), rate, t + 2).single().confidence == 35)
    }

    @Test
    fun walkieTalkiesAreOnlyLookedAtToPlayThem() {
        val c = 462_000_000L
        val w = RadioWatch()
        var t = 0L
        repeat(8) { w.analyze(c, psd(c), rate, t); w.sweepDone(); t += 2_500 }
        // FRS channel 1 next to you, and the ghost its strong signal makes 200 kHz down.
        val air = psd(c, 462_562_500L to 60, 462_362_500L to 38)
        assertEquals(listOf(462_362_500L), w.analyze(c, air, rate, t).map { it.freqHz })
        w.walkies = true
        val ev = w.analyze(c, air, rate, t + 200_000)
        assertEquals(462_562_500L, ev.first().freqHz) // the strongest, played first
        assertTrue(ev.first().walkie)
        assertFalse(ev.single { it.freqHz == 462_362_500L }.walkie)
        // Its voice spilling into the next channel up, a little stronger there for a moment: still played on its own.
        val wide = psd(c, 462_562_500L to 50).also { p ->
            val mid = n / 2 + ((462_571_000L - c) / binHz).roundToInt()
            for (k in mid - 1..mid + 1) p[k] = -60f + 52
        }
        assertEquals(462_562_500L, RadioWatch.walkieHz(462_575_000L, c, wide, rate))
        assertEquals(151_820_000L, RadioWatch.walkieHz(151_825_000L, 151_500_000L, psd(151_500_000L, 151_820_000L to 40), rate))
        // A ghost's source (the tuner's image) named as a walkie channel, a little off; not one: nothing.
        assertEquals(462_587_500L, RadioWatch.walkieChannel(462_589_000L, RadioWatch.Config()))
        assertEquals(null, RadioWatch.walkieChannel(458_262_500L, RadioWatch.Config()))
        // Its user's own exclusion still wins.
        w.config = RadioWatch.Config(excluded = listOf(462_550_000L..462_575_000L))
        assertEquals(null, RadioWatch.walkieChannel(462_562_500L, w.config))
        assertTrue(w.analyze(c, air, rate, t + 400_000).none { it.walkie })
    }

    @Test
    fun planCoversEveryBandWithoutLteUplink() {
        val plan = RadioWatch.plan()
        assertEquals(37, plan.size)
        for (b in RadioWatch.BANDS) assertTrue(plan.any { it - RadioWatch.USABLE_HZ <= b.startHz })
        assertFalse(RadioWatch.BANDS.any { it.endHz > 814_000_000L && it.startHz < 849_000_000L && it.startHz > 806_000_000L })
    }

    @Test
    fun fftMatchesTheTransformsDefinition() {
        for (n in intArrayOf(4, 8, 16, 32, 512, 1024)) {
            val rnd = java.util.Random(n.toLong())
            val x = DoubleArray(n) { rnd.nextGaussian() }; val y = DoubleArray(n) { rnd.nextGaussian() }
            val re = x.copyOf(); val im = y.copyOf()
            RadioWatch.fft(re, im)
            for (k in 0 until n) {
                var sr = 0.0; var si = 0.0
                for (t in 0 until n) {
                    val a = -2 * Math.PI * k * t / n
                    sr += x[t] * Math.cos(a) - y[t] * Math.sin(a); si += x[t] * Math.sin(a) + y[t] * Math.cos(a)
                }
                assertEquals("n $n bin $k", sr, re[k], 1e-8); assertEquals("n $n bin $k", si, im[k], 1e-8)
            }
        }
    }

    @Test
    fun powerSpectrumPutsAToneInItsBin() {
        val count = 8192
        val iq = ByteArray(2 * count)
        val tone = 200_000.0
        for (i in 0 until count) {
            val ph = 2 * PI * tone * i / rate
            iq[2 * i] = (127.5 + 60 * cos(ph)).roundToInt().toByte()
            iq[2 * i + 1] = (127.5 + 60 * sin(ph)).roundToInt().toByte()
        }
        val p = RadioWatch.powerSpectrum(iq, count, n)
        val peak = p.indices.maxByOrNull { p[it] }!!
        assertEquals(n / 2 + (tone / binHz).roundToInt(), peak)
    }

    @Test
    fun channelSnrIsTheChannelAboveTheNoise() {
        // A P25 input check: a radio 30 dB up on the channel 250 kHz above the centre, nothing 400 kHz up.
        val psd = FloatArray(n) { -100f }
        psd[n / 2 + (250_000 / binHz).roundToInt() + 1] = -70f
        assertEquals(30, RadioWatch.channelSnrDb(psd, rate, 250_000L))
        assertEquals(0, RadioWatch.channelSnrDb(psd, rate, 400_000L))
    }

    @Test
    fun widePeakFindsAStationNotASpur() {
        // The antenna check: an FM station 30 dB up and 200 kHz wide, 400 kHz above the centre; a taller one-bin spur below it.
        val psd = FloatArray(n) { -100f }
        val station = n / 2 + (400_000 / binHz).roundToInt()
        for (k in station - 50..station + 50) psd[k] = -70f
        psd[n / 2 - (300_000 / binHz).roundToInt()] = -50f
        psd[n / 2] = -40f // the receiver's own DC spike
        val (offset, peak, floor) = RadioWatch.widePeak(psd, rate, 100_000L)
        assertEquals(400_000.0, offset.toDouble(), 60_000.0)
        assertEquals(30f, peak - floor, 0.5f)
        // Nothing but the spur: next to nothing above the noise.
        for (k in station - 50..station + 50) psd[k] = -100f
        val (_, p, f) = RadioWatch.widePeak(psd, rate, 100_000L)
        assertEquals(0f, p - f, 2f)
    }

    // ---- Settings > RTL-SDR radio ----

    @Test
    fun sensitivityMovesTheThresholds() {
        val w = RadioWatch()
        w.config = RadioWatch.Config(minSnrDb = 20)
        val t = learn(w, 8)
        // 25 dB: below the default 30, above a sensitivity of 20.
        val ev = w.analyze(center, psd(center, tower to 40, radio to 25), rate, t)
        assertEquals(60, ev.single().confidence)
        val dflt = RadioWatch()
        val t2 = learn(dflt, 8)
        assertTrue(dflt.analyze(center, psd(center, tower to 40, radio to 25), rate, t2).isEmpty())
    }

    @Test
    fun excludedRangesAndWatchedFrequencies() {
        val w = RadioWatch()
        w.config = RadioWatch.Config(
            excluded = listOf(807_300_000L..807_330_000L),
            targets = listOf(RadioWatch.Target(806_812_500L, "Dispatch"))
        )
        val t = learn(w, 8)
        val ev = w.analyze(center, psd(center, tower to 40, radio to 42, 806_812_500L to 20), rate, t)
        assertTrue(ev.none { it.freqHz == radio })                 // excluded
        val target = ev.single { it.target != null }
        assertEquals("Dispatch", target.target!!.label)
        assertEquals(RadioWatch.Kind.TARGET, target.band.kind)
    }

    @Test
    fun watchedFrequenciesOutsideTheBandsGetTheirOwnChunk() {
        val cfg = RadioWatch.Config(targets = listOf(RadioWatch.Target(121_500_000L, "x")))
        val plan = RadioWatch.plan(cfg)
        assertEquals(RadioWatch.plan().size + 1, plan.size)
        assertTrue(plan.any { kotlin.math.abs(121_500_000L - it) in 20_000L..800_000L })
    }
}
