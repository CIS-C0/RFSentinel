package com.rfsentinel.app.esp

import com.google.gson.JsonParser
import com.rfsentinel.app.detect.CellAnalyzer

/**
 * NoModem's receive-only LTE cell scanner (github.com/jonathanmuller/NoModem, AGPL-3.0) on an ESP32-S3: its Wi-Fi
 * radio, past the Wi-Fi modem, tuned to LTE bands (about 1.84-2.78 GHz). Over USB it answers `scan` with one
 * `JSON {...}` line per cell it heard: what every phone reads before signing in, nothing sent by the board.
 */
object CellScan {

    /** Set by the scan service: the cells of each finished scan. */
    @Volatile var listener: ((List<CellAnalyzer.Cell>) -> Unit)? = null

    /** Its answer to `xtal` (stored crystal or not), or its prompt. */
    fun recognises(text: String) = text.contains("xtal:") || text.contains("lte> ")

    /** One `JSON {...}` line as a cell; null for any other line, or a cell whose system info wasn't read. */
    fun parse(line: String): CellAnalyzer.Cell? {
        val at = line.indexOf("JSON {")
        if (at < 0) return null
        val o = runCatching { JsonParser.parseString(line.substring(at + 5)).asJsonObject }.getOrNull() ?: return null
        val plmn = o.getAsJsonArray("plmn")?.firstOrNull()?.asString?.split('-')
        return CellAnalyzer.Cell(
            rat = CellAnalyzer.Rat.LTE, registered = false,
            mcc = plmn?.getOrNull(0), mnc = plmn?.getOrNull(1),
            area = o.get("tac")?.asInt, cellId = o.get("cell_id")?.asLong, dbm = null,
            pci = o.get("pci")?.asInt,
            operator = "ESP32 scan ${o.get("mhz")?.asString ?: "?"} MHz"
        )
    }

    /**
     * Cell-site simulator (IMSI catcher) checks over the scanner's cells, scan after scan: the phone's own checks
     * ([CellAnalyzer]) for cells the phone isn't on. A scan sees every cell in reach, so a fake one shows here
     * before the phone ever moves to it. Heuristics on what cells broadcast, not proof.
     */
    class Watch {
        /** Each cell's area as first heard; a different area persisting [ADOPT_AFTER] scans is adopted (a re-planned network). */
        private val areas = HashMap<String, Int>()
        private val mismatch = HashMap<String, Int>()

        fun check(cells: List<CellAnalyzer.Cell>): List<CellAnalyzer.Anomaly> {
            val out = ArrayList<CellAnalyzer.Anomaly>()
            for (c in cells) {
                testNetwork(c)?.let { out += it; continue }
                reserved(c)?.let { out += it; continue }
                cloned(c)?.let { out += it }
            }
            out += oddArea(cells)
            learn(cells)
            return out
        }

        private fun cloned(c: CellAnalyzer.Cell): CellAnalyzer.Anomaly? {
            val id = c.idKey ?: return null
            val area = c.area?.takeIf { it !in CellAnalyzer.RESERVED_AREA } ?: return null
            val known = areas[id]?.takeIf { it != area } ?: return null
            return CellAnalyzer.Anomaly(
                "scan-clone:${c.key}", "Nearby cell number heard in a different area",
                "The ESP32 cell scanner heard cell ${c.cellId} of network ${c.mcc}-${c.mnc} (PCI ${c.pci ?: "?"}) in area $area; " +
                    "earlier scans heard it in area $known. A fake station may copy a real cell's identity with its own area. " +
                    "Operators re-planning their network can also cause this (it stops after a few scans).", 50
            )
        }

        private fun learn(cells: List<CellAnalyzer.Cell>) {
            for (c in cells) {
                val id = c.idKey ?: continue
                val area = c.area?.takeIf { it !in CellAnalyzer.RESERVED_AREA } ?: continue
                val known = areas[id]
                if (known == null || known == area) { mismatch.remove(id); if (known == null) areas[id] = area; continue }
                val n = (mismatch[id] ?: 0) + 1
                if (n >= ADOPT_AFTER) { areas[id] = area; mismatch.remove(id) } else mismatch[id] = n
            }
            if (areas.size > MAX_CELLS) areas.keys.take(areas.size - MAX_CELLS).forEach { areas.remove(it) }
        }
    }

    private const val ADOPT_AFTER = 3
    private const val MAX_CELLS = 4_000

    /** Area code or cell number 0 / 65534 / 65535: real networks don't hand them out, misconfigured fake stations can. */
    internal fun reserved(c: CellAnalyzer.Cell): CellAnalyzer.Anomaly? {
        if (c.mcc == null) return null
        val badArea = c.area?.takeIf { it in CellAnalyzer.RESERVED_AREA }
        val badId = c.cellId?.takeIf { it == 0L }
        if (badArea == null && badId == null) return null
        return CellAnalyzer.Anomaly(
            "scan-reserved:${c.key}", "Nearby cell announces a reserved identity",
            "The ESP32 cell scanner heard an LTE cell (network ${c.mcc}-${c.mnc}, PCI ${c.pci ?: "?"}) announcing " +
                listOfNotNull(badArea?.let { "area code $it" }, badId?.let { "cell number 0" }).joinToString(" and ") +
                ", which real networks don't hand out. Misconfigured test or fake base stations can.", 45
        )
    }

    /** A cell whose area code no other cell of its network shares, while [CellAnalyzer.MIN_NEIGHBOUR_AREAS]+ others agree on one. */
    internal fun oddArea(cells: List<CellAnalyzer.Cell>): List<CellAnalyzer.Anomaly> {
        val out = ArrayList<CellAnalyzer.Anomaly>()
        val byNet = cells.filter { it.mcc != null && it.mnc != null && it.area != null && it.area !in CellAnalyzer.RESERVED_AREA }
            .distinctBy { it.key }.groupBy { it.mcc + "-" + it.mnc }
        for ((net, list) in byNet) {
            for (c in list) {
                val others = list.filter { it !== c }.map { it.area!! }
                if (others.size < CellAnalyzer.MIN_NEIGHBOUR_AREAS || others.distinct().size != 1 || others[0] == c.area) continue
                out += CellAnalyzer.Anomaly(
                    "scan-odd-area:${c.key}", "Nearby cell in an area none of its neighbours share",
                    "The ESP32 cell scanner heard a $net cell (PCI ${c.pci ?: "?"}) in area ${c.area} while all ${others.size} " +
                        "other $net cells around are in area ${others[0]}. Fake cells use their own area to make phones re-register. " +
                        "At an area border this can be normal.", 35
                )
            }
        }
        return out
    }

    /** A cell broadcasting a test network code: real operators never do, some IMSI catchers and lab gear do. */
    fun testNetwork(c: CellAnalyzer.Cell): CellAnalyzer.Anomaly? {
        if (c.mcc !in CellAnalyzer.TEST_MCC) return null
        return CellAnalyzer.Anomaly(
            "scan-test-plmn:${c.key}", "Test network code on a nearby cell",
            "The ESP32 cell scanner heard an LTE cell (PCI ${c.pci ?: "?"}) broadcasting network ${c.mcc}-${c.mnc}. " +
                "MCC ${c.mcc} is reserved for test networks and lab equipment: real operators never use it, but some IMSI catchers do.",
            80
        )
    }
}
