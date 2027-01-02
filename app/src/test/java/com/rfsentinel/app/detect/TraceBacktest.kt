package com.rfsentinel.app.detect

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.rfsentinel.app.oui.OuiWatchlist
import com.rfsentinel.app.util.Prefs
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Replays the devices of recorded drives through the rules on the default settings: alerts an hour by label, and how
 * many known police routers were caught. Local only: skipped unless RFS_TRACES names the folder with traces.tsv.
 * What it can't replay: groups of devices (no signal history) and matches that need the raw packet.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TraceBacktest {

    private class Row(val mac: String, val trip: String, val at: Long, val police: Boolean, val before: Hit?, val hits: List<Hit>, val quiet: Boolean, val name: String)

    @Test
    fun replay() {
        val dir = System.getenv("RFS_TRACES")?.let(::File)
        assumeTrue(dir != null && File(dir, "traces.tsv").isFile)
        val app = ApplicationProvider.getApplicationContext<Application>()
        OuiWatchlist.setEnabledPresets(app, setOf("global", "canada"))
        FixedRouter.load(emptyList())
        VendorDb.load { File("src/main/assets", it).inputStream() }
        var hours = 0.0
        val rows = ArrayList<Row>()
        File(dir, "traces.tsv").useLines { lines ->
            for (line in lines) {
                val f = line.split('\t')
                if (f[0] == "#hours") { hours = f[1].toDouble(); continue }
                val a = advert(f)
                val vendor = f[4].takeIf { it.isNotEmpty() }
                val hits = EvidenceFusion.fuse(rules(a, vendor).filter { Prefs.categoryEnabled(app, it.category) })
                rows += Row(f[1], f[0], f[14].toLong(), f[9] == "1", hits.firstOrNull(), hits,
                    FixedRouter.quiet(a.mac, hits, a.name, a.wifi?.capabilities), a.name.orEmpty())
            }
        }
        fun alerts(r: Row) = r.before != null && !r.before.listOnly && r.before.category != Category.TRACKER && !r.quiet &&
            r.before.confidence >= Prefs.alertThreshold(app, r.before.category) &&
            Prefs.categoryAlertsOff(app, r.before.category).size < com.rfsentinel.app.data.AlertKind.entries.size
        val loud = rows.filter(::alerts)
        // One router's radios share all but the last address digits.
        fun routers(l: List<Row>) = l.filter { it.police }.map { it.mac.dropLast(1) }.toSet().size
        val out = StringBuilder("%d sightings, %.1f h\n".format(rows.size, hours))
        out.appendLine("police routers caught ${routers(loud)} of ${routers(rows)}; drives with one: " +
            "${loud.filter { it.police }.map { it.trip }.toSet().size} of ${rows.filter { it.police }.map { it.trip }.toSet().size}")
        // In-car bridges carry the fleet's own network name.
        val fleets = rows.filter { it.police && it.name.isNotEmpty() }.map { it.name }.toSet()
        val fleet = loud.filter { !it.police && it.name in fleets }
        out.appendLine("other radios of the same fleets that alert: ${fleet.size}")
        val other = loud.filter { !it.police && it.name !in fleets }
        out.appendLine("other alerts ${other.size} (%.2f an hour), ${other.map { it.mac }.toSet().size} devices".format(other.size / hours))
        other.groupBy { it.before!!.category.name + " | " + it.before.label }.entries.sortedByDescending { it.value.size }.forEach { (k, v) ->
            out.appendLine("  ${v.size} (${v.map { it.mac }.toSet().size} devices) $k ${v.map { it.before!!.confidence }.toSet().sorted()}")
        }
        out.appendLine("just under the threshold (40-49):")
        rows.filter { r -> !r.police && r.before != null && r.before.confidence in 40..49 }.groupBy { it.before!!.category.name + " | " + it.before.label }
            .entries.sortedByDescending { it.value.size }.take(40).forEach { (k, v) -> out.appendLine("  ${v.size} (${v.map { it.mac }.toSet().size} devices) $k") }
        out.appendLine("routers and printers by what they're called (not police):")
        rows.filter { r -> !r.police && r.hits.any { it.category == Category.MOBILE_PRINTER || FixedRouter.routerOnly(listOf(it)) } }
            .groupBy { it.before!!.label + " " + it.before.confidence }.entries.sortedByDescending { it.value.size }
            .forEach { (k, v) -> out.appendLine("  ${v.map { it.mac }.toSet().size} devices $k: ${v.map { it.name }.filter { it.isNotEmpty() }.distinct().take(12)}") }
        out.appendLine("police routers:")
        rows.filter { it.police }.groupBy { (it.before?.label ?: "-") + " " + it.before?.confidence }.forEach { (k, v) ->
            out.appendLine("  ${v.map { it.mac }.toSet().size} radios $k")
        }
        File(dir, "report-${System.getenv("RFS_TRACES_TAG") ?: "now"}.txt").writeText(out.toString())
    }

    private fun rules(a: Advert, vendor: String?): List<Hit> =
        FlockNoise.filter(VehicleRouter.refine(SignatureEngine.classify(a) + OuiWatchlist.hits(a.mac, a.name, listOfNotNull(vendor)), a), a.name, OuiWatchlist.flockRegion, false, a.wifi, OuiWatchlist.flockRare)

    private fun advert(f: List<String>): Advert {
        val ids = f[6].split(',').filter { it.isNotEmpty() }.map { Advert.uuid16(it.toInt(16)) }
        val makers = f[7].split(',').filter { it.isNotEmpty() }.associate { it.toInt(16) to byteArrayOf(0) }
        val freq = f[5].substringBefore('|').toIntOrNull() ?: 0
        return Advert(f[1], if (f[2] == "WIFI") Advert.Source.WIFI else Advert.Source.BLE, -70, f[3].takeIf { it.isNotEmpty() },
            manufacturerData = makers, serviceUuids = ids,
            wifi = if (f[2] != "WIFI") null else Advert.WifiInfo(freq, f[5].substringAfter('|', ""),
                // Four streams of WiFi 6, as the phone wrote them down.
                if (f[8] == "1") "WiFi 6 (802.11ax)" else null,
                if (f[8] == "1") listOf(191 to byteArrayOf(0, 0, 0, 0, 0xAA.toByte(), 0xFF.toByte())) else emptyList(),
                client = f[5].isEmpty() && f[3].isEmpty()))
    }
}
