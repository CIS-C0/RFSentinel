package com.rfsentinel.app.util

import com.rfsentinel.app.esp.J2735
import com.rfsentinel.app.esp.V2x
import com.rfsentinel.app.sdr.RawSignatures

/**
 * What goes into [HwLogs.preemption]: what was heard, never where (no position or intersection number) or who (no station
 * or vehicle id). The same line at most once a minute, as these messages repeat many times a second.
 */
object PreemptionLog {
    private const val REPEAT_MS = 60_000L
    private val last = HashMap<String, Long>()

    /** The line for a V2X message about a light giving way, or null for any other message. */
    fun line(m: V2x.Message): String? {
        val role = J2735.roleName(m.usRole) ?: "unknown sender"
        return when (m.kind) {
            V2x.Kind.SRM -> "SRM " + (if (m.cancel) "cancelled" else "request for green") + ", $role"
            V2x.Kind.SSM -> "SSM light answering, status ${m.response ?: "unknown"}, $role"
            V2x.Kind.SPAT -> if (m.preempt) "SPaT light preempted" else if (m.priority) "SPaT light giving priority" else null
            else -> null
        }
    }

    fun v2x(m: V2x.Message) { line(m)?.let { note("V2X $it") } }

    fun raw(f: RawSignatures.Found) {
        if (f.kind == RawSignatures.Kind.HOPPER)
            note("Slow hopper, possible priority radio, near ${f.centerHz / 1_000_000} MHz" + if (f.source.isEmpty()) "" else " (${f.source})")
    }

    @Synchronized
    internal fun note(line: String, now: Long = System.nanoTime() / 1_000_000, to: (String) -> Unit = HwLogs.preemption::log) {
        last[line]?.let { if (now - it < REPEAT_MS) return }
        if (last.size > 200) last.clear()
        last[line] = now
        to(line)
    }
}
