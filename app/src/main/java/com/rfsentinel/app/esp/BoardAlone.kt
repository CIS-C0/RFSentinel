package com.rfsentinel.app.esp

import com.rfsentinel.app.link.MeshCodec
import com.rfsentinel.app.oui.OuiEntry
import com.rfsentinel.app.util.MacUtil
import java.io.ByteArrayOutputStream

/**
 * "Works without the phone" on an RFS-32 Mesh board (firmware/src/RfsAlone.h): the setup the phone gives the board,
 * so it keeps watching once the phone leaves and sends what matches your watchlist to your Sentinel Link group over
 * LoRa, as a normal Sentinel Link packet.
 *
 * The board matches address prefixes, names (contains / starts with) and networks asked for (probe requests); the
 * watchlist's other kinds of rules stay on the phone. Your own entries go first, then the presets by score, as many
 * as fit in [MAX_SETUP] bytes.
 */
object BoardAlone {
    const val MAX_SETUP = 16 * 1024
    private const val MAX_RULES = 1024
    private const val MAX_CATS = 32
    private const val CHUNK = 400 // under Meshtastic's 512-byte serial frame, with the 5-byte chunk header
    private const val CMD_ALONE = 0x05
    private const val PREFIX = 1
    private const val CONTAINS = 2
    private const val STARTS = 3
    private const val PROBE = 4
    private const val EXACT = 5
    private const val IGNORE = 0x80
    private const val PATTERN_MAX = 64
    private const val LABEL_MAX = 32
    private const val NAME_MAX = 24
    /** After the rules: this app reads the board's short packets and packets without a time ([com.rfsentinel.app.link.LiveRefs]). */
    private const val EXT_LIVE = 1
    private const val EXT_SIZE = 3

    /** The setup that switches it off on the board. */
    val OFF = byteArrayOf(1, 0)

    /** Your whitelist as the board checks it: (kind, pattern) pairs from [ignoreRules]. */
    class Ignore(val kind: Int, val pattern: String)

    /**
     * What the board must never send: whitelisted and trusted addresses, trusted network names, and whitelist rules on
     * addresses or names. Rules on makers, labels, adverts or fingerprints are covered by the devices they trust now.
     */
    fun ignoreRules(context: android.content.Context): List<Ignore> {
        val out = ArrayList<Ignore>()
        val macs = sortedSetOf<String>()
        com.rfsentinel.app.data.WhitelistCache.macs().mapTo(macs) { MacUtil.hex(it).uppercase() }
        com.rfsentinel.app.data.TrustedNetworks.macs().mapTo(macs) { MacUtil.hex(it).uppercase() }
        com.rfsentinel.app.data.TrustRules.macs().mapTo(macs) { MacUtil.hex(it).uppercase() }
        for (m in macs) if (m.length == 12) out += Ignore(PREFIX, m)
        for (r in com.rfsentinel.app.data.TrustedNetworks.rules) out += Ignore(when (r.how) {
            com.rfsentinel.app.data.TrustedNetworks.Match.STARTS -> STARTS
            com.rfsentinel.app.data.TrustedNetworks.Match.CONTAINS -> CONTAINS
            com.rfsentinel.app.data.TrustedNetworks.Match.EXACT -> EXACT
        }, r.text)
        for (r in com.rfsentinel.app.data.TrustRules.rules) when (r.kind) {
            com.rfsentinel.app.data.TrustRules.Kind.PREFIX -> MacUtil.hex(r.text).uppercase().takeIf { it.length in 6..12 }?.let { out += Ignore(PREFIX, it) }
            com.rfsentinel.app.data.TrustRules.Kind.STARTS -> out += Ignore(STARTS, r.text)
            com.rfsentinel.app.data.TrustRules.Kind.CONTAINS -> out += Ignore(CONTAINS, r.text)
            else -> {}
        }
        return out.filter { it.pattern.isNotBlank() }
    }

    /**
     * The setup for [groupKey]'s Sentinel Link group, the board named [name], watching for [entries] except what
     * [ignore] matches. The whitelist goes first: when space runs out, watchlist rules are left out, never it.
     * [hops]: how many times other nodes pass its packets on (firmware before 0.4.0 doesn't read what follows the rules).
     */
    fun setup(groupKey: ByteArray, name: String, entries: List<OuiEntry>, ignore: List<Ignore> = emptyList(), hops: Int = 1): ByteArray {
        val room = MAX_SETUP - EXT_SIZE
        val key = MeshCodec.messageKey(groupKey)
        val head = ByteArrayOutputStream()
        head.write(1); head.write(1)
        head.write(key)
        head.write(MeshCodec.groupTag(key))
        head.write(MeshCodec.channelKey(groupKey))
        MeshCodec.utf8(name, NAME_MAX).let { head.write(it.size); head.write(it) }
        val cats = ArrayList<String>()
        val rules = ByteArrayOutputStream()
        var count = 0
        for (i in ignore) {
            val p = MeshCodec.utf8(i.pattern, PATTERN_MAX)
            if (count == MAX_RULES || head.size() + 3 + rules.size() + 5 + p.size > room) break
            rules.write(i.kind or IGNORE); rules.write(0); rules.write(0); rules.write(p.size); rules.write(p); rules.write(0)
            count++
        }
        val ordered = entries.sortedWith(compareBy<OuiEntry>({ !it.isCustom }, { -it.effectiveScore }, { it.prefix }))
        for (e in ordered) {
            val (kind, pattern) = rule(e) ?: continue
            val cat = e.effectiveCategory.name
            var ci = cats.indexOf(cat)
            if (ci < 0) { if (cats.size == MAX_CATS) continue; ci = cats.size }
            val p = MeshCodec.utf8(pattern, PATTERN_MAX)
            val label = MeshCodec.utf8(e.label, LABEL_MAX)
            val size = 4 + p.size + 1 + label.size
            val catSize = if (ci == cats.size) 1 + MeshCodec.utf8(cat, 20).size else 0
            if (count == MAX_RULES || head.size() + 1 + cats.sumOf { 1 + MeshCodec.utf8(it, 20).size } + catSize + 2 +
                rules.size() + size > room) break
            if (ci == cats.size) cats += cat
            rules.write(kind); rules.write(e.effectiveScore.coerceIn(0, 100)); rules.write(ci); rules.write(p.size); rules.write(p)
            rules.write(label.size); rules.write(label)
            count++
        }
        head.write(cats.size)
        cats.forEach { c -> MeshCodec.utf8(c, 20).let { head.write(it.size); head.write(it) } }
        head.write(count and 0xff); head.write(count shr 8)
        head.write(rules.toByteArray())
        head.write(EXT_SIZE - 1); head.write(EXT_LIVE); head.write(hops)
        return head.toByteArray()
    }

    /** The kind and pattern the board matches for [e], or null when only the phone can match it. */
    internal fun rule(e: OuiEntry): Pair<Int, String>? = when {
        e.isNameRule -> CONTAINS to e.ruleText
        e.isStartsRule -> STARTS to e.ruleText
        e.isProbeRule -> PROBE to e.ruleText
        e.isVendorRule || e.isFingerprintRule || e.isAdvertRule || e.isComboRule -> null
        else -> MacUtil.hex(e.prefix).uppercase().takeIf { it.length in 6..12 && it.all { c -> c in "0123456789ABCDEF" } }
            ?.let { PREFIX to it }
    }.takeIf { it == null || it.second.isNotBlank() }

    fun noRegion(info: Map<String, String>) = info["state"] == "noregion"

    /**
     * The board to offer as Sentinel Link's node, where its region gets chosen: the first of [noRegion] (linked boards
     * without a LoRa region). None when a paired board, one of [paired], is the node already ([linkNode], null while off).
     */
    fun offerAsNode(noRegion: List<String>, paired: List<String>, linkNode: String?): String? =
        noRegion.firstOrNull().takeIf { paired.none { it.equals(linkNode, ignoreCase = true) } }

    /** The board's own account ("state", "sent", "boots" of its details) in words; "" from firmware that doesn't say. */
    fun stateText(info: Map<String, String>): String {
        val sent = info["sent"] ?: return ""
        return "${what(info["state"].orEmpty())} · $sent packet${if (sent == "1") "" else "s"} since power-on · ${info["boots"] ?: "?"} start${if (info["boots"] == "1") "" else "s"} since erased"
    }

    /** The board's state word, in words. */
    fun what(state: String): String = when (state) {
            "off" -> "not set up to watch without the phone"
            "ready" -> "ready, nothing sent yet"
            "sending" -> "sending"
            "nothing" -> "hears no device yet"
            "noregion" -> "can't send: no LoRa region set"
            "txoff" -> "can't send: its LoRa transmit is off"
            "nochannel" -> "can't send: no free channel for RFSentinel"
            "noclock" -> "waiting for the time"
            "busy" -> "waiting: the LoRa channel is busy or its hourly limit is near"
            "nomemory" -> "ran short of memory, tries again by itself"
            "waiting" -> "starts when the phone leaves: not enough memory for both"
            "nowifi" -> "watching by Bluetooth only: not enough memory for WiFi"
            "stopped" -> "stopped from a phone"
            else -> state
        }

    /** What the board reports for [setup] in its details ("alone=..."): FNV-1a, lowercase hex; "0" when off. */
    fun hash(setup: ByteArray): String {
        if (setup.size < 2 || setup[1].toInt() == 0) return "0"
        var h = 0x811c9dc5.toInt()
        for (b in setup) h = (h xor (b.toInt() and 0xff)) * 0x01000193
        return Integer.toHexString(h)
    }

    /** [setup] as CMD_ALONE commands: [0x05][offset u16 LE][total u16 LE][bytes]. */
    fun chunks(setup: ByteArray): List<ByteArray> = (setup.indices step CHUNK).map { off ->
        val part = setup.copyOfRange(off, minOf(setup.size, off + CHUNK))
        byteArrayOf(CMD_ALONE.toByte(), off.toByte(), (off shr 8).toByte(), setup.size.toByte(), (setup.size shr 8).toByte()) + part
    }
}
