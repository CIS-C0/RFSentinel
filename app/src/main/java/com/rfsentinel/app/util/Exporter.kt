package com.rfsentinel.app.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.rfsentinel.app.data.AppDatabase
import com.rfsentinel.app.data.DetectionEntity
import com.rfsentinel.app.oui.OuiWatchlist
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Exports the match log (CSV with every field, GPX / KML of GPS-tagged
 * matches for any maps app) and the user's watchlist (JSON). Files go to the
 * app cache and leave the phone only through the share sheet the user picks.
 */
object Exporter {

    /** What can be exported, and in which formats. */
    private enum class Scope(val title: String, val formats: List<String>) {
        EVERYTHING("Everything (one JSON file)", listOf("json")),
        SESSION("All nearby devices - this scan (matched or not)", listOf("csv", "json", "kml")),
        HISTORY("All devices ever seen - history", listOf("csv", "json")),
        MATCHES("Match log only", listOf("csv", "json", "gpx", "kml")),
        WATCHLIST("My watchlist entries", listOf("json")),
        AI_REPORT("Report for an AI assistant - last ${AiReport.DAYS} days", listOf("md"))
    }

    private val FORMAT_LABELS = mapOf(
        "csv" to "CSV - spreadsheet (Excel, Sheets)",
        "json" to "JSON - full detail, for tools and scripts",
        "kml" to "KML - map (Google Earth / My Maps)",
        "gpx" to "GPX - map / GPS apps",
        "md" to "Markdown - for a chat assistant or a local model"
    )

    /** Two steps: what to export, then which format. */
    fun showExportMenu(activity: AppCompatActivity) {
        val scopes = Scope.entries
        MaterialAlertDialogBuilder(activity)
            .setTitle("Export")
            .setItems(scopes.map { it.title }.toTypedArray()) { _, which -> chooseFormat(activity, scopes[which]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Shortcut straight to the device history's formats (CSV / JSON): what Import history reads back. */
    fun showHistoryExport(activity: AppCompatActivity) = chooseFormat(activity, Scope.HISTORY)

    /** The false alerts you marked (History > False alerts), in the match log's formats. */
    fun showFalseAlertExport(activity: AppCompatActivity) {
        val formats = Scope.MATCHES.formats
        MaterialAlertDialogBuilder(activity)
            .setTitle("Export false alerts")
            .setItems(formats.map { FORMAT_LABELS.getValue(it) }.toTypedArray()) { _, which ->
                exportLog(activity, formats[which], "false_alerts", "No false alerts logged yet") {
                    com.rfsentinel.app.data.FalseAlerts.rows(activity)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Shortcut straight to the watchlist file (it has one format). */
    fun showWatchlistExport(activity: AppCompatActivity) = exportWatchlist(activity)

    /** Shortcut straight to the "all nearby devices" formats. */
    fun showExportAll(activity: AppCompatActivity) = chooseFormat(activity, Scope.SESSION)

    private fun chooseFormat(activity: AppCompatActivity, scope: Scope) {
        if (scope.formats.size == 1) {
            run(activity, scope, scope.formats[0])
            return
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(scope.title)
            .setItems(scope.formats.map { FORMAT_LABELS.getValue(it) }.toTypedArray()) { _, which ->
                run(activity, scope, scope.formats[which])
            }
            .setNegativeButton("Back") { _, _ -> showExportMenu(activity) }
            .show()
    }

    private fun run(activity: AppCompatActivity, scope: Scope, format: String) {
        when (scope) {
            Scope.MATCHES -> exportLog(activity, format)
            Scope.WATCHLIST -> exportWatchlist(activity)
            Scope.EVERYTHING -> exportEverything(activity)
            Scope.AI_REPORT -> exportAiReport(activity)
            else -> exportDevices(activity, scope, format)
        }
    }

    private val flags = DeviceExport.Flags(
        whitelisted = { com.rfsentinel.app.data.WhitelistCache.contains(it) },
        favorite = { com.rfsentinel.app.data.Favorites.contains(it) }
    )

    /**
     * Runs an export; a failure (out of memory on a huge history, a full disk) says so instead of
     * taking the app down with it.
     */
    private fun launchExport(activity: AppCompatActivity, block: suspend () -> Unit) {
        activity.lifecycleScope.launch {
            try {
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                android.util.Log.w("Exporter", "export failed", e)
                toast(activity, if (e is OutOfMemoryError) "Export failed: not enough memory for this much data"
                    else "Export failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /** Full snapshots include the raw advertisement, RSSI history and positions. */
    private fun sessionDevices() = com.rfsentinel.app.service.DeviceRegistry.snapshot()
        .mapNotNull { com.rfsentinel.app.service.DeviceRegistry.get(it.mac) }
        .sortedWith(compareByDescending<com.rfsentinel.app.service.DeviceRegistry.Snapshot> { it.best != null }.thenByDescending { it.rssi })

    /**
     * Everything in one JSON file, written to it as it's read: the device history and the match
     * log come from the database a batch at a time, so a long history fits in memory.
     */
    private fun exportEverything(activity: AppCompatActivity) = launchExport(activity) {
        val db = AppDatabase.getInstance(activity)
        val history = db.knownDeviceDao()
        val detections = db.detectionDao()
        val session = sessionDevices()
        shareWritten(activity, "rf_sentinel_full_export_${stamp()}.json", "application/json", "Export") { out ->
            var before = Long.MAX_VALUE
            DeviceExport.writeEverything(
                out, com.rfsentinel.app.BuildConfig.VERSION_NAME, session, flags,
                historyBatches = historyBatches(history, history.macsByLastSeen()),
                matchBatches = { detections.pageBefore(before, BATCH).also { rows -> rows.lastOrNull()?.let { before = it.id } } },
                watchlist = OuiWatchlist.allEntries().filter { it.isCustom }
            )
        }
    }

    private const val BATCH = 500

    /** The last days' matches and devices as Markdown with reading instructions ([AiReport]), to paste into a model. */
    private fun exportAiReport(activity: AppCompatActivity) = launchExport(activity) {
        val db = AppDatabase.getInstance(activity)
        val now = System.currentTimeMillis()
        val since = now - AiReport.DAYS * 86_400_000L
        val text = withContext(Dispatchers.IO) {
            val matches = db.detectionDao().since(since)
            val history = db.knownDeviceDao()
            // Newest first, a batch at a time, until the devices are older than the report.
            val devices = mutableListOf<com.rfsentinel.app.data.KnownDeviceEntity>()
            for (chunk in history.macsByLastSeen().chunked(BATCH)) {
                val rows = history.getAll(chunk).filter { it.lastSeen >= since }
                devices += rows
                if (rows.size < chunk.size) break
            }
            if (matches.isEmpty() && devices.isEmpty()) null
            else AiReport.markdown(now, com.rfsentinel.app.BuildConfig.VERSION_NAME, matches, devices,
                com.rfsentinel.app.detect.Category.entries.map { it.title to Prefs.categoryEnabled(activity, it) },
                com.rfsentinel.app.data.WhitelistCache::contains)
        } ?: run { toast(activity, "Nothing heard in the last ${AiReport.DAYS} days"); return@launchExport }
        share(activity, "rf_sentinel_ai_report_${stamp()}.md", text, "text/markdown", "Export")
    }

    /**
     * The device history a batch at a time, newest first. [macs] fixes the order first, so devices heard
     * meanwhile don't shift the batches.
     */
    private fun historyBatches(
        history: com.rfsentinel.app.data.KnownDeviceDao, macs: List<String>
    ): suspend () -> List<com.rfsentinel.app.data.KnownDeviceEntity> {
        var at = 0
        return {
            val chunk = macs.subList(at.coerceAtMost(macs.size), (at + BATCH).coerceAtMost(macs.size))
            at += BATCH
            val order = chunk.withIndex().associate { (i, m) -> m to i }
            if (chunk.isEmpty()) emptyList() else history.getAll(chunk).sortedBy { order[it.mac] ?: Int.MAX_VALUE }
        }
    }

    private fun exportDevices(activity: AppCompatActivity, scope: Scope, format: String) {
        launchExport(activity) {
            val db = AppDatabase.getInstance(activity)
            if (scope == Scope.HISTORY) {
                // Written a batch at a time: a long history doesn't fit in memory as one string.
                val history = db.knownDeviceDao()
                val macs = history.macsByLastSeen()
                if (macs.isEmpty()) { toast(activity, "No device history yet"); return@launchExport }
                val csv = format == "csv"
                shareWritten(activity, "rf_sentinel_device_history_${stamp()}.$format", if (csv) "text/csv" else "application/json", "Export") { out ->
                    DeviceExport.writeHistory(out, csv, historyBatches(history, macs))
                }
                return@launchExport
            }
            val session = sessionDevices()
            val (name, text, mime) = withContext(Dispatchers.Default) {
                when (scope) {
                    Scope.SESSION -> {
                        if (session.isEmpty()) return@withContext null
                        when (format) {
                            "csv" -> Triple("nearby_devices", DeviceExport.sessionCsv(session, flags), "text/csv")
                            "kml" -> {
                                if (session.none { it.path.isNotEmpty() }) return@withContext Triple("", "", "nogps")
                                Triple("nearby_devices", DeviceExport.sessionKml(session), "application/vnd.google-earth.kml+xml")
                            }
                            else -> Triple("nearby_devices", DeviceExport.pretty(DeviceExport.sessionJson(session, flags)), "application/json")
                        }
                    }
                    else -> {
                        val rows = db.knownDeviceDao().all()
                        if (rows.isEmpty()) return@withContext null
                        if (format == "csv") Triple("device_history", DeviceExport.historyCsv(rows), "text/csv")
                        else Triple("device_history", DeviceExport.pretty(DeviceExport.historyJson(rows)), "application/json")
                    }
                }
            } ?: run {
                toast(activity, if (scope == Scope.SESSION) "No devices heard yet - start scanning first" else "No device history yet")
                return@launchExport
            }
            if (mime == "nogps") {
                toast(activity, "No GPS positions yet - turn on location while scanning (follower alerts or GPS tagging)")
                return@launchExport
            }
            share(activity, "rf_sentinel_${name}_${stamp()}.$format", text, mime, "Export")
        }
    }

    /** Export one recorded trace: pick a format, then whether to include every device. */
    /** [snapshot]: a saved device list ([com.rfsentinel.app.data.Snapshots]) - no route, just the devices. */
    fun showTripExport(activity: AppCompatActivity, tripId: Long, snapshot: Boolean = false) {
        val formats = listOf("gpx", "kml", "geojson", "csv") + (if (snapshot) emptyList() else listOf("sightings")) + "sdr" + "wigle"
        val labels = listOfNotNull(
            if (snapshot) "GPX - device waypoints (GPS / map apps)" else "GPX - track + device waypoints (GPS / map apps)",
            "KML - Google Earth / My Maps",
            "GeoJSON - web maps, QGIS",
            if (snapshot) "CSV - devices in this snapshot (spreadsheet)" else "CSV - devices heard on this trace (spreadsheet)",
            if (snapshot) null else "CSV - every sighting with its position (spreadsheet)",
            "CSV - SDR and USB WiFi activity with time and position (spreadsheet)",
            "WiGLE CSV - upload to wigle.net"
        ).toTypedArray()
        MaterialAlertDialogBuilder(activity)
            .setTitle(if (snapshot) "Export snapshot" else "Export trace")
            .setItems(labels) { _, which ->
                val format = formats[which]
                if (format == "csv" || format == "sightings" || format == "sdr" || format == "wigle") {
                    exportTrip(activity, tripId, format, onlyFlagged = false)
                } else {
                    MaterialAlertDialogBuilder(activity)
                        .setTitle("Which devices?")
                        .setItems(arrayOf(if (snapshot) "All devices in the snapshot" else "All devices heard on the trace", "Flagged devices only")) { _, w ->
                            exportTrip(activity, tripId, format, onlyFlagged = w == 1)
                        }
                        .show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun exportTrip(activity: AppCompatActivity, tripId: Long, format: String, onlyFlagged: Boolean) {
        launchExport(activity) {
            // Make sure the latest buffered points are on disk before reading.
            if (com.rfsentinel.app.service.TripRecorder.activeTripId == tripId) {
                runCatching { com.rfsentinel.app.service.TripRecorder.flush(activity) }
            }
            val dao = AppDatabase.getInstance(activity).tripDao()
            val trip = dao.get(tripId) ?: run { toast(activity, "Trace not found"); return@launchExport }
            if (format == "sdr") {
                val text = withContext(Dispatchers.IO) { com.rfsentinel.app.service.SdrTrack.read(tripId) }
                    ?: run { toast(activity, "No SDR or USB WiFi activity on this ${if (trip.snapshot) "snapshot" else "trace"}: plug in the hardware and scan while it records"); return@launchExport }
                val safeName = trip.name.replace(Regex("[^A-Za-z0-9_-]+"), "_").trim('_').take(40)
                share(activity, "rf_sentinel_sdr_${safeName}.csv", text, "text/csv", "Export SDR and USB WiFi activity")
                return@launchExport
            }
            val points = dao.points(tripId)
            val devices = dao.devices(tripId)
            val pings = dao.pings(tripId)
            if (format == "sightings" && pings.isEmpty()) {
                toast(activity, "No sightings logged on this trace. Turn on Log every sighting in traces before recording.")
                return@launchExport
            }
            if (points.isEmpty() && devices.none { it.lat != null } && format != "csv" && format != "sightings") {
                toast(activity, if (trip.snapshot) "No device in this snapshot has a position" else "This trace has no GPS points yet")
                return@launchExport
            }
            val (text, mime, ext) = withContext(Dispatchers.Default) {
                when (format) {
                    "gpx" -> Triple(TripExport.gpx(trip, points, devices, onlyFlagged, pings), "application/gpx+xml", "gpx")
                    "kml" -> Triple(TripExport.kml(trip, points, devices, onlyFlagged, pings), "application/vnd.google-earth.kml+xml", "kml")
                    "geojson" -> Triple(TripExport.geoJson(trip, points, devices, onlyFlagged, pings), "application/geo+json", "geojson")
                    "sightings" -> Triple(TripExport.sightingsCsv(pings, devices), "text/csv", "csv")
                    "wigle" -> Triple(TripExport.wigleCsv(wiglePre(), devices, pings), "text/csv", "csv")
                    else -> Triple(TripExport.devicesCsv(devices), "text/csv", "csv")
                }
            }
            val safeName = trip.name.replace(Regex("[^A-Za-z0-9_-]+"), "_").trim('_').take(40)
            val kind = when (format) { "sightings" -> "sightings"; "wigle" -> "wigle"; else -> "trace" }
            share(activity, "rf_sentinel_${kind}_${safeName}.$ext", text, mime, "Export trace")
        }
    }

    /** WiGLE CSV's first line: the app and the phone, as WiGLE's own app writes it. */
    private fun wiglePre(): String {
        fun c(s: String?) = s.orEmpty().replace(",", " ")
        return "WigleWifi-1.6,appRelease=RFSentinel-${com.rfsentinel.app.BuildConfig.VERSION_NAME},model=${c(android.os.Build.MODEL)}," +
            "release=${c(android.os.Build.VERSION.RELEASE)},device=${c(android.os.Build.DEVICE)},display=${c(android.os.Build.DISPLAY)}," +
            "board=${c(android.os.Build.BOARD)},brand=${c(android.os.Build.BRAND)},star=Sol,body=3,subBody=0"
    }

    fun exportLog(activity: AppCompatActivity, format: String, name: String = "matches", none: String = "No matches logged yet",
                  load: suspend () -> List<DetectionEntity> = { AppDatabase.getInstance(activity).detectionDao().allForExport() }) {
        launchExport(activity) {
            val rows = load()
            val usable = if (format == "csv" || format == "json") rows else rows.filter { it.latitude != null && it.longitude != null }
            if (usable.isEmpty()) {
                toast(
                    activity,
                    if (format == "csv" || format == "json") none
                    else "No GPS-tagged matches yet - turn on GPS tagging in Settings"
                )
                return@launchExport
            }
            val text = when (format) {
                "gpx" -> gpx(usable)
                "kml" -> kml(usable)
                "json" -> DeviceExport.pretty(DeviceExport.matchesJson(usable))
                else -> csv(usable)
            }
            val mime = when (format) {
                "gpx" -> "application/gpx+xml"
                "kml" -> "application/vnd.google-earth.kml+xml"
                "json" -> "application/json"
                else -> "text/csv"
            }
            share(activity, "rf_sentinel_${name}_${stamp()}.$format", text, mime, "Export ${name.replace('_', ' ')}")
        }
    }

    private fun exportWatchlist(activity: AppCompatActivity) {
        launchExport(activity) {
            val json = OuiWatchlist.exportCustomJson(activity)
            share(activity, "rf_sentinel_watchlist_${stamp()}.json", json, "application/json", "Export watchlist")
        }
    }

    fun csv(rows: List<DetectionEntity>): String {
        val sb = StringBuilder("timestamp,mac,label,category,confidence,source,rssi,vendor,device_name,evidence,latitude,longitude\n")
        rows.forEach { r ->
            sb.append(ExportText.local(r.timestamp)).append(',')
                .append(r.mac).append(',')
                .append(q(r.label)).append(',')
                .append(r.category).append(',')
                .append(r.confidence).append(',')
                .append(q(r.source)).append(',')
                .append(r.rssi).append(',')
                .append(q(r.vendor)).append(',')
                .append(q(r.deviceName)).append(',')
                .append(q(r.evidence)).append(',')
                .append(r.latitude ?: "").append(',')
                .append(r.longitude ?: "").append('\n')
        }
        return sb.toString()
    }

    private fun q(s: String?): String = ExportText.csv(s)

    fun gpx(rows: List<DetectionEntity>): String {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<gpx version=\"1.1\" creator=\"RF Sentinel\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
        rows.forEach { r ->
            sb.append(String.format(Locale.US, "  <wpt lat=\"%.7f\" lon=\"%.7f\">\n", r.latitude, r.longitude))
            sb.append("    <time>").append(ExportText.iso(r.timestamp)).append("</time>\n")
            sb.append("    <name>").append(x(r.label)).append("</name>\n")
            sb.append("    <desc>").append(x("${r.category} ${r.confidence}% - ${r.mac} - ${r.rssi} dBm - ${r.evidence}")).append("</desc>\n")
            sb.append("    <type>").append(x(r.category)).append("</type>\n")
            sb.append("  </wpt>\n")
        }
        sb.append("</gpx>\n")
        return sb.toString()
    }

    fun kml(rows: List<DetectionEntity>): String {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<kml xmlns=\"http://www.opengis.net/kml/2.2\">\n<Document>\n")
        sb.append("  <name>RF Sentinel matches</name>\n")
        rows.forEach { r ->
            sb.append("  <Placemark>\n")
            sb.append("    <name>").append(x(r.label)).append("</name>\n")
            sb.append("    <description>").append(x("${ExportText.local(r.timestamp)} - ${r.category} ${r.confidence}% - ${r.mac} - ${r.rssi} dBm")).append("</description>\n")
            sb.append(String.format(Locale.US, "    <Point><coordinates>%.7f,%.7f,0</coordinates></Point>\n", r.longitude, r.latitude))
            sb.append("  </Placemark>\n")
        }
        sb.append("</Document>\n</kml>\n")
        return sb.toString()
    }

    private fun x(s: String): String = ExportText.xml(s)

    internal fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    /**
     * cache/exports, where every export and log file to share is written, emptied of files older than a day: once
     * shared they aren't needed, and a full export holds all the app's data. The .pcap being recorded stays.
     */
    internal fun exportsDir(context: Context): File = File(context.cacheDir, "exports").apply {
        mkdirs()
        val dayAgo = System.currentTimeMillis() - 24 * 3_600_000L
        listFiles()?.forEach { if (it.lastModified() < dayAgo && it != com.rfsentinel.app.usb.PcapRecorder.file) it.delete() }
    }

    internal suspend fun share(context: Context, fileName: String, content: String, mime: String, title: String) =
        shareWritten(context, fileName, mime, title) { it.write(content) }

    /** Writes the export file with [write] (on a background thread), then offers it in the share sheet. */
    internal suspend fun shareWritten(context: Context, fileName: String, mime: String, title: String,
                                      write: suspend (java.io.Writer) -> Unit) {
        val uri: Uri? = withContext(Dispatchers.IO) {
            val file = File(exportsDir(context), fileName)
            try {
                file.bufferedWriter().use { write(it) }
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            } catch (e: Exception) {
                file.delete()
                null
            } catch (e: OutOfMemoryError) {
                file.delete() // no half-written file left behind
                throw e
            }
        }
        if (uri == null) {
            toast(context, "Export failed")
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, title))
    }

    /** Offers saved [files] (in a FileProvider path) in the share sheet. */
    internal fun shareFiles(context: Context, files: List<File>, mime: String, subject: String, title: String) {
        val uris = ArrayList(files.mapNotNull {
            runCatching { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it) }.getOrNull()
        })
        if (uris.isEmpty()) { toast(context, "Nothing to share"); return }
        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND_MULTIPLE).setType(mime)
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            .putExtra(Intent.EXTRA_SUBJECT, subject)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), title))
    }

    private fun toast(context: Context, msg: String) = Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
}
