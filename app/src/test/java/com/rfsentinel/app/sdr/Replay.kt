package com.rfsentinel.app.sdr

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.atan2

/** A capture from the phone ([IqCapture], [P25Record]) played through the app's decoders on this computer. */
object Replay {
    class Capture(val rate: Int, val iq: DoubleArray) { val seconds get() = iq.size / 2.0 / rate }

    /** A two-channel 16-bit WAV, whatever version of the app wrote it. */
    fun read(f: File): Capture {
        val wav = f.readBytes()
        val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        var at = 12
        while (at + 8 <= wav.size && String(wav, at, 4) != "data") at += 8 + b.getInt(at + 4)
        require(at + 8 <= wav.size) { "no data in it" }
        val end = minOf(wav.size, at + 8 + b.getInt(at + 4))
        return Capture(b.getInt(24), DoubleArray((end - at - 8) / 4 * 2) { b.getShort(at + 8 + it * 2).toDouble() })
    }

    /** [c] at [to] samples a second: averaged down by whole steps, then read between samples. */
    fun at(c: Capture, to: Int): DoubleArray {
        val d = maxOf(1, c.rate / to)
        val n = c.iq.size / 2 / d
        val low = DoubleArray(n * 2) { k -> (0 until d).sumOf { c.iq[2 * (k / 2 * d + it) + k % 2] } / d }
        val step = c.rate.toDouble() / d / to
        if (step == 1.0) return low
        return DoubleArray(((n - 1) / step).toInt().coerceAtLeast(0) * 2) { k ->
            val t = k / 2 * step; val i = t.toInt(); val f = t - i
            low[2 * i + k % 2] * (1 - f) + low[2 * i + 2 + k % 2] * f
        }
    }

    private inline fun each(iq: DoubleArray, to: (Double, Double) -> Unit) { var k = 0; while (k + 1 < iq.size) { to(iq[k], iq[k + 1]); k += 2 } }

    /** The file's name without its frequency or talkgroup. */
    fun label(f: File) = f.nameWithoutExtension.replace(Regex("_(\\d+hz|tg\\d+|to\\d+)"), "")

    fun line(f: File): String {
        val c = read(f)
        val found = ArrayList<String>()
        val iq = at(c, P25Record.RATE)

        // P25 as it is on the air: which frames, in order. A header (0) first: the start of the call is there.
        val p25 = listOf(P25Demod.Mod.C4FM, P25Demod.Mod.LSM).map { mod ->
            val duids = ArrayList<Int>()
            lateinit var d: P25Demod
            d = P25Demod(0.0, mod = mod) { fr -> P25Frame.decode(fr, d.soft).nid?.let { duids += it.duid } }
            each(iq, d::feedChannel)
            mod to duids
        }.maxBy { it.second.size }
        if (p25.second.size >= 2) {
            var ms = 0
            val follow = P25Follow(0.0, lsm = true) { ms += it.size * 1000 / ImbeDecoder.RATE }
            each(iq, follow::feedChannel)
            found += "P25 ${p25.first} ${p25.second.size} frames, starts " + p25.second.take(3).joinToString(" ") { "%X".format(it) } +
                ", ${p25.second.count { it == 0 }} headers, $ms ms of speech" + (follow.endedBy?.let { ", ended: $it" } ?: "")
        }

        // The sweep's narrow FM decoders, on the discriminator as its tap feeds them.
        var mdc = 0
        val m = Mdc1200(P25Record.RATE) { mdc++ }; val dmr = Dmr(P25Record.RATE, P25Record.RATE) { }; val nxdn = Nxdn(P25Record.RATE, P25Record.RATE) { }
        var lr = 0.0; var li = 0.0; var y = 0.0
        each(iq) { r, i ->
            y += (atan2(i * lr - r * li, r * lr + i * li) * P25Record.RATE / (2 * PI * 5_000) - y) / 2
            lr = r; li = i
            m.sample(y); dmr.sample(y); nxdn.sample(y)
        }
        if (dmr.confirmed) found += "DMR ${dmr.bursts} bursts, ${dmr.voiceFrames} voice"
        if (nxdn.frames >= Nxdn.CONFIRM_FRAMES) found += "NXDN ${nxdn.frames} frames, ${nxdn.voiceFrames} voice"
        if (mdc > 0) found += "MDC-1200 $mdc"

        var pages = 0
        val pager = PagerDemod(0) { pages++ }
        each(iq, pager::feedChannel)
        if (pager.frames > 0) found += "pager ${pager.frames} frames, $pages pages"

        if (c.rate >= Tpms.RATE) {
            var remotes = 0
            val t = Tpms.Demod(Tpms.RATE, 0.0) { }
            t.pulses = SubGhz.Pulses(Tpms.RATE) { h, l -> remotes += SubGhz.decode(h, l).size }
            each(at(c, Tpms.RATE), t::feedChannel)
            found += "${t.bursts} bursts (%.0f dB), ${t.frames} tire, $remotes remotes".format(java.util.Locale.US, t.peakDb)
        }
        val why = IqCapture.sidecar(f).takeIf { it.isFile }?.readText()?.let { Regex("\"core:description\": \"(.*?)\"[,\\n]").find(it)?.groupValues?.get(1) }
        val l = IqCapture.levels(f.readBytes(), c.rate)
        return "${label(f)}: %.1f s at ${c.rate}".format(java.util.Locale.US, c.seconds) +
            (l?.let { ", start %.0f median %.0f quiet %.0f dBFS".format(java.util.Locale.US, it[0], it[2], it[1]) } ?: "") +
            " | " + found.joinToString("; ").ifEmpty { "nothing decoded" } + (why?.let { " | kept: $it" } ?: "")
    }
}
