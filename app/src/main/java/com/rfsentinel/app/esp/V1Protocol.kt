package com.rfsentinel.app.esp

import java.util.UUID

/**
 * Valentine One radar detector, ESP packets over its Bluetooth LE link (V1connection LE or the Gen2's own Bluetooth).
 * Layout from Valentine's published ESP specification as implemented by the MIT-licensed KESPL library:
 * SOF 0xAA, destination 0xD0|id, origin 0xE0|id, packet id, length, payload, checksum (checksum V1s only), EOF 0xAB.
 * Read-only use: the display (sent all the time) and the alert table (after one start request). Pure: unit-tested.
 */
object V1Protocol {
    val SERVICE: UUID = UUID.fromString("92A0AFF4-9E05-11E2-AA59-F23C91AEC05E")
    /** Client to V1 (write). */
    val TO_V1: UUID = UUID.fromString("92A0B6D4-9E05-11E2-AA59-F23C91AEC05E")
    /** V1 to client (notify). */
    val FROM_V1: UUID = UUID.fromString("92A0B2CE-9E05-11E2-AA59-F23C91AEC05E")

    private const val SOF = 0xAA
    private const val EOF = 0xAB
    const val INF_DISPLAY = 0x31
    const val REQ_START_ALERTS = 0x41
    const val RESP_ALERT = 0x43
    /** Requests go out as the V1connection, as Valentine's libraries send them. */
    private const val ME = 0x6
    /** The V1's ids: 0x9 without checksums, 0xA with. */
    private const val V1_PLAIN = 0x9
    private const val V1_CHECKSUM = 0xA

    data class Frame(val dest: Int, val origin: Int, val id: Int, val payload: ByteArray) {
        val fromV1 get() = origin == V1_PLAIN || origin == V1_CHECKSUM
    }

    enum class Band(val label: String) { LASER("Laser"), KA("Ka"), K("K"), X("X"), KU("Ku") }
    enum class Arrow(val words: String) { FRONT("ahead"), SIDE("to the side"), REAR("behind") }

    data class Display(val bands: Set<Band>, val arrows: Set<Arrow>, val bars: Int, val muted: Boolean)
    data class Alert(val index: Int, val count: Int, val mhz: Int, val front: Int, val rear: Int,
                     val band: Band?, val arrows: Set<Arrow>, val junk: Boolean, val priority: Boolean)

    private fun Byte.u() = toInt() and 0xFF

    /** The whole frames in one notification (usually one; several back to back are split). */
    fun frames(b: ByteArray): List<Frame> {
        val out = ArrayList<Frame>(1)
        var i = 0
        while (i + 5 < b.size) {
            if (b[i].u() != SOF) { i++; continue }
            val len = b[i + 4].u()
            val end = i + 5 + len
            if (end >= b.size || b[end].u() != EOF) { i++; continue }
            parse(b.copyOfRange(i, end + 1))?.let(out::add)
            i = end + 1
        }
        return out
    }

    /** One frame, checksum checked when the sender is a checksum V1; null when it doesn't add up. */
    fun parse(b: ByteArray): Frame? {
        if (b.size < 6 || b[0].u() != SOF || b.last().u() != EOF) return null
        val len = b[4].u()
        if (b.size != 6 + len) return null
        val origin = b[2].u() and 0x0F
        val checksum = origin == V1_CHECKSUM
        if (checksum) {
            if (len < 1) return null
            val sum = (0 until 4 + len).sumOf { b[it].u() } and 0xFF
            if (sum != b[4 + len].u()) return null
        }
        return Frame(b[1].u() and 0x0F, origin, b[3].u(), b.copyOfRange(5, 5 + len - if (checksum) 1 else 0))
    }

    /** A request with no payload to the V1 whose id is [v1]: checksummed when that V1 checksums. */
    fun request(id: Int, v1: Int): ByteArray {
        val bytes = mutableListOf(SOF, 0xD0 or v1, 0xE0 or ME, id, if (v1 == V1_CHECKSUM) 1 else 0)
        if (v1 == V1_CHECKSUM) bytes += bytes.sum() and 0xFF
        bytes += EOF
        return ByteArray(bytes.size) { bytes[it].toByte() }
    }

    private fun bands(b: Int, ku: Boolean) = buildSet {
        if (b and 0x01 != 0) add(Band.LASER)
        if (b and 0x02 != 0) add(Band.KA)
        if (b and 0x04 != 0) add(Band.K)
        if (b and 0x08 != 0) add(Band.X)
        if (ku && b and 0x10 != 0) add(Band.KU)
    }

    private fun arrows(b: Int) = buildSet {
        if (b and 0x20 != 0) add(Arrow.FRONT)
        if (b and 0x40 != 0) add(Arrow.SIDE)
        if (b and 0x80 != 0) add(Arrow.REAR)
    }

    /** infDisplayData: what the V1's own lights show. Both blink images are merged, so a blinking light counts. */
    fun display(p: ByteArray): Display? {
        if (p.size < 5) return null
        val img = p[3].u() or p[4].u()
        return Display(bands(img, ku = false), arrows(img), Integer.bitCount(p[2].u()), img and 0x10 != 0)
    }

    /** respAlertData: one row of the alert table. */
    fun alert(p: ByteArray): Alert? {
        if (p.size < 7) return null
        val bandArrow = p[5].u()
        val aux = p[6].u()
        return Alert(p[0].u() shr 4, p[0].u() and 0x0F, (p[1].u() shl 8) or p[2].u(), p[3].u(), p[4].u(),
            bands(bandArrow, ku = true).firstOrNull(), arrows(bandArrow), aux and 0x40 != 0, aux and 0x80 != 0)
    }

    /** Puts the alert table's rows back together; [feed] returns the whole table once every row is in. */
    class AlertTable {
        private val rows = HashMap<Int, Alert>()
        private var count = -1

        fun feed(a: Alert): List<Alert>? {
            if (a.count == 0) { rows.clear(); count = -1; return emptyList() }
            if (a.count != count) { rows.clear(); count = a.count }
            rows[a.index] = a
            if (rows.size < count) return null
            val table = rows.values.sortedBy { it.index }
            rows.clear(); count = -1
            return table
        }
    }

    /**
     * The headline for RF Sentinel's banner and car screens, with a 40-95 score: the V1's priority alert when the table is
     * known (junk-only is nothing), else what its display shows. Null when it shows nothing.
     */
    fun headline(d: Display?, table: List<Alert>?): Pair<Int, String>? {
        val bars = d?.bars ?: 0
        val muted = d?.muted == true
        val pick = table?.let { t -> t.firstOrNull { it.priority && !it.junk } ?: t.firstOrNull { !it.junk } }
        if (table != null && pick == null && table.isNotEmpty()) return null
        val band = pick?.band ?: d?.bands?.let { b -> Band.entries.firstOrNull { it in b } } ?: return null
        val arrows = pick?.arrows?.takeIf { it.isNotEmpty() } ?: d?.arrows.orEmpty()
        val freq = pick?.mhz?.takeIf { it > 0 && band != Band.LASER }?.let { String.format(java.util.Locale.US, " %.3f GHz", it / 1000.0) } ?: ""
        val where = Arrow.entries.filter { it in arrows }.joinToString(" and ") { it.words }.ifEmpty { null }
        val score = (if (band == Band.LASER) 95 else 55 + bars * 5).coerceAtMost(95) - if (muted) 15 else 0
        return score to listOfNotNull("Radar detector: ${band.label}$freq", where, "muted".takeIf { muted }).joinToString(", ")
    }
}
