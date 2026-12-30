package com.rfsentinel.app.sdr

import com.rfsentinel.app.sdr.P25TestSignal.ldu
import com.rfsentinel.app.sdr.P25TestSignal.voice
import com.rfsentinel.app.sdr.P25TestSignal.withStatus
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class P25VoiceTest {

    /** A call's terminator after its sync, padded to an LDU's length. */
    private fun tdu(): IntArray {
        val d = IntArray(816)
        P25TestSignal.dibitsOf(P25Frame.nidCodeword(0x293 shl 4 or 0x3) shl 1, 32).copyInto(d)
        return withStatus(d)
    }

    /** [dibits] on the air as the dongle hears them: 250 kHz up, plus 700 Hz of crystal error, 8-bit I/Q. */
    private fun iq(dibits: IntArray): ByteArray {
        val rate = P25Demod.SAMPLE_RATE
        val perSymbol = rate / P25Demod.SYMBOL_RATE
        val iq = ByteArray(dibits.size * perSymbol * 2)
        val rnd = java.util.Random(9)
        var phase = 0.0; var k = 0
        for (d in dibits) repeat(perSymbol) {
            phase += 2 * PI * (250_700.0 + P25TestSignal.hz(d)) / rate
            iq[k++] = (127.5 + 50 * cos(phase) + rnd.nextGaussian() * 4).roundToInt().coerceIn(0, 255).toByte()
            iq[k++] = (127.5 + 50 * sin(phase) + rnd.nextGaussian() * 4).roundToInt().coerceIn(0, 255).toByte()
        }
        return iq
    }

    private fun chunks(iq: ByteArray, feed: (ByteArray, Int) -> Unit) {
        var at = 0
        while (at < iq.size) { val len = minOf(16_384, iq.size - at); feed(iq.copyOfRange(at, at + len), len / 2); at += len }
    }

    @Test
    fun theInterleaveCoversEveryBitOnce() {
        val seen = HashSet<Int>()
        for (k in 0 until 72) { seen += P25Voice.IW[k] * 32 + P25Voice.IX[k]; seen += P25Voice.IY[k] * 32 + P25Voice.IZ[k] }
        assertEquals(144, seen.size)
        for (c in 0 until 8) for (j in 0 until P25Voice.SIZE[c]) assertTrue("word $c bit $j", c * 32 + j in seen)
    }

    @Test
    fun codewordsComeBackAndErrorsAreCorrected() {
        val v = voice(1)
        val f = P25Voice.decode(ldu(P25Voice.DUID_LDU2, v))!!
        assertEquals(0x293, f.nid.nac)
        assertEquals(9, f.voice.size)
        for (i in 0 until 9) { assertArrayEquals(v[i], f.voice[i].bits); assertEquals(0, f.voice[i].errors) }
        assertEquals(P25Voice.ALGID_CLEAR, f.algid)
        assertFalse(f.encrypted)

        // A few dibits hit in the third codeword: Golay and Hamming put it right.
        val hit = ldu(P25Voice.DUID_LDU1, v) { d -> for (k in listOf(2, 30, 61)) d[P25Voice.VOICE_AT[2] + k] = d[P25Voice.VOICE_AT[2] + k] xor 1 }
        val g = P25Voice.decode(hit)!!
        assertNull(g.algid)
        assertArrayEquals(v[2], g.voice[2].bits)
        assertTrue(g.voice[2].errors > 0)
    }

    @Test
    fun anEncryptedCallIsTold() {
        assertTrue(P25Voice.decode(ldu(P25Voice.DUID_LDU2, voice(2), algid = 0x84))!!.encrypted)
    }

    @Test
    fun aRecordedCallIsDecoded() {
        // Two LDUs on the air, recorded as P25Record does.
        val v1 = voice(3); val v2 = voice(4)
        val dibits = IntArray(60) { (it * 5 + 1) % 4 } + P25TestSignal.SYNC + ldu(P25Voice.DUID_LDU1, v1) +
            P25TestSignal.SYNC + ldu(P25Voice.DUID_LDU2, v2) + IntArray(60) { it % 4 }
        val rec = P25Record.Baseband(250_000L)
        chunks(iq(dibits), rec::feed)

        val out = P25Voice.decodeRecording(rec.wav())
        assertEquals(2, out.frames.size)
        for (i in 0 until 9) {
            assertArrayEquals(v1[i], out.frames[0].voice[i].bits)
            assertArrayEquals(v2[i], out.frames[1].voice[i].bits)
        }
        assertEquals(P25Voice.ALGID_CLEAR, out.frames[1].algid)
        // 18 codewords of 20 ms each, as 8 kHz mono.
        assertEquals(44 + 18 * ImbeDecoder.N * 2, P25Voice.speechWav(out.frames).size)
        val enc = P25Voice.decode(ldu(P25Voice.DUID_LDU2, v1, algid = 0x84))!!
        assertEquals(0, P25Voice.speechWav(listOf(enc, enc)).size)
        // One garbled LDU2 alone is skipped, the rest kept.
        assertEquals(44 + 9 * ImbeDecoder.N * 2, P25Voice.speechWav(listOf(out.frames[0], enc)).size)
    }

    @Test
    fun aCallIsFollowedLiveUntilItsTerminator() {
        val dibits = IntArray(60) { (it * 5 + 1) % 4 } + P25TestSignal.SYNC + ldu(P25Voice.DUID_LDU1, voice(5)) +
            P25TestSignal.SYNC + ldu(P25Voice.DUID_LDU2, voice(6)) + P25TestSignal.SYNC + tdu() +
            // Well after the terminator: more voice, which isn't played.
            IntArray(1_200) { it % 4 } + P25TestSignal.SYNC + ldu(P25Voice.DUID_LDU1, voice(7)) + IntArray(60) { it % 4 }
        var played = 0
        val follow = P25Follow(250_000.0) { assertEquals(ImbeDecoder.N, it.size); played++ }
        chunks(iq(dibits), follow::feed)
        assertEquals(2, follow.frames)
        assertEquals(18, played)
        assertTrue(follow.ended)

        // An encrypted call (two LDU2s say so) ends it before anything more is played.
        var later = 0
        val enc = P25Follow(250_000.0) { later++ }
        chunks(iq(IntArray(60) { it % 4 } + P25TestSignal.SYNC + ldu(P25Voice.DUID_LDU2, voice(8), algid = 0x84) +
            P25TestSignal.SYNC + ldu(P25Voice.DUID_LDU2, voice(8), algid = 0x84) + IntArray(60) { it % 4 }), enc::feed)
        assertTrue(enc.ended)
        assertEquals("encrypted (ALGID 0x84)", enc.endedBy)
        assertEquals(0, later)

        // A grant that said clear: two garbled LDU2s alike (not a cipher ID) don't end it; a real cipher still does.
        fun twice(algid: Int) = iq(IntArray(60) { it % 4 } + P25TestSignal.SYNC + ldu(P25Voice.DUID_LDU2, voice(8), algid = algid) +
            P25TestSignal.SYNC + ldu(P25Voice.DUID_LDU2, voice(8), algid = algid) + IntArray(60) { it % 4 })
        val weak = P25Follow(250_000.0, grantClear = true) {}
        chunks(twice(0x00), weak::feed)
        assertFalse(weak.ended)
        assertEquals(2, weak.garbled)
        val secure = P25Follow(250_000.0, grantClear = true) {}
        chunks(twice(0x84), secure::feed)
        assertTrue(secure.ended)

        // One garbled LDU2 reading as encrypted: skipped, the call goes on.
        var heard = 0
        val noisy = P25Follow(250_000.0) { heard++ }
        chunks(iq(IntArray(60) { it % 4 } + P25TestSignal.SYNC + ldu(P25Voice.DUID_LDU2, voice(8), algid = 0x84) +
            P25TestSignal.SYNC + ldu(P25Voice.DUID_LDU1, voice(9)) + P25TestSignal.SYNC + ldu(P25Voice.DUID_LDU2, voice(10)) +
            IntArray(60) { it % 4 }), noisy::feed)
        assertFalse(noisy.ended)
        assertEquals(1, noisy.garbled)
        assertEquals(2, noisy.frames)
        assertEquals(18, heard)
    }

    @Test
    fun terminatorsBeforeTheVoiceDontEndTheCall() {
        fun frame(d: IntArray) = P25TestSignal.SYNC + d
        val waiting = (0 until 8).flatMap { frame(tdu()).toList() }.toIntArray() // 1.4 s of them while the radio keys up
        val talk = frame(ldu(P25Voice.DUID_LDU1, voice(21))) + frame(ldu(P25Voice.DUID_LDU2, voice(22)))
        var played = 0
        val call = P25Follow(250_000.0, grantClear = true) { played++ }
        // Another radio talks right after the first one's terminator: same call.
        chunks(iq(waiting + talk + frame(tdu()) + talk + frame(tdu()) + IntArray(2_400) { it % 4 }), call::feed)
        assertEquals(36, played)
        assertEquals("terminator", call.endedBy)

        // An encrypted one after it is never heard, whatever the grant said of the first.
        val secret = IntArray(12).also { it[2] = 1 }
        var heard = 0
        val next = P25Follow(250_000.0, grantClear = true) { heard++ }
        chunks(iq(IntArray(60) { it % 4 } + talk + frame(tdu()) + frame(ldu(P25Voice.DUID_LDU2, voice(8), algid = 0x84)) +
            frame(ldu(P25Voice.DUID_LDU1, voice(11), lc = secret)) + IntArray(60) { it % 4 }), next::feed)
        assertEquals(18, heard)
        assertTrue(next.ended)

        // Terminators, then nothing: nobody will talk.
        val nobody = P25Follow(250_000.0) { }
        chunks(iq(waiting + IntArray(4_800 * 5 / 4) { it % 4 }), nobody::feed)
        assertEquals("terminator, no voice", nobody.endedBy)
    }

    @Test
    fun aReleasedChannelEndsTheCallAtOnce() {
        fun frame(d: IntArray) = P25TestSignal.SYNC + d
        val release = intArrayOf(0x4F, 0, 0, 0, 0, 0, 0xFF, 0xFF, 0xFF)
        val names = intArrayOf(0x4F, 0, 0, 0, 0, 0, 0x0A, 0x0B, 0x0C) // a radio's own end of transmission
        // Five wrong dibits, in five of its words, are corrected.
        val hurt = P25Frame.stripStatus(P25TestSignal.tdulc(release)).also { for (i in 0 until 5) it[33 + 13 * i] = it[33 + 13 * i] xor 3 }
        assertArrayEquals(release, P25Voice.endLc(hurt))
        assertNull(P25Voice.endLc(IntArray(816) { (it * it + it / 7) % 4 }))

        val talk = frame(ldu(P25Voice.DUID_LDU1, voice(21))) + frame(ldu(P25Voice.DUID_LDU2, voice(22)))
        var played = 0
        val call = P25Follow(250_000.0, grantClear = true) { played++ }
        // A release from before the call, a reply after a radio's terminator (followed), then the release and another call.
        chunks(iq(frame(P25TestSignal.tdulc(release)) + talk + frame(P25TestSignal.tdulc(names)) + talk +
            frame(P25TestSignal.tdulc(release)) + talk + IntArray(60) { it % 4 }), call::feed)
        assertEquals(36, played)
        assertEquals("terminator, channel released", call.endedBy)
    }

    @Test
    fun theTalkersNameIsReadOffTheAir() {
        fun part(k: Int, text: String) = IntArray(9) { if (it == 0) 0x32 + k else if (it == 1) 0xA4 else text.getOrNull(it - 2)?.code ?: 0 }
        val user = intArrayOf(0x00, 0x00, 0x00, 0x00, 0x01, 0x2C, 0x0A, 0x0B, 0x0C)
        val sent = listOf(part(0, "UNIT 12"), user, part(1, " NORTH"))
        val call = P25Follow(250_000.0, grantClear = true) {}
        chunks(iq(IntArray(60) { it % 4 } + sent.withIndex().flatMap { (i, lc) ->
            (P25TestSignal.SYNC + ldu(P25Voice.DUID_LDU1, voice(30L + i), lc = P25TestSignal.hexWords(lc))).toList() } + IntArray(60) { it % 4 }), call::feed)
        assertEquals(3, call.frames)
        assertEquals(0x0A0B0C, call.talker)
        assertEquals("UNIT 12 NORTH", call.alias)
    }

    @Test
    fun anEncryptedCallIsKnownFromItsLinkControlAndNeverPlayed() {
        // Link control as 12 six-bit words: service options (byte 2) 0x40 is bit 17, word 2's last bit.
        val encrypted = IntArray(12).also { it[2] = 1 }
        assertEquals(true, P25Voice.lcEncrypted(P25Voice.decode(ldu(P25Voice.DUID_LDU1, voice(11), lc = encrypted))!!.lc!!))
        assertEquals(false, P25Voice.lcEncrypted(IntArray(9)))
        var heard = 0
        val f = P25Follow(250_000.0) { heard++ }
        chunks(iq(IntArray(60) { it % 4 } + P25TestSignal.SYNC + ldu(P25Voice.DUID_LDU1, voice(11), lc = encrypted) +
            P25TestSignal.SYNC + ldu(P25Voice.DUID_LDU2, voice(12)) + IntArray(60) { it % 4 }), f::feed)
        assertTrue(f.ended)
        assertEquals("encrypted (link control)", f.endedBy)
        assertEquals(0, heard)

        // A vendor's link control (MFID 0x90: bits 8 and 11) says nothing: held back for a few frames, then played.
        val vendor = IntArray(12).also { it[1] = 9 }
        assertNull(P25Voice.lcEncrypted(P25Voice.decode(ldu(P25Voice.DUID_LDU1, voice(13), lc = vendor))!!.lc!!))
        fun frames(n: Int) = IntArray(60) { it % 4 } + (0 until n).flatMap { (P25TestSignal.SYNC + ldu(P25Voice.DUID_LDU1, voice(13L + it), lc = vendor)).toList() } +
            IntArray(60) { it % 4 }
        var early = 0
        val held = P25Follow(250_000.0) { early++ }
        chunks(iq(frames(P25Follow.HOLD_FRAMES - 1)), held::feed)
        assertEquals(P25Follow.HOLD_FRAMES - 1, held.frames)
        assertEquals(0, early)
        var late = 0
        val played = P25Follow(250_000.0) { late++ }
        chunks(iq(frames(P25Follow.HOLD_FRAMES)), played::feed)
        assertEquals(9 * P25Follow.HOLD_FRAMES, late)
        // A grant that said clear plays at once.
        var granted = 0
        val g = P25Follow(250_000.0, grantClear = true) { granted++ }
        chunks(iq(frames(1)), g::feed)
        assertEquals(9, granted)
    }
}
