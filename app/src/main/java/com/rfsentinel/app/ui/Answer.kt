package com.rfsentinel.app.ui

import com.rfsentinel.app.detect.Tier

/**
 * The top of the main screen (and the car, the notification): what the scan can honestly say right now, in one line and
 * one quieter line under it. A quiet scan says what was checked, never that you're safe: gear that sends nothing can't be
 * heard. A scan that can't hear says so instead of "nothing flagged".
 */
object Answer {
    /** DEAF: something the user can turn on stops the scan from hearing; the line is a warning and its tap fixes it. */
    enum class State { STARTING, QUIET, DEAF }

    data class Line(val state: State, val title: String, val detail: String)

    const val QUIET = "Nothing flagged in range"
    const val NOT_LISTENING = "This phone hears no Bluetooth or WiFi"
    const val LOCATION_OFF = "Can't listen: location is off"
    /** The first results take this long: before, "nothing" would only mean "not yet". */
    const val STARTING_MS = 12_000L

    /** The line while nothing is flagged. [listeningMs]: since the scan started; [checked]: devices heard since then; [wifiOn]: this phone's own WiFi scan. */
    fun quiet(listeningMs: Long, checked: Int, locationOn: Boolean, bluetoothOn: Boolean, wifiOn: Boolean = true): Line = when {
        !locationOn -> Line(State.DEAF, LOCATION_OFF, "Android needs it to hear anything. Tap to turn it on.")
        !bluetoothOn && !wifiOn -> Line(State.DEAF, NOT_LISTENING, "Bluetooth is off, and this phone's WiFi scanning is off in RF Sentinel. Tap to turn Bluetooth on.")
        !bluetoothOn -> Line(State.DEAF, "Only hearing WiFi: Bluetooth is off", "Body cameras and trackers mostly use Bluetooth. Tap to turn it on.")
        listeningMs < STARTING_MS -> Line(State.STARTING, "Listening…", "The first results take a few seconds")
        checked == 0 -> Line(State.STARTING, "Listening, nothing heard yet", "Normal far from homes and people")
        else -> Line(State.QUIET, QUIET, "Listening ${time(listeningMs)} · $checked ${if (checked == 1) "device" else "devices"} checked")
    }

    fun time(ms: Long): String {
        val min = ms / 60_000
        return when {
            min < 1 -> "under 1 min"
            min < 60 -> "$min min"
            else -> "${min / 60} h ${min % 60} min"
        }
    }

    /** What a tap on the quiet line explains: what "nothing flagged" covers, and what it can't. */
    fun explain(line: Line): String =
        line.detail + ".\n\n" +
            "None of them matches your watchlists or the equipment you chose to look for. Everything heard is in the list: " +
            "mostly neighbours' WiFi, phones, headphones and home cameras.\n\n" +
            "It can't tell you nobody is there. Many officers and cars send nothing over Bluetooth or WiFi, and gear too far away isn't heard."

    /** Under a flagged device's name: how sure, how far, which way it's going, how many more. */
    fun alertDetail(tier: Tier, confidence: Int, distance: String?, trend: Int, more: Int): String = listOfNotNull(
        when (tier) {
            Tier.STRONG -> "Strong match, $confidence%"
            Tier.MEDIUM -> "Probable match, $confidence%"
            Tier.WEAK -> "Weak match, $confidence%: often something else"
        },
        distance,
        when { trend > 0 -> "getting closer"; trend < 0 -> "moving away"; else -> null },
        if (more > 0) "+$more more" else null
    ).joinToString(" · ")
}
