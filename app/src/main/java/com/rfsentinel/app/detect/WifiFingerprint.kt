package com.rfsentinel.app.detect

/**
 * Identifies the make / model of a WiFi access point - hidden or not - from
 * what it broadcasts in its beacons and probe responses (Android exposes these
 * information elements on API 30+):
 *
 *  - The WPS element (vendor IE 00:50:F2 type 4) often carries Manufacturer,
 *    Model Name, Model Number and Device Name (Wi-Fi Simple Configuration
 *    spec, attribute IDs 0x1021 / 0x1023 / 0x1024 / 0x1011 / 0x1054).
 *  - Cisco access points put their configured AP name in IE 133 (CCX).
 *  - Every vendor-specific IE starts with the IEEE OUI of the company that
 *    defined it: chipset makers (Broadcom, Qualcomm, MediaTek...) and
 *    equipment makers (Apple, Cisco, Aruba, Ubiquiti...).
 *
 * Also links a hidden network to a visible one broadcast by the same radio:
 * multi-SSID access points derive their extra BSSIDs from the base address.
 */
object WifiFingerprint {

    /** Whether a network's devices ignore a forged disconnect: Protected Management Frames (802.11w). */
    enum class DeauthProtection(val text: String) {
        FULL("Full: every device on it ignores forged disconnects (PMF required)"),
        PARTIAL("Partial: devices that support it ignore forged disconnects, older ones can be knocked off (PMF optional)"),
        NONE("None: anyone nearby can forge a disconnect and knock its devices off (no PMF)")
    }

    /** From the beacon's RSN element, else from Android's own words for it; null when neither was read. */
    fun deauthProtection(w: Advert.WifiInfo): DeauthProtection? {
        if (w.client) return null
        val plain = w.infoElements.firstOrNull { it.first == 48 }?.let { pmf(it.second, 0) }
        // WPA3 Compatibility Mode: newer devices follow these elements (RSNE Override, 1 and 2) instead, older ones the plain one.
        val newer = w.infoElements.filter { (id, d) -> id == 221 && d.size >= 4 && Bytes.u8(d, 0) == 0x50 && Bytes.u8(d, 1) == 0x6F &&
            Bytes.u8(d, 2) == 0x9A && Bytes.u8(d, 3) in 0x29..0x2A }.map { pmf(it.second, 4) }
        if (plain != null) return if (plain == DeauthProtection.NONE && newer.any { it != DeauthProtection.NONE }) DeauthProtection.PARTIAL else plain
        return when {
            "[MFPR]" in w.capabilities -> DeauthProtection.FULL
            "[MFPC]" in w.capabilities -> DeauthProtection.PARTIAL
            // A beacon that was read and has no RSN element: open, WEP or the first WPA, which have no such protection.
            w.infoElements.isNotEmpty() && listOf("RSN", "WPA2", "SAE", "OWE").none { it in w.capabilities } -> DeauthProtection.NONE
            else -> null
        }
    }

    /** RSN body at [start]: version 2, group cipher 4, pairwise ciphers, key managements, then the capabilities. Cut short: all zero. */
    private fun pmf(d: ByteArray, start: Int): DeauthProtection {
        fun u16(i: Int) = if (i + 2 <= d.size) Bytes.u8(d, i) or (Bytes.u8(d, i + 1) shl 8) else 0
        var i = start + 6
        repeat(2) { i += 2 + 4 * u16(i) }
        val caps = u16(i)
        return if (caps and 0x40 != 0) DeauthProtection.FULL else if (caps and 0x80 != 0) DeauthProtection.PARTIAL else DeauthProtection.NONE
    }

    data class ApInfo(
        val manufacturer: String? = null,
        val modelName: String? = null,
        val modelNumber: String? = null,
        val deviceName: String? = null,
        val deviceKind: String? = null,
        val ciscoApName: String? = null,
        /** IEEE registrants of vendor-specific IE OUIs (chipset / equipment makers). */
        val ieVendors: List<String> = emptyList(),
        /** Spatial streams its radio receives (2 = 2x2 MIMO). */
        val streams: Int? = null,
        /** The country its WiFi is set for (Country element). */
        val country: String? = null
    ) {
        /** e.g. "NETGEAR R7000" or "TP-Link Archer AX55", null when WPS said nothing useful. */
        val model: String?
            get() {
                val parts = listOfNotNull(manufacturer?.let { DeviceIntel.shortVendor(it) }, modelName, modelNumber?.takeIf { n -> modelName?.contains(n, true) != true })
                    .distinctBy { it.lowercase() }
                    // Many vendors repeat the manufacturer in the model name.
                    .let { p -> if (p.size >= 2 && p[1].startsWith(p[0], ignoreCase = true)) p.drop(1) else p }
                return parts.joinToString(" ").takeIf { it.isNotBlank() }
            }

        /** Equipment (not chipset) makers seen in vendor IEs. */
        val equipmentVendors: List<String> get() = ieVendors.filterNot { CHIPSET.containsMatchIn(it) }
        val chipsetVendors: List<String> get() = ieVendors.filter { CHIPSET.containsMatchIn(it) }
    }

    private val WPS_OUI = byteArrayOf(0x00, 0x50, 0xF2.toByte())
    /** Generic-standard OUIs that say nothing about the maker. */
    private val GENERIC_OUIS = setOf("0050F2", "506F9A", "000FAC") // Microsoft (WPA/WMM/WPS), Wi-Fi Alliance, IEEE 802.11
    private val CHIPSET = Regex("broadcom|epigram|qualcomm|atheros|mediatek|ralink|realtek|quantenna|marvell|intel corp|celeno|airoha|espressif|cypress|infineon", RegexOption.IGNORE_CASE)

    private val WPS_CATEGORY = mapOf(
        1 to "Computer", 2 to "Input device", 3 to "Printer / scanner", 4 to "Camera", 5 to "Storage",
        6 to "Network infrastructure", 7 to "Display", 8 to "Multimedia device", 9 to "Gaming device",
        10 to "Phone", 11 to "Audio device", 12 to "Docking device"
    )
    private val WPS_NETWORK_SUB = mapOf(1 to "Access point", 2 to "Router", 3 to "Switch", 4 to "Gateway", 5 to "Bridge")

    fun parse(ies: List<Pair<Int, ByteArray>>): ApInfo {
        var info = ApInfo()
        // WPS data may be split over several consecutive vendor IEs: concatenate their bodies.
        val wps = ies.filter { (id, d) -> id == 221 && isWps(d) }
            .fold(ByteArray(0)) { acc, (_, d) -> acc + d.copyOfRange(4, d.size) }
        if (wps.isNotEmpty()) info = parseWps(wps, info)

        ies.firstOrNull { it.first == 133 && it.second.size >= 26 }?.let { (_, d) ->
            ascii(d.copyOfRange(10, 26))?.let { info = info.copy(ciscoApName = it) }
        }

        val owners = ies.filter { it.first == 221 && it.second.size >= 3 }
            .map { Bytes.hex(it.second.copyOfRange(0, 3), "").uppercase() }
            .filter { it !in GENERIC_OUIS }
            .distinct()
            .mapNotNull { oui -> VendorDb.macVendor(oui.chunked(2).joinToString(":") + ":00:00:00") }
            .distinct()
        // VHT MCS map: 2 bits a stream, 3 = not supported; else HT's per-stream MCS masks (bytes 3-6).
        val vht = ies.firstOrNull { it.first == 191 && it.second.size >= 6 }?.second?.let { d ->
            val map = Bytes.u8(d, 4) or (Bytes.u8(d, 5) shl 8)
            (0 until 8).count { (map shr (2 * it)) and 3 != 3 }
        }
        val ht = ies.firstOrNull { it.first == 45 && it.second.size >= 7 }?.second?.let { d -> (3..6).count { d[it].toInt() != 0 } }
        val country = ies.firstOrNull { it.first == 7 && it.second.size >= 2 }?.second
            ?.let { String(it, 0, 2, Charsets.US_ASCII) }?.takeIf { c -> c.all { it in 'A'..'Z' } }
        return info.copy(ieVendors = owners, streams = (vht ?: ht)?.takeIf { it in 1..8 }, country = country)
    }

    private fun isWps(d: ByteArray) = d.size >= 4 && d[0] == WPS_OUI[0] && d[1] == WPS_OUI[1] && d[2] == WPS_OUI[2] && d[3] == 0x04.toByte()

    private fun parseWps(d: ByteArray, start: ApInfo): ApInfo {
        var info = start
        var i = 0
        while (i + 4 <= d.size) {
            val type = (Bytes.u8(d, i) shl 8) or Bytes.u8(d, i + 1)
            val len = (Bytes.u8(d, i + 2) shl 8) or Bytes.u8(d, i + 3)
            if (i + 4 + len > d.size) break
            val v = d.copyOfRange(i + 4, i + 4 + len)
            when (type) {
                0x1021 -> info = info.copy(manufacturer = ascii(v))
                0x1023 -> info = info.copy(modelName = ascii(v))
                0x1024 -> info = info.copy(modelNumber = ascii(v))
                0x1011 -> info = info.copy(deviceName = ascii(v))
                0x1054 -> if (len >= 8) {
                    val cat = (Bytes.u8(v, 0) shl 8) or Bytes.u8(v, 1)
                    val sub = (Bytes.u8(v, 6) shl 8) or Bytes.u8(v, 7)
                    val kind = if (cat == 6) WPS_NETWORK_SUB[sub] ?: "Network infrastructure" else WPS_CATEGORY[cat]
                    info = info.copy(deviceKind = kind)
                }
            }
            i += 4 + len
        }
        return info
    }

    /** Placeholder values some firmwares ship with. */
    private val PLACEHOLDER = Regex("(?i)(0+|1234.*|none|n/?a|unknown|default|wireless router|router|ap|x+)")

    /** Printable text with NUL padding and junk removed; null if nothing meaningful remains. */
    private fun ascii(b: ByteArray): String? {
        val s = String(b, Charsets.UTF_8).trim { it <= ' ' || it == '\u0000' }
        if (s.isEmpty() || s.any { it.code < 0x20 }) return null
        if (PLACEHOLDER.matches(s)) return null
        return s
    }

    /**
     * True when two BSSIDs are very likely radios / virtual interfaces of the
     * same access point: octets 2-5 equal and the last octet within 16, with the
     * first octet equal or one of them locally administered (virtual BSSID).
     */
    fun sameAccessPoint(a: String, b: String): Boolean {
        // Runs for every pair of networks: no strings or lists made. Octets 2-5 must match, as text.
        if (a.length != 17 || b.length != 17 || !a.regionMatches(2, b, 2, 13, ignoreCase = true)) return false
        if (a.equals(b, ignoreCase = true)) return false
        for (k in 3..12 step 3) if (octet(a, k) < 0) return false
        val a0 = octet(a, 0); val b0 = octet(b, 0); val a5 = octet(a, 15); val b5 = octet(b, 15)
        if (a0 < 0 || b0 < 0 || a5 < 0 || b5 < 0 || kotlin.math.abs(a5 - b5) > 16) return false
        return a0 == b0 || (a0 and 0x02) != 0 || (b0 and 0x02) != 0
    }

    /** The two hex digits at [i], -1 when they aren't. */
    private fun octet(s: String, i: Int): Int {
        val h = Character.digit(s[i], 16); val l = Character.digit(s[i + 1], 16)
        return if (h < 0 || l < 0) -1 else h * 16 + l
    }
}
