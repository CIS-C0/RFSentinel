package com.rfsentinel.app.util

import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.IOException

/**
 * Online services that contact a server on their own, each off until the user allows it: the server sees the phone's IP
 * address. Fetchers call [require] (blocked = an [IOException], handled like no network); screens ask with [ask] or [askAll].
 * Services the user starts with their own account or a button that names the server (WiGLE, RadioReference, Waze keys,
 * update check, firmware and model downloads) ask in their own place.
 */
object Online {
    enum class Service(val key: String, val label: String, val notice: String) {
        MAP("map", "Map tiles", "OpenFreeMap (or Mapbox, when chosen), and OpenStreetMap on car screens, draw the map: they see your IP address and the area shown."),
        ROADS("roads", "Road ahead", "OpenFreeMap and Overpass (OpenStreetMap) give the road you drive and what's ahead on it: they see your IP address and that area."),
        CAMERAS("cameras", "Camera locations", "Overpass (OpenStreetMap) and DeFlock give the mapped plate-reader, speed, red-light and surveillance cameras, police stations and gunshot detectors: they see your IP address and the area asked."),
        AIRCRAFT("aircraft", "Aircraft overhead", "adsb.fi and adsb.lol give police and government aircraft nearby: they see your IP address and an area around you."),
        TFR("tfr", "Flight restrictions", "The FAA gives the US temporary flight restrictions: it sees your IP address only."),
        TOWERS("towers", "Cell tower database", "beaconDB checks the cell towers your phone hears are known ones: it sees your IP address and those towers' IDs, which reveal roughly where you are."),
        NAV("nav", "Search and routes", "Photon, Nominatim, Overpass and Valhalla (OpenStreetMap community servers) find places, routes and speed limits: they see your IP address, what you search for and your route.")
    }

    class Blocked(s: Service) : IOException("${s.label} is off: allow it in Settings › Data & privacy › Online services")

    @Volatile private var ok: Set<Service> = emptySet()

    fun init(context: Context) {
        // The FOSS build's earlier camera question: a yes there is a yes here.
        if (!Prefs.onlineAsked(context) && Prefs.camerasAsked(context) && Prefs.autoCameras(context))
            Prefs.setOnlineAllowed(context, Service.CAMERAS.key, true)
        ok = Service.entries.filter { Prefs.onlineAllowed(context, it.key) }.toSet()
    }

    fun allowed(s: Service) = s in ok

    /** Allowed, and the network is fit for it: not while on [Satellite]. For fetches that run by themselves. */
    fun ready(s: Service) = s in ok && !Satellite.on

    /** Tests only: what is allowed, without a Context. */
    internal fun setForTest(s: Set<Service>) { ok = s }

    /** Throws [Blocked] while [s] isn't allowed: the first line of every fetch it covers. */
    fun require(s: Service) { if (s !in ok) throw Blocked(s); if (Satellite.on) throw Satellite.Waiting() }

    fun set(context: Context, s: Service, v: Boolean) {
        Prefs.setOnlineAllowed(context, s.key, v)
        ok = if (v) ok + s else ok - s
    }

    /** [then] at once when [s] is allowed; otherwise asks, and runs it only on yes. */
    fun ask(activity: AppCompatActivity, s: Service, then: () -> Unit = {}) {
        if (allowed(s)) { then(); return }
        // One question at a time (a search box asks on every letter).
        if (asking || activity.isFinishing || activity.isDestroyed) return
        asking = true
        MaterialAlertDialogBuilder(activity)
            .setTitle("Allow ${s.label.lowercase()}?")
            .setMessage(s.notice + "\n\nNothing about your scans is sent. You can change this any time in Settings › Data & privacy › Online services.")
            .setPositiveButton("Allow") { _, _ -> set(activity, s, true); then() }
            .setNegativeButton("Not now", null)
            .setOnDismissListener { asking = false }
            .show()
    }

    @Volatile private var asking = false

    private const val UPDATE_ROW = "Check for updates\nAsks GitHub for a newer version when the app opens: it sees your IP address. " +
        "If you installed from F-Droid, it already brings updates."

    /** Every service with a tick box, all unticked the first time; [then] after the answer. */
    fun askAll(activity: AppCompatActivity, then: () -> Unit = {}) {
        if (asking || activity.isFinishing || activity.isDestroyed) return
        asking = true
        val all = Service.entries
        // The update check's own question is the same kind of yes: one step, not two dialogs in a row. Unticked too.
        val updates = !Prefs.updateCheckAsked(activity) && !Prefs.autoUpdateCheck(activity)
        val rows = all.map { "${it.label}\n${it.notice}" } + if (updates) listOf(UPDATE_ROW) else emptyList()
        val ticked = BooleanArray(rows.size) { it < all.size && allowed(all[it]) }
        fun save(on: (Int) -> Boolean) {
            all.forEachIndexed { i, s -> set(activity, s, on(i)) }
            if (updates) { Prefs.setAutoUpdateCheck(activity, on(all.size)); Prefs.setUpdateCheckAsked(activity, true) }
            Prefs.setOnlineAsked(activity, true); then()
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle("Online services")
            .setMultiChoiceItems(rows.toTypedArray(), ticked) { _, i, v -> ticked[i] = v }
            .setPositiveButton("Save") { _, _ -> save { ticked[it] } }
            .setNegativeButton("Allow none") { _, _ -> save { false } }
            .setNeutralButton("Allow all") { _, _ -> save { true } }
            .setCancelable(false)
            .setOnDismissListener { asking = false }
            .show()
    }
}
