package com.rfsentinel.app.usb

/**
 * What a driver does when nothing at all arrives any more ([BulkRx.run]'s onDeaf), as the RTL8821AU's own watchdog:
 * log the receive registers, bring the radio up again, [MAX] times at most, then ask for a real replug ([note]).
 * Used from the RX thread only.
 */
internal class Revival(private val tag: String, private val log: (String) -> Unit = UsbWifi::log) {
    private var tries = 0

    /** Something arrived. */
    fun data() {
        if (tries == 0) return
        log("$tag: receiving again after $tries restart${if (tries == 1) "" else "s"}")
        tries = 0
    }

    /** Silent for [ms]: [registers] for the log, then [restart], which says whether the radio came up. */
    fun deaf(ms: Long, registers: () -> String, restart: () -> Boolean) {
        if (++tries > MAX + 1) return // already said so
        val regs = runCatching(registers).getOrDefault("registers unreadable")
        if (tries > MAX) { log("$tag: still nothing received after $MAX restarts ($regs) - asking for a replug"); return }
        log("$tag: nothing received for ${ms / 1000} s ($regs) - bringing the radio up again ($tries of $MAX)")
        val r = runCatching(restart)
        if (r.getOrDefault(false) == false) log("$tag: restart failed" + (r.exceptionOrNull()?.let { " - ${UsbWifi.describe(it)}" } ?: ""))
    }

    /** Goes after the live status line. */
    val note get() = if (tries > MAX) DEAF_NOTE else ""

    companion object {
        const val MAX = 2
        const val DEAF_NOTE = " · nothing heard: if WiFi networks are around, unplug the adapter for 5 s and plug it back in"
    }
}
