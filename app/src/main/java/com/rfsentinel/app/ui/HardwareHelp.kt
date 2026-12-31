package com.rfsentinel.app.ui

/**
 * What the user can do about a piece of hardware that isn't working, from its status line: one button on its card, instead of
 * a sentence to decode. Null: nothing to do (it works, or it's still trying by itself).
 */
enum class HardwareHelp(val button: String) {
    REGION("Choose region"),
    PAIR("Pair"),
    /** The node stayed silent: the way out isn't always "again", so the button offers another node too. */
    SILENT("Fix it"),
    ALLOW("Allow"),
    BLUETOOTH("Turn on Bluetooth"),
    CHOOSE("Choose the node"),
    BOARD("Pick your board"),
    FIRMWARE("Get its firmware"),
    SCANS("Choose what to scan"),
    /** The radar detector's settings: it has to be paired again. */
    DETECTOR("Pair again");

    companion object {
        fun of(status: String): HardwareHelp? = status.lowercase().let { s ->
            when {
                "no lora region" in s -> REGION
                "didn't answer" in s -> SILENT
                "tap here to" in s -> PAIR
                "allow \"nearby devices\"" in s -> ALLOW
                "bluetooth is off" in s -> BLUETOOTH
                "choose the node again" in s -> CHOOSE
                "pick yours in settings" in s -> BOARD
                "needs its chip firmware" in s -> FIRMWARE
                "no scan ticked" in s -> SCANS
                "pair it again" in s -> DETECTOR
                else -> null
            }
        }

        /** Bluetooth off while the internet relay links this phone: nothing is broken, so no red card and no button (a tap still turns it on). */
        fun overRelay(status: String, relayReady: Boolean) = if (!relayReady) status else status
            .replace("Bluetooth is off, turn it on to link", "linked over the internet, Bluetooth off")
            .replace("Bluetooth is off", "waiting, Bluetooth off")

        /** [status] without its "tap here to..." and "tap to...": the button says that part. */
        fun words(status: String) = status.replace(Regex(" - tap (here )?to .*$"), "")
    }
}
