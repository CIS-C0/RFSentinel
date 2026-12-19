package com.rfsentinel.app.service

import android.content.Context
import com.rfsentinel.app.detect.CellAnalyzer
import java.io.File
import java.util.zip.GZIPInputStream

/**
 * Where real cell towers are, from OpenCelliD (CC BY-SA 4.0), rebuilt monthly into 1° tiles on our site so
 * no one needs a key. Only the tile around you is fetched (its name says the area, to the degree: ~100 km),
 * kept for 30 days. A fake station either uses an identity no real tower has, or copies one from elsewhere.
 */
object CellDb {

    /** What the database says about a cell: where it is, or that it doesn't know it while knowing [operatorCells] of its network here. */
    class Look(val lat: Double?, val lon: Double?, val rangeM: Int, val operatorCells: Int)

    const val BASE_URL = "https://cis-c0.github.io/rfs-cells/t/"
    private const val REFRESH_MS = 30L * 24 * 3600_000
    private const val RETRY_MS = 6 * 3600_000L

    private class Tile(val cells: Map<String, IntArray>, val operators: Map<String, Int>)
    private val tiles = HashMap<String, Tile>()
    private val tried = HashMap<String, Long>()
    private val busy = java.util.concurrent.atomic.AtomicBoolean(false)

    fun tileName(lat: Double, lon: Double) = "${kotlin.math.floor(lat).toInt()}_${kotlin.math.floor(lon).toInt()}"

    /** Within ~10 km of the tile's edge a tower can be in the next tile: "not in the database" means little there. */
    fun nearEdge(lat: Double, lon: Double): Boolean {
        val fy = lat - kotlin.math.floor(lat); val fx = lon - kotlin.math.floor(lon)
        return fy < 0.1 || fy > 0.9 || fx < 0.13 || fx > 0.87
    }

    private fun radio(r: CellAnalyzer.Rat) = when (r) {
        CellAnalyzer.Rat.GSM -> 'G'; CellAnalyzer.Rat.WCDMA, CellAnalyzer.Rat.TDSCDMA -> 'U'
        CellAnalyzer.Rat.LTE -> 'L'; CellAnalyzer.Rat.NR -> 'N'; CellAnalyzer.Rat.CDMA -> 'C'
    }

    private fun opKey(r: Char, mcc: Int, mnc: Int) = "$r$mcc-$mnc"

    /** What the tile around [lat]/[lon] says about [c]; null when there's no tile (yet) or the cell lacks its identity. */
    @Synchronized
    fun look(c: CellAnalyzer.Cell, lat: Double, lon: Double): Look? {
        val mcc = c.mcc?.toIntOrNull() ?: return null
        val mnc = c.mnc?.toIntOrNull() ?: return null
        val area = c.area ?: return null
        val id = c.cellId ?: return null
        val t = tiles[tileName(lat, lon)] ?: return null
        val op = opKey(radio(c.rat), mcc, mnc)
        val v = t.cells["$op $area/$id"]
        return if (v != null) Look(v[0] / 1e4, v[1] / 1e4, v[2], t.operators[op] ?: 0) else Look(null, null, 0, t.operators[op] ?: 0)
    }

    /** Loads (or downloads, off the main thread) the tile around you. */
    fun ensure(context: Context, lat: Double, lon: Double) {
        val name = tileName(lat, lon)
        synchronized(this) { if (name in tiles) return }
        val now = System.currentTimeMillis()
        if (now - (tried[name] ?: 0L) < RETRY_MS || !busy.compareAndSet(false, true)) return
        tried[name] = now
        Thread({
            try {
                val dir = File(context.filesDir, "celldb").apply { mkdirs() }
                val f = File(dir, "$name.csv.gz")
                if (!f.exists() || now - f.lastModified() > REFRESH_MS) download(name, f)
                if (f.exists()) parse(f.readBytes()).let { synchronized(this) { tiles.clear(); tiles[name] = it } }
            } catch (e: Exception) {
                android.util.Log.w("CellDb", "tile: ${e.javaClass.simpleName} ${e.message}")
            } finally { busy.set(false) }
        }, "celldb").apply { isDaemon = true }.start()
    }

    private fun download(name: String, f: File) {
        val c = java.net.URL("$BASE_URL$name.csv.gz").openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 60_000
        c.setRequestProperty("User-Agent", "${com.rfsentinel.app.BuildConfig.APPLICATION_ID}/${com.rfsentinel.app.BuildConfig.VERSION_NAME}")
        try {
            when (c.responseCode) {
                200 -> { val tmp = File(f.path + ".part"); c.inputStream.use { i -> tmp.outputStream().use { i.copyTo(it) } }; tmp.renameTo(f) }
                404 -> { f.writeBytes(java.io.ByteArrayOutputStream().also { java.util.zip.GZIPOutputStream(it).close() }.toByteArray()) } // no towers there
                else -> android.util.Log.w("CellDb", "tile: HTTP ${c.responseCode}")
            }
        } finally { c.disconnect() }
    }

    /** Lines "R,mcc,mnc,area,cell,lat,lon,range" (R: G U L N C; lat/lon in 1e-4 degrees). */
    private fun parse(gz: ByteArray): Tile {
        val cells = HashMap<String, IntArray>()
        val ops = HashMap<String, Int>()
        GZIPInputStream(gz.inputStream()).bufferedReader().forEachLine { line ->
            val p = line.split(',')
            if (p.size < 8 || p[0].length != 1) return@forEachLine
            val op = opKey(p[0][0], p[1].toIntOrNull() ?: return@forEachLine, p[2].toIntOrNull() ?: return@forEachLine)
            cells["$op ${p[3]}/${p[4]}"] = intArrayOf(p[5].toIntOrNull() ?: return@forEachLine, p[6].toIntOrNull() ?: return@forEachLine,
                p[7].toIntOrNull() ?: 0)
            ops[op] = (ops[op] ?: 0) + 1
        }
        return Tile(cells, ops)
    }

    internal fun parseForTest(gz: ByteArray, name: String) = synchronized(this) { tiles[name] = parse(gz) }
}
