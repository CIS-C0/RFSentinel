package com.rfsentinel.app.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * DMR (ETSI TS 102 361, Motorola MOTOTRBO, Hytera and most business radios) digital voice: FM discriminator samples at
 * [rate] (about ±1, any scale) to AMBE+2 speech. DMR sends 4800 symbols a second in two 30 ms time slots; a call uses
 * one of them. A voice superframe is six bursts (A-F), one every 60 ms on its slot: burst A carries a voice sync
 * (it gives the timing, DC and level), B-F carry an EMB instead (colour code, the privacy flag PI, which part of the
 * embedded call info follows; QR(16,7) coded). Each burst holds three AMBE frames around its middle field.
 * B-E carry the call's link control (BPTC(128,72), CRC-5): source, destination and the service options, whose privacy
 * bit (like PI) says the call is encrypted ([cipher]). Clear voice goes to [onVoice] at [outRate] (8 kHz,
 * upsampled by a whole factor); encrypted voice is not decoded, and nothing is played before the call said which.
 *
 * Ported from dsd-neo (arancormonk; DSD-FME, LWVMOBILE; DSD: burst layout, sync patterns, AMBE interleave, embedded
 * LC; ISC licence) and its FEC code (Hamming(16,11,4), QR(16,7,6) parity-check matrices: Edouard Griffiths F4EXB,
 * GPL-3.0-or-later). Its polarity rule too: a voice sync on four bursts in a row is a data channel the other way up;
 * and a data sync every 360 ms only is a mobile's call the other way up.
 * A voice LC header, a terminator (BPTC(196,96), then Reed-Solomon (12,9)) gives the same call info at once, a PI header
 * (CRC-16) says it is encrypted; only a checked one of the call's own slot counts, the other slot is another call.
 * shortcut: one call at a time is followed, the other slot's when it ends; a radio that sets neither PI nor the privacy bit for its encryption plays as noise until it stops.
 * Pure (no Android): unit-tested on a synthetic signal.
 */
class Dmr(private val rate: Int, outRate: Int = MbeSynth.RATE, private val onVoice: (ShortArray) -> Unit) {

    private val sps = rate.toDouble() / BAUD
    // The filter matched to the transmitter's pulse, over the last samples (kept twice, so they are always in one run).
    private val taps = matched(rate)
    // The receiver's audio low-pass, undone first.
    private val audioA = exp(-2 * PI * AUDIO_CUT_HZ / rate); private var last = 0.0
    private val line = DoubleArray(2 * taps.size); private var lineAt = 0
    private val hist = DoubleArray(HIST)
    // A burst's first and last symbols: a short moving average instead, which the noise next to them doesn't reach.
    private val boxN = maxOf(1, (sps * 0.6).toInt())
    private val box = DoubleArray(boxN); private var boxAt = 0; private var boxSum = 0.0
    private val short = DoubleArray(HIST)
    /** How many samples sooner a symbol shows in [short] than in [hist]. */
    private val sooner = (taps.size - boxN) / 2.0 - audioA / (1 - audioA)
    private val xs = DoubleArray(SYNC_LEN)
    private var n = 0L
    private var best = 0.0; private var bestAt = -1L; private var bestPat = 0; private var lastSync = Long.MIN_VALUE / 2

    /** The call's next burst: the sample its middle field ends at, which of the superframe's six (0 = A), its sync found. */
    private class Next(val end: Double, val vc: Int, val pat: Int, val found: Boolean)
    private var next: Next? = null
    private var level = 0.0; private var dc = 0.0; private var misses = 0
    private var inverted = false
    private var embOk = 0; private var embBad = 0
    private var lastVoiceSync = -1.0; private var adjacent = 0
    private var lastDataSync = -1.0; private var superframes = 0
    /** A data burst to read: the sample its sync ends at, the sync, on the followed call's slot (else no call was followed). */
    private class Data(val end: Double, val pat: Int, val mine: Boolean)
    private var data: Data? = null
    // The last burst known of the call (a header's or a voice burst's place), and whether that call is over.
    private var callAt = -1.0; private var over = true; private var piSeen = 0
    private val frag = IntArray(128); private var fragNext = 0

    /** Bursts read whose sync or EMB checked; bursts whose EMB didn't. */
    var bursts = 0; private set
    var badBursts = 0; private set
    /** Data and control bursts heard (headers, terminators, a repeater's idle slot). */
    var dataSyncs = 0; private set
    /** AMBE frames decoded; skipped as encrypted; skipped before the call said clear or encrypted. */
    var voiceFrames = 0; private set
    var encryptedFrames = 0; private set
    var heldFrames = 0; private set
    /** Bits the AMBE error correction fixed, over all [voiceFrames]: the signal's quality. */
    var ambeErrors = 0; private set
    /** Link control messages whose CRC checked. */
    var linkControls = 0; private set
    /** Checked voice LC headers and terminators; checked PI headers. */
    var headers = 0; private set
    var piHeaders = 0; private set
    /** The call's privacy: -1 not known yet, 0 clear, 1 encrypted. */
    var cipher = -1; private set
    /** The call's source and destination (unit, group) IDs, -1 not known yet. */
    var source = -1; private set
    /** A radio's GPS from a GPS Info link control: the call's sender when known (-1 if not), lat, lon, error in metres or null. */
    @Volatile var onPosition: ((Int, Double, Double, Double?) -> Unit)? = null
    var destination = -1; private set
    /** Times the signal was found to be the other way up (a receiver that inverts the spectrum). */
    var polarityFlips = 0; private set
    /**
     * DMR for sure: a link control's CRC checked, or three bursts in a row had a good EMB in its right place (LCSS). One sync or EMB alone isn't:
     * replayed P25 recordings gave up to 7 such bursts and a "privacy" bit (EMB's code takes about 1 random word in 4).
     */
    var confirmed = false; private set
    private var embRun = 0
    /** True for half a second after the last good burst of a [confirmed] signal: the FM audio is DMR, not speech. */
    val active get() = confirmed && n - lastBurst < rate / 2
    private var lastBurst = Long.MIN_VALUE / 2
    /** The longest time between two good bursts, in seconds: lost sync (a fade, an overloaded dongle). */
    var longestGap = 0.0; private set

    internal val ambe = AmbeDecoder()
    private val up = Upsampler(outRate)

    /** One discriminator sample. */
    fun sample(v: Double) {
        // The noise before and after a handset's burst jumps far past any signal: cut, or it spoils the burst's ends.
        val x = ((v - audioA * last) / (1 - audioA)).coerceIn(-LOUDEST, LOUDEST); last = v
        line[lineAt] = x; line[lineAt + taps.size] = x; if (++lineAt == taps.size) lineAt = 0
        var y = 0.0
        for (k in taps.indices) y += taps[k] * line[lineAt + k]
        hist[(n and MASK).toInt()] = y
        boxSum += v - box[boxAt]; box[boxAt] = v; if (++boxAt == boxN) boxAt = 0
        short[(n and MASK).toInt()] = boxSum / boxN
        if (n > SYNC_LEN * sps + taps.size) {
            var sum = 0.0; var sq = 0.0
            for (k in 0 until SYNC_LEN) { val x = at(n - (SYNC_LEN - 1 - k) * sps); xs[k] = x; sum += x; sq += x * x }
            val ex = sq - sum * sum / SYNC_LEN
            if (ex > 0) for (p in VOICE.indices) {
                val corr = corr(xs, sum, ex, p)
                if (abs(corr) > SYNC_CORR && abs(corr) > abs(best)) { best = corr; bestAt = n; bestPat = p }
            }
            if (bestAt >= 0 && n - bestAt >= sps / 2) {
                if (bestAt - lastSync > SYNC_LEN * sps) { lastSync = bestAt; sync(bestAt.toDouble(), (best > 0) != inverted, bestPat) }
                best = 0.0; bestAt = -1
            }
        }
        // A burst is read once all of it is in.
        next?.let { x -> if (n >= x.end + (HALF + 1) * sps + 2) { next = null; burst(x) } }
        data?.let { x -> if (n >= x.end + (HALF + 1) * sps + 2) { data = null; dataBurst(x) } }
        n++
    }

    private fun at(t: Double, h: DoubleArray = hist): Double {
        val i = floor(t).toLong(); val f = t - i
        return h[(i and MASK).toInt()] * (1 - f) + h[((i + 1) and MASK).toInt()] * f
    }

    /** Dibit [j] of the burst whose sync ends at [end], its level ([dc], [level]) known. */
    private fun dibit(end: Double, j: Int, dc: Double, level: Double): Int {
        val t = end + (j - SYNC_END) * sps
        val v = if (j < EDGE || j >= BURST - EDGE) at(t - sooner, short) else at(t)
        return P25Demod.slice(((if (inverted) -v else v) - dc) / (3 * level))
    }

    /** Pearson correlation of the last [SYNC_LEN] symbols with voice sync [p]. */
    private fun corr(x: DoubleArray, sum: Double, ex: Double, p: Int): Double {
        val s = VOICE[p]; var dot = 0.0
        for (k in 0 until SYNC_LEN) dot += x[k] * s[k]
        return (dot - sum * S_SUM[p] / SYNC_LEN) / sqrt(ex * S_E[p])
    }

    /** A sync ending at sample [at]: a voice burst's ([voice]) or a data burst's (the same pattern the other way up). */
    private fun sync(at: Double, voice: Boolean, pat: Int) {
        val x = next
        val mine = x != null && abs(at - x.end) < 2 * sps
        if (!voice) {
            dataSyncs++
            // A terminator (or a header) on the call's slot: the call is over.
            val followed = next != null
            if (mine) { next = null; endCall(); over = true }
            if (mine || !followed) data = Data(at, pat, mine)
            // Only "data" syncs, one every 360 ms: a mobile's voice superframes the other way up (data comes every 30-60 ms).
            if (lastDataSync >= 0 && abs(at - lastDataSync - 6 * FRAME * sps) < 3 * sps) superframes++ else superframes = 0
            lastDataSync = at
            if (superframes >= 2 && embOk == 0) flip()
            return
        }
        if (lastVoiceSync >= 0 && abs(at - lastVoiceSync - SLOT * sps) < 3 * sps) adjacent++ else adjacent = 0
        lastVoiceSync = at
        if (adjacent >= 3 && embOk == 0) { flip(); return }
        // A call starts, or its next superframe's sync came in time (the other slot's, 30 ms off, is another call).
        if (x == null) begin(at)
        if (x == null || mine) next = Next(at, 0, pat, true)
    }

    /** A burst at [at] starts a call, unless it goes on with the last one (its header, or lost in a fade): same slot, not over, within half a second. */
    private fun begin(at: Double) {
        val frames = (at - callAt) / (FRAME * sps)
        val same = !over && callAt >= 0 && at - callAt < rate / 2 && abs(frames - Math.round(frames)) * FRAME < 2
        if (!same) { endCall(); source = -1; destination = -1 }
        over = false; callAt = at
    }

    /** A data burst: slot type (Golay(20,8)), then a header's or terminator's link control or a PI header, each checked. */
    private fun dataBurst(x: Data) {
        val pol = if (inverted) -1.0 else 1.0
        val s = VOICE[x.pat]
        var sx = 0.0; var dot = 0.0
        for (k in 0 until SYNC_LEN) { val v = pol * at(x.end - (SYNC_LEN - 1 - k) * sps); sx += v; dot -= v * s[k] }
        val a = (dot + sx * S_SUM[x.pat] / SYNC_LEN) / S_E[x.pat]
        if (a <= 0) return
        val mean = (sx + a * S_SUM[x.pat]) / SYNC_LEN
        dataBurst(IntArray(BURST) { dibit(x.end, it, mean, a) }, x.mine, x.end)
    }

    /** The same from the burst's dibits; true when it held a checked link control or PI header. */
    internal fun dataBurst(d: IntArray, mine: Boolean, end: Double = 0.0): Boolean {
        fun bit(i: Int) = (d[i / 2] shr (1 - i % 2)) and 1
        var slot = 0
        for (i in 0 until 10) slot = slot shl 1 or bit(98 + i)
        for (i in 0 until 10) slot = slot shl 1 or bit(156 + i)
        val type = slotType(slot)
        if (type != PI_HEADER && type != LC_HEADER && type != LC_END) return false
        // The end of a call that wasn't followed says nothing about the next one.
        if (type == LC_END && !mine) return false
        val info = bptc(IntArray(196) { bit(if (it < 98) it else it + 68) }) ?: return false
        val b = ByteArray(12) { Nxdn.value(info, it * 8, 8).toByte() }
        if (type == PI_HEADER) {
            val crc = P25Frame.remainder(b.copyOf(10) + byteArrayOf(0, 0)) xor 0xffff xor 0x6969
            if (crc != Nxdn.value(info, 80, 16)) return false
            piHeaders++; confirmed = true
            begin(end); cipher = 1
            return true
        }
        if (!lcOk(b, if (type == LC_HEADER) 0x96 else 0x99)) return false
        headers++; confirmed = true
        if (type == LC_HEADER) begin(end)
        callInfo(info, cipherToo = type == LC_HEADER)
        return true
    }

    private fun burst(x: Next) {
        val pol = if (inverted) -1.0 else 1.0
        if (x.vc == 0) {
            // Level and DC from the sync, least squares x = dc + a·S. A burst A the sync hunt missed must still look like one.
            val s = VOICE[x.pat]
            var sx = 0.0; var sxx = 0.0; var dot = 0.0
            for (k in 0 until SYNC_LEN) { val v = pol * at(x.end - (SYNC_LEN - 1 - k) * sps); xs[k] = v; sx += v; sxx += v * v; dot += v * s[k] }
            val ex = sxx - sx * sx / SYNC_LEN
            val ok = x.found || (ex > 0 && corr(xs, sx, ex, x.pat) > COAST_CORR)
            val a = (dot - sx * S_SUM[x.pat] / SYNC_LEN) / S_E[x.pat]
            if (!ok || a <= 0) { miss(x); return }
            level = a; dc = (sx - a * S_SUM[x.pat]) / SYNC_LEN
        }
        if (level <= 0) { next = null; return }
        val d = IntArray(BURST) { dibit(x.end, it, dc, level) }
        if (x.vc > 0) {
            val emb = IntArray(16) { i -> val k = if (i < 8) 54 + i / 2 else 74 + (i - 8) / 2; (d[k] shr (1 - i % 2)) and 1 }
            val e = decode(Nxdn.value(emb, 0, 16), QR, 2)
            if (e < 0) { embBad++; badBursts++; embRun = 0; miss(x); return }
            embOk++
            val pi = (e shr 2) and 1; val lcss = e and 3
            // B, C, D: their fragment's place (LCSS) must fit too; F's is left out.
            if (x.vc <= 4) { if (lcss == LCSS[x.vc - 1]) { if (++embRun >= 3) confirmed = true } else embRun = 0 }
            // One EMB can be a chance match: its PI holds the voice back, a second one says encrypted.
            if (pi == 1) { if (++piSeen >= 2) cipher = 1 } else { piSeen = 0; if (cipher < 0) cipher = 0 }
            embedded(x.vc, lcss, d)
        }
        misses = 0
        if (bursts > 0) longestGap = maxOf(longestGap, (n - lastBurst).toDouble() / rate)
        bursts++; lastBurst = n; callAt = x.end
        when {
            cipher > 0 -> encryptedFrames += 3
            cipher < 0 || piSeen > 0 -> heldFrames += 3
            else -> for (f in 0 until 3) {
                val pcm = ambe.decode(AmbeDecoder.frame { i -> d[voiceDibit(f, i)] })
                voiceFrames++; ambeErrors += ambe.errors
                onVoice(up.apply(pcm))
            }
        }
        next = Next(x.end + FRAME * sps, (x.vc + 1) % 6, x.pat, false)
    }

    /** A burst that didn't check: the call is followed a little longer (a fade), then dropped. */
    private fun miss(x: Next) {
        if (++misses > MAX_MISSES) {
            next = null; endCall()
            if (embBad >= 8 && embOk == 0) flip()
        } else next = Next(x.end + FRAME * sps, (x.vc + 1) % 6, x.pat, false)
    }

    /** Bursts B-E's embedded fields in order (LCSS first, continue, continue, last): the call's link control. */
    private fun embedded(vc: Int, lcss: Int, d: IntArray) {
        if (vc > 4 || lcss != LCSS[vc - 1] || (vc > 1 && fragNext != vc - 1)) { fragNext = 0; return }
        for (i in 0 until 32) frag[(vc - 1) * 32 + i] = (d[58 + i / 2] shr (1 - i % 2)) and 1
        fragNext = vc
        if (vc == 4) { fragNext = 0; linkControl(frag) }
    }

    /** BPTC(128,72): an 8 × 16 matrix sent column by column, rows 0-6 Hamming(16,11), row 7 column parity; CRC-5. */
    internal fun linkControl(b: IntArray): Boolean {
        val m = Array(8) { r -> IntArray(16) { c -> b[c * 8 + r] } }
        for (r in 0 until 7) {
            val v = decode(Nxdn.value(m[r], 0, 16), HAMMING, 1)
            if (v < 0) return false
            for (c in 0 until 16) m[r][c] = (HAMMING[v] shr (15 - c)) and 1
        }
        // The column parity must fit too, but for a few hits in the parity row itself: a CRC of 5 bits alone lets 1 in 32 through.
        if ((0 until 16).count { c -> (0 until 8).sumOf { m[it][c] } % 2 == 1 } > 2) return false
        val data = IntArray(72); var k = 0
        for (r in 0 until 2) for (c in 0 until 11) data[k++] = m[r][c]
        for (r in 2 until 7) for (c in 0 until 10) data[k++] = m[r][c]
        var crc = 0; for (r in 2 until 7) crc = crc shl 1 or m[r][10]
        var sum = 0; for (i in 0 until 9) sum += Nxdn.value(data, i * 8, 8)
        if (sum % 31 != crc) return false
        linkControls++; confirmed = true
        callInfo(data, cipherToo = true)
        return true
    }

    /** A checked link control's 72 bits. Only a voice call's has options and IDs there: a talker alias has its text. */
    private fun callInfo(data: IntArray, cipherToo: Boolean) {
        if (data[0] == 1) return // protected: its content isn't readable
        val flco = Nxdn.value(data, 2, 6)
        if (flco == GROUP_VOICE || flco == UNIT_VOICE) {
            if (cipherToo && Nxdn.value(data, 16, 8) and PRIVACY != 0) cipher = 1
            destination = Nxdn.value(data, 24, 24); source = Nxdn.value(data, 48, 24)
        }
        if (flco == GPS_INFO) gpsInfo(data)?.let { onPosition?.invoke(source, it[0], it[1], it[2].takeIf { e -> e >= 0 }) }
    }

    private fun endCall() { cipher = -1; piSeen = 0; fragNext = 0; misses = 0; embRun = 0; ambe.newCall() }

    private fun flip() {
        inverted = !inverted; polarityFlips++
        embOk = 0; embBad = 0; adjacent = 0; superframes = 0; next = null; endCall()
    }

    companion object {
        const val BAUD = 4800
        /** Dibits in a burst: 54, the 24-dibit middle field (sync or EMB + embedded signalling), 54. */
        const val BURST = 132
        private const val HALF = 54
        /** Symbols at each end of a burst the matched filter blurs with what is next to it. */
        private const val EDGE = 2
        private const val SYNC_LEN = 24
        private const val SYNC_END = HALF + SYNC_LEN - 1
        /** Symbols from one burst of a slot to the next (60 ms), and from one slot to the other (30 ms). */
        const val FRAME = 288
        private const val SLOT = 144
        /** The receiver's audio low-pass ([AudioDemod]'s one pole at 3 kHz), undone before the matched filter. */
        internal const val AUDIO_CUT_HZ = 3_000.0
        /** Well past full deviation (±0.4), a radio off tune (0.3) and the steps between symbols. */
        internal const val LOUDEST = 2.2

        /** Receive filter at [rate]: the root raised cosine (0.2) DMR sends with. Only 2 symbols each side: a handset's bursts have noise on both sides, longer spoils their ends. NXDN ([unshape]) sends the same narrowed by a one-symbol average: undone here. */
        internal fun matched(rate: Int, baud: Int = BAUD, symbols: Int = 2, unshape: Boolean = false): DoubleArray {
            val sps = rate.toDouble() / baud; val half = (symbols * sps).toInt()
            val h = DoubleArray(2 * half + 1) { i ->
                val t = (i - half) / sps; var sum = 0.0
                for (k in 0 until 60) { // its spectrum, summed up
                    val f = (k + 0.5) * 0.01
                    sum += (if (f <= 0.4) 1.0 else cos(PI / 0.4 * (f - 0.4))) * (if (unshape) PI * f / sin(PI * f) else 1.0) * cos(2 * PI * f * t)
                }
                sum * (0.54 + 0.46 * cos(PI * t * sps / (half + 1)))
            }
            val sum = h.sum(); return DoubleArray(h.size) { h[it] / sum }
        }
        private const val HIST = 8192
        private const val MASK = HIST - 1L
        private const val SYNC_CORR = 0.83
        private const val COAST_CORR = 0.5
        private const val MAX_MISSES = 3
        private const val PRIVACY = 0x40
        // Data types of the slot type.
        internal const val PI_HEADER = 0
        internal const val LC_HEADER = 1
        internal const val LC_END = 2

        /** Golay(20,8,7): every slot type, colour code (4 bits) then data type, with its 12 parity bits. */
        internal val SLOT_TYPE = IntArray(256) { v ->
            // The code is Golay(24,12) shortened by four zero data bits: Golay(23,12)'s parity and an even parity bit.
            val w = v shl 11 or P25Voice.golayParity(v)
            w shl 1 or (Integer.bitCount(w) and 1)
        }

        /** The data type of the slot type nearest [word], -1 when more than 3 bits away. */
        internal fun slotType(word: Int): Int {
            for (v in SLOT_TYPE.indices) if (Integer.bitCount(SLOT_TYPE[v] xor word) <= 3) return v and 15
            return -1
        }

        /** Parity-check rows (data bit masks, first bit highest) of BPTC(196,96)'s Hamming(15,11) rows and (13,9) columns (TS 102 361-1 B.3). */
        internal val ROW_H = intArrayOf(0b11110101100, 0b01111010110, 0b00111101011, 0b11101011001)
        internal val COL_H = intArrayOf(0b110101100, 0b111010110, 0b111101011, 0b101011001)

        /** Hamming syndrome of [len] bits of [m] from [at], every [step]th; [h] its checks. */
        private fun syndrome(m: IntArray, at: Int, step: Int, len: Int, h: IntArray): Int {
            val k = len - 4; var w = 0; var p = 0
            for (i in 0 until k) w = w shl 1 or m[at + i * step]
            for (i in 0 until 4) p = p shl 1 or m[at + (k + i) * step]
            var s = 0
            for (row in h) s = s shl 1 or (Integer.bitCount(w and row) and 1)
            return s xor p
        }

        /** Corrects one bit; false when it already was a codeword. */
        private fun fix(m: IntArray, at: Int, step: Int, len: Int, h: IntArray): Boolean {
            val s = syndrome(m, at, step, len, h)
            if (s == 0) return false
            for (i in 0 until len) {
                var e = 0
                for (r in 0 until 4) e = e shl 1 or if (i < len - 4) (h[r] shr (len - 5 - i)) and 1 else if (i - (len - 4) == r) 1 else 0
                if (e == s) { m[at + i * step] = m[at + i * step] xor 1; break }
            }
            return true
        }

        /** BPTC(196,96): the 96 info bits of [sent], rows and columns corrected in turn, or null while a row or column doesn't check. */
        internal fun bptc(sent: IntArray): IntArray? {
            val m = IntArray(195) { sent[((it + 1) * 181) % 196] } // 13 rows of 15; bit 0 is spare
            for (pass in 0 until 5) {
                var off = false
                for (c in 0 until 15) if (fix(m, c, 15, 13, COL_H)) off = true
                for (r in 0 until 13) if (fix(m, r * 15, 1, 15, ROW_H)) off = true
                if (!off) return IntArray(96) { if (it < 8) m[3 + it] else m[(it - 8) / 11 * 15 + 15 + (it - 8) % 11] }
            }
            return null
        }

        /** The three Reed-Solomon (12,9) checks (GF(256), x⁸+x⁴+x³+x²+1) of a full link control, its parity masked with [mask]. Only checked: correcting would let more noise through. */
        internal fun lcOk(b: ByteArray, mask: Int): Boolean {
            for (root in intArrayOf(2, 4, 8)) {
                var s = 0
                for (i in 0 until 12) s = times(s, root) xor (b[i].toInt() and 0xff) xor if (i >= 9) mask else 0
                if (s != 0) return false
            }
            return true
        }

        internal fun times(a: Int, b: Int): Int {
            var x = a; var r = 0
            for (i in 0 until 4) { if (b shr i and 1 == 1) r = r xor x; x = x shl 1; if (x and 0x100 != 0) x = x xor 0x11d }
            return r
        }

        /** FLCO of the GPS Info link control (TS 102 361-2), sent in a call's embedded signalling. */
        internal const val GPS_INFO = 8
        private val GPS_ERROR_M = doubleArrayOf(2.0, 20.0, 200.0, 2_000.0, 20_000.0, 200_000.0, -1.0, -1.0)

        /**
         * GPS Info LC: PF, R, FLCO 6, FID 8, reserved 4, position error 3, longitude 25 and latitude 24 (two's
         * complement, 360/2^25 and 180/2^24 degrees a step). [lat, lon, error m or -1], or null for an impossible spot.
         */
        internal fun gpsInfo(d: IntArray): DoubleArray? {
            var lon = Nxdn.value(d, 23, 25); if (lon and (1 shl 24) != 0) lon -= 1 shl 25
            var lat = Nxdn.value(d, 48, 24); if (lat and (1 shl 23) != 0) lat -= 1 shl 24
            val la = lat * 180.0 / (1 shl 24); val lo = lon * 360.0 / (1 shl 25)
            if (la !in -90.0..90.0 || lo !in -180.0..180.0 || (lat == 0 && lon == 0)) return null
            return doubleArrayOf(la, lo, GPS_ERROR_M[Nxdn.value(d, 20, 3)])
        }
        private const val GROUP_VOICE = 0
        private const val UNIT_VOICE = 3
        private val LCSS = intArrayOf(1, 3, 3, 2)

        /** Voice syncs (a data sync is the same the other way up): base station, mobile, direct mode slot 1, slot 2. */
        internal val VOICE: Array<IntArray> = arrayOf(
            "131111333113313313113313", "133313311131311113313331", "113111131333131311133333", "133133333111331111311133"
        ).map { p -> IntArray(SYNC_LEN) { if (p[it] == '1') 3 else -3 } }.toTypedArray()
        private val S_SUM = DoubleArray(VOICE.size) { p -> VOICE[p].sum().toDouble() }
        private val S_E = DoubleArray(VOICE.size) { p -> VOICE[p].sumOf { it * it } - S_SUM[p] * S_SUM[p] / SYNC_LEN }

        /** Burst dibit of AMBE frame [f]'s dibit [i]: the second frame is split by the middle field. */
        internal fun voiceDibit(f: Int, i: Int) = when (f) { 0 -> i; 1 -> if (i < 18) 36 + i else 60 + i; else -> 96 + i }

        // Parity-check matrices (16 columns, data bits first, identity last) of Hamming(16,11,4) and QR(16,7,6).
        // dsd-neo's Hamming matrix has its last row's columns 4 and 6 swapped (its syndrome table and ETSI have d0 d2 d5 d6 d8 d9 d10): fixed here.
        internal val HAMMING_H = intArrayOf(
            1, 1, 1, 1, 0, 1, 0, 1, 1, 0, 0, 1, 0, 0, 0, 0,
            0, 1, 1, 1, 1, 0, 1, 0, 1, 1, 0, 0, 1, 0, 0, 0,
            0, 0, 1, 1, 1, 1, 0, 1, 0, 1, 1, 0, 0, 1, 0, 0,
            1, 1, 1, 0, 1, 0, 1, 1, 0, 0, 1, 0, 0, 0, 1, 0,
            1, 0, 1, 0, 0, 1, 1, 0, 1, 1, 1, 0, 0, 0, 0, 1
        )
        internal val QR_H = intArrayOf(0, 1, 1, 1, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 1, 1, 1, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 0, 1, 1, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 1, 1, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 1, 1, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 1, 1, 1, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 1, 0, 1, 0, 1, 0, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 1)

        /** Every codeword (16 bits, first bit highest) of the systematic code with parity-check matrix [h], by data value. */
        internal fun codewords(h: IntArray): IntArray {
            val rows = h.size / 16; val k = 16 - rows
            return IntArray(1 shl k) { data ->
                var cw = data shl rows
                for (r in 0 until rows) {
                    var p = 0
                    for (c in 0 until k) p = p xor ((data shr (k - 1 - c)) and h[r * 16 + c])
                    cw = cw or (p shl (rows - 1 - r))
                }
                cw
            }
        }
        internal val HAMMING = codewords(HAMMING_H)
        internal val QR = codewords(QR_H)

        /** The data value of the codeword nearest [word], or -1 when more than [maxErrors] bits away. */
        internal fun decode(word: Int, code: IntArray, maxErrors: Int): Int {
            var best = -1; var bestD = maxErrors + 1
            for (v in code.indices) { val dd = Integer.bitCount(code[v] xor word); if (dd < bestD) { bestD = dd; best = v } }
            return best
        }

        /** The privacy as a user reads it. */
        fun cipherLabel(c: Int) = when (c) { 0 -> "clear"; 1 -> "encrypted"; else -> "" }
    }
}
