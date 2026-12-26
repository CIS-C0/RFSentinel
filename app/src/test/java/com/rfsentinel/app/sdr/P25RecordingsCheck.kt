package com.rfsentinel.app.sdr

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Real calls recorded on the phone ([P25Record]), checked on this computer: set P25_REC_DIR to a folder of them.
 * Skipped otherwise. Recordings stay out of the repository: they are other people's radio calls.
 */
class P25RecordingsCheck {

    @Test
    fun decodeRecordedCalls() {
        val dir = System.getenv("P25_REC_DIR")?.let(::File)
        assumeTrue(dir?.isDirectory == true)
        for (f in dir!!.listFiles { x -> x.isFile && x.name.endsWith(".wav") }.orEmpty().sortedBy { it.name }) {
            // Simulcast sites send LSM: whichever finds more frames.
            val out = listOf(P25Demod.Mod.C4FM, P25Demod.Mod.LSM).map { P25Voice.decodeRecording(f.readBytes(), it) }.maxBy { it.frames.size }
            val words = out.frames.flatMap { it.voice }
            val errors = words.sumOf { it.errors }
            println("${f.name}: ${out.syncs} syncs, ${out.frames.size} voice frames (" +
                "${out.frames.count { it.nid.duid == P25Voice.DUID_LDU1 }} LDU1), ${words.size} codewords, " +
                "%.2f".format(java.util.Locale.US, if (words.isEmpty()) 0.0 else errors.toDouble() / words.size) + " bit errors each, " +
                "algid ${out.frames.mapNotNull { it.algid }.distinct().joinToString { "%02X".format(it) }}, " +
                "Reed-Solomon passed: ${out.frames.count { it.lc != null }} LC, ${out.frames.count { it.algid != null }} ES")
            // Played live as the sweep's listener does (no grant to say clear or encrypted): speech out, and why it ended.
            val wav = f.readBytes()
            val best = if (P25Voice.decodeRecording(wav, P25Demod.Mod.LSM).frames.size > P25Voice.decodeRecording(wav, P25Demod.Mod.C4FM).frames.size) P25Demod.Mod.LSM else P25Demod.Mod.C4FM
            var played = 0
            val follow = P25Follow(0.0, lsm = best == P25Demod.Mod.LSM) { pcm -> played += pcm.size }
            channel(wav) { r, i -> follow.feedChannel(r, i) }
            // What the link control's service options say (byte 2, bit 0x40: encrypted), standard group / unit calls.
            val svc = out.frames.mapNotNull { it.lc }.filter { it[0] and 0x3F in setOf(0, 3) && (it[0] and 0x40 != 0 || it[1] == 0) }
                .map { if (it[0] and 0x80 != 0 || it[2] and 0x40 != 0) "E" else "C" }
            println("    live: ${played * 1000 / ImbeDecoder.RATE} ms of speech played, ended by ${follow.endedBy ?: "end of file"}, " +
                "link control says ${svc.joinToString("")}, first verdict at frame ${out.frames.indexOfFirst { f -> f.lc != null || f.algid != null }}")
            // The speech, to listen to: next to the recordings, still outside the repository.
            val speech = P25Voice.speechWav(out.frames)
            if (speech.isNotEmpty()) File(dir, "speech").apply { mkdirs() }.resolve(f.name).writeBytes(speech)
        }
    }

    /**
     * Every capture in the folder (and below), any kind and rate, through every decoder that can take it: one line each. Reads
     * recordings from older versions too (no kind in the name, no sidecar). Counts only: no IDs, frequencies or page text.
     */
    @Test
    fun replayCaptures() {
        val dir = System.getenv("P25_REC_DIR")?.let(::File)
        assumeTrue(dir?.isDirectory == true)
        dir!!.walk().filter { it.isFile && it.name.endsWith(".wav") && it.parentFile.name != "speech" }.sortedBy { it.name }
            .forEach { f -> println("REPLAY " + runCatching { Replay.line(f) }.getOrElse { "${Replay.label(f)}: FAILED $it" }) }
    }

    /** Each channel sample of a recording (2-channel 16-bit WAV), as [P25Voice.decodeRecording] reads it. */
    private fun channel(wav: ByteArray, each: (Double, Double) -> Unit) {
        val b = java.nio.ByteBuffer.wrap(wav).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var at = 12
        while (at + 8 <= wav.size && String(wav, at, 4) != "data") at += 8 + b.getInt(at + 4)
        val end = if (at + 8 <= wav.size) minOf(wav.size, at + 8 + b.getInt(at + 4)) else at
        var k = at + 8
        while (k + 4 <= end) { each(b.getShort(k).toDouble(), b.getShort(k + 2).toDouble()); k += 4 }
    }
}
