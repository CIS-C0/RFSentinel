package com.rfsentinel.app.usb

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbRequest
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException

/**
 * Control-transfer health of the running USB WiFi adapter. One failed transfer in thousands is normal on a phone's
 * USB port; a register read that fails comes back as 0, and a read-modify-write would then write 0 over the rest of
 * that register. So [ctl3] tries each transfer up to 3 times, and [gone] says when the adapter stopped answering
 * altogether (unplugged, or its USB link died), so the driver stops instead of hammering it.
 */
internal object UsbCtl {
    /** Failed transfers in a row (each already tried 3 times), per driver thread: adapters run side by side. */
    private val runs = ThreadLocal.withInitial { IntArray(1) }
    var run: Int
        get() = runs.get()[0]
        set(v) { runs.get()[0] = v }
    val gone get() = run >= GONE_AFTER
    fun reset() { run = 0 }
    private const val GONE_AFTER = 25
}

/** [UsbDeviceConnection.controlTransfer], tried up to 3 times; counts towards [UsbCtl.gone]. */
internal fun UsbDeviceConnection.ctl3(type: Int, request: Int, value: Int, index: Int, data: ByteArray?, length: Int, timeout: Int): Int {
    var r = -1
    for (attempt in 0 until 3) {
        r = controlTransfer(type, request, value, index, data, length, timeout)
        if (r >= 0) { UsbCtl.run = 0; return r }
        if (UsbCtl.gone) break // already given up on: no more waiting on a dead adapter
        if (attempt < 2) try { Thread.sleep(2) } catch (_: InterruptedException) {}
    }
    UsbCtl.run++
    return r
}

/**
 * Bulk-IN receive loop for monitor drivers: keeps [count] transfers of
 * [size] bytes in flight (async [UsbRequest]), or falls back to synchronous transfers
 * where the platform can't queue them. [onData] gets each completed transfer; [onTick]
 * runs at least every [waitMs] (channel hops, reports) until [stopped] says so. [onDeaf] gets the silence in ms
 * after [DEAF_MS] with no data at all, then again after each further [DEAF_MS] (the driver brings its radio back).
 * Returns the bytes received.
 */
internal object BulkRx {

    fun run(tag: String, conn: UsbDeviceConnection, ep: UsbEndpoint, count: Int, size: Int,
            stopped: () -> Boolean, onData: (ByteArray, Int) -> Unit, syncTimeoutMs: Int = 200,
            onDeaf: ((Long) -> Unit)? = null, waitMs: () -> Long = { 100L }, onTick: (Long) -> Unit): Long {
        // Android 7: no requestWait timeout or ByteBuffer queue - synchronous transfers.
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) return runSync(tag, conn, ep, size, stopped, onData, onTick, syncTimeoutMs, onDeaf)
        val buffers = Array(count) { ByteBuffer.allocateDirect(size) }
        val reqs = ArrayList<UsbRequest>(count)
        var async = true
        for (i in 0 until count) {
            val r = UsbRequest()
            if (!r.initialize(conn, ep)) { runCatching { r.close() }; async = false; break }
            r.clientData = i
            if (!r.queue(buffers[i])) { runCatching { r.close() }; async = false; break }
            reqs.add(r)
        }
        if (!async) {
            UsbWifi.log("$tag: async RX unavailable (${reqs.size}/$count) - synchronous RX")
            reqs.forEach { runCatching { it.cancel() }; runCatching { it.close() } }
            return runSync(tag, conn, ep, size, stopped, onData, onTick, syncTimeoutMs, onDeaf)
        }
        UsbWifi.log("$tag: async RX live - $count buffers in flight")
        val scratch = ByteArray(size)
        val guard = EmptyGuard(tag)
        val deaf = DeafCheck(onDeaf)
        var total = 0L
        /** Buffers whose request could not be replaced yet: each one lost would cut the receive rate for good. */
        val dead = HashSet<Int>()
        fun replace(idx: Int): Boolean {
            val nr = UsbRequest()
            val queued = runCatching {
                if (!nr.initialize(conn, ep)) return@runCatching false
                nr.clientData = idx
                buffers[idx].clear()
                nr.queue(buffers[idx])
            }.getOrDefault(false)
            if (queued) reqs[idx] = nr else runCatching { nr.close() }
            return queued
        }
        try {
            while (!stopped()) {
                dead.removeAll { replace(it) }
                val req = waitRequest(conn, waitMs())
                if (req != null) {
                    val idx = req.clientData as? Int ?: -1
                    if (idx in reqs.indices && reqs[idx] === req) {
                        val b = buffers[idx]
                        val n = b.position()
                        if (n in 1..size) { b.rewind(); b.get(scratch, 0, n) }
                        b.clear()
                        if (!runCatching { req.queue(b) }.getOrDefault(false)) {
                            runCatching { req.close() }
                            if (!replace(idx)) dead += idx
                        }
                        if (n in 1..size) { total += n; guard.data(); deaf.data(); runCatching { onData(scratch, n) } } else guard.empty()
                    }
                }
                val now = System.currentTimeMillis()
                onTick(now); deaf.tick(now)
            }
        } finally {
            reap(tag, conn, reqs)
        }
        return total
    }

    /**
     * Cancels [reqs] and collects each one back from the kernel before closing it. A cancelled transfer still comes
     * back through [UsbDeviceConnection.requestWait]: closed first, the next loop on the same connection (a driver
     * restarting its radio) gets a freed request back and the app dies in native code (SIGSEGV in usb_request_wait).
     */
    /**
     * [UsbDeviceConnection.requestWait] that always takes its time. On an adapter that dropped off USB, Android's
     * returns null at once and throws no TimeoutException (its poll says "hung up", and only a passed deadline throws):
     * a loop counting timeouts then never ends. Seen when the car's power went: [reap] spun for 4 s once and ~29 min
     * another time, until something else on the thread happened to change errno, and the adapter couldn't start again.
     */
    @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.O)
    private fun waitRequest(conn: UsbDeviceConnection, ms: Long): UsbRequest? {
        val t0 = System.nanoTime()
        val r = try { conn.requestWait(ms) } catch (_: TimeoutException) { return null }
        // Null in under half the wait: nothing to wait on. Sleep the rest, so no caller spins on a dead adapter.
        if (r == null && System.nanoTime() - t0 < ms * 500_000L) try { Thread.sleep(ms / 2) } catch (_: InterruptedException) {}
        return r
    }

    @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.O)
    private fun reap(tag: String, conn: UsbDeviceConnection, reqs: List<UsbRequest>) {
        reqs.forEach { runCatching { it.cancel() } }
        val left = HashSet<UsbRequest>(reqs)
        var waits = 0
        while (left.isNotEmpty() && waits < 20) {
            val r = try { waitRequest(conn, 50L) } catch (_: Exception) { break }
            if (r != null) left.remove(r) else waits++
        }
        if (left.isNotEmpty()) UsbWifi.log("$tag: ${left.size} of ${reqs.size} USB transfers didn't come back after cancelling")
        reqs.forEach { runCatching { it.close() } }
    }

    private fun runSync(tag: String, conn: UsbDeviceConnection, ep: UsbEndpoint, size: Int, stopped: () -> Boolean,
                        onData: (ByteArray, Int) -> Unit, onTick: (Long) -> Unit, timeoutMs: Int, onDeaf: ((Long) -> Unit)?): Long {
        val buf = ByteArray(size)
        val guard = EmptyGuard(tag)
        val deaf = DeafCheck(onDeaf)
        var total = 0L
        while (!stopped()) {
            val began = System.currentTimeMillis()
            val n = conn.bulkTransfer(ep, buf, size, timeoutMs)
            if (n > 0) { total += n; guard.data(); deaf.data(); runCatching { onData(buf, n) } }
            else if (System.currentTimeMillis() - began < timeoutMs / 2) guard.empty() // a quiet channel takes the whole timeout
            val now = System.currentTimeMillis()
            onTick(now); deaf.tick(now)
        }
        return total
    }

    /** No data at all for [DEAF_MS]: tells [onDeaf] how long, then counts again. Used from the RX thread only. */
    private class DeafCheck(private val onDeaf: ((Long) -> Unit)?) {
        private var lastData = System.currentTimeMillis()
        fun data() { lastData = System.currentTimeMillis() }
        fun tick(now: Long) {
            if (onDeaf == null || now - lastData <= DEAF_MS) return
            runCatching { onDeaf?.invoke(now - lastData) }
            lastData = System.currentTimeMillis() // after the driver's recovery, which can take a second
        }
    }

    /** Silence after which a driver's radio counts as deaf: even a quiet channel hop round hears something in 15 s. */
    const val DEAF_MS = 15_000L

    /**
     * Guards an async receive loop against a burst of empty completions (after Wardrive Go): with
     * a loose connector or a stalled endpoint every queued transfer can come straight back empty,
     * and the loop then spins flat out. After [BURST] in a row it logs once and pauses briefly
     * before each next one until data flows again; the drivers' own watchdogs restart the radio.
     * Used from the RX thread only.
     */
    class EmptyGuard(private val tag: String) {
        private var run = 0
        private var logged = 0

        fun data() {
            if (run >= BURST && logged <= MAX_LOGS) UsbWifi.log("$tag: data flowing again after $run empty USB transfers")
            run = 0
        }

        fun empty() {
            if (++run == BURST && ++logged <= MAX_LOGS)
                UsbWifi.log("$tag: $BURST empty USB transfers in a row (loose connection or stalled endpoint?) - backing off")
            if (run >= BURST) try { Thread.sleep(PAUSE_MS) } catch (_: InterruptedException) {}
        }

        companion object {
            const val BURST = 500
            private const val PAUSE_MS = 20L
            private const val MAX_LOGS = 5
        }
    }

    /**
     * Receive counters for the driver log, so a tester's exported log shows what arrived,
     * what was thrown away and the signal range. Only descriptor bytes are ever logged,
     * never a frame's contents (addresses, network names). Used from the RX thread only.
     */
    class Stats(private val tag: String) {
        private val started = System.currentTimeMillis()
        private var lastLog = started
        var transfers = 0L; private set
        private var bytes = 0L; private var frames = 0L; private var noSignal = 0L
        var badChecksum = 0L
        var malformed = 0L
        private var minRssi = Int.MAX_VALUE; private var maxRssi = Int.MIN_VALUE
        private var samples = 0
        private var warnedSilent = false

        fun transfer(n: Int) { transfers++; bytes += n }

        fun frame(rssi: Int?) {
            frames++
            if (rssi == null) noSignal++ else { if (rssi < minRssi) minRssi = rssi; if (rssi > maxRssi) maxRssi = rssi }
        }

        /** The first few transfers' descriptor bytes, to check the parsing from a log. */
        fun sample(what: String, b: ByteArray, from: Int, len: Int) {
            if (samples >= 3 || from < 0) return
            samples++
            UsbWifi.log("$tag: RX sample $samples, $what: " +
                (from until minOf(from + len, b.size)).joinToString(" ") { "%02x".format(b[it]) })
        }

        /** Every 5 s for the first minute, then every 30 s. */
        fun maybeLog(now: Long, extra: () -> String) {
            if (now - lastLog < if (now - started < 60_000) 5_000 else 30_000) return
            lastLog = now
            if (transfers == 0L && !warnedSilent && now - started > 10_000) {
                warnedSilent = true
                UsbWifi.log("$tag: nothing received from the adapter in 10 s (radio or USB receive not running)")
            }
            val signal = if (maxRssi >= minRssi) "signal $minRssi..$maxRssi dBm" else "no signal readings"
            UsbWifi.log("$tag: RX $transfers transfers, ${bytes / 1024} KB: $frames frames ($noSignal without signal), " +
                "$badChecksum bad checksum, $malformed malformed, $signal | ${extra()}")
            minRssi = Int.MAX_VALUE; maxRssi = Int.MIN_VALUE
        }
    }

    /**
     * Claims [intf], asking again for ~3 s (right after plug-in the system can still hold the
     * adapter, and without the interface every transfer fails), then clears any stall left on its
     * bulk endpoints by an earlier session. Linux resets the whole device instead, which apps can't.
     */
    fun claim(tag: String, conn: UsbDeviceConnection, intf: android.hardware.usb.UsbInterface,
              log: (String) -> Unit = UsbWifi::log, stopped: () -> Boolean = { false }): Boolean {
        var ok = conn.claimInterface(intf, true)
        var waits = 0
        while (!ok && waits < 10 && !stopped()) {
            try { Thread.sleep(300) } catch (_: InterruptedException) {}
            waits++; ok = conn.claimInterface(intf, true)
        }
        if (!ok) log("$tag: couldn't claim the USB interface after ${waits * 300} ms (continuing)")
        else if (waits > 0) log("$tag: USB interface claimed after ${waits * 300} ms")
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == android.hardware.usb.UsbConstants.USB_ENDPOINT_XFER_BULK)
                conn.controlTransfer(0x02, 0x01, 0, ep.address, null, 0, 1000) // CLEAR_FEATURE(ENDPOINT_HALT)
        }
        return ok
    }

    /** The WiFi interface: on a WiFi + Bluetooth chip it isn't the first one (Linux binds to class ff/ff/ff). */
    fun wifiInterface(d: android.hardware.usb.UsbDevice): android.hardware.usb.UsbInterface =
        (0 until d.interfaceCount).map { d.getInterface(it) }
            .firstOrNull { it.interfaceClass == android.hardware.usb.UsbConstants.USB_CLASS_VENDOR_SPEC } ?: d.getInterface(0)

    /** The bulk-IN endpoint at [address], or the first bulk-IN endpoint if unspecified or absent. */
    fun inEndpoint(intf: android.hardware.usb.UsbInterface, address: Int = -1): UsbEndpoint? {
        var first: UsbEndpoint? = null
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type != android.hardware.usb.UsbConstants.USB_ENDPOINT_XFER_BULK ||
                ep.direction != android.hardware.usb.UsbConstants.USB_DIR_IN) continue
            if (ep.address == address) return ep
            if (first == null) first = ep
        }
        return first
    }
}
