package com.rfsentinel.app.sdr

import com.rfsentinel.app.sdr.P25TestSignal.block
import com.rfsentinel.app.sdr.P25TestSignal.frame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Simulcast: the same signal from two transmitters, one later and a little off in frequency, so it fades and smears. */
class P25SimulcastTest {

    private val message = byteArrayOf(0x80.toByte(), 0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x09)
    private fun filler(n: Int) = IntArray(n) { (it * 7 + 3) % 4 }
    private val frames = 200
    /** A control channel's one-block frames, back to back. */
    private val control = filler(40) + (0 until frames).flatMap { (P25TestSignal.SYNC + frame(0x293, P25Frame.DUID_TSDU, block(message), size = 156)).toList() } + filler(400)

    private fun feed(demod: P25Demod, iq: DoubleArray) { for (n in 0 until iq.size / 2) demod.feedChannel(iq[2 * n], iq[2 * n + 1]) }

    private class Heard { var good = 0; var counted = 0; var failed = 0 }
    private fun listen(iq: DoubleArray): Heard {
        val h = Heard()
        lateinit var demod: P25Demod
        demod = P25Demod(0.0, mod = P25Demod.Mod.LSM) { f ->
            val d = P25Frame.decode(f, demod.soft, 0x293)
            for (t in d.tsbks) assertTrue(t.bytes.contentEquals(message))
            h.good += d.tsbks.size; h.failed += d.badBlocks
            h.counted += P25Frame.decode(f, null, 0x293).tsbks.size
        }
        feed(demod, iq)
        return h
    }

    @Test
    fun twoTransmittersOutOfStepAreRead() {
        // 83 µs apart, 30 Hz off, noise. Before the matched filter and the soft bits: 0 of these 200 blocks.
        val h = listen(P25TestSignal.twoPaths(P25TestSignal.lsm(control), delay = 4, gain = 0.8, beatHz = 30.0, noise = 0.5, seed = 1))
        println("two paths, noisy: ${h.good} of $frames, ${h.counted} counting bits, ${h.failed} failed")
        assertTrue("${h.good} of $frames", h.good >= frames * 0.7)
        assertTrue("soft ${h.good}, counted ${h.counted}", h.good > h.counted * 1.4)
        // Each frame lost counts once, not as the three blocks it could have had.
        assertTrue("${h.failed} failed", h.good + h.failed <= frames)
        // 125 µs apart, little noise.
        val far = listen(P25TestSignal.twoPaths(P25TestSignal.lsm(control), delay = 6, gain = 0.8, beatHz = 30.0, noise = 0.1, seed = 2))
        println("two paths, far apart: ${far.good} of $frames")
        assertTrue("${far.good} of $frames", far.good >= frames * 0.8)
    }

    @Test
    fun voiceFadingAtTheEdgeOfRangeIsPlayable() {
        // LDU1s of all-zero words: codeword 0 of every word, scrambled by the PN sequence of 0.
        val words = IntArray(8)
        val pn = P25Voice.pn(0); var k = 0
        for (c in 1..6) for (j in P25Voice.SIZE[c] - 1 downTo 0) if (pn[k++] == 1) words[c] = words[c] xor (1 shl j)
        val codeword = IntArray(72) { i -> (words[P25Voice.IW[i]] shr P25Voice.IX[i] and 1) shl 1 or (words[P25Voice.IY[i]] shr P25Voice.IZ[i] and 1) }
        val d = IntArray(816)
        P25TestSignal.dibitsOf(P25Frame.nidCodeword(0x293 shl 4 or P25Voice.DUID_LDU1) shl 1, 32).copyInto(d)
        for (at in P25Voice.VOICE_AT) codeword.copyInto(d, at)
        val data = ArrayDeque(d.toList())
        val ldu = IntArray(P25Voice.LDU_DIBITS) { i -> if ((i + 25) % 36 == 0) 2 else data.removeFirst() }
        val iq = P25TestSignal.lsm(filler(40) + (0 until 20).flatMap { (P25TestSignal.SYNC + ldu).toList() } + filler(40))
        var all = 0; var soft = 0; var counted = 0; var wrong = 0
        lateinit var demod: P25Demod
        demod = P25Demod(0.0, P25Voice.LDU_DIBITS, P25Demod.Mod.LSM) { f ->
            val v = P25Voice.decode(f, demod.soft, 0x293) ?: return@P25Demod
            all += v.voice.size
            val played = v.voice.filter { it.errors <= 5 }
            soft += played.size; wrong += played.count { c -> (0 until 48).any { c.bits[it].toInt() != 0 } } // the four Golay words
            counted += P25Voice.decode(f)?.voice?.count { it.errors <= 5 } ?: 0
        }
        feed(demod, P25TestSignal.twoPaths(iq, delay = 3, gain = 0.5, beatHz = 20.0, noise = 0.8, seed = 3))
        println("voice: $all codewords, $soft played, $counted counting bits, $wrong wrong")
        assertTrue("$all codewords", all >= 150)
        assertTrue("soft $soft, counted $counted of $all", soft > counted * 1.5)
        assertTrue("$wrong wrong of $soft", wrong <= soft / 20)
    }

    @Test
    fun aVoiceFrameWhoseSyncFadedIsReadAnyway() {
        val sent = List(6) { P25TestSignal.voice(40L + it) }
        // The third and fourth frames' syncs with 4 of their 24 symbols the other way round: a match of 0.67, under the usual limit.
        val hurt = P25TestSignal.SYNC.copyOf().also { for (k in intArrayOf(3, 9, 14, 20)) it[k] = it[k] xor 3 }
        val iq = P25TestSignal.lsm(filler(40) + (0 until 6).flatMap { ((if (it == 2 || it == 3) hurt else P25TestSignal.SYNC) + P25TestSignal.ldu(5 + 5 * (it % 2), sent[it])).toList() } + filler(60))
        for (i in iq.indices) iq[i] *= 1000.0
        var right = 0
        lateinit var demod: P25Demod
        demod = P25Demod(0.0, P25Voice.LDU_DIBITS, P25Demod.Mod.LSM) { f ->
            P25Voice.decode(f, demod.soft, 0x293)?.let { v -> if (sent.any { s -> s.indices.all { s[it].contentEquals(v.voice[it].bits) } }) right++ }
        }
        feed(demod, iq)
        assertEquals(6, right)
    }

    @Test
    fun c4fmIsReadThroughItToo() {
        // What a C4FM site sends: the frequency moves, the strength doesn't. 300 Hz off centre.
        var phase = 0.0; val rnd = java.util.Random(4)
        val iq = DoubleArray(control.size * P25Demod.SPS * 2)
        for (n in 0 until iq.size / 2) {
            phase += 2 * PI * (300 + P25TestSignal.hz(control[n / P25Demod.SPS])) / P25Demod.CHANNEL_RATE
            iq[2 * n] = 1000 * (cos(phase) + rnd.nextGaussian() * 0.3); iq[2 * n + 1] = 1000 * (sin(phase) + rnd.nextGaussian() * 0.3)
        }
        assertEquals(frames, listen(iq).good)
    }

    @Test
    fun aBareCarrierIsNoSync() {
        for (hz in listOf(0.0, 500.0, -500.0)) {
            val demod = P25Demod(0.0, mod = P25Demod.Mod.LSM) { }
            feed(demod, DoubleArray(96_000) { i -> val w = 2 * PI * hz * (i / 2) / P25Demod.CHANNEL_RATE; 1000 * if (i % 2 == 0) cos(w) else sin(w) })
            assertEquals(0, demod.syncs)
        }
    }
}
