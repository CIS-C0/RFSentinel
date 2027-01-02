package com.rfsentinel.app

import android.bluetooth.BluetoothManager
import android.content.Intent
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SearchView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.SimpleItemAnimator
import com.rfsentinel.app.data.Favorites
import com.rfsentinel.app.data.WhitelistCache
import com.rfsentinel.app.databinding.ActivityMainBinding
import com.rfsentinel.app.detect.Advert
import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.detect.DeviceIntel
import com.rfsentinel.app.detect.Tier
import com.rfsentinel.app.service.DeviceRegistry
import com.rfsentinel.app.service.ScanForegroundService
import com.rfsentinel.app.settings.SettingsActivity
import com.rfsentinel.app.ui.DetectionLogActivity
import com.rfsentinel.app.ui.DeviceActions
import com.rfsentinel.app.ui.DeviceAdapter
import com.rfsentinel.app.ui.DeviceRow
import com.rfsentinel.app.ui.RadarView
import com.rfsentinel.app.ui.setForm
import com.rfsentinel.app.util.Exporter
import com.rfsentinel.app.util.Permissions
import com.rfsentinel.app.util.Prefs
import com.rfsentinel.app.util.ProximityUtil
import com.rfsentinel.app.util.applySystemBarInsets
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class MainActivity : AppCompatActivity() {

    companion object {
        /** Row id prefix of the live cell tower rows (not devices). */
        private const val CELL_ROW = "cell:"
        /** Under this height (half of a split screen) the main screen's buttons move to a side rail, as in landscape. */
        private const val SHORT_WINDOW_DP = 560
        private const val WAZE_ROW = "waze:"
        /** The quiet line closed with its X: alerts still show, and it comes back when the app restarts. */
        private var allClearClosed = false
        /** Folds of alike rows the user opened: they stay open until folded again or the app restarts. */
        private var openFolds = emptySet<String>()
        /** Alerts hidden with the banner's X: a new one, or one coming back, shows the banner again. */
        private var closedAlerts = emptySet<String>()
        private const val RADIO_ROW = "radio:"
        private const val SCANNER_ROW = com.rfsentinel.app.sdr.Uniden.KEY
        private const val RADAR_ROW = com.rfsentinel.app.esp.RadarSignals.KEY
        private const val AIRCRAFT_ROW = "air:"
        private const val TG_ROW = "tg:"
        private const val TPMS_ROW = "tpms:"
        /** Police radio GPS rows: the key itself is [com.rfsentinel.app.sdr.SdrRadio.radioFixKey]. */
        private const val RADIOFIX_ROW = "radiogps:"
        private const val SUBGHZ_ROW = "subghz:"
        /** Alerts that aren't about a device heard now (talkgroup, pager, cell...) stay listed this long. What you pass or what goes
         *  out of range (a camera, a Waze report, an aircraft, any radio signal) leaves after [ALERT_ROW_FRESH_MS] (issue #31). */
        private const val ALERT_ROW_MS = 15 * 60_000L
        /** ...pulsing for this long, then a steady tint. */
        private const val ALERT_ROW_FRESH_MS = 2 * 60_000L
        private val PASSED_BY = setOf(Category.ALPR, Category.POLICE_REPORT, Category.AIRCRAFT, Category.RADIO)

        /** How long an alert's row stays listed. */
        internal fun listedMs(category: Category?, key: String) =
            if (category in PASSED_BY || key.startsWith("radio:")) ALERT_ROW_FRESH_MS else ALERT_ROW_MS
        private const val CAMERA_BLIP = "cam:"
        /** Cameras on the radar: out to this far (its edge). */
        private const val CAMERA_RADAR_M = 500.0
        /** Talkgroup rows: listed this long after their last call; NEAR while their radio was on the input this recently. */
        private const val TG_LIST_MS = 5 * 60_000L
        private const val TG_NEAR_MS = 2 * 60_000L
        // The speaker's long-press menu: after the snooze lengths (their indexes).
        private const val MUTE_ITEM = 1000
        private const val SOUND_ITEM = 1001
        /** A radio row flashes while its transmitter was heard this recently. */
        private const val RADIO_LIVE_MS = 15_000L
        /** Radio transmissions stay on the radar this long after they were last heard (the list keeps 5 minutes). */
        private const val RADIO_RADAR_MS = 60_000L
        /** Location off: Android gives the app no Bluetooth or WiFi results. Tapping the warning opens the setting. */
        private const val LOCATION_OFF = "Location is off, so no devices can be seen. Tap to turn it on"
        private const val REFRESH_MS = 1_000L
        private const val NEWS_GAP_MS = 300L
        /** The GPS text's size next to the app's name. */
        private const val GPS_SCALE = 0.65f
        private const val WEAK_COLOR = 0xFFB26A00.toInt()
        private const val WHITELIST_COLOR = 0xFF6B7B80.toInt()
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: DeviceAdapter
    private lateinit var panes: com.rfsentinel.app.ui.MainPanes
    private var filter = com.rfsentinel.app.ui.DeviceFilter.ALL
    private val filterChips = HashMap<com.rfsentinel.app.ui.DeviceFilter, com.google.android.material.chip.Chip>()
    private var query = ""
    private var deviceCount = 0
    /** The devices the list shows right now (filter and search applied), for Save snapshot. */
    private var shownDevices: List<DeviceRegistry.Snapshot> = emptyList()
    private var flaggedCount = 0
    /** The visual style's status: warning chip and hardware strip (Settings > Appearance). */
    private val statusPanel by lazy {
        // Its ✕ on a restarted-scan note forgets the restart, so the text status and the car screen drop it too.
        com.rfsentinel.app.ui.StatusPanel(this).apply { onWarningHidden = { ScanForegroundService.forgetWatchdogRestart() } }
    }
    private var demoMode = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        // Only the required set gates scanning; a denied notification permission
        // just means alerts show in-app and via sound only.
        if (Permissions.missingRequired(this).isEmpty()) {
            startScanning()
        } else {
            binding.statusText.text = "Location and Bluetooth-scan permissions are required to scan"
            // Denied for good: Android no longer shows its prompt, so Start alone would do nothing.
            if (Permissions.missingRequired(this).any { !shouldShowRequestPermissionRationale(it) }) askForAppSettings()
        }
    }

    /** The only way left to grant a refused permission: the app's page in Android's settings. */
    private fun askForAppSettings() {
        val what = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S)
            "Location (precise) and Nearby devices" else "Location (precise)"
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Permissions needed to scan")
            .setMessage("RF Sentinel needs $what to scan, and Android won't ask again. " +
                "Open the app's settings, then Permissions, and allow them.")
            .setPositiveButton("Open app settings") { _, _ ->
                runCatching {
                    startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.fromParts("package", packageName, null)))
                }
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        railMode = resources.configuration.let {
            it.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE || it.screenHeightDp < SHORT_WINDOW_DP
        }
        // Styled themes with a banner: the title bar sits over the banner's top, so the banner takes less room.
        val tucked = hasThemeHeader() && !railMode
        if (tucked) supportRequestWindowFeature(androidx.appcompat.app.AppCompatDelegate.FEATURE_SUPPORT_ACTION_BAR_OVERLAY)
        // The side rail brings its own small toolbar in the chips row instead of the title bar.
        if (railMode) supportRequestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (railMode) sideRail()
        com.rfsentinel.app.ui.TalkButton.hold(this, binding.talkButton) { updateTalk() }
        binding.root.applySystemBarInsets()
        if (tucked) supportActionBar?.apply {
            // A soft fade keeps the title and icons readable over the art: dark behind light icons, the page colour behind dark ones (Paper).
            val icons = com.google.android.material.color.MaterialColors.getColor(themedContext, androidx.appcompat.R.attr.colorControlNormal, android.graphics.Color.WHITE)
            val fade = if (androidx.core.graphics.ColorUtils.calculateLuminance(icons) >= 0.5) android.graphics.Color.BLACK
                else com.google.android.material.color.MaterialColors.getColor(themedContext, android.R.attr.colorBackground, android.graphics.Color.WHITE)
            setBackgroundDrawable(android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xD9, 0x80, 0x00).map { androidx.core.graphics.ColorUtils.setAlphaComponent(fade, it) }.toIntArray()))
            elevation = 0f
        }
        if (tucked) {
            // The content is still laid out below the title bar: pull the banner up under it.
            val tv = android.util.TypedValue()
            val bar = if (theme.resolveAttribute(androidx.appcompat.R.attr.actionBarSize, tv, true))
                android.util.TypedValue.complexToDimensionPixelSize(tv.data, resources.displayMetrics) else 0
            binding.root.clipToPadding = false
            (binding.themedHeader.layoutParams as android.view.ViewGroup.MarginLayoutParams).topMargin = -bar
        }
        applyThemeHeader()

        adapter = DeviceAdapter(
            onClick = {
                val alert = alertEntries[it.mac]
                if (it.folded != null) { openFolds = if (it.folded) openFolds + it.mac else openFolds - it.mac; render() }
                else if (alert != null && alert.key.startsWith("place:")) com.rfsentinel.app.ui.PlaceAlert.show(this, alert) { render() }
                else if (alert != null) startActivity(com.rfsentinel.app.ui.AlertTarget.intent(this, alert.key, alert.mac, alert.lat, alert.lon))
                else if (it.mac.startsWith(CELL_ROW)) startActivity(Intent(this, com.rfsentinel.app.ui.CellTowersActivity::class.java))
                else if (it.mac.startsWith(RADIO_ROW)) startActivity(Intent(this, com.rfsentinel.app.ui.DetectionLogActivity::class.java))
                else if (it.mac.startsWith(SCANNER_ROW)) showScannerCall(it.mac)
                else if (it.mac.startsWith(RADAR_ROW)) showRadarSignal(it.mac)
                else if (it.mac.startsWith(TG_ROW)) startActivity(Intent(this, com.rfsentinel.app.ui.P25Activity::class.java))
                else if (it.mac.startsWith(TPMS_ROW) || it.mac.startsWith(SUBGHZ_ROW)) Unit
                else if (it.mac.startsWith(RADIOFIX_ROW)) com.rfsentinel.app.sdr.SdrRadio.radioFixes[it.mac]?.let { f ->
                    startActivity(Intent(this, com.rfsentinel.app.ui.MapActivity::class.java)
                        .putExtra(com.rfsentinel.app.ui.MapActivity.EXTRA_CENTER_LAT, f.fix.lat)
                        .putExtra(com.rfsentinel.app.ui.MapActivity.EXTRA_CENTER_LON, f.fix.lon))
                }
                else if (it.mac.startsWith(AIRCRAFT_ROW)) {
                    val hex = it.mac.removePrefix(AIRCRAFT_ROW)
                    currentAircraft(System.currentTimeMillis()).firstOrNull { a -> a.plane.hex == hex }?.let { a ->
                        com.rfsentinel.app.ui.MapActivity.onlineIntent(this, AIRCRAFT_ROW + hex, a.plane.lat, a.plane.lon)?.let { i -> startActivity(i) }
                    }
                }
                else if (it.mac.startsWith(WAZE_ROW)) {
                    com.rfsentinel.app.online.WazePolice.latest.firstOrNull { w -> WAZE_ROW + w.report.id == it.mac }?.let { w ->
                        startActivity(Intent(this, com.rfsentinel.app.ui.MapActivity::class.java)
                            .putExtra(com.rfsentinel.app.ui.MapActivity.EXTRA_CENTER_LAT, w.report.lat)
                            .putExtra(com.rfsentinel.app.ui.MapActivity.EXTRA_CENTER_LON, w.report.lon))
                    }
                }
                else DeviceActions.openDetails(this, it.mac)
            },
            onLongPress = { if (it.folded == null && it.mac !in alertEntries && listOf(CELL_ROW, WAZE_ROW, RADIO_ROW, SCANNER_ROW, RADAR_ROW, TG_ROW, AIRCRAFT_ROW, TPMS_ROW, SUBGHZ_ROW, RADIOFIX_ROW).none { p -> it.mac.startsWith(p) }) DeviceActions.showQuickActions(this, it.mac) },
            onMute = { row, forever -> toggleMute(row, forever) }
        )
        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        binding.recyclerView.adapter = adapter
        binding.recyclerView.setHasFixedSize(true) // its size is the pane's, whatever it lists
        attachRowSwipes()
        (binding.statusText.parent as android.view.ViewGroup).let { p ->
            p.addView(statusPanel.root, p.indexOfChild(binding.statusText) + 1)
        }
        binding.newAlertPill.setOnClickListener {
            binding.recyclerView.smoothScrollToPosition(0)
            showNewAlertPill(false)
        }
        binding.recyclerView.addOnScrollListener(object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int) {
                if (!rv.canScrollVertically(-1)) showNewAlertPill(false)
            }
            override fun onScrollStateChanged(rv: androidx.recyclerview.widget.RecyclerView, state: Int) {
                rowHold.scrolling = state != androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE
            }
        })
        // A touch on the list means you've looked: flashing alerts settle to a steady colour.
        binding.recyclerView.addOnItemTouchListener(object : androidx.recyclerview.widget.RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: androidx.recyclerview.widget.RecyclerView, e: android.view.MotionEvent): Boolean {
                if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) { acknowledgeAlerts(); rowHold.touched = true }
                return false
            }
        })
        binding.refreshSwipe.setColorSchemeColors(com.rfsentinel.app.ui.ChipStyle.accent(this).first)
        binding.refreshSwipe.setOnRefreshListener { refreshAll() }
        // Rows rebind every second (RSSI / "seen Xs ago"); the default change
        // crossfade would make the whole list flicker and fight the match flash.
        (binding.recyclerView.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        binding.radarView.onBlipClick = { b ->
            val at = if (b.bearing != null) DeviceRegistry.get(b.mac)?.let { s -> s.broadcast?.let { it.lat to it.lon } ?: s.located?.let { it.lat to it.lon } } else null
            when {
                b.mac.startsWith(RADAR_ROW) -> showRadarSignal(b.mac)
                b.mac.startsWith(RADIO_ROW) -> startActivity(Intent(this, com.rfsentinel.app.ui.DetectionLogActivity::class.java))
                b.mac.startsWith(CAMERA_BLIP) -> com.rfsentinel.app.alpr.AlprStore.cameras.firstOrNull { CAMERA_BLIP + it.osmId == b.mac }?.let { c ->
                    startActivity(Intent(this, com.rfsentinel.app.ui.MapActivity::class.java)
                        .putExtra(com.rfsentinel.app.ui.MapActivity.EXTRA_CENTER_LAT, c.lat)
                        .putExtra(com.rfsentinel.app.ui.MapActivity.EXTRA_CENTER_LON, c.lon))
                }
                // A located alert: its details, or where it is on the map.
                at != null -> com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                    .setTitle(b.label ?: b.mac)
                    .setItems(arrayOf("Show details", "Show on map")) { _, which ->
                        if (which == 0) DeviceActions.openDetails(this, b.mac)
                        else startActivity(Intent(this, com.rfsentinel.app.ui.MapActivity::class.java)
                            .putExtra(com.rfsentinel.app.ui.MapActivity.EXTRA_CENTER_LAT, at.first)
                            .putExtra(com.rfsentinel.app.ui.MapActivity.EXTRA_CENTER_LON, at.second))
                    }
                    .show()
                else -> DeviceActions.openDetails(this, b.mac)
            }
        }
        // The app closed while the map was starting last time: switch it to OpenGL, or leave it off the main screen (and say so).
        val mapRecovery = com.rfsentinel.app.ui.MapSafety.recover(this)
        panes = com.rfsentinel.app.ui.MainPanes(this, binding)
        if (mapRecovery != com.rfsentinel.app.ui.MapSafety.Recovery.NONE) binding.root.post { if (!isFinishing && !isDestroyed) com.rfsentinel.app.ui.MapSafetyUi.tell(this, mapRecovery) }

        // Flat like its neighbours: its shadow showed through a see-through Stop as a grey box in a box.
        binding.startStopButton.stateListAnimator = null
        binding.startStopButton.elevation = 0f
        binding.startStopButton.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or, _ -> if (r - l != or - ol) fitStartButton() }
        binding.startStopButton.setOnClickListener {
            // A double tap would start then stop (the label changes a moment after the scan does): one tap counts.
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - startStopTapAt < 800) return@setOnClickListener
            startStopTapAt = now
            it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            if (ScanForegroundService.isRunning) stopScanning() else requestPermissionsAndStart()
        }
        com.rfsentinel.app.ui.ChipStyle.accent(this).let { (accent, onAccent) ->
            binding.emptyStartButton.backgroundTintList = android.content.res.ColorStateList.valueOf(accent)
            binding.emptyStartButton.setTextColor(onAccent)
            binding.emptyStartButton.iconTint = android.content.res.ColorStateList.valueOf(onAccent)
        }
        binding.emptyStartButton.setOnClickListener { requestPermissionsAndStart() }
        styleViewToggle()
        // Any mix of list, radar and live map: one fills the screen, more share it.
        for ((pane, id) in paneButtons) if (pane in panes.panes) binding.viewToggle.check(id)
        binding.viewToggle.addOnButtonCheckedListener { group, _, _ ->
            val chosen = paneButtons.filter { it.second in group.checkedButtonIds }.map { it.first }.toSet()
            if (chosen.isEmpty() || chosen == panes.panes) return@addOnButtonCheckedListener
            panes.setPanes(chosen)
            applyViewMode()
            render()
        }
        binding.toolsButton.setOnClickListener { v ->
            androidx.appcompat.widget.PopupMenu(this, v).apply {
                // In groups with a line between: what you connect, the phone's own radios, WiFi, the RTL-SDR's screens, what was said.
                menu.add(0, 11, 0, "Hardware")
                menu.add(4, 1, 1, "Cell towers")
                menu.add(4, 4, 1, "Satellites")
                menu.add(1, 2, 2, "WiFi channels")
                menu.add(1, 3, 3, "WiFi spectrum")
                menu.add(1, 5, 4, "Antenna check")
                menu.add(2, 6, 5, "Aircraft")
                menu.add(2, 7, 6, "Radio waterfall")
                menu.add(2, 8, 7, "P25 talkgroups")
                menu.add(2, 9, 8, "Pager messages")
                menu.add(3, 10, 9, "Voice history")
                androidx.core.view.MenuCompat.setGroupDividerEnabled(menu, true)
                setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        11 -> com.rfsentinel.app.ui.HardwareList.show(this@MainActivity)
                        7 -> startActivity(Intent(this@MainActivity, com.rfsentinel.app.ui.WaterfallActivity::class.java))
                        8 -> startActivity(Intent(this@MainActivity, com.rfsentinel.app.ui.P25Activity::class.java))
                        9 -> startActivity(Intent(this@MainActivity, com.rfsentinel.app.ui.PagerActivity::class.java))
                        10 -> com.rfsentinel.app.ui.VoiceHistory.show(this@MainActivity)
                        6 -> startActivity(Intent(this@MainActivity, com.rfsentinel.app.ui.AircraftActivity::class.java)
                            .putExtra("demo", demoMode))
                        5 -> startActivity(Intent(this@MainActivity, com.rfsentinel.app.ui.AntennaCheckActivity::class.java)
                            .putExtra("demo", demoMode).putExtra("single", intent.getBooleanExtra("single", false)))
                        1 -> startActivity(Intent(this@MainActivity, com.rfsentinel.app.ui.CellTowersActivity::class.java))
                        2 -> startActivity(Intent(this@MainActivity, com.rfsentinel.app.ui.WifiAnalyzerActivity::class.java))
                        4 -> startActivity(Intent(this@MainActivity, com.rfsentinel.app.ui.GnssActivity::class.java).putExtra("demo", demoMode))
                        else -> startActivity(Intent(this@MainActivity, com.rfsentinel.app.ui.WifiAnalyzerActivity::class.java)
                            .putExtra(com.rfsentinel.app.ui.WifiAnalyzerActivity.EXTRA_SPECTRUM, true))
                    }
                    true
                }
            }.show()
        }
        // One filter for this screen and the full screen map: the last one picked on either.
        filter = com.rfsentinel.app.ui.DeviceFilter.parse(Prefs.mapFilter(this))
        setupFilterChips()
        panes.setFilter(filter)

        // Debug builds only: inner screens adb can't open directly (not exported), for emulator tests.
        // --es open waterfall: the Radio waterfall on a made-up SDR (see WaterfallDemo); radio_settings, p25, pager, voice.
        if (BuildConfig.DEBUG) when (intent.getStringExtra("open")) {
            "waterfall" -> startActivity(android.content.Intent(this, com.rfsentinel.app.ui.WaterfallActivity::class.java).putExtra("demo", true))
            "radio_settings" -> com.rfsentinel.app.settings.SettingsActivity.openRadio(this)
            "p25" -> startActivity(android.content.Intent(this, com.rfsentinel.app.ui.P25Activity::class.java))
            "pager" -> startActivity(android.content.Intent(this, com.rfsentinel.app.ui.PagerActivity::class.java))
            "voice" -> com.rfsentinel.app.ui.VoiceHistory.show(this)
        }
        // Debug builds only: made-up devices for screenshots (see DemoData).
        if (BuildConfig.DEBUG && intent.getBooleanExtra("demo", false)) {
            demoMode = true
            com.rfsentinel.app.ui.DemoData.crowd = intent.getBooleanExtra("crowd", false)
            // So the Android Auto screens show the demo as a running scan too.
            ScanForegroundService.isRunning = true
            intent.getStringExtra("view")?.split(',')?.toSet()?.let { Prefs.setViewPanes(this, it) }
            val demoLat = intent.getFloatExtra("lat", Float.NaN)
            val demoLon = intent.getFloatExtra("lon", Float.NaN)
            if (!demoLat.isNaN() && !demoLon.isNaN()) {
                com.rfsentinel.app.ui.DemoData.fakeLocation = android.location.Location("demo").apply {
                    latitude = demoLat.toDouble(); longitude = demoLon.toDouble(); accuracy = 5f
                    time = System.currentTimeMillis(); elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos()
                }
            }
            val anchor = com.rfsentinel.app.ui.DemoData.fakeLocation?.let { it.latitude to it.longitude } ?: runCatching {
                @Suppress("MissingPermission")
                (getSystemService(LOCATION_SERVICE) as android.location.LocationManager)
                    .getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER)
                    ?.let { it.latitude to it.longitude }
            }.getOrNull()
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.Default) {
                com.rfsentinel.app.ui.DemoData.populate(anchor)
                com.rfsentinel.app.ui.DemoData.seedAlerts(this@MainActivity, anchor)
                anchor?.let { com.rfsentinel.app.ui.DemoData.seedHistory(this@MainActivity, it) }
                com.rfsentinel.app.ui.DemoData.stayHeard(anchor)
            }
            // Made-up aircraft drifting around, for the list, the map and its Aircraft filter.
            lifecycleScope.launch {
                while (true) {
                    com.rfsentinel.app.online.PoliceAircraft.latest = com.rfsentinel.app.ui.DemoData.aircraft(anchor ?: (0.0 to 0.0))
                    com.rfsentinel.app.online.PoliceAircraft.latestAt = System.currentTimeMillis()
                    kotlinx.coroutines.delay(2_000L)
                }
            }
            // --ez radar true: a made-up radar detector's alerts.
            if (intent.getBooleanExtra("radar", false)) {
                Prefs.setRadarDetector(this, "00:00:00:00:00:01", com.rfsentinel.app.esp.RadarDetector.Kind.UNIDEN, "Uniden R8")
                lifecycleScope.launch { com.rfsentinel.app.ui.DemoData.radarDrive() }
            }
            // --ez demo_alert true: a made-up alert every 12 s, for the alert card on the full screen map.
            if (intent.getBooleanExtra("demo_alert", false)) lifecycleScope.launch {
                while (true) { kotlinx.coroutines.delay(12_000L); com.rfsentinel.app.ui.DemoData.publishSampleAlert(com.rfsentinel.app.ui.DemoData.fakeLocation?.let { it.latitude to it.longitude }) }
            }
        }
        applyViewMode()
        observeDevices()
        showTetraBar()
        updateStatus()
        lifecycleScope.launch { Favorites.load(this@MainActivity); com.rfsentinel.app.data.DeviceNames.load(this@MainActivity) }
        // Only on a real fresh start - a theme change recreates this screen too.
        if (savedInstanceState == null && !Prefs.onboardingDone(this)) showOnboarding()

        if (savedInstanceState == null) com.rfsentinel.app.util.CrashLog.offerAfterCrash(this)
    }

    override fun onResume() {
        super.onResume()
        // Landscape (not split screen): the list and map get the status and gesture bars' height; a swipe from the edge shows them for a moment.
        if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE && !isInMultiWindowMode)
            androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
                systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            }
        // Back from the full screen map: show the filter picked there.
        com.rfsentinel.app.ui.DeviceFilter.parse(Prefs.mapFilter(this)).let { f ->
            if (f != filter) filterChips[f]?.let { it.isChecked = true; scrollToChip(it) }
        }
        updateStatus()
        if (com.rfsentinel.app.service.ScanTileService.takeStart() && !ScanForegroundService.isRunning) startScanning()
        // Every time the app comes to the front (this screen can stay alive for days): Settings > Check for updates on app open.
        // First asks once which online services may contact their servers (all off until then).
        if (Prefs.onboardingDone(this)) {
            // A yes to map tiles reopens the screen so its map draws them (the update check runs then).
            if (!Prefs.onlineAsked(this)) com.rfsentinel.app.util.Online.askAll(this) {
                com.rfsentinel.app.alpr.CameraPrefetch.startIfWaiting(this)
                if (com.rfsentinel.app.util.Online.allowed(com.rfsentinel.app.util.Online.Service.MAP)) recreate()
                else com.rfsentinel.app.util.UpdateChecker.checkOnStartup(this)
            }
            else com.rfsentinel.app.util.UpdateChecker.checkOnStartup(this)
        }
    }


    /** True when [applyThemeHeader] shows a header: a styled theme's wordmark or a custom theme's banner. */
    private fun hasThemeHeader(): Boolean {
        val theme = com.rfsentinel.app.ui.ThemeManager.current(this)
        return com.rfsentinel.app.ui.ThemeManager.headerStyle(this) != null ||
            (theme == com.rfsentinel.app.ui.ThemeManager.AppTheme.CUSTOM && com.rfsentinel.app.ui.ThemeManager.hasBanner(this))
    }

    /** Styled themes: their own title, animated wordmark and the user's banner image. */
    private fun applyThemeHeader() {
        val theme = com.rfsentinel.app.ui.ThemeManager.current(this)
        com.rfsentinel.app.ui.ThemeManager.appTitle(this)?.let { title = it }
        val header = com.rfsentinel.app.ui.ThemeManager.headerStyle(this)
        val ownBanner = theme == com.rfsentinel.app.ui.ThemeManager.AppTheme.CUSTOM && com.rfsentinel.app.ui.ThemeManager.hasBanner(this)
        // A custom theme can have just a banner and no animated header.
        binding.themedHeader.visibility = if (header != null || ownBanner) View.VISIBLE else View.GONE
        binding.themeHeader.visibility = if (header != null) View.VISIBLE else View.GONE
        // The styled headers draw the app's name themselves: no second title over it in the title bar.
        supportActionBar?.setDisplayShowTitleEnabled(header == null)
        if (header == null && !ownBanner) return
        if (header != null) binding.themeHeader.style = header
        val file = com.rfsentinel.app.ui.ThemeManager.bannerFile(this)
        // Bundled poster art sits beside the animated header (a picked banner replaces it).
        val useArt = theme.headerImage != null && !com.rfsentinel.app.ui.ThemeManager.hasBanner(this)
        binding.themeHeader.poster = if (useArt) android.graphics.BitmapFactory.decodeResource(resources, theme.headerImage!!,
            android.graphics.BitmapFactory.Options().apply { inSampleSize = 2 }) else null
        if (useArt) {
            binding.themeBanner.visibility = View.GONE
        } else if (com.rfsentinel.app.ui.ThemeManager.hasBanner(this)) {
            val picture = com.rfsentinel.app.ui.ThemeManager.bannerDrawable(this, file)
            binding.themeBanner.setImageDrawable(picture)
            binding.themeBanner.visibility = if (picture != null) View.VISIBLE else View.GONE
        } else {
            binding.themeBanner.visibility = View.GONE
        }
    }

    private val paneButtons get() = listOf("list" to R.id.viewListButton, "radar" to R.id.viewRadarButton, "map" to R.id.viewMapButton)

    private fun applyViewMode() {
        panes.apply()
        // The "nothing heard" note sits over the list, or over the radar when there is no list.
        val home = if (!panes.listShown && panes.radarShown) binding.radarPane else binding.listFrame
        if (binding.emptyState.parent !== home) {
            (binding.emptyState.parent as? android.view.ViewGroup)?.removeView(binding.emptyState)
            home.addView(binding.emptyState, android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.CENTER))
        }
    }

    /** Filter chips from [com.rfsentinel.app.ui.DeviceFilter] (same rules as the map), counts filled in by render(). */
    private fun setupFilterChips() {
        for (f in com.rfsentinel.app.ui.DeviceFilter.MAIN_ORDER) {
            val chip = com.rfsentinel.app.ui.FitChip(this).apply {
                id = View.generateViewId()
                text = f.label
                isCheckable = true
                // No invisible 48 dp touch frame around each chip: the row is 16 dp shorter.
                setEnsureMinTouchTargetSize(false)
                com.rfsentinel.app.ui.ChipStyle.apply(this, minTouchTarget = false)
            }
            filterChips[f] = chip
            binding.filterChips.addView(chip)
            if (f == filter) { chip.isChecked = true; scrollToChip(chip) }
        }
        binding.showAllButton.setOnClickListener {
            filterChips[com.rfsentinel.app.ui.DeviceFilter.ALL]?.let { it.isChecked = true; scrollToChip(it) }
        }
        binding.filterChips.setOnCheckedStateChangeListener { _, ids ->
            filter = filterChips.entries.firstOrNull { it.value.id == ids.firstOrNull() }?.key ?: return@setOnCheckedStateChangeListener
            Prefs.setMapFilter(this, filter.name)
            com.rfsentinel.app.ui.DeviceFilter.sentinel = null
            panes.setFilter(filter)
            render()
        }
    }

    private val sentinelFilters = setOf(com.rfsentinel.app.ui.DeviceFilter.SENTINELS, com.rfsentinel.app.ui.DeviceFilter.MESH)

    /** Under the Sentinels and Mesh chips, with two Sentinels or more: a chip for each, to see what that one hears now. */
    private fun updateSentinelChips(devices: List<DeviceRegistry.Snapshot>, now: Long) {
        val by = com.rfsentinel.app.esp.HeardBy.bySentinel
        val names = if (filter in sentinelFilters) by.names(now) else emptyList()
        val f = com.rfsentinel.app.ui.DeviceFilter
        if (f.sentinel != null && f.sentinel !in names) f.sentinel = null
        val row = binding.sentinelChips
        (row.parent as View).visibility = if (names.size >= 2) View.VISIBLE else View.GONE
        if (names.size < 2) return
        val shown = listOf<String?>(null) + names
        if (row.tag != shown) {
            row.tag = shown
            row.removeAllViews()
            for (n in shown) row.addView(com.rfsentinel.app.ui.FitChip(this).apply {
                id = View.generateViewId()
                isCheckable = true
                tag = n
                setEnsureMinTouchTargetSize(false)
                com.rfsentinel.app.ui.ChipStyle.apply(this, minTouchTarget = false)
                setOnClickListener { f.sentinel = n; panes.setFilter(filter); render() }
            })
        }
        for (i in 0 until row.childCount) (row.getChildAt(i) as com.google.android.material.chip.Chip).let { c ->
            val n = c.tag as String?
            val label = if (n == null) "All of them" else "$n ${devices.count { by.recent(n, it.mac, now) }}"
            if (c.text != label) c.text = label
            c.isChecked = n == f.sentinel
        }
    }

    /** Brings [chip] into view in the sideways-scrolling row (a filter picked on the map may be past the edge). */
    private fun scrollToChip(chip: com.google.android.material.chip.Chip) {
        val row = binding.filterChips.parent as? android.widget.HorizontalScrollView ?: return
        row.post { if (chip.right > row.scrollX + row.width || chip.left < row.scrollX) row.smoothScrollTo((chip.left - row.width / 4).coerceAtLeast(0), 0) }
    }

    /** The stock chip's side paddings, to put back in the list style. */
    private var chipPadding: FloatArray? = null

    /**
     * Visual style: the filter chips are tinted pills, shorter than the stock ones, [color] when set (the
     * flagged count in red). The list style keeps the outlined chips.
     */
    private fun styleFilterChip(chip: com.google.android.material.chip.Chip, visual: Boolean, color: Int?) {
        val key = if (visual) "v${color ?: 0}" else "list"
        val was = chip.getTag(R.id.visual_chip_color) as? String
        if (was == key) return
        chip.setTag(R.id.visual_chip_color, key)
        // Only the colour changed (the flagged count came or went): recolour, touch nothing that sizes the chip.
        if (visual && was?.startsWith("v") == true) { tintVisualChip(chip, color); return }
        val dp = resources.displayMetrics.density
        com.rfsentinel.app.ui.ChipStyle.apply(chip, minTouchTarget = false)
        val stock = chipPadding ?: floatArrayOf(chip.chipStartPadding, chip.textStartPadding, chip.textEndPadding, chip.chipEndPadding)
            .also { chipPadding = it }
        // Landscape and split screen: shorter chips, so the views below get the height.
        val shorter = if (railMode) 4 * dp else 0f
        if (!visual) {
            chip.chipMinHeight = 32 * dp - shorter
            chip.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
            chip.chipStartPadding = stock[0]; chip.textStartPadding = stock[1]; chip.textEndPadding = stock[2]; chip.chipEndPadding = stock[3]
            sameSize(chip)
            return
        }
        // Tighter sides, so All, Flagged, Bluetooth, WiFi and Cells with their counts fit a phone's width.
        chip.chipStartPadding = 2 * dp; chip.textStartPadding = 6 * dp; chip.textEndPadding = 6 * dp; chip.chipEndPadding = 2 * dp
        tintVisualChip(chip, color)
        chip.chipStrokeWidth = 1.2f * dp
        chip.chipMinHeight = 28 * dp - shorter
        chip.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
        sameSize(chip)
    }

    /** The visual style's tinted pill in [color] (the theme highlight when null). */
    private fun tintVisualChip(chip: com.google.android.material.chip.Chip, color: Int?) {
        val (accent, onAccent) = com.rfsentinel.app.ui.ChipStyle.accent(this)
        val c = color ?: accent
        val checked = intArrayOf(android.R.attr.state_checked)
        val none = intArrayOf()
        chip.chipBackgroundColor = android.content.res.ColorStateList(arrayOf(checked, none),
            intArrayOf(c, com.rfsentinel.app.ui.VisualMode.tint(c, 0x26)))
        chip.chipStrokeColor = android.content.res.ColorStateList(arrayOf(checked, none), intArrayOf(c, com.rfsentinel.app.ui.VisualMode.tint(c, 0x99)))
        chip.setTextColor(android.content.res.ColorStateList(arrayOf(checked, none), intArrayOf(onAccent, c)))
    }

    /**
     * Every chip the same height, however often it was restyled: Flagged is restyled each time its colour changes,
     * and the touch frame switched on and off on the way left it a different size from the rest.
     */
    private fun sameSize(chip: com.google.android.material.chip.Chip) {
        chip.setEnsureMinTouchTargetSize(false) // no invisible 48 dp frame (see setupFilterChips)
        chip.minHeight = chip.chipMinHeight.toInt()
        // Landscape and split screen: the stock 8 dp above and below the label made every chip 31 dp, whatever its minimum.
        if (railMode) ((chip.chipMinHeight.toInt() - chip.lineHeight) / 2).coerceAtLeast(0).let { chip.setPadding(chip.paddingLeft, it, chip.paddingRight, it) }
        chip.requestLayout()
    }

    /** List / radar toggle: the selected half filled with the theme highlight. */
    private fun styleViewToggle() {
        val (accent, onAccent) = com.rfsentinel.app.ui.ChipStyle.accent(this)
        val text = com.rfsentinel.app.ui.ChipStyle.onSurface(this)
        val checked = intArrayOf(android.R.attr.state_checked)
        val none = intArrayOf()
        for (b in listOf(binding.viewListButton, binding.viewRadarButton, binding.viewMapButton)) {
            b.backgroundTintList = android.content.res.ColorStateList(arrayOf(checked, none), intArrayOf(accent, 0x00000000))
            b.iconTint = android.content.res.ColorStateList(arrayOf(checked, none), intArrayOf(onAccent, text))
            b.strokeColor = android.content.res.ColorStateList.valueOf(accent)
        }
        binding.toolsButton.iconTint = android.content.res.ColorStateList.valueOf(accent)
        binding.toolsButton.strokeColor = android.content.res.ColorStateList.valueOf(accent)
    }

    private var shownRunning: Boolean? = null

    /** Push to talk's row ([com.rfsentinel.app.link.LinkStore.talkOnMain]): hold to talk while someone is in reach, and a clip held back. */
    private fun updateTalk() {
        val talk = com.rfsentinel.app.link.PushToTalk
        if (talk.recordingSince != 0L) return // held: it must not go away under the finger
        val on = com.rfsentinel.app.link.LinkStore.let { it.talkOn(this) && it.talkOnMain(this) }
        val canTalk = on && talk.micAllowed(this) && talk.ways(this).isNotEmpty()
        val clip = if (on) talk.unheard else null
        binding.talkButton.text = "Hold to talk"
        binding.talkButton.visibility = if (canTalk) View.VISIBLE else View.GONE
        binding.talkPlay.text = clip?.let { "Play ${it.name}, ${(it.clip.ms + 500) / 1000} s" }
        binding.talkPlay.visibility = if (clip != null) View.VISIBLE else View.GONE
        binding.talkPlay.setOnClickListener { clip?.let { talk.play(this, it, asked = true) }; updateTalk() }
        binding.talkRow.visibility = if (canTalk || clip != null) View.VISIBLE else View.GONE
    }

    override fun onPause() {
        com.rfsentinel.app.link.PushToTalk.release(send = false)
        super.onPause()
    }

    private fun updateStatus() {
        updateTalk()
        val running = ScanForegroundService.isRunning || demoMode
        if (shownRunning != running) {
            shownRunning = running
            // Start: theme highlight with a play icon. Stop: outlined like the buttons beside it, since red belongs to
            // alerts and stopping is a routine action.
            val (accent, onAccent) = com.rfsentinel.app.ui.ChipStyle.accent(this)
            val ink = com.rfsentinel.app.ui.ChipStyle.onSurface(this)
            binding.startStopButton.contentDescription = if (running) "Stop scanning" else "Start scanning"
            fitStartButton()
            binding.startStopButton.backgroundTintList = android.content.res.ColorStateList.valueOf(if (running) 0x00000000 else accent)
            binding.startStopButton.strokeWidth = if (running) binding.toolsButton.strokeWidth else 0
            binding.startStopButton.strokeColor = android.content.res.ColorStateList.valueOf(accent)
            val fg = if (running) ink else onAccent
            binding.startStopButton.setTextColor(fg)
            binding.startStopButton.iconTint = android.content.res.ColorStateList.valueOf(fg)
        }
        val visual = com.rfsentinel.app.ui.VisualMode.on(this, com.rfsentinel.app.ui.VisualMode.Screen.STATUS)
        binding.statusText.visibility = if (visual) View.GONE else View.VISIBLE
        if (visual) {
            statusPanel.root.visibility = View.VISIBLE
            val now = System.currentTimeMillis()
            val locationOff = running && !locationOn() && !demoMode
            val warning = when {
                locationOff && !bannerDeaf -> LOCATION_OFF
                running && !bluetoothOn() && !demoMode && !bannerDeaf -> (if (ownWifiOn()) "Scanning WiFi only" else com.rfsentinel.app.ui.Answer.NOT_LISTENING) + ". Tap to turn on Bluetooth"
                else -> listOfNotNull(
                    com.rfsentinel.app.service.CellMonitor.lastAnomaly?.takeIf { now - it.first < 15 * 60_000L }?.second?.title,
                    ScanForegroundService.lastWatchdogRestart?.takeIf { now - it.first < 10 * 60_000L }?.let {
                        "${it.second} scan restarted " + java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(it.first))
                    }
                ).joinToString(" · ").ifEmpty { null }
            }
            statusPanel.update(running, warning, if (running) hardwareCards() else emptyList(), when {
                    bannerDeaf -> null
                    locationOff -> ::openLocationSettings
                    running && !bluetoothOn() && !demoMode -> ::openBluetoothSettings
                    else -> null
                },
                gpsInTitleBar(if (running && !locationOff) com.rfsentinel.app.ui.GpsDot.text(this, demoMode) else null))
            return
        }
        // Hardware that needs the user gets the same card and button here; the lines below leave it out.
        val needs = if (running) hardwareCards().filter { it.needsYou } else emptyList()
        statusPanel.updateNeeds(needs)
        statusPanel.root.visibility = if (needs.isEmpty()) View.GONE else View.VISIBLE
        val locationOff = running && !locationOn() && !demoMode
        val hardware = (com.rfsentinel.app.esp.OuiSpyBle.statuses + listOf(
            com.rfsentinel.app.esp.EspBoards.status, com.rfsentinel.app.usb.UsbWifi.status,
            com.rfsentinel.app.usb.UsbBluetooth.status, com.rfsentinel.app.sdr.SdrRadio.status, com.rfsentinel.app.sdr.Uniden.status,
            com.rfsentinel.app.esp.RadarDetector.status,
            com.rfsentinel.app.sdr.RadioReference.status.takeIf { com.rfsentinel.app.util.Prefs.radioReferenceOn(this) }.orEmpty(),
            com.rfsentinel.app.link.PhoneLink.status, meshStatus()
        )).filter { it.isNotBlank() && needs.none { n -> n.status == it } }
        when {
            locationOff -> binding.statusText.setOnClickListener { openLocationSettings() }
            running && !bluetoothOn() && !demoMode -> binding.statusText.setOnClickListener { openBluetoothSettings() }
            // Two or more hardware lines fold into one: tap to see them all, tap again to fold.
            running && (bluetoothOn() || demoMode) && hardware.size > 1 -> binding.statusText.setOnClickListener { hardwareOpen = !hardwareOpen; updateStatus() }
            else -> { binding.statusText.setOnClickListener(null); binding.statusText.isClickable = false }
        }
        binding.statusText.minHeight = if (binding.statusText.hasOnClickListeners()) (48 * resources.displayMetrics.density).toInt() else 0
        val line: CharSequence = when {
            !running -> "Idle. Tap Start to listen for nearby devices"
            locationOff && !bannerDeaf -> "⚠ $LOCATION_OFF"
            !bluetoothOn() && !demoMode && !bannerDeaf -> (if (ownWifiOn()) "Scanning WiFi only" else com.rfsentinel.app.ui.Answer.NOT_LISTENING) + ". Tap to turn on Bluetooth"
            else -> "Scanning · $deviceCount ${plural(deviceCount, "device", "devices")} nearby" +
                (if (flaggedCount > 0) " · $flaggedCount flagged" else "") +
                (com.rfsentinel.app.service.CellMonitor.lastAnomaly
                    ?.takeIf { System.currentTimeMillis() - it.first < 15 * 60_000L }
                    ?.let { " · ⚠ ${it.second.title}" } ?: "") +
                (ScanForegroundService.lastWatchdogRestart
                    ?.takeIf { System.currentTimeMillis() - it.first < 10 * 60_000L }
                    ?.let { " · ${it.second} scan restarted " +
                        java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(it.first)) } ?: "") +
                when {
                    hardware.isEmpty() -> ""
                    hardware.size == 1 || hardwareOpen -> hardware.joinToString("") { "\n$it" } + if (hardware.size > 1) "  ▴" else ""
                    // Folded: what is plugged in, by name ("RTL-SDR · USB WiFi (MT7612U)").
                    else -> "\n" + hardware.joinToString(" · ") { it.substringBefore(" · ").substringBefore(": ") } + "  ▾"
                }
        }
        val gps = gpsInTitleBar(if (running && !locationOff) com.rfsentinel.app.ui.GpsDot.text(this, demoMode) else null)
        binding.statusText.text = if (gps != null) android.text.SpannableStringBuilder(gps).append(" · ").append(line) else line
    }

    /** One card per piece of hardware that has something to say; those that need the user get a button. */
    private fun hardwareCards(): List<com.rfsentinel.app.ui.StatusPanel.Hardware> {
        // While a board offers itself as the node, the old one's silence needs nothing.
        fun help(status: String) = com.rfsentinel.app.ui.HardwareHelp.of(status)
            .takeUnless { it == com.rfsentinel.app.ui.HardwareHelp.SILENT && boardStatus().isNotBlank() }
        fun tap(status: String): (() -> Unit)? = help(status)?.let { h -> { helpHardware(h) } }
        fun button(status: String) = help(status)?.button
        fun card(status: String) = com.rfsentinel.app.ui.StatusPanel.Hardware(status, onTap = tap(status), button = button(status))
        /** Sentinel Link's own card and its node's: calm while the internet relay does the linking. */
        fun linkCard(status: String, otherwise: (() -> Unit)? = null): com.rfsentinel.app.ui.StatusPanel.Hardware {
            val shown = com.rfsentinel.app.ui.HardwareHelp.overRelay(status, com.rfsentinel.app.link.MqttRelay.ready)
            return com.rfsentinel.app.ui.StatusPanel.Hardware(shown, onTap = tap(status) ?: otherwise, button = button(shown))
        }
        return com.rfsentinel.app.esp.OuiSpyBle.statuses.map(::card) + listOfNotNull(
            com.rfsentinel.app.esp.EspBoards.status.takeIf { it.isNotBlank() }?.let(::card),
            com.rfsentinel.app.sdr.Uniden.status.takeIf { it.isNotBlank() }?.let {
                com.rfsentinel.app.ui.StatusPanel.Hardware(it, onTap = tap(it) ?: { com.rfsentinel.app.ui.ScannerDialog.show(this) }, button = button(it))
            },
            com.rfsentinel.app.esp.RadarDetector.status.takeIf { it.isNotBlank() }?.let {
                com.rfsentinel.app.ui.StatusPanel.Hardware(it, onTap = tap(it) ?: { helpHardware(com.rfsentinel.app.ui.HardwareHelp.DETECTOR) }, button = button(it))
            },
            com.rfsentinel.app.usb.UsbWifi.status.takeIf { it.isNotBlank() }?.let {
                com.rfsentinel.app.ui.StatusPanel.Hardware(it, { com.rfsentinel.app.usb.MonitorFrames.frameCount.get() }, " frames/s")
            },
            com.rfsentinel.app.usb.UsbBluetooth.status.takeIf { it.isNotBlank() }?.let {
                val notice = com.rfsentinel.app.usb.UsbBluetooth.noticeShown
                com.rfsentinel.app.ui.StatusPanel.Hardware(it, { com.rfsentinel.app.usb.UsbBluetooth.reportCount.get() }.takeIf { !notice }, " adverts/s",
                    onDismiss = if (notice) ({ com.rfsentinel.app.usb.UsbBluetooth.dismissNotice(this) }) else null, onTap = tap(it), button = button(it))
            },
            com.rfsentinel.app.sdr.SdrRadio.status.takeIf { it.isNotBlank() }?.let {
                // One counter for every scan (only the one whose turn it is grows), so a change of turn isn't a jump.
                com.rfsentinel.app.ui.StatusPanel.Hardware(it, {
                    com.rfsentinel.app.sdr.SdrRadio.run { adsbMessages + p25Messages + pagerLog.total + tpmsMessages + aisMessages + aprsMessages + acarsLog.total }
                }, " msg/s", phase = { com.rfsentinel.app.sdr.SdrRadio.mode?.let { m -> com.rfsentinel.app.ui.StatusPanel.Phase(
                    m.short, m.color, counts = m != com.rfsentinel.app.sdr.SdrRadio.Mode.SWEEP && m != com.rfsentinel.app.sdr.SdrRadio.Mode.AIRBAND) } }, onTap = tap(it), button = button(it))
            },
            com.rfsentinel.app.sdr.RadioReference.status.takeIf { it.isNotBlank() && com.rfsentinel.app.util.Prefs.radioReferenceOn(this) }
                ?.let { com.rfsentinel.app.ui.StatusPanel.Hardware(it) },
            *com.rfsentinel.app.ui.BoardNetOffer.apart(this).map {
                com.rfsentinel.app.ui.StatusPanel.Hardware(it, onTap = {
                    startActivity(Intent(this, com.rfsentinel.app.ui.SentinelLinkActivity::class.java).putExtra(com.rfsentinel.app.ui.SentinelLinkActivity.EXTRA_BOARD_WIFI, true))
                })
            }.toTypedArray(),
            com.rfsentinel.app.ui.BoardNetOffer.sources(this)?.let {
                com.rfsentinel.app.ui.StatusPanel.Hardware(it, onTap = { startActivity(Intent(this, com.rfsentinel.app.ui.SentinelLinkActivity::class.java)) })
            },
            com.rfsentinel.app.link.PhoneLink.status.takeIf { it.isNotBlank() }?.let(::linkCard),
            // The board that only needs its region comes before a node that stays silent: that one is the way out.
            boardStatus().takeIf { it.isNotBlank() }?.let { com.rfsentinel.app.ui.StatusPanel.Hardware(it, onTap = ::useBoardAsNode, button = "Set it up") },
            com.rfsentinel.app.esp.SentinelBoard.signInWanted(this)?.let {
                com.rfsentinel.app.ui.StatusPanel.Hardware("RFS-32 board: its WiFi asks to sign in", onTap = { com.rfsentinel.app.ui.BoardSignIn.show(this) }, button = "Sign in")
            },
            com.rfsentinel.app.ui.BoardNetOffer.STATUS.takeIf { com.rfsentinel.app.ui.BoardNetOffer.wanted(this) }?.let {
                com.rfsentinel.app.ui.StatusPanel.Hardware(it, onTap = { com.rfsentinel.app.ui.BoardNetOffer.show(this) { updateStatus() } }, button = "Turn on")
            },
            meshStatus().takeIf { it.isNotBlank() }?.let { linkCard(it, ::pairMeshNode) }
        )
    }

    /** What a hardware card's button does. */
    private fun helpHardware(help: com.rfsentinel.app.ui.HardwareHelp) {
        fun settings(section: String) = startActivity(Intent(this, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SECTION, section))
        fun chooseNode() = startActivity(Intent(this, com.rfsentinel.app.ui.SentinelLinkActivity::class.java))
        when (help) {
            com.rfsentinel.app.ui.HardwareHelp.REGION, com.rfsentinel.app.ui.HardwareHelp.PAIR -> pairMeshNode()
            com.rfsentinel.app.ui.HardwareHelp.SILENT -> com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle("The node didn't answer")
                .setMessage("Is it on, and within a few metres? It talks to one phone at a time: close the Meshtastic app and disconnect other phones.\n\n" +
                    "If you use another node or board now, choose that one instead.")
                .setPositiveButton("Try again") { _, _ -> pairMeshNode() }
                .setNeutralButton("Choose another") { _, _ -> chooseNode() }
                .setNegativeButton("Not now", null)
                .show()
            com.rfsentinel.app.ui.HardwareHelp.ALLOW -> askForAppSettings()
            com.rfsentinel.app.ui.HardwareHelp.BLUETOOTH -> openBluetoothSettings()
            com.rfsentinel.app.ui.HardwareHelp.CHOOSE -> chooseNode()
            com.rfsentinel.app.ui.HardwareHelp.BOARD, com.rfsentinel.app.ui.HardwareHelp.FIRMWARE -> settings(SettingsActivity.SECTION_HARDWARE)
            com.rfsentinel.app.ui.HardwareHelp.DETECTOR -> settings(SettingsActivity.SECTION_V1)
            com.rfsentinel.app.ui.HardwareHelp.SCANS -> settings(SettingsActivity.SECTION_RADIO)
        }
    }

    /** Tapping the Meshtastic node's card ("not paired - tap here to pair"): Android's pairing PIN box, from the screen on top. */
    private fun pairMeshNode() {
        if (com.rfsentinel.app.link.MeshNode.needsRegion) { com.rfsentinel.app.ui.MeshRegionDialog.show(this); return }
        val addr = com.rfsentinel.app.link.LinkStore.meshNode(this)
        if (addr != null && com.rfsentinel.app.link.MeshNode.pair(this, addr)) {
            com.rfsentinel.app.util.NotificationHelper.cancelMeshPairing(this)
            android.widget.Toast.makeText(this, "Android asks for a PIN: it's on the node's screen, or 123456", android.widget.Toast.LENGTH_LONG).show()
        } else startActivity(Intent(this, com.rfsentinel.app.ui.SentinelLinkActivity::class.java))
    }

    /** The paired board hears devices but can't send them, while Sentinel Link looks for another node or none. "" otherwise. */
    private fun boardStatus(): String {
        val link = com.rfsentinel.app.link.LinkStore
        val offer = com.rfsentinel.app.esp.BoardAlone.offerAsNode(com.rfsentinel.app.esp.SentinelBoard.noRegion(),
            com.rfsentinel.app.util.Prefs.boards(this).map { it.address }, link.meshNode(this).takeIf { link.meshOn(this) })
        return if (offer != null) "RFS-32 board: connected, but it can't send to your group yet" else ""
    }

    /** Makes the connected board Sentinel Link's node; its card then asks for the LoRa region ([pairMeshNode]). */
    @android.annotation.SuppressLint("MissingPermission")
    private fun useBoardAsNode() {
        val link = com.rfsentinel.app.link.LinkStore
        val addr = com.rfsentinel.app.esp.SentinelBoard.noRegion().firstOrNull() ?: return
        val name = runCatching { getSystemService(android.bluetooth.BluetoothManager::class.java).adapter.getRemoteDevice(addr).name }.getOrNull() ?: "RFS-32 board"
        val other = link.meshNodeName(this).takeIf { link.meshOn(this) && link.meshNode(this) != null }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Use $name for Sentinel Link?")
            .setMessage((if (other != null) "Sentinel Link is set to another node, $other. This changes it to $name, the board this phone is connected to.\n\n" else "") +
                "The board has no LoRa region yet, so it can't send. Next, tap Choose region on its card.")
            .setPositiveButton("Use it") { _, _ ->
                link.setMeshNode(this, addr, name)
                link.setMeshOn(this, true)
                com.rfsentinel.app.link.MeshNode.pair(this, addr)
                ScanForegroundService.refreshLink(this)
                updateStatus()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** The Meshtastic node's line, with when the group was last heard over the mesh once the node is ready. */
    private fun meshStatus(): String {
        val m = com.rfsentinel.app.link.MeshNode
        if (!m.ready || m.status.isBlank()) return m.status
        return m.status + (m.lastHeard.takeIf { it > 0 }
            ?.let { " · group heard " + com.rfsentinel.app.ui.DeviceRows.ago((System.currentTimeMillis() - it) / 1000) } ?: (" · " + m.quietWords().ifEmpty { "group not heard yet" }))
    }

    /** The text style's hardware lines, unfolded (tap the status). */
    private var hardwareOpen = false

    /**
     * The GPS dot goes in the title bar, small, so it takes no row of its own: right of the app's name where the widest
     * GPS text fits there, else under it. A styled header hides that title: then it's returned, for the status. In the
     * side rail's small toolbar, only the GPS.
     */
    private fun gpsInTitleBar(line: CharSequence?): CharSequence? {
        val bar = supportActionBar
        val titled = bar != null && bar.displayOptions and androidx.appcompat.app.ActionBar.DISPLAY_SHOW_TITLE != 0
        if (bar != null) {
            // [title] stays the app's name: only the bar's copy gets the GPS.
            val name = android.text.SpannableStringBuilder(if (railMode) "" else title)
            val d = resources.displayMetrics
            val paint = android.text.TextPaint().apply { textSize = 20 * d.scaledDensity; typeface = android.graphics.Typeface.DEFAULT_BOLD }
            // The bar's width without its three buttons, the menu and the margin.
            val fit = com.rfsentinel.app.ui.BarFit.of((resources.configuration.screenWidthDp - 208) * d.density,
                paint.measureText(name.toString()), paint.measureText("   ● GPS - no position") * GPS_SCALE)
            if (name.isNotEmpty() && fit.nameScale < 1f)
                name.setSpan(android.text.style.RelativeSizeSpan(fit.nameScale), 0, name.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val beside = titled && line != null && (railMode || fit.beside)
            if (beside) {
                if (!railMode) name.append("   ")
                val start = name.length
                name.append(line)
                name.setSpan(android.text.style.RelativeSizeSpan(GPS_SCALE), start, name.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            // Every refresh: the dot's colour can change while the text stays the same.
            bar.title = name
            bar.subtitle = if (beside || !titled) null else line
        }
        return if (titled) null else line
    }

    /**
     * "Start" / "Stop" with its icon when both fit. Otherwise (large text, a narrow window, the view buttons
     * beside it) the word goes, never cut off, and the icon stays on its own: a play triangle to start, a stop square to stop (the colour and the
     * description say the same), centred in the button with no side padding so the icon is never clipped.
     */
    private var startIconPadding = -1
    private var startPadStart = 0
    private var startPadEnd = 0
    private var startMinWidth = 0
    private var startIconGravity = com.google.android.material.button.MaterialButton.ICON_GRAVITY_START

    private fun fitStartButton() {
        val b = binding.startStopButton
        val d = resources.displayMetrics.density
        val running = shownRunning == true
        val label = if (running) "Stop" else "Start"
        val icon = if (running) R.drawable.ic_car_stop else R.drawable.ic_car_play
        if (startIconPadding < 0) { // the button as the layout made it
            startIconPadding = b.iconPadding; startPadStart = b.paddingStart; startPadEnd = b.paddingEnd; startMinWidth = b.minWidth
            startIconGravity = b.iconGravity
        }
        fun withWord() {
            b.text = label; b.setIconResource(icon); b.iconPadding = startIconPadding; b.iconGravity = startIconGravity
            b.setPaddingRelative(startPadStart, b.paddingTop, startPadEnd, b.paddingBottom); b.minWidth = startMinWidth
        }
        if (b.width == 0) { withWord(); return }
        val room = b.width - startPadStart - startPadEnd
        val drawn = b.transformationMethod?.getTransformation(label, b)?.toString() ?: label
        // The measured width runs a little short of what the button really needs (letter spacing, its own insets): a
        // word that only just fits by the measure showed cut off ("ST"), so it must fit with some room to spare.
        val textW = b.paint.measureText(drawn) * 1.1f + 6 * d
        val iconW = (b.iconSize.takeIf { it > 0 } ?: (24 * d).toInt()) + startIconPadding
        if (textW + iconW <= room) withWord()
        else {
            // The icon alone, in the middle of the button: "text start" gravity centres the icon with its text, here an
            // invisible zero-width one (with no text at all the button keeps the icon at its start).
            b.text = "​"; b.setIconResource(icon); b.iconPadding = 0
            b.iconGravity = com.google.android.material.button.MaterialButton.ICON_GRAVITY_TEXT_START
            b.setPaddingRelative(startPadStart, b.paddingTop, startPadEnd, b.paddingBottom); b.minWidth = (48 * d).toInt()
        }
    }

    /** Landscape or a short window (half of a split screen): the main screen's buttons are in a side rail. */
    private var railMode = false

    /**
     * [railMode]: Start/Stop, the view buttons and Tools go in a narrow column on the left, and the title bar's icons
     * (with the GPS) go in a small toolbar at the end of the chips row, so the banner, status and list/radar/map get
     * nearly the whole height. Thinner margins too. The rail's height is shared out by weight (Stop a little taller),
     * so it fits any screen. The activity is made again on a rotation or resize, so once is enough.
     */
    private fun sideRail() {
        val d = resources.displayMetrics.density
        val match = android.view.ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        val root = binding.root
        val rail = binding.controlRow
        root.setPaddingRelative((4 * d).toInt(), root.paddingTop, (4 * d).toInt(), (2 * d).toInt())
        // Everything but the styled header (it stays across the top) moves to the right, in the same order.
        val column = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
        (0 until root.childCount).map { root.getChildAt(it) }.filter { it !== binding.themedHeader }.forEach {
            root.removeView(it)
            if (it !== rail) column.addView(it)
        }
        // At the top of the right side: the chips, then the toolbar (GPS, search, sound, settings, menu).
        val chips = binding.filterChips.parent as android.view.View
        column.removeView(chips)
        val top = android.widget.LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        top.addView(chips, android.widget.LinearLayout.LayoutParams(0, wrap, 1f))
        val bar = androidx.appcompat.widget.Toolbar(this).apply { setContentInsetsRelative(0, 0); contentInsetStartWithNavigation = 0 }
        top.addView(bar, android.widget.LinearLayout.LayoutParams(wrap, (28 * d).toInt()))
        column.addView(top, 0, android.widget.LinearLayout.LayoutParams(match, wrap))
        setSupportActionBar(bar)
        rail.orientation = android.widget.LinearLayout.VERTICAL
        val body = android.widget.LinearLayout(this)
        body.addView(rail, android.widget.LinearLayout.LayoutParams((44 * d).toInt(), match).apply { marginEnd = (4 * d).toInt() })
        body.addView(column, android.widget.LinearLayout.LayoutParams(0, match, 1f))
        root.addView(body, android.widget.LinearLayout.LayoutParams(match, 0, 1f))
        fun fill(v: View, weight: Float, gapAbove: Int = 0) {
            (v.layoutParams as android.widget.LinearLayout.LayoutParams).apply {
                width = match; height = 0; this.weight = weight; marginStart = 0; marginEnd = 0; topMargin = gapAbove
            }
            (v as? android.widget.TextView)?.apply { minHeight = 0; minWidth = 0; minimumWidth = 0; setPaddingRelative(0, paddingTop, 0, paddingBottom) }
        }
        fill(binding.startStopButton, 1.4f)
        binding.viewToggle.orientation = android.widget.LinearLayout.VERTICAL
        fill(binding.viewToggle, 3f, (8 * d).toInt())
        for (b in listOf(binding.viewListButton, binding.viewRadarButton, binding.viewMapButton)) fill(b, 1f)
        fill(binding.toolsButton, 1f, (8 * d).toInt())
    }

    /**
     * Flashing alerts you've already looked at (touched the list): a pulse gets attention once, then a steady
     * colour keeps it without wearing the alert out (alarm fatigue).
     */
    private var acknowledged: Set<String> = emptySet()
    private var flashingNow: Set<String> = emptySet()
    private var lastRows: List<DeviceRow> = emptyList()
    private var listTipAt = 0L
    private var startStopTapAt = 0L

    private fun acknowledgeAlerts() {
        if (acknowledged.containsAll(flashingNow)) return
        acknowledged = acknowledged + flashingNow
        showRows(lastRows)
    }

    /** Rows wait while a finger is on the list or it scrolls: nothing moves away from under a tap. */
    private val rowHold = com.rfsentinel.app.ui.RowHold<List<DeviceRow>>(::showRows)

    private fun submitRows(all: List<DeviceRow>) = rowHold.submit(all)

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        val handled = super.dispatchTouchEvent(ev)
        // After the tap itself, which is posted. Here, as a swipe's end never reaches the list's own listener.
        if (ev.actionMasked == android.view.MotionEvent.ACTION_UP || ev.actionMasked == android.view.MotionEvent.ACTION_CANCEL)
            binding.recyclerView.post { rowHold.touched = false }
        return handled
    }

    /** Alerts (flagged rows) already shown, so a new one above the screen can be pointed out. */
    private var seenAlerts: Set<String> = emptySet()

    /**
     * At the top of the list, the list stays at the top: a new alert inserted above appears in
     * view instead of just off screen. Scrolled down, the rows you are reading stay put, and a
     * "New alert" pill shows instead; tap it (or scroll up) to see it.
     */
    private fun showRows(all: List<DeviceRow>) {
        lastRows = all
        // Seen alerts stop pulsing; one that leaves range and comes back pulses again.
        val urgent = all.filter { it.flashing }.mapTo(HashSet()) { it.mac }
        acknowledged = acknowledged intersect urgent
        flashingNow = urgent
        // Once, with the first alert (not over the list tip): what a pulsing row is and what to do, when it matters.
        if (urgent.isNotEmpty() && panes.listShown && Prefs.listTipShown(this) && !Prefs.alertTipShown(this) &&
            System.currentTimeMillis() - listTipAt > 10_000) {
            Prefs.setAlertTipShown(this, true)
            com.google.android.material.snackbar.Snackbar.make(binding.root,
                "A pulsing row is an alert. Tap it to see why it's flagged; its speaker mutes it. Touching the list stops the pulsing.", 10_000)
                .setTextMaxLines(5).setAction("OK") {}.show()
        }
        val rows = if (acknowledged.isEmpty()) all else all.map { if (it.flashing && it.mac in acknowledged) it.copy(flashing = false, settled = true) else it }
        val rv = binding.recyclerView
        val atTop = !rv.canScrollVertically(-1)
        val alerts = rows.filter { it.highlight != null || it.flashing }.map { it.mac }.toSet()
        val fresh = alerts - seenAlerts
        seenAlerts = alerts
        // Once something else has heard a device the labels stay, so a board coming and going doesn't make them blink.
        labelPhone = labelPhone || rows.any { it.heardByEsp || it.heardByUsb || it.heardByUsbBt || it.heardByPeer != null }
        adapter.phoneLabel = labelPhone
        adapter.submitList(rows) {
            if (atTop) {
                rv.scrollToPosition(0)
                showNewAlertPill(false)
            } else if (fresh.isNotEmpty()) {
                val first = (rv.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition()
                if (rows.withIndex().any { (i, r) -> r.mac in fresh && i < first }) showNewAlertPill(true)
            }
        }
    }

    /** Where the pill is going (not where it is): a show during the hide's fade must still show it. */
    private var newAlertPillShown = false

    private fun showNewAlertPill(show: Boolean) {
        val pill = binding.newAlertPill
        if (show == newAlertPillShown) return
        newAlertPillShown = show
        pill.animate().cancel()
        if (show) {
            val (accent, onAccent) = com.rfsentinel.app.ui.ChipStyle.accent(this)
            pill.background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 18 * resources.displayMetrics.density; setColor(accent)
            }
            pill.setTextColor(onAccent)
            pill.alpha = 0f; pill.visibility = View.VISIBLE
            pill.animate().alpha(1f).setDuration(150).start()
        } else {
            pill.animate().alpha(0f).setDuration(150).withEndAction { pill.visibility = View.GONE }.start()
        }
    }

    private fun plural(n: Int, one: String, many: String) = if (n == 1) one else many

    /** This phone's own WiFi scan: on in Settings, and not left to the other Sentinels. */
    private fun ownWifiOn() = Prefs.wifiEnabled(this) && !com.rfsentinel.app.link.LinkStore.ownSensorsOff(this)

    private fun bluetoothOn(): Boolean =
        (getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.isEnabled == true

    /** Android hides Bluetooth and WiFi scan results from the app while Location is off: nothing shows up at all. */
    private fun locationOn(): Boolean =
        (getSystemService(LOCATION_SERVICE) as? android.location.LocationManager)
            ?.let { androidx.core.location.LocationManagerCompat.isLocationEnabled(it) } != false

    private fun openBluetoothSettings() {
        try { startActivity(android.content.Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)) }
        catch (_: android.content.ActivityNotFoundException) {
            android.widget.Toast.makeText(this, "Turn Bluetooth on in the phone's quick settings", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun openLocationSettings() {
        try { startActivity(android.content.Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
        catch (_: android.content.ActivityNotFoundException) {
            android.widget.Toast.makeText(this, "Turn Location on in the phone's quick settings", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    /** The TETRA bar, a few times a second while the screen is visible: only while a TETRA radio was heard in the last seconds. */
    private fun showTetraBar() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val h = com.rfsentinel.app.sdr.TetraWatch.heard
                        ?.takeIf { ScanForegroundService.isRunning && System.currentTimeMillis() - it.at < com.rfsentinel.app.sdr.TetraWatch.HOLD_MS }
                    binding.tetraBar.visibility = if (h == null) View.GONE else View.VISIBLE
                    if (h != null) binding.tetraBar.set(com.rfsentinel.app.sdr.TetraWatch.level(h.snr), com.rfsentinel.app.sdr.RadioWatch.proximity(h.snr), h.trend)
                    delay(300L)
                }
            }
        }
    }

    /** Rebuilds the live list / radar once a second while the screen is visible, sooner when there is a new device. */
    private fun observeDevices() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // A new or cleared Waze report redraws the list at once, not at the next tick.
                val stopWaze = com.rfsentinel.app.online.WazePolice.addListener {
                    runOnUiThread {
                        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@runOnUiThread
                        render()
                    }
                }
                try {
                    while (true) {
                        val seen = DeviceRegistry.news.value
                        val from = android.os.SystemClock.elapsedRealtime()
                        render()
                        // Something new is drawn at once, but drawing takes a tenth of the time at most.
                        val rest = (10 * (android.os.SystemClock.elapsedRealtime() - from)).coerceIn(NEWS_GAP_MS, REFRESH_MS)
                        delay(rest)
                        withTimeoutOrNull(REFRESH_MS - rest) { DeviceRegistry.news.first { it != seen } }
                    }
                } finally {
                    stopWaze()
                }
            }
        }
    }

    /** Each listed device's distance band for sorting ([com.rfsentinel.app.ui.DeviceOrder.steadyBand]). */
    private var bands: Map<String, String> = emptyMap()

    private fun render() {
        val now = System.currentTimeMillis()
        endRefresh(now)
        // Ordinary devices leave the list and radar soon after they're out of range (LiveWindow).
        val bleMs = Prefs.liveBleSec(this) * 1000L
        val wifiMs = Prefs.liveWifiSec(this) * 1000L
        val externalMs = Prefs.liveExternalSec(this) * 1000L
        val meshMs = Prefs.liveMeshSec(this) * 1000L
        // Settings > Scanning: trusted (whitelisted) devices can be left out of the list and radar.
        val hideTrusted = Prefs.hideWhitelisted(this)
        val live = DeviceRegistry.snapshot(now).filter {
            com.rfsentinel.app.ui.LiveWindow.keep(it, now, bleMs, wifiMs, externalMs, meshMs) &&
                !com.rfsentinel.app.ui.LiveWindow.cleared(it, now) && !(hideTrusted && WhitelistCache.contains(it.mac))
        }
        if (!ScanForegroundService.isRunning) unhideAll() // stopped from the notification, tile or car too
        // Devices swiped left ([hideRow]) are listed as ordinary ones (no flag, banner or radar alert). Waze, aircraft, radio: see their rows.
        val all = if (hiddenRows.isEmpty()) live else live.map { if (hidden(it.mac, now)) it.copy(hits = emptyList(), following = false) else it }
        val threshold = Prefs.alertThreshold(this)
        binding.refreshSwipe.isEnabled = panes.listShown
        deviceCount = all.size
        adapter.visual = com.rfsentinel.app.ui.VisualMode.on(this, com.rfsentinel.app.ui.VisualMode.Screen.DEVICE_LIST)
        adapter.size = Prefs.listSize(this)
        // The banner and radar alert only for flagged devices still in range.
        val flagged = all.filter { com.rfsentinel.app.ui.LiveWindow.alerting(it, now) }
        // The status's count: flagged devices and aircraft (the Flagged chip adds the Waze reports; the banner and radar still alert only for those in range).
        val aircraft = currentAircraft(now)
        // What the filters look at, read once for all the chips, the filter and the groups.
        val seen = all.map { com.rfsentinel.app.ui.DeviceFilter.seen(it) }
        flaggedCount = seen.count { com.rfsentinel.app.ui.DeviceFilter.FLAGGED.matches(it) } + aircraft.count { it.hit != null }
        updateBanner(flagged, threshold)
        updateStatus()

        updateSentinelChips(all, now)
        // Live counts on the chips ("Trackers 2"); empty filters stay unlabelled.
        val visualChips = com.rfsentinel.app.ui.VisualMode.on(this, com.rfsentinel.app.ui.VisualMode.Screen.STATUS)
        for ((f, chip) in filterChips) {
            val n = when (f) {
                com.rfsentinel.app.ui.DeviceFilter.ALL -> com.rfsentinel.app.ui.DeviceFilter.allCount(all.size, aircraft, liveCellCount(now),
                    currentWaze(now).size, if (ScanForegroundService.isRunning) currentRadio(now).size + currentScanner(now).count { now - it.lastAt <= ALERT_ROW_FRESH_MS } + radarSignals(now).size else 0,
                    currentTalkgroups(now).count { talkgroupOnAll(it, now) })
                com.rfsentinel.app.ui.DeviceFilter.CELLS -> liveCellCount(now)
                com.rfsentinel.app.ui.DeviceFilter.WAZE -> currentWaze(now).size
                com.rfsentinel.app.ui.DeviceFilter.AIRCRAFT -> aircraft.size
                com.rfsentinel.app.ui.DeviceFilter.FLAGGED -> flaggedCount + currentWaze(now).size + currentScanner(now).count { scannerAlerting(it, now) } + radarSignals(now).size // Waze police reports stay under Flagged (issue #29)
                com.rfsentinel.app.ui.DeviceFilter.RADIO -> if (ScanForegroundService.isRunning) currentRadio(now).size + currentScanner(now).size else 0
                com.rfsentinel.app.ui.DeviceFilter.TALKGROUPS -> currentTalkgroups(now).size
                com.rfsentinel.app.ui.DeviceFilter.RADAR -> radarSignals(now).size
                else -> seen.count { f.matches(it) }
            }
            val label = if (f == com.rfsentinel.app.ui.DeviceFilter.ALL || n > 0) "${f.label} $n" else f.label
            if (chip.text != label) chip.text = label
            styleFilterChip(chip, visualChips, if (f == com.rfsentinel.app.ui.DeviceFilter.FLAGGED && n > 0) 0xFFD0503C.toInt() else null)
            // Only the filters with something in them (and All, Flagged, the one picked, a paired radar detector's): no row of empty chips to scroll past.
            chip.visibility = if (n > 0 || (f == com.rfsentinel.app.ui.DeviceFilter.RADAR && Prefs.radarDetector(this) != null) || f == com.rfsentinel.app.ui.DeviceFilter.ALL || f == com.rfsentinel.app.ui.DeviceFilter.FLAGGED || f == filter) View.VISIBLE else View.GONE
        }
        // A device on the edge of a band keeps its place: rows would trade places at every reading.
        bands = all.associate { it.mac to com.rfsentinel.app.ui.DeviceOrder.steadyBand(bands[it.mac], it.rssi) }
        // Sort by / Group by from the ⋮ menu (alerts stay on top); the default is alerts, then closest.
        val sections = com.rfsentinel.app.ui.DeviceOrder.arrange(
            all.zip(seen).filter { (s, e) -> filter.matches(e) && matchesQuery(s) }.map { (s, e) ->
                com.rfsentinel.app.ui.DeviceOrder.Item(s, e,
                    com.rfsentinel.app.data.DeviceNames.of(s.mac) ?: s.best?.label ?: s.name ?: s.deviceType,
                    s.vendor, s.rssi, s.firstSeen, s.lastSeen)
            },
            com.rfsentinel.app.ui.DeviceOrder.sort(this), com.rfsentinel.app.ui.DeviceOrder.group(this),
            compareByDescending<com.rfsentinel.app.ui.DeviceOrder.Item<DeviceRegistry.Snapshot>> { it.value.following }
                .thenByDescending { it.value.best?.confidence ?: 0 }
                .thenBy { bandOrder(bands[it.value.mac] ?: ProximityUtil.band(it.rssi)) }
                .thenBy { it.firstSeen }
        )
        val visible = sections.flatMap { it.items }
        shownDevices = visible

        refreshMuteButton()
        // The map and radar frames take the top alert's colour.
        panes.update(flagged.maxByOrNull { it.best?.confidence ?: 0 }?.let { colorFor(it) })
        var radioBlips = 0
        if (panes.radarShown) {
            val radio = radioBlips(now, Prefs.alertThreshold(this, Category.RADIO)) + radarBlips(now)
            radioBlips = radio.size
            val fix = if (demoMode) com.rfsentinel.app.ui.DemoData.fakeLocation else ScanForegroundService.lastFix
            // Heading-up from the compass (and the GPS course while driving), north-up without either.
            binding.radarView.setFix(fix)
            binding.radarView.pinpointOff = !Prefs.pinpointFlagged(this)
            // Alerts first: with a long-range antenna on All, an alert can sit past the 200th row and never show.
            binding.radarView.setBlips(visible.sortedByDescending { com.rfsentinel.app.ui.LiveWindow.alerting(it, now) }.take(200).map { s ->
                val alert = com.rfsentinel.app.ui.LiveWindow.alerting(s, now)
                // Stays on its side after it went out of range, too: the direction goes on being worked out.
                val direction = if (s.best?.listOnly == false && !WhitelistCache.contains(s.mac)) com.rfsentinel.app.detect.Direction.read(s.mac, now) else null
                // Moving with you: the spot its signal pointed to is where it was.
                val at = if (alert && fix != null && direction?.where != com.rfsentinel.app.detect.Direction.Where.WITH)
                    knownPosition(s, fix.latitude, fix.longitude) else null
                // Placed by your turns and kept placed as you walk, or the device being located once its sweep locked.
                val tracked = if (alert && at == null) com.rfsentinel.app.ui.RadarTrack.place(s.mac, now) else null
                val swept = if (at == null && tracked == null) com.rfsentinel.app.ui.LiveRead.sweptBearing(s.mac) else null
                RadarView.Blip(
                    s.mac, s.rssi,
                    if (alert) colorFor(s) else 0,
                    alert,
                    if (alert) s.best?.label else null,
                    at?.let { com.rfsentinel.app.alpr.KnownCameras.bearingTo(fix!!.latitude, fix.longitude, it.first, it.second).toFloat() }
                        ?: tracked?.bearing ?: swept,
                    at?.let { DeviceRegistry.metersBetween(fix!!.latitude, fix.longitude, it.first, it.second).toFloat() } ?: tracked?.distanceM,
                    now - s.lastSeen,
                    source = if (Advert.Source.WIFI in s.sources) RadarView.Source.WIFI else RadarView.Source.BLUETOOTH,
                    trend = if (alert) com.rfsentinel.app.ui.DeviceRows.trend(DeviceRegistry.history(s.mac)) else 0,
                    direction = direction
                )
            } + radio + cameraBlips(fix))
        }
        if (panes.listShown) {
            val cells = cellRows(now)
            val waze = wazeRows(now, Prefs.alertThreshold(this, Category.POLICE_REPORT))
            val radio = radioRows(now, Prefs.alertThreshold(this, Category.RADIO)) + scannerRows(now)
            // A signal hitting you now goes above everything; a muted or gone one ranks with the other alerts.
            val radar = radarRows(now)
            val (radarNow, radarRest) = radar.partition { it.flashing }
            val talkgroups = talkgroupRows(now, Prefs.alertThreshold(this, Category.RADIO))
            val air = aircraftRows(now, Prefs.alertThreshold(this, Category.AIRCRAFT))
            val tpms = tpmsRows(now)
            val sub = subGhzRows(now) + radioFixRows(now)
            val alertRows = alertRows(now, (sections.flatMap { s -> s.items.map { it.mac } } +
                (cells + waze + radio + radar + talkgroups + air + tpms + sub).map { it.mac }).toSet())
            // Waze reports, radios on the air and aircraft that meet the alert threshold rank with the flagged devices;
            // the rest follow the devices.
            val (urgent, quiet) = waze.partition { it.flashing }
            val (radioLive, radioOld) = radio.partition { it.highlight != null }
            val (tgLive, tgOld) = talkgroups.partition { it.flashing || it.mac == TG_ROW + com.rfsentinel.app.sdr.SdrRadio.p25Hold }
            val (airUrgent, airQuiet) = air.partition { it.flashing }
            // Under the default sort; another Sort by keeps its own order for the devices.
            fun ranked(rows: List<DeviceRow>) = if (com.rfsentinel.app.ui.DeviceOrder.sort(this) != com.rfsentinel.app.ui.DeviceOrder.Sort.ALERTS) rows
                else rows.sortedWith(compareByDescending<DeviceRow> { it.tag?.startsWith("FOLLOWING") == true }.thenByDescending { it.confidence ?: 0 })
            // Many rows that say the same thing become one, except while searching: then you're after one of them.
            fun fold(rows: List<DeviceRow>) = if (query.isNotEmpty() || !Prefs.foldAlike(this)) rows
                else com.rfsentinel.app.ui.Lookalikes.fold(rows, openFolds) { r -> r.highlight == null && !r.flashing && !r.muted &&
                    !Favorites.contains(r.mac) && com.rfsentinel.app.data.DeviceNames.of(r.mac) == null }
            // Alerting devices from your own watchlist entries go above all of them.
            fun mine(s: DeviceRegistry.Snapshot) = com.rfsentinel.app.ui.LiveWindow.alerting(s, now) &&
                s.hits.any { it.source == com.rfsentinel.app.oui.OuiEntry.YOURS }
            if (com.rfsentinel.app.ui.DeviceOrder.group(this) == com.rfsentinel.app.ui.DeviceOrder.Group.NONE) {
                val (yours, devices) = sections.flatMap { it.items }.partition(::mine)
                val (alerting, others) = devices.partition { it.best != null && !WhitelistCache.contains(it.mac) }
                submitRows(radarNow + yours.map { toRow(it, now, threshold) } +
                    ranked(alertRows + radarRest + airUrgent + tgLive + radioLive + urgent + alerting.map { toRow(it, now, threshold) }) +
                    fold(others.map { toRow(it, now, threshold) }) + airQuiet + tgOld + radioOld + tpms + sub + cells + quiet)
            } else {
                // Grouped: everything the list shows has a group, not only Bluetooth and WiFi devices. What's
                // urgent (Waze, radio, aircraft) joins the flagged devices in Alerts, at the top.
                fun block(key: String, label: String, rows: List<DeviceRow>) =
                    if (rows.isEmpty()) emptyList() else listOf(DeviceRow.header(key, "$label · ${rows.size}")) + rows
                val alerts = com.rfsentinel.app.ui.DeviceOrder.ALERTS
                val (yours, flagged) = sections.filter { it.header == alerts }.flatMap { it.items }.partition(::mine)
                submitRows(
                    block(alerts, alerts, radarNow + yours.map { toRow(it, now, threshold) } +
                        ranked(alertRows + radarRest + airUrgent + tgLive + radioLive + urgent + flagged.map { toRow(it, now, threshold) })) +
                        sections.filter { it.header != alerts }.flatMap { sec -> block(sec.header.orEmpty(), sec.header.orEmpty(), sec.items.map { toRow(it, now, threshold) }).let(::fold) } +
                        block("x:aircraft", "Aircraft", airQuiet) + block("x:talkgroups", "Talkgroups", tgOld) +
                        block("x:radio", "Radio transmissions", radioOld) + block("x:tpms", "Tire sensors", tpms) +
                        block("x:subghz", "Remotes & sensors", sub) +
                        block("x:waze", "Waze reports", quiet) + block("x:cells", "Cell towers", cells)
                )
            }
            shownCells = cells.size + waze.size + radio.size + radar.size + talkgroups.size + air.size + tpms.size + sub.size + alertRows.size
        }
        binding.emptyState.visibility = if (visible.isEmpty() && (!panes.listShown || shownCells == 0) &&
            (!panes.radarShown || radioBlips == 0)) View.VISIBLE else View.GONE
        // Once, with the first device listed: nothing else on screen shows that long-press exists.
        if (visible.isNotEmpty() && panes.listShown && !Prefs.listTipShown(this)) {
            Prefs.setListTipShown(this, true)
            com.google.android.material.snackbar.Snackbar.make(binding.root,
                "Tap a device for details. Long-press it for watchlist, whitelist and favorite.", 8000)
                .setAction("OK") {}.show()
            listTipAt = System.currentTimeMillis()
        }
        // A filter that hides everything heard: one tap back to the full list.
        binding.showAllButton.visibility =
            if (filter != com.rfsentinel.app.ui.DeviceFilter.ALL && all.isNotEmpty()) View.VISIBLE else View.GONE
        // Not scanning: the Start button right under the note, where the eyes are.
        binding.emptyStartButton.visibility = if (all.isEmpty() && !ScanForegroundService.isRunning) View.VISIBLE else View.GONE
        binding.emptyText.text = when {
            all.isEmpty() && !ScanForegroundService.isRunning ->
                "Not listening yet.\nStart, and it tells you when police gear, a tracker or a camera is near. It only listens: it sends nothing to them."
            all.isEmpty() -> "Listening…\nWhat it hears shows here, usually within seconds. A long list is normal: neighbours' WiFi, phones, headphones."
            query.isNotBlank() -> "Nothing matches \"${query.trim()}\".\nSearch looks at names, addresses, makers and types."
            filter == com.rfsentinel.app.ui.DeviceFilter.WAZE ->
                "No Waze reports in range.\nTurn on Waze police reports in Settings and keep scanning."
            filter == com.rfsentinel.app.ui.DeviceFilter.RADIO ->
                "No radio transmissions heard in the last 5 minutes.\nNeeds an RTL-SDR or a Uniden scanner on USB. Set it up in Settings › Hardware."
            filter == com.rfsentinel.app.ui.DeviceFilter.RADAR && Prefs.radarDetector(this) == null ->
                "No radar detector paired.\nPair yours in Settings › Hardware › Radar detector."
            filter == com.rfsentinel.app.ui.DeviceFilter.RADAR ->
                "No radar or laser signal in the last 2 minutes.\n" + com.rfsentinel.app.esp.RadarDetector.status
            filter == com.rfsentinel.app.ui.DeviceFilter.TALKGROUPS ->
                "No talkgroups in the last 5 minutes.\nNeeds an RTL-SDR on USB with P25 control channel on in Settings › Hardware › RTL-SDR radio."
            filter == com.rfsentinel.app.ui.DeviceFilter.AIRCRAFT ->
                "No aircraft yet.\nNeeds an RTL-SDR on USB, or the online feeds. Both are in Settings."
            filter == com.rfsentinel.app.ui.DeviceFilter.CELLS ->
                "No cell towers yet. They're read every 15 s while scanning\n(needs Fake cell tower signs on in Settings › What to detect)."
            filter == com.rfsentinel.app.ui.DeviceFilter.FLAGGED && flaggedCount == 0 ->
                "Nothing flagged in range.\n${all.size} other ${if (all.size == 1) "device" else "devices"} heard, which is normal: ⋮ › Help says why."
            else -> "No devices match this filter."
        }
    }

    /**
     * The cell towers the phone sees right now (serving first), listed after the devices
     * under the All filter. Read every 15 s while scanning; tap opens Tools > Cell towers.
     */
    /** The radio tag on ordinary rows, like the purple CELL tag on cell towers. */
    private fun radioTag(s: DeviceRegistry.Snapshot): String =
        com.rfsentinel.app.ui.DeviceRows.radioTag(s.sources, com.rfsentinel.app.esp.isLoRaNode(s.mac, s.name))

    private fun radioColor(s: DeviceRegistry.Snapshot): Int = com.rfsentinel.app.ui.DeviceRows.radioColor(s.sources)

    private fun liveCellCount(now: Long): Int =
        if (ScanForegroundService.isRunning && now - com.rfsentinel.app.service.CellTowerStore.currentAt <= 60_000L)
            com.rfsentinel.app.service.CellTowerStore.current.size else 0

    private var shownCells = 0
    /** The pull-down asked Waze too: the spinner waits for its answer. */
    private var refreshWaze = false

    /**
     * The list's pull-down: clears the list and scans again, so what comes back is what's around right now
     * ([com.rfsentinel.app.ui.LiveWindow.cleared]). Bluetooth starts over, WiFi, the cells and Waze (when on) are checked.
     * Not scanning: starts.
     */
    private fun refreshAll() {
        val swipe = binding.refreshSwipe
        if (!ScanForegroundService.isRunning) {
            swipe.isRefreshing = false
            requestPermissionsAndStart()
            return
        }
        com.rfsentinel.app.ui.LiveWindow.clearedAt = System.currentTimeMillis()
        ScanForegroundService.rescan(this)
        val waze = com.rfsentinel.app.online.WazePolice
        refreshWaze = com.rfsentinel.app.ui.WazeUi.on(this) && waze.running && !Prefs.wazePaused(this) &&
            waze.requestCheckNow(com.rfsentinel.app.online.WazeTiming.minGapS(Prefs.wazeBackend(this) == Prefs.WAZE_DIRECT)) == null
        swipe.removeCallbacks(refreshOver)
        swipe.postDelayed(refreshOver, if (refreshWaze) 12_000L else 6_000L) // never spin for ever
        render()
    }

    private val refreshOver = Runnable { binding.refreshSwipe.isRefreshing = false; render() }

    /** At each redraw: the spinner stops once WiFi and Waze answered, and says so when Android refused the WiFi scan. */
    private fun endRefresh(now: Long) {
        val swipe = binding.refreshSwipe
        val live = com.rfsentinel.app.ui.LiveWindow
        val asked = live.clearedAt
        val refused = live.wifiRefusedAt >= asked && live.wifiResultAt < asked
        if (!swipe.isRefreshing || now - asked < 1_500L || !(refused || live.wifiResultAt >= asked) ||
            refreshWaze && com.rfsentinel.app.online.WazePolice.latestAt < asked) return
        swipe.removeCallbacks(refreshOver)
        swipe.isRefreshing = false
        if (refused) com.google.android.material.snackbar.Snackbar.make(binding.root,
            if (com.rfsentinel.app.car.CarState.connected) "Bluetooth is up to date. Android blocks the phone's WiFi scans during wireless Android Auto"
            else "Bluetooth is up to date. Android limits WiFi scans: next one in ${((live.wifiScanAt + live.wifiScanMs - now) / 1000).coerceAtLeast(1)} s", 5_000)
            .setTextMaxLines(4).show()
    }

    /**
     * The Waze reports inside the alert range (Settings > Waze), kept live by the checker: distance, direction
     * and score follow you as you drive. The map still shows the wider view range.
     */
    private fun currentWaze(now: Long): List<com.rfsentinel.app.online.WazePolice.Shown> {
        if (!ScanForegroundService.isRunning) return emptyList()
        val alertM = com.rfsentinel.app.online.WazeStatus.alertM(this)
        return com.rfsentinel.app.online.WazePolice.forList(com.rfsentinel.app.online.WazePolice.latest, alertM,
            Prefs.wazeAheadOnly(this), Prefs.wazeHideOffWay(this)).filter { !hidden(WAZE_ROW + it.report.id, now) }
    }

    /**
     * The Waze reports in range, nearest first, under the All, Flagged and Waze filters. One that reaches the alert
     * threshold (and is not silenced for its type, nor behind you when only reports ahead count) is tinted,
     * flashes, and is pinned to the top.
     */
    private fun wazeRows(now: Long, threshold: Int): List<DeviceRow> {
        if (filter != com.rfsentinel.app.ui.DeviceFilter.ALL && filter != com.rfsentinel.app.ui.DeviceFilter.WAZE && filter != com.rfsentinel.app.ui.DeviceFilter.FLAGGED) return emptyList()
        val aheadOnly = Prefs.wazeAheadOnly(this)
        return currentWaze(now)
            // With "only ahead" on, the ones on your way come first; the others stay listed, quiet, below them.
            .sortedWith(compareBy<com.rfsentinel.app.online.WazePolice.Shown> { aheadOnly && !it.onMyWay }.thenBy { it.distanceM })
            .filter { query.isBlank() || it.hit.label.contains(query.trim(), ignoreCase = true) }
            .map { w ->
                val off = aheadOnly && !w.onMyWay // behind you, another street, off your route
                val muted = com.rfsentinel.app.data.AlertMutes.isMuted(this, WAZE_ROW + w.report.id, now)
                val urgent = w.level != com.rfsentinel.app.online.WazePolice.Level.LOG &&
                    w.hit.confidence >= threshold && !off && !muted
                DeviceRow(
                    icon = com.rfsentinel.app.ui.DeviceRows.icon(Category.POLICE_REPORT, w.hit.label),
                    mac = WAZE_ROW + w.report.id,
                    title = w.hit.label,
                    // Where it is, then how long ago and how many reports, on the same line so they're seen at a glance.
                    subtitle = com.rfsentinel.app.online.WazePolice.relativeText(w.where, w.trend) + " · " +
                        com.rfsentinel.app.online.WazePolice.reportsText(w.report, now),
                    meta = listOfNotNull(listOfNotNull(w.report.street, w.report.city).joinToString(", ").ifEmpty { null },
                        "not on your way".takeIf { off }).joinToString(" · "),
                    tag = com.rfsentinel.app.ui.DeviceRows.matchTag("WAZE", w.hit.confidence),
                    tagColor = w.report.type.color,
                    highlight = if (urgent) w.report.type.color else null,
                    flashing = urgent,
                    bold = urgent,
                    confidence = w.hit.confidence,
                    canMute = true,
                    muted = muted
                )
            }
    }

    /** The radio signals heard lately: after a pull-down, those still on the air or heard since. */
    private fun currentRadio(now: Long) = com.rfsentinel.app.sdr.RadioLog.current(now)
        .filter { it.lastSeen >= com.rfsentinel.app.ui.LiveWindow.clearedAt || now - it.lastSeen <= RADIO_LIVE_MS }

    /**
     * RTL-SDR transmissions of the last few minutes (the radio log), under the All and Radio
     * filters: frequency, its name when known, signal and closer / farther trend. One on the air
     * right now at or above the alert threshold is tinted, flashes and is pinned to the top.
     */
    private fun radioRows(now: Long, threshold: Int): List<DeviceRow> {
        if ((filter != com.rfsentinel.app.ui.DeviceFilter.ALL && filter != com.rfsentinel.app.ui.DeviceFilter.RADIO) ||
            !ScanForegroundService.isRunning) return emptyList()
        val color = com.rfsentinel.app.ui.ThemeManager.ink(this, Category.RADIO.colorArgb)
        // Under All a signal leaves with the other alerts; the Radio filter keeps the log's 5 minutes.
        val keep = if (filter == com.rfsentinel.app.ui.DeviceFilter.ALL) ALERT_ROW_FRESH_MS else com.rfsentinel.app.sdr.RadioLog.KEEP_MS
        return currentRadio(now)
            .filter { r -> now - r.lastSeen <= keep }
            .filter { r -> query.isBlank() || listOfNotNull(r.mhz, r.name, r.bandLabel).any { it.contains(query.trim(), ignoreCase = true) } }
            .map { r ->
                val live = now - r.lastSeen <= RADIO_LIVE_MS
                // Muted or dismissed (swiped left): listed, but quiet.
                val muted = com.rfsentinel.app.data.AlertMutes.isMuted(this, RADIO_ROW + r.freqHz, now)
                val urgent = live && r.confidence >= threshold && !muted && r.freqHz !in com.rfsentinel.app.sdr.RadioLog.LISTED_ONLY
                val ago = (now - r.lastSeen) / 1000
                val trend = when (r.trend) {
                    com.rfsentinel.app.sdr.RadioLog.Trend.CLOSER -> "getting closer ↑"
                    com.rfsentinel.app.sdr.RadioLog.Trend.FARTHER -> "moving away ↓"
                    else -> null
                }
                DeviceRow(
                    icon = com.rfsentinel.app.ui.DeviceRows.icon(Category.RADIO),
                    mac = RADIO_ROW + r.freqHz,
                    title = "Radio ${r.mhz} MHz" + (r.name?.let { " · $it" } ?: ""),
                    subtitle = listOfNotNull(r.digital?.replaceFirstChar { it.uppercase() },
                        com.rfsentinel.app.sdr.RadioWatch.proximity(r.snrDb).takeIf { r.kind == com.rfsentinel.app.sdr.RadioWatch.Kind.TETRA },
                        "${r.snrDb} dB above the noise (peak ${r.peakSnrDb})", trend, r.bandLabel).joinToString(" · "),
                    meta = (if (ago < 3) "On the air now" else "Last heard ${com.rfsentinel.app.ui.DeviceRows.ago(ago)}") +
                        " · first ${java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(r.firstSeen))}",
                    tag = com.rfsentinel.app.ui.DeviceRows.matchTag("RADIO", r.confidence),
                    tagColor = color,
                    highlight = if (urgent) color else null,
                    flashing = urgent,
                    bold = live,
                    confidence = r.confidence,
                    canMute = true,
                    muted = muted
                )
            }
    }

    private fun currentScanner(now: Long) =
        if (ScanForegroundService.isRunning && Prefs.categoryEnabled(this, Category.RADIO)) com.rfsentinel.app.sdr.Uniden.calls(now) else emptyList()

    /** A call that alerts stays marked, at the top with the other alerts, as long as any alert that isn't about a device. */
    private fun scannerAlerting(c: com.rfsentinel.app.sdr.Uniden.Call, now: Long) = now - c.lastAt <= ALERT_ROW_FRESH_MS &&
        ScanForegroundService.P25_CONFIDENCE >= Prefs.alertThreshold(this, Category.RADIO) &&
        com.rfsentinel.app.sdr.Uniden.wanted(c.now, Prefs.scannerAlerts(this)) && !com.rfsentinel.app.data.AlertMutes.isMuted(this, c.key, now)

    /** Everything the scanner said about a channel; its row has only who and when. */
    private fun showScannerCall(key: String) {
        val now = System.currentTimeMillis()
        val c = currentScanner(now).firstOrNull { it.key == key } ?: return
        val n = c.now
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(c.name)
            .setMessage(listOfNotNull(
                n.service.ifEmpty { null }?.let { "Service: $it" }, n.department.ifEmpty { null }?.let { "Department: $it" },
                n.system.ifEmpty { null }?.let { "System: $it" }, n.tg?.let { "Talkgroup: $it" }, n.mhz?.let { "Frequency: $it MHz" },
                n.radio?.let { "Radio: $it" }, n.digital?.let { "Digital: $it" },
                "Calls: ${c.calls}, last ${com.rfsentinel.app.ui.DeviceRows.ago((now - c.lastAt) / 1000)}"
            ).joinToString("\n") + "\n\n" + if (n.near) "Close Call only picks up strong signals: this one is probably near you."
                else "Scanners hear far: this call may not be near you.")
            .setPositiveButton("Close", null)
            .setNeutralButton("Choose alerts") { _, _ -> startActivity(Intent(this, SettingsActivity::class.java)
                .putExtra(SettingsActivity.EXTRA_SECTION, SettingsActivity.SECTION_SCANNER)) }
            .show()
    }

    /** What a Uniden scanner received, a row per channel: under All (2 minutes), Radio (5), and Flagged those that alert. */
    private fun scannerRows(now: Long): List<DeviceRow> {
        if (filter != com.rfsentinel.app.ui.DeviceFilter.ALL && filter != com.rfsentinel.app.ui.DeviceFilter.RADIO && filter != com.rfsentinel.app.ui.DeviceFilter.FLAGGED) return emptyList()
        val color = com.rfsentinel.app.ui.ThemeManager.ink(this, Category.RADIO.colorArgb)
        val q = query.trim()
        return currentScanner(now).filter { c -> (if (filter == com.rfsentinel.app.ui.DeviceFilter.FLAGGED) scannerAlerting(c, now) else filter == com.rfsentinel.app.ui.DeviceFilter.RADIO || now - c.lastAt <= ALERT_ROW_FRESH_MS) &&
            (q.isEmpty() || listOf(c.name, c.now.department, c.now.system, c.now.service).any { it.contains(q, ignoreCase = true) }) }.map { c ->
            val n = c.now
            val live = now - c.lastAt <= RADIO_LIVE_MS
            val muted = com.rfsentinel.app.data.AlertMutes.isMuted(this, c.key, now)
            val confidence = ScanForegroundService.P25_CONFIDENCE
            val alerting = scannerAlerting(c, now)
            val ago = (now - c.lastAt) / 1000
            DeviceRow(
                icon = com.rfsentinel.app.ui.DeviceRows.icon(Category.RADIO),
                mac = c.key,
                title = c.name,
                subtitle = listOfNotNull(n.service.ifEmpty { null }, n.department.ifEmpty { n.system }.ifEmpty { null },
                    "${c.calls} call" + if (c.calls == 1) "" else "s").joinToString(" · "),
                meta = if (ago < 3) "Call going on" else "Last call ${com.rfsentinel.app.ui.DeviceRows.ago(ago)}",
                tag = com.rfsentinel.app.ui.DeviceRows.matchTag("SCANNER", confidence),
                tagColor = color,
                highlight = if (alerting) color else null,
                flashing = alerting && live,
                bold = live,
                confidence = confidence,
                canMute = true,
                muted = muted,
                settled = alerting && !live
            )
        }
    }

    private val radarListed get() = filter == com.rfsentinel.app.ui.DeviceFilter.ALL || filter == com.rfsentinel.app.ui.DeviceFilter.FLAGGED || filter == com.rfsentinel.app.ui.DeviceFilter.RADAR

    private fun radarSignals(now: Long) = if (ScanForegroundService.isRunning) com.rfsentinel.app.esp.RadarDetector.signals(now) else emptyList()

    /** The radar detector's alerts, a row per signal for 2 minutes, with the other alerts under All and Flagged. */
    private fun radarRows(now: Long): List<DeviceRow> {
        if (!radarListed) return emptyList()
        val color = com.rfsentinel.app.ui.ThemeManager.ink(this, Category.ALPR.colorArgb)
        val q = query.trim()
        return radarSignals(now).filter { q.isEmpty() || it.alert.title.contains(q, ignoreCase = true) || "radar detector".contains(q, ignoreCase = true) }.map { s ->
            val live = s.live(now)
            DeviceRow(
                icon = R.drawable.ic_radar,
                mac = s.key,
                title = s.alert.title,
                subtitle = listOfNotNull("Radar detector", s.alert.where, "muted".takeIf { s.alert.muted }).joinToString(" · "),
                meta = if (live) "Now" + (s.alert.level?.let { " · $it" } ?: "") else "Gone ${com.rfsentinel.app.ui.DeviceRows.ago((now - s.lastAt) / 1000)}",
                tag = if (s.alert.laser) "LASER" else "RADAR",
                tagColor = color,
                highlight = color,
                flashing = live && !s.alert.muted,
                bold = live,
                // Gone: last of the alerts, no arrow, grey.
                confidence = if (live) com.rfsentinel.app.esp.RadarAlert.headline(listOf(s.alert))?.first else 0,
                settled = !live,
                radar = if (live) s.alert else s.alert.copy(arrows = emptySet(), strength = 0, muted = true)
            )
        }
    }

    /** The signals heard now on the radar, on the side the detector gives, closer to the centre the stronger. A muted one doesn't pulse. */
    private fun radarBlips(now: Long): List<RadarView.Blip> {
        if (!radarListed) return emptyList()
        val color = com.rfsentinel.app.ui.ThemeManager.ink(this, Category.ALPR.colorArgb)
        // Oldest first, so two on the same side keep their places.
        return radarSignals(now).filter { it.live(now) }.sortedBy { it.since }.map { s ->
            val a = s.alert
            RadarView.Blip(s.key, -95 + 6 * (if (a.laser) 8 else a.strength), color, !a.muted, a.title,
                source = RadarView.Source.DETECTOR, radar = a)
        }
    }

    private fun showRadarSignal(key: String) {
        val now = System.currentTimeMillis()
        val s = radarSignals(now).firstOrNull { it.key == key } ?: return
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(s.alert.title)
            .setMessage(listOfNotNull(s.alert.where?.let { "Direction: $it" }, s.alert.level?.let { "Signal: $it" },
                "First heard ${com.rfsentinel.app.ui.DeviceRows.ago((now - s.since) / 1000)}, last ${com.rfsentinel.app.ui.DeviceRows.ago((now - s.lastAt) / 1000)}"
            ).joinToString("\n") + "\n\n" + s.alert.about)
            .setPositiveButton("Close", null)
            .show()
    }

    /** Tire-pressure sensors heard in the last 5 minutes (Settings › RTL-SDR radio › Tire sensors), under All and Radio. */
    private fun tpmsRows(now: Long): List<DeviceRow> {
        if ((filter != com.rfsentinel.app.ui.DeviceFilter.ALL && filter != com.rfsentinel.app.ui.DeviceFilter.RADIO) ||
            !ScanForegroundService.isRunning) return emptyList()
        val sdr = com.rfsentinel.app.sdr.SdrRadio
        val own = Prefs.tpmsOwn(this)
        val color = com.rfsentinel.app.ui.ThemeManager.ink(this, Category.RADIO.colorArgb)
        val time = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT)
        return sdr.tpmsRecent.entries.filter { it.value.lastSeen >= com.rfsentinel.app.ui.LiveWindow.clearedAt && now - it.value.lastSeen <= com.rfsentinel.app.sdr.SdrRadio.TPMS_LIST_MS }
            .sortedByDescending { it.value.lastSeen }
            .mapNotNull { (key, t) ->
                val r = t.reading
                val title = "Tire sensor · ${r.protocol} ${r.id}"
                val radio = com.rfsentinel.app.sdr.P25Link.radioFor("tpms:$key")?.first?.takeIf { "tpms:$key" !in own }
                if (query.isNotBlank() && !title.contains(query.trim(), ignoreCase = true)) return@mapNotNull null
                val ago = (now - t.lastSeen) / 1000
                DeviceRow(
                    icon = R.drawable.ic_row_tire,
                    mac = TPMS_ROW + key,
                    title = title,
                    subtitle = listOfNotNull(
                        "Your car".takeIf { "tpms:$key" in own },
                        radio?.let { "Rides with P25 radio $it" },
                        r.kpa?.let { "%.0f kPa (%.0f psi)".format(java.util.Locale.US, it, it * 0.145038) },
                        r.tempC?.let { "%.0f °C".format(java.util.Locale.US, it) },
                        "heard ${t.count}×"
                    ).joinToString(" · "),
                    meta = (if (ago < 3) "Heard now" else "Last heard ${com.rfsentinel.app.ui.DeviceRows.ago(ago)}") +
                        " · first ${time.format(java.util.Date(t.firstSeen))}",
                    tag = "TPMS",
                    tagColor = color,
                    highlight = null,
                    flashing = false,
                    bold = now - t.lastSeen <= RADIO_LIVE_MS
                )
            }
    }

    /** Police radios' own GPS positions (P25 LRRP, DMR GPS Info) of the last 5 minutes, alert or not, nearest first. Under All and Radio. */
    private fun radioFixRows(now: Long): List<DeviceRow> {
        if ((filter != com.rfsentinel.app.ui.DeviceFilter.ALL && filter != com.rfsentinel.app.ui.DeviceFilter.RADIO) ||
            !ScanForegroundService.isRunning) return emptyList()
        val color = com.rfsentinel.app.ui.ThemeManager.ink(this, Category.RADIO.colorArgb)
        return com.rfsentinel.app.sdr.SdrRadio.radioFixes.entries.filter { it.value.lastSeen >= com.rfsentinel.app.ui.LiveWindow.clearedAt && now - it.value.lastSeen <= com.rfsentinel.app.sdr.SdrRadio.TPMS_LIST_MS }
            .sortedBy { it.value.metres ?: Double.MAX_VALUE }
            .mapNotNull { (key, s) ->
                val f = s.fix
                val title = f.label ?: ("${f.system} radio ${f.radio ?: ""}".trimEnd() + " · GPS position")
                if (query.isNotBlank() && !title.contains(query.trim(), ignoreCase = true)) return@mapNotNull null
                val ago = (now - s.lastSeen) / 1000
                DeviceRow(
                    icon = com.rfsentinel.app.ui.DeviceRows.icon(Category.RADIO),
                    mac = key,
                    title = title,
                    subtitle = listOfNotNull(
                        s.metres?.let { com.rfsentinel.app.util.Units.distance(it) + " away" },
                        f.radiusM?.let { "accurate to ${com.rfsentinel.app.util.Units.distance(it)}" },
                        "tap for the map"
                    ).joinToString(" · "),
                    meta = if (ago < 3) "Heard now" else "Last heard ${com.rfsentinel.app.ui.DeviceRows.ago(ago)}",
                    tag = if (f.system == "AIS" || f.system == "APRS") f.system else "RADIO GPS",
                    tagColor = color,
                    highlight = null,
                    flashing = false,
                    bold = now - s.lastSeen <= RADIO_LIVE_MS
                )
            }
    }

    /**
     * Remotes, key fobs and weather sensors heard in the last 5 minutes on the tire-sensor bands, every one, alert or not,
     * named for what it is. Under All and Radio.
     */
    private fun subGhzRows(now: Long): List<DeviceRow> {
        if ((filter != com.rfsentinel.app.ui.DeviceFilter.ALL && filter != com.rfsentinel.app.ui.DeviceFilter.RADIO) ||
            !ScanForegroundService.isRunning) return emptyList()
        val color = com.rfsentinel.app.ui.ThemeManager.ink(this, Category.RADIO.colorArgb)
        val time = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT)
        return com.rfsentinel.app.sdr.SdrRadio.subGhzRecent.entries.filter { it.value.lastSeen >= com.rfsentinel.app.ui.LiveWindow.clearedAt && now - it.value.lastSeen <= com.rfsentinel.app.sdr.SdrRadio.TPMS_LIST_MS }
            .sortedByDescending { it.value.lastSeen }
            .mapNotNull { (key, t) ->
                val m = t.message
                val what = when (m.kind) { com.rfsentinel.app.sdr.SubGhz.Kind.REMOTE -> "Remote"; com.rfsentinel.app.sdr.SubGhz.Kind.KEY_FOB -> "Key fob"; else -> "Weather sensor" }
                val title = "$what · ${m.protocol} ${m.id}"
                if (query.isNotBlank() && !title.contains(query.trim(), ignoreCase = true)) return@mapNotNull null
                val ago = (now - t.lastSeen) / 1000
                DeviceRow(
                    icon = if (what == "Weather sensor") R.drawable.ic_row_thermometer else R.drawable.ic_row_remote,
                    mac = SUBGHZ_ROW + key,
                    title = title,
                    subtitle = listOfNotNull(
                        m.tempC?.let { "%.1f °C".format(java.util.Locale.US, it) },
                        m.humidity?.let { "$it% humidity" },
                        m.button?.let { "button $it" },
                        "%.2f MHz".format(java.util.Locale.US, t.mhz),
                        "heard ${t.count}×"
                    ).joinToString(" · "),
                    meta = (if (ago < 3) "Heard now" else "Last heard ${com.rfsentinel.app.ui.DeviceRows.ago(ago)}") +
                        " · first ${time.format(java.util.Date(t.firstSeen))}",
                    tag = when (m.kind) { com.rfsentinel.app.sdr.SubGhz.Kind.REMOTE -> "REMOTE"; com.rfsentinel.app.sdr.SubGhz.Kind.KEY_FOB -> "KEY FOB"; else -> "SENSOR" },
                    tagColor = color,
                    highlight = null,
                    flashing = false,
                    bold = now - t.lastSeen <= RADIO_LIVE_MS
                )
            }
    }

    /** The held P25 talkgroup, plus talkgroups (and private calls) of the last few minutes that you watch, or whose radio was heard close by on the site's input. */
    private fun currentTalkgroups(now: Long): List<com.rfsentinel.app.sdr.P25Log.Row> =
        if (!ScanForegroundService.isRunning) emptyList()
        else com.rfsentinel.app.sdr.SdrRadio.p25Log.rows().filter {
            (it.tg != null && it.tg == com.rfsentinel.app.sdr.SdrRadio.p25Hold) ||
                now - it.lastAt <= TG_LIST_MS && (it.tg in com.rfsentinel.app.sdr.SdrRadio.p25Watched || now - it.inputAt <= TG_LIST_MS)
        }

    /** Under All, only the talkgroups NEAR (keyed up on the input lately) or held: the rest only under Talkgroups. */
    private fun talkgroupOnAll(r: com.rfsentinel.app.sdr.P25Log.Row, now: Long) =
        now - r.inputAt <= TG_NEAR_MS || (r.tg != null && r.tg == com.rfsentinel.app.sdr.SdrRadio.p25Hold)

    /**
     * The Talkgroups filter's rows (under All, only the NEAR and held ones): a talkgroup whose radio keyed up on the input in
     * the last 2 minutes gets the NEAR box and, at or above the alert threshold, is tinted, flashes and is pinned to the top.
     * A held talkgroup is pinned there too, without the tint.
     */
    /** The alerts listed by [alertRows], by row key: a tap opens [com.rfsentinel.app.ui.AlertTarget]. */
    private var alertEntries = emptyMap<String, com.rfsentinel.app.data.AlertLog.Entry>()

    /**
     * Alerts of the last [ALERT_ROW_MS] that aren't about a device heard now (unusual talkgroup activity, a pager watch,
     * a tire sensor, a camera, a cell warning...), so every alert has its row, like a flagged device: under All and
     * Flagged, and under its own filter. Not when a live row already shows the same thing ([shown]). Swipe or mute
     * quiets it, as for any alert.
     */
    private fun alertRows(now: Long, shown: Set<String>): List<DeviceRow> {
        val f = filter
        fun inFilter(e: com.rfsentinel.app.data.AlertLog.Entry) = when (f) {
            com.rfsentinel.app.ui.DeviceFilter.ALL -> true
            com.rfsentinel.app.ui.DeviceFilter.FLAGGED -> !e.quiet
            com.rfsentinel.app.ui.DeviceFilter.RADIO -> e.categoryEnum == Category.RADIO && !e.key.startsWith("p25")
            com.rfsentinel.app.ui.DeviceFilter.TALKGROUPS -> e.key.startsWith("p25")
            com.rfsentinel.app.ui.DeviceFilter.AIRCRAFT -> e.categoryEnum == Category.AIRCRAFT
            com.rfsentinel.app.ui.DeviceFilter.WAZE -> e.categoryEnum == Category.POLICE_REPORT
            com.rfsentinel.app.ui.DeviceFilter.CELLS -> e.categoryEnum == Category.CELL_ANOMALY
            else -> false
        }
        // The live row the same alert would have: a talkgroup's, else its own key (radio, aircraft, Waze, tire sensor).
        fun liveRow(key: String) = if (key.startsWith("p25")) TG_ROW + key.substringAfter(':') else key
        val q = query.trim()
        val entries = com.rfsentinel.app.data.AlertLog.recent(this, quiet = true).filter { e ->
            e.mac == null && now - e.time in 0..listedMs(e.categoryEnum, e.key) && inFilter(e) && liveRow(e.key) !in shown && !hidden(e.key, now) &&
                (q.isEmpty() || e.label.contains(q, ignoreCase = true))
        }.distinctBy { it.key }
        alertEntries = entries.associateBy { it.key }
        return entries.map { e ->
            val color = com.rfsentinel.app.ui.ThemeManager.ink(this, (e.categoryEnum ?: Category.RADIO).colorArgb)
            val muted = com.rfsentinel.app.data.AlertMutes.isMuted(this, e.key, now)
            val fresh = now - e.time <= ALERT_ROW_FRESH_MS && !muted && !e.quiet
            DeviceRow(
                icon = com.rfsentinel.app.ui.DeviceRows.icon(e.categoryEnum ?: Category.RADIO, e.label),
                mac = e.key,
                title = e.label,
                subtitle = e.evidence.substringBefore(". ").take(140),
                meta = (if (e.quiet) "No alert · " else "Alerted ") + com.rfsentinel.app.ui.DeviceRows.ago((now - e.time) / 1000),
                tag = if (e.quiet) null else com.rfsentinel.app.ui.DeviceRows.matchTag(e.categoryEnum?.shortTag ?: "ALERT", e.confidence),
                tagColor = color,
                highlight = color.takeIf { !e.quiet },
                flashing = fresh,
                bold = fresh,
                confidence = e.confidence,
                canMute = !e.quiet,
                muted = muted,
                settled = !fresh && !e.quiet
            )
        }
    }

    private fun talkgroupRows(now: Long, threshold: Int): List<DeviceRow> {
        if (filter != com.rfsentinel.app.ui.DeviceFilter.ALL && filter != com.rfsentinel.app.ui.DeviceFilter.TALKGROUPS) return emptyList()
        val sdr = com.rfsentinel.app.sdr.SdrRadio
        val color = com.rfsentinel.app.ui.ThemeManager.ink(this, Category.RADIO.colorArgb)
        val min = Prefs.radioMinSnr(this)
        val playing = sdr.p25Playing
        return currentTalkgroups(now).mapNotNull { r ->
            val near = now - r.inputAt <= TG_NEAR_MS
            val held = r.tg != null && r.tg == sdr.p25Hold
            if (filter == com.rfsentinel.app.ui.DeviceFilter.ALL && !talkgroupOnAll(r, now)) return@mapNotNull null
            val title = com.rfsentinel.app.ui.P25Activity.title(r) + (sdr.p25Watched[r.tg]?.ifEmpty { null }?.let { " · $it" } ?: "")
            if (query.isNotBlank() && !title.contains(query.trim(), ignoreCase = true)) return@mapNotNull null
            val key = TG_ROW + (r.tg ?: "r${r.target}")
            val confidence = if (near) ScanForegroundService.p25InputConfidence(r.inputSnr, min) else ScanForegroundService.P25_CONFIDENCE
            // Dismissed (swiped left): listed, but quiet.
            val urgent = near && confidence >= threshold && !hidden(key, now)
            val ago = (now - r.lastAt) / 1000
            DeviceRow(
                icon = com.rfsentinel.app.ui.DeviceRows.icon(Category.RADIO),
                mac = key,
                title = title,
                subtitle = listOfNotNull(r.lastSource?.let { "Radio $it keyed up" }, "${r.calls} call" + (if (r.calls == 1) "" else "s"),
                    "EMERGENCY".takeIf { r.emergency }, "encrypted".takeIf { r.encrypted }, "Phase 2".takeIf { r.phase2 }).joinToString(" · "),
                meta = if (ago < 3) "Call going on" else "Last call ${com.rfsentinel.app.ui.DeviceRows.ago(ago)}",
                tag = com.rfsentinel.app.ui.DeviceRows.matchTag(if (near) "P25 NEAR" else "P25", confidence),
                tagColor = color,
                highlight = if (urgent) color else null,
                flashing = urgent,
                bold = now - r.lastAt <= RADIO_LIVE_MS,
                confidence = confidence,
                badges = listOfNotNull(
                    ("NEAR ${r.inputSnr} dB" to com.rfsentinel.app.ui.NEAR_BADGE).takeIf { near },
                    ("PLAYING" to com.rfsentinel.app.ui.PEER_BADGE).takeIf { playing != null && playing.tg == r.tg && playing.target == r.target },
                    ("HELD" to com.rfsentinel.app.ui.PEER_BADGE).takeIf { held })
            )
        }
    }

    /**
     * Where an alerting device is, for its direction on the radar: its own broadcast, or a located estimate
     * you are outside of (inside its circle every direction fits). Null otherwise.
     */
    private fun knownPosition(s: DeviceRegistry.Snapshot, lat: Double, lon: Double): Pair<Double, Double>? =
        s.broadcast?.let { it.lat to it.lon }
            ?: s.located?.takeIf { DeviceRegistry.metersBetween(lat, lon, it.lat, it.lon) > it.radiusM }?.let { it.lat to it.lon }

    /**
     * RTL-SDR / HackRF transmissions of the last minute on the radar, under the All and Radio filters: closer to the
     * centre the stronger the signal. One on the air right now at or above the alert threshold pulses, with its frequency.
     */
    private fun radioBlips(now: Long, threshold: Int): List<RadarView.Blip> {
        if ((filter != com.rfsentinel.app.ui.DeviceFilter.ALL && filter != com.rfsentinel.app.ui.DeviceFilter.RADIO) ||
            !ScanForegroundService.isRunning) return emptyList()
        val color = com.rfsentinel.app.ui.ThemeManager.ink(this, Category.RADIO.colorArgb)
        return currentRadio(now)
            .filter { now - it.lastSeen <= RADIO_RADAR_MS }
            .map { r ->
                val alert = now - r.lastSeen <= RADIO_LIVE_MS && r.confidence >= threshold && !hidden(RADIO_ROW + r.freqHz, now)
                // Signal above the noise as a stand-in RSSI: 40 dB lands in Near, 30 dB in Nearby (as the alert wording).
                RadarView.Blip(RADIO_ROW + r.freqHz, (-115 + r.snrDb * 3 / 2).coerceIn(-100, -30), color, alert,
                    if (alert) "${r.mhz} MHz" + (r.name?.let { " $it" } ?: "") else null, ageMs = now - r.lastSeen,
                    source = RadarView.Source.RADIO, trend = when (r.trend) {
                        com.rfsentinel.app.sdr.RadioLog.Trend.CLOSER -> 1
                        com.rfsentinel.app.sdr.RadioLog.Trend.FARTHER -> -1
                        else -> 0
                    })
            }
    }

    /**
     * Known plate and speed cameras within [CAMERA_RADAR_M], placed by distance and direction (the edge is [CAMERA_RADAR_M]),
     * each with a cone the way it faces. Only the kinds Settings alerts for, and not the ones silenced on the map.
     */
    private fun cameraBlips(fix: android.location.Location?): List<RadarView.Blip> {
        if (fix == null || !ScanForegroundService.isRunning || !Prefs.mappedCameras(this)) return emptyList()
        if (filter != com.rfsentinel.app.ui.DeviceFilter.ALL && filter != com.rfsentinel.app.ui.DeviceFilter.FLAGGED) return emptyList()
        val kc = com.rfsentinel.app.alpr.KnownCameras
        val color = com.rfsentinel.app.ui.ThemeManager.ink(this, Category.ALPR.colorArgb)
        return kc.near(com.rfsentinel.app.alpr.AlprStore.cameras, fix.latitude, fix.longitude, CAMERA_RADAR_M).filter { (c, _) ->
            (if (c.type == com.rfsentinel.app.alpr.KnownCamera.Kind.ALPR) Prefs.knownAlprAlerts(this) else Prefs.speedCameraAlerts(this)) &&
                !com.rfsentinel.app.alpr.IgnoredCameras.contains(this, c.osmId)
        }.take(30).map { (c, d) ->
            RadarView.Blip(CAMERA_BLIP + c.osmId, (-30 - d / CAMERA_RADAR_M * 70).toInt(), color, false, com.rfsentinel.app.nav.RoadLimit.fill(c, fix).label,
                kc.bearingTo(fix.latitude, fix.longitude, c.lat, c.lon).toFloat(), d.toFloat(),
                source = RadarView.Source.CAMERA, facing = com.rfsentinel.app.alpr.CameraDirections.of(this, c)?.toFloat())
        }
    }

    /** The aircraft heard right now (RTL-SDR ADS-B and the online feeds). */
    private fun currentAircraft(now: Long): List<com.rfsentinel.app.online.PoliceAircraft.Seen> = when {
        !ScanForegroundService.isRunning -> emptyList()
        else -> com.rfsentinel.app.online.PoliceAircraft.all(now).filter { !hidden(AIRCRAFT_ROW + it.plane.hex, now) }
    }

    /**
     * Aircraft as rows: under All and Flagged only the law-enforcement ones (so airliners don't fill the list), under
     * Aircraft every one, police first, then nearest. A police one at or above the alert threshold is
     * tinted, flashes and is pinned to the top. Tap: the aircraft on the map.
     */
    private fun aircraftRows(now: Long, threshold: Int): List<DeviceRow> {
        if (filter != com.rfsentinel.app.ui.DeviceFilter.ALL && filter != com.rfsentinel.app.ui.DeviceFilter.AIRCRAFT &&
            filter != com.rfsentinel.app.ui.DeviceFilter.FLAGGED) return emptyList()
        val all = filter == com.rfsentinel.app.ui.DeviceFilter.AIRCRAFT
        val me = (if (demoMode) com.rfsentinel.app.ui.DemoData.fakeLocation else ScanForegroundService.lastFix)?.let { it.latitude to it.longitude }
        val color = com.rfsentinel.app.ui.ThemeManager.ink(this, Category.AIRCRAFT.colorArgb)
        val air = com.rfsentinel.app.ui.AircraftActivity
        val alertM = Prefs.aircraftAlertKm(this) * 1000.0
        return currentAircraft(now)
            .filter { all || it.hit != null }
            .filter { s -> query.isBlank() || listOfNotNull(air.name(s.plane), s.plane.type, s.plane.owner, s.plane.registration, s.hit?.label)
                .any { it.contains(query.trim(), ignoreCase = true) } }
            .map { s -> s to me?.let { com.rfsentinel.app.online.PoliceAircraft.distance(s.plane, it.first, it.second) } }
            .sortedWith(compareByDescending<Pair<com.rfsentinel.app.online.PoliceAircraft.Seen, Double?>> { it.first.hit != null }
                .thenBy { it.second ?: Double.MAX_VALUE })
            .map { (s, d) ->
                val p = s.plane
                val hit = s.hit
                val muted = hit != null && com.rfsentinel.app.data.AlertMutes.isMuted(this, AIRCRAFT_ROW + p.hex, now)
                // Flashes only within Settings' alert distance, like its sound; with no GPS fix the distance is unknown, so it still flashes.
                val urgent = hit != null && hit.confidence >= threshold && !muted && (d == null || d <= alertM)
                val where = d?.let { m -> com.rfsentinel.app.util.Units.distance(m) +
                    me?.let { " " + air.compass(air.bearing(it.first, it.second, p.lat, p.lon)) }.orEmpty() }
                DeviceRow(
                    icon = com.rfsentinel.app.ui.DeviceRows.icon(Category.AIRCRAFT),
                    mac = AIRCRAFT_ROW + p.hex,
                    title = "Aircraft " + air.name(p) + (hit?.let { " · ${it.label}" } ?: ""),
                    subtitle = listOfNotNull(where, air.altitude(p), p.speedKt?.let { String.format(java.util.Locale.US, "%.0f kt", it) })
                        .joinToString(" · "),
                    meta = listOfNotNull(p.type, p.owner, p.registration?.takeIf { it != air.name(p) }).joinToString(" · ").ifEmpty { p.hex.uppercase() },
                    tag = if (hit != null) com.rfsentinel.app.ui.DeviceRows.matchTag("AIRCRAFT", hit.confidence) else "AIRCRAFT",
                    tagColor = color,
                    highlight = if (urgent) color else null,
                    flashing = urgent,
                    bold = hit != null,
                    heardByPeer = s.via,
                    confidence = hit?.confidence,
                    canMute = hit != null,
                    muted = muted
                )
            }
    }

    private fun cellRows(now: Long): List<DeviceRow> {
        if ((filter != com.rfsentinel.app.ui.DeviceFilter.ALL && filter != com.rfsentinel.app.ui.DeviceFilter.CELLS) ||
            !ScanForegroundService.isRunning) return emptyList()
        val at = com.rfsentinel.app.service.CellTowerStore.currentAt
        if (now - at > 60_000L) return emptyList()
        val ageSec = (now - at) / 1000
        return com.rfsentinel.app.service.CellTowerStore.current
            .sortedWith(compareByDescending<com.rfsentinel.app.detect.CellAnalyzer.Cell> { it.registered }.thenByDescending { it.dbm ?: -999 })
            .filter { c ->
                query.isBlank() || listOfNotNull(c.operator, c.rat.label, c.cellId?.toString(), "${c.mcc}-${c.mnc}")
                    .any { it.contains(query.trim(), ignoreCase = true) }
            }
            .mapIndexed { i, c ->
                val area = if (c.rat == com.rfsentinel.app.detect.CellAnalyzer.Rat.LTE || c.rat == com.rfsentinel.app.detect.CellAnalyzer.Rat.NR) "TAC" else "LAC"
                DeviceRow(
                    icon = com.rfsentinel.app.ui.DeviceRows.icon(Category.CELL_ANOMALY),
                    mac = CELL_ROW + i + ":" + c.key,
                    title = "Cell tower · ${c.rat.label}" + (c.operator?.let { " · $it" } ?: ""),
                    subtitle = listOfNotNull(
                        if (c.mcc != null || c.mnc != null) "${c.mcc ?: "?"}-${c.mnc ?: "?"}" else null,
                        c.area?.let { "$area $it" }, c.cellId?.let { "Cell $it" }, c.pci?.let { "PCI $it" }
                    ).joinToString(" · ").ifEmpty { "No IDs reported" },
                    meta = (if (c.registered) "Serving your phone" else "Neighbour cell") +
                        (c.dbm?.let { " · $it dBm" } ?: "") + " · " + com.rfsentinel.app.ui.DeviceRows.ago(ageSec),
                    tag = if (c.registered) "CELL · serving" else "CELL",
                    tagColor = 0xFF5E35B1.toInt(),
                    highlight = null, flashing = false, bold = c.registered,
                    rssi = c.dbm, barBoost = 10
                )
            }
    }

    private fun matchesQuery(s: DeviceRegistry.Snapshot): Boolean {
        if (query.isBlank()) return true
        val q = query.trim()
        return listOfNotNull(s.mac, s.name, s.vendor, s.deviceType, s.best?.label)
            .any { it.contains(q, ignoreCase = true) }
    }

    private fun colorFor(s: DeviceRegistry.Snapshot): Int {
        val best = s.best ?: return com.rfsentinel.app.ui.ThemeManager.ink(this, WHITELIST_COLOR)
        return com.rfsentinel.app.ui.DeviceRows.matchColor(this, best.category, best.tier)
    }

    /**
     * A flagged row's mute (its button, or a swipe right): no alerts from it for a while ([forever]: until unmuted);
     * done while muted, unmutes. No popup: the row's mute button shows the state.
     */
    private fun toggleMute(row: DeviceRow, forever: Boolean) {
        val mutes = com.rfsentinel.app.data.AlertMutes
        if (mutes.isMuted(this, row.mac) && !forever) mutes.unmute(this, row.mac)
        else mutes.mute(this, row.mac, if (forever) mutes.FOREVER else System.currentTimeMillis() + mutes.TAP_MS)
        binding.recyclerView.performHapticFeedback(
            if (forever) android.view.HapticFeedbackConstants.LONG_PRESS else android.view.HapticFeedbackConstants.VIRTUAL_KEY)
        render()
    }

    /** Puts a row's mute back as it was ([until] null: not muted). */
    private fun restoreMute(mac: String, until: Long?) {
        val mutes = com.rfsentinel.app.data.AlertMutes
        if (until == null) mutes.unmute(this, mac) else mutes.mute(this, mac, until)
    }

    /**
     * Rows swiped left, with the mute each had before (null: none). Muted meanwhile (no alerts), a device or a radio
     * transmission is listed as an ordinary one, a Waze report or an aircraft leaves the list; until the mute ends,
     * or the scan stops ([unhideAll]).
     */
    private val hiddenRows = HashMap<String, Long?>()

    private fun hidden(key: String, now: Long) = key in hiddenRows && com.rfsentinel.app.data.AlertMutes.isMuted(this, key, now)

    /** Scan stopped: every hidden row back as it was, its mute too. */
    private fun unhideAll() {
        if (hiddenRows.isEmpty()) return
        hiddenRows.forEach { (key, was) -> restoreMute(key, was) }
        hiddenRows.keys.filter { it.startsWith(RADIO_ROW) }.forEach { k -> k.removePrefix(RADIO_ROW).toLongOrNull()?.let { com.rfsentinel.app.sdr.SdrRadio.unskip(it) } }
        hiddenRows.clear()
    }

    private fun hidesWhole(row: DeviceRow) = row.mac.startsWith(WAZE_ROW) || row.mac.startsWith(AIRCRAFT_ROW) || row.mac in alertEntries

    private fun hideRow(row: DeviceRow) {
        val mutes = com.rfsentinel.app.data.AlertMutes
        val was = mutes.mutedUntil(this, row.mac)
        val until = System.currentTimeMillis() + mutes.TAP_MS
        if (was == null || was < until) mutes.mute(this, row.mac, until)
        hiddenRows[row.mac] = was
        // A radio row swiped away: its transmission stops playing and the sweep goes on.
        val radioHz = row.mac.takeIf { it.startsWith(RADIO_ROW) }?.removePrefix(RADIO_ROW)?.toLongOrNull()
        radioHz?.let { com.rfsentinel.app.sdr.SdrRadio.skip(it, until) }
        com.rfsentinel.app.util.Undo.show(this, if (hidesWhole(row)) "${row.title} hidden" else "${row.title} no longer flagged") {
            // Not when the scan stop already put it back.
            if (hiddenRows.containsKey(row.mac)) { hiddenRows.remove(row.mac); restoreMute(row.mac, was); radioHz?.let { com.rfsentinel.app.sdr.SdrRadio.unskip(it) } }
            render()
        }
        render()
    }

    /** What swiping [r] right or left does (Settings › Alerts), or null for nothing: aircraft and radio rows have no mute. */
    private fun swipeAction(r: DeviceRow, right: Boolean): String? {
        val noMute = r.mac.startsWith(AIRCRAFT_ROW) || r.mac.startsWith(RADIO_ROW) || r.mac.startsWith(TG_ROW)
        return Prefs.swipeAction(this, right).takeIf {
            when (it) {
                "mute" -> r.canMute && !noMute
                "hide" -> r.canMute || noMute
                // A device heard now (not an aircraft, radio or Waze row).
                "whitelist", "watchlist" -> r.canMute && DeviceRegistry.get(r.mac) != null
                else -> false
            }
        }
    }

    /** Swipe a flagged row: mute it (as its button does) or dismiss / hide it ([hideRow], with Undo), as set for each side. */
    private fun attachRowSwipes() {
        val dp = resources.displayMetrics.density
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 16 * resources.displayMetrics.scaledDensity; typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        val (accent, onAccent) = com.rfsentinel.app.ui.ChipStyle.accent(this)
        val swipeLeft = androidx.recyclerview.widget.ItemTouchHelper.LEFT; val swipeRight = androidx.recyclerview.widget.ItemTouchHelper.RIGHT
        lateinit var helper: androidx.recyclerview.widget.ItemTouchHelper
        helper = androidx.recyclerview.widget.ItemTouchHelper(object : androidx.recyclerview.widget.ItemTouchHelper.SimpleCallback(0, swipeLeft or swipeRight) {
            private fun row(vh: androidx.recyclerview.widget.RecyclerView.ViewHolder) = adapter.currentList.getOrNull(vh.bindingAdapterPosition)
            override fun getSwipeDirs(rv: androidx.recyclerview.widget.RecyclerView, vh: androidx.recyclerview.widget.RecyclerView.ViewHolder): Int {
                val r = row(vh) ?: return 0
                return (if (swipeAction(r, true) != null) swipeRight else 0) or (if (swipeAction(r, false) != null) swipeLeft else 0)
            }
            override fun onMove(rv: androidx.recyclerview.widget.RecyclerView, a: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                                b: androidx.recyclerview.widget.RecyclerView.ViewHolder) = false
            override fun onSwiped(vh: androidx.recyclerview.widget.RecyclerView.ViewHolder, direction: Int) {
                // The list reuses this row's view (no change animations), so the helper would keep it swiped off for good,
                // its swipe paint left in the row's place: re-attaching drops the swipe and puts the row back.
                helper.attachToRecyclerView(null); helper.attachToRecyclerView(binding.recyclerView)
                val r = row(vh) ?: return
                adapter.notifyItemChanged(vh.bindingAdapterPosition) // a hidden row then leaves with the next list
                when (swipeAction(r, direction == swipeRight)) {
                    "mute" -> toggleMute(r, false)
                    "hide" -> hideRow(r)
                    "whitelist" -> DeviceRegistry.get(r.mac).let { s ->
                        com.rfsentinel.app.ui.DeviceActions.whitelist(this@MainActivity, r.mac, s?.best?.label ?: s?.name ?: r.title,
                            com.rfsentinel.app.ui.DeviceActions.ssidOf(s))
                    }
                    "watchlist" -> DeviceRegistry.get(r.mac).let { s ->
                        com.rfsentinel.app.ui.DeviceActions.addToWatchlist(this@MainActivity, r.mac, s?.name, s?.advert?.isWifi == true)
                    }
                }
            }
            override fun onChildDraw(c: android.graphics.Canvas, rv: androidx.recyclerview.widget.RecyclerView, vh: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                                     dX: Float, dY: Float, state: Int, active: Boolean) {
                val v = vh.itemView
                if (dX != 0f) {
                    val right = dX > 0
                    val r = row(vh)
                    val action = r?.let { swipeAction(it, right) }
                    val mute = action == "mute" || action == "watchlist"
                    paint.color = if (mute) accent else com.rfsentinel.app.ui.ThemeManager.ink(this@MainActivity, WHITELIST_COLOR)
                    if (right) c.drawRect(v.left.toFloat(), v.top.toFloat(), v.left + dX, v.bottom.toFloat(), paint)
                    else c.drawRect(v.right + dX, v.top.toFloat(), v.right.toFloat(), v.bottom.toFloat(), paint)
                    paint.color = if (mute) onAccent else com.rfsentinel.app.ui.ThemeManager.onSolid(this@MainActivity)
                    val label = when {
                        action == "whitelist" -> "Whitelist"
                        action == "watchlist" -> "Watchlist"
                        mute -> if (r?.muted == true) "Unmute" else "Mute"
                        r != null && hidesWhole(r) -> "Hide"
                        else -> "Dismiss"
                    }
                    val y = (v.top + v.bottom) / 2f - (paint.descent() + paint.ascent()) / 2
                    if (right) c.drawText(label, v.left + 20 * dp, y, paint)
                    else c.drawText(label, v.right - 20 * dp - paint.measureText(label), y, paint)
                }
                super.onChildDraw(c, rv, vh, dX, dY, state, active)
            }
        })
        helper.attachToRecyclerView(binding.recyclerView)
    }

    private fun toRow(s: DeviceRegistry.Snapshot, now: Long, threshold: Int): DeviceRow {
        val whitelisted = WhitelistCache.contains(s.mac)
        val best = s.best
        val alert = best != null && !whitelisted
        val muted = alert && com.rfsentinel.app.data.AlertMutes.isMuted(this, s.mac, now)
        val statusColours = Prefs.statusColours(this)
        val ageSec = (now - s.lastSeen) / 1000
        val age = com.rfsentinel.app.ui.DeviceRows.ago(ageSec)
        val badges = buildList {
            if (s.following) add("FOLLOWING")
            if (Favorites.contains(s.mac)) add("★")
            if (s.isNew) add("NEW")
            if (muted) com.rfsentinel.app.data.AlertMutes.label(this@MainActivity, s.mac, now)?.let { add(it.uppercase()) }
        }
        val tag = when {
            whitelisted -> "WHITELISTED"
            best != null -> (if (s.following) "FOLLOWING · " else "") +
                com.rfsentinel.app.ui.DeviceRows.matchTag(best.category.shortTag, best.confidence)
            else -> radioTag(s)
        }
        val rows = com.rfsentinel.app.ui.DeviceRows
        val trend = if (alert && com.rfsentinel.app.ui.LiveWindow.inRange(s, now)) rows.trend(DeviceRegistry.history(s.mac)) else 0
        val alias = com.rfsentinel.app.data.DeviceNames.of(s.mac)
        val lookalike = com.rfsentinel.app.data.DeviceNames.lookalike(s.mac, DeviceRegistry.fingerprintOf(s.mac))
        val ssid = com.rfsentinel.app.ui.DeviceRows.routerSsid(best != null, s.sources, s.name, s.deviceType)
        val title = alias ?: best?.label ?: s.name ?: s.deviceType
        return DeviceRow(
            mac = s.mac,
            title = title,
            ageSec = ageSec,
            fresh = rows.freshness(ageSec, wifiOnly = Advert.Source.BLE !in s.sources),
            icon = if (best != null && !whitelisted) rows.icon(best.category, best.label, s.deviceType) else rows.icon(s.sources, s.deviceType, s.vendor),
            // A flagged row names its radio here, an ordinary one in its tag; and nothing the title already says.
            subtitle = listOfNotNull(rows.subtitle(s.mac, ssid, (s.vendor ?: s.addressType.label.substringBefore(" (")).takeUnless { best != null && rows.repeats(title, it) }),
                s.sources.joinToString("+") { if (it == Advert.Source.BLE) "BLE" else "WiFi" }.takeIf { tag != radioTag(s) }).joinToString(" · "),
            // What the first glance needs comes first: how close, how long ago, what's special. A narrow screen cuts the end.
            meta = (listOf(ProximityUtil.signal(s.rssi) + (s.distanceM.takeUnless { it.isNaN() }?.let { " " + DeviceIntel.formatDistance(it) }.orEmpty()),
                age, when (trend) { 1 -> "getting closer"; -1 -> "moving away"; else -> null }) + badges + listOf(
                // Under your own name, what it's heard as; nothing the title already says.
                (if (alias != null) best?.label ?: s.name?.let { "\"$it\"" } ?: s.deviceType
                else if (ssid != null) null
                else if (best != null && s.name != null) "\"${s.name}\"" else s.deviceType)
                    ?.takeIf { it != title && !(best != null && rows.repeats(title, it)) },
                lookalike?.let { "like your \"$it\"" }
            )).filterNotNull().joinToString(" · "),
            tag = tag,
            tagColor = when {
                whitelisted -> com.rfsentinel.app.ui.ThemeManager.ink(this, WHITELIST_COLOR)
                best == null -> com.rfsentinel.app.ui.ThemeManager.ink(this, radioColor(s))
                else -> colorFor(s)
            },
            highlight = if (alert) colorFor(s) else null,
            // Flashes only while still in range (like the beeps); a gone device keeps a steady tint.
            flashing = alert && !muted && com.rfsentinel.app.ui.LiveWindow.inRange(s, now) &&
                (s.following || (best!!.confidence >= Prefs.alertThreshold(this, best.category) && best.category != Category.TRACKER)),
            bold = alert,
            heardByEsp = com.rfsentinel.app.esp.HeardBy.esp.recent(s.mac, now) && !com.rfsentinel.app.esp.isLoRaNode(s.mac, s.name),
            heardByUsb = com.rfsentinel.app.esp.HeardBy.usb.recent(s.mac, now),
            heardByUsbBt = com.rfsentinel.app.esp.HeardBy.usbBt.recent(s.mac, now),
            heardByPhone = com.rfsentinel.app.esp.HeardBy.phone.recent(s.mac, now),
            heardByPeer = com.rfsentinel.app.esp.HeardBy.peer.via(s.mac, now),
            rssi = s.rssi.takeIf(ProximityUtil::known),
            barBoost = if (s.source == Advert.Source.BLE) Prefs.btBarBoost(this) else 0,
            confidence = best?.confidence?.takeIf { !whitelisted },
            canMute = alert,
            muted = muted,
            // Ahead, behind or moving with you first, and how sure that is: as long as the row is there.
            badges = listOfNotNull(if (alert) com.rfsentinel.app.detect.Direction.read(s.mac, now)?.let { it.badge to it.boxArgb } else null,
                if (alert && statusColours && com.rfsentinel.app.ui.LiveWindow.inRange(s, now))
                    com.rfsentinel.app.ui.DeviceRows.status(DeviceRegistry.history(s.mac)) else null),
            stale = !com.rfsentinel.app.ui.LiveWindow.inRange(s, now)
        )
    }

    private var labelPhone = false
    private var bannerAlerts = emptySet<String>()

    /** The banner says the scan can't hear (location or Bluetooth off), so the status below doesn't repeat it. */
    private var bannerDeaf = false

    private val bannerRipple by lazy {
        val tv = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
        androidx.core.content.ContextCompat.getDrawable(this, tv.resourceId)
    }

    private fun updateBanner(flagged: List<DeviceRegistry.Snapshot>, threshold: Int) {
        bannerDeaf = false
        if (!ScanForegroundService.isRunning && flagged.isEmpty()) {
            binding.threatBanner.visibility = View.GONE
            showBannerClose(false)
            return
        }
        val following = flagged.firstOrNull { it.following }
        val top = flagged.maxByOrNull { it.best!!.confidence }
        // A camera close by, a police aircraft or a Waze report, when it outranks the devices.
        val nearby = com.rfsentinel.app.online.AmbientThreats.top(this)
        val ambient = nearby?.takeIf { following == null && it.score > (top?.best?.confidence ?: 0) }
        bannerAlerts = buildSet {
            flagged.forEach { add(it.mac); if (it.following) add("following:${it.mac}") }
            // The label without its changing distance.
            nearby?.let { add(it.label.filterNot(Char::isDigit)) }
        }
        closedAlerts = closedAlerts intersect bannerAlerts
        if (bannerAlerts.isNotEmpty() && closedAlerts.containsAll(bannerAlerts)) {
            binding.threatBanner.visibility = View.GONE
            showBannerClose(false)
            return
        }
        if (ambient != null) {
            val detector = ambient.label.startsWith(com.rfsentinel.app.esp.RadarAlert.HEADLINE)
            showBanner("⚠ ${ambient.label}", if (detector) "Heard by your radar detector now" else when (ambient.category) {
                Category.ALPR -> "A camera on the map, not heard by radio"
                Category.AIRCRAFT -> "An aircraft overhead"
                Category.POLICE_REPORT -> "Reported on Waze by a driver"
                else -> ""
            }, when {
                ambient.score >= 85 -> 0xFFB3261E.toInt()
                ambient.score >= threshold -> 0xFFC8431A.toInt()
                else -> WEAK_COLOR
            }, onTap = if (detector) ({ radarSignals(System.currentTimeMillis()).firstOrNull()?.let { showRadarSignal(it.key) } })
                else if (ambient.category in PASSED_BY) ({ startActivity(Intent(this, com.rfsentinel.app.ui.MapActivity::class.java)) }) else null)
            // Its distance changes every update: TalkBack stays quiet.
            binding.bannerTitle.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
            return
        }
        val shown = following ?: top
        if (shown == null) { quietBanner(); return }
        val best = shown.best!!
        val (color, title) = when {
            following != null -> 0xFFB3261E.toInt() to "⚠ ${best.label} may be following you"
            best.tier == Tier.STRONG -> 0xFFB3261E.toInt() to "⚠ ${best.label} nearby"
            best.confidence >= Prefs.alertThreshold(this, best.category) -> 0xFFC8431A.toInt() to "${best.label} nearby"
            else -> WEAK_COLOR to "Maybe nearby: ${best.label}"
        }
        showBanner(title, com.rfsentinel.app.ui.Answer.alertDetail(best.tier, best.confidence,
            shown.distanceM.takeUnless { it.isNaN() }?.let { DeviceIntel.formatDistance(it) },
            com.rfsentinel.app.ui.DeviceRows.trend(DeviceRegistry.history(shown.mac)), flagged.size - 1), color,
            onTap = { DeviceActions.openDetails(this, shown.mac) })
    }

    /** Nothing flagged: what was checked so far, or what stops the scan from hearing (always shown, no X). */
    private fun quietBanner() {
        val line = com.rfsentinel.app.ui.Answer.quiet(System.currentTimeMillis() - DeviceRegistry.sessionStart, DeviceRegistry.checkedCount,
            locationOn() || demoMode, bluetoothOn() || demoMode, ownWifiOn())
        if (line.state == com.rfsentinel.app.ui.Answer.State.DEAF) {
            bannerDeaf = true
            showBanner("⚠ ${line.title}", line.detail, 0xFFE0A33A.toInt(), calm = true, closable = false,
                onTap = { if (!locationOn()) openLocationSettings() else openBluetoothSettings() })
            return
        }
        if (allClearClosed) {
            binding.threatBanner.visibility = View.GONE
            showBannerClose(false)
            return
        }
        val quiet = line.state == com.rfsentinel.app.ui.Answer.State.QUIET
        showBanner(if (quiet) "✓ ${line.title}" else line.title, line.detail, 0xFF2E7D32.toInt(), calm = true, onTap = if (!quiet) null else ({
            com.google.android.material.dialog.MaterialAlertDialogBuilder(this).setTitle(line.title)
                .setMessage(com.rfsentinel.app.ui.Answer.explain(line)).setPositiveButton("OK", null).show()
        }))
    }

    /** [calm]: a light tint with the theme's text colour; a full colour with white text is kept for alerts. */
    private fun showBanner(title: String, detail: String, color: Int, calm: Boolean = false, closable: Boolean = true, onTap: (() -> Unit)?) {
        val banner = binding.threatBanner
        banner.visibility = View.VISIBLE
        // TalkBack reads a new title out; the line under it changes every second and stays quiet.
        binding.bannerTitle.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        com.rfsentinel.app.ui.VisualMode.text(binding.bannerTitle, title)
        com.rfsentinel.app.ui.VisualMode.text(binding.bannerDetail, detail)
        binding.bannerDetail.visibility = if (detail.isEmpty()) View.GONE else View.VISIBLE
        // Nothing to act on: one line. A warning or an alert is read to its end.
        val lines = if (calm && closable) 1 else 4
        if (binding.bannerDetail.maxLines != lines) binding.bannerDetail.maxLines = lines
        val ink = com.rfsentinel.app.ui.ThemeManager.ink(this, color)
        banner.background.mutate().setTint(if (calm) com.rfsentinel.app.ui.VisualMode.tint(ink, 0x33) else com.rfsentinel.app.ui.ThemeManager.solid(this, color))
        val text = if (calm) com.rfsentinel.app.ui.ChipStyle.onSurface(this) else com.rfsentinel.app.ui.ThemeManager.onSolid(this)
        binding.bannerTitle.setTextColor(text)
        binding.bannerDetail.setTextColor(text)
        binding.bannerClose.imageTintList = android.content.res.ColorStateList.valueOf(text)
        banner.setOnClickListener(onTap?.let { t -> View.OnClickListener { t() } })
        banner.isClickable = onTap != null
        val ripple = if (onTap == null) null else bannerRipple
        if (banner.foreground !== ripple) banner.foreground = ripple
        showBannerClose(closable)
    }

    /** The X on the banner, with room kept for it at the end of the text. Alerts still sound and stay in the list. */
    private fun showBannerClose(show: Boolean) {
        val close = binding.bannerClose
        if ((close.visibility == View.VISIBLE) == show) return
        close.visibility = if (show) View.VISIBLE else View.GONE
        close.setOnClickListener {
            if (bannerAlerts.isEmpty()) allClearClosed = true else closedAlerts = bannerAlerts
            binding.threatBanner.visibility = View.GONE
            showBannerClose(false)
        }
        val banner = binding.threatBanner
        val dp = resources.displayMetrics.density
        banner.setPaddingRelative(banner.paddingStart, banner.paddingTop, ((if (show) 44 else 12) * dp).toInt(), banner.paddingBottom)
    }

    private fun bandOrder(band: String) = when (band) {
        "Near" -> 0
        "Nearby" -> 1
        else -> 2
    }

    private fun requestPermissionsAndStart() {
        val toAsk = (Permissions.required() + Permissions.optional())
            .filterNot { Permissions.granted(this, it) }
        if (toAsk.isEmpty()) startScanning() else permissionLauncher.launch(toAsk.toTypedArray())
    }

    private fun startScanning() {
        Prefs.setStartedByCar(this, false) // started by hand: leaving the car must not stop it
        try {
            ScanForegroundService.start(this)
        } catch (e: Exception) {
            android.util.Log.w("RFSentinel", "Scan didn't start", e)
            binding.statusText.text = "Couldn't start scanning. Check that Bluetooth and Location are on, then tap Start again."
            return
        }
        binding.root.postDelayed({ updateStatus() }, 500)
    }

    private fun stopScanning() {
        Prefs.setStartedByCar(this, false) // a manual choice: leaving the car must not override it
        val summary = scanSummary()
        ScanForegroundService.stop(this)
        summary?.let { (text, flagged) ->
            val bar = com.google.android.material.snackbar.Snackbar.make(binding.root, text, com.google.android.material.snackbar.Snackbar.LENGTH_LONG)
            if (flagged) bar.setAction("History") { startActivity(Intent(this, com.rfsentinel.app.ui.HistoryActivity::class.java)) }
            bar.show()
        }
        unhideAll()
        binding.root.postDelayed({ updateStatus() }, 300)
    }

    /**
     * What the scan that's stopping found, for a closing line: "Scan stopped after 42 min · 318 devices · nothing flagged".
     * Null for a scan too short to sum up.
     */
    private fun scanSummary(): Pair<String, Boolean>? {
        val start = DeviceRegistry.sessionStart
        val now = System.currentTimeMillis()
        if (start == 0L || now - start < 60_000) return null
        val seen = DeviceRegistry.summaries(start)
        val flagged = seen.count { s -> s.best?.let { it.confidence >= Prefs.alertThreshold(this, it.category) } == true }
        val min = ((now - start) / 60_000).toInt()
        val time = if (min < 60) "$min min" else "${min / 60} h ${min % 60} min"
        return "Scan stopped after $time · ${seen.size} ${plural(seen.size, "device", "devices")} · " +
            (if (flagged == 0) "nothing flagged" else "$flagged flagged") to (flagged > 0)
    }

    /** First launch: the setup wizard (theme, region, alerts, location, permissions). */
    private fun showOnboarding() {
        startActivity(Intent(this, com.rfsentinel.app.ui.SetupActivity::class.java))
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val wazeOn = com.rfsentinel.app.ui.WazeUi.on(this)
        menu.findItem(R.id.action_waze_now)?.isVisible = wazeOn
        menu.findItem(R.id.action_waze_status)?.isVisible = wazeOn
        menu.findItem(R.id.action_fullscreen)?.isChecked = Prefs.fullscreen(this)
        menu.findItem(R.id.action_fold_alike)?.isChecked = Prefs.foldAlike(this)
        menu.findItem(R.id.action_tetra_city)?.apply {
            isVisible = Prefs.radioTetraOn(this@MainActivity)
            isChecked = Prefs.radioTetraCity(this@MainActivity)
        }
        val muted = Prefs.alertsMuted(this)
        val left = snoozeMinutesLeft()
        menu.findItem(R.id.action_mute)?.apply {
            setIcon(when { muted -> R.drawable.ic_car_volume_off; left > 0 -> R.drawable.ic_car_snooze; else -> R.drawable.ic_car_volume })
            title = when {
                muted -> "Alerts muted. Tap for sound"
                left > 0 -> "Alerts snoozed, $left min left. Tap for sound"
                else -> "Snooze alerts ${Prefs.snoozeMinutes(this@MainActivity)} min"
            }
        }
        // The icons are white vectors; tint them to the theme's action-bar ink so they stay
        // visible on Paper and red-only in Night Drive.
        val ink = com.google.android.material.color.MaterialColors.getColor(
            supportActionBar?.themedContext ?: this, androidx.appcompat.R.attr.colorControlNormal, android.graphics.Color.WHITE
        )
        for (i in 0 until menu.size()) menu.getItem(i).icon?.mutate()?.setTint(ink)
        // Snoozed: the minutes left on the speaker, like a radar detector's mute.
        menu.findItem(R.id.action_mute)?.let { item ->
            if (left > 0 && !muted) item.icon?.let { item.icon = MinutesBadge(it, left, ink) }
        }
        // Long-press: the other lengths, mute until turned back on, sound on. (After the toolbar has laid the button out.)
        binding.root.post { findViewById<View>(R.id.action_mute)?.setOnLongClickListener { muteMenu(it); true } }
        return super.onPrepareOptionsMenu(menu)
    }

    /** Whole minutes of snooze left, rounded up; 0 when not snoozed. */
    private fun snoozeMinutesLeft(now: Long = System.currentTimeMillis()): Long {
        val until = Prefs.alertsSnoozedUntil(this)
        return if (until > now) (until - now + 59_999) / 60_000 else 0
    }

    /** What the speaker shows (muted, minutes snoozed, sound on): the menu is redrawn when it changes, wherever it was changed from. */
    private var muteShown: Pair<Boolean, Long>? = null
    private fun refreshMuteButton() {
        val now = Prefs.alertsMuted(this) to snoozeMinutesLeft()
        if (now != muteShown) { muteShown = now; invalidateOptionsMenu() }
    }

    private fun soundOn() = setSilence("Alert sound on") {
        Prefs.setAlertsMuted(this, false)
        Prefs.setAlertsSnoozedUntil(this, 0L)
    }

    private fun snoozeFor(minutes: Int) = setSilence("Alerts snoozed for $minutes min · long-press for more") {
        Prefs.setAlertsMuted(this, false)
        com.rfsentinel.app.receiver.AlertActionReceiver.snooze(this, minutes = minutes)
    }

    /** Mute, snooze or sound on, with Undo putting the speaker back as it was. */
    private fun setSilence(message: String, change: () -> Unit) {
        val muted = Prefs.alertsMuted(this)
        val until = Prefs.alertsSnoozedUntil(this)
        change()
        invalidateOptionsMenu()
        com.rfsentinel.app.util.Undo.show(this, message) {
            Prefs.setAlertsMuted(this, muted)
            Prefs.setAlertsSnoozedUntil(this, until)
            invalidateOptionsMenu()
        }
    }

    private fun muteMenu(anchor: View) {
        val silenced = Prefs.alertsSilenced(this)
        val popup = android.widget.PopupMenu(this, anchor)
        Prefs.SNOOZE_CHOICES.forEachIndexed { i, m -> popup.menu.add(0, i, i, "Snooze $m min") }
        popup.menu.add(0, MUTE_ITEM, 100, "Mute until I turn it back on")
        if (silenced) popup.menu.add(0, SOUND_ITEM, 101, "Sound on")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MUTE_ITEM -> setSilence("Alert sound and voice muted") {
                    Prefs.setAlertsMuted(this, true)
                    Prefs.setAlertsSnoozedUntil(this, 0L)
                    com.rfsentinel.app.util.Voice.silence()
                }
                SOUND_ITEM -> soundOn()
                else -> snoozeFor(Prefs.SNOOZE_CHOICES[item.itemId])
            }
            true
        }
        popup.show()
    }

    /** The speaker icon with the snooze's minutes left in its corner. */
    private class MinutesBadge(private val icon: android.graphics.drawable.Drawable, minutes: Long, color: Int) : android.graphics.drawable.Drawable() {
        private val text = if (minutes > 99) "99+" else minutes.toString()
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color; typeface = android.graphics.Typeface.DEFAULT_BOLD; textAlign = android.graphics.Paint.Align.RIGHT
        }
        override fun getIntrinsicWidth() = icon.intrinsicWidth
        override fun getIntrinsicHeight() = icon.intrinsicHeight
        override fun onBoundsChange(bounds: android.graphics.Rect) { icon.bounds = bounds }
        override fun draw(canvas: android.graphics.Canvas) {
            val b = bounds
            // The icon a little smaller, up and left, so the number fits bottom right without covering it.
            canvas.save()
            canvas.scale(0.78f, 0.78f, b.left.toFloat(), b.top.toFloat())
            icon.draw(canvas)
            canvas.restore()
            paint.textSize = b.height() * 0.48f
            canvas.drawText(text, b.right.toFloat(), b.bottom.toFloat() - b.height() * 0.02f, paint)
        }
        override fun setAlpha(alpha: Int) { icon.alpha = alpha; paint.alpha = alpha }
        override fun setColorFilter(cf: android.graphics.ColorFilter?) { icon.colorFilter = cf; paint.colorFilter = cf }
        @Deprecated("Deprecated in Java")
        override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        com.rfsentinel.app.ui.DeviceOrder.addMenu(menu, this)
        (menu.findItem(R.id.action_search)?.actionView as? SearchView)?.apply {
            queryHint = "Name, address, vendor, type..."
            setOnQueryTextListener(object : SearchView.OnQueryTextListener {
                override fun onQueryTextSubmit(q: String?) = true
                override fun onQueryTextChange(q: String?): Boolean {
                    this@MainActivity.query = q.orEmpty()
                    render()
                    return true
                }
            })
        }
        return true
    }

    /** Keeps the device list as shown now (filter and search applied) under a name, to look at later (History > Snapshots). */
    private fun saveSnapshot() {
        val devices = shownDevices
        if (devices.isEmpty()) {
            android.widget.Toast.makeText(this, "The list is empty: nothing to save", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val input = android.widget.EditText(this).apply {
            setText(com.rfsentinel.app.data.Snapshots.defaultName()); selectAll()
            setSingleLine()
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Save snapshot")
            .setForm(android.widget.FrameLayout(this).apply { setPadding(pad, 0, pad, 0); addView(input) },
                "Keeps the ${devices.size} device${if (devices.size == 1) "" else "s"} in the list now, to look at later in History > Snapshots.")
            .setPositiveButton("Save") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { com.rfsentinel.app.data.Snapshots.defaultName() }
                val app = applicationContext
                lifecycleScope.launch {
                    val id = runCatching { com.rfsentinel.app.data.Snapshots.save(app, name, devices) }.getOrNull()
                    if (id == null) {
                        com.google.android.material.snackbar.Snackbar.make(binding.root, "Couldn't save the snapshot", com.google.android.material.snackbar.Snackbar.LENGTH_LONG)
                            .setAction("Retry") { saveSnapshot() }.show()
                        return@launch
                    }
                    com.google.android.material.snackbar.Snackbar.make(binding.root, "Snapshot saved", com.google.android.material.snackbar.Snackbar.LENGTH_LONG)
                        .setAction("View") {
                            startActivity(Intent(this@MainActivity, com.rfsentinel.app.ui.SnapshotActivity::class.java)
                                .putExtra(com.rfsentinel.app.ui.SnapshotActivity.EXTRA_TRIP_ID, id))
                        }
                        .show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (com.rfsentinel.app.ui.DeviceOrder.onMenuItem(item, this)) { render(); return true }
        return when (item.itemId) {
            R.id.action_waze_now -> { com.rfsentinel.app.ui.WazeUi.checkNow(this); true }
            R.id.action_waze_status -> { com.rfsentinel.app.ui.WazeUi.openStatus(this); true }
            R.id.action_device_history -> { startActivity(Intent(this, com.rfsentinel.app.ui.DeviceHistoryActivity::class.java)); true }
            R.id.action_match_log -> { startActivity(Intent(this, DetectionLogActivity::class.java)); true }
            R.id.action_false_alerts -> { startActivity(Intent(this, DetectionLogActivity::class.java).putExtra(DetectionLogActivity.EXTRA_FALSE_ALERTS, true)); true }
            R.id.action_settings -> { startActivity(Intent(this, SettingsActivity::class.java)); true }
            R.id.action_fullscreen -> {
                Prefs.setFullscreen(this, !Prefs.fullscreen(this))
                (application as RFSentinelApp).applyFullscreen(this)
                true
            }
            R.id.action_fold_alike -> { Prefs.setFoldAlike(this, !Prefs.foldAlike(this)); invalidateOptionsMenu(); render(); true }
            R.id.action_tetra_city -> {
                val city = !Prefs.radioTetraCity(this)
                Prefs.setRadioTetraCity(this, city)
                if (com.rfsentinel.app.sdr.SdrRadio.running) com.rfsentinel.app.sdr.SdrRadio.config = com.rfsentinel.app.sdr.RadioSettings.config(this)
                android.widget.Toast.makeText(this, if (city) "TETRA City mode: only stronger bursts" else "TETRA Highway mode: most sensitive", android.widget.Toast.LENGTH_SHORT).show()
                true
            }
            R.id.action_watchlist -> { startActivity(Intent(this, com.rfsentinel.app.ouilist.OuiListActivity::class.java)); true }
            R.id.action_whitelist -> { startActivity(Intent(this, com.rfsentinel.app.whitelist.WhitelistActivity::class.java)); true }
            R.id.action_probes -> { startActivity(Intent(this, com.rfsentinel.app.probes.ProbeListActivity::class.java)); true }
            R.id.action_export -> { Exporter.showExportMenu(this); true }
            R.id.action_help -> { com.rfsentinel.app.ui.HelpDialog.show(this); true }
            R.id.action_traces -> { startActivity(Intent(this, com.rfsentinel.app.ui.TripsActivity::class.java)); true }
            R.id.action_snapshots -> {
                startActivity(Intent(this, com.rfsentinel.app.ui.TripsActivity::class.java)
                    .putExtra(com.rfsentinel.app.ui.TripsActivity.EXTRA_SECTION, com.rfsentinel.app.data.TripEntity.KIND_SNAPSHOT))
                true
            }
            R.id.action_save_snapshot -> { saveSnapshot(); true }
            R.id.action_history -> { startActivity(Intent(this, com.rfsentinel.app.ui.HistoryActivity::class.java)); true }
            // Like a radar detector's mute: a tap snoozes for the set length; muted or snoozed, a tap brings the sound back.
            R.id.action_mute -> {
                if (Prefs.alertsSilenced(this)) soundOn() else snoozeFor(Prefs.snoozeMinutes(this))
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }
}
