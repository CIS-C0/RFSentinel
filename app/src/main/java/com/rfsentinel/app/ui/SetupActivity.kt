package com.rfsentinel.app.ui

import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.card.MaterialCardView
import com.google.android.material.switchmaterial.SwitchMaterial
import com.rfsentinel.app.databinding.ActivitySetupBinding
import com.rfsentinel.app.oui.OuiWatchlist
import com.rfsentinel.app.service.ScanForegroundService
import com.rfsentinel.app.util.Permissions
import com.rfsentinel.app.util.Prefs
import com.rfsentinel.app.util.applySystemBarInsets

/**
 * First-launch setup wizard: welcome, theme, region presets, alerts, location
 * features, permissions. Every choice is saved as soon as it's made, so leaving
 * early keeps what was picked. Re-runnable from Settings.
 */
class SetupActivity : AppCompatActivity() {

    companion object {
        private const val STEPS = 6
        private const val KEY_STEP = "step"
        private const val KEY_QUICK = "quick"
        /**
         * Step to resume after a theme change. Picking a theme can trigger two
         * back-to-back recreations (ours + AppCompat's night-mode switch), and
         * the saved-instance state doesn't reliably survive both.
         */
        private var resumeStep: Int? = null
        /** Scroll position of the theme list to restore after the same recreations. */
        private var resumeScroll: Int? = null
    }

    private lateinit var binding: ActivitySetupBinding
    private var step = 0
    private var startAfter = true
    /** "Start listening" on the first page was tapped: once Android's prompt is answered, setup ends and scanning starts. */
    private var quick = false
    private var prefetchOnFinish = true
    private var stopObservingPrefetch: (() -> Unit)? = null
    /** Set when the theme maker was opened from here: the list shows a new theme when we come back. */
    private var madeTheme = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (quick) startNow(ask = false) else render()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySetupBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarInsets()
        supportActionBar?.hide()
        step = resumeStep ?: savedInstanceState?.getInt(KEY_STEP) ?: 0
        // First run: the watchlist of the country the phone is in (from the phone itself, no position, nothing sent).
        if (savedInstanceState == null && resumeStep == null && !Prefs.onboardingDone(this)) {
            val country = getSystemService(android.telephony.TelephonyManager::class.java)?.networkCountryIso?.ifBlank { null }
                ?: java.util.Locale.getDefault().country
            OuiWatchlist.presetFor(country)?.let { OuiWatchlist.setEnabledPresets(this, OuiWatchlist.getEnabledPresets(this) + it) }
        }
        resumeStep = null
        quick = savedInstanceState?.getBoolean(KEY_QUICK) == true

        binding.backButton.setOnClickListener { if (step > 0) { step--; render() } else { step = 1; render() } }
        binding.nextButton.setOnClickListener {
            if (step == 0) startNow(ask = true)
            else if (step < STEPS - 1) { step++; render() } else finishSetup()
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (step > 0) { step--; render() } else finishSetup()
            }
        })
        render()
        restoreScroll()
    }

    /**
     * Puts the theme list back where it was. Kept until an instance actually lays
     * out, since the first of two back-to-back recreations may never get that far.
     */
    private fun restoreScroll() {
        val y = resumeScroll ?: return
        binding.pageScroll.post {
            if (isFinishing || isDestroyed) return@post
            binding.pageScroll.scrollTo(0, y)
            resumeScroll = null
        }
    }

    override fun onResume() {
        super.onResume()
        if (madeTheme) { madeTheme = false; render() }
    }

    override fun onDestroy() {
        stopObservingPrefetch?.invoke()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_STEP, step)
        outState.putBoolean(KEY_QUICK, quick)
    }

    private fun render() {
        binding.stepText.text = "STEP ${step + 1} OF $STEPS"
        binding.progress.setProgressCompat(step + 1, true)
        binding.backButton.text = if (step == 0) "Set it up first" else "Back"
        binding.nextButton.text = when (step) {
            0 -> "Start listening"
            STEPS - 1 -> "Finish"
            else -> "Next"
        }
        binding.page.removeAllViews()
        stopObservingPrefetch?.invoke(); stopObservingPrefetch = null
        when (step) {
            0 -> welcome()
            1 -> theme()
            2 -> region()
            3 -> alerts()
            4 -> location()
            5 -> permissions()
        }
    }

    // ---- Pages ----------------------------------------------------------------------

    private fun welcome() {
        header("Welcome to RF Sentinel", "It listens for police gear, trackers and cameras near you, and tells you when it hears one. " +
            "Start now with the recommended settings, or set it up first, about a minute. Everything can be changed later in Settings.")
        para("RF Sentinel listens passively to the Bluetooth and WiFi signals devices around you already broadcast, and flags equipment such as body cameras, license-plate cameras, drones, trackers following you and camera glasses.")
        bullet("It never transmits to, connects to or interferes with any device.")
        val cameras = if (com.rfsentinel.app.BuildConfig.FLAVOR == "foss") "Only once you allow it." else "You can turn this off in Settings."
        bullet("Scans, detections and history stay on this phone.")
        bullet("Internet is only used for OpenStreetMap maps, for destination search and routes when you navigate, on the phone or in Android Auto, and for GitHub when you check for updates.")
        bullet("Known plate, speed and red-light camera locations come from OpenStreetMap for the area you look at. $cameras")
        bullet("Police aircraft and Waze reports are optional online sources, off until you turn them on in Settings.")
        bullet("A match means a device with that signature is nearby, not proof of who is there.")
        para("Check your local laws before use. This is not legal advice.", small = true)
    }

    private fun theme() {
        header("Pick a look", "Tap a theme to preview it right away.")
        val current = ThemeManager.current(this)
        val custom = ThemeManager.custom(this)
        ThemeManager.builtIn.forEach { t ->
            val note = if (t == ThemeManager.AppTheme.MATERIAL_YOU && !ThemeManager.isDynamicColorAvailable)
                " (this phone: standard Material 3 colours)" else ""
            card(t.title, t.description + note, selected = t == current) {
                if (t != ThemeManager.current(this)) {
                    ThemeManager.set(this, t)
                    resumeStep = step
                    resumeScroll = binding.pageScroll.scrollY
                    recreate() // restyles this screen; the step is kept
                }
            }
        }
        CustomThemes.all(this).forEach { c ->
            card(c.name, "Your own theme", selected = current == ThemeManager.AppTheme.CUSTOM && custom?.id == c.id) {
                if (!(ThemeManager.current(this) == ThemeManager.AppTheme.CUSTOM && ThemeManager.custom(this)?.id == c.id)) {
                    ThemeManager.setCustom(this, c.id)
                    resumeStep = step
                    resumeScroll = binding.pageScroll.scrollY
                    recreate()
                }
            }
        }
        button("Make your own theme (colours, font, banner...)") {
            resumeStep = step
            resumeScroll = binding.pageScroll.scrollY
            madeTheme = true
            startActivity(android.content.Intent(this, ThemeMakerActivity::class.java))
        }
        button("Import a theme file...") { themeFilePicker.launch(arrayOf("application/json", "text/plain", "*/*")) }
    }

    private val themeFilePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        ThemeImport.open(this, uri) { resumeStep = step; resumeScroll = binding.pageScroll.scrollY; recreate() }
    }

    private fun region() {
        header("Where do you use it?", "Adds watchlists of equipment known to be used by police in that region. The built-in detection (body cams, Flock, drones, trackers, glasses) works everywhere. Country not listed? Keep Global.")
        val enabled = OuiWatchlist.getEnabledPresets(this).toMutableSet()
        listOf(
            "global" to "Global: body cams (Axon, Zepcam, WatchGuard...), Flock, ShotSpotter, traffic cameras, radios",
            "canada" to "Canada: adds Cyberkar in-car systems, Getac body cams, Genetec plate readers",
            "us" to "United States",
            "france" to "France: Motorola VB400 body cams of the Police nationale and Gendarmerie, Zepcam, TETRAPOL radios",
            "uk" to "United Kingdom: Motorola and Axon body cams, Sepura / Motorola Airwave radios, Jenoptik ANPR cameras",
            "portugal" to "Portugal: Motorola SIRESP radios of PSP, GNR and INEM",
            "germany" to "Germany: Motorola VB400 body cams, Motorola and Sepura BOS digital radios",
            "spain" to "Spain: Axon body cams of the Policia Nacional, Teltronic radios",
            "italy" to "Italy: Leonardo / Selex police radios, Selea and Elsag plate readers",
            "netherlands" to "Netherlands: Zepcam body cams",
            "sweden" to "Sweden: Axon body cams, Sepura and Airbus Rakel radios",
            "bulgaria" to "Bulgaria: Motorola V500 body cams, Motorola, Hytera and Airbus TETRA radios"
        ).forEach { (key, label) ->
            check(label, key in enabled) { on ->
                if (on) enabled += key else enabled -= key
                if (on) RegionNotice.show(this, key)
                OuiWatchlist.setEnabledPresets(this, enabled)
            }
        }
    }

    private fun alerts() {
        header("Alerts", "How loud should RF Sentinel be when it spots something?")
        label("Sound an alert for matches that are at least...")
        val group = RadioGroup(this)
        val threshold = Prefs.alertThreshold(this)
        listOf(
            0 to "Weak: every match (more false alarms)",
            50 to "Probable: recommended",
            80 to "Strong only: fewest alerts"
        ).forEach { (value, text) ->
            group.addView(RadioButton(this).apply {
                id = View.generateViewId()
                this.text = text
                isChecked = when (value) {
                    0 -> threshold < 50
                    50 -> threshold in 50..79
                    else -> threshold >= 80
                }
                setOnCheckedChangeListener { _, c -> if (c) Prefs.setAlertThreshold(this@SetupActivity, value) }
            })
        }
        binding.page.addView(group)
        switch("Alert sound", Prefs.soundEnabled(this)) { Prefs.setSoundEnabled(this, it) }
        switch("Vibration", Prefs.vibrateEnabled(this), "1 pulse weak, 2 probable, 3 strong.") { Prefs.setVibrateEnabled(this, it) }
        switch("Spoken alerts", Prefs.voiceEnabled(this), "\"Axon body camera nearby\"") { Prefs.setVoiceEnabled(this, it) }
        switch("Short spoken alerts", Prefs.shortVoice(this), "\"Body cam\", \"Police car\", \"Speed camera, 50\"") { Prefs.setShortVoice(this, it) }
        switch("Floating threat bubble",
            Prefs.threatBubble(this) && android.provider.Settings.canDrawOverlays(this), "Over other apps, like Waze or Google Maps.") { on ->
            Prefs.setThreatBubble(this, on)
            if (on && !android.provider.Settings.canDrawOverlays(this)) {
                OverlayPermission.ask(this, "floating bubble", "come back here")
            }
        }
        switch("Discreet mode: hide details on the lock screen and in notifications", Prefs.discreetMode(this)) {
            Prefs.setDiscreetMode(this, it)
        }
        label("Screen while RF Sentinel is open")
        val screen = RadioGroup(this)
        val mode = Prefs.screenMode(this)
        listOf(
            Prefs.ScreenMode.ALWAYS_ON to "Always on",
            Prefs.ScreenMode.ON_WHILE_CHARGING to "On while charging",
            Prefs.ScreenMode.NORMAL to "Normal"
        ).forEach { (value, text) ->
            screen.addView(RadioButton(this).apply {
                id = View.generateViewId()
                this.text = text
                isChecked = value == mode
                setOnCheckedChangeListener { _, c ->
                    if (c) { Prefs.setScreenMode(this@SetupActivity, value); ScreenAwake.apply(this@SetupActivity) }
                }
            })
        }
        binding.page.addView(screen)
        para("On while charging suits a car or a desk and is recommended. Normal turns off like other apps.", small = true)
    }

    private fun location() {
        header("Driving & location", "GPS features, the car and known cameras. Everything stays on this phone.")
        switch("Warn me when a tracker or flagged device keeps moving with me", Prefs.followerAlerts(this)) {
            Prefs.setFollowerAlerts(this, it)
        }
        switch("Record a trace whenever scanning starts", Prefs.autoRecordTrace(this), "View it on the map later.") {
            Prefs.setAutoRecordTrace(this, it)
        }
        switch("Save GPS position with matches", Prefs.gpsTaggingEnabled(this), "Privacy-sensitive: the log then shows where you were.") {
            Prefs.setGpsTaggingEnabled(this, it)
        }
        switch("Start scanning automatically when the phone boots", Prefs.autoStartOnBoot(this)) {
            Prefs.setAutoStartOnBoot(this, it)
        }
        switch("Start scanning in the car", Prefs.carAutoStart(this), "Android Auto. Pick your car's Bluetooth later in Settings.") {
            Prefs.setCarAutoStart(this, it)
        }
        switch("Check for updates on app open", Prefs.autoUpdateCheck(this), "Asks GitHub at most every 6 hours.") {
            Prefs.setAutoUpdateCheck(this, it)
            Prefs.setUpdateCheckAsked(this, true)
        }
        label("Known cameras")
        switch("Warn me before plate-reader cameras mapped in OpenStreetMap", Prefs.knownAlprAlerts(this)) {
            Prefs.setKnownAlprAlerts(this, it)
        }
        switch("Warn me before speed and red-light cameras", Prefs.speedCameraAlerts(this)) {
            Prefs.setSpeedCameraAlerts(this, it)
        }
        label("Cell network")
        switch("Alert when the serving cell tower changes (frequent while driving; useful when parked)", Prefs.cellChangeAlerts(this)) {
            Prefs.setCellChangeAlerts(this, it)
        }
        para("No extra hardware needed: the phone alone works. To hear farther, plug a USB WiFi or Bluetooth adapter, an RTL-SDR or an ESP32 board " +
            "in while scanning and allow USB access. Which ones work: ⋮ › Help on the main screen, or the ⓘ of External hardware in Settings.", small = true)
    }

    private fun permissions() {
        header("Permissions", "Android needs your OK before any app can hear nearby Bluetooth and WiFi devices.")
        val missing = Permissions.missingRequired(this)
        val optionalMissing = Permissions.optional().filterNot { Permissions.granted(this, it) }
        if (missing.isEmpty()) {
            para("✓ Location and nearby-devices access granted.")
        } else {
            para("• Location: Android requires it to read WiFi scan results.\n• Nearby devices: to hear Bluetooth advertisements.")
            button("Grant permissions") {
                permissionLauncher.launch((Permissions.required() + Permissions.optional()).toTypedArray())
            }
        }
        if (missing.isEmpty() && optionalMissing.isNotEmpty()) {
            val noAlerts = android.Manifest.permission.POST_NOTIFICATIONS in optionalMissing
            if (noAlerts) para("Notifications are off: alerts will still sound, but won't appear in the notification shade.", small = true)
            if (android.Manifest.permission.NEARBY_WIFI_DEVICES in optionalMissing)
                para("Nearby WiFi devices is off: drones sending their Remote ID over Wi-Fi Aware won't be heard.", small = true)
            button(if (noAlerts && optionalMissing.size == 1) "Allow notifications" else "Allow") { permissionLauncher.launch(optionalMissing.toTypedArray()) }
        }
        para("Tip: in Android's battery settings, set RF Sentinel to \"Unrestricted\" so scanning keeps running in your pocket.", small = true)
        knownCamerasNearMe()
        para("New to this? ⋮ › Help on the main screen answers the usual questions.", small = true)
        check("Start scanning when I tap Finish", startAfter) { startAfter = it }
    }

    /** Pre-downloads the known cameras around you, so the map and warnings work offline from the start. */
    private fun knownCamerasNearMe() {
        label("Known cameras near you")
        para("Download the plate, speed and red-light cameras mapped in OpenStreetMap around you, " +
            "so they're on the map and warn you offline right away. Only that area is sent to the OpenStreetMap server.", small = true)
        para("No need to wait for it: tap Finish whenever you like; it keeps downloading in the background, " +
            "with its progress in your notifications.", small = true)
        // Same radius as in Settings and the map menu.
        binding.page.addView(CameraRadiusSlider.create(this))
        val btn = button("Download cameras around me now") { com.rfsentinel.app.alpr.CameraPrefetch.start(this) }
        val status = para("", small = true)
        check("Download them when I tap Finish (if not started yet)", prefetchOnFinish) { prefetchOnFinish = it }
        stopObservingPrefetch = com.rfsentinel.app.alpr.CameraPrefetch.observe { s ->
            val located = com.rfsentinel.app.alpr.CameraPrefetch.canRun(this)
            btn.isEnabled = located && s !is com.rfsentinel.app.alpr.CameraPrefetch.State.Locating &&
                s !is com.rfsentinel.app.alpr.CameraPrefetch.State.Downloading
            status.text = cameraPrefetchText(s, located)
        }
    }

    /** Straight to listening with the recommended settings; a refused permission leads to the page that explains it. */
    private fun startNow(ask: Boolean) {
        val missing = Permissions.missingRequired(this)
        if (missing.isNotEmpty() && ask) {
            quick = true
            permissionLauncher.launch((Permissions.required() + Permissions.optional()).toTypedArray())
            return
        }
        quick = false
        if (missing.isEmpty()) finishSetup(start = true) else { step = STEPS - 1; render() }
    }

    private fun finishSetup(start: Boolean = step == STEPS - 1 && startAfter) {
        // Before the flag: a finished setup with no saved regions reads as an older install (OuiWatchlist.defaultPresets).
        OuiWatchlist.setEnabledPresets(this, OuiWatchlist.getEnabledPresets(this))
        Prefs.setOnboardingDone(this)
        val prefetch = com.rfsentinel.app.alpr.CameraPrefetch
        if (step == STEPS - 1 && prefetchOnFinish && prefetch.canRun(this) && !prefetch.isRunning &&
            prefetch.state !is com.rfsentinel.app.alpr.CameraPrefetch.State.Done
        ) {
            prefetch.start(this) // carries on in the background; progress in the notification
        }
        if (start && Permissions.missingRequired(this).isEmpty() && !ScanForegroundService.isRunning) {
            runCatching { ScanForegroundService.start(this) }
                .onFailure { Toast.makeText(this, "Couldn't start scanning: tap Start on the main screen", Toast.LENGTH_LONG).show() }
        }
        finish()
    }

    // ---- Small view helpers ------------------------------------------------------------

    private val dp get() = resources.displayMetrics.density

    private fun header(title: String, subtitle: String) {
        binding.titleText.text = title
        binding.subtitleText.text = subtitle
    }

    private fun para(text: String, small: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (small) 12f else 15f)
            setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
            if (small) alpha = 0.75f
        }.also { binding.page.addView(it) }

    private fun bullet(text: String) { para("• $text") }

    private fun label(text: String) {
        binding.page.addView(TextView(this).apply {
            this.text = text
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, (8 * dp).toInt(), 0, (4 * dp).toInt())
        })
    }

    private fun switch(text: String, checked: Boolean, detail: String? = null, onChange: (Boolean) -> Unit) {
        binding.page.addView(SwitchMaterial(this).apply {
            this.text = text
            isChecked = checked
            setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
            setOnCheckedChangeListener { _, c -> onChange(c) }
        })
        detail?.let { para(it, small = true) }
    }

    private fun check(text: String, checked: Boolean, onChange: (Boolean) -> Unit) {
        binding.page.addView(CheckBox(this).apply {
            this.text = text
            isChecked = checked
            setOnCheckedChangeListener { _, c -> onChange(c) }
        })
    }

    private fun button(text: String, onClick: () -> Unit): android.widget.Button =
        com.google.android.material.button.MaterialButton(this).apply {
            this.text = text
            setOnClickListener { onClick() }
        }.also { binding.page.addView(it) }

    private fun card(title: String, desc: String, selected: Boolean, onClick: () -> Unit) {
        val card = MaterialCardView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = (10 * dp).toInt() }
            radius = 14 * dp
            strokeWidth = ((if (selected) 3 else 1) * dp).toInt()
            strokeColor = com.google.android.material.color.MaterialColors.getColor(
                this@SetupActivity,
                if (selected) com.google.android.material.R.attr.colorSecondary else com.google.android.material.R.attr.colorOnSurface,
                0xFF888888.toInt()
            ).let { if (selected) it else (it and 0x00FFFFFF) or 0x33000000 }
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * dp).toInt(), (12 * dp).toInt(), (16 * dp).toInt(), (12 * dp).toInt())
            addView(TextView(context).apply {
                text = (if (selected) "◉  " else "○  ") + title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTypeface(typeface, Typeface.BOLD)
            })
            addView(TextView(context).apply {
                text = desc
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                alpha = 0.8f
            })
        }
        card.addView(inner)
        binding.page.addView(card)
    }
}
