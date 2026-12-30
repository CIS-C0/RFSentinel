package com.rfsentinel.app.sdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DmrTest {

    @Test
    fun blockCodesMatchTheirParityChecks() {
        for ((h, code, dmin) in listOf(Triple(Dmr.HAMMING_H, Dmr.HAMMING, 4), Triple(Dmr.QR_H, Dmr.QR, 6))) {
            val rows = h.size / 16
            for (cw in code) for (r in 0 until rows) {
                var p = 0
                for (c in 0 until 16) p = p xor ((cw shr (15 - c)) and h[r * 16 + c])
                assertEquals(0, p)
            }
            var min = 16
            for (i in code.indices) for (j in 0 until i) min = minOf(min, Integer.bitCount(code[i] xor code[j]))
            assertEquals(dmin, min)
        }
        assertEquals(0x55, Dmr.decode(Dmr.QR[0x55] xor 0b1000_0000_0100_0000, Dmr.QR, 2))
        assertEquals(-1, Dmr.decode(Dmr.QR[0x55] xor 0b1010_0000_0100_0000, Dmr.QR, 2))
        assertEquals(0x3A5, Dmr.decode(Dmr.HAMMING[0x3A5] xor 0x0100, Dmr.HAMMING, 1))
    }

    // ---- a synthetic DMR call ----

    /**
     * A mobile's bursts on the air at [rate]: each in its 30 ms slot, the [other] slot's bursts after them; ±3 = ±0.6 · [sign]
     * plus [dc]. [marker]: the 12 symbols between two bursts, where a repeater says which slot comes next (TACT, CACH).
     */
    private fun air(bursts: List<IntArray>, rate: Int, dc: Double, sign: Int, other: List<IntArray> = emptyList(), marker: () -> Int = { 0 }): DoubleArray {
        val sym = ArrayList<Int>()
        repeat(200) { sym += 0 }
        for ((k, b) in bursts.withIndex()) {
            for (x in b) sym += DigitalAir.symbol(x)
            repeat(12) { sym += marker() }
            val o = other.getOrNull(k)
            for (i in 0 until Dmr.BURST) sym += o?.let { DigitalAir.symbol(it[i]) } ?: 0
            repeat(12) { sym += marker() }
        }
        repeat(400) { sym += 0 }
        val sps = rate.toDouble() / Dmr.BAUD
        return DoubleArray((sym.size * sps).toInt()) { sign * 0.2 * sym[(it / sps).toInt()] + dc }
    }

    private val speech = IntArray(49).also { it[2] = 1; it[39] = 1; it[10] = 1; it[20] = 1 }

    @Test
    fun clearCallIsDecodedWithItsIds() {
        val lc = embeddedLc(0, 1234, 567)
        val frames = superframe(speech, 0, lc) + superframe(speech, 0, lc)
        var samples = 0
        val dmr = Dmr(32_000, 32_000) { samples += it.size }
        for (v in air(frames, 32_000, 0.05, 1)) dmr.sample(v)
        assertEquals(12, dmr.bursts)
        assertEquals(0, dmr.cipher)
        assertEquals(2, dmr.linkControls)
        assertEquals(1234, dmr.destination)
        assertEquals(567, dmr.source)
        assertEquals(3, dmr.heldFrames) // burst A, before the first EMB said clear
        assertEquals(33, dmr.voiceFrames)
        assertEquals(0, dmr.ambeErrors)
        assertEquals(33 * 160 * 4, samples)
    }

    @Test
    fun theOtherWayUpIsFoundFromTheSyncRhythm() {
        val lc = embeddedLc(0, 1, 2)
        val frames = (0 until 5).flatMap { superframe(speech, 0, lc) }
        val dmr = Dmr(32_000) { }
        for (v in air(frames, 32_000, 0.0, -1)) dmr.sample(v)
        assertEquals(1, dmr.polarityFlips)
        assertEquals(0, dmr.cipher)
        assertTrue(dmr.voiceFrames >= 6 * 3)
    }

    @Test
    fun encryptedCallsAreNotPlayed() {
        // The EMB's PI flag: known from burst B on.
        val pi = Dmr(32_000) { }
        for (v in air(superframe(speech, 1, embeddedLc(0, 1, 2)), 32_000, 0.0, 1)) pi.sample(v)
        assertEquals(1, pi.cipher)
        assertEquals("encrypted", Dmr.cipherLabel(pi.cipher))
        assertEquals(0, pi.voiceFrames)
        // Only the link control's privacy bit (no PI): B-D play, burst E completes it and nothing plays after.
        val so = Dmr(32_000) { }
        val lc = embeddedLc(0x40, 1, 2)
        for (v in air(superframe(speech, 0, lc) + superframe(speech, 0, lc), 32_000, 0.0, 1)) so.sample(v)
        assertEquals(1, so.cipher)
        assertEquals(9, so.voiceFrames)
        assertEquals(2 * 3 + 6 * 3, so.encryptedFrames)
    }

    @Test
    fun headerAndTerminatorNameTheCall() {
        val d = Dmr(32_000) { }
        val lc = lcBits(0, 0, 1234, 567)
        val sent = dataBurst(Dmr.LC_HEADER, full(lc, 0x96))
        // Four wrong bits spread over the burst, and one in the slot type, are corrected.
        for (i in intArrayOf(3, 30, 51, 90, 120)) sent[i] = sent[i] xor 1
        assertTrue(d.dataBurst(sent, false))
        assertEquals(1234, d.destination); assertEquals(567, d.source); assertEquals(1, d.headers); assertTrue(d.confirmed)
        val t = Dmr(32_000) { }
        assertTrue(!t.dataBurst(dataBurst(Dmr.LC_END, full(lc, 0x99)), false)) // not the followed call's
        assertTrue(t.dataBurst(dataBurst(Dmr.LC_END, full(lc, 0x99)), true))
        assertEquals(567, t.source)
    }

    @Test
    fun headersSayEncrypted() {
        val d = Dmr(32_000) { }
        assertTrue(d.dataBurst(dataBurst(Dmr.LC_HEADER, full(lcBits(0, 0x40, 1, 2), 0x96)), false))
        assertEquals(1, d.cipher)
        val p = Dmr(32_000) { }
        val pi = IntArray(80) { it % 3 % 2 }
        val b = ByteArray(10) { Nxdn.value(pi, it * 8, 8).toByte() }
        val crc = P25Frame.remainder(b + byteArrayOf(0, 0)) xor 0xffff xor 0x6969
        assertTrue(p.dataBurst(dataBurst(Dmr.PI_HEADER, pi + bitsOf(crc.toLong(), 16)), false))
        assertEquals(1, p.cipher)
        assertTrue(!p.dataBurst(dataBurst(Dmr.PI_HEADER, pi + bitsOf(crc.toLong() xor 4, 16)), false))
    }

    @Test
    fun aFailedCheckShowsNoIds() {
        val r = java.util.Random(4)
        val d = Dmr(32_000) { }
        // A good code word around a link control whose own check is wrong, then random bursts and random embedded fields.
        val bad = full(lcBits(0, 0, 1234, 567), 0x96).also { it[70] = it[70] xor 1 }
        assertTrue(!d.dataBurst(dataBurst(Dmr.LC_HEADER, bad), false))
        repeat(20_000) { d.dataBurst(IntArray(Dmr.BURST) { r.nextInt(4) }, true); d.linkControl(IntArray(128) { r.nextInt(2) }) }
        assertEquals(-1, d.source); assertEquals(-1, d.destination); assertEquals(-1, d.cipher)
    }

    @Test
    fun aTalkerAliasIsNotEncryption() {
        val d = Dmr(32_000) { }
        val alias = lcBits(4, 0x55, 0x414243, 0x444546)
        assertTrue(d.linkControl(embedded(alias)))
        assertEquals(-1, d.cipher); assertEquals(-1, d.source)
    }

    @Test
    fun theOtherSlotsCallStaysApart() {
        // Our call on one slot; between its bursts the other slot's header, voice and terminator of an encrypted call.
        val ours = List(3) { superframe(speech, 0, embeddedLc(0, 1234, 567)) }.flatten()
        val otherLc = lcBits(0, 0x40, 99, 88)
        val other = listOf(dataBurst(Dmr.LC_HEADER, full(otherLc, 0x96))) + superframe(speech, 1, embeddedLc(0x40, 99, 88)) +
            dataBurst(Dmr.LC_END, full(otherLc, 0x99))
        // The same with a repeater's slot markers all misread: a call is kept by its 60 ms rhythm, never by them.
        val r = java.util.Random(21)
        for (marker in listOf({ 0 }, { DigitalAir.symbol(r.nextInt(4)) })) {
            val dmr = Dmr(32_000) { }
            for (v in air(ours, 32_000, 0.0, 1, other, marker)) dmr.sample(v)
            assertEquals(1234, dmr.destination); assertEquals(567, dmr.source); assertEquals(0, dmr.cipher)
            assertEquals(51, dmr.voiceFrames); assertEquals(0, dmr.encryptedFrames)
        }
    }

    @Test
    fun headerOverTheAirThenTheNextCallStartsClean() {
        val lc = lcBits(0, 0x40, 1234, 567)
        val dmr = Dmr(32_000) { }
        // Encrypted by its header alone: nothing of it is played, not even before the embedded info is in.
        val first = listOf(dataBurst(Dmr.LC_HEADER, full(lc, 0x96))) + superframe(speech, 0, embeddedLc(0x40, 1234, 567)) + dataBurst(Dmr.LC_END, full(lc, 0x99))
        for (v in air(first, 32_000, 0.05, 1)) dmr.sample(v)
        assertEquals(2, dmr.headers); assertEquals(1234, dmr.destination); assertEquals(567, dmr.source)
        assertEquals(0, dmr.voiceFrames); assertEquals(18, dmr.encryptedFrames)
        // The next one, clear, its embedded info unreadable: no ID left from the last.
        for (v in air(superframe(speech, 0, IntArray(128) { it % 2 }), 32_000, 0.05, 1)) dmr.sample(v)
        assertEquals(-1, dmr.source); assertEquals(0, dmr.cipher); assertEquals(15, dmr.voiceFrames)
    }

    @Test
    fun noiseIsNotDmr() {
        val r = java.util.Random(11)
        val dmr = Dmr(32_000) { }
        repeat(32_000 * 5) { dmr.sample(r.nextGaussian() * 0.3) }
        assertEquals(0, dmr.bursts)
        assertTrue(!dmr.active)
    }

    /** GPS Info LC bits: FLCO 8, error 1 (under 20 m), and a spot in each hemisphere sign. */
    @Test fun gpsInfoLinkControl() {
        fun bits(lat: Double, lon: Double, err: Int): IntArray {
            val d = IntArray(72)
            fun put(at: Int, width: Int, v: Int) { for (i in 0 until width) d[at + i] = (v shr (width - 1 - i)) and 1 }
            put(2, 6, Dmr.GPS_INFO); put(20, 3, err)
            put(23, 25, Math.round(lon * (1 shl 25) / 360.0).toInt() and ((1 shl 25) - 1))
            put(48, 24, Math.round(lat * (1 shl 24) / 180.0).toInt() and ((1 shl 24) - 1))
            return d
        }
        val g = Dmr.gpsInfo(bits(12.3456, -23.4567, 1))!!
        assertEquals(12.3456, g[0], 1e-4); assertEquals(-23.4567, g[1], 1e-4); assertEquals(20.0, g[2], 0.0)
        val s = Dmr.gpsInfo(bits(-33.86, 151.21, 7))!!
        assertEquals(-33.86, s[0], 1e-4); assertEquals(151.21, s[1], 1e-4); assertEquals(-1.0, s[2], 0.0)
        assertNull(Dmr.gpsInfo(IntArray(72)))
    }

    companion object {
        /** A frame's 36 dibits as sent: [AmbeDecoder.frame] run backwards (where each dibit's two bits land). */
        fun ambeDibits(fr: Array<IntArray>) = IntArray(36) { i ->
            fun pos(x: Int): Pair<Int, Int> { val f = AmbeDecoder.frame { if (it == i) x else 0 }; val r = f.indexOfFirst { row -> row.any { it == 1 } }; return r to f[r].indexOf(1) }
            val (hr, hc) = pos(2); val (lr, lc) = pos(1)
            fr[hr][hc] shl 1 or fr[lr][lc]
        }

        fun bitsOf(v: Long, len: Int) = IntArray(len) { ((v shr (len - 1 - it)) and 1).toInt() }

        /** The 128 bits of a link control (group call [dst] from [src], service options [options]) as bursts B-E send them. */
        fun embeddedLc(options: Int, dst: Int, src: Int) = embedded(lcBits(0, options, dst, src))

        /** A link control's 72 bits: opcode, options, destination, source. */
        fun lcBits(flco: Int, options: Int, dst: Int, src: Int) =
            bitsOf(flco.toLong(), 8) + bitsOf(0L, 8) + bitsOf(options.toLong(), 8) + bitsOf(dst.toLong(), 24) + bitsOf(src.toLong(), 24)

        /** [lc] with its three Reed-Solomon bytes, masked: a header's or terminator's 96 bits. */
        fun full(lc: IntArray, mask: Int): IntArray {
            val p = IntArray(3)
            for (i in 0 until 9) {
                val f = Nxdn.value(lc, i * 8, 8) xor p[2]
                p[2] = p[1] xor times(f, 14); p[1] = p[0] xor times(f, 56); p[0] = times(f, 64)
            }
            return lc + bitsOf((p[2] xor mask).toLong(), 8) + bitsOf((p[1] xor mask).toLong(), 8) + bitsOf((p[0] xor mask).toLong(), 8)
        }
        private fun times(a: Int, b: Int): Int { var x = a; var r = 0; for (i in 0 until 8) { if (b shr i and 1 == 1) r = r xor x; x = x shl 1; if (x > 255) x = x xor 0x11d }; return r }

        /** A data burst of [type]: 96 [info] bits as BPTC(196,96), the slot type and the data sync. */
        fun dataBurst(type: Int, info: IntArray): IntArray {
            val m = Array(13) { IntArray(15) }
            for (i in 0 until 96) if (i < 8) m[0][3 + i] = info[i] else m[1 + (i - 8) / 11][(i - 8) % 11] = info[i]
            fun parity(h: Int, len: Int, bit: (Int) -> Int) = (0 until len).sumOf { (h shr (len - 1 - it) and 1) * bit(it) } % 2
            for (r in 0 until 9) for (p in 0 until 4) m[r][11 + p] = parity(Dmr.ROW_H[p], 11) { m[r][it] }
            for (c in 0 until 15) for (p in 0 until 4) m[9 + p][c] = parity(Dmr.COL_H[p], 9) { m[it][c] }
            val sent = IntArray(196)
            for (i in 0 until 195) sent[(i + 1) * 181 % 196] = m[i / 15][i % 15]
            val slot = bitsOf(Dmr.SLOT_TYPE[1 shl 4 or type].toLong(), 20)
            val sync = IntArray(48) { val plus = Dmr.VOICE[1][it / 2] == 3; if (it % 2 == 1) 1 else if (plus) 1 else 0 }
            val bits = sent.copyOf(98) + slot.copyOf(10) + sync + slot.copyOfRange(10, 20) + sent.copyOfRange(98, 196)
            return IntArray(Dmr.BURST) { bits[2 * it] shl 1 or bits[2 * it + 1] }
        }

        /** [data] as bursts B-E send it. */
        fun embedded(data: IntArray): IntArray {
            var sum = 0; for (i in 0 until 9) sum += Nxdn.value(data, i * 8, 8)
            val crc = sum % 31
            val m = Array(8) { IntArray(16) }
            var k = 0
            for (r in 0 until 7) {
                val info = IntArray(11)
                val n = if (r < 2) 11 else 10
                for (c in 0 until n) info[c] = data[k++]
                if (r >= 2) info[10] = (crc shr (6 - r)) and 1
                val cw = Dmr.HAMMING[Nxdn.value(info, 0, 11)]
                for (c in 0 until 16) m[r][c] = (cw shr (15 - c)) and 1
            }
            for (c in 0 until 16) m[7][c] = (0 until 7).sumOf { m[it][c] } % 2
            return IntArray(128) { m[it % 8][it / 8] }
        }

        /** Six bursts (A-F) of a superframe as dibits: voice sync [pat] on A, EMB with [pi] and the link control on B-E. */
        fun superframe(speech: IntArray, pi: Int, lc: IntArray, pat: Int = 1): List<IntArray> {
            val voice = ambeDibits(AmbeDecoderTest.ambeFrame(speech))
            return List(6) { vc ->
                val d = IntArray(Dmr.BURST)
                for (f in 0 until 3) for (i in 0 until 36) d[Dmr.voiceDibit(f, i)] = voice[i]
                val mid = if (vc == 0) Dmr.VOICE[pat].map { if (it == 3) 1 else 3 }.toIntArray() else {
                    val lcss = when (vc) { 1 -> 1; 4 -> 2; 5 -> 0; else -> 3 }
                    val emb = Dmr.QR[1 shl 3 or (pi shl 2) or lcss]
                    val frag = if (vc in 1..4) lc.copyOfRange((vc - 1) * 32, vc * 32) else IntArray(32)
                    val bits = bitsOf(emb.toLong() shr 8, 8) + frag + bitsOf(emb.toLong() and 0xff, 8)
                    IntArray(24) { bits[2 * it] shl 1 or bits[2 * it + 1] }
                }
                mid.copyInto(d, 54)
                d
            }
        }
    }
}
