package com.rfsentinel.app.sdr

import com.rfsentinel.app.sdr.RawSignatures.Kind
import com.rfsentinel.app.usb.Mt7921Iq
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Synthetic 2.4 GHz air (a slow hopper and what could pass for one) through the real path of each source: samples to match.
 * Everything comes on 30 s in, as when driving up to it. Levels are dB over the noise in the same bandwidth.
 */
class RawSignalSimTest {
    private data class Sig(val mhz: Double, val width: Double, val db: Double, val hump: Boolean = false, val fade: Int = 0)
    private fun interface Air { fun at(ms: Double): List<Sig> }

    private fun h(vararg v: Long): Double { // 0..1 from the numbers: the same air whatever samples it
        var x = 0x9E3779B97F4A7C15uL.toLong()
        for (k in v) { x = x xor k; x *= -0x4b47d0c5a1a2b3adL; x = x xor (x ushr 29); x *= -0x6b2fb644ecceee15L; x = x xor (x ushr 32) }
        return (x ushr 11).toDouble() / (1L shl 53)
    }
    private fun slot(ms: Double, len: Double) = (ms / len).toLong() to ms % len

    /** Plan of [n] among 112 channels at least 5 apart, a new one every 333 ms; [slotMs] on in every [frameMs] (time slots). */
    private fun hopper(seed: Long, db: Double, slotMs: Double = 1.0, frameMs: Double = 1.0, n: Int = 6) = run {
        val plan = ArrayList<Int>(); var k = 0L
        while (plan.size < n) { val c = (h(seed, 7, k++) * 112).toInt(); if (plan.all { abs(it - c) >= 5 }) plan += c }
        Air { ms -> val (s, _) = slot(ms, 333.0)
            if (ms % frameMs < slotMs) listOf(Sig(2400.4 + 0.74 * plan[(s % n).toInt()], 0.4, db)) else emptyList() }
    }
    private fun hops(seed: Long, db: Double, hopMs: Double, onMs: Double, channels: Int, step: Double, width: Double) = Air { ms ->
        val (s, at) = slot(ms, hopMs)
        if (at < onMs) listOf(Sig(2402 + step * (h(seed, s) * channels).toInt(), width, db)) else emptyList()
    }
    private fun wifi(seed: Long, db: Double, mhz: Double, busy: Double) = Air { ms ->
        val (s, at) = slot(ms, 6.0)
        if (h(seed, s, 1) < busy && at < 1 + 4.4 * h(seed, s, 2)) listOf(Sig(mhz, 17.0, db, fade = (seed + (ms / 20_000).toLong()).toInt() + 1)) else emptyList()
    }
    private fun confusers(db: Double, seed: Long) = linkedMapOf(
        "Bluetooth audio, 79 ch" to hops(seed, db, 3.75, 2.9, 79, 1.0, 1.0),
        "Bluetooth audio, 20 ch" to hops(seed, db, 3.75, 2.9, 20, 1.0, 1.0),
        "BLE advertising" to Air { ms -> (0L..5L).flatMap { d -> val (_, at) = slot(ms + 37 * d, 101.0 + d)
            listOf(2402.0, 2426.0, 2480.0).mapIndexedNotNull { i, f -> if (at >= i * .5 && at < i * .5 + .38) Sig(f, 1.0, db) else null } } },
        "BLE long range (drone ID)" to hops(seed, db, 250.0, 17.0, 37, 2.0, 1.0),
        "Zigbee" to hops(seed, db, 6.0, 4.26, 1, 1.0, 1.0).let { a -> Air { ms -> a.at(ms).map { Sig(2425.0, 2.6, it.db, hump = true) } } },
        "WiFi ch 1/6/11 40%" to Air { ms -> listOf(2412.0, 2437.0, 2462.0).flatMapIndexed { i, f -> wifi(seed + 100 * i, db, f, .5).at(ms) } },
        "WiFi ch 4/9 busy 90%" to Air { ms -> listOf(2427.0, 2452.0).flatMapIndexed { i, f -> wifi(seed + 100 * i, db, f, .95).at(ms) } },
        "Microwave oven" to Air { ms -> val at = ms % 16.67
            if (at < 8) listOf(Sig(2452 + 9 * sin(ms / 15_000 + seed) + 2 * sin(at / 8 * 3.14), .8, db, hump = true)) else emptyList() },
        "Analog video" to Air { listOf(Sig(2432.0, 9.0, db, hump = true), Sig(2432.4, .3, db + 6)) },
        "Cordless phone, 10 ms hops" to hops(seed, db, 10.0, 9.5, 75, 1.05, 1.0),
        "RC link, 80 ms hops" to hops(seed, db, 80.0, 80.0, 80, 1.0, .8).let { a -> Air { ms -> if (ms % 20 < 10.8) a.at(ms) else emptyList() } },
        "Gaming dongle, 6 ch" to hops(seed, db, 1.0, .35, 6, 11.0, 2.0),
        "(real) mesh radio, 5 MHz" to Air { ms -> if (ms % 20 < 6) listOf(Sig(2445.0, 4.6, db)) else emptyList() },
        "(real) COFDM video, 8 MHz" to Air { listOf(Sig(2443.0, 7.6, db)) },
        "Gaming dongle, 1 ch" to hops(seed, db, 1.0, .35, 1, 1.0, 2.0),
    )

    private val rnd = java.util.Random(5)
    /** One FFT frame's power per bin (FFT-shifted, noise 1) at [ms], centre and rate in MHz. */
    private fun frame(air: Air, ms: Double, center: Double, rate: Double): DoubleArray {
        val n = 1024; val p = DoubleArray(n) { 1.0 }
        if (ms >= 30_000) add(air.at(ms), p, center, rate)
        for (k in 0 until n) p[k] *= -ln(1 - rnd.nextDouble())
        return p
    }
    private fun add(sigs: List<Sig>, p: DoubleArray, center: Double, rate: Double) {
        val n = p.size
        for (s in sigs) {
            val reach = if (s.hump) s.width else s.width / 2
            val a = ((s.mhz - reach - center) / rate * n + n / 2).toInt().coerceAtLeast(0); val b = ((s.mhz + reach - center) / rate * n + n / 2).toInt().coerceAtMost(n - 1)
            for (k in a..b) {
                val f = center + (k - n / 2) * rate / n
                val x = abs(f - s.mhz) / s.width
                val fade = if (s.fade == 0) 0.0 else 5 * sin(f / 1.3 + s.fade) + 3 * sin(f / .47 + 2 * s.fade)
                p[k] += 10.0.pow((s.db + fade - if (s.hump) 40 * x * x else 0.0) / 10)
            }
        }
    }
    private fun db(p: DoubleArray) = FloatArray(p.size) { (10 * kotlin.math.log10(p[it])).toFloat() }

    private val block = ByteArray(8192)
    /** The same as samples: what the adapter sends ([Mt7921Iq.Dwell.add]). */
    private fun samples(p: DoubleArray) {
        val n = 1024; val re = DoubleArray(n); val im = DoubleArray(n)
        for (k in 0 until n) { val a = sqrt(p[k]); val ph = rnd.nextDouble() * 6.2832; val j = (k + n / 2) % n; im[j] = a * kotlin.math.cos(ph); re[j] = a * sin(ph) }
        RadioWatch.fft(re, im) // re and im swapped in and out: the inverse
        val top = (0 until n).maxOf { maxOf(abs(re[it]), abs(im[it])) }; val g = minOf(8.0, 8000 / top) // AGC
        for (k in 0 until n) {
            val w = (((im[k] * g).toInt() and 0x3fff) shl 16) or ((re[k] * g).toInt() and 0x3fff)
            for (i in 0..3) block[4 * k + i] = (w ushr (8 * i)).toByte()
        }
    }

    private val gauss = DoubleArray(1 shl 20) { rnd.nextGaussian() }
    private val shapes = HashMap<Pair<List<Sig>, Double>, DoubleArray>()
    /** A HackRF look ([RawLook]) of [ms] from [t] on: reads of 8192 8-bit samples 0.45 ms apart, noise of 4 steps, clipping at 127. */
    private fun look(air: Air, t: Double, center: Double, ms: Int): RawLook {
        val n = 1024; val l = RawLook((center * 1e6).toLong()); val iq = ByteArray(16_384)
        val re = DoubleArray(n); val im = DoubleArray(n); val g = 4 / sqrt(n / 2.0)
        for (r in 0 until (ms / .45).toInt()) {
            for (f in 0..3) {
                val at = t + r * .45 + f * .1024
                val sigs = if (at < 30_000) emptyList() else air.at(at)
                if (shapes.size > 2_000) shapes.clear()
                val amp = shapes.getOrPut(sigs to center) { DoubleArray(n) { 1.0 }.also { add(sigs, it, center, 20.0) }.also { p -> for (k in 0 until n) p[k] = sqrt(p[k] / 2) } }
                var j = rnd.nextInt(gauss.size)
                for (k in 0 until n) { val b = (k + n / 2) % n; im[b] = amp[k] * gauss[j++ and gauss.size - 1]; re[b] = amp[k] * gauss[j++ and gauss.size - 1] }
                RadioWatch.fft(re, im) // swapped in and out: the inverse
                for (k in 0 until n) {
                    val o = 2 * (f * 2048 + k)
                    iq[o] = Math.round(im[k] * g + 127.5).coerceIn(0, 255).toByte(); iq[o + 1] = Math.round(re[k] * g + 127.5).coerceIn(0, 255).toByte()
                }
            }
            l.add(iq, 8192)
        }
        return l
    }

    /** OLD: the HackRF up to 2.58, 2.5 ms a look and nothing timed. */
    private enum class Src { MT_SHARED, MT_ONLY, OLD_BACK, OLD_VIEW, ESP, HACKRF_BACK, HACKRF_VIEW }
    /** Matches from 30 s to [toMs]: (ms after it came on, match). */
    private fun run(src: Src, air: Air, toMs: Double, blocks: Int = 240, follow: Boolean = System.getenv("RAW_NOFOLLOW") == null): List<Pair<Double, RawSignatures.Found>> {
        val w = RawSignatures.Watch(longLooks = src >= Src.HACKRF_BACK); val out = ArrayList<Pair<Double, RawSignatures.Found>>(); var turn = 0
        var t = when (src) { Src.MT_SHARED -> 4_000.0; Src.OLD_BACK, Src.HACKRF_BACK -> 10_000.0; else -> 26_500.0 } + rnd.nextInt(900)
        while (t < toMs) {
            val peaks = ArrayList<SdrWaterfall.Segment>(); val steadies = ArrayList<SdrWaterfall.Segment>(); val bursts = ArrayList<Pair<Long, Int>>(); val wide = ArrayList<Long>()
            when (src) {
                Src.MT_SHARED, Src.MT_ONLY -> for (look in Mt7921Iq.LOOKS) {
                    val d = Mt7921Iq.Dwell(look, 0, 120)
                    for (i in 0 until blocks) { val at = 120.0 * i / blocks; samples(frame(air, t + at, look.centerMhz.toDouble(), 40.0)); d.add(block, 0, 8192, at.toLong()) }
                    val (p, s) = d.finish()!!; peaks += p; steadies += s!!; bursts += d.bursts(120).map { it.centerHz to it.heldMs }; wide += d.wide()
                    // Shared: 6 WiFi hops (2 while following a held signal) of ~330 ms (dwell and switch, from a phone's log) between two raw dwells.
                    t += if (src == Src.MT_SHARED) (if (follow && w.follow(t.toLong())) 2 else 6) * 333.0 + 300 else 300.0
                }
                Src.HACKRF_BACK, Src.HACKRF_VIEW -> {
                    val whole = src == Src.HACKRF_VIEW || w.follow(t.toLong())
                    for (i in 0 until 6) { // as SdrRadio.rawSweep
                        val ms = if (whole || (i - turn).mod(6) < 2) 120 else 20; val c = 2408.0 + 16 * i
                        val l = look(air, t, c, ms); t += 45 + ms
                        fun seg(a: FloatArray) = SdrWaterfall.segment((c * 1e6).toLong(), a, 20_000_000, 8e6, "2.4 GHz")
                        peaks += seg(l.peak()); steadies += seg(l.steady()); bursts += l.bursts(ms.toLong()); wide += l.wide()
                    }
                    turn += 2
                    t += 135 + if (src == Src.HACKRF_VIEW) 0 else if (w.follow(t.toLong())) 4_000 else 5_000
                }
                else -> {
                    val esp = src == Src.ESP
                    val centers = if (esp) EspCenters else (0 until 6).map { 2408.0 + 16 * it }
                    for (c in centers) {
                        // HackRF: 6 reads of 8192 samples in a row; ESP32: 3 captures of 4096 samples, each sent over USB first.
                        val reads = (0 until if (esp) 3 else 6).map { r ->
                            val acc = DoubleArray(1024)
                            repeat(if (esp) 4 else 8) { k -> val f = frame(air, t + if (esp) r * 30 + k * .051 else r * .41 + k * .051, c, 20.0); for (i in acc.indices) acc[i] += f[i] }
                            db(acc)
                        }
                        fun seg(a: FloatArray) = SdrWaterfall.segment((c * 1e6).toLong(), a, 20_000_000, 8e6, "2.4 GHz")
                        peaks += seg(FloatArray(1024) { i -> reads.maxOf { it[i] } }); steadies += seg(FloatArray(1024) { i -> reads.minOf { it[i] } })
                        t += if (esp) 100.0 else 45.0
                    }
                    t += when (src) { Src.OLD_BACK -> 5_000.0; Src.ESP -> 300.0; else -> 135.0 } // 4.9 GHz, then the wait
                }
            }
            for (f in if (src in Src.OLD_BACK..Src.ESP) w.feed(peaks, steadies, t.toLong()) else w.feed(peaks, steadies, t.toLong(), bursts, wide)) out += (t - 30_000) to f
        }
        return out
    }
    private val EspCenters = listOf(2412.0, 2428.0, 2444.0, 2460.0, 2476.0)

    @Test fun hopperIsFoundAndBluetoothIsNot() {
        assertTrue(run(Src.MT_SHARED, hopper(2, 25.0), 150_000.0).any { it.second.kind == Kind.HOPPER })
        val air = confusers(25.0, 3)
        for (name in listOf("Bluetooth audio, 20 ch", "RC link, 80 ms hops", "WiFi ch 1/6/11 40%")) assertTrue(name, run(Src.MT_SHARED, air.getValue(name), 90_000.0).isEmpty())
    }

    /** What each air should be called (null: nothing) and the air at a level, for the HackRF. */
    private fun hackRfAirs(db: Double): Map<String, Pair<Kind?, Air>> {
        val c = confusers(db, 3)
        fun both(a: Air, b: Air) = Air { a.at(it) + b.at(it) }
        fun had(name: String) = c.getValue(name)
        return linkedMapOf("noise" to (null to Air { emptyList() })) +
            listOf("WiFi ch 1/6/11 40%", "WiFi ch 4/9 busy 90%", "Bluetooth audio, 79 ch", "Bluetooth audio, 20 ch", "BLE advertising", "Zigbee", "Microwave oven",
                "Gaming dongle, 6 ch", "Gaming dongle, 1 ch").associateWith { null to had(it) } +
            mapOf("WiFi at full load" to (null to Air { ms -> if (ms % 5.55 < 5.4) listOf(Sig(2437.0, 17.0, db, fade = 4)) else emptyList() }),
                "WiFi and Bluetooth" to (null to both(wifi(3, db, 2437.0, .5), had("Bluetooth audio, 79 ch"))),
                "Cordless phone, 10 ms hops" to (Kind.UNKNOWN to had("Cordless phone, 10 ms hops")),
                "RC link, 80 ms hops" to (Kind.UNKNOWN to had("RC link, 80 ms hops")),
                "BLE long range (drone ID)" to (Kind.UNKNOWN to had("BLE long range (drone ID)")),
                "Cordless phone, analog" to (Kind.CARRIER to Air { listOf(Sig(2449.7, .1, db)) }),
                "Analog video" to (Kind.CARRIER to had("Analog video")),
                "Drone link, 5 MHz OFDM" to (Kind.MESH to had("(real) mesh radio, 5 MHz")),
                "COFDM video, 8 MHz" to (Kind.COFDM to had("(real) COFDM video, 8 MHz")),
                "COFDM video and Bluetooth" to (Kind.COFDM to both(had("(real) COFDM video, 8 MHz"), had("Bluetooth audio, 79 ch"))),
                "Priority radio" to (Kind.HOPPER to hopper(2, db)),
                "Priority radio, 12 of 50 ms" to (Kind.HOPPER to hopper(2, db, 12.0, 50.0)),
                "Priority radio, 12 channels" to (Kind.HOPPER to hopper(2, db, n = 12)),
                "Priority radio and WiFi" to (Kind.HOPPER to both(hopper(2, db), wifi(3, db, 2437.0, .5))))
    }

    @Test fun hackRfTellsHoppersApart() {
        fun check(level: Double, vararg airs: Pair<String, Int>) = airs.forEach { (name, s) ->
            val (truth, a) = hackRfAirs(level).getValue(name)
            val said = run(Src.HACKRF_VIEW, a, 30_000 + s * 1_000.0).map { it.second.kind }.toSet()
            org.junit.Assert.assertEquals("$name at $level dB", setOfNotNull(truth), said)
        }
        check(20.0, "Priority radio" to 25, "Cordless phone, 10 ms hops" to 8, "RC link, 80 ms hops" to 12, "Bluetooth audio, 20 ch" to 12,
            "WiFi at full load" to 12, "COFDM video and Bluetooth" to 14, "Analog video" to 14, "Drone link, 5 MHz OFDM" to 8, "Zigbee" to 8)
        check(12.0, "COFDM video, 8 MHz" to 25, "COFDM video and Bluetooth" to 25, "Cordless phone, analog" to 20, "WiFi at full load" to 14, "Analog video" to 14)
    }

    /** What the HackRF made of each air before and after its long looks, printed: minutes, so only with RAW_SIM set. */
    @Test fun hackRfBeforeAndAfter() {
        org.junit.Assume.assumeTrue(System.getenv("RAW_SIM") != null)
        val until = System.nanoTime() + 540_000_000_000L
        for ((src, level) in listOf(Src.OLD_VIEW to 20.0, Src.HACKRF_VIEW to 20.0, Src.OLD_VIEW to 12.0, Src.HACKRF_VIEW to 12.0, Src.OLD_BACK to 20.0, Src.HACKRF_BACK to 20.0))
            for ((name, v) in hackRfAirs(level)) {
                if (System.nanoTime() > until) { println("TABLE| out of time"); return }
                val found = run(src, v.second, if (src == Src.OLD_BACK || src == Src.HACKRF_BACK) 150_000.0 else 60_000.0)
                println("TABLE| $src | $level dB | $name | should be ${v.first ?: "nothing"} | " +
                    (found.groupBy { it.second.kind }.entries.joinToString { (k, f) -> "$k after ${(f[0].first / 1000).toInt()} s" }.ifEmpty { "nothing" }))
            }
    }

    @Test fun noiseAt49GHzIsNoTransmitter() {
        // The noisiest source: 3 captures of 4 FFT frames each on the ESP32.
        val w = RawSignatures.Watch(); val noise = Air { emptyList() }
        repeat(400) { k ->
            val segs = listOf(4948.0, 4964.0, 4980.0).map { c ->
                val caps = List(3) { val acc = DoubleArray(1024); repeat(4) { val f = frame(noise, 0.0, c, 20.0); for (i in acc.indices) acc[i] += f[i] }; db(acc) }
                SdrWaterfall.segment((c * 1e6).toLong(), FloatArray(1024) { i -> caps.maxOf { it[i] } }, 20_000_000, 8e6, "4.9 GHz")
            }
            assertTrue(w.feed(segs, null, 800L * k).isEmpty())
        }
    }

    /** Prints the whole table (minutes): only with RAW_SIM (output file) and maybe RAW_SRC (one source) set, to compare before and after a change. */
    @Test fun table() {
        org.junit.Assume.assumeTrue(System.getenv("RAW_SIM") != null)
        val out = StringBuilder()
        for (src in Src.values().filter { it.name == (System.getenv("RAW_SRC") ?: it.name) }) {
            val end = if (src == Src.MT_SHARED || src == Src.HACKRF_BACK || src == Src.OLD_BACK) 120_000.0 else 60_000.0
            for ((name, make) in listOf<Pair<String, (Long, Double) -> Air>>("hopper always on" to { s, d -> hopper(s, d) },
                "hopper 12 of 50 ms" to { s, d -> hopper(s, d, 12.0, 50.0) }, "hopper 6 of 333 ms" to { s, d -> hopper(s, d, 6.0, 333.0) }, "hopper on, 12 ch" to { s, d -> hopper(s, d, n = 12) }))
                for (level in listOf(20.0)) {
                    val first = (1L..8L).map { s -> run(src, make(s, level), end).firstOrNull { it.second.kind == Kind.HOPPER }?.first }
                    out.append("$src | $name $level dB | within 20 s ${first.count { it != null && it < 20_000 }}, 30 s ${first.count { it != null && it < 30_000 }}, 45 s ${first.count { it != null && it < 45_000 }}, 60 s ${first.count { it != null && it < 60_000 }}, 90 s ${first.count { it != null }} of 8\n")
                }
            for (level in listOf(12.0, 25.0, 40.0)) for ((name, air) in confusers(level, 3) + ("(real) narrow carrier" to Air { listOf(Sig(2447.3, .1, level)) })) {
                val f = run(src, air, end)
                if (f.isNotEmpty()) out.append("$src | ${if ("real" in name) "found" else "FALSE"} $name $level dB | ${f.groupingBy { it.second.kind }.eachCount()}, first after ${(f[0].first / 1000).toInt()} s\n")
            }
            java.io.File(System.getenv("RAW_SIM") + "." + src).writeText(out.toString())
        }
        assertTrue(out.isNotEmpty())
    }
}
