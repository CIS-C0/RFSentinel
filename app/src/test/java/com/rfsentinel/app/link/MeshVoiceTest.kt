package com.rfsentinel.app.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/** The low rate voice for LoRa: sizes, no crash on any bytes, and that pitch, loudness and formants come through. */
class MeshVoiceTest {
    private fun pcm(n: Int, f: (Double) -> Double) = ByteArray(n * 2).also { b ->
        for (i in 0 until n) { val v = f(i / 16_000.0).toInt().coerceIn(-32768, 32767); b[2 * i] = v.toByte(); b[2 * i + 1] = (v shr 8).toByte() }
    }
    private fun read(b: ByteArray, from: Int, n: Int) = DoubleArray(n) { val i = (from + it) * 2; ((b[i].toInt() and 0xFF) or (b[i + 1].toInt() shl 8)).toDouble() }
    private fun rms(x: DoubleArray) = sqrt(x.sumOf { it * it } / x.size)

    /** A vowel: harmonics of [pitch] shaped by peaks at [f1] and [f2]. */
    private fun vowel(pitch: Double, f1: Double, f2: Double) = pcm(16_000) { t ->
        (1..(3_500 / pitch).toInt()).sumOf { m ->
            val f = m * pitch
            4_000 * (1 / (1 + ((f - f1) / 90).let { it * it }) + 0.5 / (1 + ((f - f2) / 120).let { it * it })) * cos(2 * PI * f * t + m * m)
        }
    }
    private fun power(x: DoubleArray, f: Double): Double {
        var c = 0.0; var s = 0.0
        for (i in x.indices) { val w = 0.5 - 0.5 * cos(2 * PI * i / x.size); c += w * x[i] * cos(2 * PI * f * i / 16_000); s += w * x[i] * sin(2 * PI * f * i / 16_000) }
        return 10 * log10(c * c + s * s + 1)
    }

    @Test
    fun aSecondIsATenthOfAPhonesSmallestCodec() {
        assertEquals(175, MeshVoice.encode(ByteArray(32_000)).size)
        assertEquals(32_000, MeshVoice.decode(ByteArray(175)).size)
        assertEquals(0, MeshVoice.encode(ByteArray(100)).size)
        assertEquals(0, MeshVoice.decode(ByteArray(3)).size)
    }

    @Test
    fun anyBytesDecode() {
        repeat(20) { seed ->
            val out = MeshVoice.decode(Random(seed).nextBytes(350))
            assertTrue(rms(read(out, 0, out.size / 2)) < 32_768)
        }
        assertTrue(rms(read(MeshVoice.decode(MeshVoice.encode(ByteArray(32_000))), 0, 16_000)) < 5)
    }

    @Test
    fun pitchAndFormantsComeThrough() {
        for (pitch in listOf(110.0, 210.0)) for ((f1, f2) in listOf(300.0 to 2_200.0, 700.0 to 1_200.0)) {
            val out = read(MeshVoice.decode(MeshVoice.encode(vowel(pitch, f1, f2))), 4_800, 6_400)
            // The shortest shift at which the voice looks like itself.
            val alike = (40..260).associateWith { lag -> (0 until 5_000).sumOf { out[it] * out[it + lag] } }
            val heard = 16_000.0 / alike.keys.first { l -> alike[l]!! > 0.85 * alike.values.max() && alike[l]!! >= (alike[l + 1] ?: 0.0) }
            assertTrue("pitch $pitch came out as $heard", abs(heard - pitch) < pitch * 0.06)
            fun near(f: Double) = (1..30).map { it * pitch }.filter { abs(it - f) <= pitch }.maxOf { power(out, it) }
            // The peaks stand out from the valley between, or above them when they're close.
            val valley = if (f2 - f1 > 1_000) (f1 + f2) / 2 else 2_600.0
            assertTrue("$pitch $f1 $f2", near(f1) > near(valley) + 8 && near(f2) > near(valley) + 5)
        }
    }

    @Test
    fun aQuietMicrophoneIsHeardAsWell() {
        val loud = vowel(120.0, 500.0, 1_500.0)
        val quiet = pcm(16_000) { t -> val i = (t * 16_000 + 0.5).toInt() * 2; ((loud[i].toInt() and 0xFF) or (loud[i + 1].toInt() shl 8)) / 10.0 }
        fun level(b: ByteArray) = rms(read(MeshVoice.decode(MeshVoice.encode(b)), 4_800, 6_400))
        assertTrue(level(quiet) > level(loud) / 2.5)
    }

    @Test
    fun aLostSecondChangesNothingAfterIt() {
        val voice = MeshVoice.encode(vowel(150.0, 500.0, 1_800.0))
        val tail = voice.copyOfRange(10 * MeshVoice.FRAME, voice.size)
        val whole = MeshVoice.decode(voice)
        val alone = MeshVoice.decode(tail)
        assertArrayEquals(voice.copyOfRange(70, 77), tail.copyOf(7))
        assertTrue(abs(rms(read(whole, 8_000, 6_000)) / rms(read(alone, 1_600, 6_000)) - 1) < 0.2)
    }
}
