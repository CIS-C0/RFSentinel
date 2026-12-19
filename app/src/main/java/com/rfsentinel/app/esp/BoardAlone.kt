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
    private const val PATTERN_MAX = 64
    private const val LABEL_MAX = 32
    private const val NAME_MAX = 24

    /** The setup that switches it off on the board. */
    val OFF = byteArrayOf(1, 0)

    /** The setup for [groupKey]'s Sentinel Link group, the board named [name], watching for [entries]. */
    fun setup(groupKey: ByteArray, name: String, entries: List<OuiEntry>): ByteArray {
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
                rules.size() + size > MAX_SETUP) break
            if (ci == cats.size) cats += cat
            rules.write(kind); rules.write(e.effectiveScore.coerceIn(0, 100)); rules.write(ci); rules.write(p.size); rules.write(p)
            rules.write(label.size); rules.write(label)
            count++
        }
        head.write(cats.size)
        cats.forEach { c -> MeshCodec.utf8(c, 20).let { head.write(it.size); head.write(it) } }
        head.write(count and 0xff); head.write(count shr 8)
        head.write(rules.toByteArray())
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
