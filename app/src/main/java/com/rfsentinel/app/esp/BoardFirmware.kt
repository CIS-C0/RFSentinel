package com.rfsentinel.app.esp

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * RFS-32 images from the web flasher's own files on RF Sentinel's site (tools/firmware_site.py writes them): in parts that leave
 * out the area with the Bluetooth pairings. Only fetched when the user taps for it, on a screen that says who sees the IP address.
 */
object BoardFirmware {
    private const val BASE = "https://cis-c0.github.io/RFSentinel/firmware/"
    private const val MAX_BYTES = 16 * 1024 * 1024
    private val FILE = Regex("""[A-Za-z0-9][A-Za-z0-9._-]*""")

    /** [env]: the build's name, as a board running it reports it. */
    data class Board(val env: String, val name: String, val version: String, val manifest: String)

    fun boards(get: (String) -> ByteArray = ::fetch): List<Board> = json {
        val a = JSONArray(String(get("boards.json")))
        (0 until a.length()).map { a.getJSONObject(it) }.map { Board(it.getString("env"), it.getString("name"), it.getString("version"), it.getString("manifest")) }
    }

    fun parts(board: Board, get: (String) -> ByteArray = ::fetch): List<EspFlasher.Part> = json {
        val a = JSONObject(String(get(board.manifest))).getJSONArray("builds").getJSONObject(0).getJSONArray("parts")
        val parts = (0 until a.length()).map { a.getJSONObject(it) }.map { EspFlasher.Part(it.getInt("offset"), get(it.getString("path"))) }
        if (parts.isEmpty() || parts.any { it.offset < 0 || it.offset % 0x1000 != 0 || it.data.isEmpty() }) throw IOException("the firmware list is damaged")
        parts
    }

    private fun <T> json(read: () -> T): T = try { read() } catch (e: org.json.JSONException) { throw IOException("the firmware list is damaged", e) }

    private fun fetch(file: String): ByteArray {
        if (!FILE.matches(file)) throw IOException("the firmware list is damaged")
        val c = URL(BASE + file).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 30_000
        c.setRequestProperty("User-Agent", "RFSentinel")
        try {
            if (c.responseCode != 200) throw IOException("GitHub answered ${c.responseCode}")
            return c.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16_384)
                while (true) {
                    val n = input.read(buf); if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_BYTES) throw IOException("the firmware is larger than expected")
                }
                out.toByteArray()
            }
        } finally { c.disconnect() }
    }
}
