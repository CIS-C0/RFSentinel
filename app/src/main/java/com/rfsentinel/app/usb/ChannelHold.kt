package com.rfsentinel.app.usb

import com.rfsentinel.app.detect.Direction

/**
 * One adapter's way round its channels: which one comes next, and the two things that hold a channel instead, the
 * antenna check ([AntennaCheck]) and lock-on ([LockOn]). Every driver asks it on each tick ([turn]), so they all lock
 * on the same way. Used on the driver's receive thread only.
 *
 * Locked on, the adapter stays on the police signal's channel for [LockOn.HOLD_MS], looks at [LockOn.LOOK_SLOTS] other
 * channels, and comes back; the plan goes on from where it was, so nothing is left out. With several adapters one holds
 * and the others keep scanning.
 */
internal class ChannelHold(private val frames: MonitorFrames, private val can: () -> IntArray) {
    /** The plan the index [turn] returned belongs to: the one passed in, renewed when its round was over. */
    var plan = IntArray(0); private set
    /** The channel lock-on holds, 0 when hopping as usual. */
    var held = 0; private set
    /** Looks left before going back to [held]; 0 while on it. */
    private var look = 0
    /** Where the plan is, while [held]. */
    private var from = 0

    /**
     * The index (in [plan]) to tune now, or -1 to stay where it is. [hop] and [at]: the driver's plan and where it is in
     * it; [onFor]: ms since it got there; [round]: makes the plan of the next round.
     */
    fun turn(hop: IntArray, at: Int, onFor: Long, dwellMs: Long, now: Long, round: () -> IntArray): Int {
        plan = hop
        val check = AntennaCheck.lockIndex(hop)
        if (check >= 0) {
            if (held != 0) { held = 0; look = 0; from = at }
            if (check != at) return check
            AntennaCheck.holding = hop[check]
            return -1
        }
        val want = LockOn.holdFor(this, { it in hop }, { c -> can().any { it == c } && UsbWifi.inBand(c > 14) }, now)
        if (want != held) {
            val was = held
            held = want
            if (want != 0) {
                if (was == 0) from = at
                look = 0
                LockOn.share = LockOn.HOLD_MS.toDouble() / (LockOn.HOLD_MS + LockOn.LOOK_SLOTS * dwellMs)
                return back(now)
            }
            // Let go: on with the plan. What the other channels have isn't gone because they were hardly listened to.
            frames.uneven(until = now + 2 * hop.size * dwellMs)
            return next(round, dwellMs, now)
        }
        if (held == 0) {
            if (onFor <= dwellMs) return -1
            from = at
            return next(round, dwellMs, now)
        }
        if (look == 0) {
            if (onFor <= LockOn.HOLD_MS) return -1
            look = LockOn.LOOK_SLOTS
            return next(round, dwellMs, now)
        }
        if (onFor <= dwellMs) return -1
        return if (--look == 0) back(now) else next(round, dwellMs, now)
    }

    /** To the held channel; the plan may not have it (this round's radar channels are others). */
    private fun back(now: Long): Int {
        if (held !in plan) plan += held
        frames.uneven(until = now + HELD_MS)
        frames.visit(held, now)
        return plan.indexOf(held)
    }

    /** The plan's next channel, past the held one. */
    private fun next(round: () -> IntArray, dwellMs: Long, now: Long): Int {
        for (skip in 0..plan.size) {
            if (++from >= plan.size) {
                plan = round(); from = 0
                Direction.listening = (1_000.0 / (plan.size * dwellMs)).coerceIn(0.1, 0.4)
                // Some channels come round far less often than the ones in front.
                if (UsbWifi.band == com.rfsentinel.app.util.Prefs.WifiBand.POLICE) frames.uneven(until = now + MonitorFrames.PRUNE_MS)
            }
            if (plan[from] != held) break
        }
        frames.visit(plan[from], now)
        return from
    }

    private companion object {
        /** Renewed each time the adapter is back on the held channel, every 2 s or so. */
        const val HELD_MS = 10_000L
    }
}
