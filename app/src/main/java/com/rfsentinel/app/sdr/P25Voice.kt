package com.rfsentinel.app.sdr

import kotlin.math.abs
import kotlin.math.ceil

/**
 * P25 Phase 1 voice, second step: a voice frame (LDU1 / LDU2, after its sync: [P25Demod] with [LDU_DIBITS]) to its
 * nine IMBE voice codewords, error-corrected. Each 144-bit codeword is de-interleaved into eight words; the first
 * (Golay 23,12) is corrected and seeds a PN sequence that unscrambles the next six; those are corrected (three
 * Golay 23,12, three Hamming 15,11) and the last 7 bits are taken as they are: 88 bits for the IMBE decoder.
 * With the demodulator's soft bits each word is the likeliest one sent, not the nearest in bits: at the edge of range
 * twice as many codewords can be played.
 * Link control / encryption sync sit between the codewords; from LDU2 the algorithm ID says whether the call is clear.
 * Layout and tables as in DSD and mbelib (ISC licence), after TIA-102.BAAA and BABA. Pure: unit-tested.
 */
object P25Voice {

    const val DUID_LDU1 = 0x5
    const val DUID_LDU2 = 0xA
    /** An LDU after its sync: NID, nine codewords, LC / ES, low speed data, status symbols. */
    const val LDU_DIBITS = 840
    /** The algorithm ID of a clear (not encrypted) call. */
    const val ALGID_CLEAR = 0x80
    /** Public-safety cipher IDs (TIA-102.BAAC): DES-OFB, 2/3-key 3DES, AES-256, AES-128, DES-XL, DVI-XL, DVP-XL, ADP. */
    val CIPHERS = setOf(0x81, 0x82, 0x83, 0x84, 0x85, 0x9F, 0xA0, 0xA1, 0xAA)

    /**
     * One codeword: [bits] its 88 info bits (0 / 1), [errors] bits corrected (decoded from soft bits: how doubtful it is, on
     * the same scale: past 5 it isn't played), [first] of them in the first word.
     */
    class Imbe(val bits: ByteArray, val errors: Int, val first: Int)

    /**
     * A voice frame: its codewords, and [algid] from an LDU2 (null from an LDU1, or when damaged); [lc] an LDU1's link
     * control, 9 bytes from its LCF (null from an LDU2, or when damaged). Both Reed-Solomon checked ([P25ReedSolomon]).
     */
    class Frame(val nid: P25Frame.Nid, val voice: List<Imbe>, val algid: Int?, val lc: IntArray? = null) {
        val encrypted get() = algid != null && algid != ALGID_CLEAR
    }

    /** Where the nine codewords start, in dibits after the NID's first (status symbols out). */
    internal val VOICE_AT = intArrayOf(32, 104, 196, 288, 380, 472, 564, 656, 744)
    /**
     * The six groups of four hex words, after codewords 2 to 7: an LDU1's link control (12 words, 12 Reed-Solomon parity),
     * an LDU2's encryption sync (16 words: MI, algorithm ID from bit 72, key ID; 8 parity).
     */
    private val HEX_AT = intArrayOf(176, 268, 360, 452, 544, 636)

    /**
     * A voice frame, or null when it isn't one (or its NID is beyond repair). [soft]: the frame's bits as [P25Demod.soft]
     * gives them; [nac]: the channel's NAC, for a damaged NID ([P25Frame.nid]).
     */
    fun decode(frame: IntArray, soft: DoubleArray? = null, nac: Int? = null): Frame? {
        val d = P25Frame.stripStatus(frame)
        val sd = P25Frame.soft(frame, soft)
        val nid = P25Frame.nid(d, sd, nac) ?: return null
        if (nid.duid != DUID_LDU1 && nid.duid != DUID_LDU2 || d.size < VOICE_AT.last() + 72) return null
        val algid = if (nid.duid != DUID_LDU2) null else rsWords(d, 8, sd)?.let { w -> w[12] shl 2 or (w[13] shr 4) }
        val likeliest = sd?.let { Likeliest(it) }
        val voice = VOICE_AT.map { at -> imbe(d, at).let { if (likeliest == null || it.errors == 0) it else likeliest.imbe(at, it.errors) } }
        return Frame(nid, voice, algid, if (nid.duid == DUID_LDU1) lc(d, sd) else null)
    }

    /** The link control's 72 bits as 9 bytes, or null when it is beyond repair. */
    internal fun lc(d: IntArray, soft: DoubleArray? = null): IntArray? {
        return bytes(rsWords(d, 12, soft) ?: return null)
    }

    /** The first 12 hex words' 72 bits as 9 bytes. */
    private fun bytes(w: IntArray): IntArray {
        val out = IntArray(9)
        for (bit in 0 until 72) out[bit / 8] = out[bit / 8] shl 1 or (w[bit / 6] shr (5 - bit % 6) and 1)
        return out
    }

    /**
     * The link control of a terminator that has one (DUID 0xF), as [lc] gives a voice frame's: [d] with its status symbols
     * out holds the same 24 hex words, two in each of 12 Golay(24,12) words. Null when it is beyond repair.
     */
    internal fun endLc(d: IntArray): IntArray? {
        if (d.size < 32 + 12 * 12) return null
        val w = IntArray(24)
        for (i in 0 until 12) {
            var v = 0
            for (k in 0 until 12) v = v shl 2 or d[32 + 12 * i + k]
            val data = golay(v shr 1).first // the 24th bit is a plain parity bit
            w[2 * i] = data shr 6; w[2 * i + 1] = data and 63
        }
        return if (P25ReedSolomon.decode(w, 12) < 0) null else bytes(w)
    }

    /**
     * The 24 hex words, each Hamming-corrected (one beyond that taken as read; with [soft] bits, the likeliest), then
     * Reed-Solomon corrected with [parity] of them parity, as SDRTrunk's LDU1/LDU2 messages do; null when beyond repair.
     */
    internal fun rsWords(d: IntArray, parity: Int, soft: DoubleArray? = null): IntArray? {
        val w = IntArray(24) { i ->
            val at = HEX_AT[i / 4] + 5 * (i % 4)
            if (soft != null) hex(soft, at) else hex(d, at) ?: (d[at] shl 4 or (d[at + 1] shl 2) or d[at + 2])
        }
        return if (P25ReedSolomon.decode(w, parity) < 0) null else w
    }

    /** A hex word (6 bits + 4 Hamming 10,6 parity, 5 dibits) at [at], corrected; null with more than one error. */
    internal fun hex(d: IntArray, at: Int): Int? {
        var v = 0
        for (i in 0 until 5) v = v shl 2 or d[at + i]
        val syn = hexParity(v shr 4) xor (v and 0xf)
        if (syn == 0) return v shr 4
        val bit = HEX_SYNDROME[syn]
        return if (bit < 0) null else (v xor (1 shl bit)) shr 4
    }

    /** The likeliest hex word at dibit [at] of [soft]. */
    private fun hex(soft: DoubleArray, at: Int): Int {
        var best = 0; var most = Double.NEGATIVE_INFINITY
        for (v in 0 until 64) {
            val word = HEX_WORD[v]; var sum = 0.0
            for (i in 0 until 10) sum += if (word shr (9 - i) and 1 == 1) -soft[2 * at + i] else soft[2 * at + i]
            if (sum > most) { most = sum; best = v }
        }
        return best
    }

    /** Hamming(10,6,3) parity of 6 data bits (TIA-102.BAAA; rows of G after its identity part). */
    internal fun hexParity(data: Int): Int {
        var p = 0
        for (i in 0 until 6) if (data shr (5 - i) and 1 == 1) p = p xor HEX_G[i]
        return p
    }
    private val HEX_G = intArrayOf(0b1110, 0b1101, 0b1011, 0b0111, 0b0011, 0b1100)
    private val HEX_WORD = IntArray(64) { it shl 4 or hexParity(it) }
    private val HEX_SYNDROME = IntArray(16) { -1 }.also { t ->
        for (bit in 0 until 10) { val e = 1 shl bit; t[hexParity(e shr 4) xor (e and 0xf)] = bit }
    }

    // ---- IMBE codewords ----

    /** The 88 info bits of the codeword at dibit [at]. */
    internal fun imbe(d: IntArray, at: Int): Imbe {
        val fr = Array(8) { IntArray(23) }
        for (k in 0 until 72) {
            val v = d[at + k]
            fr[IW[k]][IX[k]] = v shr 1 and 1
            fr[IY[k]][IZ[k]] = v and 1
        }
        val w = IntArray(8) { c -> var x = 0; for (j in SIZE[c] - 1 downTo 0) x = x shl 1 or fr[c][j]; x }
        val (u0, e0) = golay(w[0])
        val pn = pn(u0)
        var k = 0
        for (c in 1..6) for (j in SIZE[c] - 1 downTo 0) { if (pn[k++] == 1) w[c] = w[c] xor (1 shl j) }
        val u = IntArray(8); u[0] = u0
        var errors = e0
        for (c in 1..3) golay(w[c]).let { (v, e) -> u[c] = v; errors += e }
        for (c in 4..6) hamming(w[c]).let { (v, e) -> u[c] = v; errors += e }
        u[7] = w[7]
        return Imbe(infoBits(u), errors, e0)
    }

    private fun infoBits(u: IntArray): ByteArray {
        val bits = ByteArray(88)
        var b = 0
        for (c in 0 until 8) for (j in INFO[c] - 1 downTo 0) bits[b++] = (u[c] shr j and 1).toByte()
        return bits
    }

    /**
     * The codewords of a frame from its [soft] bits: of all the words a transmitter could have sent (4,096 Golay, 2,048
     * Hamming), the one that agrees best, each bit counting for how sure it is. Corrects past the 3 bits (or 1) a word is
     * built for when the wrong ones were heard in a fade. One per frame: its work arrays are reused.
     */
    private class Likeliest(private val soft: DoubleArray) {
        private val w = Array(8) { DoubleArray(23) }
        private val low = DoubleArray(256); private val mid = DoubleArray(256); private val high = DoubleArray(128)
        private var agreed = 0.0

        /** The codeword at dibit [at]; [counted]: the errors found by counting bits, when that is the better news. */
        fun imbe(at: Int, counted: Int): Imbe {
            var all = 0.0
            for (k in 0 until 72) {
                val a = soft[2 * (at + k)]; val b = soft[2 * (at + k) + 1]
                w[IW[k]][IX[k]] = a; w[IY[k]][IZ[k]] = b
                all += abs(a) + abs(b)
            }
            agreed = 0.0
            val u = IntArray(8)
            val first = word(w[0], GOLAY_WORD)
            u[0] = first shr 11
            val pn = pn(u[0]); var k = 0
            for (c in 1..6) for (j in SIZE[c] - 1 downTo 0) if (pn[k++] == 1) w[c][j] = -w[c][j]
            for (c in 1..3) u[c] = word(w[c], GOLAY_WORD) shr 11
            for (c in 4..6) u[c] = word(w[c], HAMMING_WORD) shr 4
            for (j in 0 until SIZE[7]) { if (w[7][j] < 0) u[7] = u[7] or (1 shl j); agreed += abs(w[7][j]) }
            // The bits it disagrees with, each for how sure it was, in average bits.
            val doubt = if (all > 0) (all - agreed) / 2 / (all / 144) else 144.0
            var fixed = 0
            for (j in 0 until 23) if ((w[0][j] < 0) != (first shr j and 1 == 1)) fixed++
            return Imbe(infoBits(u), minOf(counted, ceil(doubt * 5 / DOUBT).toInt()), fixed)
        }

        /** The word of [words] that agrees best with [l] (bit j's value at j); its agreement is added to [agreed]. */
        private fun word(l: DoubleArray, words: IntArray): Int {
            sums(l, 0, low); sums(l, 8, mid)
            val long = words.size == 4096
            if (long) sums(l, 16, high)
            var best = 0; var most = Double.NEGATIVE_INFINITY
            for (x in words) {
                val v = low[x and 0xff] + mid[x shr 8 and 0xff] + if (long) high[x shr 16] else 0.0
                if (v > most) { most = v; best = x }
            }
            agreed += most
            return best
        }

        /** What every value of the bits from [from] agrees with [l], bit by bit from the value without its lowest 1. */
        private fun sums(l: DoubleArray, from: Int, out: DoubleArray) {
            var zero = 0.0
            for (j in from until minOf(from + 8, l.size)) zero += l[j]
            out[0] = zero
            for (v in 1 until out.size) {
                val j = from + Integer.numberOfTrailingZeros(v)
                out[v] = out[v and (v - 1)] - 2 * (if (j < l.size) l[j] else 0.0)
            }
        }
    }
    /** The doubt a codeword is still played with: noise alone passes 3 times in 1,000, 8 dB signals 9 in 10. */
    private const val DOUBT = 3.5
    private val GOLAY_WORD by lazy { IntArray(4096) { it shl 11 or golayParity(it) } }
    private val HAMMING_WORD by lazy { IntArray(2048) { it shl 4 or hammingSyndrome(it shl 4) } }

    /** The scrambling sequence for words 1-6, from word 0's 12 info bits (114 bits, 0 / 1). */
    internal fun pn(u0: Int): IntArray {
        var p = 16 * u0
        return IntArray(114) { p = (173 * p + 13849) and 0xffff; p shr 15 }
    }

    /** Word sizes in bits, and their info bits. */
    internal val SIZE = intArrayOf(23, 23, 23, 23, 15, 15, 15, 7)
    internal val INFO = intArrayOf(12, 12, 12, 12, 11, 11, 11, 7)

    /** Golay(23,12) parity of 12 data bits: data bit i (MSB first) adds GOLAY_G[i]. */
    internal fun golayParity(data: Int): Int {
        var p = 0
        for (i in 0 until 12) if (data shr (11 - i) and 1 == 1) p = p xor GOLAY_G[i]
        return p
    }
    private val GOLAY_G = intArrayOf(0x63a, 0x31d, 0x7b4, 0x3da, 0x1ed, 0x6cc, 0x366, 0x1b3, 0x6e3, 0x54b, 0x49f, 0x475)
    private fun golaySyndrome(w: Int) = golayParity(w shr 11) xor (w and 0x7ff)
    /** Syndrome → the error pattern (up to 3 bits): the code is perfect, every syndrome has one. */
    private val GOLAY_ERR: IntArray by lazy {
        val t = IntArray(2048)
        for (a in 0 until 23) for (b in a until 23) for (c in b until 23) {
            val e = (1 shl a) or (1 shl b) or (1 shl c) // a == b == c is one bit, a == b < c two
            t[golaySyndrome(e)] = e
        }
        t
    }

    /** A Golay(23,12) word corrected: its 12 info bits and the bits fixed. */
    internal fun golay(w: Int): Pair<Int, Int> {
        val e = GOLAY_ERR[golaySyndrome(w)]
        return ((w xor e) shr 11) to Integer.bitCount(e)
    }

    /** Hamming(15,11) parity checks (mbelib): codeword bit 14 first, the 4 parity bits last. */
    private val HAMMING_H = intArrayOf(0x7f08, 0x78e4, 0x66d2, 0x55b1)
    internal fun hammingSyndrome(w: Int): Int { var s = 0; for (h in HAMMING_H) s = s shl 1 or (Integer.bitCount(w and h) and 1); return s }
    private val HAMMING_ERR = IntArray(16).also { t -> for (bit in 0 until 15) t[hammingSyndrome(1 shl bit)] = 1 shl bit }

    /** A Hamming(15,11) word corrected: its 11 info bits and the bits fixed. */
    internal fun hamming(w: Int): Pair<Int, Int> {
        val e = HAMMING_ERR[hammingSyndrome(w)]
        return ((w xor e) shr 4) to Integer.bitCount(e)
    }

    // The interleave: dibit k's first bit goes to word IW[k] bit IX[k], its second to IY[k] bit IZ[k] (DSD).
    internal val IW = intArrayOf(0, 2, 4, 1, 3, 5, 0, 2, 4, 1, 3, 6, 0, 2, 4, 1, 3, 6, 0, 2, 4, 1, 3, 6, 0, 2, 4, 1, 3, 6,
        0, 2, 4, 1, 3, 6, 0, 2, 5, 1, 3, 6, 0, 2, 5, 1, 3, 6, 0, 2, 5, 1, 3, 7, 0, 2, 5, 1, 3, 7, 0, 2, 5, 1, 4, 7, 0, 3, 5, 2, 4, 7)
    internal val IX = intArrayOf(22, 20, 10, 20, 18, 0, 20, 18, 8, 18, 16, 13, 18, 16, 6, 16, 14, 11, 16, 14, 4, 14, 12, 9,
        14, 12, 2, 12, 10, 7, 12, 10, 0, 10, 8, 5, 10, 8, 13, 8, 6, 3, 8, 6, 11, 6, 4, 1, 6, 4, 9, 4, 2, 6, 4, 2, 7, 2, 0, 4,
        2, 0, 5, 0, 13, 2, 0, 21, 3, 21, 11, 0)
    internal val IY = intArrayOf(1, 3, 5, 0, 2, 4, 1, 3, 6, 0, 2, 4, 1, 3, 6, 0, 2, 4, 1, 3, 6, 0, 2, 4, 1, 3, 6, 0, 2, 4,
        1, 3, 6, 0, 2, 5, 1, 3, 6, 0, 2, 5, 1, 3, 6, 0, 2, 5, 1, 3, 6, 0, 2, 5, 1, 3, 7, 0, 2, 5, 1, 4, 7, 0, 3, 5, 2, 4, 7, 1, 3, 5)
    internal val IZ = intArrayOf(21, 19, 1, 21, 19, 9, 19, 17, 14, 19, 17, 7, 17, 15, 12, 17, 15, 5, 15, 13, 10, 15, 13, 3,
        13, 11, 8, 13, 11, 1, 11, 9, 6, 11, 9, 14, 9, 7, 4, 9, 7, 12, 7, 5, 2, 7, 5, 10, 5, 3, 0, 5, 3, 8, 3, 1, 5, 3, 1, 6,
        1, 14, 3, 1, 22, 4, 22, 12, 1, 22, 20, 2)

    // ---- recordings ----

    /** What a [P25Record] recording held: its voice frames, and how many frame syncs were found. */
    class Decoded(val frames: List<Frame>, val syncs: Int)

    /** Runs a recording (2-channel 16-bit WAV at [P25Record.RATE]) through the demodulator ([mod]) and this decoder. */
    fun decodeRecording(wav: ByteArray, mod: P25Demod.Mod = P25Demod.Mod.C4FM): Decoded {
        val b = java.nio.ByteBuffer.wrap(wav).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        // The data chunk: after the 12-byte RIFF header, chunk by chunk.
        var at = 12
        while (at + 8 <= wav.size && String(wav, at, 4) != "data") at += 8 + b.getInt(at + 4)
        val end = if (at + 8 <= wav.size) minOf(wav.size, at + 8 + b.getInt(at + 4)) else at
        val frames = ArrayList<Frame>()
        var nac: Int? = null; var nacRead: Int? = null // as P25Follow tracks it
        lateinit var demod: P25Demod
        demod = P25Demod(0.0, LDU_DIBITS, mod) { f ->
            decode(f, demod.soft, nac)?.let { frames += it; if (it.nid.nac == nacRead) nac = nacRead; nacRead = it.nid.nac }
        }
        var k = at + 8
        while (k + 4 <= end) { demod.feedChannel(b.getShort(k).toDouble(), b.getShort(k + 2).toDouble()); k += 4 }
        return Decoded(frames, demod.syncs)
    }

    /**
     * A garbled LDU2 read as encrypted once (simulcast did, cutting clear calls after one frame, before the Reed-Solomon
     * check): a call is encrypted when two LDU2s in a row say the same non-clear ID.
     */
    fun confirmsEncryption(previous: Int?, algid: Int) = algid != ALGID_CLEAR && algid == previous

    /**
     * What an LDU1's link control (Reed-Solomon checked) says of the call: true encrypted (the link control itself is, or
     * its service options' P bit, TIA-102.AABF), false clear, null when it doesn't say (a vendor's own format). It comes
     * with the call's first frame, two before the first encryption sync.
     */
    fun lcEncrypted(lc: IntArray): Boolean? = when {
        lc[0] and 0x80 != 0 -> true
        lc[0] and 0x40 == 0 && lc[1] != 0 -> null
        lc[0] and 0x3F == 0x00 || lc[0] and 0x3F == 0x03 -> lc[2] and 0x40 != 0 // group call, unit to unit
        else -> null
    }

    /** A call's speech as a WAV (8 kHz mono, 20 ms per codeword); empty when it is encrypted. */
    fun speechWav(frames: List<Frame>): ByteArray {
        val ids = frames.mapNotNull { it.algid }
        if (frames.isEmpty() || ids.zipWithNext().any { (a, b) -> confirmsEncryption(a, b) } ||
            frames.any { f -> f.lc?.let(::lcEncrypted) == true }) return ByteArray(0)
        val clear = frames.filter { !it.encrypted }
        val imbe = ImbeDecoder()
        val b = java.nio.ByteBuffer.allocate(clear.sumOf { it.voice.size } * ImbeDecoder.N * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (f in clear) for (v in f.voice) for (s in imbe.decode(v.bits, v.errors)) b.putShort(s)
        return P25Record.header(b.capacity(), 1, ImbeDecoder.RATE) + b.array()
    }
}
