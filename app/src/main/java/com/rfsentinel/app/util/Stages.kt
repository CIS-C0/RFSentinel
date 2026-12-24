package com.rfsentinel.app.util

/** How long each stage of getting a radio ready took, for its hardware log. */
class Stages(private val who: String, private val log: (String) -> Unit) {
    var name: String? = null; private set
    private var since = 0L
    private var started = 0L

    /** Moves on to [stage] (null: ready). Entering the current stage again changes nothing. */
    fun enter(stage: String?, now: Long = android.os.SystemClock.elapsedRealtime()) {
        if (stage == name) return
        name?.let { log("$who: $it took ${now - since} ms") } ?: run { started = now }
        if (stage == null) log("$who: ready after ${now - started} ms")
        name = stage
        since = now
    }

    /** The attempt ended in the current stage. */
    fun failed(why: String, now: Long = android.os.SystemClock.elapsedRealtime()) {
        name?.let { log("$who: $why while $it, after ${now - since} ms") }
        name = null
    }
}
