package com.rfsentinel.app.sdr

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Keeps a read waiting on the dongle while the caller decodes the last one. The RTL-SDR's own buffer is small: with read,
 * decode, read, it overflows during each decode and samples go missing (a tester's log showed 85% arriving), which breaks
 * every POCSAG codeword that spans a gap. Where the device can ([SdrDevice.openStream]) several reads are queued at
 * once, as even one read at a time still lost samples between reads. A queue that broke is tried again once plain reads work
 * ([QUEUE_AGAIN]). [read] returns what the reads returned, in order.
 * On [close] the log says how many of the samples due arrived.
 */
class ReadAhead(private val sdr: SdrDevice, size: Int, slots: Int = 8) : AutoCloseable {
    private class Chunk(val buf: ByteArray) { var n = 0 }
    private val free = ArrayBlockingQueue<Chunk>(slots)
    private val full = ArrayBlockingQueue<Chunk>(slots)
    @Volatile private var running = true
    private val thread: Thread
    private val started = System.nanoTime()
    @Volatile private var bytes = 0L
    @Volatile private var queued = false

    init {
        repeat(slots) { free.add(Chunk(ByteArray(size))) }
        thread = Thread({
            var stream: SdrDevice.Stream? = null
            // Good plain reads in a row since the queue broke, and how many before it's tried again (0: there never was one).
            var good = 0; var again = 0
            try {
                stream = sdr.openStream(size)
                queued = stream != null
                if (queued) again = QUEUE_AGAIN
                while (running) {
                    val c = free.take()
                    c.n = stream?.read(c.buf) ?: sdr.read(c.buf)
                    if (c.n < 0 && stream != null) {
                        // A broken stream: plain reads from here, which clear a stalled endpoint and notice an unplug.
                        log("${sdr.label}: queued reads failed - one read at a time from now")
                        runCatching { stream.close() }; stream = null; queued = false; good = 0
                        c.n = sdr.read(c.buf)
                    }
                    // A passing fault doesn't leave the rest of a long listen losing samples between plain reads.
                    if (stream == null && again > 0) {
                        good = if (c.n > 0) good + 1 else 0
                        if (good >= again) {
                            good = 0; again *= 2 // one that keeps breaking: less and less often
                            stream = sdr.openStream(size)
                            queued = stream != null
                            if (queued) log("${sdr.label}: queued reads again")
                        }
                    }
                    if (c.n > 0) bytes += c.n
                    full.put(c)
                }
            } catch (_: InterruptedException) {
            } finally { runCatching { stream?.close() } }
        }, "sdr-read-ahead").apply { isDaemon = true; start() }
    }

    /** The next read's bytes, copied into [into]: its byte count, or 0 when nothing came for 2 s. */
    fun read(into: ByteArray): Int {
        val c = full.poll(2, TimeUnit.SECONDS) ?: return 0
        val n = c.n
        if (n > 0) System.arraycopy(c.buf, 0, into, 0, n)
        free.put(c)
        return n
    }

    /** Waits for the read in flight (up to its USB timeout), so the caller can retune safely. */
    override fun close() {
        running = false
        thread.interrupt()
        thread.join(2_000)
        val s = (System.nanoTime() - started) / 1e9
        if (s >= 5 && sdr.sampleRate > 0) log("${sdr.label}: %.0f s streamed, %.1f%% of the samples due arrived (%s)".format(
            java.util.Locale.US, s, 100.0 * arrived(bytes, s, sdr.sampleRate), if (queued) "queued reads" else "one read at a time"))
    }

    private fun log(line: String) = runCatching { com.rfsentinel.app.util.HwLogs.sdr.log(line) }

    companion object {
        /** Good plain reads in a row before the queue is tried again: 0.4 to 3 s of samples. */
        internal const val QUEUE_AGAIN = 100
        /** Share of the samples due in [seconds] at [rate] that [bytes] (2 a sample) hold. */
        internal fun arrived(bytes: Long, seconds: Double, rate: Int) = bytes / 2.0 / (seconds * rate)
    }
}
