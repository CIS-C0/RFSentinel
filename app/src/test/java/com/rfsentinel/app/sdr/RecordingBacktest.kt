package com.rfsentinel.app.sdr

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.atan2

/**
 * Replays real recordings (the app's p25rec / sdrraw I/Q WAVs pulled from a phone) through the decoders and writes a
 * report next to them. Local only: skipped unless RFS_RECORDINGS names the folder. Counts only; never positions.
 */
class RecordingBacktest {

    @Test
    fun replay() {
        val dir = System.getenv("RFS_RECORDINGS")?.let(::File)
        assumeTrue(dir != null && dir.isDirectory)
        val out = StringBuilder()
        dir!!.walk().filter { it.isFile && it.name.endsWith(".wav") }.sortedBy { it.path }.forEach { f ->
            runCatching { out.appendLine(report(f)) }.onFailure { out.appendLine("${f.name}: FAILED ${it}") }
        }
        File(dir, "backtest-report.txt").writeText(out.toString())
    }

    private fun report(f: File): String {
        val wav = f.readBytes()
        val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        val rate = b.getInt(24)
        var at = 12
        while (at + 8 <= wav.size && String(wav, at, 4) != "data") at += 8 + b.getInt(at + 4)
        val end = minOf(wav.size, at + 8 + b.getInt(at + 4))
        val iq = DoubleArray((end - at - 8) / 2) { b.getShort(at + 8 + it * 2).toDouble() }
        val secs = iq.size / 2.0 / rate
        val s = StringBuilder("${f.parentFile?.name}/${f.name}: %.1f s @ $rate".format(secs))

        for (mod in listOf(P25Demod.Mod.C4FM, P25Demod.Mod.LSM)) {
            val d = P25Voice.decodeRecording(wav, mod)
            val duids = d.frames.groupingBy { it.nid.duid }.eachCount().toSortedMap().entries.joinToString(",") { "%X:%d".format(it.key, it.value) }
            val nacs = d.frames.map { it.nid.nac }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(3)
                .joinToString(",") { "%03X×%d".format(it.key, it.value) }
            val cw = d.frames.flatMap { it.voice }
            val good = cw.count { it.errors <= 5 }
            val enc = d.frames.count { it.encrypted }
            val lcs = d.frames.mapNotNull { it.lc?.let { lc -> lc[0] and 0x3F } }.groupingBy { it }.eachCount()
                .entries.joinToString(",") { "LCO%02X×%d".format(it.key, it.value) }
            val clearLc = d.frames.mapNotNull { it.lc }.map { P25Voice.lcEncrypted(it) }.groupingBy { it }.eachCount()
            s.append("\n  P25 $mod: syncs ${d.syncs}, frames ${d.frames.size} [$duids], NAC $nacs, codewords ${cw.size} (${good} ≤5 err), " +
                "encrypted-frames $enc, LC [$lcs] enc? $clearLc")
        }

        // Played live (P25Follow, no grant) with each path: speech out.
        val played = listOf(false, true).map { lsm ->
            var pcm = 0
            val f = P25Follow(0.0, lsm = lsm) { pcm += it.size }
            var j = 0
            while (j + 1 < iq.size) { f.feedChannel(iq[j], iq[j + 1]); j += 2 }
            pcm * 1000 / ImbeDecoder.RATE
        }
        s.append("\n  live speech ms: C4FM ${played[0]}, LSM ${played[1]}")

        // Data packets (LRRP) on the same channel, both paths.
        var pdus = 0; val stages = HashMap<P25Pdu.Stage, Int>(); var points = 0
        lateinit var demod: P25Demod
        demod = P25Demod(0.0, mod = P25Demod.Mod.BOTH) { }
        demod.onPdu = { fr, soft -> pdus++; P25Pdu.decode(fr, soft)?.let { stages.merge(it.stage, 1, Int::plus); points += it.positions.size } }
        var tsbk = 0
        lateinit var tsbkDemod: P25Demod
        tsbkDemod = P25Demod(0.0, mod = P25Demod.Mod.BOTH) { fr -> if (P25Frame.decode(fr, tsbkDemod.soft).tsbks.isNotEmpty()) tsbk++ }
        var k = 0
        while (k + 1 < iq.size) { demod.feedChannel(iq[k], iq[k + 1]); tsbkDemod.feedChannel(iq[k], iq[k + 1]); k += 2 }
        s.append("\n  P25 data: PDU frames $pdus, stages $stages, LRRP points $points; TSBK frames $tsbk")

        // DMR / NXDN on an FM discriminator, as the sweep's tap feeds them.
        val dmr = Dmr(rate, rate) { }
        var dmrFix = 0
        dmr.onPosition = { _, _, _, _ -> dmrFix++ }
        val nxdn = Nxdn(rate, rate) { }
        var lr = 0.0; var li = 0.0; var lp = 0.0
        k = 0
        while (k + 1 < iq.size) {
            val r = iq[k]; val i = iq[k + 1]
            val v = atan2(i * lr - r * li, r * lr + i * li)
            lr = r; li = i
            lp = lp * 0.5 + v * 0.5
            dmr.sample(lp); nxdn.sample(lp)
            k += 2
        }
        s.append("\n  DMR confirmed ${dmr.confirmed} bursts ${dmr.bursts} cipher ${dmr.cipher} gps $dmrFix; NXDN frames ${nxdn.frames} (bad ${nxdn.badFrames}, voice ${nxdn.voiceFrames})")
        return s.toString()
    }
}
