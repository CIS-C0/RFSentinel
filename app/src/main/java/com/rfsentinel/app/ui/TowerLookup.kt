package com.rfsentinel.app.ui

import android.content.Intent
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.rfsentinel.app.detect.CellAnalyzer
import com.rfsentinel.app.service.CellDb
import com.rfsentinel.app.util.Units
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * A tower's details, with where beaconDB's public map puts the real tower: shown under [base] in [dialog] once it
 * answers, how far that is from [heardLat] / [heardLon] (where your phone heard it strongest, or where you are), and a
 * button to see it on the map. Only the cell's ID is sent (the same as the fake-tower check), on this tap.
 */
object TowerLookup {

    fun cell(rat: String, mcc: String?, mnc: String?, area: Int?, cellId: Long?): CellAnalyzer.Cell? {
        val r = runCatching { CellAnalyzer.Rat.valueOf(rat) }.getOrNull() ?: return null
        return CellAnalyzer.Cell(r, false, mcc, mnc, area, cellId, null)
    }

    fun attach(a: AppCompatActivity, dialog: AlertDialog, base: String, cell: CellAnalyzer.Cell?, heardLat: Double?, heardLon: Double?, heardWhat: String) {
        if (cell == null || CellDb.request(cell) == null) return
        if (!com.rfsentinel.app.util.Online.allowed(com.rfsentinel.app.util.Online.Service.TOWERS)) {
            dialog.setMessage("$base\n\nbeaconDB lookup: off (Settings › Data & privacy › Online services).")
            com.rfsentinel.app.util.Online.ask(a, com.rfsentinel.app.util.Online.Service.TOWERS) { if (dialog.isShowing) attach(a, dialog, base, cell, heardLat, heardLon, heardWhat) }
            return
        }
        dialog.setMessage("$base\n\nbeaconDB: looking up where this tower really is…")
        a.lifecycleScope.launch {
            val answer = withContext(Dispatchers.IO) { runCatching { CellDb.lookupNow(cell) } }
            if (!dialog.isShowing) return@launch
            val look = answer.getOrNull()
            dialog.setMessage(base + "\n\n" + when {
                answer.isFailure -> "beaconDB: couldn't reach it (no connection?)."
                look == null -> "beaconDB: not in its map. Its cell data stops in 2024, so newer towers are missing: not a sign of anything by itself."
                else -> text(look, heardLat, heardLon, heardWhat)
            })
            if (look != null) dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.apply {
                visibility = android.view.View.VISIBLE
                text = "Real tower on map"
                setOnClickListener {
                    dialog.dismiss()
                    a.startActivity(Intent(a, MapActivity::class.java)
                        .putExtra(MapActivity.EXTRA_NAV_NAME, "Cell tower (beaconDB)")
                        .putExtra(MapActivity.EXTRA_NAV_ADDRESS, "Within about ${Units.length(look.accuracyM.toDouble())}")
                        .putExtra(MapActivity.EXTRA_NAV_LAT, look.lat)
                        .putExtra(MapActivity.EXTRA_NAV_LON, look.lon)
                        .putExtra(MapActivity.EXTRA_NAV_PLAN, false)
                        .putExtra(MapActivity.EXTRA_SHOW_TOWERS, true))
                }
            }
        }
    }

    internal fun text(look: CellDb.Look, heardLat: Double?, heardLon: Double?, heardWhat: String): String {
        val at = String.format(Locale.US, "beaconDB puts this tower at %.5f, %.5f (within about %s).", look.lat, look.lon, Units.length(look.accuracyM.toDouble()))
        if (heardLat == null || heardLon == null) return at
        val km = com.rfsentinel.app.service.DeviceRegistry.metersBetween(heardLat, heardLon, look.lat, look.lon) / 1000
        val far = km >= maxOf(CellAnalyzer.FAR_TOWER_KM, 3.0 * look.accuracyM / 1000)
        return at + " That's ${Units.distance(km * 1000)} from $heardWhat." +
            if (far) " Much farther than a tower reaches: a fake station may be copying this real cell's identity." else ""
    }
}
