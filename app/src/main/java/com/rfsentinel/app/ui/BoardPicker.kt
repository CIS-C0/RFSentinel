package com.rfsentinel.app.ui

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.DialogInterface
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.CheckedTextView
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.text.bold
import androidx.core.text.buildSpannedString
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.rfsentinel.app.esp.BoardList
import com.rfsentinel.app.esp.MeshBle
import com.rfsentinel.app.esp.SavedBoard
import com.rfsentinel.app.link.LinkStore
import com.rfsentinel.app.link.MeshNode
import com.rfsentinel.app.link.NodePairing
import com.rfsentinel.app.util.HwLogs
import com.rfsentinel.app.util.Prefs

/** The boards and mesh radios chosen and those nearby, in one list: a tap uses one or stops using it. */
object BoardPicker {
    private const val SEARCH_MS = 12_000L
    private const val REFRESH_MS = 1_000L

    /** What a radio is doing, in words. [status]: its [MeshBle.State.status], null while not scanning; [pairing]: [NodePairing.words]. */
    internal fun words(chosen: Boolean, status: String?, live: Boolean, pairing: String?): String = when {
        pairing != null && "tap here" in pairing -> HardwareHelp.words(pairing) + ". Untick it, then tick it to try again"
        pairing != null -> pairing
        !chosen -> "not used"
        status == null -> "connects while scanning"
        live -> "connected"
        status.isEmpty() -> "used by Sentinel Link"
        else -> status.substringAfter(": ")
    }

    /** The second line of a row: state, signal when heard, and which one sends for Sentinel Link. */
    internal fun detail(words: String, rssi: Int?, node: Boolean, address: String): String =
        listOfNotNull(words, rssi?.let { "$it dBm" }, "sends for Sentinel Link".takeIf { node && "Sentinel Link" !in words }, address).joinToString(" · ")

    fun words(board: SavedBoard): String {
        val s = MeshBle.of(board.address)
        return words(true, s?.status, s?.live == true, NodePairing.words(board.address))
    }

    private class Row(val address: String, var name: String, var rssi: Int?)

    @SuppressLint("MissingPermission") // the caller asked for it
    private fun knownName(activity: AppCompatActivity, address: String): String? = runCatching {
        activity.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(address).name
    }.getOrNull()

    /** A row's text: the name, then what is known about it. */
    internal fun twoLines(name: String, detail: String): CharSequence = buildSpannedString {
        bold { append(name) }
        append("\n" + detail)
    }

    /** As tall as its text: the platform's row is one line high. */
    internal fun asRow(v: TextView) {
        val pad = (24 * v.resources.displayMetrics.density).toInt()
        v.layoutParams = AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        v.minimumHeight = pad * 2
        v.setPadding(pad, pad / 3, pad, pad / 3)
    }

    /** [changed] is called after each tap that changed the list, already saved. */
    fun show(activity: AppCompatActivity, changed: () -> Unit) {
        val pad = (24 * activity.resources.displayMetrics.density).toInt()
        // Chosen ones first, then in the order they are found: a row never moves under the finger.
        val rows = ArrayList<Row>()
        Prefs.boards(activity).forEach { rows += Row(it.address, it.name.ifEmpty { knownName(activity, it.address) ?: "Mesh radio" }, null) }

        fun chosen(r: Row) = BoardList.has(Prefs.boards(activity), r.address)
        fun label(r: Row): CharSequence {
            val on = chosen(r)
            val s = MeshBle.of(r.address)
            val node = LinkStore.meshOn(activity) && r.address.equals(LinkStore.meshNode(activity), ignoreCase = true)
            return twoLines(r.name, detail(if (node && !on) "used by Sentinel Link only" else words(on, s?.status, s?.live == true, NodePairing.words(r.address)),
                    r.rssi, node, r.address))
        }
        val adapter = object : ArrayAdapter<Row>(activity, android.R.layout.simple_list_item_multiple_choice, rows) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getView(position, convertView, parent) as CheckedTextView).apply {
                    val r = rows[position]
                    text = label(r)
                    isChecked = chosen(r)
                    asRow(this)
                }
        }
        val hint = TextView(activity).apply { textSize = 14f; setPadding(pad, pad / 2, pad, pad / 3) }
        // The hint scrolls with the rows, so a small screen still shows them.
        val list = ListView(activity).apply { addHeaderView(hint, null, false); this.adapter = adapter }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Boards and mesh radios")
            .setView(list)
            .setPositiveButton("Done", null)
            .setNeutralButton("Search again", null)
            .create()

        val how = "Tick the ones to use, up to ${BoardList.MAX}. Android asks for each one's PIN the first time: it's on its screen, or 123456 " +
            "without a screen. Tick only your own: a board can be given your group's key and, if you turn that on, your WiFi password.\n\n"
        var stop: (() -> Unit)? = null
        fun search() {
            hint.text = how + "Looking for boards nearby…"
            dialog.getButton(DialogInterface.BUTTON_NEUTRAL).isEnabled = false
            stop = MeshBle.find(activity, SEARCH_MS, each = { f ->
                val row = rows.firstOrNull { it.address.equals(f.address, ignoreCase = true) }
                if (row == null) rows += Row(f.address, f.name ?: "Mesh radio", f.rssi)
                else { row.rssi = f.rssi; f.name?.let { row.name = it } }
                if (row == null) adapter.notifyDataSetChanged()
            }) { ran ->
                dialog.getButton(DialogInterface.BUTTON_NEUTRAL).isEnabled = true
                hint.text = how + when {
                    !ran -> "The search didn't start: check that Bluetooth is on, then search again."
                    rows.isEmpty() -> "None found. Check that it has power, its Bluetooth is on, and no other phone or app (Meshtastic, MeshCore) is " +
                        "connected to it: it hides while one is. A new ESP32-S3 has to be flashed first, an OUI-SPY board has its own button, " +
                        "and a board plugged in by USB needs no pairing."
                    else -> "Search finished. A board connected to another phone or app doesn't show up."
                }
            }
        }
        list.setOnItemClickListener { _, _, i, _ ->
            val r = rows.getOrNull(i - list.headerViewsCount) ?: return@setOnItemClickListener
            if (toggle(activity, r.address, r.name)) changed()
            adapter.notifyDataSetChanged()
        }
        // Signal, pairing and connection change by themselves.
        var shown = emptyList<String>()
        val refresh = object : Runnable {
            override fun run() {
                if (!dialog.isShowing || activity.isDestroyed) return
                val now = rows.map { label(it).toString() }
                if (now != shown) { shown = now; adapter.notifyDataSetChanged() }
                list.postDelayed(this, REFRESH_MS)
            }
        }
        dialog.setOnDismissListener { stop?.invoke(); list.removeCallbacks(refresh) }
        dialog.show()
        dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener { search() }
        search()
        list.post(refresh)
    }

    /** Uses the radio at [address], or stops using it; false when nothing changed. */
    internal fun toggle(activity: AppCompatActivity, address: String, name: String): Boolean {
        fun say(s: String) = Toast.makeText(activity, s, Toast.LENGTH_LONG).show()
        val now = Prefs.boards(activity)
        if (BoardList.has(now, address)) {
            Prefs.setBoards(activity, BoardList.remove(now, address))
            HwLogs.meshRadio.log("Boards: one removed, ${now.size - 1} left")
            return true
        }
        if (now.size >= BoardList.MAX) {
            say("${BoardList.MAX} at most: your headset, watch and car need the phone's Bluetooth too. Untick one first")
            return false
        }
        // One PIN box at a time: a second pairing would end the first.
        if (NodePairing.active != null) { say("Finish pairing the other board first"); return false }
        Prefs.setBoards(activity, BoardList.add(now, SavedBoard(address, name)))
        HwLogs.meshRadio.log("Boards: one added, ${now.size + 1} chosen")
        if (MeshNode.pair(activity, address)) say("Android asks for a PIN: it's on the board's screen, or 123456")
        return true
    }
}
