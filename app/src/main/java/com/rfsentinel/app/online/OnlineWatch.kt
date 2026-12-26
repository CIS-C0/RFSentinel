package com.rfsentinel.app.online

import android.content.Context
import android.location.Location
import com.rfsentinel.app.BuildConfig
import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.detect.Hit
import com.rfsentinel.app.util.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL

/**
 * The two internet sources, both off by default: police / government aircraft from community ADS-B
 * feeds (every 60 s), and Waze reports ([WazeWatch]: through the user's OpenWeb Ninja key or straight
 * from Waze, as often as Settings says). Aircraft send a position rounded to ~1 km. New sightings go to
 * [onAlert]; the strongest current one feeds the threat headline ([AmbientThreats]); [aircraftStatus] /
 * [wazeStatus] say how each source is doing (shown in Settings).
 */
class OnlineWatch(
    private val context: Context,
    private val scope: CoroutineScope,
    private val location: () -> Location?,
    onCallout: (String) -> Unit = {},
    private val onAlert: (Alert) -> Unit
) {
    /** A new sighting for the service to log and, if it clears the alert threshold, to alert on. */
    data class Alert(
        val hit: Hit,
        val lat: Double,
        val lon: Double,
        val key: String,
        /** What to say aloud; null for the short word of the hit. */
        val spoken: String? = null,
        /** Sound and voice, a notification only, or nothing beyond the log. */
        val level: WazePolice.Level = WazePolice.Level.LOUD,
        /** False for a sighting already logged that only now clears the alert threshold. */
        val log: Boolean = true
    )

    /** An answer other than 200. */
    internal class HttpError(val code: Int) : Exception("HTTP $code")

    private var aircraftJob: Job? = null
    private val loiter = PoliceAircraft.LoiterTracker()
    private val lastAircraftHit = HashMap<String, Long>()
    private val waze = WazeWatch(context, scope, location, onAlert, onCallout)

    /** Aircraft wanted: the category is on and Sentinel Link's "Show only the other Sentinels" is off. */
    private fun airOn() = Prefs.categoryEnabled(context, Category.AIRCRAFT) && !com.rfsentinel.app.link.LinkStore.ownSensorsOff(context)

    /** Starts or stops each source to match Settings (call on every scan (re)start and when Settings closes). */
    fun sync() {
        val wantAir = airOn() && Prefs.aircraftOnline(context)
        if (wantAir && aircraftJob?.isActive != true) {
            aircraftJob = scope.launch(Dispatchers.IO) {
                while (isActive) { runCatching { pollAircraft() }.onFailure { aircraftStatus = "Error: ${it.message}" }; delay(Prefs.aircraftPollSec(context) * 1000L) }
            }
        } else if (!wantAir) {
            aircraftJob?.cancel(); aircraftJob = null; AmbientThreats.aircraft = null
            aircraftStatus = if (airOn()) "Online feeds off: only aircraft your RTL-SDR hears" else ""
            PoliceAircraft.latest = emptyList()
        }
        waze.sync()
    }

    fun stop() {
        aircraftJob?.cancel()
        aircraftJob = null
        waze.stop()
        AmbientThreats.clear()
        PoliceAircraft.latest = emptyList()
    }

    private fun pollAircraft() {
        if (!com.rfsentinel.app.util.Online.allowed(com.rfsentinel.app.util.Online.Service.AIRCRAFT)) {
            aircraftStatus = "Off: allow aircraft overhead in Settings › Data & privacy › Online services"; return
        }
        if (com.rfsentinel.app.util.Satellite.on) { aircraftStatus = "On satellite: waiting for a normal network"; return }
        val me = location() ?: run { aircraftStatus = "Waiting for a GPS fix"; return }
        val registry = PoliceAircraft.load(context)
        var lastError: String? = null
        val radiusKm = Prefs.aircraftRadiusKm(context)
        val json = PoliceAircraft.feedUrls(me.latitude, me.longitude, radiusKm).firstNotNullOfOrNull { url ->
            runCatching { httpGet(url, emptyMap()) }.onFailure { lastError = it.message }.getOrNull()
        } ?: run { aircraftStatus = "ADS-B feeds unreachable" + (lastError?.let { " ($it)" } ?: ""); return }
        val planes = PoliceAircraft.parseFeed(json)
        val now = System.currentTimeMillis()
        var best: Hit? = null
        val seen = ArrayList<PoliceAircraft.Seen>(planes.size)
        synchronized(loiter) {
            for (p in planes) {
                val circling = loiter.update(p, now)
                val distanceM = PoliceAircraft.distance(p, me.latitude, me.longitude)
                val hit = PoliceAircraft.classify(p, registry, circling, distanceM, alertM = Prefs.aircraftAlertKm(context) * 1000.0)
                seen += PoliceAircraft.Seen(p, hit)
                if (hit == null) continue
                val loud = PoliceAircraft.alerts(hit, distanceM, Prefs.aircraftCircling(context), Prefs.aircraftAlertKm(context) * 1000.0)
                if (loud && (best == null || hit.confidence > best!!.confidence)) best = hit
                reportAircraft(hit, p.hex, p.lat, p.lon, loud, now, said(hit, distanceM, me, p))
            }
            loiter.prune(now)
            lastAircraftHit.entries.removeAll { now - it.value > AIRCRAFT_REPEAT_MS }
        }
        PoliceAircraft.latest = seen
        PoliceAircraft.latestAt = now
        AmbientThreats.aircraft = best?.let { now to AmbientThreats.Threat(it.confidence, it.label, Category.AIRCRAFT) }
        aircraftStatus = "Updated ${clock(now)}: ${planes.size} aircraft within ${com.rfsentinel.app.util.Units.km(radiusKm)}" +
            ((best ?: seen.mapNotNull { it.hit }.maxByOrNull { it.confidence })?.let { " · ${it.label}" } ?: ", none police")
    }

    /**
     * Aircraft heard by the RTL-SDR's own ADS-B receiver (no internet): checked like the feed's,
     * every couple of seconds. [unlocated]: addresses heard without a position, flagged only
     * when they are in the law-enforcement registry. True when one is police and in alert range (Stay on activity).
     */
    fun localAircraft(planes: List<PoliceAircraft.Plane>, unlocated: List<String>): Boolean {
        val now = System.currentTimeMillis()
        if (!airOn()) { PoliceAircraft.local = emptyList(); return false }
        val registry = PoliceAircraft.load(context)
        val me = location()
        val seen = ArrayList<PoliceAircraft.Seen>(planes.size)
        var best: Hit? = null
        synchronized(loiter) {
            for (p in planes) {
                val circling = loiter.update(p, now)
                val distanceM = me?.let { PoliceAircraft.distance(p, it.latitude, it.longitude) }
                val hit = PoliceAircraft.classify(p, registry, circling, distanceM, PoliceAircraft.VIA_LOCAL, Prefs.aircraftAlertKm(context) * 1000.0)
                seen += PoliceAircraft.Seen(p, hit)
                if (hit == null) continue
                val loud = PoliceAircraft.alerts(hit, distanceM, Prefs.aircraftCircling(context), Prefs.aircraftAlertKm(context) * 1000.0)
                if (loud && (best == null || hit.confidence > best!!.confidence)) best = hit
                reportAircraft(hit, p.hex, p.lat, p.lon, loud, now, said(hit, distanceM, me, p))
            }
            // No position: logged where you are, which is where it was heard; its distance is unknown, so no alert.
            if (me != null) for (hex in unlocated) PoliceAircraft.heardNearby(hex, registry)?.let {
                reportAircraft(it, hex, me.latitude, me.longitude, false, now)
            }
            loiter.prune(now)
        }
        PoliceAircraft.local = seen
        PoliceAircraft.localAt = now
        best?.let { best ->
            val cur = AmbientThreats.aircraft
            if (cur == null || now - cur.first > AIRCRAFT_MS || best.confidence >= cur.second.score)
                AmbientThreats.aircraft = now to AmbientThreats.Threat(best.confidence, best.label, Category.AIRCRAFT)
        }
        // Only an alerting one: a listed plane 40 km off would hold every ADS-B turn for the full 10 minutes.
        return best != null
    }

    /**
     * Aircraft another Sentinel sent over Sentinel Link: checked here like this phone's own (distance from here), so a
     * phone that only watches still lists and alerts for them. [quiet]: that path's alerts are off, they're only logged.
     */
    fun sharedAircraft(planes: List<PoliceAircraft.Plane>, via: String, quiet: Boolean) {
        if (planes.isEmpty() || !Prefs.categoryEnabled(context, Category.AIRCRAFT)) return
        val now = System.currentTimeMillis()
        val registry = PoliceAircraft.load(context)
        val me = location()
        val alertM = Prefs.aircraftAlertKm(context) * 1000.0
        var best: Hit? = null
        synchronized(loiter) {
            for (p in planes) {
                val circling = loiter.update(p, now)
                val distanceM = me?.let { PoliceAircraft.distance(p, it.latitude, it.longitude) }
                val hit = PoliceAircraft.classify(p, registry, circling, distanceM, "ADS-B shared by $via", alertM)
                PoliceAircraft.shared[p.hex] = now to PoliceAircraft.Seen(p, hit, via)
                if (hit == null) continue
                val loud = !quiet && PoliceAircraft.alerts(hit, distanceM, Prefs.aircraftCircling(context), alertM)
                if (loud && (best == null || hit.confidence > best!!.confidence)) best = hit
                reportAircraft(hit, p.hex, p.lat, p.lon, loud, now, said(hit, distanceM, me, p))
            }
            loiter.prune(now)
        }
        best?.let { best ->
            val cur = AmbientThreats.aircraft
            if (cur == null || now - cur.first > AIRCRAFT_MS || best.confidence >= cur.second.score)
                AmbientThreats.aircraft = now to AmbientThreats.Threat(best.confidence, best.label, Category.AIRCRAFT)
        }
    }

    /**
     * Logs an aircraft hit once per aircraft per 20 minutes; [loud] (strong and close, [PoliceAircraft.alerts]) also
     * alerts, once more when one that was only logged comes close. Called with [loiter] held.
     */
    /** What an aircraft alert says: kind, distance and direction (short voice: the kind only). */
    private fun said(hit: Hit, distanceM: Double?, me: Location?, p: PoliceAircraft.Plane): String? =
        if (com.rfsentinel.app.util.Spoken.short(context)) null else com.rfsentinel.app.util.Spoken.aircraft(
            hit, distanceM, me?.let { com.rfsentinel.app.ui.AircraftActivity.bearing(it.latitude, it.longitude, p.lat, p.lon) })

    private fun reportAircraft(hit: Hit, hex: String, lat: Double, lon: Double, loud: Boolean, now: Long, spoken: String? = null) {
        val key = if (loud) "$hex!" else hex
        if (now - (lastAircraftHit[key] ?: 0L) < AIRCRAFT_REPEAT_MS) return
        // Logged already while it was far: the alert needn't log it again.
        val loggedRecently = loud && now - (lastAircraftHit[hex] ?: 0L) < AIRCRAFT_REPEAT_MS
        lastAircraftHit[key] = now
        lastAircraftHit[hex] = now
        onAlert(Alert(hit, lat, lon, "air:$hex", spoken, level = if (loud) WazePolice.Level.LOUD else WazePolice.Level.LOG, log = !loggedRecently))
    }

    private fun clock(t: Long) = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(t))

    companion object {
        const val WAZE_KEY_NAME = "openwebninja_api_key"
        /** How long the receiver's own aircraft threat holds before a weaker one replaces it. */
        private const val AIRCRAFT_MS = 60_000L
        private const val AIRCRAFT_REPEAT_MS = 20 * 60_000L

        @Volatile var aircraftStatus = ""
        @Volatile var wazeStatus = ""

        /** A plain GET returning the body as text; throws [HttpError] for any answer other than 200. */
        internal fun httpGet(url: String, headers: Map<String, String>): String {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 20_000
                setRequestProperty("User-Agent", "${BuildConfig.APPLICATION_ID}/${BuildConfig.VERSION_NAME}")
                setRequestProperty("Accept", "application/json")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            try {
                if (c.responseCode != 200) throw HttpError(c.responseCode)
                return com.rfsentinel.app.util.DeviceHistoryImport.Limited(c.inputStream, 32L * 1024 * 1024).bufferedReader().use { it.readText() }
            } finally {
                c.disconnect()
            }
        }
    }
}
