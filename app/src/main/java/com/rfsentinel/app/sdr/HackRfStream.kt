package com.rfsentinel.app.sdr

/**
 * Switches the HackRF's receiver on and off, and waits until its firmware has really done it. A mode request returns at once, while the
 * firmware sets its clock chip in the background; a sample rate sent meanwhile lands in the middle of that and leaves the
 * sample clock wrong until it is unplugged (greatscottgadgets/hackrf#1824). So settings that reach the clock go in with the receiver
 * off ([whileOff]), and nothing else is sent before it runs again.
 */
internal class HackRfMode(private val send: (Boolean) -> Unit, private val state: () -> State?, private val pause: (Long) -> Unit,
                          private val log: (String) -> Unit) {

    /** The firmware's sample loop: [mode] 0 idle, 2 receiving; [count] the bytes received since it started. */
    class State(val mode: Long, val count: Long)

    private var on = false
    private var logged = false

    @Synchronized fun stop() { send(false); on = false; settle("stopped") { it.mode == IDLE } }
    @Synchronized fun start() { send(true); on = true; settle("started") { it.mode == RECEIVING && it.count > 0 } }

    @Synchronized fun whileOff(settings: () -> Unit) {
        val was = on
        if (was) stop()
        try { settings() } finally { if (was) start() }
    }

    private fun settle(what: String, done: (State) -> Boolean) {
        repeat(WAITS) {
            // Firmware without this report: long enough for a PortaPack's clock to be looked for too.
            val s = state() ?: return pause(BLIND_MS)
            if (done(s)) return
            pause(1)
        }
        if (!logged) { logged = true; log("HackRF: its receiver hasn't $what after $WAITS checks") }
    }

    private companion object {
        const val IDLE = 0L
        const val RECEIVING = 2L
        const val WAITS = 200
        const val BLIND_MS = 30L
    }
}

/**
 * Whether samples come at all, and no faster than the rate asked for: more than that can only be a wrong sample clock, with every
 * frequency and symbol wrong too. Slower isn't judged: the app reads with pauses. [due] raw bytes a second, [held] bytes in queued reads.
 */
internal class HackRfPulse(private val due: () -> Int, private val held: () -> Int) {
    enum class Fault { SILENT, DEAD, FAST }

    private var quietFrom: Long? = null
    private var nudged = false
    private var from = 0L
    private var last: Long? = null
    private var got = 0L

    /** A stretch of reads starts over (a new rate, a restart); silence is still counted. */
    @Synchronized fun restart() { last = null }

    /** Bytes against those due in this stretch of reads, for the log. */
    @Synchronized fun percent(): Int = ((last ?: from) - from).let { if (it <= 0) 0 else (100.0 * got / (due() * it / 1e9)).toInt() }

    /** After a read of [n] bytes (0 or less: none came) at [now], in nanoseconds. */
    @Synchronized fun read(n: Int, now: Long): Fault? {
        if (n <= 0) {
            last = null
            val quiet = now - (quietFrom ?: now.also { quietFrom = it })
            return when {
                quiet >= DEAD_NS -> Fault.DEAD
                quiet >= SILENT_NS && !nudged -> { nudged = true; Fault.SILENT }
                else -> null
            }
        }
        quietFrom = null; nudged = false
        val before = last
        last = now
        if (before == null || now - before > GAP_NS) { from = now; got = 0; return null }
        got += n
        val s = (now - from) / 1e9
        return if (s >= 0.5 && got > due() * s * 1.3 + held() + BUFFER) Fault.FAST.also { last = null } else null
    }

    private companion object {
        const val SILENT_NS = 3_000_000_000L
        const val DEAD_NS = 10_000_000_000L
        const val GAP_NS = 300_000_000L
        /** What the HackRF itself holds, twice over. */
        const val BUFFER = 65_536
    }
}
