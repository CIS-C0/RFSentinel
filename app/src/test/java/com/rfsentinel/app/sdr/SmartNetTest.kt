package com.rfsentinel.app.sdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class SmartNetTest {

    private val controlHz = 853_762_500L // channel 0x6E of the 800 MHz plan
    private val control = 0x6E

    /** The transmitter: address, group and command to the 84 bits sent. The CRC is OP25's, shared with the decoder. */
    private fun word(addr: Int, group: Boolean, cmd: Int): IntArray {
        val info = ArrayList<Int>()
        for (k in 15 downTo 0) info += addr xor 0xCC38 shr k and 1
        info += if (group) 0 else 1
        for (k in 9 downTo 0) info += cmd xor 0x0D5 shr k and 1
        val crc = SmartNet.crc(info.toIntArray()) xor 0x3FF
        for (k in 9 downTo 0) info += crc shr k and 1
        info += 0 // the 38th bit
        val coded = IntArray(76); var before = 0
        for ((k, b) in info.withIndex()) { coded[2 * k] = b; coded[2 * k + 1] = b xor before; before = b }
        val sent = IntArray(76)
        for (k in 0 until 19) for (l in 0 until 4) sent[k + l * 19] = coded[k * 4 + l]
        return intArrayOf(1, 0, 1, 0, 1, 1, 0, 0) + sent
    }

    private val idle = Triple(0x1234, false, 0x2F8)
    /** What a site sends: who it is, an analog call, a digital one, an encrypted one, a radio joining a talkgroup. */
    private val site = listOf(
        idle, Triple(0x2A41, true, 0x308), Triple(0x1F10, false, control), idle,
        Triple(0x0123, true, 0x308), Triple(0x4560, true, 0x10), Triple(0x0456, true, 0x321), Triple(0x7890, true, 0x20), idle,
        Triple(0x0789, true, 0x308), Triple(0x1238, true, 0x30), Triple(0x0123, false, 0x308), Triple(0x4560, false, 0x310),
        Triple(0x4560, true, 0x10))
    private fun bits(words: List<Triple<Int, Boolean, Int>>) = words.flatMap { word(it.first, it.second, it.third).toList() }.toIntArray()

    private fun transmit(bits: IntArray, offsetHz: Double, amp: Double, noise: Double, turned: Boolean = false) = TestRadio(P25Demod.SAMPLE_RATE).apply {
        val per = P25Demod.SAMPLE_RATE.toDouble() / SmartNet.BAUD
        add((bits.size * per).toInt(), offsetHz, amp, noise) { k -> if ((bits[(k / per).toInt()] == 1) != turned) 2_300.0 else -2_300.0 }
    }

    @Test fun aWordSurvivesABitErrorAndABrokenOneIsRefused() {
        val w = word(0x4560, true, 0x10).copyOfRange(8, 84)
        assertEquals(SmartNet.Osw(0x4560, true, 0x10), SmartNet.decode(w))
        for (k in 0 until 72) assertEquals("bit $k", SmartNet.Osw(0x4560, true, 0x10), SmartNet.decode(w.copyOf().also { it[k / 4 + k % 4 * 19] = 1 - it[k / 4 + k % 4 * 19] }))
        assertNull(SmartNet.decode(IntArray(76) { it % 3 % 2 }))
        // A word built apart from this code, from OP25's constants.
        val made = "1011001010001100011110000111101010000111100010101100001000101000000111100111"
        assertEquals(SmartNet.Osw(0x1234, false, 0x2F8), SmartNet.decode(IntArray(76) { made[it] - '0' }))
    }

    @Test fun aSiteOnTheAirGivesItsCallsWithTheCrystalOffAndNoise() {
        for (turned in listOf(false, true)) {
            val heard = ArrayList<P25Tsbk.Msg>()
            val parser = SmartNet.Parser(controlHz + 1_100)
            val demod = SmartNet.Demod(250_000L) { heard += parser.add(it) }
            val ms = transmit(bits(List(12) { site }.flatten()), 250_000 + 1_100.0, 14.0, 14.0, turned).play("SmartNet", demod::feed)
            assertTrue("${demod.good} good, ${demod.bad} bad", demod.good > 12 * site.size * 0.9)
            assertTrue("off by ${demod.centreHz}", abs(demod.centreHz - 1_100) < 300)
            val log = P25Log(); heard.forEach { log.add(it, 1_000L) }
            assertEquals(0x2A41, log.summary().site?.sysId)
            assertEquals(controlHz, log.hz(log.summary().site!!.channel))
            val calls = log.takeCalls().associateBy { it.tg }
            assertEquals(setOf(0x4560, 0x7890, 0x1230), calls.keys)
            assertEquals(851_412_500L, calls[0x4560]?.hz)
            assertTrue(calls[0x1230]!!.encrypted && !calls[0x4560]!!.encrypted)
            assertEquals(setOf(0x7890), parser.digital)
            assertEquals(setOf(0x4560, 0x1230), parser.analog)
            assertTrue(P25Tsbk.Affiliation(0x0123, 0x4560) in heard)
            assertTrue("$ms ms", ms < 500)
        }
    }

    @Test fun bandPlansFollowWhereTheControlChannelIs() {
        assertEquals(SmartNet.Plan.REBANDED, SmartNet.planFor(0x6E, 853_762_500L))
        assertEquals(SmartNet.Plan.SPLINTER, SmartNet.planFor(0x6E, 853_750_000L))
        assertEquals(SmartNet.Plan.STANDARD, SmartNet.planFor(0x1C0, 851_012_500L + 0x1C0 * 25_000L))
        assertEquals(SmartNet.Plan.REBANDED, SmartNet.planFor(0x1C0, 851_225_000L))
        assertEquals(SmartNet.Plan.BAND_900, SmartNet.planFor(0x10, 935_212_500L))
        assertNull(SmartNet.Plan.REBANDED.channel(0x308)); assertNull(SmartNet.Plan.REBANDED.channel(0x321)); assertNull(SmartNet.Plan.REBANDED.channel(0x2F8))
    }

    @Test fun noiseAndOtherSignalsGiveNothing() {
        var words = 0
        val noise = SmartNet.Demod(250_000L) { if (it != null) words++ }
        TestRadio(P25Demod.SAMPLE_RATE, 7).apply { add(20 * P25Demod.SAMPLE_RATE, 0.0, 0.0, 20.0) }.play("SmartNet on noise", noise::feed)
        // The right speed and tones, but random bits.
        val rnd = java.util.Random(9)
        val other = SmartNet.Demod(250_000L) { if (it != null) words++ }
        transmit(IntArray(36_000) { rnd.nextInt(2) }, 250_000.0, 40.0, 5.0).play("SmartNet on random bits", other::feed)
        assertTrue("$words false words, a control channel needs four in 0.4 s", words <= 1)
    }

    @Test fun findsTheControlChannelAndHandsOverCallsToPlay() {
        val bits = bits(site); val per = P25Demod.SAMPLE_RATE / SmartNet.BAUD.toDouble()
        var phase = 0.0
        val dongle = SignalDongle({ tuned, t ->
            val f = controlHz + 900 - tuned
            if (abs(f) > 950_000) 0.0 to 0.0 else {
                phase = (phase + 2 * PI * (f + if (bits[((t / per).toLong() % bits.size).toInt()] == 1) 2_300 else -2_300) / P25Demod.SAMPLE_RATE) % (2 * PI)
                30 * cos(phase) to 30 * sin(phase)
            }
        })
        val logs = ArrayList<String>(); val played = ArrayList<Pair<Int?, Boolean>>(); val log = P25Log()
        val turn = SdrTurn(dongle, { false }, { played.size >= 2 || dongle.t > 60L * P25Demod.SAMPLE_RATE }, {}, { logs += it; println(it) })
        val watch = SmartNetWatch(turn, null, { m -> log.add(m, dongle.t * 1000 / P25Demod.SAMPLE_RATE); log.takeCalls().lastOrNull { !it.encrypted } }) { c, digital -> played += c.tg to digital }
        watch.run()
        assertEquals(setOf(0x4560 to false, 0x7890 to true), played.toSet())
        assertTrue(abs(watch.lockHz!! - controlHz - 900) < 1_500)
        assertTrue("no frequency in the log", logs.none { it.contains("853.") })
    }
}
