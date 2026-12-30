package com.rfsentinel.app.sdr

/** P25 test signals as a transmitter builds them: frames, trellis blocks, C4FM deviation. */
object P25TestSignal {

    fun dibitsOf(v: Long, count: Int) = IntArray(count) { i -> (v ushr (2 * (count - 1 - i)) and 3L).toInt() }

    /** Frame sync 0x5575F5FF77FF as dibits. */
    val SYNC = dibitsOf(0x5575F5FF77FFL, 24)

    /** C4FM deviation per dibit: 01 → +1800 Hz, 00 → +600, 10 → -600, 11 → -1800. */
    fun hz(d: Int) = when (d) { 1 -> 1800.0; 0 -> 600.0; 2 -> -600.0; else -> -1800.0 }

    /** A block as sent: 10 bytes + inverted CRC, trellis coded, interleaved. */
    fun block(data: ByteArray): IntArray {
        val crc = P25Frame.remainder(data + byteArrayOf(0, 0)) xor 0xffff
        return half(data + byteArrayOf((crc shr 8).toByte(), crc.toByte()))
    }

    /** 12 bytes, rate-1/2 trellis coded and interleaved (a data packet's unconfirmed block). */
    fun half(bytes: ByteArray): IntArray {
        val inputs = IntArray(49) { i -> if (i == 48) 0 else bytes[i / 4].toInt() shr (6 - 2 * (i % 4)) and 3 }
        var state = 0
        return interleave(IntArray(49) { i -> P25Frame.NEXT[state][inputs[i]].also { state = inputs[i] } })
    }

    /** 18 bytes, rate-3/4 trellis coded and interleaved (a data packet's confirmed block). */
    fun threeQuarter(bytes: ByteArray): IntArray = interleave(P25Pdu.encode34(bytes))

    private fun interleave(sym: IntArray): IntArray {
        val out = IntArray(98)
        for (k in 0 until 49) { out[P25Frame.SYMBOL_AT[k]] = sym[k] shr 2; out[P25Frame.SYMBOL_AT[k] + 1] = sym[k] and 3 }
        return out
    }

    /** NID + blocks with status symbols put in, padded to [size] (what follows the sync). */
    fun frame(nac: Int, duid: Int, vararg blocks: IntArray, size: Int = P25Demod.FRAME_DIBITS): IntArray {
        val nid = dibitsOf(P25Frame.nidCodeword(nac shl 4 or duid) shl 1, 32)
        val data = ArrayDeque((nid + blocks.flatMap { it.toList() }).toList())
        return IntArray(size) { i -> if ((i + 25) % 36 == 0) 2 else data.removeFirstOrNull() ?: 0 }
    }

    /** A codeword as a transmitter builds it from 88 info bits: coded, scrambled, interleaved into 72 dibits. */
    fun codeword(bits: ByteArray): IntArray {
        var b = 0
        val u = IntArray(8) { c -> var x = 0; repeat(P25Voice.INFO[c]) { x = x shl 1 or bits[b++].toInt() }; x }
        val w = IntArray(8)
        for (c in 0..3) w[c] = u[c] shl 11 or P25Voice.golayParity(u[c])
        for (c in 4..6) w[c] = (0 until 16).map { u[c] shl 4 or it }.first { P25Voice.hammingSyndrome(it) == 0 }
        w[7] = u[7]
        val pn = P25Voice.pn(u[0]); var k = 0
        for (c in 1..6) for (j in P25Voice.SIZE[c] - 1 downTo 0) { if (pn[k++] == 1) w[c] = w[c] xor (1 shl j) }
        return IntArray(72) { i ->
            (w[P25Voice.IW[i]] shr P25Voice.IX[i] and 1) shl 1 or (w[P25Voice.IY[i]] shr P25Voice.IZ[i] and 1)
        }
    }

    fun hexWord(v: Int): IntArray = dibitsOf((v shl 4 or P25Voice.hexParity(v)).toLong(), 5)

    /** An LDU after its sync, status symbols in: NID, the nine codewords, the algorithm ID for an LDU2. */
    fun ldu(duid: Int, voice: List<ByteArray>, algid: Int = P25Voice.ALGID_CLEAR, lc: IntArray = IntArray(12), hit: (IntArray) -> Unit = {}): IntArray {
        val d = IntArray(816)
        dibitsOf(P25Frame.nidCodeword(0x293 shl 4 or duid) shl 1, 32).copyInto(d)
        for (i in 0 until 9) codeword(voice[i]).copyInto(d, P25Voice.VOICE_AT[i])
        // Encryption sync (zero MI and key ID) or link control (zeros), with its Reed-Solomon parity.
        val es = IntArray(16).also { it[12] = algid shr 2; it[13] = algid and 3 shl 4 }
        val words = if (duid == P25Voice.DUID_LDU2) es + P25ReedSolomon.encode(es, 8) else lc + P25ReedSolomon.encode(lc, 12)
        for (i in 0 until 24) hexWord(words[i]).copyInto(d, intArrayOf(176, 268, 360, 452, 544, 636)[i / 4] + 5 * (i % 4))
        hit(d)
        return withStatus(d)
    }

    /** A link control's 9 bytes as its 12 hex words. */
    fun hexWords(lc: IntArray) = IntArray(12) { w -> (0 until 6).fold(0) { v, b -> val bit = w * 6 + b; v shl 1 or (lc[bit / 8] shr (7 - bit % 8) and 1) } }

    /** A terminator with link control [lc] (9 bytes) after its sync, padded to an LDU's length. */
    fun tdulc(lc: IntArray): IntArray {
        val d = IntArray(816)
        dibitsOf(P25Frame.nidCodeword(0x293 shl 4 or 0xF) shl 1, 32).copyInto(d)
        val data = hexWords(lc); val words = data + P25ReedSolomon.encode(data, 12)
        for (i in 0 until 12) {
            val v = words[2 * i] shl 6 or words[2 * i + 1]
            val golay = v shl 11 or P25Voice.golayParity(v)
            dibitsOf((golay shl 1 or (Integer.bitCount(golay) and 1)).toLong(), 12).copyInto(d, 32 + 12 * i)
        }
        return withStatus(d)
    }

    fun withStatus(d: IntArray): IntArray {
        val data = ArrayDeque(d.toList())
        return IntArray(P25Voice.LDU_DIBITS) { i -> if ((i + 25) % 36 == 0) 2 else data.removeFirst() }
    }

    fun voice(seed: Long): List<ByteArray> {
        val rnd = java.util.Random(seed)
        return List(9) { ByteArray(88) { rnd.nextInt(2).toByte() } }
    }

    /** Clean soft bits of [dibits], as [P25Demod.soft] gives them (two a dibit, 0 bits above 0), each off by [noise]. */
    fun soft(dibits: IntArray, noise: () -> Double = { 0.0 }) =
        DoubleArray(2 * dibits.size) { i -> (if (dibits[i / 2] shr (1 - i % 2) and 1 == 0) 0.7 else -0.7) + noise() }
    fun dibits(soft: DoubleArray) = IntArray(soft.size / 2) { (if (soft[2 * it] < 0) 2 else 0) or (if (soft[2 * it + 1] < 0) 1 else 0) }

    /**
     * [dibits] as a simulcast (LSM) site sends them, at [P25Demod.CHANNEL_RATE] (I and Q in turn, size 1): a phase step per
     * dibit, each symbol a raised cosine in time as wide as measured on real sites.
     */
    fun lsm(dibits: IntArray): DoubleArray {
        val sps = P25Demod.SPS
        val out = DoubleArray((dibits.size + 1) * sps * 2)
        var phase = 0.0
        for ((k, d) in dibits.withIndex()) {
            phase += hz(d) / 1800 * 3 * kotlin.math.PI / 4 // +1800 Hz is +135°
            for (n in -sps + 1 until sps) {
                val x = n / (0.73 * sps); val at = 2 * (k * sps + n)
                if (kotlin.math.abs(x) >= 1 || at < 0) continue
                val p = 0.5 + 0.5 * kotlin.math.cos(kotlin.math.PI * x)
                out[at] += p * kotlin.math.cos(phase); out[at + 1] += p * kotlin.math.sin(phase)
            }
        }
        return out
    }

    /** [iq] heard from two transmitters: the second [delay] samples later, [gain] as strong and [beatHz] off, plus noise. */
    fun twoPaths(iq: DoubleArray, delay: Int, gain: Double, beatHz: Double, noise: Double, seed: Long): DoubleArray {
        val rnd = java.util.Random(seed); val start = rnd.nextDouble() * 2 * kotlin.math.PI
        return DoubleArray(iq.size) { i ->
            val n = i / 2; val m = n - delay
            var v = iq[i] + rnd.nextGaussian() * noise
            if (m >= 0) {
                val w = start + 2 * kotlin.math.PI * beatHz * n / P25Demod.CHANNEL_RATE
                v += gain * if (i % 2 == 0) iq[2 * m] * kotlin.math.cos(w) - iq[2 * m + 1] * kotlin.math.sin(w)
                    else iq[2 * m] * kotlin.math.sin(w) + iq[2 * m + 1] * kotlin.math.cos(w)
            }
            v * 1000
        }
    }

    /** Sync + each of [payloads] as dongle I/Q: FM on [carrierHz] from the centre, 8-bit, with a little noise. */
    fun iq(payloads: List<IntArray>, carrierHz: Double): ByteArray {
        val dibits = IntArray(40) { (it * 7 + 3) % 4 } + payloads.flatMap { (SYNC + it).toList() } + IntArray(40) { it % 4 }
        val perSymbol = P25Demod.SAMPLE_RATE / P25Demod.SYMBOL_RATE
        val out = ByteArray(dibits.size * perSymbol * 2)
        val rnd = java.util.Random(7)
        var phase = 0.0; var k = 0
        for (d in dibits) repeat(perSymbol) {
            phase += 2 * kotlin.math.PI * (carrierHz + hz(d)) / P25Demod.SAMPLE_RATE
            out[k++] = (127.5 + 50 * kotlin.math.cos(phase) + rnd.nextGaussian() * 4).toInt().coerceIn(0, 255).toByte()
            out[k++] = (127.5 + 50 * kotlin.math.sin(phase) + rnd.nextGaussian() * 4).toInt().coerceIn(0, 255).toByte()
        }
        return out
    }
}
