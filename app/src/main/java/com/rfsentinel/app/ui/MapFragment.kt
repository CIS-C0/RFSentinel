package com.rfsentinel.app.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Toast
import androidx.core.view.MenuProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.children
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.rfsentinel.app.data.AppDatabase
import com.rfsentinel.app.data.TripDeviceEntity
import com.rfsentinel.app.data.TripEntity
import com.rfsentinel.app.databinding.ActivityMapBinding
import com.rfsentinel.app.detect.DeviceIntel
import com.rfsentinel.app.nav.NavCamera
import com.rfsentinel.app.nav.NavSearchActivity
import com.rfsentinel.app.nav.Navigator
import com.rfsentinel.app.nav.Place
import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.detect.Tier
import com.rfsentinel.app.service.DeviceRegistry
import com.rfsentinel.app.service.ScanForegroundService
import com.rfsentinel.app.service.TripRecorder
import com.rfsentinel.app.util.Exporter
import com.rfsentinel.app.util.Permissions
import com.rfsentinel.app.util.Prefs
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * The map of a scan, on the chosen [MapEngine] - OpenFreeMap or Mapbox ([RfMap] draws it). Live mode
 * shows your position, the trace being recorded and everything detected around you; trip mode
 * shows a saved trace. Devices are drawn where YOUR phone was when their signal was strongest -
 * an approximation - unless pinpointed.
 *
 * The map button turns it: north up -> heading up -> 3D driving view (a real 3D camera that
 * follows your heading, your arrow low on the screen, closer in town and further ahead at speed).
 *
 * Shown full screen by [MapActivity] (a saved trace, a place to look at, a notification) and
 * embedded in the main screen's Map view, where the main screen's filter chips drive it and
 * its menu items are in the main screen's menu.
 *
 * Network use: the map (OpenFreeMap, or Mapbox when chosen in Settings), cached by the map engine.
 */
class MapFragment : Fragment() {

    companion object {
        private const val CCTV_FAIL = "cctvFail"
        private const val CCTV_MISSING = "cctvMissing"
        private val CCTV_NOTICES = listOf(CCTV_FAIL, CCTV_MISSING, "cctvPrivate", "cctvCount")
        /** Heading up turns the map only above this speed (~5 km/h): stopped, GPS bearing is noise. */
        const val HEADING_MIN_SPEED_MS = 1.4f
        const val EXTRA_TRIP_ID = "trip_id"
        /** Open the map centred here (e.g. a cell tower), without following your position. */
        const val EXTRA_CENTER_LAT = "center_lat"
        const val EXTRA_CENTER_LON = "center_lon"
        /** Turn the cell tower layer on. */
        const val EXTRA_SHOW_TOWERS = "show_towers"
        /**
         * An aircraft's ICAO address (hex): the map opens on where it is now when the ADS-B feed still
         * has it, else on [EXTRA_CENTER_LAT] / [EXTRA_CENTER_LON] (its last known position), with its details.
         */
        const val EXTRA_AIRCRAFT = "aircraft"
        /** A Waze report's id: the map opens on it ([EXTRA_CENTER_LAT] / [EXTRA_CENTER_LON]) with its details while it's current. */
        const val EXTRA_WAZE = "waze"
        /** Open the map on a place to get directions to: plans the routes to it at once. */
        const val EXTRA_NAV_NAME = "nav_name"
        const val EXTRA_NAV_ADDRESS = "nav_address"
        const val EXTRA_NAV_LAT = "nav_lat"
        const val EXTRA_NAV_LON = "nav_lon"
        /** False: the place shows with its card, no route asked for until Go (default true). */
        const val EXTRA_NAV_PLAN = "nav_plan"
        /** Inside the main screen (its chips drive the filter; the menu is a button on the map). */
        const val ARG_EMBEDDED = "embedded"
        private const val SEARCH_WORDS = "Where to?"
        internal const val GLASS_DARK = 0xFF2B3749.toInt()
        internal const val GLASS_LIGHT = 0xFFFFFFFF.toInt()

        /** [color] moved towards white or black until it stands out on [back] (3:1, the least for icons). */
        internal fun readableOn(color: Int, back: Int): Int {
            val to = if (androidx.core.graphics.ColorUtils.calculateLuminance(back) > 0.5) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            return (0..10).map { androidx.core.graphics.ColorUtils.blendARGB(color or 0xFF000000.toInt(), to, it / 10f) }
                .first { androidx.core.graphics.ColorUtils.calculateContrast(it, back) >= 3.0 }
        }
        /**
         * The last real heading, shared by every map (like [MapGps]): a map opened while stopped or crawling
         * turns the same way as the one before it, not north until you drive off.
         */
        @Volatile private var heldBearing: Float? = null
        /** A failed camera download stays in the status line this long (the retry runs after a minute). */
        private const val CAMERA_FAIL = "cameraFail"
        /** [MapStart]'s levels are the classic raster map's: the vector map's are this much lower. */
        private const val ZOOM_SHIFT = MapStart.VECTOR_SHIFT
        /** A map screen opening carries on from the other one's view if it was on screen this recently; older, it starts on where you are. */
        private const val SHARED_VIEW_MS = 30 * 60_000L
        /** Longer than a slow mobile connection needs for the first roads. */
        private const val TILES_LATE_MS = 12_000L
        /** 3D: your arrow this far down the map (navigation apps: about 70 %), so you see more road ahead. */
        internal const val ARROW_HEIGHT = 0.72

        fun create(args: Bundle) = MapFragment().apply { arguments = args }

        /**
         * 3D camera zoom from speed: close street level in town, wider on fast roads so the next
         * kilometre stays on screen (vector zoom levels: 17 up to 30 km/h, 15.4 from 110 km/h).
         */
        internal fun zoomFor(kmh: Float, base: Double = Prefs.MAP_ZOOM_WAZE): Double = when {
            kmh <= 30f -> base
            kmh >= 110f -> base - 1.6
            else -> base - (kmh - 30f) / 80f * 1.6
        }

        /** The shortest re-center delay: after panning or zooming, the map follows you again once this long (Settings > Map: longer) has passed without a touch. */
        const val RECENTER_AFTER_MS = 10_000L

        /**
         * Whether the live map should take you back to your position now: the setting is on, it is not following you, nobody is
         * looking at a place's card, you are driving (guided, or moving at walking pace or faster) and the map has been left alone
         * for [afterMs]. Parked and browsing, it stays where you put it.
         */
        internal fun shouldRecenter(enabled: Boolean, following: Boolean, live: Boolean, guiding: Boolean, speedMs: Float,
                                    placeCardOpen: Boolean, idleMs: Long, afterMs: Long = RECENTER_AFTER_MS): Boolean =
            enabled && live && !following && !placeCardOpen && idleMs >= afterMs && (guiding || speedMs >= HEADING_MIN_SPEED_MS)

        /** The flat views (north up / heading up) sit this much wider than the 3D view at the same default. */
        internal const val FLAT_ZOOM_OFFSET = 0.5

        /** 3D tilt from speed: 50° in town (junctions readable), up to 60° on fast roads (further down the road). */
        internal fun tiltFor(kmh: Float, base: Double = Prefs.MAP_TILT_DEFAULT, max: Double = MAX_TILT): Double = when {
            kmh <= 30f -> base
            kmh >= 110f -> base + 10.0
            else -> base + (kmh - 30f) / 80f * 10.0
        }.coerceAtMost(max)

        /** The most MapLibre tilts; Mapbox goes further ([MapEngine.Provider.maxTilt]). */
        internal const val MAX_TILT = 60.0

        /** Top padding (px) that puts the camera's focus - your arrow - [ARROW_HEIGHT] of the way down a [height] px map. */
        internal fun topPaddingFor(height: Int): Double = height * (2 * ARROW_HEIGHT - 1)
    }

    private var _binding: ActivityMapBinding? = null
    private val binding get() = _binding!!
    private val act get() = requireActivity() as androidx.appcompat.app.AppCompatActivity
    private val args get() = arguments ?: Bundle.EMPTY
    private val embedded get() = args.getBoolean(ARG_EMBEDDED, false)
    /**
     * Still on screen: delayed redraws / downloads and GPS callbacks can arrive after the map was
     * closed or the main screen's Map view turned off, and must then do nothing.
     */
    private val alive get() = _binding != null && isAdded && activity != null
    private var tripId: Long? = null
    private var trip: TripEntity? = null
    /** Which devices the map shows (live: every filter; a saved trace: those that work on saved devices). */
    private var filter = DeviceFilter.ALL
    private val filterChips = HashMap<DeviceFilter, com.google.android.material.chip.Chip>()
    private var centeredOnce = false
    /** The trace whose recording banner was hidden with its X. */
    private var recBannerHiddenFor: Long? = null
    /** The camera / CCTV download lines were hidden with the banner's X: they stay hidden until the map opens again. */
    private var downloadsHidden = false
    /** A camera / CCTV download line is on the banner now (its X hides those first). */
    private var downloadShown = false
    /** A download is in progress on the status line (its X hides progress for this screen), and the notices on it (see [Notices]). */
    private var progressShown = false
    private var noticesShown: List<String> = emptyList()
    /** The live map opened on a world view because nothing was known about where you are: zoom in with the first fix. */
    private var startedOnWorld = false
    /** The map keeps your position centred until you pan it yourself. */
    private var following = false
    /** 3D: you pinched - your zoom until the follow button. */
    private var userZoom = false
    /** The [MapScreens] write this map has shown (its view; its place card): a newer one is picked up on resume. */
    private var viewSeen = -1
    private var cardSeen = -1

    private var engine: MapEngine? = null
    private var nav: MapNav? = null
    private var navArgsHandled = false
    private var alertCards: AlertCardController? = null
    private var stopAlertCards: (() -> Unit)? = null
    private var stopLiveRead: (() -> Unit)? = null
    private var rf: RfMap? = null
    private val map: MapEngine? get() = rf?.map
    private var lastFix: Location? = null
    private var smoothKmh = -1f
    private var stopObservingBulk: (() -> Unit)? = null
    private val dateFmt = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)

    /** Where to? The search screen's answer: a destination (plan the routes) or a stop on the way. */
    private val searchLauncher = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode != android.app.Activity.RESULT_OK || !alive) return@registerForActivityResult
        val place = NavSearchActivity.placeOf(r.data) ?: return@registerForActivityResult
        when (r.data?.getStringExtra(NavSearchActivity.EXTRA_MODE)) {
            NavSearchActivity.MODE_STOP -> Navigator.addStop(act, place)
            // The pane on the main screen stays where it is: the card and routes open in it, and only a tap on
            // the guidance banner or arrival time goes to the full screen map.
            else -> nav?.showPlace(place, plan = true)
        }
    }

    private val navHost = object : MapNav.Host {
        override fun navLookAtRoute() {
            if (following) { following = false; applyMode(animate = false); styleFollowButton() }
        }

        override fun navGuidingChanged(on: Boolean) {
            if (!alive) return
            binding.root.keepScreenOn = on && Prefs.navKeepScreenOn(act)
            // The Record / Traces bar gives way to the arrival bar while you are being guided.
            // In the small pane the round buttons stay while guiding: they sit just above the arrival bar.
            if (!embedded) { binding.controls.visibility = if (on || immersive) View.GONE else View.VISIBLE; layoutBottomInset() }
            if (on) { following = true; userZoom = false; applyMode(animate = true); styleFollowButton() }
            else { lastZoomTarget = 0.0; applyMode(animate = true) } // the zoom for a turn goes with the guidance
            renderLive()
        }

        override fun navCheckStyle() {
            if (alive && rf != null && rf?.isDark != darkTiles()) loadStyle()
        }

        override fun navSearch(mode: String) = searchLauncher.launch(NavSearchActivity.intent(act, mode))

        override fun navOpenFull(place: Place?) = openFullMap(place)

        override fun navPanelsChanged() { if (alive) { renderLive(); fitSideButtonsSoon(); layoutBottomInset() } }
    }

    /** The map on its own screen, on [place] to plan a route to when given (else on the route being followed). */
    private fun openFullMap(place: Place?) {
        startActivity(fullMapIntent().apply {
            if (place != null) {
                putExtra(EXTRA_NAV_NAME, place.name); putExtra(EXTRA_NAV_ADDRESS, place.address)
                putExtra(EXTRA_NAV_LAT, place.lat); putExtra(EXTRA_NAV_LON, place.lon)
            }
        })
    }

    /** The map on its own screen, looking where this one looks (see [MapScreens], written as this one pauses). */
    private fun fullMapIntent() = Intent(act, MapActivity::class.java)

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = ActivityMapBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        tripId = args.getLong(EXTRA_TRIP_ID, -1).takeIf { it > 0 }
        if (!embedded) act.title = if (tripId == null) "Scan map" else "Recorded trace"

        // Full screen, edge-to-edge: keep the bottom-most panel above the navigation bar.
        if (!embedded) {
            basePad = listOf(binding.navCard, binding.navBar, binding.mapFilterScroll, binding.controls).map { it.paddingBottom }
            ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                bottomInset = bars.bottom
                layoutBottomInset()
                binding.statusBox.translationY = bars.top.toFloat()
                insets
            }
        }

        if (args.getBoolean(EXTRA_SHOW_TOWERS, false)) Prefs.setShowCellTowers(act, true)
        setupFilterChips()
        styleFollowButton()
        // Outlined "Traces" in the theme highlight (the stock dark teal was unreadable on dark themes).
        ChipStyle.accent(act).first.let { accent ->
            binding.tracesButton.setTextColor(accent)
            binding.tracesButton.strokeColor = android.content.res.ColorStateList.valueOf(accent)
        }
        // Long-press names an icon-only button; the ones whose meaning changes update it with their description.
        for (v in listOf(binding.searchButton, binding.searchPill, binding.fullscreenButton, binding.moreButton,
            binding.orientationButton, binding.centerButton)) androidx.appcompat.widget.TooltipCompat.setTooltipText(v, v.contentDescription)
        binding.centerButton.setOnClickListener { if (tripId == null) setFollow(true) else centerOnMe() }
        binding.tracesButton.setOnClickListener { startActivity(Intent(act, TripsActivity::class.java)) }
        binding.moreButton.setOnClickListener { showMore() }
        setupOrientationButton()
        setupMenu()
        if (!embedded) setupImmersiveButton()
        binding.bottomPanel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitSideButtonsSoon() }
        // The scale and the map credit sit just under the status banner, or at the very top when there is none.
        binding.statusBox.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> placeScaleBar(); if (embedded) fitSideButtonsSoon() }
        // Wider than tall: the round buttons become a row and the turn banner leaves them the right side. The small pane
        // resized: its side buttons fit again under the status line.
        binding.root.addOnLayoutChangeListener { _, l, t, r, bt, ol, ot, or, ob -> if (r - l != or - ol || bt - t != ob - ot) fitSideButtonsSoon() }

        createEngine(savedInstanceState, null)
        if (tripId == null) {
            nav = MapNav(act, binding, viewLifecycleOwner.lifecycleScope, embedded, { alive }, { rf }, { lastFix ?: knownFix() }, navHost)
                .also { it.setup() }
            // Alerts pop up over the full screen map only, never the main screen's split-view pane.
            if (!embedded) {
                val cards = AlertCardController(act, binding, { lastFix ?: knownFix() }) { lat, lon ->
                    navHost.navLookAtRoute()
                    rf?.map?.easeTo(lat, lon, ms = 500)
                }
                alertCards = cards
                stopAlertCards = AlertCards.addListener { cards.show(it) }
                // One that came in just before this screen opened (tapping its notification, say) is still shown.
                AlertCards.latest?.takeIf { System.currentTimeMillis() - it.atMs < 6_000L }?.let { cards.show(it) }
            }
            // Locate or pinpointing: the followed device's live signal, on the full screen map only (not the split-view pane).
            if (!embedded) {
                val live = LiveReadCard(binding.liveRead)
                stopLiveRead = LiveRead.addListener { live.show(it) }
            }
        } else {
            binding.searchButton.visibility = View.GONE
        }
        binding.map.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) applyMode(animate = false)
        }

        if (tripId == null) {
            observeBulk()
            binding.recordButton.setOnClickListener { toggleRecording() }
            viewLifecycleOwner.lifecycleScope.launch {
                viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    // A new or cleared Waze report is drawn at once, not at the next 3 s tick.
                    val stopWaze = com.rfsentinel.app.online.WazePolice.addListener {
                        activity?.runOnUiThread { if (alive && viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) renderLive() }
                    }
                    try {
                        while (isActive) {
                            renderLive()
                            // Cameras, CCTV and towers for the view: following you, the map never goes idle to ask for them.
                            rf?.safe("static") { rf?.maybeRedrawStatic() }
                            delay(3_000)
                        }
                    } finally {
                        stopWaze()
                    }
                }
            }
        } else {
            binding.recordButton.visibility = View.GONE
        }
        if (embedded) compactControls()
        binding.statusDismiss.setOnClickListener {
            // A download line goes first; the recording banner with the next tap.
            if (downloadShown) {
                if (progressShown) downloadsHidden = true
                noticesShown.forEach(Notices::hide)
            } else recBannerHiddenFor = TripRecorder.activeTripId
            renderLive()
        }
    }

    /** The main screen's filter chip, for the embedded map. */
    fun setFilter(f: DeviceFilter) {
        if (f == filter || _binding == null) { filter = f; rf?.filter = f; return }
        filter = f
        rf?.filter = f
        if (tripId != null) loadTrip() else renderLive()
        rf?.maybeRedrawStatic(force = true)
    }

    // ---- The map -----------------------------------------------------------------------------------

    /** The map engine chosen in Settings > Map; [restore] is where the one it replaces was looking. */
    private fun createEngine(state: Bundle?, restore: MapEngine.Camera?) {
        // The map's start-up is marked on disk until it has drawn: if the app dies in it, the next launch leaves the map off.
        safetyArmed = true
        MapSafety.arm(act, MapEngine.wanted(act))
        try {
            val e = MapEngine.create(act)
            engine = e
            e.onFailed = {
                if (alive && engine === e) {
                    android.widget.Toast.makeText(act, "Mapbox refused the map: showing OpenFreeMap. Add your own free token in Settings › Map & driving › Your Mapbox token", android.widget.Toast.LENGTH_LONG).show()
                    swapEngineIfChanged()
                }
            }
            markerKey = "" // the new engine has not been given the marker yet
            binding.map.addView(e.view, 0, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            // Map tiles not allowed yet: a button and the credit line say so, and a tap asks (the map is made again with them).
            val allowed = com.rfsentinel.app.util.Online.allowed(com.rfsentinel.app.util.Online.Service.MAP)
            val ask = View.OnClickListener { com.rfsentinel.app.util.Online.ask(act, com.rfsentinel.app.util.Online.Service.MAP) { swapEngineIfChanged() } }
            tilesAllowed = allowed
            tilesSeen = false
            mapButton(if (allowed) null else "The map is off · Turn it on") { ask.onClick(it) }
            e.onTiles = { if (!tilesSeen) { tilesSeen = true; _binding?.root?.post { if (alive && engine === e) mapButton(null) } } }
            binding.osmCredit.text = if (allowed) e.credit else "Map tiles off · tap to allow"
            binding.osmCredit.setOnClickListener(ask.takeUnless { allowed })
            e.onCreate(state)
            e.whenReady { if (alive && engine === e) onMapReady(e, restore) }
        } catch (t: Throwable) {
            // A native library that will not load, a graphics context that cannot be made: an error that can be caught
            // is told, not crashed on (and the saved view stops asking for the map).
            android.util.Log.w("MapFragment", "the map could not start", t)
            engine = null
            safetyArmed = false
            MapSafety.disarm(act)
            if (embedded) Prefs.viewPanes(act).let { if ("map" in it) Prefs.setViewPanes(act, it - "map") }
            binding.statusText.text = "The map can't start on this phone (${t.javaClass.simpleName}). Everything else works."
            binding.statusText.visibility = View.VISIBLE
        }
    }

    private var safetyArmed = false

    /** The map has been up for a few seconds: its start-up did not take the app down. */
    private fun mapWorked() {
        if (!safetyArmed) return
        safetyArmed = false
        MapSafety.worked(act)
    }

    /** What the map on screen was made with ([com.rfsentinel.app.util.Online]). */
    private var tilesAllowed = false
    /** This map has drawn some of its own data: roads, not only RF Sentinel's layers. */
    @Volatile private var tilesSeen = false

    /** An empty map says why, and a tap does something about it; null: nothing to say. */
    private fun mapButton(text: String?, tap: (View) -> Unit = {}) {
        binding.mapOffButton.visibility = if (text == null) View.GONE else View.VISIBLE
        binding.mapOffButton.text = text
        binding.mapOffButton.setOnClickListener(tap)
    }

    /** Allowed, on screen, and still nothing drawn: no internet, or something between the phone and the map server. */
    private val tilesLate = object : Runnable {
        override fun run() {
            if (!alive || tilesSeen || !tilesAllowed || !isResumed) return
            if (!binding.map.isShown) { waitForTiles(); return } // the map's pane is closed: nothing loads
            android.util.Log.w("MapFragment", "no map data after ${TILES_LATE_MS / 1000} s (${engine?.provider?.key}, satellite ${com.rfsentinel.app.util.Satellite.on})")
            mapButton("The map isn't loading · Try again") {
                Toast.makeText(act, if (com.rfsentinel.app.util.Satellite.on) "On satellite: the map waits for WiFi or normal mobile data"
                    else "Check the phone's internet. A VPN, private DNS or ad blocker can also block the map", Toast.LENGTH_LONG).show()
                mapButton(null)
                loadStyle()
            }
        }
    }

    private fun waitForTiles() {
        val root = _binding?.root ?: return
        root.removeCallbacks(tilesLate)
        if (tilesAllowed && !tilesSeen) root.postDelayed(tilesLate, TILES_LATE_MS)
    }

    /** Back from Settings with the other map provider chosen: the map changes in place, looking at the same spot. */
    private fun swapEngineIfChanged() {
        val old = engine ?: return
        // Map tiles can be allowed (or not any more) on another screen: Settings, or the full screen map over this one.
        val allowed = com.rfsentinel.app.util.Online.allowed(com.rfsentinel.app.util.Online.Service.MAP)
        if (old.provider == MapEngine.wanted(act) && tilesAllowed == allowed) return
        val cam = old.camera.takeIf { rf != null }
        rf = null
        old.onPause(); old.onStop(); old.onDestroy()
        binding.map.removeView(old.view)
        createEngine(null, cam)
        engine?.apply { onStart(); onResume() }
    }

    private fun onMapReady(m: MapEngine, restore: MapEngine.Camera?) {
        // The graphics crash comes the moment the map's surface is made, long before this: a few seconds on, the
        // start-up is over. (Waiting for the camera to go idle is not enough: it never does while guiding.)
        binding.root.postDelayed({ if (alive && engine === m) mapWorked() }, MapSafety.SETTLE_MS)
        val r = RfMap(act, m).also { rf = it }
        r.filter = filter
        r.tripMode = tripId != null
        r.onStaticChanged = { if (alive) { renderLive(); refreshServiceLocation() } }
        m.setMinZoom(2.0)
        // Two fingers in 3D: a pinch is your zoom now (until the follow button).
        m.onUserGesture = { touchedAt = android.os.SystemClock.elapsedRealtime(); if (following) userZoom = true }
        m.onFollowDismissed = { touchedAt = android.os.SystemClock.elapsedRealtime(); if (alive && following) { following = false; styleFollowButton() } }
        m.onCameraMove = { updateScale() }
        m.onIdle = { r.safe("static") { r.maybeRedrawStatic(); updateScale() } }
        m.onClick = { x, y -> r.safe("tap") { r.onTap(x, y, myPosition()) } }
        if (tripId == null) m.onLongClick = { lat, lon -> r.safe("long press") { nav?.onLongPress(lat, lon) } }
        if (restore != null) { m.jumpTo(restore.lat, restore.lon, restore.zoom); centeredOnce = true }
        else placeCameraAtStart(m)
        placeScaleBar()
        loadStyle()
    }

    private fun systemDark() = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
        android.content.res.Configuration.UI_MODE_NIGHT_YES

    /** The map's look: your choice (in the more menu), else - while guided - day or night where you are, else the phone's. */
    private fun darkTiles(): Boolean = Prefs.mapDark(act) ?: run {
        val here = if (Navigator.active && Prefs.navAutoNight(act)) lastFix ?: knownFix() else null
        if (here != null) com.rfsentinel.app.nav.Sun.isNight(here.latitude, here.longitude, System.currentTimeMillis()) else systemDark()
    }

    private fun loadStyle() {
        val r = rf ?: return
        waitForTiles()
        val dark = darkTiles()
        styleButtons()
        // Small and without a box, on a soft halo so it reads on any part of the map.
        binding.osmCredit.setTextColor(if (dark) 0xFFD5DCE6.toInt() else 0xFF3C4654.toInt())
        binding.osmCredit.setShadowLayer(3f * resources.displayMetrics.density, 0f, 0f, if (dark) 0xFF17202B.toInt() else 0xFFFFFFFF.toInt())
        r.loadStyle(dark) {
            if (!alive) return@loadStyle
            r.safe("location") { startLocation() }
            if (tripId != null) loadTrip() else renderLive()
            r.safe("static") { r.maybeRedrawStatic(force = true) }
            r.safe("nav") { nav?.redraw() }
            // Opened from a search on the main screen's map: the routes to that place.
            // (Not again after a rotation once you are being guided: that would plan a second route over the first.)
            if (!navArgsHandled && args.containsKey(EXTRA_NAV_LAT) && !Navigator.active) {
                navArgsHandled = true
                nav?.showPlace(Place(args.getString(EXTRA_NAV_NAME).orEmpty(), args.getString(EXTRA_NAV_ADDRESS).orEmpty(),
                    args.getDouble(EXTRA_NAV_LAT), args.getDouble(EXTRA_NAV_LON)), plan = args.getBoolean(EXTRA_NAV_PLAN, true))
            }
        }
    }

    /**
     * Where the map first looks: a place it was opened on (an aircraft, a Waze report, a tower), else
     * where you are or were (never open sea at street zoom), else a world view.
     */
    private fun placeCameraAtStart(m: MapEngine) {
        val planeHex = args.getString(EXTRA_AIRCRAFT)
        val wazeId = args.getString(EXTRA_WAZE)
        val focusPlane = planeHex?.let { com.rfsentinel.app.online.PoliceAircraft.current(it) }
        val focusWaze = wazeId?.let { com.rfsentinel.app.online.WazePolice.current(it) }
        val focus = focusPlane?.let { it.plane.lat to it.plane.lon }
            ?: focusWaze?.let { it.report.lat to it.report.lon }
            ?: if (args.containsKey(EXTRA_CENTER_LAT)) args.getDouble(EXTRA_CENTER_LAT) to args.getDouble(EXTRA_CENTER_LON) else null
        if (focus != null) {
            // Aircraft: room around it to see where it's going.
            m.jumpTo(focus.first, focus.second, (if (planeHex != null) 12.0 else 15.0) - ZOOM_SHIFT)
            centeredOnce = true
            binding.map.post {
                if (!alive) return@post
                when {
                    focusPlane != null -> rf?.showAircraft(focusPlane, myPosition())
                    focusWaze != null -> MapDialogs.showWaze(act, focusWaze)
                    planeHex != null -> Toast.makeText(act, "No longer in range: this is where it was last seen", Toast.LENGTH_LONG).show()
                    wazeId != null -> Toast.makeText(act, "This Waze report has expired: this is where it was", Toast.LENGTH_LONG).show()
                }
            }
            return
        }
        if (tripId != null) return // framed on the trace once it's loaded
        // The other map screen was looked at not long ago (opened full screen from the small map, or back to it):
        // carry on from its view rather than snap north.
        val shared = MapScreens.view?.takeIf { System.currentTimeMillis() - it.at < SHARED_VIEW_MS }
        if (shared != null) {
            viewSeen = MapScreens.version
            lookAsShared(m, shared)
            return
        }
        val knownFix = knownFix()
        val start = MapStart.camera(
            listOf(knownFix?.let { MapStart.Fix(it.latitude, it.longitude, it.time) }),
            Prefs.lastMapCenter(act), MapStart.savedZoom(Prefs.mapDefaultZoom(act) - FLAT_ZOOM_OFFSET), System.currentTimeMillis()
        )
        startedOnWorld = start.zoom <= MapStart.WORLD_ZOOM - ZOOM_SHIFT
        m.jumpTo(start.lat, start.lon, start.zoom)
        if (start.fresh) { centeredOnce = true; lastFix = knownFix }
        // Live map: keep your position centred until you pan away.
        if (Permissions.granted(act, android.Manifest.permission.ACCESS_FINE_LOCATION)) following = true
        styleFollowButton()
    }

    /** A live map, not a trace or a map opened on one thing (an aircraft, a Waze report, a place): its view is the one both map screens share. */
    private fun liveMap() = tripId == null &&
        !args.containsKey(EXTRA_CENTER_LAT) && !args.containsKey(EXTRA_AIRCRAFT) && !args.containsKey(EXTRA_WAZE)

    private fun lookAsShared(m: MapEngine, v: MapScreens.View) {
        m.jumpTo(v.lat, v.lon, v.zoom)
        m.easeTo(bearing = v.bearing, tilt = v.tilt, ms = 0)
        centeredOnce = true
        lastFix = knownFix()
        following = v.following && Permissions.granted(act, android.Manifest.permission.ACCESS_FINE_LOCATION)
        userZoom = following && v.userZoom
        styleFollowButton()
    }

    /** Leaving the screen: the other map screen opens on what this one shows. */
    private fun shareView() {
        if (!liveMap()) return
        val cam = map?.camera ?: return
        if (kotlin.math.abs(cam.lat) < 1e-4 && kotlin.math.abs(cam.lon) < 1e-4) return // it never looked anywhere
        MapScreens.save(MapScreens.View(cam.lat, cam.lon, cam.zoom, cam.bearing, cam.tilt, following, userZoom, System.currentTimeMillis()), nav?.card())
        viewSeen = MapScreens.version; cardSeen = MapScreens.version
    }

    /** Back on screen: what the other map screen showed since (its view, its place card and routes). */
    private fun pickUpShared() {
        if (!liveMap()) return
        if (cardSeen != MapScreens.version) { cardSeen = MapScreens.version; nav?.restore(MapScreens.card) }
        val m = map ?: return // not up yet: it starts on the shared view
        if (viewSeen != MapScreens.version) { viewSeen = MapScreens.version; MapScreens.view?.let { lookAsShared(m, it) } }
    }

    /** Your position (lat, lon) for distances in the details, when known. */
    private fun myPosition(): Pair<Double, Double>? =
        (lastFix ?: ScanForegroundService.lastFix)?.let { it.latitude to it.longitude }

    // ---- The map's buttons ----------------------------------------------------------------------------

    private val glass get() = if (darkTiles()) GLASS_DARK else GLASS_LIGHT
    private val glassInk get() = if (darkTiles()) 0xFFF2F5FA.toInt() else 0xFF3C4654.toInt()

    /**
     * A button's shadow, fixed at [z]. The order matters: the compat setters put their own animator back, and without one
     * the view keeps the FAB's old elevation, which showed as dark blotches under the capsule's see-through buttons.
     */
    private fun flatten(v: com.google.android.material.floatingactionbutton.FloatingActionButton, z: Float) {
        v.compatElevation = z
        v.compatPressedTranslationZ = 0f
        v.compatHoveredFocusedTranslationZ = 0f
        v.stateListAnimator = null
        v.elevation = z
        v.translationZ = 0f
    }

    /** One quiet material for every button, dark on the night map and white on the day map; only what is on takes the accent. */
    private fun styleButtons() {
        val b = _binding ?: return
        val d = resources.displayMetrics.density
        fun tint(c: Int) = android.content.res.ColorStateList.valueOf(c)
        val back = glass; val ink = glassInk
        b.sideButtons.background = android.graphics.drawable.GradientDrawable().apply { setColor(back); cornerRadius = 24 * d }
        b.sideButtons.elevation = 3 * d
        for (v in listOf(b.searchButton, b.fullscreenButton, b.moreButton, b.orientationButton, b.centerButton)) {
            // In the capsule a button has no disc of its own.
            val inside = v.parent === b.sideButtons
            v.backgroundTintList = tint(if (inside) 0 else back)
            flatten(v, if (inside) 0f else 3 * d)
            v.imageTintList = tint(ink)
        }
        b.searchPill.backgroundTintList = tint(back)
        b.searchPill.setTextColor(ink)
        b.searchPill.iconTint = tint(ink)
        styleOrientationButton()
        styleFollowButton()
    }

    private fun buttonInk(on: Boolean) = android.content.res.ColorStateList.valueOf(
        if (on) readableOn(ChipStyle.accent(act).first, glass) else glassInk)

    /** What is used now and then, one tap away instead of on top of the map. */
    private fun showMore() {
        val dark = darkTiles()
        val items = ArrayList<Triple<String, Int, () -> Unit>>()
        if (embedded) {
            if (!TripRecorder.isRecording) items += Triple("Record trace", com.rfsentinel.app.R.drawable.ic_record) { toggleRecording() }
            items += Triple("Traces", com.rfsentinel.app.R.drawable.ic_car_history) { startActivity(Intent(act, TripsActivity::class.java)) }
        }
        items += Triple(if (dark) "Light map" else "Dark map", if (dark) com.rfsentinel.app.R.drawable.ic_light_mode else com.rfsentinel.app.R.drawable.ic_dark_mode) {
            Prefs.setMapDark(act, !dark); loadStyle()
        }
        if (!embedded && !immersive) items += Triple("Hide the toolbars", com.rfsentinel.app.R.drawable.ic_fullscreen) { setImmersive(true) }
        // Problems whose banner has hidden but that are still true: one tap shows them again.
        for ((id, label) in listOf(CAMERA_FAIL to "Cameras not downloaded", CCTV_FAIL to "CCTV not downloaded", CCTV_MISSING to "CCTV areas missing")) {
            if (Notices.hidden(id)) items += Triple("⚠ $label", com.rfsentinel.app.R.drawable.ic_car_warning) { Notices.show(id); renderLive() }
        }
        items += Triple("Map settings", com.rfsentinel.app.R.drawable.ic_settings) { openMapSettings() }
        val ink = ChipStyle.onSurface(act)
        android.widget.PopupMenu(act, binding.moreButton).apply {
            items.forEachIndexed { i, (title, icon, _) ->
                menu.add(0, i, i, title).icon = androidx.appcompat.content.res.AppCompatResources.getDrawable(act, icon)?.mutate()?.apply { setTint(ink) }
            }
            if (android.os.Build.VERSION.SDK_INT >= 29) setForceShowIcon(true)
            setOnMenuItemClickListener { if (alive) items[it.itemId].third(); true }
            show()
        }
    }

    private fun openMapSettings() {
        startActivity(Intent(act, com.rfsentinel.app.settings.SettingsActivity::class.java)
            .putExtra(com.rfsentinel.app.settings.SettingsActivity.EXTRA_SECTION,
                com.rfsentinel.app.settings.SettingsActivity.SECTION_MAP))
    }

    // ---- Scale and credit ----------------------------------------------------------------------------

    private fun placeScaleBar() {
        val b = _binding ?: return
        val gap = (8 * resources.displayMetrics.density).toInt()
        val box = b.statusBox
        // On its side while guiding the banner fills the left and the arrival bar sits right under it: the credit goes
        // to the free top right corner instead of being hidden under the bar.
        val atEnd = wideScreen() && Navigator.active
        val y = (if (atEnd) box.translationY.toInt() + gap / 2 else if (box.height > 0) box.bottom + box.translationY.toInt() + gap else box.top + box.translationY.toInt()).coerceAtLeast(gap)
        // The credit wraps to a second line rather than run under the compass and follow buttons at the right.
        val d = resources.displayMetrics.density
        val (brandW, brandH) = engine?.brandingDp ?: (0f to 0f)
        if (brandW > 0f && !atEnd) {
            // Mapbox: its logo and info button at the very top, the credit line beside them, the scale under them.
            val rowH = (brandH * d).toInt()
            engine?.placeBranding(y, false)
            if (b.root.width > 0) setCreditWidth(b, (b.root.width - 84 * d - brandW * d).toInt().coerceAtLeast((100 * d).toInt()))
            b.osmCredit.translationX = brandW * d - b.osmCredit.left
            b.osmCredit.translationY = (y + (rowH - b.osmCredit.height) / 2).toFloat()
            b.scaleBar.translationY = (y + maxOf(rowH, b.osmCredit.height) + gap / 2).toFloat()
            placeGauge()
            return
        }
        b.scaleBar.translationY = y.toFloat()
        if (b.root.width > 0) setCreditWidth(b, (b.root.width - 84 * d).toInt().coerceAtLeast((140 * d).toInt()))
        val scaleH = if (b.scaleBar.visibility == View.VISIBLE) b.scaleBar.height else 0
        b.osmCredit.translationY = (y + scaleH).toFloat()
        b.osmCredit.translationX = if (atEnd && b.osmCredit.width > 0) (b.root.width - b.osmCredit.width - b.osmCredit.left - gap).toFloat() else 0f
        // Mapbox's logo and info button just under the credit line.
        engine?.placeBranding(y + scaleH + b.osmCredit.height + gap / 2, atEnd)
        placeGauge()
    }

    /** TextView.setMaxWidth asks for a layout pass even when the width is the same: set it only when it changes (this runs from layout listeners). */
    private fun setCreditWidth(b: ActivityMapBinding, px: Int) {
        if (b.osmCredit.maxWidth != px) b.osmCredit.maxWidth = px
    }

    /** The CCTV line on one short line for the small pane: "CCTV 7/8 · 60 found". */
    private fun shortCctv(line: String) =
        line.replace("CCTV: downloading around you, ", "CCTV ").replace(" areas, ", " · ").replace(" area, ", " · ")

    private fun updateScale() {
        val m = map ?: return
        val b = _binding ?: return
        // The small pane while guiding has no room for it between the turn banner and the buttons above the
        // arrival bar: the credit moves up in its place.
        if ((embedded || wideScreen()) && Navigator.active) {
            if (b.scaleBar.visibility != View.GONE) { b.scaleBar.visibility = View.GONE; placeScaleBar() }
            return
        }
        val was = b.scaleBar.visibility
        // Tilted, the scale differs across the screen: no single scale to show.
        if (m.camera.tilt > 5) { b.scaleBar.visibility = View.INVISIBLE; if (was != View.INVISIBLE) placeScaleBar(); return }
        b.scaleBar.visibility = View.VISIBLE
        if (was != View.VISIBLE) placeScaleBar()
        // Measured on the ground between two points 100 px apart across the middle of the map.
        val w = b.map.width; val h = b.map.height
        if (w < 200 || h == 0) return
        val a = m.toLatLon(w / 2f - 50f, h / 2f) ?: return
        val z = m.toLatLon(w / 2f + 50f, h / 2f) ?: return
        b.scaleBar.setMetersPerPixel(DeviceRegistry.metersBetween(a.first, a.second, z.first, z.second) / 100.0)
    }

    // ---- Embedded in the main screen ------------------------------------------------------------------

    /**
     * Inside the main screen the map shares the space: search, more and full screen in one row along the bottom (and a
     * red stop button while a trace records) instead of the bar under it; the compass and follow stay on the right.
     */
    private fun compactControls() {
        binding.controls.visibility = View.GONE
        binding.searchButton.visibility = View.GONE // the pill instead
        binding.compactControls.visibility = View.VISIBLE
        binding.recordFab.setOnClickListener { toggleRecording() }
        binding.recordFab.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFFB3261E.toInt())
        binding.recordFab.imageTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
        // The map on its own screen, with its Record trace / Traces bar and its own filter chips.
        binding.fullscreenButton.visibility = View.VISIBLE
        binding.fullscreenButton.setOnClickListener { startActivity(fullMapIntent()) }
        val gap = (8 * resources.displayMetrics.density).toInt()
        for (v in listOf(binding.moreButton, binding.fullscreenButton)) {
            (v.parent as? ViewGroup)?.removeView(v)
            binding.compactControls.addView(v, android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = gap })
        }
        styleButtons()
        binding.statusText.textSize = 12f
        // On a narrower screen the row of round buttons would run into the compass and follow buttons at the right.
        val relayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitSideButtonsSoon() }
        binding.root.addOnLayoutChangeListener(relayout)
        binding.compactControls.addOnLayoutChangeListener(relayout)
        binding.navCard.addOnLayoutChangeListener(relayout)
        binding.navBar.addOnLayoutChangeListener(relayout)
    }

    /**
     * Under the place card or the arrival bar, the compass and follow buttons stack in the same column and
     * would squeeze the card's buttons off the bottom of a short pane. They give way, the compass first,
     * when the card (at the height it needs) and they do not all fit; they come back when the card goes.
     */
    private fun fitSideButtons() {
        val b = _binding ?: return
        if (!embedded || b.root.height == 0) return
        val d = resources.displayMetrics.density
        val panel = listOf(b.navCard, b.navBar).firstOrNull { it.visibility == View.VISIBLE }
        var hide = emptyList<View>()
        val fab = roundButtonSize() + 16 * d // a button and its margin
        if (panel == null && (b.statusText.visibility == View.VISIBLE || b.mapOffButton.visibility == View.VISIBLE) && b.statusBox.height > 0) {
            // The status line at the top of a short pane: the column of buttons under it gives way, the compass first.
            val top = b.statusBox.top + b.statusBox.translationY + b.statusBox.height + 4 * d
            val rowLift = if (rowCrowdsSideButtons()) b.compactControls.height + 8 * d else 0f
            val room = b.root.height - 8 * d - rowLift - top
            hide = when {
                2 * fab <= room -> emptyList()
                fab <= room -> listOf(b.orientationButton)
                else -> listOf(b.orientationButton, b.centerButton)
            }
        }
        if (panel != null) {
            panel.measure(View.MeasureSpec.makeMeasureSpec(b.root.width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            // The turn banner (and the credit under it) take the top of the pane while guiding.
            val top = if (b.navBanner.visibility == View.VISIBLE) b.statusBox.bottom + b.statusBox.translationY + 8 * d else 0f
            val room = b.root.height - 8 * d - top
            // The round buttons ride above the arrival bar (the card hides them) and, when they are too wide to sit
            // beside the compass and follow buttons, those rise above them.
            val rowLift = if (rowCrowdsSideButtons()) b.compactControls.height + 8 * d else 0f
            val used = panel.measuredHeight + rowLift
            hide = when {
                used + 2 * fab <= room -> emptyList()
                used + fab <= room -> listOf(b.orientationButton)
                else -> listOf(b.orientationButton, b.centerButton)
            }
        }
        for (v in listOf(b.orientationButton, b.centerButton)) {
            val want = if (v in hide) View.GONE else View.VISIBLE
            if (v.visibility != want) v.visibility = want
        }
        // No empty capsule.
        val capsule = if (hide.size == 2) View.GONE else View.VISIBLE
        if (b.sideButtons.visibility != capsule) b.sideButtons.visibility = capsule
    }

    private var bottomInset = 0
    private var basePad: List<Int> = emptyList()

    /**
     * The navigation bar's height is added under the panel that is really at the bottom (the Record / Traces
     * bar, or the filter chips while guiding), not under every panel: the place card sits above the chips and
     * the Record bar, and carrying the inset too left a big empty band between its buttons and the chips.
     */
    private fun layoutBottomInset() {
        val b = _binding ?: return
        if (embedded || basePad.isEmpty()) return
        val panels = listOf(b.navCard, b.navBar, b.mapFilterScroll, b.controls)
        val last = panels.lastOrNull { it.visibility == View.VISIBLE }
        val six = (6 * resources.displayMetrics.density).toInt()
        panels.forEachIndexed { i, p ->
            val want = if (p === last) bottomInset + six else basePad[i]
            if (p.paddingBottom != want) p.updatePadding(bottom = want)
        }
    }

    private var sidePending = false

    /** Changing visibility or padding inside a layout pass is not reliably laid out again: do it right after. */
    private fun fitSideButtonsSoon() {
        val b = _binding ?: return
        if (sidePending) return
        sidePending = true
        b.root.post { sidePending = false; if (_binding != null) { arrangeForShape(); sizeSideButtons(); fitCompactRow(); liftSideButtons(); fitSideButtons(); placeGauge(); refollowForPanels() } }
    }

    /**
     * The small pane's row (search, stop recording, more, full screen) must fit the
     * pane's width whatever it is: the space between them shrinks first (down to none), then the buttons themselves
     * (down to 32 dp), so the last one is never cut off at the edge.
     */
    private fun fitCompactRow() {
        val b = _binding ?: return
        val row = b.compactControls
        if (!embedded || row.visibility != View.VISIBLE || row.width == 0 || b.root.width == 0) return
        val d = resources.displayMetrics.density
        val kids = row.children.filter { it.visibility != View.GONE }.toList()
        if (kids.size < 2) return
        // The search pill keeps its words only where they fit beside the other buttons and the capsule at the right.
        val pill = b.searchPill
        val words = pill.paint.measureText(SEARCH_WORDS) + (12 + 20 + 6 + 14) * d
        val label = if (words + (kids.size - 1) * 56 * d + 78 * d <= b.root.width) SEARCH_WORDS else ""
        if (pill.text.toString() != label) {
            pill.text = label
            pill.iconPadding = if (label.isEmpty()) 0 else (6 * d).toInt()
            val side = ((if (label.isEmpty()) 14 else 12) * d).toInt()
            pill.setPaddingRelative(side, pill.paddingTop, (14 * d).toInt(), pill.paddingBottom)
            return // laid out again, and this runs again after
        }
        val fabs = kids.filterIsInstance<com.google.android.material.floatingactionbutton.FloatingActionButton>()
        val natural = roundButtonSize()
        // A pane that got shorter: no button over its size (the row is laid out again, and this runs again after).
        val tooBig = fabs.filter { (if (it.customSize > 0) it.customSize else it.width) > natural }
        if (tooBig.isNotEmpty()) { tooBig.forEach { it.customSize = natural }; return }
        // Worked out from what is on screen now: how much room is left (or missing) between the row's end and the pane's edge.
        val diff = b.root.width - (8 * d).toInt() - row.left - row.width
        if (kotlin.math.abs(diff) < 2) return
        val gapMax = (8 * d).toInt()
        val curGap = (kids[1].layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart ?: return
        val gap = curGap + diff / (kids.size - 1)
        fun setGap(g: Int) = kids.forEachIndexed { i, v ->
            val lp = v.layoutParams as? ViewGroup.MarginLayoutParams ?: return@forEachIndexed
            val want = if (i == 0) 0 else g
            if (lp.marginStart != want) { lp.marginStart = want; v.layoutParams = lp }
        }
        // One size for the whole row, so no button ends up smaller than the others.
        fun resize(by: Int) {
            val now = fabs.maxOf { if (it.customSize > 0) it.customSize else it.width }
            val to = (now + by).coerceIn((32 * d).toInt(), natural)
            for (f in fabs) if (to != f.customSize) f.customSize = to
        }
        when {
            gap in 0..gapMax -> setGap(gap)
            // More room than the spacing needs: the buttons grow back to their size.
            gap > gapMax -> { setGap(gapMax); if (fabs.isNotEmpty()) resize((diff - (gapMax - curGap) * (kids.size - 1)) / fabs.size) }
            // Not enough even without spacing: the buttons get smaller (not under 32 dp).
            // The invisible 48 dp touch frame goes too, or the buttons never get narrower than it.
            else -> { setGap(0); fabs.forEach { if (it.shouldEnsureMinTouchTargetSize()) it.setEnsureMinTouchTargetSize(false) }
                if (fabs.isNotEmpty()) resize((diff + curGap * (kids.size - 1)) / fabs.size) }
        }
    }

    /**
     * The small map's round buttons: their usual 40 dp, or smaller in a short pane (landscape, split screen), about a
     * seventh of its height, not under 32 dp.
     */
    private fun roundButtonSize(): Int {
        val d = resources.displayMetrics.density
        val h = _binding?.root?.height ?: 0
        return if (!embedded || h == 0) (40 * d).toInt() else (h * 0.14f).coerceIn(32 * d, 40 * d).toInt()
    }

    /** The follow and north-up buttons at the side take the same size as the row's. */
    private fun sizeSideButtons() {
        val b = _binding ?: return
        if (!embedded) return
        val size = roundButtonSize()
        for (f in listOf(b.orientationButton, b.centerButton)) if (f.customSize != size) f.customSize = size
        // The pill's touch area reaches 4 dp over and under what is drawn.
        val high = size + (8 * resources.displayMetrics.density).toInt()
        b.searchPill.layoutParams.let { if (it.height != high) { it.height = high; b.searchPill.layoutParams = it } }
    }

    private var origBasePad: List<Int>? = null
    private var compactLand = false
    private var landPad = -1

    /**
     * On its side every row of the screen counts: less padding in the turn banner, the arrival bar, the chips and the
     * Record bar. The padding is a share of the screen's height (between 4 and 12 dp), so a short phone gets less and a
     * tall tablet keeps the usual.
     */
    private fun compactForLandscape(on: Boolean) {
        val b = _binding ?: return
        val d = resources.displayMetrics.density
        for (c in b.mapFilterChips.children) (c as? com.google.android.material.chip.Chip)?.setEnsureMinTouchTargetSize(!on)
        val pad = if (on) (b.root.height * 0.017f).toInt().coerceIn((4 * d).toInt(), (12 * d).toInt()) else (12 * d).toInt()
        if (on == compactLand && pad == landPad) return
        compactLand = on; landPad = pad
        val small = pad / 3 // the bars' own top and bottom: a third of the banner's
        b.navBanner.setPadding(pad, pad, pad, pad)
        b.navDistance.textSize = if (on) 22f else 28f
        (b.navLanes.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = if (on) small else (8 * d).toInt()
        (b.navThen.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = if (on) 0 else (6 * d).toInt()
        b.navEta.textSize = if (on) 17f else 20f
        b.navBar.updatePadding(top = if (on) 0 else (6 * d).toInt())
        b.controls.updatePadding(top = if (on) small else (6 * d).toInt())
        val orig = origBasePad ?: basePad.also { origBasePad = it }
        basePad = orig.mapIndexed { i, v -> if (on && (i == 1 || i == 3)) small else v } // the arrival bar and the Record bar
        layoutBottomInset()
        b.root.requestLayout()
    }

    /** The full screen map is wider than tall (a phone on its side). */
    private fun wideScreen(): Boolean { val b = _binding ?: return false; return !embedded && b.root.width > b.root.height && b.root.height > 0 }

    /**
     * On its side the screen has no height for a column of round buttons under the turn banner (they climbed
     * under the toolbar and the banner's mute button): they become a row above the bottom panels, at the right, and
     * the banner and the alert card stop at about half the width so the two never meet. Upright: the column as before.
     */
    private fun arrangeForShape() {
        val b = _binding ?: return
        if (embedded || b.root.width == 0) return
        val wide = wideScreen()
        val want = if (wide) android.widget.LinearLayout.HORIZONTAL else android.widget.LinearLayout.VERTICAL
        if (b.sideButtons.orientation != want) b.sideButtons.orientation = want
        val d = resources.displayMetrics.density
        // The banner gets what the row of buttons leaves (each is about 62 dp with its margin), not less than 40% of the width.
        val shown = b.sideButtons.children.count { it.visibility != View.GONE }
        val rowW = (shown * 62 * d + 24 * d).toInt()
        val width = if (wide) (b.root.width - rowW).coerceIn((b.root.width * 0.4f).toInt(), (520 * d).toInt().coerceAtLeast((b.root.width * 0.4f).toInt()))
            else ViewGroup.LayoutParams.MATCH_PARENT
        val lp = b.statusBox.layoutParams
        if (lp.width != width) { lp.width = width; b.statusBox.layoutParams = lp }
        compactForLandscape(wide)
        updateScale() // while guiding on its side the scale gives its place to the credit, as in the small pane
        placeScaleBar()
    }

    /**
     * The compass and follow buttons sit at the right edge, the round buttons along the bottom-left. When the
     * pane is too narrow for both side by side the compass and follow buttons move up above the row instead of
     * lying under it. Worked out from sizes alone, so it settles in one pass.
     */
    private fun liftSideButtons() {
        val b = _binding ?: return
        val row = b.compactControls
        val d = resources.displayMetrics.density
        // While guiding, the row rides just above the arrival bar instead of under it.
        row.translationY = if (row.visibility == View.VISIBLE && b.navBar.visibility == View.VISIBLE) -b.navBar.height.toFloat() else 0f
        // Crowded: the compass and follow buttons rise by the row's height (the capsule's bottom margin, so the panel's
        // card or bar below them stays where it is).
        val lift = if (rowCrowdsSideButtons()) (row.height + 8 * d).toInt() else 0
        val lp = b.sideButtons.layoutParams as? android.widget.LinearLayout.LayoutParams ?: return
        val want = (8 * d).toInt() + lift
        if (lp.bottomMargin != want) { lp.bottomMargin = want; b.sideButtons.layoutParams = lp }
    }

    /** The status line of [lines] lines would reach down to the small pane's row of round buttons. */
    private fun rowCrowdsStatus(lines: Int): Boolean {
        val b = _binding ?: return false
        val row = b.compactControls
        if (row.visibility != View.VISIBLE || row.height == 0 || b.root.height == 0) return false
        val t = b.statusText
        val bottom = b.statusBox.top + b.statusBox.translationY +
            maxOf(t.minHeight, t.paddingTop + t.paddingBottom + t.lineHeight * lines.coerceAtLeast(1))
        return bottom + 4 * resources.displayMetrics.density > row.top + row.translationY
    }

    /** The row of round buttons is too long to sit beside the compass and follow buttons (worked out from sizes alone). */
    private fun rowCrowdsSideButtons(): Boolean {
        val b = _binding ?: return false
        val row = b.compactControls
        val d = resources.displayMetrics.density
        val rightZone = (14 + 48 + 8) * d // the buttons' margin, their width and a gap
        return row.visibility == View.VISIBLE && row.width > 0 && row.width + 10 * d + rightZone > b.root.width
    }

    // ---- Speedometer -----------------------------------------------------------------------------------

    /** The newest fix from the screen's own GPS (not a position remembered from before). */
    private var gpsFix: Location? = null

    private val lightTick = Runnable { updateLight() }

    /** The traffic light ahead and its countdown, when it broadcasts them; counted down between fixes too. */
    private fun updateLight() {
        val b = _binding ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        val fix = gpsFix?.takeIf { System.currentTimeMillis() - it.time < 6_000L }
        val heading = fix?.let { if (it.hasBearing() && it.speed > 1.5f) it.bearing else heldBearing }
        val lights = com.rfsentinel.app.esp.TrafficLights
        val ahead = if (tripId != null || fix == null || heading == null) null else lights.ahead(fix.latitude, fix.longitude, heading.toDouble(), now)
        b.root.removeCallbacks(lightTick)
        val wasShown = b.lightCard.visibility == View.VISIBLE
        b.lightCard.visibility = if (ahead == null) View.GONE else View.VISIBLE
        if (ahead != null) {
            b.lightContext.text = "Traffic light · " + com.rfsentinel.app.detect.DeviceIntel.formatDistance(ahead.meters)
            val text = android.text.SpannableStringBuilder()
            for (s in ahead.signals) {
                if (text.isNotEmpty()) text.append("\n")
                text.append("● ", android.text.style.ForegroundColorSpan(lights.color(s)), 0).append(lights.words(s))
            }
            if (b.lightSignals.text.toString() != text.toString()) b.lightSignals.text = text
            b.root.postDelayed(lightTick, 250L)
        }
        if (wasShown != (ahead != null)) fitSideButtonsSoon()
    }

    /**
     * Your speed and the posted limit, in the corner. The speed is the GPS's own (hidden when there is no recent
     * fix); the limit comes with the route while you are guided, else from the opt-in lookup of the road you are on.
     */
    private fun updateGauge() {
        val b = _binding ?: return
        val g = b.speedGauge
        val fix = gpsFix
        val fresh = fix != null && fix.hasSpeed() && System.currentTimeMillis() - fix.time < 6_000L
        if (tripId != null || !Prefs.mapSpeedometer(act) || !fresh) {
            if (g.visibility != View.GONE) { g.visibility = View.GONE; fitSideButtonsSoon() }
            return
        }
        val limit = when {
            Navigator.active -> Navigator.speedLimitKmh()
            Prefs.mapSpeedLimitLive(act) -> com.rfsentinel.app.nav.SpeedLimits.Live.now(fix!!.latitude, fix.longitude)
            else -> null
        }
        val wasShown = g.visibility == View.VISIBLE
        g.set(fix!!.speed * 3.6f, limit, com.rfsentinel.app.nav.NavFormat.miles(act), rf?.isDark ?: darkTiles())
        if (!wasShown) fitSideButtonsSoon()
    }

    /**
     * The gauge sits bottom left, just above whatever is at the bottom of the screen on that side: the filter chips, the
     * Record bar, the arrival bar or place card, or the small pane's row of round buttons (which may ride above the arrival
     * bar). Only moved, never resized: no layout pass of its own.
     */
    private fun placeGauge() {
        val b = _binding ?: return
        val g = b.speedGauge
        if (g.visibility != View.VISIBLE || b.root.height == 0) return
        if (embedded && g.paneHeight != b.root.height) { g.paneHeight = b.root.height; g.requestLayout() }
        val d = resources.displayMetrics.density
        var top = b.root.height.toFloat() - (if (embedded) 0 else bottomInset)
        for (p in listOf(b.navCard, b.navBar, b.mapFilterScroll, b.controls)) {
            if (p.visibility == View.VISIBLE && p.height > 0) top = minOf(top, (b.bottomPanel.top + p.top).toFloat())
        }
        val row = b.compactControls
        if (row.visibility == View.VISIBLE && row.height > 0) top = minOf(top, row.top + row.translationY)
        // Never over the scale and the credit line at the top left: a short pane gives up the gap above the buttons first.
        val below = listOf(b.osmCredit, b.scaleBar).filter { it.visibility == View.VISIBLE && it.height > 0 }
            .maxOfOrNull { it.top + it.translationY + it.height + 4 * d } ?: 0f
        g.translationY = maxOf(-(b.root.height - top + 8 * d), below - g.top)
    }

    // ---- Hiding the bars -------------------------------------------------------------------------------

    private val immersive get() = !embedded && Prefs.mapImmersive(act)

    /** Full screen map only: the button that brings hidden bars back (hiding them is in the more menu). */
    private fun setupImmersiveButton() {
        binding.fullscreenButton.setOnClickListener { setImmersive(false) }
        applyImmersive()
    }

    private fun setImmersive(on: Boolean) {
        Prefs.setMapImmersive(act, on)
        applyImmersive()
        if (on) Toast.makeText(act, "Swipe from the screen's edge for the system bars", Toast.LENGTH_LONG).show()
    }

    /**
     * Full screen map hiding even more: the toolbar, the status and navigation bars, the filter chips, the Record bar and the
     * status line go; the map, its round buttons, the speedometer, the alert cards and the turn banner and arrival bar while
     * guiding stay (the credit line too - it is the map's licence).
     */
    private fun applyImmersive() {
        val b = _binding ?: return
        if (embedded) return
        val on = Prefs.mapImmersive(act)
        b.fullscreenButton.visibility = if (on) View.VISIBLE else View.GONE
        b.fullscreenButton.setImageResource(com.rfsentinel.app.R.drawable.ic_fullscreen_exit)
        b.fullscreenButton.contentDescription = "Show the toolbars again"
        androidx.appcompat.widget.TooltipCompat.setTooltipText(b.fullscreenButton, b.fullscreenButton.contentDescription)
        act.supportActionBar?.let { if (on) it.hide() else it.show() }
        val bars = androidx.core.view.WindowCompat.getInsetsController(act.window, b.root)
        bars.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (on || Prefs.fullscreen(act)) bars.hide(WindowInsetsCompat.Type.systemBars()) else bars.show(WindowInsetsCompat.Type.systemBars())
        b.mapFilterScroll.visibility = if (on) View.GONE else View.VISIBLE
        b.controls.visibility = if (on || Navigator.active) View.GONE else View.VISIBLE
        layoutBottomInset()
        renderLive()
        fitSideButtonsSoon()
    }

    // ---- Your position --------------------------------------------------------------------------------

    private var markerKey = ""

    /** The marker chosen in Settings > Map: given to the map engine whenever the choice has changed. */
    private fun applyMarker() {
        val m = map ?: return
        val choice = MarkerPicker.effective(act)
        val key = choice.key
        if (key == markerKey) return
        markerKey = key
        val style = MarkerArt.Style.of(choice.style)
        // A car on a map that draws 3D models (Mapbox) is a 3D model; everything else the flat picture.
        val model = if (m.draws3dMarker && Car3d.supports(style))
            runCatching { Car3d.modelFile(act, style, MarkerArt.colorOf(choice.color).argb) }.getOrNull() else null
        m.setMarker(MarkerPicker.current(act))
        m.setMarker3d(model, choice.size)
    }

    private fun startLocation() {
        val m = map ?: return
        applyMarker()
        if (!m.startPuck()) return
        (lastFix ?: knownFix())?.let { m.pushFix(steady(onRoute(it))) }
        applyMode(animate = false)
    }

    /**
     * A fix as the map gets it: stopped or crawling, the GPS course is noise - keep the last real
     * heading so a turning map doesn't swing around at a red light.
     */
    private fun steady(fix: Location): Location {
        val moving = fix.hasSpeed() && fix.speed >= HEADING_MIN_SPEED_MS && fix.hasBearing()
        if (moving) { heldBearing = fix.bearing; return fix }
        return Location(fix).apply { heldBearing?.let { bearing = it } }
    }

    /** When the map was last touched (panned, pinched...): the auto-recenter counts from it. */
    private var touchedAt = 0L

    private fun onFix(fix: Location) {
        if (!alive) return
        lastFix = fix
        gpsFix = fix
        if (shouldRecenter(Prefs.mapAutoRecenter(act), following, tripId == null, Navigator.active, if (fix.hasSpeed()) fix.speed else 0f,
                nav?.cardShown == true, android.os.SystemClock.elapsedRealtime() - touchedAt, Prefs.mapRecenterSec(act) * 1000L)) setFollow(true, quiet = true)
        if (tripId == null && !Navigator.active && Prefs.mapSpeedometer(act) && Prefs.mapSpeedLimitLive(act) && fix.hasSpeed())
            com.rfsentinel.app.nav.SpeedLimits.Live.onFix(fix.latitude, fix.longitude, fix.speed)
        updateGauge()
        updateLight()
        val m = map?.takeIf { it.puckOn } ?: return
        m.pushFix(steady(onRoute(fix)))
        val kmh = if (fix.hasSpeed()) fix.speed * 3.6f else 0f
        val before = smoothKmh
        smoothKmh = if (smoothKmh < 0f) kmh else smoothKmh * 0.7f + kmh * 0.3f
        if (!centeredOnce && following) {
            centeredOnce = true
            if (startedOnWorld) { startedOnWorld = false; m.zoomTo(Prefs.mapDefaultZoom(act) - FLAT_ZOOM_OFFSET) }
            applyMode(animate = false)
        }
        // 3D: re-aim only when the speed changed enough to matter (no constant zoom pumping).
        val base = Prefs.mapDefaultZoom(act)
        val drives = is3d() || (tripId == null && Prefs.mapHeadingUp(act))
        // Zoom in as a turn comes up while guided, out again after it (the speed's own zoom otherwise).
        val target = (if (drives) zoomFor(smoothKmh, base) else base) + turnBoost()
        val moved = kotlin.math.abs(target - lastZoomTarget) > 0.1
        if ((drives && before < 0f) || (moved && (drives || Navigator.active))) { lastZoomTarget = target; applyMode(animate = true) }
    }

    private var snapState: com.rfsentinel.app.nav.RouteProgress.State? = null

    /** While guided and close to the route: the fix drawn on it, turned along it ([com.rfsentinel.app.nav.RouteSnap]); else as it is. */
    private fun onRoute(fix: Location): Location {
        val route = com.rfsentinel.app.nav.Navigator.route
        if (!Navigator.active || route == null) { snapState = null; return fix }
        val moving = fix.hasSpeed() && fix.speed >= HEADING_MIN_SPEED_MS && fix.hasBearing()
        val s = com.rfsentinel.app.nav.RouteSnap.snap(route, fix.latitude, fix.longitude, if (moving) fix.bearing.toDouble() else null,
            if (fix.hasAccuracy()) fix.accuracy.toDouble() else null, snapState?.takeIf { route === snappedRoute })
        snappedRoute = route
        if (s == null) { snapState = null; return fix }
        snapState = s.state
        return Location(fix).apply {
            latitude = s.lat; longitude = s.lon
            if (moving) bearing = s.bearingDeg.toFloat()
        }
    }
    private var snappedRoute: com.rfsentinel.app.nav.Route? = null

    /** Zoom levels added for the turn coming up (only while guiding). */
    private fun turnBoost(): Double {
        val s = Navigator.state ?: return 0.0
        return if (Navigator.active) NavCamera.turnBoost(s.toManeuverM, smoothKmh.coerceAtLeast(0f)) else 0.0
    }
    private var lastZoomTarget = 0.0

    // ---- Battery: the map's own GPS ---------------------------------------------------------------------

    /**
     * The position arrow's GPS is [MapGps], shared by every map: the small map on the main screen and the full screen
     * map use the same one, so switching between them doesn't restart it. It runs while a map is on screen and stops a
     * little after the last one goes.
     */
    private var listening = false
    private val mapGpsListener: (Location) -> Unit = { fix -> rf?.safe("fix") { onFix(fix) } ?: onFix(fix) }

    private fun startGps() {
        if (listening || !Permissions.granted(act, android.Manifest.permission.ACCESS_FINE_LOCATION)) return
        listening = true
        MapGps.subscribe(act, mapGpsListener)
    }

    private fun stopGps() {
        if (!listening) return
        MapGps.unsubscribe(mapGpsListener)
        listening = false
    }

    // ---- North up / heading up / 3D --------------------------------------------------------------------

    private fun is3d() = tripId == null && Prefs.map3d(act) && Prefs.mapHeadingUp(act)

    /**
     * Points the camera for the mode: following you north up, turning with your heading, or the 3D
     * driving view (tilt and zoom from your speed, your arrow low on the screen); not following, it
     * stays where you left it.
     */
    private fun applyMode(animate: Boolean) {
        val m = map?.takeIf { it.puckOn } ?: return
        val ms = if (animate) 1_000L else 0L
        if (!following || tripId != null) {
            m.follow(MapEngine.Follow.NONE, null, 0.0, null, 0)
            return
        }
        val h = binding.map.height
        val base = Prefs.mapDefaultZoom(act)
        val kmh = smoothKmh.coerceAtLeast(0f)
        val boost = turnBoost()
        if (is3d()) {
            val pad = followPadding(h, ARROW_HEIGHT)
            lastFollowPad = pad
            m.follow(MapEngine.Follow.HEADING, pad, tiltFor(kmh, Prefs.map3dTilt(act), m.provider.maxTilt), if (userZoom) null else zoomFor(kmh, base) + boost, ms)
        } else if (Prefs.mapHeadingUp(act)) {
            // Turning with you: pulls back at speed like the 3D view; a pinch is yours until the follow button.
            lastFollowPad = followPadding(h, 0.5)
            m.follow(MapEngine.Follow.HEADING, lastFollowPad ?: 0.0, 0.0, if (userZoom) null else zoomFor(kmh, base) - FLAT_ZOOM_OFFSET + boost, ms)
        } else {
            lastFollowPad = followPadding(h, 0.5)
            m.follow(MapEngine.Follow.NORTH, lastFollowPad ?: 0.0, 0.0, if (userZoom) null else base - FLAT_ZOOM_OFFSET + boost, ms)
        }
    }

    private var lastFollowPad: Double? = null

    /**
     * The camera's top padding that puts your arrow [fraction] of the way down the part of the map you can see.
     * Full screen that is the whole map (as ever). In the small pane the turn banner covers the top and the
     * round buttons and the arrival bar the bottom, so the arrow is placed in what is left between them -
     * otherwise it sits behind the buttons.
     */
    private fun followPadding(h: Int, fraction: Double): Double? {
        if (h <= 0) return null
        if (!embedded) return if (fraction == ARROW_HEIGHT) topPaddingFor(h) else 0.0
        val b = _binding ?: return if (fraction == ARROW_HEIGHT) topPaddingFor(h) else 0.0
        val mapTop = IntArray(2).also { b.map.getLocationInWindow(it) }[1]
        fun top(v: View) = IntArray(2).also { v.getLocationInWindow(it) }[1] - mapTop.toFloat()
        val topLimit = if (b.navBanner.visibility == View.VISIBLE) top(b.statusBox) + b.statusBox.height else 0f
        var bottomLimit = h.toFloat()
        for (v in listOf(b.navBar, b.compactControls, b.navCard)) if (v.visibility == View.VISIBLE && v.height > 0) bottomLimit = minOf(bottomLimit, top(v))
        if (bottomLimit <= topLimit + 40) return if (fraction == ARROW_HEIGHT) topPaddingFor(h) else 0.0 // no room to speak of
        val y = topLimit + fraction * (bottomLimit - topLimit)
        return (2 * y - h).coerceAtLeast(0.0)
    }

    /** After the pane's panels moved (the arrival bar and the buttons above it appeared), the arrow is placed again if it should move. */
    private fun refollowForPanels() {
        val b = _binding ?: return
        if (!embedded || !following || tripId != null || b.map.height == 0) return
        val want = followPadding(b.map.height, if (is3d()) ARROW_HEIGHT else 0.5)
        val had = lastFollowPad
        if (want != null && (had == null || kotlin.math.abs(want - had) > 8.0)) applyMode(animate = false)
    }

    /** The map button: north up -> heading up -> 3D driving view -> north up. */
    private fun setupOrientationButton() {
        val btn = binding.orientationButton
        if (tripId != null) { btn.visibility = View.GONE; return }
        btn.setOnClickListener {
            val prefs = Prefs
            val heading = prefs.mapHeadingUp(act); val tilt = prefs.map3d(act)
            when {
                !heading -> { prefs.setMapHeadingUp(act, true); prefs.setMap3d(act, false) }
                !tilt -> prefs.setMap3d(act, true)
                else -> { prefs.setMapHeadingUp(act, false); prefs.setMap3d(act, false) }
            }
            if (prefs.mapHeadingUp(act)) {
                // Turning with you (and 3D) only makes sense around you: follow again.
                setFollow(true, quiet = true)
                Toast.makeText(act, if (prefs.map3d(act)) "3D driving view" else "Map turns with your direction of travel", Toast.LENGTH_SHORT).show()
            } else {
                // Back to a flat, north-up map, wherever it was looking.
                map?.easeTo(bearing = 0.0, tilt = 0.0, flat = true, ms = 600)
                applyMode(animate = true)
                Toast.makeText(act, "Map fixed with north up", Toast.LENGTH_SHORT).show()
            }
            styleOrientationButton()
        }
        styleOrientationButton()
    }

    private fun styleOrientationButton() {
        val heading = Prefs.mapHeadingUp(act)
        val tilt = is3d()
        binding.orientationButton.setImageResource(when {
            tilt -> com.rfsentinel.app.R.drawable.ic_view_3d
            heading -> com.rfsentinel.app.R.drawable.ic_heading_up
            else -> com.rfsentinel.app.R.drawable.ic_north_up
        })
        binding.orientationButton.imageTintList = buttonInk(heading)
        binding.orientationButton.contentDescription = when {
            tilt -> "Map: 3D driving view (tap for north up)"
            heading -> "Map: heading up (tap for the 3D driving view)"
            else -> "Map: north up (tap to turn with your direction)"
        }
        androidx.appcompat.widget.TooltipCompat.setTooltipText(binding.orientationButton, binding.orientationButton.contentDescription)
    }

    /** Turns following on (re-centres now and keeps you centred) or off (after you pan). */
    private fun setFollow(on: Boolean, quiet: Boolean = false) {
        following = on
        if (on) {
            userZoom = false
            if (map?.puckOn != true && !quiet) Toast.makeText(act, "Waiting for a GPS fix...", Toast.LENGTH_SHORT).show()
            else if (lastFix == null && ScanForegroundService.lastFix == null && !quiet) Toast.makeText(act, "Waiting for a GPS fix...", Toast.LENGTH_SHORT).show()
        }
        applyMode(animate = true)
        styleFollowButton()
    }

    /** In the theme highlight while following, plain otherwise. */
    private fun styleFollowButton() {
        val on = following
        binding.centerButton.imageTintList = buttonInk(on)
        binding.centerButton.contentDescription = if (on) "Following your position" else "Follow my position"
        androidx.appcompat.widget.TooltipCompat.setTooltipText(binding.centerButton, binding.centerButton.contentDescription)
    }

    /** A saved trace: glides to where you are (the map doesn't follow you there). */
    private fun centerOnMe() {
        val p = myPosition() ?: TripRecorder.lastPoint()?.let { it.lat to it.lon }
        if (p != null) map?.easeTo(p.first, p.second, ms = 600)
        else Toast.makeText(act, "Waiting for a GPS fix...", Toast.LENGTH_SHORT).show()
    }

    /** The best position known before this screen's own GPS answers: the freshest precise fix from any source (see [MapGps.best]). */
    private fun knownFix(): Location? = MapGps.best(listOf(ScanForegroundService.lastFix, com.rfsentinel.app.nav.Navigator.lastFix, systemLastKnown()))

    @SuppressLint("MissingPermission")
    private fun systemLastKnown(): Location? {
        if (!Permissions.granted(act, android.Manifest.permission.ACCESS_FINE_LOCATION) &&
            !Permissions.granted(act, android.Manifest.permission.ACCESS_COARSE_LOCATION)) return null
        val manager = act.getSystemService(android.content.Context.LOCATION_SERVICE) as? LocationManager ?: return null
        return runCatching {
            manager.getProviders(true).mapNotNull { runCatching { manager.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
        }.getOrNull()
    }

    /** Remembers where the live map is looking, so it can open there next time. */
    private fun saveView() {
        if (tripId != null || args.containsKey(EXTRA_CENTER_LAT) || args.containsKey(EXTRA_AIRCRAFT) || args.containsKey(EXTRA_WAZE)) return
        val cam = map?.camera ?: return
        if (kotlin.math.abs(cam.lat) < 1e-4 && kotlin.math.abs(cam.lon) < 1e-4) return // it never looked anywhere
        if (startedOnWorld) return
        Prefs.saveMapView(act, cam.lat, cam.lon, MapStart.savedZoom(cam.zoom))
    }

    // ---- Lifecycle (the map engine needs every step) ------------------------------------------------

    override fun onStart() { super.onStart(); engine?.onStart() }

    override fun onResume() {
        super.onResume()
        engine?.onResume()
        swapEngineIfChanged()
        waitForTiles()
        pickUpShared()
        applyMarker() // back from Settings > Map: a new marker shows at once
        startGps()
        // Precise GPS while the map is on screen, so devices land where they were heard.
        if (tripId == null) ScanForegroundService.mapShown(act)
        com.rfsentinel.app.alpr.CctvStore.onChanged = { activity?.runOnUiThread { if (alive) rf?.safe("static") { rf?.maybeRedrawStatic(force = true); renderLive() } } }
        // Back from Settings > Map: show what's switched on now (and nothing that was switched off).
        // The saved cameras first: right after the app starts they may still be loading, and a map drawn without
        // them would stay empty until a new download finished.
        // Each kind is drawn as soon as it is read (the plate readers don't wait for the CCTV).
        viewLifecycleOwner.lifecycleScope.launch {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.rfsentinel.app.alpr.AlprStore.load(act) }
            rf?.safe("static") { rf?.maybeRedrawStatic(force = true) }
        }
        if (Prefs.showCctv(act)) viewLifecycleOwner.lifecycleScope.launch {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.rfsentinel.app.alpr.CctvStore.load(act) }
            rf?.safe("static") { rf?.maybeRedrawStatic(force = true) }
        }
        if (rf != null && rf?.isDark != darkTiles()) loadStyle()
        styleOrientationButton()
        applyMode(animate = false)
        nav?.refresh()
    }

    override fun onPause() {
        if (safetyArmed) { safetyArmed = false; MapSafety.disarm(act) } // paused normally: not a crash
        saveView()
        shareView()
        stopGps()
        if (tripId == null) ScanForegroundService.mapHidden(act)
        engine?.onPause()
        super.onPause()
    }

    override fun onStop() { engine?.onStop(); super.onStop() }

    override fun onLowMemory() { super.onLowMemory(); engine?.onLowMemory() }

    /** The app left the screen: the map lets go of its tiles and textures (read back from its disk cache on return). */
    private val trimmed = androidx.core.util.Consumer<Int> { if (it >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) engine?.onLowMemory() }
    override fun onAttach(context: android.content.Context) { super.onAttach(context); act.addOnTrimMemoryListener(trimmed) }
    override fun onDetach() { act.removeOnTrimMemoryListener(trimmed); super.onDetach() }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        engine?.onSaveInstanceState(outState)
    }

    override fun onDestroyView() {
        if (safetyArmed) { safetyArmed = false; MapSafety.disarm(act) } // leaving normally is not a crash
        stopAlertCards?.invoke(); stopAlertCards = null
        stopLiveRead?.invoke(); stopLiveRead = null
        alertCards?.hide(); alertCards = null
        nav?.destroy(); nav = null
        stopObservingBulk?.invoke()
        com.rfsentinel.app.alpr.CctvStore.onChanged = null
        stopGps()
        rf = null
        engine?.onDestroy()
        engine = null
        _binding = null
        super.onDestroyView()
    }

    // ---- Filter chips ---------------------------------------------------------------------------------

    private fun setupFilterChips() {
        if (embedded) {
            binding.mapFilterScroll.visibility = View.GONE
            filter = DeviceFilter.ALL
            return
        }
        // The main screen's order; the choice is shared with it (a trace starts on it, then keeps its own).
        val options = if (tripId == null) DeviceFilter.MAIN_ORDER.filter { it != DeviceFilter.RADIO && it != DeviceFilter.RADAR && it != DeviceFilter.TALKGROUPS } else DeviceFilter.SAVED_ORDER
        filter = DeviceFilter.parse(Prefs.mapFilter(act)).takeIf { it in options } ?: DeviceFilter.ALL
        val group = binding.mapFilterChips
        for (f in options) {
            val chip = FitChip(act).apply {
                id = View.generateViewId()
                text = f.label
                isCheckable = true
                isCheckedIconVisible = false
                ChipStyle.apply(this, overMap = true)
            }
            filterChips[f] = chip
            group.addView(chip)
            if (f == filter) chip.isChecked = true
        }
        group.setOnCheckedStateChangeListener { _, ids ->
            val picked = filterChips.entries.firstOrNull { it.value.id == ids.firstOrNull() }?.key ?: return@setOnCheckedStateChangeListener
            filter = picked
            rf?.filter = picked
            if (tripId == null) Prefs.setMapFilter(act, picked.name)
            if (tripId != null) loadTrip() else renderLive()
            rf?.safe("static") { rf?.maybeRedrawStatic(force = true) }
            if (picked == DeviceFilter.AIRCRAFT && tripId == null) frameAircraft()
        }
    }

    /** The Aircraft filter: stops following you and zooms out to show every aircraft (and you). */
    private fun frameAircraft() {
        val m = map ?: return
        val air = com.rfsentinel.app.online.PoliceAircraft.all().map { it.plane.lat to it.plane.lon }
        if (air.isEmpty()) {
            Toast.makeText(act, "No aircraft in range right now", Toast.LENGTH_SHORT).show()
            return
        }
        if (following) { following = false; applyMode(animate = false); styleFollowButton() }
        val pts = air + listOfNotNull(myPosition())
        rf?.safe("frame") {
            if (pts.size == 1) m.jumpTo(pts[0].first, pts[0].second, 11.0 - ZOOM_SHIFT)
            else m.fit(pts, (56 * resources.displayMetrics.density).toInt())
        }
    }

    /** Chip labels with how many devices each filter would show ("Trackers 2"). */
    private fun updateFilterCounts(devices: List<DeviceRegistry.Snapshot>) {
        val placed = devices.filter { it.place != null }
        val seen = placed.map { DeviceFilter.seen(it) }
        for ((f, chip) in filterChips) {
            val n = when (f) {
                // What All draws (RfMap.drawLive): the placed devices, Waze, every aircraft, and the towers when they're on.
                DeviceFilter.ALL -> placed.size + com.rfsentinel.app.online.WazePolice.latest.size +
                    com.rfsentinel.app.online.PoliceAircraft.all().size + if (Prefs.showCellTowers(act)) rf?.towerCount ?: 0 else 0
                DeviceFilter.CELLS -> rf?.towerCount ?: 0
                DeviceFilter.WAZE -> com.rfsentinel.app.online.WazePolice.latest.size
                DeviceFilter.FLAGGED -> seen.count { f.matches(it) } + com.rfsentinel.app.online.WazePolice.latest.size
                DeviceFilter.AIRCRAFT -> com.rfsentinel.app.online.PoliceAircraft.all().size
                DeviceFilter.RADIO, DeviceFilter.TALKGROUPS -> 0
                else -> seen.count { f.matches(it) }
            }
            chip.text = if (f == DeviceFilter.ALL || n > 0) "${f.label} $n" else f.label
        }
    }

    // ---- Live mode ----------------------------------------------------------------

    private fun renderLive() {
        if (!alive || tripId != null) return
        val recording = TripRecorder.isRecording
        binding.recordButton.text = if (recording) "Stop recording" else "Record trace"
        val (accent, onAccent) = ChipStyle.accent(act)
        binding.recordButton.backgroundTintList = android.content.res.ColorStateList.valueOf(if (recording) 0xFFB3261E.toInt() else accent)
        val recordFg = if (recording) 0xFFFFFFFF.toInt() else onAccent
        binding.recordButton.setTextColor(recordFg)
        binding.recordButton.iconTint = android.content.res.ColorStateList.valueOf(recordFg)
        // Embedded: a red stop button, only while recording (starting one is in the more menu).
        val stop = if (embedded && recording) View.VISIBLE else View.GONE
        if (binding.recordFab.visibility != stop) { binding.recordFab.visibility = stop; fitSideButtonsSoon() }

        // Includes devices from a scan that just stopped: the registry drops them after 3 minutes.
        val devices = DeviceRegistry.snapshot()
        var drawn = emptyList<MapPin>()
        rf?.let { r -> r.safe("live") { drawn = r.drawLive(devices) } }
        updateFilterCounts(devices)

        val positioned = devices.count { it.place != null }
        // Hidden with its X: stays hidden for this trace, comes back with the next one.
        val showRec = recording && TripRecorder.activeTripId != recBannerHiddenFor
        val now = android.os.SystemClock.elapsedRealtime()
        fun keep(id: String, text: String, state: String = "") =
            Notices.visible(id, state, Notices.timeout(act, text), now)
        val shownIds = ArrayList<String>()
        val progress = bulkStatus().takeUnless { downloadsHidden } // a camera download's progress wins
        if (com.rfsentinel.app.alpr.AlprStore.lastAutoFailureAt == 0L) Notices.clear(CAMERA_FAIL)
        val failText = if (embedded) "Couldn't download cameras - retrying"
            else "Couldn't download the cameras for this area (map server busy or offline) - retrying"
        val download = progress ?: failText.takeIf {
            com.rfsentinel.app.alpr.AlprStore.lastAutoFailureAt != 0L && keep(CAMERA_FAIL, it).also { on -> if (on) shownIds += CAMERA_FAIL }
        }
        if (!Prefs.showCctv(act)) CCTV_NOTICES.forEach(Notices::clear)
        if (com.rfsentinel.app.alpr.CctvStore.lastFailureAt == 0L) Notices.clear(CCTV_FAIL)
        if (com.rfsentinel.app.alpr.CctvStore.missingAreas == 0) Notices.clear(CCTV_MISSING)
        val cctvId = rf?.cctvNotice
        val cctv = rf?.cctvLine?.takeIf { line ->
            if (cctvId == null) !downloadsHidden // progress: stays while it runs
            else keep(cctvId, line).also { on -> if (on) shownIds += cctvId }
        }
        val status = when {
            download != null -> download
            Navigator.active && !showRec -> null // the guidance banner is the status
            // In the small pane the place card needs the room: the scan status is on the main screen above it anyway.
            embedded && nav?.cardShown == true && !showRec -> null
            !ScanForegroundService.isRunning -> "Not scanning - start scanning, then Record trace to save your route"
                .also { Notices.clear("scan") }
            showRec -> {
                val mins = (System.currentTimeMillis() - TripRecorder.startedAt) / 60000
                String.format(
                    Locale.US, "● Recording %d:%02d · %s · %s (%d flagged)",
                    mins / 60, mins % 60, com.rfsentinel.app.util.Units.trip(TripRecorder.distanceM), devicesLabel(TripRecorder.deviceCount()), TripRecorder.flaggedCount()
                )
            }
            positioned == 0 -> "Scanning · waiting for GPS to place devices".takeIf { keep("scan", it, "gps") }
            // On the main screen the device count is already in the status line above the map.
            embedded -> null
            else -> ("Scanning · ${drawn.size} on map" + if (filter != DeviceFilter.ALL) " (${filter.label} only)" else "")
                .takeIf { keep("scan", it, "count $filter") }
        }
        // The small pane has no height to spare (scale, credit, speed and buttons share it): one short line each.
        var offlineGps = if (ScanForegroundService.isRunning) GpsDot.offlineLine(act) else null
        if (offlineGps == null) Notices.clear("offlineGps") else if (!keep("offlineGps", offlineGps)) offlineGps = null
        val lines = listOfNotNull(status, offlineGps, cctv?.let { if (embedded) shortCctv(it) else it })
        val text = lines.joinToString("\n")
        // Each of these asks for a layout pass even unchanged, and the status box's layout listener places the credit again.
        if (binding.statusText.text.toString() != text) binding.statusText.text = text
        progressShown = progress != null || (cctv != null && cctvId == null)
        noticesShown = shownIds
        downloadShown = download != null || cctv != null
        val dismissable = (showRec || downloadShown) && text.isNotEmpty()
        val t = binding.statusText
        t.setPaddingRelative(t.paddingStart, t.paddingTop,
            ((if (dismissable) 48 else 12) * resources.displayMetrics.density).toInt(), t.paddingBottom)
        // Wraps in full. A small pane dragged very short: the round buttons stay usable, the status line gives way.
        var maxLines = Int.MAX_VALUE
        var noRoom = false
        if (embedded && text.isNotEmpty()) {
            val avail = (binding.statusBox.width - t.paddingLeft - t.paddingRight).coerceAtLeast(1)
            val needed = lines.sumOf { kotlin.math.ceil(t.paint.measureText(it) / avail).toInt().coerceAtLeast(1) }
            val fit = (needed downTo 1).firstOrNull { !rowCrowdsStatus(it) }
            noRoom = fit == null
            if (fit != null && fit < needed) maxLines = fit
        }
        if (t.maxLines != maxLines) t.maxLines = maxLines
        t.ellipsize = if (maxLines != Int.MAX_VALUE) android.text.TextUtils.TruncateAt.END else null
        t.visibility = if (text.isEmpty() || noRoom || (immersive && !Navigator.active)) View.GONE else View.VISIBLE
        binding.statusDismiss.visibility = if (dismissable && t.visibility == View.VISIBLE) View.VISIBLE else View.GONE
        updateGauge()
        binding.statusText.background.mutate().setTint(if (showRec) 0xFFB3261E.toInt() else 0xE62B3749.toInt())
    }

    private fun toggleRecording() {
        if (TripRecorder.isRecording) {
            val id = TripRecorder.activeTripId
            // Written in the app's scope: leaving the map (or rotating) mid-write must not lose the trace.
            val app = act.application as com.rfsentinel.app.RFSentinelApp
            val ended = TripRecorder.detach()
            val saving = app.appScope.async { ended?.let { runCatching { TripRecorder.persist(app, it) } } }
            viewLifecycleOwner.lifecycleScope.launch {
                saving.await()
                refreshServiceLocation()
                val saved = id?.let { AppDatabase.getInstance(act).tripDao().get(it) }
                if (saved != null) {
                    MaterialAlertDialogBuilder(act)
                        .setTitle("Trace saved")
                        .setMessage(String.format(Locale.US, "%s\n%s · %s (%d flagged)",
                            saved.name, com.rfsentinel.app.util.Units.trip(saved.distanceM), devicesLabel(saved.deviceCount), saved.flaggedCount))
                        .setPositiveButton("View") { _, _ -> openTrip(saved.id) }
                        .setNeutralButton("Export") { _, _ -> Exporter.showTripExport(act, saved.id) }
                        .setNegativeButton("Close", null)
                        .show()
                } else {
                    Toast.makeText(act, "Nothing recorded (no GPS fix)", Toast.LENGTH_LONG).show()
                }
                renderLive()
            }
            return
        }
        if (Permissions.missingRequired(act).isNotEmpty()) {
            Toast.makeText(act, "Grant location and nearby-devices first (Start scanning on the main screen)", Toast.LENGTH_LONG).show()
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            if (!ScanForegroundService.isRunning) {
                runCatching { ScanForegroundService.start(act) }
                delay(600)
            }
            TripRecorder.start(act)
            refreshServiceLocation()
            Toast.makeText(act, "Recording your trace: keeps going with the screen off", Toast.LENGTH_SHORT).show()
            renderLive()
        }
    }

    /** Tells the running service to switch location updates to trace mode (or back). */
    private fun refreshServiceLocation() {
        // Only a running scanner needs refreshing; sending it otherwise would start scanning.
        if (!ScanForegroundService.isRunning) return
        runCatching {
            act.startService(Intent(act, ScanForegroundService::class.java).setAction(ScanForegroundService.ACTION_REFRESH_LOCATION))
        }
    }

    private fun openTrip(id: Long) {
        startActivity(Intent(act, MapActivity::class.java).putExtra(EXTRA_TRIP_ID, id))
    }

    // ---- Trip mode ------------------------------------------------------------------

    private fun loadTrip() {
        val id = tripId ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val dao = AppDatabase.getInstance(act).tripDao()
            val t = dao.get(id) ?: run { act.finish(); return@launch }
            trip = t
            val points = dao.points(id).map { it.lat to it.lon }
            val devices = dao.devices(id)
            val pings = com.rfsentinel.app.data.TripDao.mapPings(dao, id)
            if (!alive) return@launch
            val r = rf
            r?.safe("trip") {
                r.drawTrace(points, RfMap.PAST_TRACE_COLOR)
                r.drawPins(devices.filter { it.lat != null && filter.matches(it) }.map { it.toPin() })
                r.drawPings(pings)
            }
            val placed = devices.filter { it.lat != null }
            for ((f, chip) in filterChips) {
                val n = placed.count { f.matches(it) }
                chip.text = if (f == DeviceFilter.ALL || n > 0) "${f.label} $n" else f.label
            }
            val mins = ((t.endTime ?: System.currentTimeMillis()) - t.startTime) / 60000
            // A snapshot has no route: where its devices were, and how many.
            binding.statusText.text = if (t.snapshot) String.format(
                Locale.US, "%s\n%s · %s (%d flagged) · %d on the map",
                t.name, dateFmt.format(Date(t.startTime)), devicesLabel(t.deviceCount), t.flaggedCount, devices.count { it.lat != null }
            ) else String.format(
                Locale.US, "%s\n%s · %d:%02d · %s · %s (%d flagged)",
                t.name, dateFmt.format(Date(t.startTime)), mins / 60, mins % 60, com.rfsentinel.app.util.Units.trip(t.distanceM),
                devicesLabel(t.deviceCount), t.flaggedCount
            )
            binding.statusText.background.mutate().setTint(0xCC1F5FBF.toInt())
            val all = points + devices.filter { it.lat != null }.map { it.lat!! to it.lon!! }
            val m = map
            if (all.isNotEmpty() && m != null && !centeredOnce) {
                centeredOnce = true
                binding.map.post {
                    if (!alive) return@post
                    r?.safe("frame") {
                        if (all.size == 1) m.jumpTo(all[0].first, all[0].second, MapStart.DEFAULT_ZOOM - ZOOM_SHIFT)
                        else m.fit(all, (48 * resources.displayMetrics.density).toInt())
                    }
                }
            }
        }
    }

    private fun TripDeviceEntity.toPin(): MapPin {
        val cat = Category.parse(category)
        return MapPin(
            mac, lat!!, lon!!, DeviceIntel.savedLabel(label, deviceType, vendor, mac), flagged,
            DeviceColors.forMatch(act, if (flagged) cat else null, confidence),
            buildString {
                append(mac)
                vendor?.let { append("\n").append(it) }
                DeviceIntel.savedType(deviceType, vendor, mac)?.takeIf { it != deviceType }?.let { append("\n").append(it) }
                if (cat != null) append("\n${cat.title} · ${Tier.of(confidence).label} $confidence%")
                evidence?.let { append("\n").append(it) }
                probedList.takeIf { it.isNotEmpty() }?.let { append("\nAsked for networks: ").append(it.joinToString(", ")) }
                append("\nStrongest signal here: $bestRssi dBm")
                append("\nHeard ${dateFmt.format(Date(firstSeen))}")
            }
        )
    }

    // ---- DeFlock downloads ----------------------------------------------------------------

    /** Status text while a DeFlock download runs, or null when none does. */
    private fun bulkStatus(): String? = when (val s = com.rfsentinel.app.alpr.DeflockBulk.state) {
        is com.rfsentinel.app.alpr.DeflockBulk.State.Downloading ->
            "Downloading plate cameras · ${s.detail.ifEmpty { "${s.done}/${s.total} regions" }} · ${s.found} found"
        is com.rfsentinel.app.alpr.DeflockBulk.State.CheckingExtras ->
            "${s.cameras} plate cameras on the map · checking OpenStreetMap for more (up to 45 s)..."
        else -> null
    }

    /** Follows every DeFlock download (from here, Settings or the weekly refresh) with the progress bar. */
    private fun observeBulk() {
        stopObservingBulk = com.rfsentinel.app.alpr.DeflockBulk.observe { s ->
            if (!alive) return@observe
            val bar = binding.downloadProgress
            when (s) {
                is com.rfsentinel.app.alpr.DeflockBulk.State.Downloading -> {
                    if (bar.isIndeterminate) { bar.visibility = View.INVISIBLE; bar.isIndeterminate = false }
                    bar.visibility = View.VISIBLE
                    bar.setProgressCompat((s.fraction * 100).toInt(), true)
                }
                is com.rfsentinel.app.alpr.DeflockBulk.State.CheckingExtras -> {
                    // DeFlock's cameras are saved: show them now; the bar keeps moving for the extras.
                    Prefs.setShowKnownAlpr(act, true)
                    rf?.safe("static") { rf?.maybeRedrawStatic(force = true) }; refreshServiceLocation()
                    bar.visibility = View.INVISIBLE; bar.isIndeterminate = true; bar.visibility = View.VISIBLE
                }
                is com.rfsentinel.app.alpr.DeflockBulk.State.Done -> {
                    bar.visibility = View.GONE
                    rf?.safe("static") { rf?.maybeRedrawStatic(force = true) }; refreshServiceLocation()
                }
                is com.rfsentinel.app.alpr.DeflockBulk.State.Failed -> {
                    bar.visibility = View.GONE
                }
                com.rfsentinel.app.alpr.DeflockBulk.State.Idle -> bar.visibility = View.GONE
            }
            bulkStatus()?.let { binding.statusText.text = it; binding.statusText.visibility = View.VISIBLE }
        }
    }

    // ---- Menu ---------------------------------------------------------------------------

    /** Full screen: the action bar's menu. Embedded, the main screen's menu has the same items (Waze, Settings). */
    private fun setupMenu() {
        if (embedded) return
        act.addMenuProvider(object : MenuProvider {
            override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) = addMenuItems(menu)
            override fun onMenuItemSelected(menuItem: MenuItem) = onMenuItem(menuItem.itemId)
        }, viewLifecycleOwner, Lifecycle.State.RESUMED)
    }

    private fun addMenuItems(menu: Menu) {
        if (tripId != null) {
            menu.add(0, 1, 0, "Export trace...")
            menu.add(0, 2, 1, "Rename")
            menu.add(0, 3, 2, "Delete")
        } else {
            menu.add(0, 13, 1, "Check Waze now")
            menu.add(0, 14, 2, "Waze status")
            // The map's options live in Settings > Map.
            menu.add(0, 12, 0, "Map settings").apply {
                setIcon(com.rfsentinel.app.R.drawable.ic_settings)
                setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            }
        }
    }

    private fun onMenuItem(itemId: Int): Boolean {
        val id = tripId
        return when (itemId) {
            1 -> { id?.let { Exporter.showTripExport(act, it) }; true }
            2 -> { id?.let { rename(it) }; true }
            3 -> { id?.let { confirmDelete(it) }; true }
            12 -> { openMapSettings(); true }
            13 -> { WazeUi.checkNow(act); true }
            14 -> { WazeUi.openStatus(act); true }
            else -> false
        }
    }

    private fun rename(id: Long) {
        val input = EditText(act).apply { setText(trip?.name ?: ""); setSelection(text.length) }
        MaterialAlertDialogBuilder(act)
            .setTitle("Rename trace")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    AppDatabase.getInstance(act).tripDao().rename(id, input.text.toString().trim().ifEmpty { "Trace" })
                    loadTrip()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDelete(id: Long) {
        MaterialAlertDialogBuilder(act)
            .setTitle("Delete this trace?")
            .setMessage("The route and its device list are deleted from this phone.")
            .setPositiveButton("Delete") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    AppDatabase.getInstance(act).tripDao().delete(id)
                    com.rfsentinel.app.service.SdrTrack.delete(id)
                    act.finish()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}

/** "1 device" / "3 devices". */
internal fun devicesLabel(n: Int) = if (n == 1) "1 device" else "$n devices"
