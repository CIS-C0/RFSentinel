package com.rfsentinel.app.detect

/**
 * Keeps the weak Flock clues from flagging everyday gadgets. The "community list" module
 * prefixes (Liteon, Silicon Labs, Espressif... chips Flock cameras happen to use) and the
 * generic "FS-<hex>" name are shared with speakers, scooters, bulbs and meeting-room boxes:
 *  - a module-prefix match is dropped when the device names itself as something else
 *    (a Flock module has no name or a Flock-style one);
 *  - a probe-request match on a device that names itself as something else (a TV, a media player) stays listed, at [NAMED];
 *  - so does one on a device joined to a network, or sending data on one: a Flock camera has its own cellular link;
 *  - where Flock is rare (Canada on, United States off) a probe-request match alone stays listed, at [RARE], unless it
 *    probes without pause like a camera on a pole does;
 *  - outside Flock's market (a European preset on, United States off) every Flock match is dropped, strong
 *    signatures included: Flock isn't used there;
 *  - with Flock cameras switched off (What to detect), every Flock plate camera match is dropped. Other plate
 *    cameras and Flock's Raven audio sensor have their own switches.
 * In Flock's market, strong signatures (Penguin / Falcon / Raven names, Flock's own service, the
 * battery name, XUNTONG ID) are never touched.
 */
object FlockNoise {

    /** Names a Flock camera, battery or module can carry. */
    private val FLOCK_NAME = Regex("^(penguin|fs[ -]|flock|falcon|sparrow|raven|\\d{8,12}$)", RegexOption.IGNORE_CASE)

    fun isCommunityPrefix(h: Hit) =
        h.category == Category.ALPR && h.label.contains("seen on Flock", ignoreCase = true) &&
            h.label.contains("community list", ignoreCase = true)

    fun isGenericFsName(h: Hit) =
        h.category == Category.ALPR && h.evidence.contains("generic white-label", ignoreCase = true)

    /** Confidence of a probe-request clue on a device whose own name says it is something else. */
    const val NAMED = 30
    /** The same where Flock hardly sells. */
    const val RARE = 40
    private fun isProbeClue(h: Hit) = h.category == Category.ALPR && h.label.contains("Flock") &&
        (h.label.contains("(probe ") || h.label.contains("(wildcard probe"))

    private fun isFlock(h: Hit) = h.label.contains("Flock", ignoreCase = true) || isGenericFsName(h)

    /** [wifi]: what the USB adapter heard of it; [flockRare]: Flock is hardly deployed where you are. */
    fun filter(hits: List<Hit>, name: String?, flockRegion: Boolean, flockCameras: Boolean = true,
               wifi: Advert.WifiInfo? = null, flockRare: Boolean = false): List<Hit> {
        val named = name?.trim()?.takeIf { it.isNotEmpty() }
        return hits.filterNot { h ->
            when {
                !flockRegion -> isFlock(h)
                !flockCameras && h.category == Category.ALPR && isFlock(h) -> true
                isCommunityPrefix(h) -> named != null && !FLOCK_NAME.containsMatchIn(named)
                else -> false
            }
        }.map { h ->
            fun lowered(to: Int, why: String) = if (h.confidence > to) h.copy(confidence = to, evidence = h.evidence + ". " + why) else h
            when {
                !isProbeClue(h) -> h
                named != null && !FLOCK_NAME.containsMatchIn(named) -> lowered(NAMED, "It names itself \"$named\", so probably not a camera")
                wifi != null && wifi.client && (wifi.bssid != null || wifi.dataBytes > 0) ->
                    lowered(NAMED, "It uses a WiFi network, which these cameras don't: they have their own cellular link")
                flockRare && wifi?.probeRun?.nonStop != true -> lowered(RARE, "Flock cameras are rare in Canada, and ordinary devices have the same chip")
                else -> h
            }
        }
    }
}
