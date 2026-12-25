package com.rfsentinel.app.ui

/**
 * Folds rows that say the same thing ("Wyze camera, hub or recorder" twelve times) into one row with their number, which a
 * tap opens in place. Only what the caller allows is folded: never a flagged device, a favorite or one you named.
 */
object Lookalikes {
    /** Row id prefix of a fold's own row: not a device. */
    const val ROW = "alike:"
    /** Two or three alike rows read quicker than a row to open. */
    private const val MIN = 4

    fun fold(rows: List<DeviceRow>, open: Set<String>, foldable: (DeviceRow) -> Boolean): List<DeviceRow> {
        val groups = rows.filter { !it.header && foldable(it) }.groupBy { it.title }.filterValues { it.size >= MIN }
        if (groups.isEmpty()) return rows
        val folding = groups.values.flatMapTo(HashSet()) { g -> g.map { it.mac } }
        val done = HashSet<String>()
        return rows.flatMap { r ->
            val g = groups[r.title]?.takeIf { r.mac in folding } ?: return@flatMap listOf(r)
            if (!done.add(r.title)) return@flatMap emptyList()
            val folded = ROW + r.title !in open
            // The closest one speaks for all: its signal is what matters if you're looking for them.
            val near = g.maxBy { it.rssi ?: Int.MIN_VALUE }
            val head = DeviceRow(ROW + r.title, "${g.size} × ${r.title}", if (folded) "Tap to see each one" else "Tap to fold",
                listOfNotNull(near.rssi?.let { "Closest: " + com.rfsentinel.app.util.ProximityUtil.signal(it) }, "none flagged").joinToString(" · "),
                near.tag, near.tagColor, null, false, false,
                heardByEsp = g.any { it.heardByEsp }, heardByUsb = g.any { it.heardByUsb }, heardByUsbBt = g.any { it.heardByUsbBt },
                heardByPhone = g.any { it.heardByPhone }, badges = listOfNotNull(via(g)?.let { it to PEER_BADGE }),
                icon = near.icon, fresh = near.fresh, rssi = near.rssi, barBoost = near.barBoost, folded = folded, stale = near.stale)
            if (folded) listOf(head) else listOf(head) + g.map { it.copy(inFold = true) }
        }
    }

    /** What of [g] linked Sentinels heard: "VIA PIXEL · INTERNET" when all of them, else "6 OF 13 VIA PIXEL · INTERNET"; null: none. */
    private fun via(g: List<DeviceRow>): String? {
        val peers = g.mapNotNull { it.heardByPeer }
        if (peers.isEmpty()) return null
        val from = peers.distinct().singleOrNull()
            // The same phone over two ways: its name alone.
            ?: peers.map { it.substringBefore(" · ") }.distinct().let { it.singleOrNull() ?: "${it.size} linked phones" }
        return ((if (peers.size == g.size) "" else "${peers.size} of ${g.size} ") + "via $from").uppercase()
    }
}
