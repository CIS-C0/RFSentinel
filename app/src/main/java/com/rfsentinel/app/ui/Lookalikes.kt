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
        val done = HashSet<String>()
        return rows.flatMap { r ->
            val g = groups[r.title]?.takeIf { r in it } ?: return@flatMap listOf(r)
            if (!done.add(r.title)) return@flatMap emptyList()
            val folded = ROW + r.title !in open
            // The closest one speaks for all: its signal is what matters if you're looking for them.
            val near = g.maxBy { it.rssi ?: Int.MIN_VALUE }
            val head = DeviceRow(ROW + r.title, "${g.size} × ${r.title}", if (folded) "Alike, not flagged. Tap to see each one" else "Tap to fold",
                near.rssi?.let { "Closest: " + com.rfsentinel.app.util.ProximityUtil.signal(it) }.orEmpty(),
                near.tag, near.tagColor, null, false, false, rssi = near.rssi, barBoost = near.barBoost, folded = folded)
            if (folded) listOf(head) else listOf(head) + g
        }
    }
}
