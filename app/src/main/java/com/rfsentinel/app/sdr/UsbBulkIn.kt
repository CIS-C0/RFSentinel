package com.rfsentinel.app.sdr

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint

/** An SDR's sample endpoint, for [RtlSdr] and [HackRf]: plain reads that clear a stall, and a queue of them. [onLost]: it stayed dead. */
internal class UsbBulkIn(private val conn: UsbDeviceConnection, private val ep: UsbEndpoint, private val label: String,
                         private val log: (String) -> Unit, private val onLost: () -> Unit) {

    /** Bytes read, or a negative value on error. */
    fun read(buf: ByteArray, len: Int): Int {
        val t0 = System.nanoTime()
        val n = conn.bulkTransfer(ep, buf, len, 1000)
        if (n > 0) {
            // Whether clearing the endpoint worked: the log only said that reads failed.
            if (fastFails > 0) log("$label: samples back after $fastFails failed reads")
            fastFails = 0; return n
        }
        // A quiet stream takes the whole timeout; a read that fails at once is a stalled endpoint or a lost
        // interface. Clear the stall and pause instead of spinning, and give the dongle up after ~10 s of it
        // (SdrRadio then opens it again from scratch).
        if (n < 0 && System.nanoTime() - t0 < 50_000_000L) {
            fastFails++
            if (fastFails == 1) log("$label: sample reads fail at once - clearing the endpoint")
            if (fastFails % 8 == 1) clearHalt()
            if (fastFails == FAST_FAILS_LOST) { log("$label: no samples after $fastFails failed reads - starting over"); onLost() }
            try { Thread.sleep(50) } catch (_: InterruptedException) {}
        }
        return n
    }

    /** [count] reads of [size] bytes queued at once; null when this phone or endpoint can't. */
    fun openStream(size: Int, count: Int): SdrDevice.Stream? =
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O || notReturned) null
        else runCatching { Queued(size, count) }.onFailure { log("$label: queued reads unavailable - ${it.message}") }.getOrNull()

    /** A closed queue left transfers in the kernel: one coming back to a new queue, freed, would crash in native code. */
    @Volatile private var notReturned = false

    @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.O)
    private inner class Queued(size: Int, private val count: Int) : SdrDevice.Stream {
        private val bufs = Array(count) { java.nio.ByteBuffer.allocateDirect(size) }
        private val reqs = ArrayList<android.hardware.usb.UsbRequest>()
        private val done = BooleanArray(count)
        private var next = 0

        init {
            for (i in 0 until count) {
                val r = android.hardware.usb.UsbRequest()
                if (!r.initialize(conn, ep)) { r.close(); close(); error("request $i not set up") }
                r.clientData = i; reqs += r
                if (!r.queue(bufs[i])) { close(); error("request $i not queued") }
            }
        }

        /** The next transfer's bytes, in order: its count, 0 when nothing came within a second, -1 when the stream broke. */
        override fun read(buf: ByteArray): Int {
            while (!done[next]) {
                val t0 = System.nanoTime()
                val r = try { conn.requestWait(1000) } catch (_: java.util.concurrent.TimeoutException) { return 0 }
                // Null at once: nothing left to wait on (unplugged); the caller falls back to plain reads.
                if (r == null) return if (System.nanoTime() - t0 < 500_000_000L) -1 else 0
                (r.clientData as? Int)?.takeIf { it in done.indices && reqs[it] === r }?.let { done[it] = true }
            }
            val b = bufs[next]
            val n = minOf(b.position(), buf.size)
            b.rewind(); b.get(buf, 0, n); b.clear()
            done[next] = false
            val requeued = runCatching { reqs[next].queue(b) }.getOrDefault(false)
            next = (next + 1) % count
            return if (requeued) n else -1
        }

        /** Cancels the transfers and collects each back before closing it (a freed request coming back crashes in native code). */
        override fun close() {
            reqs.forEach { runCatching { it.cancel() } }
            val left = HashSet(reqs)
            var waits = 0
            while (left.isNotEmpty() && waits < 20) {
                val t0 = System.nanoTime()
                val r = try { conn.requestWait(50) } catch (_: Exception) { null }
                if (r != null) { left.remove(r); continue }
                waits++
                // On a dongle that dropped off it returns at once: give the kernel the time all the same.
                if (System.nanoTime() - t0 < 25_000_000L) try { Thread.sleep(25) } catch (_: InterruptedException) {}
            }
            if (left.isNotEmpty()) { notReturned = true; log("$label: ${left.size} of ${reqs.size} queued reads didn't come back after cancelling") }
            reqs.forEach { runCatching { it.close() } }
            reqs.clear()
        }
    }

    /** Sample reads that failed at once, in a row. */
    private var fastFails = 0
    /** CLEAR_FEATURE(ENDPOINT_HALT) on the sample endpoint. */
    fun clearHalt() { conn.controlTransfer(0x02, 0x01, 0, ep.address, null, 0, 300) }

    private companion object {
        const val FAST_FAILS_LOST = 200
    }
}
