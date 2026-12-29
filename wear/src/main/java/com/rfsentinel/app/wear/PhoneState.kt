package com.rfsentinel.app.wear

import org.json.JSONException
import org.json.JSONObject

/** One line from the phone (link/WatchLink.kt there): what its scan sees now, and its newest alert. */
class PhoneState(val scanning: Boolean, val near: Int, val flagged: Int, val quiet: Boolean, val rows: List<Row>, val alert: Alert?) {
    class Row(val title: String, val text: String, val color: Int)
    class Alert(val id: Long, val title: String, val text: String)

    companion object {
        /** Null when the line isn't one. */
        fun parse(line: String): PhoneState? = try {
            val o = JSONObject(line)
            val rows = o.optJSONArray("rows")
            PhoneState(o.getBoolean("scan"), o.optInt("near"), o.optInt("flagged"), o.optBoolean("quiet"),
                (0 until (rows?.length() ?: 0)).map { i -> rows!!.getJSONObject(i).let { Row(it.getString("t"), it.optString("s"), it.optInt("c", -1)) } },
                o.optJSONObject("alert")?.let { Alert(it.getLong("id"), it.getString("t"), it.optString("s")) })
        } catch (_: JSONException) { null }
    }
}
