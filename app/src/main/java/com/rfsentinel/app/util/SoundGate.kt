package com.rfsentinel.app.util

/**
 * One alert sound (or vibration) at a time (pure; unit-tested). Ranks are [VoiceQueue] priorities: a more urgent
 * one goes at once, one no more urgent than what is still sounding is folded into it.
 */
class SoundGate {
    private var until = 0L
    private var rank = 0

    /**
     * How long the one sounding still has, when [rank] doesn't outrank it; else 0: play it.
     * [sameAgain]: one of the same level plays too, starting the sound over.
     */
    @Synchronized
    fun foldedFor(rank: Int, now: Long, sameAgain: Boolean = false): Long =
        if (rank < this.rank || (rank == this.rank && !sameAgain)) left(now) else 0

    @Synchronized
    fun sounds(rank: Int, now: Long, ms: Int) { this.rank = rank; until = now + ms }

    @Synchronized
    fun left(now: Long): Long = (until - now).coerceAtLeast(0)

    @Synchronized
    fun clear() { until = 0L }
}
