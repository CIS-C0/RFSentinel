package com.rfsentinel.app.esp

import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Uniden R4/R4w/R8/R8w/R9w and Radenso DS1 over Bluetooth LE: the same UTF-8 text on the same GATT layout, after the
 * system's "Just Works" bond. Layout from community protocol notes (MIT code, CC BY docs). Receive only: nothing is ever
 * written to the Command characteristic, so alerts and telemetry come by notify and by plain reads. Pure: unit-tested.
 */
object TextRadar {
    val SERVICE: UUID = UUID.fromString("18424398-7cbc-11e9-8f9e-2a86e4085a59")
    /** Read, notify: every slot, on every change. */
    val ALERTS: UUID = UUID.fromString("6eb675ab-8bd1-1b9a-7444-621e52ec6823")
    /** Read, notify: voltage, camera, GPS. */
    val TELEMETRY: UUID = UUID.fromString("6c290d2e-1c03-aca1-ab48-a9b908bae79e")

    /** The DS1 never notifies telemetry and often not alerts, some R8s not telemetry: read both this often, one at a time. */
    const val POLL_MS = 1000L
    /** Anything with several alerts, and every R9w message, is cut at the default 20 bytes. */
    const val MTU = 247

    enum class Brand { UNIDEN, RADENSO }

    private val UNIDEN_NAME = Regex("(R4|R4W|R8|R8W|R9W)@[0-9A-F]{2}", RegexOption.IGNORE_CASE)
    private val RADENSO_NAME = Regex("DS1@[0-9A-F]{2}", RegexOption.IGNORE_CASE)

    /** By advertised name only: neither brand advertises a service. */
    fun brand(name: String?): Brand? = when {
        name == null -> null
        UNIDEN_NAME.matches(name) -> Brand.UNIDEN
        RADENSO_NAME.matches(name) -> Brand.RADENSO
        else -> null
    }

    private val X = 10_400..10_600
    private val KU = 13_300..13_600
    private val K = 23_900..24_300
    private val KA = 33_300..36_100

    private fun inBand(band: String, mhz: Int) = when (band) {
        "X" -> mhz in X
        "Ku" -> mhz in KU
        "K", "MRCD", "MRCT", "GT3", "GT4" -> mhz in K
        "Ka" -> mhz in KA
        else -> mhz in X || mhz in KU || mhz in K || mhz in KA
    }

    private class Slot(val alert: RadarAlert, val id: Int, val raw: Int, val group: Int)

    private fun slot(text: String, index: Int): Slot? {
        val f = text.split(',')
        if (f.size < 8 || f[0] != "1") return null
        val name = f[2].uppercase()
        if (!name.matches(Regex("[A-Z0-9]{1,8}"))) return null
        val band = when (name) { "LASER" -> "Laser"; "KA" -> "Ka"; "KU" -> "Ku"; else -> name }
        val strength = f[3].toIntOrNull() ?: return null
        val mute = f[7].toIntOrNull() ?: return null
        // Field 5 is a gun number on a Uniden laser, else GHz.
        val gun = if (band == "Laser") f[5].toDoubleOrNull()?.toInt() ?: 0 else null
        val mhz = if (gun != null) 0 else f[5].toDoubleOrNull()?.takeIf { it in 0.0..100.0 }?.let { (it * 1000).roundToInt() } ?: return null
        val arrows = when (f[6]) {
            "F" -> setOf(V1Protocol.Arrow.FRONT)
            "S" -> setOf(V1Protocol.Arrow.SIDE)
            "R" -> setOf(V1Protocol.Arrow.REAR)
            else -> emptySet()
        }
        // An unknown mute value counts as audible: better a warning too many.
        val alert = RadarAlert(band, (mhz / 1000.0).takeIf { inBand(band, mhz) }, arrows, strength.coerceIn(0, 8),
            muted = mute in 2..6, quiet = mute in 3..6)
        return Slot(alert, gun ?: mhz, f[4].toIntOrNull() ?: 0, index / 4)
    }

    /** The R9w's front and rear antennas each report a signal: one gun, or 1 MHz apart across groups and exact within one. */
    private fun same(a: Slot, b: Slot) = a.alert.band == b.alert.band &&
        (if (a.alert.laser || a.group == b.group) a.id == b.id else abs(a.id - b.id) <= 1)

    /**
     * One Alerts value, the whole list of 4 slots (R9w: 8). Null: not a readable alert message (cut, garbage, something else);
     * keep what is shown. Empty: all clear.
     */
    fun alerts(record: ByteArray): List<RadarAlert>? {
        val parts = String(record, Charsets.UTF_8).trimEnd('\u0000', ' ', '\r', '\n').split('&')
        // An empty slot is "0", so an empty part means the message was cut.
        if (parts.size != 4 && parts.size != 8 || "" in parts) return null
        val used = parts.withIndex().filter { it.value != "0" }
        val slots = used.mapNotNull { slot(it.value, it.index) }
        if (slots.isEmpty()) return if (used.isEmpty()) emptyList() else null
        if (parts.size == 4) return slots.map { it.alert }
        val groups = ArrayList<MutableList<Slot>>()
        // Strongest first, so it leads its group; matching only the leader keeps near frequencies from chaining.
        for (s in slots.sortedWith(compareByDescending<Slot> { it.alert.strength }.thenByDescending { it.raw }))
            groups.firstOrNull { same(it[0], s) }?.add(s) ?: groups.add(mutableListOf(s))
        // The detector muted it only if it muted every copy.
        return groups.map { g -> g[0].alert.copy(muted = g.all { it.alert.muted }, quiet = g.all { it.alert.quiet }) }
    }
}
