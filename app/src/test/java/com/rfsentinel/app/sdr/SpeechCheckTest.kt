package com.rfsentinel.app.sdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Sent over narrow FM and heard through the sweep's own demodulator: a voice is speech, what else is on the air isn't. */
class SpeechCheckTest {
    private val rate = 2_048_000
    private val offset = 250_000L

    /** [audio] (±1 is 3 kHz of deviation) sent for [seconds] with [noise], as the sweep hears it. */
    private fun hear(seconds: Double, noise: Double = 6.0, on: (Double) -> Boolean = { true }, audio: (Double) -> Double): SpeechCheck {
        lateinit var d: AudioDemod
        var check: SpeechCheck? = null; var open = false
        d = AudioDemod(AudioDemod.Mode.NFM, offset, rate) { pcm, n -> check!!.feed(pcm, n, open) }
        check = SpeechCheck(d.audioRate)
        val r = java.util.Random(7); var phase = 0.0; var s = 0L
        val buf = ByteArray(32_768)
        while (s < seconds * rate) {
            for (i in 0 until buf.size / 2) {
                val level = if (on(s.toDouble() / rate)) 60 else 0
                phase += 2 * PI * (offset + 3_000 * audio(s++.toDouble() / rate)) / rate
                buf[2 * i] = (127.5 + level * cos(phase) + noise * r.nextGaussian()).roundToInt().coerceIn(0, 255).toByte()
                buf[2 * i + 1] = (127.5 + level * sin(phase) + noise * r.nextGaussian()).roundToInt().coerceIn(0, 255).toByte()
            }
            open = d.open
            d.feed(buf, buf.size / 2)
        }
        return check
    }

    /** A made-up voice: syllables of 0.25 s with gaps, the pitch around [hz] falling 15 % in each. */
    private fun voice(hz: Double) = { t: Double ->
        val u = t % 0.4
        if (u > 0.25) 0.0 else {
            val p = 2 * PI * hz * (u - 0.3 * u * u)
            sin(PI * u / 0.25) * (1..12).sumOf { k -> sin(k * p) / (1 + kotlin.math.abs(k * hz - 500) / 250) } * 0.35
        }
    }

    private fun bits(baud: Int) = java.util.Random(3).let { r -> BooleanArray(baud * 5) { r.nextBoolean() } }.let { b -> { t: Double -> b[(t * baud).toInt() % b.size] } }

    @Test fun aLowAndAHighVoiceAreSpeech() {
        for (hz in listOf(110.0, 220.0)) {
            val c = hear(2.0, audio = voice(hz))
            assertTrue("$hz Hz", c.heard); assertFalse(c.nobody)
        }
    }

    @Test fun aNoisyVoiceIsSpeech() = assertTrue(hear(2.0, noise = 60.0, audio = voice(150.0)).heard)

    @Test fun nothingElseIs() {
        val one = bits(1200); val fast = bits(4800)
        val sounds = mapOf<String, (Double) -> Double>(
            "an empty carrier" to { 0.0 },
            "a squelch tone" to { t -> 0.2 * sin(2 * PI * 103.5 * t) },
            "a tone" to { t -> sin(2 * PI * 1000 * t) },
            "hum" to { t -> if (sin(2 * PI * 120 * t) > 0) 0.5 else -0.5 },
            "Morse" to { t -> if ((t * 12).toInt() % 3 == 0) 0.0 else sin(2 * PI * 700 * t) },
            "a pager's data" to { t -> if (one(t)) 0.8 else -0.8 },
            "a data radio" to { t -> if (fast(t)) 0.8 else -0.8 },
        )
        for ((what, audio) in sounds) {
            val c = hear(3.3, audio = audio)
            assertFalse(what, c.heard); assertTrue("$what: ${c.quietS} s", c.nobody)
        }
        assertFalse("a noisy carrier", hear(3.3, noise = 60.0) { 0.0 }.heard)
        for (hz in listOf(103.5, 203.5, 250.3)) assertFalse("a noisy $hz Hz squelch tone", hear(3.3, noise = 75.0) { t -> 0.2 * sin(2 * PI * hz * t) }.heard)
    }

    /** Heard on real channels: a fifth of a second of data every two seconds kept playing for the whole minute. */
    @Test fun burstsOfDataAreLeftInSecondsToo() {
        val data = bits(1200)
        val c = hear(3.3, on = { it % 1.92 < 0.2 }) { t -> if (data(t)) 0.8 else -0.8 }
        assertFalse(c.heard); assertTrue("${c.quietS} s", c.nobody)
    }

    @Test fun aReplyAtTheLastMomentGetsToTalk() {
        val c = SpeechCheck(8_000)
        c.voice()
        c.feed(ShortArray(44_000), 44_000, open = false)
        c.feed(ShortArray(6_000), 6_000); assertFalse("just opened", c.nobody)
        c.feed(ShortArray(3_000), 3_000); assertTrue(c.nobody)
    }

    @Test fun afterSpeechItWaitsLonger() {
        val c = SpeechCheck(8_000)
        c.voice()
        c.feed(ShortArray(40_000), 40_000); assertFalse(c.nobody)
        c.feed(ShortArray(8_000), 8_000); assertTrue(c.nobody)
        c.voice(); assertEquals(0.0, c.quietS, 0.0)
    }
}
