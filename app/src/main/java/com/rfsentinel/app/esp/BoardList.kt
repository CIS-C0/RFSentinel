package com.rfsentinel.app.esp

/**
 * A board or mesh radio the user chose: [name] as it called itself ("" until known), [firmware] its RFS-32 version
 * (null: not seen, plain Meshtastic or MeshCore).
 */
data class SavedBoard(val address: String, val name: String = "", val firmware: String? = null)

/** The boards and mesh radios used over Bluetooth, in the order they were added. Plain logic, for tests. */
object BoardList {
    /**
     * Together at most. Android phones hold about 7 Bluetooth LE links, and the headset, watch, car, OUI-SPY, radar
     * detector, Sentinel Link's own node and linked phones share them with these.
     */
    const val MAX = 3

    /** [saved] as [write] made it; null before there was a list: the one radio kept until then, [old], goes on with nothing to redo. */
    fun read(saved: String?, old: String?, oldFirmware: String?): List<SavedBoard> =
        if (saved == null) listOfNotNull(old?.takeIf { it.isNotBlank() }?.let { SavedBoard(it, firmware = oldFirmware) })
        else saved.lines().mapNotNull { l ->
            val p = l.split('|', limit = 3)
            if (p.size < 3 || p[0].isBlank()) null else SavedBoard(p[0], p[2], p[1].ifEmpty { null })
        }.distinctBy { it.address.uppercase() }.take(MAX)

    fun write(list: List<SavedBoard>) = list.joinToString("\n") { "${it.address}|${clean(it.firmware.orEmpty())}|${clean(it.name)}" }

    private fun clean(s: String) = s.replace(Regex("[|\\p{Cntrl}]"), " ").trim().take(40)

    fun has(list: List<SavedBoard>, address: String) = list.any { it.address.equals(address, ignoreCase = true) }

    /** [list] with [board] at its end; unchanged when it's there already or the list is full. */
    fun add(list: List<SavedBoard>, board: SavedBoard) = if (list.size >= MAX || has(list, board.address)) list else list + board

    fun remove(list: List<SavedBoard>, address: String) = list.filterNot { it.address.equals(address, ignoreCase = true) }

    /** What the board at [address] told about itself. */
    fun update(list: List<SavedBoard>, address: String, change: (SavedBoard) -> SavedBoard) =
        list.map { if (it.address.equals(address, ignoreCase = true)) change(it) else it }

    /**
     * The name the board at [address] signs its own packets with. The first keeps the name boards had when there was
     * only one, so its setup isn't written again.
     */
    fun ownName(phone: String, list: List<SavedBoard>, address: String?): String {
        val i = list.indexOfFirst { it.address.equals(address, ignoreCase = true) }
        return "$phone board" + if (i > 0) " ${i + 1}" else ""
    }
}
