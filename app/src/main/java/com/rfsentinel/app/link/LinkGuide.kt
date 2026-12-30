package com.rfsentinel.app.link

/** The top of the Sentinel Link screen in plain words: what is linked, what works, and what is missing. */
object LinkGuide {
    const val STEPS = "Two phones share what they hear once they're linked:\n" +
        "1. Put both phones close together, with Bluetooth on.\n" +
        "2. Tap \"Link up a Sentinel\" on one and \"Join a Sentinel\" on the other, then the first phone's name in the list.\n" +
        "3. Check that both show the same 6-digit code, then confirm.\n\n" +
        "Close together they share over Bluetooth. Far apart they need a LoRa board on each phone, or an internet relay: " +
        "both are set up here after linking. Without linking, phones share nothing, even with Meshtastic boards.\n\n" +
        "Only one phone, with ESP32 boards that watch by themselves? Start a group with this phone only."

    /** [members]: other phones in the group; [near]: those linked over Bluetooth now. */
    fun phones(members: Int, near: Int): String = when {
        members == 0 -> "Phones: no other phone in the group yet"
        else -> "Phones: $members linked with this one" + if (near > 0) ", $near close by now" else ""
    }

    fun bluetooth(on: Boolean, scanning: Boolean, status: String): String = "Bluetooth, close range: " + when {
        !on -> "off"
        !scanning -> "starts when you scan"
        else -> plain(status, "Sentinel Link")
    }

    /** [status]: [MeshNode.status]. */
    fun mesh(on: Boolean, hasNode: Boolean, scanning: Boolean, needsRegion: Boolean, status: String): String = "Mesh, long range: " + when {
        !on -> "off. Each phone needs its own LoRa board, set up below"
        !hasNode -> "choose this phone's LoRa board below"
        !scanning -> "starts when you scan"
        needsRegion -> "the board needs its LoRa region, tap its status below"
        else -> plain(status, "Meshtastic node")
    }

    private fun plain(status: String, name: String) = status.removePrefix(name).trimStart(':', ' ', '·').ifBlank { "starting…" }

    /** After "Connected to …": a time that counts seconds read as a connection that keeps dropping. */
    fun sent(agoMs: Long): String = if (agoMs < 60_000) ", sending normally" else " · last sent ${agoMs / 60_000} min ago"

    fun relay(on: Boolean, scanning: Boolean, status: String): String? = if (!on) null else "Internet relay: " +
        if (!scanning) "starts when you scan" else status.ifBlank { "starting…" }
}
