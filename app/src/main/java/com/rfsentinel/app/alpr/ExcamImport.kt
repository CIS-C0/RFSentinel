package com.rfsentinel.app.alpr

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.util.Log
import com.rfsentinel.app.BuildConfig
import com.rfsentinel.app.util.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL

/** Imports an ExCam camera database (or a link page to one) picked by the user. */
object ExcamImport {
    private const val TAG = "ExcamImport"

    /** Reads [uri] and replaces the imported cameras. Returns a one-line summary; throws with a readable message. */
    suspend fun fromUri(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
        val input = context.contentResolver.openInputStream(uri) ?: error("Couldn't open the file")
        Excam.reader(input).use { r ->
            r.mark(64 * 1024)
            val first = r.readLine() ?: error("The file is empty")
            val link = Excam.link(first)
            if (link != null) {
                Log.i(TAG, "Link page, fetching its database")
                val summary = fromUrl(context, link.dataUrl)
                Prefs.setExcamLink(context, link.dataUrl)
                return@withContext summary
            }
            r.reset()
            Prefs.setExcamLink(context, "")
            save(context, r)
        }
    }

    private fun fromUrl(context: Context, url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "${BuildConfig.APPLICATION_ID}/${BuildConfig.VERSION_NAME}")
        }
        try {
            if (conn.responseCode != 200) error("Download failed: HTTP ${conn.responseCode}")
            return conn.inputStream.use { Excam.reader(it).use { r -> save(context, r) } }
        } finally {
            conn.disconnect()
        }
    }

    private fun save(context: Context, r: BufferedReader): String {
        val db = Excam.read(r)
        require(db.cameras.isNotEmpty()) { "No speed, red-light or plate cameras in this file" }
        AlprStore.setImported(context, db.cameras)
        Prefs.setExcamInfo(context, listOf(db.name.replace('|', ' '), db.date, db.revision, db.cameras.size, System.currentTimeMillis()).joinToString("|"))
        Log.i(TAG, "Imported ${db.cameras.size} cameras, skipped ${db.skipped}, revision ${db.revision}")
        return "${db.name}: ${db.cameras.size} cameras" + (if (db.date.isNotEmpty()) " · ${db.date}" else "")
    }

    fun remove(context: Context) {
        AlprStore.setImported(context, emptyList())
        Prefs.setExcamLink(context, "")
        Prefs.setExcamInfo(context, "")
    }

    /** Settings caption: what is imported, or null. */
    fun describe(context: Context): String? {
        val p = Prefs.excamInfo(context).split('|').takeIf { it.size >= 4 } ?: return null
        return "Imported: ${p[0]} · ${p[3]} cameras" + (if (p[1].isNotEmpty()) " · ${p[1]}" else "") +
            (if (Prefs.excamLink(context).isNotEmpty()) " · updates weekly on Wi-Fi" else "")
    }

    /** Weekly, on an unmetered network: fetch the linked database again when there's a link. */
    fun refreshIfDue(context: Context) {
        val url = Prefs.excamLink(context).takeIf { it.isNotEmpty() } ?: return
        val at = Prefs.excamInfo(context).split('|').getOrNull(4)?.toLongOrNull() ?: 0L
        if (System.currentTimeMillis() - at < DeflockBulk.REFRESH_MS) return
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        if (cm.isActiveNetworkMetered) return
        runCatching { fromUrl(context, url) }
            .onSuccess { Log.i(TAG, "Weekly refresh done") }
            .onFailure { Log.w(TAG, "Weekly refresh failed: ${it.javaClass.simpleName}") }
    }
}
