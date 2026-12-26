package com.rfsentinel.app.usb

import com.rfsentinel.app.sdr.RadioWatch
import com.rfsentinel.app.sdr.SdrWaterfall
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10

/*
 * Raw I/Q capture on MT7921AU WiFi adapters (ALFA AWUS036AXML, EDUP AX1672, other 0e8d:7961 sticks): the pure
 * parts - firmware patch, command payloads, IQB2 block parsing and the power spectrum. [Mt7921uMonitor] does the USB.
 *
 * Ported from Mtk79ICAP (https://github.com/MtkWifiRev/Mtk79ICAP, MIT; driver files BSD-3-Clause-Clear, from
 * openwrt/mt76): its firmware patcher (mt7961-iq-fw-v66.py), the stream start / stop of driver/mt7921/iqstream.c and
 * spectrum.c, and the DENSE40 sample layout of userspace/libmt7921iq. Changes here: done from userspace over Android's
 * USB host API, finite dwells instead of an endless stream, fixed 40 MHz dense capture, AGC only (no gain hold), and
 * the patch applied in memory at each start, never written to storage. It never transmits.
 */
object Mt7921Iq {

    // ---- firmware: MediaTek's linux-firmware WIFI_RAM_CODE_MT7961_1.bin (build 20260224110949) + Mtk79ICAP's patch ----

    /** The stock RAM firmware the patch is for: the very file [Firmware] carries and checks. */
    internal const val STOCK_SHA256 = "b94217a951518a9c14095765f367bc5dd7698f2dc033941d6f18fc2ebd6a2ab9"
    /** The patched result ("iq_dma_v66"), as the patcher checks it. */
    internal const val IQ_SHA256 = "359d398bc2d84656f630226abbf0cc11d2f93577c7b8b505dad48765e9b40906"

    /** (file offset, new bytes): the 1,600 changed bytes in 8 runs, from mt7961-iq-fw-v66.py (MIT). */
    private val RUNS = listOf(
        0x0017a0 to "44000002",
        0x00bdc2 to "490263f3",
        0x0476be to "84928006f101490084b4",
        0x047866 to "865a",
        0x057770 to "9200920092009200920092009200",
        0x057fbc to "460800218420141000241410002644200ffc1420002714100030441024f114100024dd9e3a6fa0bc46702017048380c44e82001880c0c0098401140380c580063a6fa0844a00782046f0096b58f7877c4be03c01146380c53a6fa0844a0078203a6fa08446f0096b58f7877c4a003c003bfffcbc51fffff446f0095c58f786304be03c0146102017042080c4c204041080f2c91c46102017042080c4c204041080c5c905ec0c3bfffc84dd9e84a084808460844084218401ec0c3bfffc8446f0096b58f7877c4a003c00f08146f0096c58f78fbc4be03c01f001d5dd8480b680b681b68246102017b683042080ea8400142080ebdd9e92004640021050420a0088049404b620a8c28420a843a881dd9e3a6f9c3c4450004850608044fe2c467380004650210bffbf3860140a88a08400a829a82aa82ba82ca82d5000802c446700009601fe37a82e440000eda82f4400005014028008460324255000014914028009460002008c011402800a1412800b1422800c1432800d460021091442800e04100286460890201412800f0410001a8005141280103a6f9c04dd9e46154000041080c38a01fe039627dd9e3a6faabcefcc46402109814081210402028180e205c20282045202830422028404120285f081b63f810384611432028c840014020291140202901402028d1402028b1402028a140202894615400014020288046080c24603644504320280500001494c3040db503e7fff4403fffff38240000c064e0300d29e295c003fbc4e0200cd400e0c025432800ffe1ff0834e0300c5400e14064e0300c1040080c34c0340bd5c0300204e0200b99694f2864600210a140080c0fa10140080c1460890200400001a1402028e8400f085c20a46080021f1020400002d9402fe0e140f800515cf8004149f8009f78a800605cf800314af80088125f705148f800b46102017041080d05a100604480000e2b43fc105401e04064e1200dc461540004620210904a080c3041102894005000196278801140102895003000046f0096d58f781584be03c015c0000024e0300ae4600210904400284f0069720c02746080021f2020400002d9402fe169a47fe564020a4064e2300a4f2048a4940210406c20846302109042182908c41142182904630210904218291402104064e2200041411829140003808ff07f004f1019b47882750830001f18340049406f5855484001f8067805c8029c03d800646f0096d58f780cc4be03c0180a9808046100444800640228404f303802446f0096d58f780b44be03c0180c8640000084605400088e9146000c2f00251ce0001ffc64600210915c00288800a48ffff744600210944100f011410028c806880478029800aec343a6faa8446f0096d58f780984a003c00800646f0096d58f780cc4be03c01f50580804c92bfc4f087f004f101402480018847402140088008422178088460f58546f0096d58f780b44be03c01f505f407461004408d018006402284045484001ff303802446f0096d58f780b44be03c0180c848ffffaa461021090400828b8c011400828b800a48ffff24461021090400828a8c011400828a800a48ffff1af78515cf8003b61f04af8008049f8009f70a048f800b47c54000800646f0096d58f781584be03c01c0f944408000f305f2038420800646f0096d58f780cc4be03c018460802046240440800646f0096d58f780b44be03c01640000088cc14610210997a7146e00c20400828d8c011400828d5a6802d446389020462540000441801a44530d40d5070401801a8a0440028006c821041100c35a1802f8b41f463021095200000204518289962788051401828950418900144100c08404140100c1460890200400001a1401828f1411828c48ffff444600210944100f021410028c48ffff3c3a6f9c3c46602017046300d05a6006145a60030a3a6f9c0446f0096b58f789d44a003c003a6f9c0446f0096d58f780984a003c003a6f9c0446f0096d58f781684a003c0046002017041000c05a1001165a100208460020178420141000c0dd9e041000c1040000c2b601460020178420141000c04a007820041000c1b421141000c2460020178420141000c0dd9e920051fffff8140f800015ef800149ffffd4040f800005ef800151ff8008506000204a007820",
        0x058c0c to "1a87b794",
        0x0c15c7 to "69715f646d615f763636",
    )

    /** The I/Q build of the stock RAM firmware [stock], or null when it isn't exactly that file (or the result is off). */
    fun patch(stock: ByteArray): ByteArray? {
        if (Firmware.sha256(stock) != STOCK_SHA256) return null
        val out = stock.copyOf()
        for ((off, hex) in RUNS) {
            val b = ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
            if (off + b.size > out.size) return null
            System.arraycopy(b, 0, out, off, b.size)
        }
        return out.takeIf { Firmware.sha256(it) == IQ_SHA256 }
    }

    // ---- registers (iqstream.c: firmware v62+ interface in MCU memory, ICAP / DFE capture) ----

    internal const val IQ_MODE = 0x02017340; internal const val IQ_MODE_STREAM = 6; internal const val IQ_MODE_STOP = 3
    internal const val IQ_GEN = 0x020173a8; internal const val IQ_ACK = 0x020173ac
    internal const val IQ_TRIGGER_ORDER = 0x02017310; internal const val IQ_TRIGGER_MARKER = 0x02017314
    internal const val IQ_CUSTOM_RANGE = 0x020173c8
    internal const val IQ_CTL = 0x02109a00; internal const val IQ_CTL_MAGIC = 0x36445149 // "IQD6"
    internal const val IQ_CTL_STATE = IQ_CTL + 0x30; internal const val IQ_CTL_STATE_BADCTL = 0xf01
    internal const val IQ_CTL_LATE = IQ_CTL + 0x40
    internal const val IQ_SER_ENABLE = 0x0202e08c
    internal const val IQ_ICAP_SRC = 0xe0200000.toInt()
    internal const val IQ_ICAP_END = 0x8002109c.toInt(); internal const val IQ_ICAP_END_16K = 0xffc
    internal const val IQ_ICAP_PACK = 0x800210b8.toInt()
    internal const val IQ_ARM_A = 0x80021098.toInt(); internal const val IQ_ARM_B = 0x80021090.toInt()
    internal const val IQ_DFE_MODE = 0x830ad440.toInt(); internal const val IQ_DFE_MUX = 0x830ad448.toInt()
    internal const val IQ_TX0_BASE = 0x54000300; internal const val IQ_TX0_BOOT_BASE = 0x02109900
    /** Packing bits 19:16 cleared on top of the armed value (dense needs no packer). */
    internal const val PACK_BITS = 0x000f0000
    /** DFE dense single chain: MODE code 0x13 with bit 31; MUX rate m = 3 (40 MS/s), tap 12 (chain 0, channel filter). */
    internal fun denseMode(old: Int) = (old and 0xff.inv()) or (1 shl 31) or 0x13
    internal fun denseMux(old: Int) = (old and 0xf0000000.toInt()) or (1 shl 23) or (3 shl 18) or (12 shl 8)

    /** ICAP ring and block size: 64 KiB (every I/Q build), 8 KiB blocks (validated upstream). */
    internal const val RING = 0x10000
    internal const val BLOCK = 8192
    private const val FMT_DENSE40 = 5
    /** 40 MHz channel, 40 MS/s complex. */
    const val RATE = 40_000_000

    /** The capture range end for [RING] bytes, written live after arming. */
    internal const val RING_END = RING / 4 - 4

    /** SPECTRUM_CTRL (EXT 0x56): control word, RBIST_CAP_START_T (0x50 bytes) and RBIST_DUMP_RAW_DATA_T (0x30). */
    internal const val EXT_SPECTRUM_CTRL = 0x56
    internal const val CTRL_SET_PARAM = 0; internal const val CTRL_DUMP = 2

    /** The DLPF ring capture (iqstream.c mt7921_iqs_set_dlpf): [trigger] 1 arms it, 0 stops it. */
    internal fun spectrumCtrl(control: Int, trigger: Boolean): ByteArray {
        val p = ByteArray(4 + 0x50 + 0x30)
        put(p, 0, control)
        val s = 4
        put(p, s + 0x00, if (trigger) 1 else 0)
        put(p, s + 0x04, 1)            // ring capture
        put(p, s + 0x08, -1)           // free running, no trigger event
        put(p, s + 0x0c, 0x17141006)   // capture node
        put(p, s + 0x10, 0x4000)       // capture length (words), widened live to [RING]
        put(p, s + 0x14, 1024)         // stop cycle
        // bw 0: the 40 MS/s tap; band, phy, bit width, arch, source: 0
        return p
    }

    /** The mode-6 control block: magic, source, ring, block size, flags (follow the writer, ring code, format), no limit, [gen]. */
    internal fun ctlBlock(gen: Int): IntArray =
        intArrayOf(IQ_CTL_MAGIC, IQ_ICAP_SRC, RING, BLOCK, 1 or (ringCode(RING) shl 1) or (FMT_DENSE40 shl 4), 0, gen, 0)

    private fun ringCode(bytes: Int) = when (bytes) { 262144 -> 4; 131072 -> 3; 65536 -> 2; 32768 -> 1; else -> 0 }

    // ---- receive: | MCU RXD (36) | IQB2 header | payload | ----

    private const val RXD_LEN = 36
    private const val IQB2_MAGIC = 0x32425149 // "IQB2"

    /** One I/Q block in a transfer: where its samples are, how many bytes, and its stream generation. */
    internal class Block(val from: Int, val len: Int, val generation: Int, val seq: Int)

    /** The IQB2 block in this transfer (an MCU event, ext id 0x50), or null for anything else. Malformed: [Block.len] -1. */
    internal fun block(b: ByteArray, n: Int): Block? {
        if (n < RXD_LEN + 32 || n > b.size) return null
        if ((b[28].toInt() and 0xff) != 0xED || (b[32].toInt() and 0xff) != 0x50 || le32(b, RXD_LEN) != IQB2_MAGIC) return null
        val version = le16(b, RXD_LEN + 4); val hdrLen = le16(b, RXD_LEN + 6); val payload = le32(b, RXD_LEN + 8)
        val gen = le32(b, RXD_LEN + 24); val seq = le32(b, RXD_LEN + 12)
        if (version != 1 || hdrLen < 32 || hdrLen and 3 != 0 || payload < 0 || RXD_LEN.toLong() + hdrLen + payload > n)
            return Block(0, -1, gen, seq)
        return Block(RXD_LEN + hdrLen, payload, gen, seq)
    }

    // ---- spectrum ----

    /** Where the sweep looks, and the slice of each 40 MHz capture it keeps (inside the channel filter, no overlap). */
    internal class Look(val centerMhz: Int, val fromMhz: Double, val toMhz: Double)
    /** 2.4 GHz, 2404-2480 MHz, in three 40 MHz captures (the hardware takes 2.4 GHz centers 2422-2462 MHz). */
    internal val LOOKS = listOf(Look(2422, 2404.0, 2429.0), Look(2442, 2429.0, 2455.0), Look(2462, 2455.0, 2480.0))

    private const val N = 1024
    /** FFT frames per time slice and slices per dwell: peak hold over slices catches hops, min hold keeps what stayed on. */
    private const val MAX_FRAMES = 96
    internal const val SLICES = 4
    private val WIN = DoubleArray(N) { 0.5 - 0.5 * cos(2 * PI * it / (N - 1)) }

    /** One dwell on a 40 MHz channel: DENSE40 samples in, an averaged power spectrum per time slice out. */
    internal class Dwell(val look: Look, private val startMs: Long, private val lengthMs: Long, private val store: ByteArray? = null) {
        /** Bytes of the blocks as they came, one after the other, at the start of [store]: all there is to keep of a match. */
        var stored = 0; private set
        private val acc = Array(SLICES) { DoubleArray(N) }
        private val logs = Array(SLICES) { DoubleArray(N) }
        private val frames = IntArray(SLICES)
        private val re = DoubleArray(N); private val im = DoubleArray(N)
        var blocks = 0; private set
        var garbage = 0; private set
        /** Each block's level per [CELL] bins (dB over that block's own noise), in order: what [bursts] reads. */
        private val cells = ArrayList<FloatArray>()

        /** One block's samples: one complex sample per 32-bit word, I in bits 29:16, Q in 13:0 (14-bit signed). */
        fun add(b: ByteArray, from: Int, len: Int, now: Long) {
            blocks++
            val slice = (((now - startMs) * SLICES) / lengthMs.coerceAtLeast(1)).toInt().coerceIn(0, SLICES - 1)
            if (cells.size >= MAX_BLOCKS || len < 4 * N) return
            if (store != null && len == BLOCK && stored + len <= store.size) { System.arraycopy(b, from, store, stored, len); stored += len }
            for (k in 0 until N) {
                val w = le32(b, from + 4 * k)
                // Spare bits set: not a sample (libmt7921iq block_dense), counted and zeroed.
                if (w and 0xc000c000.toInt() != 0) { garbage++; re[k] = 0.0; im[k] = 0.0; continue }
                re[k] = (((w ushr 16) and 0x3fff) shl 18 shr 18) / 8192.0 * WIN[k]
                im[k] = ((w and 0x3fff) shl 18 shr 18) / 8192.0 * WIN[k]
            }
            RadioWatch.fft(re, im)
            val pw = DoubleArray(N) { k -> re[k] * re[k] + im[k] * im[k] }
            cells += levels(pw)
            if (frames[slice] >= MAX_FRAMES) return
            val a = acc[slice]
            // dB averaged, not power: a dongle that is on a quarter of the time isn't steady, however strong.
            val l = logs[slice]
            for (k in 0 until N) { a[k] += pw[k]; l[k] += 10 * log10(pw[k] + 1e-20) }
            frames[slice]++
        }

        /** Signals of this dwell ([ms] long) that held one narrow channel for [LONG_BURST_MS] or more, inside the [look]'s slice. */
        fun bursts(ms: Long): List<Burst> = bursts(cells, look, ms, RATE, ON_DB)

        /** Centres (Hz) of what was 2 to 11 MHz wide at one instant, in [WIDE_BLOCKS] blocks or more. */
        fun wide(): List<Long> = wide(cells, look, RATE)

        /** Peak and steady (min-hold) slices of the 2.4 GHz band, or null with nothing usable. */
        fun finish(): Pair<SdrWaterfall.Segment, SdrWaterfall.Segment?>? {
            val psds = (0 until SLICES).filter { frames[it] > 0 }.map { s ->
                FloatArray(N) { k -> (10 * log10(acc[s][(k + N / 2) % N] / frames[s] + 1e-20)).toFloat() }
            }
            if (psds.isEmpty()) return null
            val peak = psds.reduce { a, b -> FloatArray(N) { maxOf(a[it], b[it]) } }
            val steady = if (psds.size < 2) null else (0 until SLICES).filter { frames[it] > 0 }
                .map { s -> FloatArray(N) { k -> (logs[s][(k + N / 2) % N] / frames[s]).toFloat() } }.reduce { a, b -> FloatArray(N) { minOf(a[it], b[it]) } }
            return cut(look, peak) to steady?.let { cut(look, it) }
        }
    }

    /**
     * A narrow signal that held one channel for [ms]. Bluetooth leaves a channel within 3.1 ms and Wi-Fi is 16 MHz wide or
     * more, so one of [LONG_BURST_MS] is neither. Drone ID and RC links do last that long: [heldMs], from its first burst on
     * the channel to its last (time slots leave gaps), tells them from a slow hopper (a preemption radio) or a carrier.
     * [solidMs]: its longest stretch without a block missing.
     */
    data class Burst(val centerHz: Long, val ms: Int, val snrDb: Int, val heldMs: Int = ms, val solidMs: Int = ms)
    internal const val LONG_BURST_MS = 5
    /** Bins per cell (0.5 MHz); a cell counts as on this far over the block's noise; widest run of cells still narrow (1.5 MHz). */
    internal const val CELL = 13
    private const val CELL_HZ = CELL * RATE.toDouble() / N
    private const val ON_DB = 12f
    private const val WIDE_DB = 9f
    private const val WIDE_BLOCKS = 3
    private const val NARROW_CELLS = 3
    /** Blocks kept per dwell: USB brings about 4 a millisecond at best. */
    private const val MAX_BLOCKS = 800

    /** The narrow signals in [cells] ([levels] of each block, [cellHz] a cell, [rate] wide in all) inside the [look]'s slice. */
    internal fun bursts(cells: List<FloatArray>, look: Look, ms: Long, rate: Int, onDb: Float, cellHz: Double = CELL_HZ): List<Burst> = longBursts(cells, ms, onDb).let { all ->
        all.mapNotNull { (cell, length, db, held, solid) ->
            val hz = (look.centerMhz * 1e6 + (cell + 0.5) * cellHz - rate / 2).toLong()
            // The receiver's own spike at the centre is no signal.
            if (hz < look.fromMhz * 1e6 || hz >= look.toMhz * 1e6 || kotlin.math.abs(hz - look.centerMhz * 1_000_000L) < 600_000L) null
            // Several channels in one dwell: a quick hopper, however often it comes back to one of them.
            else Burst(hz, length, db, if (all.size > 3) length else held, solid)
        }
    }

    /** Centres (Hz) of what was 2 to 11 MHz wide at one instant, in [WIDE_BLOCKS] of [cells] or more. */
    internal fun wide(cells: List<FloatArray>, look: Look, rate: Int, cellHz: Double = CELL_HZ): List<Long> {
        val size = kotlin.math.ceil(2e6 / cellHz).toInt()..kotlin.math.ceil(11e6 / cellHz).toInt()
        val count = HashMap<Int, Int>() // by half cell: first + last
        for (b in cells) {
            var c = 0
            while (c < b.size) {
                if (b[c] < WIDE_DB) { c++; continue }
                val from = c
                while (c < b.size && b[c] >= WIDE_DB) c++
                if (c - from in size) count.merge(from + c - 1, 1, Int::plus)
            }
        }
        return count.filter { it.value >= WIDE_BLOCKS }.keys.map { (look.centerMhz * 1e6 + (it + 1) * cellHz / 2 - rate / 2).toLong() }
    }

    /** A channel ([cell]) in a dwell: its longest burst [ms], strongest [db], first to last burst on it ([held], ms), and its longest stretch without a miss ([solid], ms). */
    internal data class Held(val cell: Int, val ms: Int, val db: Int, val held: Int, val solid: Int = ms)

    /** The FFT-shifted power [pw] per cell, in dB over the block's noise (its 20th percentile). */
    internal fun levels(pw: DoubleArray): FloatArray {
        val n = pw.size
        val out = FloatArray(n / CELL) { c ->
            var sum = 0.0
            for (k in c * CELL until (c + 1) * CELL) sum += pw[(k + n / 2) % n]
            (10 * log10(sum / CELL + 1e-20)).toFloat()
        }
        val noise = out.sorted()[out.size / 5]
        for (c in out.indices) out[c] -= noise
        return out
    }

    /**
     * Each channel where a narrow signal stayed for [LONG_BURST_MS] or more in [blocks], taken evenly over [ms]. One block in a row may miss: a hop to another channel lasts longer than that. Blocks are timed by
     * their order, not by when they were read: the reading thread takes up to 16 in one go.
     */
    internal fun longBursts(blocks: List<FloatArray>, ms: Long, onDb: Float = ON_DB): List<Held> {
        if (blocks.size < 20) return emptyList() // too few for a time axis
        val step = ms.toDouble() / blocks.size
        class Run(val cell: Int, val from: Int, var to: Int, var db: Float) { var hits = 1; var row = 1; var solid = 1 }
        val long = ArrayList<Run>()
        val open = ArrayList<Run>()
        fun close(r: Run) {
            // First block to last, mostly there: with few blocks, packets a moment apart would pass for one.
            if ((r.to - r.from) * step >= LONG_BURST_MS && r.hits * 4 >= (r.to - r.from + 1) * 3) long += r
        }
        for ((i, b) in blocks.withIndex()) {
            var c = 0
            while (c < b.size) {
                if (b[c] < onDb) { c++; continue }
                val from = c
                while (c < b.size && b[c] >= onDb) c++
                if (c - from > NARROW_CELLS) continue
                val top = (from until c).maxByOrNull { b[it] }!!
                val r = open.firstOrNull { kotlin.math.abs(it.cell - top) <= 1 && it.to < i }
                if (r == null) open += Run(top, i, i, b[top])
                else { r.row = if (r.to == i - 1) r.row + 1 else 1; r.solid = maxOf(r.solid, r.row); r.to = i; r.hits++; r.db = maxOf(r.db, b[top]) }
            }
            val done = open.filter { i - it.to >= 2 }
            done.forEach(::close); open.removeAll(done)
        }
        open.forEach(::close)
        val out = ArrayList<Held>()
        while (long.isNotEmpty()) {
            val top = long.maxByOrNull { it.db }!!
            val same = long.filter { kotlin.math.abs(it.cell - top.cell) <= 1 }
            long.removeAll(same.toSet())
            val length = same.maxOf { ((it.to - it.from + 1) * step).toInt() }
            // Twice on a channel can be chance; three times is staying there.
            out += Held(top.cell, length, top.db.toInt(), if (same.size < 3) length else ((same.maxOf { it.to } - same.minOf { it.from } + 1) * step).toInt(),
                (same.maxOf { it.solid } * step).toInt())
        }
        return out.sortedBy { it.cell }
    }

    /** The [Look]'s slice of a FFT-shifted spectrum, with the receiver's own spike at the centre levelled to the noise beside it. */
    internal fun cut(look: Look, psd: FloatArray): SdrWaterfall.Segment {
        val n = psd.size; val binHz = RATE.toDouble() / n
        fun bin(mhz: Double) = (n / 2 + ((mhz - look.centerMhz) * 1e6 / binHz).toInt()).coerceIn(0, n - 1)
        val lo = bin(look.fromMhz); val hi = bin(look.toMhz)
        val out = psd.copyOfRange(lo, hi)
        val dc = n / 2 - lo
        val guard = maxOf(1, (RadioWatch.DC_GUARD_HZ / binHz).toInt())
        if (dc - guard - 1 >= 0 && dc + guard + 1 < out.size) {
            val level = minOf(out[dc - guard - 1], out[dc + guard + 1])
            for (k in dc - guard..dc + guard) out[k] = level
        }
        val start = (look.centerMhz * 1e6 + (lo - n / 2) * binHz).toLong()
        return SdrWaterfall.Segment(start, start + (out.size * binHz).toLong(), out, "2.4 GHz")
    }

    /** 40 MHz on 2.4 GHz around [centerMhz]: the control channel is the lower 20 MHz (center - 10 MHz). */
    internal fun channels(centerMhz: Int): Pair<Int, Int> {
        val center = (centerMhz - 2407) / 5
        return (center - 2) to center
    }

    private fun put(b: ByteArray, i: Int, v: Int) { b[i] = v.toByte(); b[i + 1] = (v ushr 8).toByte(); b[i + 2] = (v ushr 16).toByte(); b[i + 3] = (v ushr 24).toByte() }
    private fun le16(b: ByteArray, i: Int) = (b[i].toInt() and 0xff) or ((b[i + 1].toInt() and 0xff) shl 8)
    internal fun le32(b: ByteArray, i: Int) = (b[i].toInt() and 0xff) or ((b[i + 1].toInt() and 0xff) shl 8) or
        ((b[i + 2].toInt() and 0xff) shl 16) or ((b[i + 3].toInt() and 0xff) shl 24)
}
