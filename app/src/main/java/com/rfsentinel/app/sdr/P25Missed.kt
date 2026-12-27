package com.rfsentinel.app.sdr

import com.rfsentinel.app.sdr.P25History.Call

/**
 * Why calls you listen for weren't played, counted since the control channel was found: next to a dedicated scanner
 * the difference is mostly these. Pure (no Android).
 */
class P25Missed {
    private var encrypted = 0
    private var phase2 = 0
    private var busy = 0
    private var awayMs = 0L
    private var since = 0L

    @Synchronized fun start(now: Long) { encrypted = 0; phase2 = 0; busy = 0; awayMs = 0; since = now }

    /** [wanted]: new calls of the talkgroups listened to; [played]: the one played now, if any. */
    @Synchronized fun calls(wanted: List<Call>, played: Call?) {
        for (c in wanted) when {
            c === played -> {}
            c.encrypted -> encrypted++
            c.phase2 -> phase2++
            c.hz != null -> busy++
        }
    }

    /** The one SDR was on a call: calls that started meanwhile aren't even listed. */
    @Synchronized fun away(ms: Long) { awayMs += ms }

    /** Null when nothing was missed. */
    @Synchronized fun line(now: Long): String? {
        val parts = listOfNotNull(
            if (busy > 0) "$busy while another call was on" else null,
            if (phase2 > 0) "$phase2 Phase 2, not supported yet" else null,
            if (encrypted > 0) "$encrypted encrypted" else null)
        val away = if (now > since) (awayMs * 100 / (now - since)).toInt().coerceAtMost(100) else 0
        return listOfNotNull(
            parts.takeIf { it.isNotEmpty() }?.joinToString(" · ", "Not played: "),
            if (away >= 5) "$away % of the time on calls, new ones missed meanwhile: a second SDR avoids that" else null
        ).takeIf { it.isNotEmpty() }?.joinToString("\n")
    }
}
