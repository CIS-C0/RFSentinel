package com.rfsentinel.app.sdr

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Raw captures: the moment before the trigger, what is kept, the sidecar, and old recordings. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class IqCaptureTest {
    private val dir = java.nio.file.Files.createTempDirectory("iq").toFile()
    @After fun clean() { dir.deleteRecursively() }

    private val rate = 2_048_000
    /** [count] samples of a carrier [hz] from the tuned centre, from sample [from] on; [amp] 0 is silence. */
    private fun tone(count: Int, from: Int, amp: Double, hz: Double = 512_000.0) = ByteArray(2 * count).also { b ->
        for (i in 0 until count) {
            val w = 2 * PI * hz * (from + i) / rate
            b[2 * i] = (127.5 + amp * cos(w)).roundToInt().toByte(); b[2 * i + 1] = (127.5 + amp * sin(w)).roundToInt().toByte()
        }
    }

    @Test fun aCaptureStartsBeforeItsTrigger() {
        var got: Triple<P25Record.Baseband, Int, Long>? = null
        val tap = IqCapture.Tap(512_000, rate, 256_000, seconds = 0.05, preS = 0.1) { iq, at, t -> got = Triple(iq, at, t) }
        // Reads that don't divide the ring, so it wraps: 0.3 s of silence, then a signal seen 20 ms after it began.
        val n = 10_000; var at = 0
        while (at < 0.3 * rate) { tap.feed(tone(n, at, 0.0), 2 * n); at += n }
        val began = at
        while (at < began + 0.02 * rate) { tap.feed(tone(n, at, 100.0), 2 * n); at += n }
        assertTrue(tap.trigger(now = 10_000))
        assertFalse(tap.trigger())
        while (got == null) { tap.feed(tone(n, at, 100.0), 2 * n); at += n }
        val (iq, trigger, started) = got!!
        assertFalse(tap.recording)
        assertEquals(0.1 * 256_000, trigger.toDouble(), 2.0)
        assertEquals(9_900L, started)
        assertTrue(iq.samples >= trigger + 0.05 * 256_000)
        // In the recording the signal begins where it did on the air, in one piece.
        val f = File(dir, "x.wav").apply { writeBytes(iq.wav()) }
        val c = Replay.read(f)
        assertEquals(256_000, c.rate)
        val power = { k: Int -> c.iq[2 * k] * c.iq[2 * k] + c.iq[2 * k + 1] * c.iq[2 * k + 1] }
        val start = (0 until c.iq.size / 2).first { power(it) > 1e6 }
        assertEquals(trigger - (began + 0.02 * rate - began) / 8.0, start.toDouble(), n / 8.0 + 2)
        assertTrue((start + 2 until c.iq.size / 2).all { power(it) > 1e6 })
        // The carrier sits at 0 Hz: its phase stays put across the join.
        val ph = { k: Int -> kotlin.math.atan2(c.iq[2 * k + 1], c.iq[2 * k]) }
        assertEquals(ph(trigger - 50), ph(trigger + 50), 0.05)
    }

    @Test fun aTapStoppedEarlyKeepsWhatItHas() {
        var got = 0
        val tap = IqCapture.Tap(0, rate, 48_000, seconds = 5.0) { iq, _, _ -> got = iq.samples }
        tap.close(); assertEquals(0, got) // nothing triggered, nothing saved
        tap.feed(ByteArray(8192), 8192); tap.trigger(); tap.close()
        assertEquals(4096 / 42, got)
    }

    @Test fun aBusyChannelDoesNotPushOutRareSignals() {
        val files = LinkedHashMap<String, Long>()
        files["iq_20260101_000000_460000000hz_nxdn.wav"] = 100
        for (k in 10..29) files["iq_20260102_0000${k}_851000000hz_p25.wav"] = 1000
        files["iq_20260101_000001_851000000hz_unknown.wav"] = 100
        val gone = IqCapture.toDrop(files)
        assertEquals((10..23).map { "iq_20260102_0000${it}_851000000hz_p25.wav" }, gone.sorted())
    }

    @Test fun overTheBudgetTheBiggestKindPaysAndOldRecordingsNever() {
        val files = linkedMapOf(
            "iq_20250101_000000_851000000hz.wav" to 5000L, // an older version's: no kind
            "p25_20250101_000000_tg1.wav" to 10L, "raw24_moving_20260101_000000_2440MHz_40MSps_1blocks.iq" to 500L,
            "iq_20260101_000000_433920000hz_burst.wav" to 10L,
            "iq_20260101_000001_851000000hz_p25.wav" to 1000L, "iq_20260101_000002_852000000hz_p25.wav" to 1000L,
            "iq_20260101_000003_852000000hz_p25.wav" to 1000L, "iq_20260101_000003_852000000hz_p25.json" to 1L)
        assertEquals(emptyList<String>(), IqCapture.toDrop(files, budget = 10_000))
        // The channel with two gives its oldest first, though the other's is older.
        assertEquals(listOf("iq_20260101_000002_852000000hz_p25.wav"), IqCapture.toDrop(files, budget = 7_600))
        val all = IqCapture.toDrop(files, budget = 0)
        assertTrue(all.all { "_p25.wav" in it || "_burst.wav" in it })
        assertEquals(3, all.size) // the newest is never the one to go
    }

    private fun shot(time: Long = 1_760_000_000_000L) = IqCapture.Shot(
        P25Record.Baseband(512_000, rate, 256_000).apply { feed(tone(rate / 10, 0, 100.0), rate / 10) }, 433_920_000, time, "burst",
        "a \"burst\"", "3 bursts\nnone decoded", IqCapture.Radio("RTL-SDR", rate, 38.6, -1.5), triggerAt = 77)

    @Test fun theSidecarSaysHowItWasReceivedAndNeverWhere() {
        val f = IqCapture.store(dir, shot())
        val again = IqCapture.store(dir, shot())
        assertTrue(f.name != again.name) // two in one second both stay
        assertEquals(setOf(f.name, again.name, IqCapture.sidecar(f).name, IqCapture.sidecar(again).name), dir.list()!!.toSet())
        val o = org.json.JSONObject(IqCapture.sidecar(f).readText())
        val g = o.getJSONObject("global")
        assertEquals("ci16_le", g.getString("core:datatype")); assertEquals(256_000, g.getInt("core:sample_rate"))
        assertEquals("RTL-SDR", g.getString("core:hw")); assertEquals("a \"burst\"", g.getString("core:description"))
        assertEquals(38.6, g.getDouble("rfs:gain_db"), 0.0); assertEquals(-1.5, g.getDouble("rfs:ppm"), 0.0)
        // 100 of 127.5: about 2 dB under full scale, less what mixing leaves room for.
        assertEquals(-2.1, g.getDouble("rfs:level_median_dbfs"), 1.5)
        val c = o.getJSONArray("captures").getJSONObject(0)
        assertEquals(433_920_000L, c.getLong("core:frequency")); assertEquals("2025-10-09T08:53:20Z", c.getString("core:datetime"))
        val a = o.getJSONArray("annotations").getJSONObject(0)
        assertEquals("burst", a.getString("core:label")); assertEquals(77, a.getInt("core:sample_start"))
        assertEquals("3 bursts\nnone decoded", a.getString("core:comment"))
        val text = o.toString().lowercase()
        for (word in listOf("latitude", "longitude", "geolocation", "\"lat")) assertFalse(word, word in text)
    }

    @Test fun recordingsFromOlderVersionsStillRead() {
        // As 2.59 wrote them: 48 kHz or the sweep's 48 761, no kind in the name, no sidecar.
        val b = P25Record.Baseband(250_000, rate).apply { feed(tone(rate, 0, 60.0, 250_000.0), rate) }
        val f = File(dir, "iq_20260101_000000_851000000hz.wav").apply { writeBytes(b.wav()) }
        val c = Replay.read(f)
        assertEquals(48_761, c.rate); assertEquals(1.0, c.seconds, 0.01)
        assertEquals(48_000.0, Replay.at(c, 48_000).size / 2.0, 10.0)
        val line = Replay.line(f)
        assertTrue(line, line.startsWith("iq_20260101_000000: 1.0 s at 48761") && "nothing decoded" in line)
        assertFalse(line, "851" in line)
    }

    @Test fun aSignalIsKeptAtAWidthThatFitsIt() {
        val psd = FloatArray(1024) { -60f }
        for (k in 640 until 690) psd[k] = -30f // 100 kHz wide, 256 to 356 kHz above the centre
        assertEquals(100_000.0, IqCapture.widthHz(psd, rate, 300_000).toDouble(), 4_000.0)
        assertEquals(250_000.0, IqCapture.rateFor(100_000).toDouble(), 1.0)
        assertEquals(48_000, IqCapture.rateFor(IqCapture.widthHz(psd, rate, -300_000))) // nothing there
    }

    @Test fun capturesAreSpacedOut() {
        assertTrue(IqCapture.due("test", 60_000, now = 1_000_000)); assertFalse(IqCapture.due("test", 60_000, now = 1_059_999))
        assertTrue(IqCapture.due("other", 60_000, now = 1_000_001)); assertTrue(IqCapture.due("test", 60_000, now = 1_060_000))
    }
}
