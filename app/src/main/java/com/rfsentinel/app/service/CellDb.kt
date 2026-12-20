package com.rfsentinel.app.service

import com.google.gson.JsonParser
import com.rfsentinel.app.detect.CellAnalyzer

/**
 * Where a real cell tower is, from beaconDB (public, no key; its cell data comes from Mozilla Location
 * Service's final dump). Only the serving cell's identity is sent, never your position, once per cell per
 * day. A fake station often copies a real cell's identity from somewhere else.
 */
object CellDb {

    /** Where the database puts a cell, and how sure it is (m). */
    class Look(val lat: Double, val lon: Double, val accuracyM: Int)

    private const val URL = "https://api.beacondb.net/v1/geolocate"
    private const val KEEP_MS = 24 * 3600_000L
    private const val MAX_CACHED = 500

    /** Cell key -> (when asked, answer; null = not in the database). */
    private val cache = LinkedHashMap<String, Pair<Long, Look?>>()
    private val busy = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun radio(r: CellAnalyzer.Rat) = when (r) {
        CellAnalyzer.Rat.GSM -> "gsm"; CellAnalyzer.Rat.WCDMA, CellAnalyzer.Rat.TDSCDMA -> "wcdma"
        CellAnalyzer.Rat.LTE -> "lte"; CellAnalyzer.Rat.NR -> "nr"; CellAnalyzer.Rat.CDMA -> null
    }

    /** What's known about [c] so far; asks in the background the first time. Null until there's an answer. */
    fun look(c: CellAnalyzer.Cell): Look? {
        if (!com.rfsentinel.app.util.Online.allowed(com.rfsentinel.app.util.Online.Service.TOWERS)) return null
        val body = request(c) ?: return null
        val now = System.currentTimeMillis()
        synchronized(cache) { cache[c.key]?.let { (at, l) -> if (now - at < KEEP_MS) return l } }
        if (busy.compareAndSet(false, true)) Thread({
            try {
                val l = ask(body)
                synchronized(cache) { cache[c.key] = now to l; while (cache.size > MAX_CACHED) cache.remove(cache.keys.first()) }
            } catch (e: Exception) {
                android.util.Log.w("CellDb", "lookup: ${e.javaClass.simpleName} ${e.message}")
            } finally { busy.set(false) }
        }, "celldb").apply { isDaemon = true }.start()
        return null
    }

    /**
     * The answer for [c] now, asking beaconDB on this thread when it isn't cached (call off the main thread): the
     * tower details' lookup, on a tap. Null: not in the database. Throws when beaconDB can't be reached.
     */
    fun lookupNow(c: CellAnalyzer.Cell): Look? {
        val body = request(c) ?: return null
        val now = System.currentTimeMillis()
        synchronized(cache) { cache[c.key]?.let { (at, l) -> if (now - at < KEEP_MS) return l } }
        val l = ask(body)
        synchronized(cache) { cache[c.key] = now to l; while (cache.size > MAX_CACHED) cache.remove(cache.keys.first()) }
        return l
    }

    /** The request for one cell, IP and area fallbacks off so the answer is that cell's or nothing. */
    internal fun request(c: CellAnalyzer.Cell): String? {
        val radio = radio(c.rat) ?: return null
        val mcc = c.mcc?.toIntOrNull() ?: return null
        val mnc = c.mnc?.toIntOrNull() ?: return null
        val area = c.area ?: return null
        val id = c.cellId ?: return null
        return """{"considerIp":false,"fallbacks":{"lacf":false,"ipf":false},"cellTowers":[{"radioType":"$radio",""" +
            """"mobileCountryCode":$mcc,"mobileNetworkCode":$mnc,"locationAreaCode":$area,"cellId":$id}]}"""
    }

    private fun ask(body: String): Look? {
        com.rfsentinel.app.util.Online.require(com.rfsentinel.app.util.Online.Service.TOWERS)
        val c = java.net.URL(URL).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 20_000
        c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("User-Agent", "${com.rfsentinel.app.BuildConfig.APPLICATION_ID}/${com.rfsentinel.app.BuildConfig.VERSION_NAME}")
        try {
            c.outputStream.use { it.write(body.toByteArray()) }
            return when (c.responseCode) {
                200 -> parse(c.inputStream.bufferedReader().use { it.readText() })
                404 -> null
                else -> throw java.io.IOException("HTTP ${c.responseCode}")
            }
        } finally { c.disconnect() }
    }

    internal fun parse(json: String): Look? {
        val o = JsonParser.parseString(json).asJsonObject
        val loc = o.getAsJsonObject("location") ?: return null
        return Look(loc.get("lat").asDouble, loc.get("lng").asDouble, o.get("accuracy")?.asDouble?.toInt() ?: 0)
    }

    internal fun putForTest(c: CellAnalyzer.Cell, l: Look?) = synchronized(cache) { cache[c.key] = System.currentTimeMillis() to l }
}
