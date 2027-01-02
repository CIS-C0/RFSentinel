package com.rfsentinel.app.settings

import android.bluetooth.le.ScanSettings
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.RadioButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.AdapterView
import android.widget.ArrayAdapter
import com.rfsentinel.app.ui.CustomThemes
import com.rfsentinel.app.ui.ThemeManager
import com.rfsentinel.app.ui.ThemeImport
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.core.widget.doAfterTextChanged
import androidx.appcompat.widget.AppCompatSpinner
import com.google.android.material.slider.Slider
import com.google.android.material.switchmaterial.SwitchMaterial
import com.rfsentinel.app.R
import com.rfsentinel.app.data.AppDatabase
import com.rfsentinel.app.databinding.ActivitySettingsBinding
import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.oui.OuiWatchlist
import com.rfsentinel.app.service.ScanForegroundService
import com.rfsentinel.app.ui.setForm
import com.rfsentinel.app.usb.UsbPick
import com.rfsentinel.app.util.Prefs
import com.rfsentinel.app.util.applySystemBarInsets
import kotlinx.coroutines.launch

class SettingsActivity : AppCompatActivity() {

    companion object {
        /**
         * How well a setting's name matches the search: 3 it starts with it, 2 a word in it does, 1 it's inside a word,
         * 0 not at all (found by its ⓘ only).
         */
        internal fun matchScore(name: String, q: String): Int {
            val n = name.lowercase().trimStart { !it.isLetterOrDigit() }
            val i = n.indexOf(q)
            return when {
                i < 0 -> 0
                i == 0 -> 3
                Regex("""(^|[^\p{L}\p{N}])""" + Regex.escape(q)).containsMatchIn(n) -> 2
                else -> 1
            }
        }

        private const val FORGET_OUI_SPY = "Forget the paired board"
        /** The unit after each Watch this place field. */
        private val PLACE_UNITS = mapOf("learn_min" to "min", "min_rssi" to "dBm", "new_window_s" to "s", "gone_min" to "min",
            "back_min" to "min", "radius_m" to "m", "jump_db" to "dB", "jumps" to "times")
        /** The widest unit in Trackers & followers: every field there gets its width, so they line up. */
        private const val PLACE_UNIT_WIDEST = "times"
        /** Opens Settings on one section's page (Back then leaves Settings): e.g. [SECTION_MAP] from the map. */
        const val EXTRA_SECTION = "open_section"
        const val SECTION_MAP = "map"
        const val SECTION_NAV = "navigation"
        const val SECTION_DATA = "data"
        const val SECTION_RADIO = "radio"
        const val SECTION_HARDWARE = "hardware"
        const val SECTION_USB_WIFI = "usbwifi"
        const val SECTION_USB_BT = "usbbt"
        const val SECTION_BOARDS = "boards"
        const val SECTION_OUISPY = "ouispy"
        const val SECTION_V1 = "v1"
        const val SECTION_WATCH = "watch"
        const val SECTION_SCANNER = "scanner"
        private const val HOME = "home"
        private const val KEY_TRAIL = "trail"
        private const val KEY_OWN_SOUND = "own_sound_for"
        /** Tag of a fold's box, which starts a setting of its own in the search. */
        private const val FOLD = "fold"

        /** Settings opened on the RTL-SDR radio section, for screens that need a scan ticked there. */
        fun openRadio(from: android.content.Context) = from.startActivity(Intent(from, SettingsActivity::class.java).putExtra(EXTRA_SECTION, SECTION_RADIO))
        private const val PRESETS_INFO = "Adds lists of equipment known to be used by police in that region. The built-in detection " +
            "(body cams, Flock, drones, trackers, glasses) works everywhere.\n\n" +
            "Global: body cams (Axon, Zepcam, WatchGuard...), Flock, ShotSpotter, traffic cameras, radios.\n" +
            "Canada: adds Cyberkar in-car systems, Getac body cams, Genetec plate readers.\n" +
            "France: Motorola VB400 body cams of the Police nationale and Gendarmerie, Zepcam, TETRAPOL radios.\n" +
            "United Kingdom: Motorola and Axon body cams, Sepura / Motorola Airwave radios, Jenoptik ANPR cameras.\n" +
            "Portugal: Motorola SIRESP radios of PSP, GNR and INEM.\n" +
            "Germany: Motorola VB400 body cams, Motorola and Sepura BOS digital radios.\n" +
            "Spain: Axon body cams of the Policia Nacional, Teltronic radios.\n" +
            "Italy: Leonardo / Selex police radios, Selea and Elsag plate readers.\n" +
            "Netherlands: Zepcam body cams.\n" +
            "Sweden: Axon body cams of the Swedish police, Sepura and Airbus Rakel radios.\n" +
            "Bulgaria: Motorola V500 body cams of the National Police Service, Motorola, Hytera and Airbus TETRA radios."
        const val WAZE_WARNING_SHORT = "Use at your own risk. Reports come from third-party services RF Sentinel doesn't run or endorse " +
            "(OpenWeb Ninja with your own key, or Waze itself); your account, your responsibility."
        const val WAZE_WARNING = "Waze police reports are read through OpenWeb Ninja's Waze API with your own API key.\n\n" +
            "• Use this feature at your own risk.\n" +
            "• OpenWeb Ninja and Waze are third-party services. RF Sentinel isn't affiliated with them, doesn't endorse them, " +
            "and does not grant you any right to use them or their data: you're responsible for following their terms and your local laws.\n" +
            "• Each request sends a box of about 4 km around your position to OpenWeb Ninja, and may cost you money on your plan.\n" +
            "• Reports are unverified crowd reports and can be wrong or out of date.\n\n" +
            "It stays off unless you enable it, and you can turn it off at any time."

        const val WAZE_DIRECT_WARNING = "Direct reads Waze police reports from Waze itself, using the Waze app's own protocol.\n\n" +
            "• Use this feature at your own risk.\n" +
            "• RF Sentinel registers an anonymous Waze account on this phone (stored encrypted) and presents itself to Waze as the Waze app. " +
            "Each update sends Waze, a Google service, your IP address and your position rounded to a 1 km grid (about 500 m off at most), as often as you set below (every minute by default).\n" +
            "• Waze isn't affiliated with RF Sentinel and may change or block this at any time; you're responsible for following their terms and your local laws.\n" +
            "• Reports are unverified crowd reports and can be wrong or out of date. Only police reports are used.\n\n" +
            "It stays off unless you enable it, and you can switch back to OpenWeb Ninja or turn it off at any time."

        /**
         * Scroll position to restore after a theme change restyles this screen
         * (possibly twice: ours + AppCompat's night-mode switch).
         */
        private var resumeScroll: Int? = null
        private val SCAN_MODES = intArrayOf(
            ScanSettings.SCAN_MODE_LOW_LATENCY, ScanSettings.SCAN_MODE_BALANCED, ScanSettings.SCAN_MODE_LOW_POWER
        )
    }
    private lateinit var binding: ActivitySettingsBinding
    private var stopObservingPrefetch: (() -> Unit)? = null
    private var stopObservingDeflock: (() -> Unit)? = null
    private val categorySwitches = mutableMapOf<Category, SwitchMaterial>()
    /** What follows each category switch (its alert chips, its own controls): one listener calls them all. */
    private val switchFollowers = HashMap<SwitchMaterial, MutableList<(Boolean) -> Unit>>()

    private fun SwitchMaterial.onToggle(f: (Boolean) -> Unit) {
        val list = switchFollowers.getOrPut(this) {
            mutableListOf<(Boolean) -> Unit>().also { l -> setOnCheckedChangeListener { _, on -> l.toList().forEach { it(on) } } }
        }
        list += f
    }
    private var airTagSwitch: SwitchMaterial? = null
    private var flockSwitch: SwitchMaterial? = null
    private var mappedCamerasSwitch: SwitchMaterial? = null
    /** What a switch last held. A default that follows another setting is written only once you move the switch. */
    private val switchWas = HashMap<SwitchMaterial, Boolean>()
    private fun moved(sw: SwitchMaterial) = switchWas.put(sw, sw.isChecked) != sw.isChecked
    private var wazeKeyInput: android.widget.EditText? = null
    private var aircraftStatusText: android.widget.TextView? = null
    private var wazeStatusText: android.widget.TextView? = null

    /** Watch this place's number fields, by their [Prefs.PLACE_LIMITS] key. */
    private val placeFields get() = listOf(
        "learn_min" to binding.placeLearnInput, "min_rssi" to binding.placeRssiInput, "new_window_s" to binding.placeNewInput,
        "gone_min" to binding.placeGoneInput, "back_min" to binding.placeBackInput, "radius_m" to binding.placeRadiusInput,
        "jump_db" to binding.placeJumpInput, "jumps" to binding.placeJumpsInput,
    )

    private fun SwitchMaterial.bindLive(on: Boolean, save: (Boolean) -> Unit) {
        isChecked = on
        setOnCheckedChangeListener { _, value -> save(value) }
    }

    private fun LinearLayout.toggle(text: String, on: Boolean, details: String? = null, save: (Boolean) -> Unit) =
        SwitchMaterial(this@SettingsActivity).apply {
            this.text = text
            bindLive(on, save)
        }.also { addView(if (details == null) it else infoRow(it, details)) }

    private fun LinearLayout.label(text: String, small: Boolean = false) = TextView(this@SettingsActivity).apply {
        this.text = text
        textSize = if (small) 12f else 14f
        if (small) alpha = 0.75f
        setPadding(0, if (small) 0 else dp(10), 0, dp(2))
    }.also { addView(it) }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun spinner(labels: List<String>, selected: Int, description: String, save: (Int) -> Unit) =
        AppCompatSpinner(this).apply {
            adapter = ArrayAdapter(this@SettingsActivity, android.R.layout.simple_spinner_item, labels).also {
                it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setSelection(selected)
            contentDescription = description
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = save(position)
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }

    private fun slider(from: Int, to: Int, current: Int, step: Int = 1, description: String,
                       format: ((Int) -> String)? = null, save: (Int) -> Unit) = Slider(this).apply {
        valueFrom = from.toFloat()
        valueTo = to.toFloat()
        stepSize = step.toFloat()
        value = current.coerceIn(from, to).toFloat()
        contentDescription = description
        if (format != null) setLabelFormatter { format(it.toInt()) }
        addOnChangeListener { _, value, fromUser -> if (fromUser) save(value.toInt()) }
    }

    private val bannerPicker = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val ok = ThemeManager.setBanner(this, uri)
        Toast.makeText(
            this,
            if (ok) "Banner set - it shows on the main screen in themes with an animated header" else "That file isn't a readable image (max 8 MB)",
            Toast.LENGTH_LONG
        ).show()
        updateBannerButtons()
    }

    /** The alert whose own sound is being picked; kept through a rotation. */
    private var ownSoundFor = com.rfsentinel.app.util.OwnSounds.Level.STRONG

    private val ownSoundPicker = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val level = ownSoundFor
        lifecycleScope.launch {
            val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.rfsentinel.app.util.OwnSounds.set(this@SettingsActivity, level, uri) }
            if (ok) com.rfsentinel.app.util.AlertPlayer.previewOwn(this@SettingsActivity, level)
            else Toast.makeText(this@SettingsActivity, "That file isn't a sound this phone plays, or it's over 5 MB", Toast.LENGTH_LONG).show()
            chooseOwnSounds()
        }
    }

    /** Your own alert sounds: each kind of alert with the sound it uses. */
    private fun chooseOwnSounds() {
        if (isFinishing) return
        val levels = com.rfsentinel.app.util.OwnSounds.Level.entries
        MaterialAlertDialogBuilder(this)
            .setTitle("Your own alert sounds")
            .setItems(levels.map { "${it.label}: ${com.rfsentinel.app.util.OwnSounds.name(this, it) ?: "built-in"}" }.toTypedArray()) { _, i -> ownSound(levels[i]) }
            .setPositiveButton("Done", null)
            .show()
    }

    private fun ownSound(level: com.rfsentinel.app.util.OwnSounds.Level) {
        fun pick() { ownSoundFor = level; runCatching { ownSoundPicker.launch("audio/*") }
            .onFailure { Toast.makeText(this, "No app on this phone can pick a sound file", Toast.LENGTH_LONG).show() } }
        val name = com.rfsentinel.app.util.OwnSounds.name(this, level) ?: return pick()
        MaterialAlertDialogBuilder(this)
            .setTitle("${level.label}: $name")
            .setItems(arrayOf("Play", "Choose another file", "Back to the built-in sound")) { _, i ->
                when (i) {
                    0 -> { com.rfsentinel.app.util.AlertPlayer.previewOwn(this, level); ownSound(level) }
                    1 -> pick()
                    else -> { com.rfsentinel.app.util.OwnSounds.clear(this, level); chooseOwnSounds() }
                }
            }
            .setNegativeButton("Back") { _, _ -> com.rfsentinel.app.util.AlertPlayer.stopPreview(false); chooseOwnSounds() }
            .show()
    }

    private val excamPicker = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        excamButton.isEnabled = false
        excamText.text = "Reading the file..."
        lifecycleScope.launch {
            val result = runCatching { com.rfsentinel.app.alpr.ExcamImport.fromUri(this@SettingsActivity, uri) }
            excamButton.isEnabled = true
            result.onSuccess { refreshCameraWarnings() }
            excamText.text = result.fold({ it }, { "Not imported: " + (it.message ?: it.javaClass.simpleName) })
        }
    }

    /** A running scan picks up a changed camera set. */
    private fun refreshCameraWarnings() {
        if (com.rfsentinel.app.service.ScanForegroundService.isRunning) runCatching {
            startService(Intent(this, com.rfsentinel.app.service.ScanForegroundService::class.java)
                .setAction(com.rfsentinel.app.service.ScanForegroundService.ACTION_REFRESH_LOCATION))
        }
    }

    /** Transcribe saved voice: Android's speech recognizer needs the microphone permission, though the mic is never opened. */
    private val speechPermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        setP25Transcribe(granted)
        if (!granted) { Toast.makeText(this, "Calls aren't transcribed without it", Toast.LENGTH_LONG).show(); transcribeBox?.isChecked = false }
    }
    private var transcribeBox: android.widget.CheckBox? = null

    /** Settings › Whisper model: download (with progress, cancel by tapping again) or delete. */
    private fun whisperButton(): View = com.google.android.material.button.MaterialButton(this, null, android.R.attr.borderlessButtonStyle).apply {
        val w = com.rfsentinel.app.sdr.P25Whisper
        var loading = false
        fun label() { text = if (w.ready(this@SettingsActivity)) "Delete Whisper model" else "Download Whisper model (75 MB)" }
        label()
        setOnClickListener {
            when {
                loading -> { w.cancel(); text = "Cancelling…" }
                w.ready(this@SettingsActivity) -> MaterialAlertDialogBuilder(this@SettingsActivity)
                    .setTitle("Delete the Whisper model?")
                    .setMessage("Calls are transcribed by Android's recognizer again (Android 13 and newer). You can download it again later.")
                    .setPositiveButton("Delete") { _, _ -> w.delete(this@SettingsActivity); label() }
                    .setNegativeButton("Cancel", null)
                    .show()
                else -> {
                    loading = true; text = "Downloading… 0%"
                    w.download(this@SettingsActivity, { pct -> post { if (loading) text = "Downloading… $pct% · tap to cancel" } }) { err ->
                        post {
                            loading = false; label()
                            if (err != null && err != "cancelled") Toast.makeText(this@SettingsActivity, "Whisper model not downloaded: $err", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
    }

    private fun setP25Transcribe(on: Boolean) {
        Prefs.setP25Transcribe(this, on); com.rfsentinel.app.sdr.P25Transcribe.enabled = on
    }

    private val backgroundLocation = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) Toast.makeText(this, "A scan started with the app closed finds devices once you open the app", Toast.LENGTH_LONG).show()
    }

    /**
     * Started at boot or in the car with the app closed, the scan gets location only with "Allow all the time"; without
     * it Bluetooth and WiFi scans find nothing. Optional: offered when either switch is turned on.
     */
    private fun offerBackgroundLocation() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return
        val granted = android.content.pm.PackageManager.PERMISSION_GRANTED
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != granted ||
            checkSelfPermission(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) == granted) return
        MaterialAlertDialogBuilder(this)
            .setTitle("Allow location all the time?")
            .setMessage("Android gives a scan started with the app closed no location, so it finds no Bluetooth or WiFi " +
                "devices until you open the app. Choose \"Allow all the time\" to scan from the start. Optional.")
            .setPositiveButton("Continue") { _, _ -> backgroundLocation.launch(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) }
            .setNegativeButton("Not now", null)
            .show()
    }

    private val connectPermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) chooseCarDevices()
        else Toast.makeText(this, "Needed to recognise your car's Bluetooth", Toast.LENGTH_LONG).show()
    }

    private fun hasConnectPermission() = android.os.Build.VERSION.SDK_INT < 31 ||
        checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /** Lists paired Bluetooth devices so the user can tick their car(s). */
    @android.annotation.SuppressLint("MissingPermission") // checked by hasConnectPermission()
    private fun chooseCarDevices() {
        if (!hasConnectPermission()) {
            connectPermission.launch(android.Manifest.permission.BLUETOOTH_CONNECT); return
        }
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager)?.adapter
        val paired = runCatching { adapter?.bondedDevices?.toList() }.getOrNull().orEmpty()
            .sortedBy { runCatching { it.name }.getOrNull() ?: it.address }
        if (paired.isEmpty()) {
            Toast.makeText(this, "No paired Bluetooth devices: pair your car first", Toast.LENGTH_LONG).show(); return
        }
        val chosen = Prefs.carDevices(this).toMutableSet()
        val labels = paired.map { d ->
            val car = d.bluetoothClass?.deviceClass.let {
                it == android.bluetooth.BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO ||
                    it == android.bluetooth.BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE
            }
            (runCatching { d.name }.getOrNull() ?: d.address) + if (car) "  (car audio)" else ""
        }.toTypedArray()
        val checked = paired.map { it.address in chosen }.toBooleanArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Which Bluetooth is your car?")
            .setMultiChoiceItems(labels, checked) { _, i, on ->
                if (on) chosen += paired[i].address else chosen -= paired[i].address
            }
            .setPositiveButton("Save") { _, _ ->
                Prefs.setCarDevices(this, chosen)
                updateCarDevicesText()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Lists the phone's music apps (those with a media service or Play button receiver) to start in the car. */
    private fun chooseMusicApp() {
        val apps = com.rfsentinel.app.receiver.CarMusic.apps(this)
        if (apps.isEmpty()) {
            Toast.makeText(this, "No music app found on this phone", Toast.LENGTH_LONG).show()
            binding.carMusicSwitch.isChecked = Prefs.carMusicApp(this) != null && binding.carMusicSwitch.isChecked
            return
        }
        val current = apps.indexOfFirst { it.first == Prefs.carMusicApp(this) }
        MaterialAlertDialogBuilder(this)
            .setTitle("Music app to play in the car")
            .setSingleChoiceItems(apps.map { it.second }.toTypedArray(), current) { d, i ->
                Prefs.setCarMusicApp(this, apps[i].first)
                binding.carMusicSwitch.isChecked = true
                if (Prefs.carDevices(this).isEmpty()) chooseCarDevices()
                updateMusicButton()
                d.dismiss()
            }
            .setNegativeButton("Cancel") { _, _ -> if (Prefs.carMusicApp(this) == null) binding.carMusicSwitch.isChecked = false }
            .show()
    }

    private fun editIgnoredSsids() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val input = android.widget.EditText(this).apply {
            setText(Prefs.ignoredSsidWords(this@SettingsActivity).joinToString("\n"))
            hint = "One word per line, e.g. Rogers"
            minLines = 3; maxLines = 10; gravity = android.view.Gravity.TOP
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            androidx.core.view.ViewCompat.setImportantForAutofill(this, View.IMPORTANT_FOR_AUTOFILL_NO)
        }
        val picked = Prefs.ignoredSsidPresets(this)
        val presets = Prefs.ISP_PRESETS.map { (region, words) ->
            region to com.google.android.material.checkbox.MaterialCheckBox(this).apply {
                text = "$region telecoms\n" + words.joinToString(", ")
                isChecked = region in picked
            }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Ignored network names")
            .setForm(android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(pad, 0, pad, 0)
                presets.forEach { addView(it.second) }
                addView(input)
            }, "WiFi networks whose name contains one of these words are never flagged.")
            .setPositiveButton("Save") { _, _ ->
                Prefs.setIgnoredSsidPresets(this, presets.filter { it.second.isChecked }.map { it.first }.toSet())
                Prefs.setIgnoredSsidWords(this, input.text.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct())
                updateIgnoredSsidsButton()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun updateIgnoredSsidsButton() {
        val n = Prefs.ignoredSsidAll(this).size
        binding.ignoredSsidsButton.text = if (n == 0) "Ignored network names" else "Ignored network names · $n"
    }

    private fun updateMusicButton() {
        val app = Prefs.carMusicApp(this)
        binding.carMusicButton.text = app?.let { "Music app: " + com.rfsentinel.app.receiver.CarMusic.label(this, it) } ?: "Choose music app"
        binding.carMusicButton.shownIf(binding.carMusicSwitch.isChecked)
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun updateCarDevicesText() {
        val chosen = Prefs.carDevices(this)
        val names = if (hasConnectPermission()) {
            val bonded = runCatching {
                (getSystemService(BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager)?.adapter?.bondedDevices
            }.getOrNull().orEmpty()
            chosen.map { a -> bonded.firstOrNull { it.address == a }?.let { runCatching { it.name }.getOrNull() } ?: a }
        } else chosen.toList()
        binding.carDevicesText.text = "Car: " + names.joinToString()
        binding.carDevicesText.shownIf(names.isNotEmpty())
    }

    /** Ignored trackers (long-press a tracker > Ignore this tracker) and a paused follow warning. */
    private fun updateTrackerIgnoreText() {
        val n = com.rfsentinel.app.data.TrackerMutes.count(this)
        val until = Prefs.trackerFollowPausedUntil(this)
        val paused = until > System.currentTimeMillis()
        val parts = buildList {
            if (n > 0) add("$n ignored tracker${if (n == 1) "" else "s"}")
            if (paused) add("follow warnings paused until " +
                java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(until)))
        }
        binding.trackerIgnoreText.text = parts.joinToString("; ")
        binding.trackerIgnoreText.shownIf(parts.isNotEmpty())
        binding.trackerIgnoreButton.shownIf(n > 0 || paused)
    }

    /** Known cameras silenced from the map (tap a camera > Ignore alerts). */
    private fun updateIgnoredCamerasText() {
        val n = com.rfsentinel.app.alpr.IgnoredCameras.count(this)
        binding.ignoredCamerasText.text = "$n camera${if (n == 1) "" else "s"} with alerts turned off · faded on the map"
        binding.ignoredCamerasText.shownIf(n > 0)
        binding.ignoredCamerasButton.shownIf(n > 0)
    }

    private fun presetSwitches() = mapOf(
        "global" to binding.presetGlobal, "canada" to binding.presetCanada, "us" to binding.presetUs,
        "france" to binding.presetFrance, "uk" to binding.presetUk, "portugal" to binding.presetPortugal,
        "germany" to binding.presetGermany, "spain" to binding.presetSpain, "italy" to binding.presetItaly,
        "netherlands" to binding.presetNetherlands,
        "sweden" to binding.presetSweden, "bulgaria" to binding.presetBulgaria
    )

    /** ESP32 boards on USB (OUI-Spy / GhostESP / Marauder) and an OUI-SPY board over Bluetooth. */
    /** Speed, voice and a test button for spoken alerts; changes apply right away. */
    private fun setupVoiceControls() {
        val voice = com.rfsentinel.app.util.Voice
        val rates = mapOf(R.id.voiceRateSlow to 0.8f, R.id.voiceRateNormal to 1.0f, R.id.voiceRateFast to 1.25f)
        val current = Prefs.voiceRate(this)
        binding.voiceRateGroup.check(rates.minByOrNull { kotlin.math.abs(it.value - current) }!!.key)
        binding.voiceRateGroup.setOnCheckedChangeListener { _, id -> rates[id]?.let { Prefs.setVoiceRate(this, it) } }
        // Louder than the phone's volume alone allows: music in the car often drowns the voice.
        fun boostLabel(db: Int) = "Voice loudness: " + if (db == 0) "normal" else "+$db dB"
        binding.voiceBoostSlider.value = Prefs.voiceBoostDb(this).toFloat()
        binding.voiceBoostLabel.text = boostLabel(Prefs.voiceBoostDb(this))
        binding.voiceBoostSlider.setLabelFormatter { if (it == 0f) "normal" else "+${it.toInt()} dB" }
        binding.voiceBoostSlider.addOnChangeListener { _, v, fromUser ->
            binding.voiceBoostLabel.text = boostLabel(v.toInt())
            if (fromUser) Prefs.setVoiceBoostDb(this, v.toInt())
        }
        binding.voiceBoostSlider.addOnSliderTouchListener(object : com.google.android.material.slider.Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: com.google.android.material.slider.Slider) {}
            override fun onStopTrackingTouch(slider: com.google.android.material.slider.Slider) {
                com.rfsentinel.app.util.AlertPlayer.testVoice(this@SettingsActivity, binding.shortVoiceSwitch.isChecked)
            }
        })
        binding.voicePauseMusicSwitch.bindLive(Prefs.voicePausesMusic(this)) { Prefs.setVoicePausesMusic(this, it) }
        // Tests what is on screen (Settings save when you leave), so the short switch counts right away.
        binding.voiceTestButton.setOnClickListener {
            com.rfsentinel.app.util.AlertPlayer.testVoice(this, binding.shortVoiceSwitch.isChecked)
        }

        fun label(v: android.speech.tts.Voice, i: Int) =
            "${v.locale.getDisplayCountry(java.util.Locale.ENGLISH).ifEmpty { "English" }} · voice ${i + 1}" +
                (if (v.isNetworkConnectionRequired) " · online" else "") +
                (if (v.quality >= android.speech.tts.Voice.QUALITY_HIGH) " · high quality" else "")
        fun showVoice() {
            val list = voice.voices
            val chosen = Prefs.voiceName(this)?.let { n -> list.indexOfFirst { it.name == n } }?.takeIf { it >= 0 }
            binding.voiceText.text = when {
                list.isEmpty() -> "Uses the phone's speech engine (Google's when installed), in English."
                chosen != null -> "Voice: ${label(list[chosen], chosen)}"
                else -> "Voice: automatic (${label(list[0], 0)})"
            }
        }
        voice.warmUp(this) { runOnUiThread { if (!isDestroyed) showVoice() } }
        showVoice()
        binding.voicePickButton.setOnClickListener {
            val list = voice.voices
            if (list.isEmpty()) {
                Toast.makeText(this, "The speech engine is still starting: try again in a moment", Toast.LENGTH_SHORT).show()
                voice.warmUp(this); return@setOnClickListener
            }
            val names = listOf("Automatic (best English voice)") + list.mapIndexed { i, v -> label(v, i) }
            val sel = Prefs.voiceName(this)?.let { n -> list.indexOfFirst { it.name == n } + 1 } ?: 0
            MaterialAlertDialogBuilder(this)
                .setTitle("Voice for spoken alerts")
                .setSingleChoiceItems(names.toTypedArray(), sel) { _, which ->
                    // Each pick is spoken right away so you can compare.
                    Prefs.setVoiceName(this, if (which == 0) null else list[which - 1].name)
                    voice.voiceChanged(this)
                    com.rfsentinel.app.util.AlertPlayer.testVoice(this, binding.shortVoiceSwitch.isChecked)
                    showVoice()
                }
                .setPositiveButton("Done", null)
                .setNeutralButton("Speech engine settings") { _, _ ->
                    runCatching { startActivity(android.content.Intent("com.android.settings.TTS_SETTINGS")) }
                }
                .show()
        }
    }

    /** Each hardware log's status now, for its export (no broker name or IP address). */
    private fun hwStatus(log: com.rfsentinel.app.util.HwLog): String = com.rfsentinel.app.util.HwLogs.status(log)

    /** [log]'s export: plugged-in USB devices too for the hardware on USB. */
    private fun hwReport(log: com.rfsentinel.app.util.HwLog): String = com.rfsentinel.app.util.HwLogs.report(this, log)

    /** External hardware › Export a hardware log: pick one; each piece of hardware has its own log. */
    private fun pickHardwareLog() {
        val logs = com.rfsentinel.app.util.HwLogs.all
        val names = logs.map { if (it.isEmpty(this)) "${it.title} · empty" else it.title }.toTypedArray()
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Export a hardware log")
            .setItems(names) { _, i ->
                val log = logs[i]
                shareLog(log.file.removeSuffix(".log"), "RF Sentinel ${log.title} log") { hwReport(log) }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** External hardware › Export all hardware logs: every log in one file, the ones with something in them. */
    private fun exportAllHardwareLogs() = shareLog("hardware", "RF Sentinel hardware logs") {
        val logs = com.rfsentinel.app.util.HwLogs.all
        val used = logs.filterNot { it.isEmpty(this) }
        val sb = StringBuilder("RF Sentinel - all hardware logs\n")
        sb.append("Empty: ${logs.filter { it.isEmpty(this) }.joinToString { it.title }.ifEmpty { "none" }}\n")
        for (log in used) sb.append("\n").append("=".repeat(60)).append("\n").append(hwReport(log))
        sb.toString()
    }

    /** Writes [text] to a .txt file and offers to send it (email, messages, Drive...): for testers without adb. */
    private fun shareLog(name: String, subject: String, text: () -> String) {
        lifecycleScope.launch {
            val uri = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val file = java.io.File(com.rfsentinel.app.util.Exporter.exportsDir(this@SettingsActivity), "rfsentinel-$name-log-${com.rfsentinel.app.util.Exporter.stamp()}.txt")
                    file.writeText(text())
                    androidx.core.content.FileProvider.getUriForFile(this@SettingsActivity, "$packageName.fileprovider", file)
                }.getOrNull()
            }
            if (uri == null) { Toast.makeText(this@SettingsActivity, "Couldn't create the log file", Toast.LENGTH_SHORT).show(); return@launch }
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra(Intent.EXTRA_SUBJECT, subject)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Export log"))
        }
    }

    /** Starts or stops the .pcap recording of what the USB WiFi adapter / V2X board hears; stopping offers to share it. */
    private fun togglePcap() {
        val rec = com.rfsentinel.app.usb.PcapRecorder
        if (rec.active) {
            rec.stop()
            updatePcap()
            sharePcap()
            return
        }
        if (!com.rfsentinel.app.service.ScanForegroundService.isRunning) {
            Toast.makeText(this, "Start scanning with the adapter or V2X board plugged in, then record", Toast.LENGTH_LONG).show()
            return
        }
        val dir = com.rfsentinel.app.util.Exporter.exportsDir(this)
        // Only the newest recording is kept: they get big.
        dir.listFiles { f -> f.name.endsWith(".pcap") }?.forEach { it.delete() }
        val file = java.io.File(dir, "rfsentinel-${com.rfsentinel.app.util.Exporter.stamp()}.pcap")
        if (!rec.start(file)) { Toast.makeText(this, "Couldn't create the recording file", Toast.LENGTH_SHORT).show(); return }
        Toast.makeText(this, "Recording: frames are saved as they're heard; it stops when scanning does", Toast.LENGTH_LONG).show()
        updatePcap()
    }

    private fun sharePcap() {
        val file = com.rfsentinel.app.usb.PcapRecorder.file?.takeIf { it.exists() && it.length() > 24 } ?: run {
            Toast.makeText(this, "Nothing was recorded (no frames heard)", Toast.LENGTH_SHORT).show(); return
        }
        val uri = runCatching { androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", file) }.getOrNull() ?: return
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/vnd.tcpdump.pcap")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, "RF Sentinel capture ${file.name}")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share .pcap recording"))
    }

    /** RTL-SDR radio › Record P25 voice calls: the kept .wav files, to send. */
    private fun shareRawSdr() {
        val files = com.rfsentinel.app.sdr.P25Record.rawFiles(this)
        if (files.isEmpty()) { Toast.makeText(this, "Nothing captured yet: turn on Log everything the RTL-SDR hears", Toast.LENGTH_LONG).show(); return }
        // The newest: hundreds at once are more than most apps take.
        val newest = files.take(20)
        com.rfsentinel.app.util.Exporter.shareFiles(this, newest + newest.map { com.rfsentinel.app.sdr.IqCapture.sidecar(it) }.filter { it.exists() }, "*/*",
            "RF Sentinel raw SDR captures (${newest.size})", "Share raw SDR captures")
    }

    private fun shareP25Recordings() {
        val files = com.rfsentinel.app.sdr.P25Record.files(this)
        if (files.isEmpty()) { Toast.makeText(this, "No P25 calls recorded yet", Toast.LENGTH_SHORT).show(); return }
        com.rfsentinel.app.util.Exporter.shareFiles(this, files, "audio/wav", "RF Sentinel P25 recordings (${files.size})", "Share P25 recordings")
    }

    /** The recording's size and frame count, refreshed every second while it runs. */
    private fun updatePcap() {
        if (isFinishing || isDestroyed) return
        val rec = com.rfsentinel.app.usb.PcapRecorder
        val file = rec.file?.takeIf { it.exists() }
        val mb = String.format(java.util.Locale.US, "%.1f MB", rec.bytes / 1_048_576.0)
        binding.pcapText.text = when {
            rec.active -> "● Recording · ${rec.frames} frames · $mb"
            file != null -> "Last recording: ${rec.frames} frames · $mb" + (rec.stoppedBecause?.let { " · stopped: $it" } ?: "")
            else -> "Record what the USB WiFi adapter or V2X board hears, for Wireshark"
        }
        binding.pcapButton.text = if (rec.active) "Stop and share" else "Record frames"
        binding.pcapShareButton.shownIf(!rec.active && file != null)
        binding.pcapText.removeCallbacks(pcapTicker)
        if (rec.active) binding.pcapText.postDelayed(pcapTicker, 1_000)
    }
    private val pcapTicker = Runnable { updatePcap() }

    private fun updateLinkStatus() {
        val link = com.rfsentinel.app.link.LinkStore
        val n = link.members(this).size
        binding.linkStatusText.text = when {
            !link.hasGroup(this) -> "Not linked to other phones"
            !link.enabled(this) -> "Bluetooth sharing off"
            else -> com.rfsentinel.app.link.PhoneLink.status.ifBlank {
                "$n Sentinel${if (n == 1) "" else "s"} in the group · links while scanning"
            }
        }
    }

    /** External hardware: the drop-downs picking which adapter each driver uses ([com.rfsentinel.app.usb.UsbPick]). */
    private val usbPickRows = ArrayList<View>()

    /** Rebuilt on every return to Settings, so they list what's plugged in now. */
    private fun updateUsbPickers() {
        usbPickRows.forEach { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        usbPickRows.clear()
        val all = runCatching { getSystemService(android.hardware.usb.UsbManager::class.java)?.deviceList?.values?.toList() }
            .getOrNull().orEmpty()
        fun add(kind: UsbPick.Kind, under: View, label: String, about: String) {
            val saved = Prefs.usbPick(this, kind.key)
            val ids = mutableListOf<String?>(null)
            val names = mutableListOf("Auto")
            UsbPick.candidates(kind, all).distinctBy { UsbPick.id(it) }.forEach { ids += UsbPick.id(it); names += UsbPick.label(it) }
            if (saved != null && saved !in ids) { ids += saved; names += "${Prefs.usbPickName(this, kind.key) ?: saved} · unplugged" }
            val row = choiceRow(label, names, ids.indexOf(saved)) { i ->
                if (ids[i] == Prefs.usbPick(this, kind.key)) return@choiceRow
                Prefs.setUsbPick(this, kind.key, ids[i], names[i].removeSuffix(" · unplugged"))
                if (kind == UsbPick.Kind.BT) com.rfsentinel.app.usb.UsbBluetooth.pickChanged(this)
            }
            val parent = under.parent as android.view.ViewGroup
            val at = parent.indexOfChild(under) + 1
            parent.addView(row, at)
            info(row, "$about Only one runs at a time. Two of the same model can't be told apart: the first one found is used.", label)
            usbPickRows += parent.getChildAt(at)
        }
        add(UsbPick.Kind.WIFI, binding.usbWifiText, "WiFi adapter", "Auto uses every supported USB WiFi adapter that is plugged in, " +
            "at the same time: they share the channels between them, so two adapters come back to each channel twice as often, four four " +
            "times. Several adapters need a powered USB hub. Pick one to use only that model. A new pick starts the next time scanning starts.")
        add(UsbPick.Kind.BT, binding.usbBtText, "Bluetooth adapter", "Which USB Bluetooth adapter to use when more than one is " +
            "plugged in. A combo WiFi + Bluetooth adapter (like the ALFA AWUS036AXML) only has the small antenna inside its " +
            "case for Bluetooth, so Auto takes a Bluetooth-only dongle first. A new pick takes over right away while scanning.")
        add(UsbPick.Kind.SDR, binding.sdrStatusText, "SDR", "Which RTL-SDR or HackRF to use when more than one is plugged in. " +
            "Auto takes the first one found. A new pick starts the next time scanning starts.")
    }

    private fun updateEspStatus() {
        val s = com.rfsentinel.app.esp.EspBoards.status
        binding.espStatusText.text = s.ifBlank { "ESP32 board on USB: not connected" }
        binding.usbWifiText.text = com.rfsentinel.app.usb.UsbWifi.status.ifBlank { "USB WiFi adapter: not connected" }
        binding.usbBtText.text = com.rfsentinel.app.usb.UsbBluetooth.status.ifBlank {
            if (Prefs.usbBluetooth(this)) "USB Bluetooth adapter: not connected" else "USB Bluetooth adapter: off"
        }
        binding.sdrStatusText.text = com.rfsentinel.app.sdr.SdrRadio.status.ifBlank { "RTL-SDR / HackRF: not connected" }
        val spies = Prefs.ouiSpyBoards(this)
        binding.ouiSpyText.text = if (spies.isEmpty()) "OUI-SPY over Bluetooth: not paired"
        else com.rfsentinel.app.esp.OuiSpyBle.statuses.joinToString("\n\n").ifBlank { spies.joinToString("\n") { "OUI-SPY $it: connects while scanning" } }
        binding.ouiSpyButton.text = if (spies.isEmpty()) "Pair OUI-SPY board" else "Add, change or forget OUI-SPY boards"
        val radios = Prefs.boards(this)
        binding.meshRadioText.text = if (radios.isEmpty()) "Mesh radio over Bluetooth: not paired"
        else radios.withIndex().joinToString("\n\n") { (i, b) ->
            val relay = com.rfsentinel.app.esp.SentinelBoard.of(b.address)
            (if (radios.size == 1) com.rfsentinel.app.esp.MeshBle.status.ifBlank { "Mesh radio: connects while scanning" }
            else b.name.ifEmpty { "Board ${i + 1}" } + ": " + com.rfsentinel.app.ui.BoardPicker.words(b)) +
                relay?.status?.takeIf { it.isNotEmpty() }?.let { "\n$it" }.orEmpty() +
                relay?.aloneState?.takeIf { it.isNotEmpty() && Prefs.boardAlone(this) }?.let { "\nOn its own, before this link: $it" }.orEmpty() +
                relay?.netState?.takeIf { it.isNotEmpty() && com.rfsentinel.app.link.LinkStore.boardNetOn(this) }?.let { "\nOver your WiFi: $it" }.orEmpty()
        }
        binding.meshRadioButton.text = if (radios.isEmpty()) "Pair mesh radio" else "Add or remove boards"
        boardRelayButton?.let { b ->
            val usb = com.rfsentinel.app.esp.SentinelBoard.links.any { it.address == null }
            (b.parent as? View ?: b).visibility = if (radios.any { it.firmware != null } || usb) View.VISIBLE else View.GONE
            val on = listOfNotNull("WiFi".takeIf { Prefs.boardRelayWifi(this) }, "Bluetooth".takeIf { Prefs.boardRelayBle(this) })
            b.text = "Board relay: " + on.joinToString(", ").ifEmpty { "off" }
        }
        boardWifiButton?.let { b ->
            b.visibility = if (radios.isNotEmpty() && com.rfsentinel.app.link.LinkStore.boardNetCapable(this)) View.VISIBLE else View.GONE
            b.text = "Board sends over your WiFi: " + if (com.rfsentinel.app.link.LinkStore.boardNetOn(this)) "on" else "off"
        }
        val detector = Prefs.radarDetector(this)
        v1Text?.text = if (detector == null) "Radar detector: not paired"
        else com.rfsentinel.app.esp.RadarDetector.status.ifBlank { "${Prefs.radarDetectorName(this) ?: Prefs.radarDetectorKind(this).label}: connects while scanning" }
        v1Button?.text = if (detector == null) "Pair radar detector" else "Change or forget detector"
        scannerText?.text = com.rfsentinel.app.sdr.Uniden.status.ifBlank { "Not connected. Plug it in while scanning and, if it asks, choose serial mode on its screen." }
        refreshLinks()
    }

    private var scannerText: TextView? = null
    private var boardRelayButton: android.widget.Button? = null
    private var boardWifiButton: android.widget.Button? = null
    private var onlineButton: View? = null

    /**
     * What a mesh radio running RFS-32 firmware relays; shown once the paired radio answered with the firmware.
     * Built here, not in the XML: the Settings binding is at Java's parameter limit.
     */
    private fun setupBoardRelay() {
        val box = binding.meshRadioButton.parent as android.view.ViewGroup
        val wrap = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        val button = com.google.android.material.button.MaterialButton(this, null, android.R.attr.borderlessButtonStyle)
        box.addView(button, box.indexOfChild(binding.meshRadioButton) + 1, android.widget.LinearLayout.LayoutParams(wrap, wrap))
        boardRelayButton = button
        info(button, "A mesh radio flashed with RFS-32 firmware stays a normal Meshtastic node and also passes on the WiFi " +
            "and Bluetooth it hears, like a USB adapter would. An ESP32-C5 relay board does only that, on 2.4 and 5 GHz. " +
            "Either connects over Bluetooth or a USB cable, listens only while RF Sentinel is connected to it and keeps nothing. " +
            "Changes apply at once, no reflashing.\n\nKeep watching without the phone (RFS-32 Mesh): when the phone leaves, the " +
            "board keeps listening, checks what it hears against your watchlist (addresses, names, networks asked for; your own " +
            "entries first), skips everything you trust (whitelist, trusted networks, whitelist rules on addresses or names) " +
            "and sends matches to your Sentinel Link group over LoRa, then the strongest other devices it hears in the room " +
            "left. New devices go first, then a short \"still here\" for the others, as fast as the channel's quiet time and your " +
            "region's rules allow: with RFS-32 0.4.0 on LongFast, 80 devices take about 1 to 2 minutes to show up, longer on a busy " +
            "mesh. MediumFast or ShortFast is several times faster with less range, but every node must use the same preset, and " +
            "nodes on LongFast no longer hear yours. Over Bluetooth or USB it's live. Needs a Sentinel Link group. The board then " +
            "keeps the group key and the watch list on its flash, adds the RFSentinel channel if missing, and uses more battery.\n\n" +
            "Vehicle radio, 5.9 GHz (ESP32-C5 relay, experimental): the board listens to car-to-car radio 2 seconds out of every 8 " +
            "for emergency vehicles that broadcast. It has one radio, so it hears less WiFi meanwhile, and Bluetooth may suffer too. " +
            "Needs WiFi on in the same list.")
        button.setOnClickListener { chooseBoardRelay() }
        val wifi = com.google.android.material.button.MaterialButton(this, null, android.R.attr.borderlessButtonStyle)
        wifi.setOnClickListener {
            startActivity(Intent(this, com.rfsentinel.app.ui.SentinelLinkActivity::class.java).putExtra(com.rfsentinel.app.ui.SentinelLinkActivity.EXTRA_BOARD_WIFI, true))
        }
        box.addView(wifi, box.indexOfChild(button.parent as? View ?: button).coerceAtLeast(0) + 1, android.widget.LinearLayout.LayoutParams(wrap, wrap))
        boardWifiButton = wifi
        updateEspStatus()
    }

    private fun chooseBoardRelay() {
        val alone = Prefs.boardAloneCapable(this)
        val v2x = Prefs.boardV2xCapable(this)
        val labels = arrayOf("WiFi networks and devices", "Bluetooth devices", "Devices connected to WiFi networks") +
            (if (alone) arrayOf("Keep watching without the phone") else emptyArray()) +
            (if (v2x) arrayOf("Vehicle radio, 5.9 GHz · experimental") else emptyArray())
        val checked = booleanArrayOf(Prefs.boardRelayWifi(this), Prefs.boardRelayBle(this), Prefs.boardRelayClients(this)) +
            (if (alone) booleanArrayOf(Prefs.boardAlone(this)) else BooleanArray(0)) +
            (if (v2x) booleanArrayOf(Prefs.boardRelayV2x(this)) else BooleanArray(0))
        MaterialAlertDialogBuilder(this)
            .setTitle("What the board relays")
            .setMultiChoiceItems(labels, checked) { _, i, on -> checked[i] = on }
            .setPositiveButton("Apply") { _, _ ->
                Prefs.setBoardRelayWifi(this, checked[0]); Prefs.setBoardRelayBle(this, checked[1]); Prefs.setBoardRelayClients(this, checked[2])
                if (v2x) Prefs.setBoardRelayV2x(this, checked.last())
                if (alone) {
                    // A board stopped from a phone stays stopped until told, whatever setup it gets.
                    if (checked[3] && !Prefs.boardAlone(this)) com.rfsentinel.app.esp.SentinelBoard.control(com.rfsentinel.app.link.BoardControl.WATCH)
                    Prefs.setBoardAlone(this, checked[3])
                    if (checked[3] && com.rfsentinel.app.link.LinkStore.groupKey(this) == null)
                        Toast.makeText(this, "Watching without the phone starts once you link up a Sentinel (Sentinel Link)", Toast.LENGTH_LONG).show()
                }
                com.rfsentinel.app.esp.SentinelBoard.applyRelay()
                updateEspStatus()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private var v1Text: TextView? = null
    private var v1Button: android.widget.Button? = null

    private val v1ConnectPermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) pairRadarDetector() }

    /** The radar detector row, under the mesh radio. Built here, not in the XML: the Settings binding is at Java's parameter limit. */
    private fun setupRadarDetector() {
        val box = binding.meshRadioButton.parent as android.view.ViewGroup
        val wrap = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        val text = TextView(this, null, 0, R.style.SettingsLabel).apply {
            setPadding(paddingLeft, (6 * resources.displayMetrics.density).toInt(), paddingRight, paddingBottom)
        }
        val button = com.google.android.material.button.MaterialButton(this, null, android.R.attr.borderlessButtonStyle)
        box.addView(text, box.indexOfChild(binding.meshRadioButton) + 1)
        box.addView(button, box.indexOfChild(text) + 1, android.widget.LinearLayout.LayoutParams(wrap, wrap))
        v1Text = text; v1Button = button
        info(button, "Shows your radar detector's alerts on RF Sentinel's banner, list and car screens while scanning, with the band, " +
            "frequency and direction when it tells them. It only reads: no detector setting is changed.\n\n" +
            "Valentine One: through a V1connection LE, or a Gen2's own Bluetooth.\n" +
            "Uniden R4, R4w, R8, R8w and R9w, and Radenso DS1: open Bluetooth pairing in the detector's menu, then pair here.\n" +
            "Cobra iRadar, the older models: pair it in Android's Bluetooth settings first, then here.\n\n" +
            "Escort, newer Cobra and AntiLaser Priority only talk to their own apps, so they can't be read.\n\n" +
            "Detectors talk to one app at a time: close the maker's app first. All but the Valentine One are experimental and not " +
            "tried on a real detector yet.")
        button.setOnClickListener { pairRadarDetector() }
        updateEspStatus()
    }

    /** Picks the radar detector whose alerts RF Sentinel shows. */
    private fun pairRadarDetector() {
        val radar = com.rfsentinel.app.esp.RadarDetector
        if (!com.rfsentinel.app.esp.OuiSpyBle.canConnect(this)) {
            v1ConnectPermission.launch(android.Manifest.permission.BLUETOOTH_CONNECT); return
        }
        val looking = MaterialAlertDialogBuilder(this)
            .setTitle("Looking for a radar detector…")
            .setMessage("Turn it on and close its own app.\n\nUniden or Radenso: open Bluetooth pairing in the detector's menu now.\n\n" +
                "Cobra iRadar: pair it in Android's Bluetooth settings first.")
            .setNegativeButton("Cancel", null)
            .show()
        radar.find(this) { found ->
            if (!looking.isShowing || isFinishing || isDestroyed) return@find
            looking.dismiss()
            val labels = found.map { "${radar.label(it.kind, it.name)}, " + (it.rssi?.let { r -> "$r dBm" } ?: "paired with this phone") }.toMutableList()
            if (Prefs.radarDetector(this) != null) labels += "Forget the paired detector"
            if (labels.isEmpty()) {
                MaterialAlertDialogBuilder(this)
                    .setTitle("No radar detector found")
                    .setMessage("Check that it's on and that its own app isn't connected to it.\n\nUniden or Radenso: Bluetooth pairing must be open in " +
                        "its menu.\n\nEscort and newer Cobra detectors only work with their own apps.")
                    .setPositiveButton("Try again") { _, _ -> pairRadarDetector() }
                    .setNegativeButton("OK", null)
                    .show()
                return@find
            }
            MaterialAlertDialogBuilder(this)
                .setTitle("Which detector?")
                .setItems(labels.toTypedArray()) { _, i ->
                    val f = found.getOrNull(i)
                    if (f != null && radar.needsPairing(f)) bondRadarDetector(f) else saveRadarDetector(f)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    /** Null forgets it. */
    private fun saveRadarDetector(f: com.rfsentinel.app.esp.RadarDetector.Found?) {
        val radar = com.rfsentinel.app.esp.RadarDetector
        Prefs.setRadarDetector(this, f?.device?.address, f?.kind, f?.let { radar.label(it.kind, it.name) })
        if (f == null) radar.stop()
        updateEspStatus()
        if (com.rfsentinel.app.service.ScanForegroundService.isRunning) com.rfsentinel.app.service.ScanForegroundService.start(this)
    }

    /** Uniden and Radenso: Android pairs with it first, while its pairing menu is open. */
    private fun bondRadarDetector(f: com.rfsentinel.app.esp.RadarDetector.Found) {
        val radar = com.rfsentinel.app.esp.RadarDetector
        val name = radar.label(f.kind, f.name)
        val wait = MaterialAlertDialogBuilder(this)
            .setTitle("Pairing with $name…")
            .setMessage("Accept it if Android asks.")
            .setCancelable(false)
            .show()
        radar.pair(f) { ok ->
            if (ok) saveRadarDetector(f)
            if (isFinishing || isDestroyed) return@pair
            wait.dismiss()
            if (!ok) MaterialAlertDialogBuilder(this)
                .setTitle("$name didn't pair")
                .setMessage("Open Bluetooth pairing in the detector's menu, then try again.\n\nIf it was paired before, remove it in Android's " +
                    "Bluetooth settings and in the detector's menu first.")
                .setPositiveButton("Try again") { _, _ -> pairRadarDetector() }
                .setNegativeButton("OK", null)
                .show()
        }
    }

    private val meshConnectPermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) pairMeshRadio() }

    /** Picks the RFS-32 boards and the Meshtastic or MeshCore radios to use. */
    private fun pairMeshRadio() {
        if (!com.rfsentinel.app.esp.OuiSpyBle.canConnect(this)) {
            meshConnectPermission.launch(android.Manifest.permission.BLUETOOTH_CONNECT); return
        }
        com.rfsentinel.app.ui.BoardPicker.show(this) {
            updateEspStatus()
            com.rfsentinel.app.service.ScanForegroundService.refreshLink(this)
        }
    }

    private val ouiSpyConnectPermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        // Forgetting needs no Bluetooth permission: still offer it.
        if (granted) pairOuiSpy() else if (Prefs.ouiSpyBoards(this).isNotEmpty()) showOuiSpyBoards(emptyList())
    }

    /**
     * Picks the OUI-SPY boards among those nearby: a few seconds' search for the OUI-SPY service (scanning
     * needn't be running), plus any board the scan already heard by name ("OUI-SPY-xxxx").
     */
    private fun pairOuiSpy() {
        if (!com.rfsentinel.app.esp.OuiSpyBle.canConnect(this)) {
            ouiSpyConnectPermission.launch(android.Manifest.permission.BLUETOOTH_CONNECT); return
        }
        val looking = MaterialAlertDialogBuilder(this)
            .setTitle("Looking for OUI-SPY boards…")
            .setMessage("Keep the board powered and close by.")
            .setNegativeButton("Cancel", null)
            // An offline board is never found: let it be forgotten without waiting for the search.
            .apply { if (Prefs.ouiSpyBoards(this@SettingsActivity).isNotEmpty()) setNeutralButton(forgetOuiSpyLabel()) { _, _ -> forgetOuiSpy() } }
            .show()
        com.rfsentinel.app.esp.OuiSpyBle.find(this) { found ->
            if (!looking.isShowing || isFinishing || isDestroyed) return@find
            looking.dismiss()
            showOuiSpyBoards(found)
        }
    }

    /** Settings > OUI-SPY engines: which of the board's detection engines run (applied to a running scan right away). */
    private fun chooseOuiSpyEngines() {
        val all = com.rfsentinel.app.esp.OuiSpyBleProtocol.ENGINE_NAMES
        val ids = all.keys.toList()
        val on = Prefs.ouiSpyEngines(this)
        val checked = BooleanArray(ids.size) { ids[it] in on }
        MaterialAlertDialogBuilder(this)
            .setTitle("OUI-SPY engines")
            .setMultiChoiceItems(all.values.toTypedArray(), checked) { _, i, v -> checked[i] = v }
            .setPositiveButton("Save") { _, _ ->
                Prefs.setOuiSpyEngines(this, ids.filterIndexed { i, _ -> checked[i] })
                if (com.rfsentinel.app.service.ScanForegroundService.isRunning) com.rfsentinel.app.service.ScanForegroundService.start(this)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private class Board(val mac: String, val name: String, val rssi: Int)

    private fun showOuiSpyBoards(found: List<com.rfsentinel.app.esp.OuiSpyBle.Found>) {
        val heard = com.rfsentinel.app.service.DeviceRegistry.snapshot()
            .filter { it.name?.startsWith(com.rfsentinel.app.esp.OuiSpyBleProtocol.NAME_PREFIX) == true }
            .map { Board(it.mac.uppercase(), it.name!!, it.rssi) }
        val current = Prefs.ouiSpyBoards(this).map { it.uppercase() }
        val near = (found.map { Board(it.address.uppercase(), it.name ?: "OUI-SPY board", it.rssi) } + heard).distinctBy { it.mac }
        // The ones in use first, heard or not: a connected board doesn't advertise.
        val boards = current.map { a -> near.firstOrNull { it.mac == a } ?: Board(a, "OUI-SPY board", com.rfsentinel.app.esp.OuiSpyBle.NOT_HEARD) } +
            near.filter { it.mac !in current }.sortedByDescending { it.rssi }
        val labels = boards.map { "${it.name}  (${it.mac}, " + (if (it.rssi == com.rfsentinel.app.esp.OuiSpyBle.NOT_HEARD) "paired" else "${it.rssi} dBm") + ")" }
        if (labels.isEmpty()) {
            MaterialAlertDialogBuilder(this)
                .setTitle("No OUI-SPY board found")
                .setMessage("Check that:\n\n" +
                    "• the board has power and runs OUI SPY for the app (the OUI SPY Recon app's firmware) or OUI-APEX (your board's (node) line)\n" +
                    "• it was just switched on: newer firmware lets a new phone pair only in its first 2 minutes. Power it off and on, then search again\n" +
                    "• the OUI-SPY app isn't connected to it: a board connected to a phone stops advertising. " +
                    "Force stop that app in Android's app settings, then unplug the board for a few seconds\n" +
                    "• if it's paired in Android's Bluetooth settings but won't connect, tap Forget there, then power the board off and on\n" +
                    "• Bluetooth is on and RF Sentinel may use Nearby devices")
                .setPositiveButton("Try again") { _, _ -> pairOuiSpy() }
                .setNegativeButton("OK", null)
                .show()
            return
        }
        val max = com.rfsentinel.app.esp.OuiSpyBle.MAX
        // The only board around, none chosen yet: that's the one.
        val ticked = BooleanArray(boards.size) { boards[it].mac in current || (current.isEmpty() && boards.size == 1) }
        MaterialAlertDialogBuilder(this)
            .setTitle("Which OUI-SPY boards?")
            .setMultiChoiceItems(labels.toTypedArray(), ticked) { d, i, on ->
                ticked[i] = on
                if (ticked.count { it } > max) {
                    ticked[i] = false
                    (d as androidx.appcompat.app.AlertDialog).listView.setItemChecked(i, false)
                    Toast.makeText(this, "$max at most: your headset, watch and car need the phone's Bluetooth too", Toast.LENGTH_LONG).show()
                }
            }
            .setPositiveButton("Save") { _, _ ->
                val chosen = boards.filterIndexed { i, _ -> ticked[i] }.map { it.mac }
                Prefs.setOuiSpyBoards(this, chosen)
                if ((chosen - current.toSet()).isNotEmpty())
                    Toast.makeText(this, "Saved: RF Sentinel connects to ${if (chosen.size == 1) "it" else "them"} while scanning", Toast.LENGTH_LONG).show()
                ouiSpyChanged()
            }
            .setNegativeButton("Cancel", null)
            .apply { if (current.isNotEmpty()) setNeutralButton(forgetOuiSpyLabel()) { _, _ -> forgetOuiSpy() } }
            .show()
    }

    private fun forgetOuiSpyLabel() = if (Prefs.ouiSpyBoards(this).size > 1) "Forget every board" else FORGET_OUI_SPY

    private fun forgetOuiSpy() {
        com.rfsentinel.app.esp.OuiSpyBle.forget(this)
        ouiSpyChanged()
    }

    private fun ouiSpyChanged() {
        updateEspStatus()
        // Apply to a running scan right away.
        if (com.rfsentinel.app.service.ScanForegroundService.isRunning) {
            com.rfsentinel.app.service.ScanForegroundService.start(this)
        }
    }

    /** A foldable settings section: its header, its content and what the ⓘ button explains. */
    private class Section(val key: String, val header: android.widget.TextView, val body: View, val info: String)

    /** A group of settings on a page: its header row (title and ⓘ) and its controls. */
    private class Block(val key: String, val title: String, val info: String?, val row: View, val name: TextView, val body: android.view.ViewGroup)

    /** A page of Settings: the pages it leads to first, then its own [blocks]. [state] says in a few words how it's set. */
    private class Page(
        val key: String, val title: String, val icon: Int, val blocks: List<String> = emptyList(),
        val pages: List<String> = emptyList(), val state: () -> String
    )

    private val blocks = LinkedHashMap<String, Block>()
    private val pages = LinkedHashMap<String, Page>()
    /** The pages gone through to get here: Back goes up it, each at the height it was left. */
    private val trail = ArrayList<String>()
    private val leftAt = HashMap<String, Int>()
    /** The rows leading to the current page's pages. */
    private lateinit var links: android.widget.LinearLayout
    private lateinit var nothingFound: TextView
    /** Folds inside a page: each one opens while searching (true) and goes back to its fold (false). */
    private val radioFolds = mutableListOf<(Boolean) -> Unit>()

    private fun sections() = listOf(
        Section("general", binding.headerGeneral, binding.sectionGeneral,
            "Setup wizard: walks through the permissions and main choices again.\n\n" +
                "Update check: asks GitHub at most every 6 hours and only speaks up when a new version is out.\n\n" +
                "Check for updates: asks GitHub for a newer version now. \"Install now\" downloads it and installs it over this " +
                "one (Android asks you once to allow RF Sentinel to install apps, then shows its own Update card). History and " +
                "settings are kept, and scanning stops while it installs."),
        Section("appearance", binding.headerAppearance, binding.sectionAppearance,
            "Banner image: shown above the animated header in the styled themes (Night Drive, Paper...); " +
                "in DedSec and fsociety it replaces the poster. The image is copied privately into the app."),
        Section("detect", binding.headerDetect, binding.sectionDetect,
            "Each type of equipment can be turned on or off. Network / home cameras are off by default (many false alarms).\n\n" +
                "GPS / satellite checks cover every system the phone hears: GPS, GLONASS, Galileo, BeiDou, QZSS and NavIC.\n\n" +
                "Two-way radio needs an RTL-SDR dongle or a HackRF on USB.\n\n" +
                "Police aircraft and Waze reports are online sources, off by default. Aircraft: every minute, a position " +
                "rounded to about 1 km goes to the community ADS-B feeds adsb.fi / adsb.lol; matched against a list of " +
                "about 1,400 US and Canadian law-enforcement aircraft, plus unlisted aircraft circling low overhead. Only a strong match " +
                "within the alert distance alerts; the rest are listed and logged. With an RTL-SDR " +
                "set up as an ADS-B receiver, aircraft are also heard directly, and the online feeds can be turned off. " +
                "Waze: crowd reports (police, and any other kind you tick), at your own risk. Either through your own OpenWeb Ninja key " +
                "(Waze never sees you), or Waze direct: no key, free, but an anonymous Waze account on this phone sends Waze (Google) your " +
                "IP address and a position rounded to a 1 km grid.\n" +
                "• Alert range: how close a report must be to alert. Map range: how far the map shows them.\n" +
                "• Check every: how often Waze is asked. Slower when parked, faster on fast roads (direct), if you leave that on. " +
                "OpenWeb Ninja bills every check.\n" +
                "• Only alert for reports ahead: while you drive, only reports on your road ahead of you alert (checked against " +
                "the map's roads, from OpenFreeMap); the others stay on the list but stay quiet.\n" +
                "• Call out again: speaks at 1 km, 500 m and 200 m as a report gets closer (voice alerts on, or in the car).\n" +
                "• Each kind of report has its own level: sound and voice, notification only, or silent (list and map only).\n" +
                "• Pull the list down, or use the menu, to check right now. Waze status shows what is sent, and when.\n\n" +
                "Mobile printers: Zebra and Brother RuggedJet / PocketJet printers, the e-ticket printers in patrol cars, " +
                "but also used by couriers, parking officers and field technicians. Until you set it, it follows Public safety.\n\n" +
                "Card skimmers: the Bluetooth modules built into gas-pump and ATM skimmers (HC-05 / HC-06 style names). " +
                "Hacking tools (off by default): Flipper Zero, Pwnagotchi, WiFi Pineapple, deauthers, evil twin WiFi " +
                "networks (one network name, two makers, one open) and Bluetooth pairing-pop-up spam floods.\n\n" +
                "Watchlist presets are lists of vendor MAC prefixes:\n" +
                "• Global: Axon, Flock, Zepcam, WatchGuard, Digital Ally, ShotSpotter, traffic cameras...\n" +
                "• Canada: Axon, Cyberkar, Getac, Genetec, Motorola, ticket printers...\n" +
                "• United States\n" +
                "• France: Motorola VB400 body cams (Police nationale, Gendarmerie), Zepcam, Axon, TETRAPOL radios, Idemia. " +
                "• United Kingdom: Motorola VB400 / VB300 and Axon body cams, Sepura and Motorola Airwave radios, " +
                "Jenoptik SPECS / VECTOR ANPR and speed cameras.\n" +
                "• Portugal: Motorola SIRESP radios of PSP, GNR and INEM; PSP / GNR body cams are still being bought.\n" +
                "• Germany: Motorola VB400 body cams of several state police forces, Motorola and Sepura BOS digital radios.\n" +
                "• Spain: Axon body cams of the Policia Nacional, Teltronic TETRA radios.\n" +
                "• Italy: Leonardo / Selex TETRA radios of the Polizia di Stato, Selea and Elsag plate readers.\n" +
                "• Netherlands: Zepcam body cams.\n" +
                "• Sweden: Axon body cams of the Swedish police, Sepura and Airbus Rakel radios.\n" +
                "• Bulgaria: Motorola V500 body cams of the National Police Service, Motorola, Hytera and Airbus TETRA radios.\n" +
                "French drone electronic IDs are decoded in every region. With a European preset on (and not United States), " +
                "Flock detection is off: Flock isn't used there."),
        Section("scanning", binding.headerScanning, binding.sectionScanning,
            "Bluetooth intensity: Battery saver misses short broadcasts.\n\n" +
                "WiFi interval: Android allows about one WiFi scan per 30 s unless \"Wi-Fi scan throttling\" " +
                "is turned off in Developer options; then down to 5 s works, at some battery cost.\n\n" +
                "Background scanning: lets the scan keep running with the screen off.\n\n" +
                "Remove from the list: how long an ordinary device stays in the list and radar once it stops being heard (default 30 s Bluetooth, 60 s WiFi). Flagged and following devices follow these too; favourite devices stay 3 minutes. " +
                "Hide trusted devices: whitelisted devices are left out of the list and radar (they stay in the history). " +
                "All can go down to 5 s (WiFi only when \"Wi-Fi scan throttling\" is off in Developer options). " +
                "External hardware: devices heard only by an ESP32 board or a USB WiFi adapter. " +
                "Other Sentinels: devices sent over the Meshtastic mesh or the internet relay (default 16 min, until they're sent again)."),
        Section("autostart", binding.headerAutoStart, binding.sectionAutoStart,
            "When the phone starts: begins scanning after a reboot.\n\n" +
                "In the car: starts scanning when the phone connects to your car's Bluetooth and stops when you leave. " +
                "Android Auto also starts it when RF Sentinel opens on the car screen.\n\n" +
                "Record a trace in the car: records a GPS trace from the moment the phone connects to your car until you leave, " +
                "then saves it with your other traces."),
        Section("follow", binding.headerFollow, binding.sectionFollow,
            "Warns when a tracker or flagged device keeps moving with you for at least the time and distance set here.\n\n" +
                "Your own tag: long-press it in the list > Ignore this tracker."),
        Section("cameras", binding.headerCameras, binding.sectionCameras,
            "Plate-reader and speed / red-light camera positions come from OpenStreetMap.\n\n" +
                "Download automatically: fetches the cameras of the map area you look at (the Overpass server sees that area, like map tiles).\n\n" +
                "Download around me: saves the cameras within the radius for offline use. Larger areas take longer and use more data.\n\n" +
                "US & Canada: every plate reader in DeFlock's hourly OpenStreetMap snapshot " +
                "(cdn.deflock.me sees only the download, not your position); refreshes weekly on Wi-Fi.\n\n" +
                "Average-speed sections: from the camera where one starts, RF Sentinel measures your average and warns while it's " +
                "over the limit; at the end it says the average.\n\n" +
                "ExCam file: import a camera database from another app or source.\n\n" +
                "To silence one camera: tap it on the map > Ignore alerts.\n\n" +
                "CCTV cameras: ordinary surveillance cameras volunteers mapped in OpenStreetMap (street, shop, building cameras). " +
                "Everything within the download radius around you is fetched in the background; they show from city zoom, with a " +
                "shaded area where their direction is mapped when you zoom in close. Most are wired, so the scan can't detect them. " +
                "Public ones by default; private outdoor and indoor ones on request. The same layer shows gunshot detectors (G) and " +
                "police stations (P). Map only, no alerts.\n\n" +
                "Delete downloaded cameras: removes the saved plate, speed, red-light and CCTV cameras (they download again as you use the map)."),
        Section("cell", binding.headerCell, binding.sectionCell,
            "Tower change alerts are frequent while driving; most useful when parked.\n\n" +
                "Turning off \"Allow 2G\" (Android 12+) is the strongest protection against fake towers: " +
                "2G has no network authentication, which is what IMSI catchers exploit.\n\n" +
                "Android 15+ (e.g. Pixel 8+) can itself warn you when a network asks for your SIM's identity or turns " +
                "encryption off: Security & privacy > More security & privacy > Cellular security > Network notifications.\n\n" +
                "Tower database: your cell is checked against beaconDB's public map of real towers (beaconDB.net). Only your " +
                "cell's ID is sent, once a day per cell, never your position. Crowd-sourced: provided as is, may be incomplete or wrong."),
        Section("alerts", binding.headerAlerts, binding.sectionAlerts,
            "Threshold: \"Weak\" alerts on every match (more false alarms); \"Strong only\" on near-certain ones.\n\n" +
                "Vibration: 1 pulse weak, 2 probable, 3 strong.\n\n" +
                "Radar-detector beeps (off by default): after a device alert, ticks like a Geiger counter while that device " +
                "is being heard: a tick every few seconds when it's faint and far away, a fast rattle when it's close. " +
                "Silent as soon as it's no longer heard, and after 2 minutes.\n\n" +
                "Radar-detector sound (off by default): radar-detector alert sounds instead of the plain beeps - " +
                "by strength (effect 1 strong, 2 probable, 3 weak, 4 following) or always the effect you pick - then " +
                "the short voice says what it is (\"Body cam\"); the proximity beeps use a pulse of the same effect. " +
                "\"GPS connected\" when the GPS locks (can be turned off); optional start beep (power-on sweep) when a scan starts, off by default.\n\n" +
                "Intro sound (off by default): plays when a scan starts.\n\n" +
                "Re-alert: how long before the same device can alert again."),
        Section("voice", binding.headerVoice, binding.sectionVoice,
            "Speaks each alert, for example while driving. Short alerts say just the type " +
                "(\"Body cam\", \"Police car\", \"Speed camera, 50\").\n\n" +
                "Voice loudness: makes the voice louder than the volume alone allows (up to +15 dB, without distorting), " +
                "for when music drowns it out - in the car too. Release the slider to hear it.\n\n" +
                "Pause music while an alert is spoken: music stops for the alert and carries on after it, " +
                "instead of only getting quieter."),
        Section("overlay", binding.headerOverlay, binding.sectionOverlay,
            "Shown over other apps (Waze, Maps...) while scanning. Needs Android's \"Display over other apps\" permission.\n\n" +
                "Bubble: each new alert shows what was detected in a small card beside it for a few seconds.\n\n" +
                "Mini map: the devices around you, like the app's map. Drag to move, pinch to zoom, " +
                "corner handle to resize, tap to open the full map."),
        Section("map", binding.headerMap, binding.sectionMap,
            "What the map shows.\n\n" +
                "Plate, speed and red-light cameras: from OpenStreetMap (Known cameras has the downloads, warnings and CCTV).\n\n" +
                "Cell towers: placed where your phone heard each one strongest - an estimate, not the tower's real position.\n\n" +
                "The map button turns the map: north up, then with your direction of travel, then the 3D driving view - like " +
                "a car navigation app, your arrow low on the screen, closer in town and further ahead at speed.\n\n" +
                "3D view angle: how far the driving view leans back; 0° is straight down. On fast roads it leans up to 10° further, to 60° at most on OpenFreeMap and 85° on Mapbox.\n\n" +
                "Speedometer: your speed (from the GPS) in the bottom left corner of the live map, and next to it the posted speed " +
                "limit as a road sign: a red ring, or a \"SPEED LIMIT\" plate where distances are in miles. Your speed turns red " +
                "above the limit. While you are guided the limits along the route come with it (one more question to the route server " +
                "for the stretch ahead, nothing about where else you go). Not navigating, the limit needs the extra switch: it asks the route " +
                "server which road you are on about every 12 seconds while you drive, so that server learns where you drive - it " +
                "is off until you turn it on. Limits are OpenStreetMap's: where none is mapped there is no sign.\n\n" +
                "The full screen map has a button that hides the toolbar, the system bars and the bottom bar (the speedometer, " +
                "alert cards and, while guiding, the turn banner stay).\n\n" +
                "Position marker: your position on the map as an arrow or a car seen from above - sedan, hatchback, wagon, SUV, pickup, " +
                "sports car, racer, convertible, mini, van, truck, taxi or motorcycle - in 16 colours, from small to very large. " +
                "It turns with your direction of travel.\n\n" +
                "Recenter: while you drive, the map goes back to following you ten seconds after you last touched it (like Google Maps); " +
                "parked it stays where you put it. The speedometer's card turns red while you are over the posted limit.\n\n" +
                "Default zoom: how close the map follows you. The 3D driving view pulls back from it as you speed up; the " +
                "north-up and heading-up views sit half a level wider. 17 is close to Waze.\n\n" +
                "Map provider: OpenFreeMap (OpenStreetMap data, free, no account) or Mapbox (Mapbox's own map: 3D buildings, " +
                "day and night light). Mapbox loads its map from Mapbox's servers, which see the area you look at, like any " +
                "online map; its usage statistics are switched off. The floating mini map always uses OpenFreeMap."),
        Section("radar", binding.headerRadar, binding.sectionRadar,
            "The radar on the main screen: closer to the centre = stronger signal.\n\n" +
                "Top of the radar: the way you face (it turns with the phone, from the compass, set right by the GPS while you " +
                "drive) or north.\n\n" +
                "Dots without a direction: a phone can't tell which way a signal comes from, so most dots sit at a made-up " +
                "angle. They can stay put on screen, or turn with north like the dots whose direction is known.\n\n" +
                "Directions on the radar: alerts that broadcast their position or were pinpointed, and the device you " +
                "locate once a turn with the phone on your chest has found its side. An alert with a known side has a " +
                "line from you to it. Without the line, only how close it is counts, not its side.\n\n" +
                "Shapes: Bluetooth and WiFi are dots, blue and teal, radio is a diamond, a camera a square with a cone the way it faces."),
        Section("navigation", binding.headerNav, binding.sectionNav,
            "Turn-by-turn directions: the search button on the map finds a place (or long-press the map), shows up to three " +
                "routes with the time each takes, and guides you with a banner, lane arrows and spoken directions.\n\n" +
                "Spoken directions play through the navigation voice (music dips under them, as in Maps) and follow the voice " +
                "speed and loudness chosen under Alerts. They are separate from the alert mute and snooze.\n\n" +
                "Network use: routes come from Valhalla on the OpenStreetMap Germany server and places from Photon (komoot), and OpenStreetMap's Nominatim too for a search you submit. They " +
                "see what you search for, where you start, stop and finish, and your IP address - never what you scan. Nothing is " +
                "asked until you search, long-press the map or start a route; search sends your position rounded to about 1 km.\n\n" +
                "Looking for petrol, charging, food and the like asks OpenStreetMap's Overpass servers (as the camera downloads do): " +
                "your position rounded to about 1 km, or the road ahead as points rounded to about 200 m.\n\n" +
                "Avoiding speed cameras and plate readers: the route server is asked for the route again with the road of each " +
                "camera on it left out (a few times), so it also sees those places on your route - nothing else about the cameras " +
                "or what you scan.\n\n" +
                "Not included: live traffic (the arrival time starts from the route's usual driving time and then follows how you really " +
                "drive), speed limits and offline routes.\n\n" +
                "Home, Work, starred and recent places are kept on this phone only."),
        Section("location", binding.headerLocation, binding.sectionLocation,
            "Traces: records your route while scanning. Recorded traces lists them, to view on the map.\n\n" +
                "Saving the GPS position with matches is privacy-sensitive: the log then shows where you were. It also lets the map remember where it last looked, so it can open there before the GPS answers.\n\n" +
                "Pinpoint flagged devices: while a flagged device is in range, the GPS reads your position every second and " +
                "its signal is measured at every spot you pass. Once you've passed it from more than one side (around the block), " +
                "the map puts it where it most likely is, with a circle it is very likely in. Driving one straight road can't tell " +
                "which side it's on: the circle then covers both. Works for devices that stay put; one that moves with you isn't " +
                "pinned. Kept in memory, not in the history. Uses more battery while a flagged device is around."),
        Section("hardware", binding.headerHardware, binding.sectionHardware,
            "Plug these in with an OTG cable while scanning:\n\n" +
                "• ESP32 boards with OUI-Spy, GhostESP or Marauder firmware (also through a Flipper Zero), FREE-WiLi 2.\n\n" +
                "• USB WiFi adapters in monitor mode: longer range, and they hear devices connected to networks. " +
                "RTL8811AU / 8821AU (ALFA AWUS036ACS), RTL8812BU / 8822BU, RTL8814AU (AWUS1900), MT7612U (AWUS036ACM), " +
                "MT7921AU (AWUS036AXML, WiFi 6E: 2.4, 5 and 6 GHz), RTL8187 (AWUS036H), RT3070 (AWUS036NH / NEH). " +
                "Experimental: RTL8812AU (AWUS036ACH), RTL8832AU / 8852AU, RT5370 / RT5372, MT7610U, AR9271 (AWUS036NHA), MT7925U (WiFi 7: 2.4, 5 and 6 GHz), RTL8188EU / FU, RTL8192EU, MT7601U. " +
                "An adapter that isn't listed is recognised by its chip once you allow USB access.\n\n" +
                "• USB Bluetooth adapters: a second Bluetooth scanner with more range. Most plain dongles work, and the Bluetooth part of " +
                "MT7921AU, RTL8821AU and RTL8822BU adapters.\n\n" +
                "• Meshtastic or MeshCore radios, on USB or over Bluetooth (experimental): the nodes they hear land on the map. " +
                "Read-only, nothing on the radio changes. This only lists nodes: to share with another phone, link both in Sentinel Link.\n\n" +
                "AWUS036ACS 5 GHz (experimental, off by default): the RTL8811AU / 8821AU also hops 5 GHz channels 36-48 and " +
                "149-165. Experimental: if it misbehaves, turn it off and send the USB WiFi adapter log. Applies when the adapter is plugged in.\n\n" +
                "Adapter light: the AWUS036ACS blinks with received traffic; switch it off to keep it dark (for example in a car at night). " +
                "Only adapters whose light the app can control have this option (the RTL8811AU / 8821AU); the others keep their own behaviour. " +
                "Applies at once.\n\n" +
                "• RTL-SDR dongle or HackRF: two-way radios transmitting nearby, aircraft, pagers and more, each with its switch under RTL-SDR radio. " +
                "The HackRF is only ever used to receive.\n\n" +
                "OUI-SPY over Bluetooth works with the OUI SPY Recon app's firmware (read only: RF Sentinel never changes its mode) and with OUI-APEX (the board's (node) line). Relay mode passes on every network and device it hears " +
                "so RF Sentinel's own lists check them (the board also sends standard Wi-Fi scan probes).\n\n" +
                "Nothing happens, or it keeps dropping out:\n" +
                "• Some phones have an OTG switch in Android's settings that turns itself off after a while.\n" +
                "• Power: use a powered hub or an OTG cable with power delivery, and plug the power in before the adapters.\n" +
                "• Wired Android Auto takes the phone's USB port: use it wirelessly.\n\n" +
                "Hardware not working? Export its log (each piece of hardware and Sentinel Link has its own), or all of them in " +
                "one file, and send it to the developer.\n\n" +
                "WiFi deauth attacks (with Hacking tools on): the USB WiFi adapter counts the frames that knock devices off a " +
                "network; a flood (a jammer, an ESP32 deauther, a Flipper WiFi board, a WiFi Pineapple) raises an alert. " +
                "Protected (802.11w) frames are ignored, and a normal network never sends enough.\n\n" +
                "Record frames (.pcap): saves every frame the USB WiFi adapter (or V2X board) hears to a file for Wireshark, " +
                "with each frame's channel and signal, until you stop it, scanning stops, or it reaches 200 MB. It holds " +
                "the addresses and names of everything nearby: share it with care. Only the newest recording is kept.\n\n" +
                "• V2X: an ESP32-C5 flashed with the V2X2MAP firmware (github.com/pit711/V2X2MAP) hears the 5.9 GHz " +
                "car-to-car radio (ITS-G5 in Europe). Emergency vehicles that broadcast it show on the list and map at their own GPS " +
                "position, with an alert when their light bar or siren is on, or when they warn that they're approaching. " +
                "Ordinary cars are counted, not listed. Where a traffic light also broadcasts its timing and its lanes, the map shows the " +
                "one ahead of you and how long it stays red or green. In North America it only hears the older DSRC radio, including traffic lights " +
                "giving way to emergency vehicles, not the newer C-V2X. " +
                "An ESP32-C5 with RFS-32 Relay can do it part of the time: turn it on in the board's relay choices. " +
                "Receiving V2X may fall under telecom or privacy law where you are."),
        Section("radio", binding.headerRadio, binding.sectionRadio,
            "An RTL-SDR dongle or a HackRF on USB notices two-way radios transmitting nearby from their signal strength. " +
                "Needs Two-way radio on (What to detect). P25, TETRA, pagers, aircraft and the other decoders have their own switches below; " +
                "encrypted calls are never decoded.\n\n" +
                "Sensitivity: how far above the noise a burst must be to count. Lower hears farther radios, and more false alarms.\n\n" +
                "Bands: the built-in North American public-safety bands, your own bands (one per line, \"380-400 TETRA\"), " +
                "ranges never to report (\"462-469 business band\"), and frequencies to watch (\"154.4300 County fire\"), " +
                "which are reported whenever they're active.\n\n" +
                "Hits show in the main list (Radio filter). Closer / moving away: called out when the signal changes by the set " +
                "amount - a rough guide only.\n\n" +
                "Cellular transmitters (LTE uplink, off by default): also watches the phone / modem side of the in-range LTE " +
                "bands (600 / 700 / 850 / 1700 MHz) for a transmitter close to you. Band 14 (FirstNet) has its own switch under Bands to sweep. Energy only, nothing decoded or identified. " +
                "Few things drive around with a mobile router always transmitting, so a cellular signal that travels with you - or " +
                "that lines up with a device flagged over Wi-Fi / Bluetooth - is a useful sign; a phone alone is not. It adds time to " +
                "each sweep while it's on.\n\n" +
                "Frequency names: import a CSV (RadioReference's export, CHIRP, or any file with a frequency and a name column), " +
                "then Watch this list to report its channels whenever they're active, " +
                "or let RadioReference name the FCC licences near you (US): needs your own RadioReference Premium login and a " +
                "RadioReference developer key; your position rounded to ~1 km is sent to RadioReference, at most once a day per area.\n\n" +
                "Changes apply from the next sweep while scanning."),
        Section("link", binding.headerLink, binding.sectionLink,
            "Link RF Sentinel phones near each other over Bluetooth: every linked phone shows the same devices on its list, " +
                "radar and map, whichever phone heard them first - including what each phone's ESP32 board, USB WiFi adapter " +
                "or RTL-SDR hears. Alerts sound on every phone and say which Sentinel heard the device.\n\n" +
                "Linking: tap \"Link up a Sentinel\" on one phone and \"Join a Sentinel\" on the other, then check that both " +
                "screens show the same 6 digits. Three or more phones: link each new one to any phone of the group.\n\n" +
                "Works while scanning, up to about 50-100 m between phones (Bluetooth range); a phone in reach of two others " +
                "passes on what it hears. Everything sent is encrypted for the phones of the group only. No internet, no account, " +
                "and no Android Bluetooth pairing."),
        Section("data", binding.headerData, binding.sectionData,
            "Everything stays on this phone. History older than the set number of days is deleted (0 keeps it forever).\n\n" +
                "Live export (off by default): while scanning, rewrites three files every 30 s in the folder you choose - " +
                "rfsentinel_live_matches.csv, rfsentinel_live_matches.kml and rfsentinel_live.geojson (devices on the map and " +
                "your position) - so another mapping app can show them close to live. Anything that can read that folder can read them.\n\n" +
                "Forget device history: new / returning status, detect counts and the cell towers remembered for the " +
                "fake-cell checks start over. Favorites, devices you named or noted, and your photos are kept.\n\n" +
                "Changes on this screen are saved automatically."),
        Section("more", binding.headerMore, binding.sectionMore,
            "Watchlist & rules: the vendor prefixes and rules that flag a device; add your own.\n\n" +
                "Whitelist: devices you trust, never flagged.\n\n" +
                "About & sources: version, licence, where the signatures come from, and the app's limits.\n\n" +
                "Crash log: if RF Sentinel ever closes unexpectedly, what went wrong is saved on this phone (never sent " +
                "automatically). Export it to send to the developer; the app also offers this the next time it opens.")
    )

    // ---- Pages ---------------------------------------------------------------------------

    /**
     * Sorts the settings, all built by now, into pages: a first page of 8 rows, each saying how it's set, and the
     * less common settings a level or a fold further. Every control stays the one built above; it only moves.
     */
    private fun setupPages() {
        val list = binding.root.getChildAt(0) as android.widget.LinearLayout
        val all = sections()
        list.removeAllViews()

        links = column()
        nothingFound = TextView(this).apply { textSize = 15f; setPadding(0, dp(24), 0, dp(24)); visibility = View.GONE }
        list.addView(links); list.addView(nothingFound)
        fun block(key: String, title: String, info: String?, body: android.view.ViewGroup) {
            val name = heading(title)
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(name, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
                if (info != null) addView(com.rfsentinel.app.ui.infoIcon(this@SettingsActivity, info) { title })
            }
            body.setPadding(0, 0, 0, dp(10))
            list.addView(row, android.widget.LinearLayout.LayoutParams(-1, -2))
            list.addView(body, android.widget.LinearLayout.LayoutParams(-1, -2))
            blocks[key] = Block(key, title, info, row, name, body)
        }
        all.forEach {
            block(it.key, if (it.key == "hardware") "Hardware help & logs" else it.header.text.toString(), it.info, it.body as android.view.ViewGroup)
        }

        // General's screen and privacy settings, next to the ones they belong with.
        val general = blocks.getValue("general").body
        val screen = column()
        val privacy = column()
        take(general, screen, binding.fullscreenSwitch)
        takeRange(general, screen, binding.screenLabel, null)
        take(general, privacy, binding.discreetSwitch, onlineButton)
        block("screen", "Screen & units", null, screen)
        block("privacy", "Privacy", null, privacy)

        // External hardware: a page per kind of device.
        val hw = blocks.getValue("hardware").body
        val wifi = column()
        val bt = column()
        val boards = column()
        val spy = column()
        val v1 = column()
        take(hw, wifi, binding.usbWifiText, binding.wifiBandLabel, binding.wifiBandGroup, binding.usbQuickClearSwitch)
        addDirectionSwitches(wifi)
        take(hw, wifi, binding.wifiRawLabel, binding.wifiRawGroup, mt7921FwSwitch, usbV2xSwitch, binding.rtl5gSwitch, binding.usbLightSwitch, binding.usbLogAllSwitch, binding.pcapText, binding.pcapButton)
        take(hw, bt, binding.usbBtText, binding.usbBtSwitch)
        take(hw, boards, binding.meshRadioText, binding.meshRadioButton, boardRelayButton, boardWifiButton, binding.boardFlashButton, binding.espStatusText)
        take(hw, spy, binding.ouiSpyText, binding.ouiSpyButton, binding.ouiSpyRelaySwitch, binding.ouiSpyEnginesButton, binding.ouiSpyPhoneBleSwitch)
        take(hw, v1, v1Text, v1Button)
        rowIn(hw, binding.sdrStatusText)?.let { hw.removeView(it); blocks.getValue("radio").body.addView(it, 0) }
        block(SECTION_USB_WIFI, "USB WiFi adapter", null, wifi)
        block(SECTION_USB_BT, "USB Bluetooth adapter", null, bt)
        block(SECTION_BOARDS, "ESP32 and mesh boards", null, boards)
        block(SECTION_OUISPY, "OUI-SPY board", null, spy)
        block(SECTION_V1, "Radar detector", null, v1)
        block(SECTION_WATCH, "Watch", null, column().apply {
            toggle("Show this scan on my watch", Prefs.watchApp(this@SettingsActivity),
                "For a Wear OS 3 watch paired with this phone. Install RFSentinel-wear from the release page on GitHub on the watch, start scanning here, then open RF Sentinel " +
                    "there: it shows what is flagged, vibrates on alerts and can snooze them. Discreet mode counts there too.\n\nIt goes straight over Bluetooth, " +
                    "encrypted, without a Google service. Experimental.") {
                Prefs.setWatchApp(this@SettingsActivity, it)
                if (it && ScanForegroundService.isRunning) com.rfsentinel.app.link.WatchLink.start(this@SettingsActivity) else com.rfsentinel.app.link.WatchLink.stop()
            }
        })
        block(SECTION_SCANNER, "Uniden scanner", "Shows what a Uniden scanner receives: the channel, service, talkgroup and radio, and alerts on it. " +
            "Plug it into the phone's USB while scanning and, if it asks, choose serial mode on its screen.\n\n" +
            "Works with the SDS100, SDS150, SDS200, BCD436HP and BCD536HP. The BCD325P2, BCD996P2, BC125AT, UBC125XLT and UBC126AT " +
            "don't say a channel's service: put a word like Police in its name to get alerts.\n\n" +
            "Tap the scanner's status on the main screen to see its screen and hold, skip or avoid a channel, or change the volume. " +
            "Avoid lasts until the scanner is turned off. These keys don't work on the models that don't say a service.\n\n" +
            "RF Sentinel changes nothing else on the scanner, except its location when you turn that on below. The scanner does the decoding, P25 Phase 2 too when yours can. " +
            "The sound stays on the scanner: USB doesn't carry it. A tester uses it with a BCD536HP over USB; the keys and the location aren't tested on a real scanner yet.", column().apply {
            addView(TextView(this@SettingsActivity, null, 0, R.style.SettingsLabel).also { scannerText = it })
            addView(infoRow(com.google.android.material.button.MaterialButton(this@SettingsActivity, null, android.R.attr.borderlessButtonStyle).apply {
                text = "Connect over WiFi"
                setOnClickListener { scannerWifi() }
            }, "For an SDS200 on your network, or a BCD536HP with its WiFi dongle. Connect the scanner to the same WiFi as this phone, or this phone " +
                "to the scanner's own. A scanner on the USB cable goes first.\n\nThe scanner has no password: anyone on that WiFi can control it, and " +
                "what it sends isn't encrypted. Use a WiFi you trust. Experimental.", "Connect over WiFi"))
            addView(infoRow(choiceRow("Alert on calls", com.rfsentinel.app.sdr.Uniden.Alerts.entries.map { it.label }, Prefs.scannerAlerts(this@SettingsActivity).ordinal) {
                Prefs.setScannerAlerts(this@SettingsActivity, it)
            }, "Which calls alert, by the service type the scanner has for the channel, else by the names of the channel, its department and its system. Every call is listed under " +
                "Radio either way. A busy channel alerts once in 5 minutes.\n\nScanners hear far: a call isn't a sign that someone is near you.", "Alert on calls"))
            toggle("Send my location to the scanner", Prefs.scannerPosition(this@SettingsActivity),
                "The scanner then scans the channels around you, as with its own GPS receiver: useful when it scans by location. Sent only to the " +
                    "scanner, over its cable or the WiFi, when you moved 2 km. It replaces the location set on the scanner and keeps its range.") { Prefs.setScannerPosition(this@SettingsActivity, it) }
        })
        updateEspStatus()

        // What few people change, folded at the end of its page.
        fold("wifi_advanced", "Advanced", wifi) { takeRange(wifi, it, binding.wifiRawLabel, null) }
        blocks.getValue("scanning").body.let { b ->
            fold("scan_advanced", "Advanced", b) {
                take(b, it, binding.blePassiveSwitch, binding.bleScreenOffAllSwitch, binding.intervalLabel, binding.intervalInput,
                    binding.wifiThrottleText, binding.wifiThrottleButton)
            }
        }
        blocks.getValue("alerts").body.let { b ->
            fold("alert_sounds", "Detector sounds and intro", b) { takeRange(b, it, binding.detectorSoundSwitch, binding.testIntroButton) }
        }
        binding.placeWatchOptions.let { b -> fold("place_timings", "Timings and distance", b) { takeRange(b, it, b.getChildAt(0), null) } }

        pages[HOME] = Page(HOME, "Settings", R.drawable.ic_settings,
            pages = listOf("detect", "alerts", "scanning", "map", "hardware", "look", "data", "help")) { "" }
        addPages()
        tick(list)
        onBackPressedDispatcher.addCallback(this, goBack)
    }

    private fun addPage(key: String, title: String, icon: Int, blocks: List<String> = listOf(key), pages: List<String> = emptyList(), state: () -> String) {
        this.pages[key] = Page(key, title, icon, blocks, pages, state)
    }

    /** The pages, each with what its row says about how it's set now. */
    private fun addPages() {
        fun some(vararg parts: Pair<String, Boolean>) = parts.filter { it.second }.map { it.first }
        fun device(status: String, paired: Boolean = false) = com.rfsentinel.app.ui.HardwareHelp.words(status.lineSequence().first())
            .ifBlank { if (paired) "Paired · connects while scanning" else "Not connected" }

        addPage("detect", "What to detect", R.drawable.ic_set_visibility, pages = listOf("cameras", "follow", "cell")) {
            "${categorySwitches.values.count { it.isChecked }} of ${categorySwitches.size} kinds on"
        }
        addPage("cameras", "Known cameras", R.drawable.ic_set_camera) {
            some("plate readers" to binding.knownAlprSwitch.isChecked, "speed and red light" to binding.speedCameraSwitch.isChecked)
                .joinToString(", ").ifEmpty { null }?.let { "Warns before $it" } ?: "No warnings"
        }
        addPage("follow", "Trackers & followers", R.drawable.ic_set_people) {
            (if (binding.followSwitch.isChecked) "On" else "Off") + if (binding.placeWatchSwitch.isChecked) " · watching this place" else ""
        }
        addPage("cell", "Cell network", R.drawable.ic_car_tower) {
            if (binding.cellChangeSwitch.isChecked) "Alerts when the tower changes" else "No tower change alerts"
        }
        addPage("alerts", "Alerts & sound", R.drawable.ic_set_bell, pages = listOf("voice", "overlay")) {
            listOf("Every match", "Probable and up", "Strong only")[binding.thresholdGroup.checkedIndex.coerceIn(0, 2)] + " · " +
                some("sound" to binding.soundSwitch.isChecked, "voice" to binding.voiceSwitch.isChecked, "vibration" to binding.vibrateSwitch.isChecked)
                    .joinToString(", ").ifEmpty { "silent" }
        }
        addPage("voice", "Voice", R.drawable.ic_car_voice) {
            if (!binding.voiceSwitch.isChecked) "Off" else if (binding.shortVoiceSwitch.isChecked) "On · short" else "On"
        }
        addPage("overlay", "Over other apps", R.drawable.ic_set_overlay) {
            some("Threat bubble" to binding.bubbleSwitch.isChecked, "Mini map" to binding.floatingMapSwitch.isChecked).joinToString(", ").ifEmpty { "Off" }
        }
        addPage("scanning", "Scanning", R.drawable.ic_tile_scan, blocks = listOf("scanning", "autostart")) {
            some("Bluetooth" to binding.bleSwitch.isChecked, "WiFi" to binding.wifiSwitch.isChecked).joinToString(" and ").ifEmpty { "Phone scans off" } +
                some("with the phone" to binding.bootSwitch.isChecked, "in the car" to binding.carAutoSwitch.isChecked)
                    .joinToString(" and ").let { if (it.isEmpty()) "" else " · starts $it" }
        }
        addPage("map", "Map & driving", R.drawable.ic_map, pages = listOf("navigation", "radar")) {
            binding.mapProviderButton.text.toString().substringBefore("  ")
        }
        addPage("navigation", "Navigation", R.drawable.ic_nav_navigation) { if (Prefs.navVoice(this)) "Spoken directions" else "Silent directions" }
        addPage("radar", "Radar", R.drawable.ic_radar) { if (binding.radarTopGroup.checkedIndex == 1) "North at the top" else "Turns the way you face" }
        val devices = listOf(SECTION_USB_WIFI, SECTION_USB_BT, "radio", SECTION_BOARDS, SECTION_OUISPY, SECTION_V1, SECTION_SCANNER, SECTION_WATCH, "link")
        addPage("hardware", "Hardware", R.drawable.ic_car_usb, pages = devices) {
            devices.filter { connected(it) }.joinToString(", ") { pages.getValue(it).title }.ifEmpty { "Nothing connected" }
        }
        addPage(SECTION_USB_WIFI, "USB WiFi adapter", R.drawable.ic_car_usb) { device(com.rfsentinel.app.usb.UsbWifi.status) }
        addPage(SECTION_USB_BT, "USB Bluetooth adapter", R.drawable.ic_car_usb) {
            if (Prefs.usbBluetooth(this)) device(com.rfsentinel.app.usb.UsbBluetooth.status) else "Off"
        }
        addPage("radio", "RTL-SDR radio", R.drawable.ic_set_antenna) { device(com.rfsentinel.app.sdr.SdrRadio.status) }
        addPage(SECTION_BOARDS, "ESP32 and mesh boards", R.drawable.ic_set_antenna) {
            device(com.rfsentinel.app.esp.MeshBle.status.ifBlank { com.rfsentinel.app.esp.EspBoards.status }, Prefs.boards(this).isNotEmpty())
        }
        addPage(SECTION_OUISPY, "OUI-SPY board", R.drawable.ic_set_antenna) { device(com.rfsentinel.app.esp.OuiSpyBle.status, Prefs.ouiSpyBoards(this).isNotEmpty()) }
        addPage(SECTION_V1, "Radar detector", R.drawable.ic_car_warning) { device(com.rfsentinel.app.esp.RadarDetector.status, Prefs.radarDetector(this) != null) }
        addPage(SECTION_WATCH, "Watch", R.drawable.ic_set_antenna) { device(com.rfsentinel.app.link.WatchLink.status, Prefs.watchApp(this)) }
        addPage(SECTION_SCANNER, "Uniden scanner", R.drawable.ic_set_antenna) { device(com.rfsentinel.app.sdr.Uniden.status) }
        addPage("link", "Sentinel Link", R.drawable.ic_set_link) { binding.linkStatusText.text.toString().lineSequence().first() }
        addPage("look", "Look & screen", R.drawable.ic_set_palette, blocks = listOf("appearance", "screen")) {
            ThemeManager.current(this).let { t -> if (t == ThemeManager.AppTheme.CUSTOM) ThemeManager.custom(this)?.name ?: t.title else t.title }
        }
        addPage("data", "Data & privacy", R.drawable.ic_set_storage, blocks = listOf("privacy", "data", "location")) {
            (binding.retentionInput.text.toString().toIntOrNull() ?: 90).let { if (it <= 0) "History kept forever" else "History kept $it days" } +
                if (binding.discreetSwitch.isChecked) " · discreet" else ""
        }
        addPage("help", "Help & about", R.drawable.ic_set_info, blocks = listOf("general", "more")) { "Version ${com.rfsentinel.app.BuildConfig.VERSION_NAME}" }
    }

    /** Whether the hardware page [key] has something connected, paired or linked. */
    private fun connected(key: String) = when (key) {
        SECTION_USB_WIFI -> com.rfsentinel.app.usb.UsbWifi.status.isNotBlank()
        SECTION_USB_BT -> com.rfsentinel.app.usb.UsbBluetooth.status.isNotBlank()
        "radio" -> com.rfsentinel.app.sdr.SdrRadio.status.isNotBlank()
        SECTION_BOARDS -> Prefs.boards(this).isNotEmpty() || com.rfsentinel.app.esp.EspBoards.status.isNotBlank()
        SECTION_OUISPY -> Prefs.ouiSpyBoards(this).isNotEmpty()
        SECTION_V1 -> Prefs.radarDetector(this) != null
        SECTION_WATCH -> Prefs.watchApp(this)
        SECTION_SCANNER -> com.rfsentinel.app.sdr.Uniden.status.isNotBlank()
        "link" -> com.rfsentinel.app.link.LinkStore.hasGroup(this)
        else -> false
    }

    /** The scanner's address on the WiFi: found by itself, or typed. */
    private fun scannerWifi() {
        val say = TextView(this, null, 0, R.style.SettingsLabel).apply { text = "Its address is in the scanner's WiFi or network menu. Leave it empty to turn this off." }
        val address = android.widget.EditText(this).apply {
            id = View.generateViewId(); say.labelFor = id
            setText(Prefs.scannerAddress(this@SettingsActivity)); hint = "192.168.1.50"
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            androidx.core.view.ViewCompat.setImportantForAutofill(this, View.IMPORTANT_FOR_AUTOFILL_NO)
        }
        val find = com.google.android.material.button.MaterialButton(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "Find it on this WiFi"
            setOnClickListener {
                isEnabled = false; say.text = "Looking for a scanner…"
                lifecycleScope.launch {
                    val found = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.rfsentinel.app.sdr.UnidenWifi.find(applicationContext) }
                    isEnabled = true
                    found.firstOrNull()?.let { address.setText(it.address) }
                    say.text = if (found.isEmpty()) "No scanner answered. Check that it is on and on the same WiFi, or type its address."
                        else "Found: " + found.joinToString { listOf(it.model, it.name, it.address).filter(String::isNotEmpty).joinToString(" ") }
                }
            }
        }
        MaterialAlertDialogBuilder(this).setTitle("Connect over WiFi")
            .setForm(column().apply { setPadding(dp(24), dp(8), dp(24), 0); addView(say); addView(address); addView(find) })
            .setPositiveButton("Save") { _, _ ->
                Prefs.setScannerAddress(this, address.text.toString().trim().removePrefix("http://").substringBefore('/').substringBefore(':'))
                com.rfsentinel.app.esp.EspBoards.scannerChanged(this)
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun column() = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }

    private fun heading(title: String) = TextView(this, null, 0, R.style.SettingsHeader).apply {
        text = title
        setPadding(0, dp(14), 0, dp(10))
        androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
    }

    /** [v]'s whole row in [body]: itself, or the row it shares with its ⓘ. */
    private fun rowIn(body: View, v: View): View? = generateSequence(v) { it.parent as? View }.firstOrNull { it.parent === body }

    /** Moves the rows of [views] from [from] to the end of [to]. */
    private fun take(from: android.view.ViewGroup, to: android.view.ViewGroup, vararg views: View?) {
        views.mapNotNull { v -> v?.let { rowIn(from, it) } }.distinct().forEach { from.removeView(it); to.addView(it) }
    }

    /** Moves everything from [first]'s row to [last]'s (or the end). */
    private fun takeRange(from: android.view.ViewGroup, to: android.view.ViewGroup, first: View, last: View?) {
        val a = rowIn(from, first)?.let { from.indexOfChild(it) } ?: return
        val b = last?.let { rowIn(from, it) }?.let { from.indexOfChild(it) } ?: (from.childCount - 1)
        (a..b).map { from.getChildAt(it) }.forEach { from.removeView(it); to.addView(it) }
    }

    /** A remembered fold at the end of [body]; [fill] moves its settings in. A search opens it. */
    private fun fold(key: String, title: String, body: android.view.ViewGroup, fill: (android.view.ViewGroup) -> Unit) {
        val inner = column().also(fill)
        val head = TextView(this).apply {
            textSize = 14f; minHeight = dp(48); gravity = android.view.Gravity.CENTER_VERTICAL
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(com.rfsentinel.app.ui.ChipStyle.accent(context).first)
            setBackgroundResource(ripple())
        }
        val saved = getSharedPreferences("settings_sections", MODE_PRIVATE)
        var open = saved.getBoolean("fold_$key", false)
        fun show(searching: Boolean) {
            val shown = open || searching
            inner.shownIf(shown)
            head.text = (if (shown) "▾  " else "▸  ") + title
            head.contentDescription = "$title, ${if (shown) "expanded" else "collapsed"}"
        }
        head.setOnClickListener { open = !open; saved.edit().putBoolean("fold_$key", open).apply(); show(false) }
        show(false)
        radioFolds += { show(it) }
        body.addView(column().apply {
            tag = FOLD
            addView(head, android.widget.LinearLayout.LayoutParams(-1, -2))
            addView(inner, android.widget.LinearLayout.LayoutParams(-1, -2))
        }, android.widget.LinearLayout.LayoutParams(-1, -2))
    }

    private fun ripple() = android.util.TypedValue().also { theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true) }.resourceId

    /** A light tap under the finger as a switch turns (the phone's own touch feedback setting still decides). */
    private fun tick(v: View) {
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) tick(v.getChildAt(i))
        else if (v is SwitchMaterial && !v.hasOnClickListeners()) v.setOnClickListener {
            it.performHapticFeedback(
                if (android.os.Build.VERSION.SDK_INT < 34) android.view.HapticFeedbackConstants.CLOCK_TICK
                else if (v.isChecked) android.view.HapticFeedbackConstants.TOGGLE_ON else android.view.HapticFeedbackConstants.TOGGLE_OFF)
        }
    }

    private val current get() = pages.getValue(trail.last())

    /** The page holding a section asked for by another screen. */
    private fun pageOf(section: String?): String? =
        section?.let { s -> pages[s]?.key ?: pages.values.firstOrNull { s in it.blocks }?.key }

    /** Shows the trail's last page. [way]: 1 going in, -1 going back, 0 in place. */
    private fun showPage(way: Int = 0) {
        val p = current
        supportActionBar?.title = p.title
        blocks.values.forEach { b ->
            val here = b.key in p.blocks
            b.body.visibility = if (here) View.VISIBLE else View.GONE
            // A page with one group under its own name says that name once: its ⓘ goes in the bar.
            b.row.visibility = if (here && !alone(p, b)) View.VISIBLE else View.GONE
            b.name.text = b.title
            b.row.setOnClickListener(null); b.row.isClickable = false; b.row.background = null
        }
        nothingFound.visibility = View.GONE
        fillLinks()
        invalidateOptionsMenu()
        goBack.isEnabled = trail.size > 1
        if (way == 0) return
        searchInput.clearFocus()
        getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.hideSoftInputFromWindow(binding.root.windowToken, 0)
        val y = if (way < 0) leftAt[p.key] ?: 0 else 0
        binding.root.scrollTo(0, y)
        binding.root.post { if (!isDestroyed) binding.root.scrollTo(0, y) } // again once laid out
        // Follows the phone's animation setting (off: none).
        val list = binding.root.getChildAt(0)
        list.animate().cancel()
        list.translationX = way * dp(32).toFloat(); list.alpha = 0f
        list.animate().translationX(0f).alpha(1f).setDuration(180L).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
    }

    private fun alone(p: Page, b: Block) = p.pages.isEmpty() && p.blocks.first() == b.key && b.title == p.title

    private fun open(key: String) {
        if (searchInput.text.isNotEmpty()) searchInput.setText("")
        if (key == trail.last()) { binding.root.scrollTo(0, 0); return }
        leftAt[trail.last()] = binding.root.scrollY
        trail += key
        showPage(1)
    }

    /** Back: out of a search, then up a page, then out of Settings. */
    private val goBack = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (searchInput.text.isNotEmpty()) searchInput.setText("")
            else if (trail.size > 1) { trail.removeAt(trail.size - 1); showPage(-1) }
        }
    }

    /** What each row last said: one that changed since lights up for a moment. */
    private val lastState = HashMap<String, String>()

    /** The rows leading on from the current page, each with how it's set now. Hardware lists what's connected first. */
    private fun fillLinks() {
        links.removeAllViews()
        val p = current
        links.visibility = if (p.pages.isEmpty() || searchInput.text.isNotEmpty()) View.GONE else View.VISIBLE
        val (here, other) = if (p.key == "hardware") p.pages.partition { connected(it) } else p.pages to emptyList()
        if (p.key == "hardware" && here.isNotEmpty()) links.addView(heading("Yours"))
        here.forEach { links.addView(linkRow(pages.getValue(it))) }
        if (other.isNotEmpty()) links.addView(heading("Add hardware"))
        other.forEach { links.addView(linkRow(pages.getValue(it))) }
    }

    private fun linkRow(p: Page): View {
        val state = p.state()
        return android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPadding(0, dp(8), 0, dp(8))
            setBackgroundResource(ripple())
            addView(android.widget.ImageView(context).apply {
                setImageResource(p.icon)
                imageTintList = android.content.res.ColorStateList.valueOf(
                    com.google.android.material.color.MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorSecondary))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, android.widget.LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(16) })
            addView(column().apply {
                addView(TextView(context).apply { text = p.title; textSize = 16f })
                if (state.isNotEmpty()) addView(TextView(context).apply {
                    text = state; textSize = 13f; alpha = 0.75f; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
                })
            }, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
            addView(TextView(context).apply {
                text = "›"; textSize = 22f; alpha = 0.6f; setPadding(dp(12), 0, dp(4), 0)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
            contentDescription = if (state.isEmpty()) p.title else "${p.title}, $state"
            setOnClickListener { open(p.key) }
            if (lastState.put(p.key, state).let { it != null && it != state }) lightUp(this)
        }
    }

    /** A soft flash that fades: this is what you just changed. */
    private fun lightUp(row: View) {
        val glow = android.graphics.drawable.ColorDrawable(
            com.google.android.material.color.MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary)).apply { alpha = 0 }
        row.foreground = glow
        android.animation.ValueAnimator.ofInt(60, 0).apply {
            duration = 900
            addUpdateListener { glow.alpha = it.animatedValue as Int }
        }.start()
    }

    /** The rows follow what's plugged in while their page is open. */
    private fun refreshLinks() {
        if (trail.isEmpty() || searchInput.text.isNotEmpty()) return
        if (current.pages.any { pages.getValue(it).state() != lastState[it] }) fillLinks()
    }

    override fun onCreateOptionsMenu(menu: android.view.Menu): Boolean {
        if (trail.isEmpty() || searchInput.text.isNotEmpty()) return true
        val p = current
        val b = p.blocks.mapNotNull { blocks[it] }.firstOrNull { alone(p, it) } ?: return true
        val info = b.info ?: return true
        menu.add("About ${b.title}").setActionView(com.rfsentinel.app.ui.infoIcon(this, info) { b.title })
            .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
        return true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_OWN_SOUND, ownSoundFor.ordinal)
        outState.putStringArrayList(KEY_TRAIL, trail)
    }

    /** Fixed position › Use current position: the scan's fix, else the phone's last known one. */
    @android.annotation.SuppressLint("MissingPermission")
    private fun useCurrentPosition() {
        val lm = getSystemService(LOCATION_SERVICE) as android.location.LocationManager
        val l = com.rfsentinel.app.service.ScanForegroundService.lastFix?.takeIf { it.provider != com.rfsentinel.app.service.ScanForegroundService.FIXED_PROVIDER }
            ?: runCatching { lm.getProviders(true).mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time } }.getOrNull()
        if (l == null) { Toast.makeText(this, "No position yet. Type it in, or try again outside.", Toast.LENGTH_LONG).show(); return }
        fixedLatInput.setText("%.5f".format(java.util.Locale.US, l.latitude))
        fixedLonInput.setText("%.5f".format(java.util.Locale.US, l.longitude))
    }

    // Settings › Location › Fixed position: built here, not in the layout (its binding class is at Java's 255-parameter limit).
    private lateinit var fixedPosSwitch: SwitchMaterial
    private lateinit var fixedLatInput: android.widget.EditText
    private lateinit var fixedLonInput: android.widget.EditText

    /** The switch, then (while it's on) latitude and longitude side by side and Use current position, under Pinpoint alerts only. */
    private fun addFixedPosition() {
        val section = binding.sectionLocation
        val mp = android.widget.LinearLayout.LayoutParams.MATCH_PARENT; val wc = android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        fixedPosSwitch = SwitchMaterial(this).apply { text = "Fixed position"; isChecked = Prefs.fixedPositionOn(this@SettingsActivity) }
        val (lat, lon) = Prefs.fixedPositionText(this)
        fun field(label: String, value: String) = android.widget.EditText(this).apply {
            setText(value); if (android.os.Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
            contentDescription = label
        }
        fixedLatInput = field("Latitude", lat); fixedLonInput = field("Longitude", lon)
        fun column(label: String, input: View, end: Int) = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(TextView(this@SettingsActivity, null, 0, R.style.SettingsLabel).apply { text = label })
            addView(input, android.widget.LinearLayout.LayoutParams(mp, wc))
            layoutParams = android.widget.LinearLayout.LayoutParams(0, wc, 1f).apply { marginEnd = end }
        }
        val options = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(android.widget.LinearLayout(this@SettingsActivity).apply {
                addView(column("Latitude", fixedLatInput, (8 * resources.displayMetrics.density).toInt()))
                addView(column("Longitude", fixedLonInput, 0))
            }, android.widget.LinearLayout.LayoutParams(mp, wc))
            addView(com.google.android.material.button.MaterialButton(this@SettingsActivity, null, android.R.attr.borderlessButtonStyle).apply {
                text = "Use current position"; setOnClickListener { useCurrentPosition() }
            }, android.widget.LinearLayout.LayoutParams(wc, wc))
        }
        // Its row, whether or not an ⓘ wrapped it yet.
        var row: View = binding.pinpointAlertsSwitch
        while (row.parent !== section) row = row.parent as View
        val at = section.indexOfChild(row) + 1
        section.addView(fixedPosSwitch, at, android.widget.LinearLayout.LayoutParams(mp, wc))
        section.addView(options, at + 1, android.widget.LinearLayout.LayoutParams(mp, wc))
        options.shownIf(fixedPosSwitch.isChecked)
        fixedPosSwitch.onToggle { options.shownIf(it) }
    }

    // ---- ⓘ details beside a setting -----------------------------------------------------------

    /** What an ⓘ says (its tag), so the search finds a setting by its details too. */
    private class InfoText(val text: String)

    /** The ⓘ: tapping it shows [text] under [title] (the setting's own label when not given). */
    private fun infoIcon(text: String, title: () -> String): View =
        com.rfsentinel.app.ui.infoIcon(this, text, title).apply { tag = InfoText(text) }

    private fun labelOf(view: View) = ((view as? android.widget.TextView)?.text ?: "").toString().removePrefix("▾  ").substringBefore(":").trim()

    /** [view] with its ⓘ at the end of the row (for a view not yet added anywhere). */
    private fun infoRow(view: View, text: String, title: String? = null): View {
        val wrap = (view.layoutParams?.width ?: android.view.ViewGroup.LayoutParams.MATCH_PARENT) == android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        return android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(view, if (wrap) android.widget.LinearLayout.LayoutParams(-2, -2)
                else android.widget.LinearLayout.LayoutParams(0, -2, 1f))
            addView(infoIcon(text) { title ?: labelOf(view) })
            // A hidden setting takes its ⓘ with it.
            if (view.visibility == View.GONE) visibility = View.GONE
        }
    }

    /**
     * A What to detect row: the label with its ⓘ ([info]) right after the text, then the switch and its ▾ ([fold]).
     * A row with no ▾ keeps the slot empty, so every switch in the list lines up.
     */
    /** Under plate cameras: Flock on its own, and mapped cameras, which don't depend on the detected ones. */
    private fun addCameraControls(detected: SwitchMaterial) {
        flockSwitch = SwitchMaterial(this).apply {
            text = "Flock cameras"
            isChecked = Prefs.flockCameras(this@SettingsActivity)
            isEnabled = detected.isChecked
        }
        detected.onToggle { on -> flockSwitch?.isEnabled = on }
        binding.categoryContainer.addView(detectRow(flockSwitch!!, "Off: detected Flock cameras stop alerting. Other plate cameras still alert.").apply {
            setPadding((24 * resources.displayMetrics.density).toInt(), 0, 0, 0)
        })
        mappedCamerasSwitch = SwitchMaterial(this).apply {
            text = "Mapped cameras"
            isChecked = Prefs.mappedCameras(this@SettingsActivity)
            switchWas[this] = isChecked
        }
        binding.categoryContainer.addView(detectRow(mappedCamerasSwitch!!,
            "Alerts for cameras mapped in OpenStreetMap, whether or not detected cameras are on. Choose which kinds under Known cameras."))
    }

    private fun detectRow(sw: SwitchMaterial, info: String? = null, title: String? = null, fold: View? = null): View {
        val slot = fold ?: foldIcon().apply { visibility = View.INVISIBLE; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        if (info == null) return android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(sw, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
            addView(slot)
        }
        // The label leaves the switch so the ⓘ can sit right after its text; tapping the label still flips the switch.
        val name = sw.text.toString()
        val label = android.widget.TextView(this).apply {
            text = name
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, sw.textSize)
            setTextColor(sw.textColors)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnClickListener { sw.toggle() }
        }
        sw.text = null
        sw.contentDescription = name
        val icon = infoIcon(info) { title ?: name }
        return object : android.widget.LinearLayout(this) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                // A long label wraps before the ⓘ, switch and ▾, instead of pushing them off the row.
                val free = MeasureSpec.getSize(widthSpec) - paddingLeft - paddingRight
                var rest = 0
                for (v in listOf(icon, sw, slot)) { measureChild(v, widthSpec, heightSpec); rest += v.measuredWidth }
                label.maxWidth = (free - rest).coerceAtLeast(0)
                super.onMeasure(widthSpec, heightSpec)
            }
        }.apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(label)
            addView(icon)
            addView(View(this@SettingsActivity), android.widget.LinearLayout.LayoutParams(0, 0, 1f))
            addView(sw)
            addView(slot)
        }
    }

    /** The ▾ that opens a category's alert chips, styled like an ⓘ. */
    private fun foldIcon() = android.widget.TextView(this).apply {
        val dp = resources.displayMetrics.density
        text = "▾"; textSize = 18f; alpha = 0.7f
        gravity = android.view.Gravity.CENTER
        minWidth = (36 * dp).toInt()
        setPadding((6 * dp).toInt(), (8 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt())
        setBackgroundResource(android.util.TypedValue().also { theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, it, true) }.resourceId)
    }

    /**
     * Lock-on and the adapter with an antenna each way in [wifi], and with the alerts: ahead, behind or moving with you,
     * which works with the phone's own radios too. All live, also while scanning.
     */
    private fun addDirectionSwitches(wifi: LinearLayout) {
        wifi.toggle("Lock on to police signals", Prefs.usbLockOn(this), "When the USB WiFi adapter hears a network that looks like a police vehicle's, it stays on that " +
            "channel and reads it about nine times a second, with a quick look at the other channels every second or so. The card at the top says " +
            "LOCKED ON and whether the signal is getting closer, farther, or is past you.\n\nIt ends when the signal is gone for 8 seconds, when you are " +
            "past it, after 3 minutes, or with the card's \u2715. A network that has been on for days is a fixed one: it isn't followed.") { on ->
            Prefs.setUsbLockOn(this, on)
            com.rfsentinel.app.usb.LockOn.enabled = on
            if (!on) com.rfsentinel.app.usb.LockOn.release("switched off")
        }
        val frontRear = wifi.toggle("Antennas point front and rear", Prefs.usbFrontRear(this), "Only for an adapter whose two antennas point different ways: the " +
            "first one, path A, ahead and the second one, path B, to the rear. Their difference then says ahead or behind directly.\n\nLeave it off " +
            "for a normal adapter: it would give wrong answers.") { on ->
            Prefs.setUsbFrontRear(this, on)
            com.rfsentinel.app.detect.Direction.frontRear = on
            com.rfsentinel.app.detect.Direction.reset() // what is being followed starts over
        }
        frontRear.isEnabled = Prefs.hitDirection(this)
        val beeps = binding.radarBeepSwitch
        val box = blocks.getValue("alerts").body as? LinearLayout ?: return
        box.toggle("Ahead, behind or with you", Prefs.hitDirection(this), "While you drive, each police-type alert says whether it is ahead of you, behind you or moving " +
            "with you, and how sure that is out of 100: on the card at the top, in the list, on the radar and in the car. With voice alerts " +
            "on it is said out loud from 80.\n\nIt is worked out every second from how the signal changes along your GPS track, so it needs " +
            "precise location and a moving car; GPS is on while something is followed, and while you drive on a charger. Without a new signal your own movement goes on updating it, and its colour is paler.\n\n" +
            "Passing something shows within a few seconds. Moving with you takes up to a mile together to be sure of. A car that overtakes " +
            "you is the hard one: it can show on the wrong side for a moment.") { on ->
            Prefs.setHitDirection(this, on)
            com.rfsentinel.app.detect.Direction.enabled = on
            com.rfsentinel.app.detect.Direction.reset()
            frontRear.isEnabled = on
        }
        // Under the detector beeps, not at the end of the page.
        val row = box.getChildAt(box.childCount - 1)
        rowIn(box, beeps)?.let { box.removeView(row); box.addView(row, box.indexOfChild(it) + 1) }
    }

    /** Puts an ⓘ at the end of [view]'s row, where it already sits. */
    private fun info(view: View, text: String, title: String? = null) {
        val parent = view.parent as? android.view.ViewGroup ?: return
        val at = parent.indexOfChild(view)
        val lp = view.layoutParams
        parent.removeViewAt(at)
        parent.addView(infoRow(view, text, title), at, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            (lp as? android.view.ViewGroup.MarginLayoutParams)?.let { setMargins(it.leftMargin, it.topMargin, it.rightMargin, it.bottomMargin) }
        })
    }

    /**
     * The unit after a number field ("min", "s", "m", "days"), so the label doesn't have to say it. Given [widest], the
     * unit takes that one's width, so fields of a grid with different units line up.
     */
    private fun withUnit(field: android.widget.EditText, unit: String, widest: String = unit) {
        val parent = field.parent as? android.view.ViewGroup ?: return
        val at = parent.indexOfChild(field)
        val lp = field.layoutParams
        parent.removeViewAt(at)
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(field, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
            addView(android.widget.TextView(this@SettingsActivity).apply {
                text = unit; alpha = 0.75f
                val pad = (8 * resources.displayMetrics.density).toInt()
                setPadding(pad, 0, pad, 0)
                minWidth = kotlin.math.ceil(paint.measureText(widest)).toInt() + 2 * pad
            })
        }
        parent.addView(row, at, lp)
    }

    /** "Probable" with a small "recommended" after it. */
    private fun tagged(main: String, tag: String): CharSequence = android.text.SpannableStringBuilder(main).apply {
        append("   ")
        val start = length
        append(tag)
        setSpan(android.text.style.RelativeSizeSpan(0.8f), start, length, 0)
        setSpan(android.text.style.StyleSpan(android.graphics.Typeface.ITALIC), start, length, 0)
    }

    /** A long title split in the label and its details: "Drone (Remote ID / drone maker)", "Hacking tools: Flipper...". */
    private fun splitTitle(t: String): Pair<String, String?> {
        val p = t.indexOf(" (")
        if (p > 0 && t.endsWith(")")) return t.substring(0, p) to t.substring(p + 2, t.length - 1).replaceFirstChar { it.uppercase() }
        val c = t.indexOf(": ")
        if (c > 0) return t.substring(0, c) to t.substring(c + 2).replaceFirstChar { it.uppercase() }
        return t to null
    }

    /** The ⓘ of the settings laid out in the layout file, and the units beside their number fields. */
    private fun addDetails() {
        info(binding.autoUpdateSwitch, "When RF Sentinel opens, it asks GitHub whether a newer release is out. Off: nothing is sent until you tap Check for updates.")
        info(binding.prereleaseSwitch, "Update checks also offer prerelease builds: test versions published on GitHub before " +
            "a full release, with the newest features and more bugs. Off: only full releases are offered.")
        info(binding.discreetSwitch, "Hides what was detected on the lock screen and in notifications.")
        info(binding.fullscreenSwitch, "Hides the status bar and Android's navigation bar for more room. Swipe from the edge of the screen to see them for a moment.")
        info(binding.screenLabel, "Always on: the screen never turns off while RF Sentinel is open.\n\nOn while charging: stays on in the car or on a desk (recommended).\n\nNormal: turns off like any other app.")
        info(binding.rotationLabel, "Normal follows the phone's auto-rotate.\n\nAuto-rotate, upside down too: also turns upside down, which phones like the Pixel never do on their own.\n\nAlways upside down: the USB-C port at the top, for an antenna or adapter plugged in.")
        info(binding.listSizeLabel, "How much each row of the device list and History takes.\n\nRegular: every line, as before.\n\n" +
            "Compact: smaller text and spacing, about a third more rows.\n\nDense: two lines a row, the address and details " +
            "on one line, for the most rows.\n\nAlerts keep their colour and flash at every size.")
        info(binding.bannerLabel, "A picture across the header of the styled themes (a logo or artwork you own). Your custom themes have their own banner, set in the theme maker.")
        info(binding.hideTrustedSwitch, "Devices on your whitelist are left off the list and radar.")
        info(binding.wifiBandLabel, "The channels a USB WiFi adapter hops. Mostly 2.4 GHz spends about three quarters of the time on 2.4 GHz and still visits every 5 and 6 GHz channel once a round. 5 and 6 GHz only gives those channels more listening time (police in-car networks are usually on 5 GHz). Police channels first visits every channel too, and comes back to 5 GHz 149 to 165, where in-car networks often are, more than twice as often. Adapters that only do 2.4 GHz keep scanning 2.4 GHz.\n\nThe phone's own WiFi always shows every band. An adapter picks up a change when it next starts.")
        info(binding.wifiRawLabel, "MT7921AU adapters (ALFA AWUS036AXML, EDUP AX1672 and others) can also capture raw radio signals across 2.4 GHz, like an SDR: traffic-light priority emitters, wireless mics, video links and other gear that sends no WiFi or Bluetooth. Traffic-light priority radios are listed without an alert: buses use them as well as fire trucks.\n\nAuto: with a second USB WiFi adapter plugged in, one MT7921AU does only raw signals and the other scans WiFi. Alone, it mixes a raw sweep in every few seconds, between WiFi channels.\nMix: always share the adapter between WiFi and raw signals.\nRaw signals only: no WiFi channel hopping on that adapter.\nOff: WiFi only, with MediaTek's unmodified firmware.\n\nAR9271 adapters (ALFA AWUS036NHA, TP-Link TL-WN722N v1) do it too, less finely, with the chip's own spectrum scan: always mixed with the WiFi scan, unless Off is chosen. Not tried on a real adapter yet.\n\nExperimental, based on Mtk79ICAP (MIT). Levels are not calibrated. An adapter picks up a change when it next starts.")
        info(binding.scanModeLabel, "Maximum finds devices fastest and uses the most battery. Battery saver notices them later.")
        info(binding.intervalLabel, "How often WiFi is scanned. Android allows an app 4 scans in 2 minutes unless WiFi scan throttling is turned off in Developer options.")
        withUnit(binding.intervalInput, "s")
        info(binding.batteryButton, "Opens Android's battery settings: set RF Sentinel to Unrestricted so scanning keeps going with the screen off.")
        info(binding.carAutoSwitch, "Starts scanning when the phone connects to your car's Bluetooth or Android Auto, and stops as soon as you leave.")
        info(binding.carStopWaitSwitch, "When the car disconnects, the scan and its trace go on for a minute, and stop only if the car isn't back. Turn it on if wireless Android Auto drops now and then and ends your scan.")
        info(binding.carMessagesSwitch, "While the phone is on Android Auto, each alert shows on the car screen as a message " +
            "from RF Sentinel, with a notification sound from the car. Turn this off to keep the car screen clear: the alert " +
            "sound, the spoken alert and the app's own car screens still work, and nothing goes to the phone's notifications either.")
        info(binding.carRecordSwitch, "Records a GPS trace when the phone connects to your car's Bluetooth or Android Auto, and saves it when you leave. Starts scanning too if it isn't running. A trace you started yourself is never stopped.")
        info(binding.bleEaseSwitch, "While headphones, a car (wireless Android Auto included) or a speaker is connected over Bluetooth, the phone's scan drops from Maximum to Balanced and stops listening for long-range devices, so the music or Android Auto doesn't cut out. The phone hears about a quarter of the time meanwhile, so a passing device can be caught later. A USB Bluetooth adapter keeps listening in full. It goes back as soon as the audio disconnects.")
        info(binding.blePassiveSwitch, "Android normally reports a device only after three radio packets worked: the device's advert, the phone's request, the device's answer. Listen-only reports it from the advert alone, so faint and far devices show up that the ordinary scan misses, and the phone sends nothing while scanning.\n\nThe cost: the answer is where many devices put their name, so more rows stay unnamed. Needs Android 16 QPR2 or later.")
        info(binding.bleScreenOffAllSwitch, "With the screen off Android pauses the full Bluetooth scan, and RF Sentinel only hears the makers and services it listens for by name. On, it asks for every kind of advert instead, so the whole list keeps working with the screen off.\n\nUses more battery: the phone handles every advert while it would otherwise sleep.")
        info(binding.carMusicSwitch, "When the phone connects to your car's Bluetooth, starts the music app you choose and presses Play, even if the app isn't open. Android doesn't let an app open another app's screen in the background, so its screen stays closed.")
        info(binding.presetLabel, PRESETS_INFO)
        info(binding.thresholdLabel, "Weak: every match, more false alarms.\n\nProbable: recommended.\n\nStrong only: the fewest alerts.\n\n" +
            "Probable and Strong only don't alert on a vehicle router (Cradlepoint, Sierra Wireless) you hear day after day, " +
            "like one in a shop, unless something else backs it. Weak alerts on all of them.")
        binding.thresholdMedium.text = tagged("Probable", "recommended")
        info(binding.soundSameLevelSwitch, "An alert of the same level as one still sounding starts the sound again. Off: one sound stands for both. A stronger alert always sounds.")
        info(binding.alertVolumeLabel, "Which volume the alert sounds, Locate beeps and the alert voice follow on the phone. " +
            "Navigation is the volume Maps' directions use (on most phones the media volume), and music dips under it. " +
            "Alarm is often the loudest.\n\nSilent, vibrate and Do Not Disturb still mute alerts. In the car they always " +
            "play through the car's speakers.")
        info(binding.alertSoundLabel, "Turns the alert sounds, radar and Locate beeps and the intro down next to the voice, on the phone and in " +
            "the car. The voice has its own slider, Voice loudness.\n\n100% is the full volume chosen above. To go louder, turn that volume " +
            "up on the phone. Release the slider to hear it.")
        info(binding.radarTopLabel, "The way you face: the radar turns with the phone, like a compass, so N moves. North: N stays at the top.")
        info(binding.radarDotsLabel, "Most dots have no real direction (one antenna can't tell). Stay in place keeps them still; turn with north moves them with the compass.")
        locateFeedbackLabel?.let { info(it, "How Locate on a device's screen leads you to it. Vibration taps come at the beeps' pace, " +
            "faster, longer and stronger as the signal gets stronger, so you can hunt with the sound off.") }
        info(binding.radarBeepSwitch, "After an alert, ticks like a Geiger counter while the flagged device is heard: slow when it's far, fast when it's close.")
        info(binding.usbQuickClearSwitch, "A USB WiFi adapter goes through every channel in seconds. When a sweep no longer hears a device, its alert and beeps end right away instead of after the next phone scan.")
        info(binding.detectorSoundSwitch, "Alerts use radar-detector tones (Ka, K and X) and say \"GPS connected\" when the first GPS fix comes in.")
        info(binding.gpsVoiceSwitch, "With the radar-detector sound: says \"GPS connected\" when the GPS locks, and again when it comes back after losing the fix.")
        info(binding.dedupeLabel, "The same device won't alert again until this many minutes have passed.")
        withUnit(binding.dedupeInput, "min")
        info(binding.shortVoiceSwitch, "\"Body cam\", \"Police car\", \"Speed camera, 50\" instead of whole sentences.")
        info(binding.voiceSsidSwitch, "A WiFi alert also says the name of the network the device broadcasts: \"Police car, network Fleet 12\". A hidden network has no name to say.")
        info(binding.bleSwitch, "The phone's own Bluetooth scan. Off: external hardware (ESP32, Meshtastic, USB, SDR) keeps working; boards on Bluetooth still need the phone's Bluetooth on.")
        info(binding.wifiSwitch, "The phone's own WiFi scan. Off: external hardware (ESP32, USB WiFi, SDR) keeps working.")
        info(binding.bubbleSwitch, "A small bubble over other apps (Waze, Google Maps...) showing the threat level. Needs \"Display over other apps\".")
        info(binding.floatingMapSwitch, "A small map over other apps, centred on you, with the same device dots as RF Sentinel's map. It always uses OpenFreeMap: a window this small has no room for Mapbox's logo and info button.")
        info(binding.followSwitch, "Warns when a tracker or flagged device keeps moving with you, for at least the time and distance below - whether it stays in range or keeps turning up again: heard at 3 or more places along your way within 2 hours.")
        withUnit(binding.followMinutesInput, "min", PLACE_UNIT_WIDEST)
        withUnit(binding.followMetersInput, "m", PLACE_UNIT_WIDEST)
        addFixedPosition()
        info(fixedPosSwitch, "For a phone or tablet with no GPS, or one that stays in one place: RF Sentinel uses this " +
            "position while it has no GPS fix, for saved matches, the map, known cameras and alerts. A real GPS fix always wins.")
        info(binding.placeWatchSwitch, "For a phone left in one place: home, a hotel room, a camp. Turn it on there: RF Sentinel first " +
            "learns every device around (Learn for), then, for devices close by (Signal from):\n" +
            "• New device: one it didn't learn, heard twice within the time set. Alerts.\n" +
            "• Gone: one quiet for the time set. Logged.\n" +
            "• Back: one gone that is heard again within the time set. Alerts.\n" +
            "• Moving: one whose signal jumps by the dB set, that many times. Alerts.\n" +
            "The defaults are AntiHunter's: 5 min, -60 dBm, 60 s, 2 min, 5 min, 20 dB, 3 times; 300 m is ours. " +
            "A phone that only changed its random address isn't new, as far as RF Sentinel can tell. Paused while you're farther than " +
            "Pause beyond. When you come back, phones and tags around are learned again without an alert for the Learn for time, " +
            "since their addresses changed meanwhile; devices with a fixed address still alert. Keeps what it learned until you turn it off, even if the phone restarts: turn it off and on to learn again, or tap one of its alerts. Changes apply at once.\n\n" +
            "Signal from: -60 dBm is close, the same room or the next. -70 or -80 catches devices farther away, but also " +
            "neighbours and passers-by: more alerts. -50 only what is very close.\n\n" +
            "Counts what this phone, its USB and ESP32 hardware and Sentinels linked over Bluetooth hear. Not LoRa nodes, nor devices " +
            "heard over the mesh or the internet: they can be far away.\n\n" +
            "To watch it from afar: every report, and when it starts, has learned and stops, goes to linked Sentinels over " +
            "Bluetooth, the Meshtastic node and the internet relay, encrypted for your group. Whitelisted devices are left out.")
        placeFields.forEach { (key, field) -> withUnit(field, PLACE_UNITS.getValue(key), PLACE_UNIT_WIDEST) }
        info(binding.mapProviderLabel, "OpenFreeMap: free and open, OpenStreetMap data.\n\nMapbox: Mapbox's Standard map with 3D buildings and day / night light. If Mapbox refuses the built-in token, add your own free one with Your Mapbox token.\n\nThe floating mini map and the Android Auto map always use OpenStreetMap maps.")
        info(binding.mapAutoRecenterSwitch, "While you drive, the map goes back to your position once you've left it alone for the time set under it (Re-center after).")
        info(binding.mapSpeedometerSwitch, "Your speed and the posted limit in a corner of the map; your speed turns red over the limit.")
        info(binding.mapSpeedLimitLiveSwitch, "Shows the posted limit with no destination too, by asking the route server (Valhalla, OpenStreetMap data) about the road you're on. Your position is sent to it.")
        info(binding.autoCamerasSwitch, "Fetches the known cameras (OpenStreetMap) for the area the map shows, as you move it.")
        info(binding.mapCctvSwitch, "Surveillance cameras mapped in OpenStreetMap.")
        // Built here, not in the layout: its binding class is at Java's 255-parameter limit.
        val tfrSwitch = SwitchMaterial(this).apply { text = "Show US flight restrictions" }
        (binding.mapCctvPrivateSwitch.parent as android.view.ViewGroup).let { p ->
            p.addView(tfrSwitch, p.indexOfChild(binding.mapCctvPrivateSwitch) + 1, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        tfrSwitch.bindLive(Prefs.showTfr(this)) { Prefs.setShowTfr(this, it); if (it) com.rfsentinel.app.util.Online.ask(this, com.rfsentinel.app.util.Online.Service.TFR) }
        info(tfrSwitch, "FAA temporary flight restrictions: VIP visits, security areas, big events. Red ones (VIP, " +
            "security) often mean a motorcade or heavy police on the ground. Downloaded from tfr.faa.gov only while the map " +
            "shows the US; no position is sent.")
        info(binding.deflockButton, "Every plate-reader camera in the US and Canada, from DeFlock's OpenStreetMap snapshot. Works offline and refreshes weekly on Wi-Fi.")
        info(binding.disable2gLabel, "2G doesn't check that a tower is real. Turning it off is the best protection against fake cell towers (IMSI catchers).")
        info(binding.cellSecurityLabel, "Android 15 and newer can warn you when a network asks for your phone's identity or turns encryption off.")
        info(binding.ouiSpyRelaySwitch, "Every device the OUI-SPY board hears comes into the list, not just its own matches.")
        info(binding.ouiSpyEnginesButton, "Which of the board's detection engines run: Flock BLE and Flock WiFi (Flock Safety " +
            "cameras), Sky Spy (drones) and Detector. Where there are no Flock cameras, turn the two Flock engines off. " +
            "RF Sentinel's own checks are set under What to detect.")
        info(binding.ouiSpyPhoneBleSwitch, "Off: while the OUI-SPY board is connected and live, the phone's own Bluetooth scan " +
            "pauses and the board does the Bluetooth scanning (it hears farther, and faster). It comes back on its own if the " +
            "board drops out. Turn on Relay everything too, or only the board's engine matches come in.")
        info(binding.usbBtSwitch, "Uses the Bluetooth part of a USB adapter as a second Bluetooth radio, next to the phone's own: " +
            "a Bluetooth dongle, or a combo adapter with WiFi and Bluetooth (MT7921AU, Realtek). It only listens for " +
            "advertisements, never connects. On a combo adapter WiFi and Bluetooth share the antennas. Off: only the phone's " +
            "Bluetooth scans.")
        info(binding.linkSaveSwitch, "On: what a linked Sentinel hears is saved in this phone's History too, where that " +
            "Sentinel was, tagged \"via\" and its name. Off: it still shows live here, but only the Sentinel that heard it keeps it. " +
            "Either way each phone keeps its own History: nothing is merged later.")
        info(binding.linkWifiShareSwitch, "For linked phones that each have a USB WiFi adapter: instead of every adapter " +
            "visiting every channel, each phone takes part of them, so each channel is visited two, three or four times as " +
            "often and short-lived devices are caught sooner. What each phone hears still shows on all of them. 5 GHz goes " +
            "only to adapters that tune it. Turn it on on every phone in the group. A phone whose adapter stops or that goes " +
            "out of reach for 5 minutes gives its channels back.")
        info(usbV2xSwitch, "For RTL8812BU / RTL8822BU and RTL8811CU / RTL8821CU adapters. Looks at the car-to-car channels (5.9 GHz) for a moment every two seconds, between WiFi " +
            "channels: emergency vehicles, road works and traffic lights that announce themselves, mostly in Europe. Newer US and Chinese cars use a " +
            "cellular radio (C-V2X) no WiFi adapter can hear. Experimental.")
        info(mt7921FwSwitch, "Experimental. MediaTek's build of December 2026 instead of the one of February 2026 this app " +
            "normally uses. Raw signals are off with it. If it doesn't start, the usual firmware is loaded instead; the USB WiFi log says which one " +
            "runs. Downloaded once from kernel.org, which sees your IP address. Applies when the adapter next starts.")
        info(binding.rtl5gSwitch, "For RTL8811AU / RTL8821AU adapters such as the ALFA AWUS036ACS. Experimental.")
        info(binding.usbLogAllSwitch, "The USB WiFi log also lists each device as it is first heard and as it goes: access " +
            "point or client, channel, signal, security, WiFi generation, the maker part of its address or \"random address\", " +
            "and what its probe requests say. Full addresses and network names are never logged. Off, it still logs what each " +
            "channel heard once a minute. The log keeps about the last 2 MB. Traces save these lines with time and position.")
        info(binding.usbLightSwitch, "For RTL8811AU / RTL8821AU adapters such as the ALFA AWUS036ACS: the light blinks with received traffic.")
        info(binding.traceEveryPingSwitch, "A trace normally places each device once, where its signal was strongest. On: it also " +
            "keeps every time it was heard (up to one every 3 s) with your position then, drawn as small dots on the trace map. " +
            "Uses much more storage on long drives; takes effect from the next trace.")
        info(binding.pinpointSwitch, "Works out where a flagged device is from many readings as you move (GPS runs precise every second while one is in range).")
        info(binding.pinpointAlertsSwitch, "Pinpoints and shows the live read card only for devices that alerted you, not for every flagged device (a shop's router you pass daily).")
        info(binding.liveExportSwitch, "Keeps a live copy of matches, devices and radio hits in a folder other apps can read.")
        info(binding.retentionLabel, "How long device history is kept. 0 keeps it forever.")
        withUnit(binding.retentionInput, "days")
        info(binding.exportAllButton, "CSV, JSON, KML, GPX or GeoJSON.")
        info(binding.radarSweepSwitch, "One turn takes about 5 seconds. The line passes the top each time a WiFi scan is requested; Android may still hold back the scan.")
        info(binding.forgetHistoryButton, "New / returning status, detect counts and the remembered cell towers start over. Favorites are kept.")
        info(binding.openWhitelistButton, "Trusted devices: never flagged, and hidden from the list when you choose.")
        info(binding.ignoredSsidsButton, "WiFi networks whose name contains one of these words are never flagged, " +
            "for example carriers' home routers (Rogers, Bell) that look like vehicle routers. Matches where a word starts in the name (Rogers-5G, MyRogers), any case. " +
            "A name that also says police (PD, Sheriff...) is still flagged.\n\n" +
            "Tick Canada or United States telecoms to add their usual router names in one go (off by default). " +
            "Carrier hotspots in patrol cars can carry these names too, so they won't be flagged either.")
    }

    // ---- Search ----------------------------------------------------------------------------

    /** Views tinted as search matches, with the background they had before. */
    private val highlighted = mutableListOf<Pair<View, android.graphics.drawable.Drawable?>>()
    /** Settings the search hid for not matching (shown again when it changes or is cleared). */
    private val searchHidden = mutableListOf<View>()

    /** Radio buttons listed in the order of the choices they stand for. */
    private fun android.widget.RadioGroup.checkIndex(i: Int) = check(getChildAt(i).id)

    private var locateFeedbackLabel: TextView? = null
    private var locateFeedbackGroup: android.widget.RadioGroup? = null

    /**
     * Settings > Alerts > Locate feedback, above Radar-detector beeps, built like Alert volume. In code: the settings
     * layout's binding is at Java's 255-parameter limit, so it takes no more view ids.
     */
    private fun addLocateFeedback() {
        val box = binding.radarBeepSwitch.parent as? android.view.ViewGroup ?: return
        val at = box.indexOfChild(binding.radarBeepSwitch)
        val label = TextView(this, null, 0, R.style.SettingsLabel).apply { text = "Locate feedback" }
        val group = android.widget.RadioGroup(this)
        for (name in listOf("Beeps", "Vibration", "Both")) group.addView(android.widget.RadioButton(this).apply { id = View.generateViewId(); text = name },
            android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))
        group.checkIndex(Prefs.locateFeedback(this).ordinal)
        box.addView(label, at)
        box.addView(group, at + 1, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))
        locateFeedbackLabel = label; locateFeedbackGroup = group
    }
    private val usbV2xSwitch by lazy { findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.usbV2xSwitch) }
    private val mt7921FwSwitch by lazy { findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.mt7921FwSwitch) }
    private val android.widget.RadioGroup.checkedIndex get() = indexOfChild(findViewById(checkedRadioButtonId))

    /**
     * Shows or hides a setting for the app's own reasons (a switch turned off, nothing to say...). It
     * also takes the setting off the search's list, so clearing the search leaves it the way this set it.
     */
    private fun View.shownIf(on: Boolean) {
        setTag(R.id.search_hidden, null)
        visibility = if (on) View.VISIBLE else View.GONE
    }
    private lateinit var searchInput: android.widget.EditText

    /** The search field pinned above the scrolling settings (with a clear button). */
    private fun searchBar(): View {
        val dp = resources.displayMetrics.density
        searchInput = android.widget.EditText(this).apply {
            hint = "Search settings"
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setCompoundDrawablesRelativeWithIntrinsicBounds(android.R.drawable.ic_menu_search, 0, 0, 0)
            compoundDrawablePadding = (6 * dp).toInt()
            androidx.core.view.ViewCompat.setImportantForAutofill(this, View.IMPORTANT_FOR_AUTOFILL_NO)
        }
        val clear = android.widget.TextView(this).apply {
            text = "✕"
            textSize = 18f
            setPadding((12 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt())
            contentDescription = "Clear search"
            visibility = View.GONE
            setOnClickListener { searchInput.setText("") }
        }
        // Back only puts the keyboard away (the search stays); the keyboard's search key does too.
        searchInput.setOnEditorActionListener { v, actionId, _ ->
            if (actionId != android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) return@setOnEditorActionListener false
            getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.hideSoftInputFromWindow(v.windowToken, 0)
            true
        }
        searchInput.doAfterTextChanged {
            val q = it?.toString().orEmpty()
            clear.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
            filterSettings(q)
        }
        return android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding((16 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt(), 0)
            addView(searchInput, android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(clear)
        }
    }

    /**
     * Shows only the groups with a setting (or ⓘ text) matching [raw], from every page, tints the
     * matching settings and scrolls to the first one. Empty: everything back as it was.
     */
    private fun filterSettings(raw: String) {
        restoreOrder()
        highlighted.forEach { (v, bg) -> v.background = bg }
        highlighted.clear()
        searchHidden.forEach { if (it.getTag(R.id.search_hidden) == true) { it.setTag(R.id.search_hidden, null); it.visibility = View.VISIBLE } }
        searchHidden.clear()
        val q = raw.trim().lowercase()
        folds.values.forEach { it.searching(q.isNotEmpty()) }
        radioFolds.forEach { it(q.isNotEmpty()) }
        if (q.isEmpty()) { showPage(); return }
        goBack.isEnabled = true
        links.visibility = View.GONE
        val tint = androidx.core.graphics.ColorUtils.setAlphaComponent(
            com.google.android.material.color.MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary), 0x40)
        val score = HashMap<Block, Int>()
        for (b in blocks.values) {
            val hits = mutableListOf<View>()
            val nameHits = LinkedHashMap<View, Int>()
            collectMatches(b.body, q, hits, nameHits)
            val named = b.title.lowercase().contains(q)
            val show = hits.isNotEmpty() || named || b.info?.lowercase()?.contains(q) == true
            b.row.visibility = if (show) View.VISIBLE else View.GONE
            // Its settings when some match or it's what you named; only its name when just its ⓘ mentions it.
            b.body.visibility = if (named || hits.isNotEmpty()) View.VISIBLE else View.GONE
            if (!show) continue
            score[b] = maxOf(matchScore(b.title, q), nameHits.values.maxOrNull() ?: 0)
            // Where it lives; a tap goes there.
            val home = pages.values.first { b.key in it.blocks }
            val up = pages.values.firstOrNull { home.key in it.pages && it.key != HOME }
            b.name.text = listOfNotNull(up?.title, home.title, b.title).distinct().joinToString(" › ")
            b.row.setBackgroundResource(ripple())
            b.row.setOnClickListener { open(home.key) }
            // Only the matching settings, unless the group's own name matches.
            if (hits.isNotEmpty() && !named) narrow(b.body, hits, nameHits)
            for (v in hits) {
                highlighted += v to v.background
                v.background = android.graphics.drawable.ColorDrawable(tint)
            }
        }
        nothingFound.visibility = if (score.isEmpty()) View.VISIBLE else View.GONE
        nothingFound.text = "Nothing called \"${raw.trim()}\". Try one word, like sound, map or USB."
        // The best-named settings first, those only their ⓘ mentions last: sections first, then inside them.
        reorderBlocks(blocks.values.sortedByDescending { score[it] ?: -1 })
        binding.root.scrollTo(0, 0)
    }

    /**
     * Hides the settings in [box] with no match in [hits]. A setting is its label (or switch, check box,
     * button) with what follows it up to the next one: the choices, number field or options under it.
     * A match in the label shows the whole setting; a match further down shows the label and that part,
     * looking inside an options panel for just the matching options. Returns whether anything is left.
     */
    private fun narrow(box: android.view.ViewGroup, hits: List<View>, byName: Map<View, Int> = emptyMap()): Boolean {
        fun holds(v: View, h: View) = generateSequence(h) { it.parent as? View }.any { it === v }
        fun holdsHit(v: View) = hits.any { holds(v, it) }
        fun score(g: List<View>) = byName.entries.filter { (h, _) -> g.any { holds(it, h) } }.maxOfOrNull { it.value } ?: 0
        fun startsSetting(v: View): Boolean = when (v) {
            is android.widget.RadioGroup -> false
            is android.widget.EditText -> false
            is android.widget.TextView -> true // a label, switch, check box or button
            is android.widget.LinearLayout -> v.orientation == android.widget.LinearLayout.HORIZONTAL &&
                v.childCount > 0 && startsSetting(v.getChildAt(0)) // a label or switch with its ⓘ
            else -> false
        }
        fun hide(v: View) {
            if (v.visibility == View.GONE) return
            v.visibility = View.GONE
            v.setTag(R.id.search_hidden, true)
            searchHidden += v
        }
        val groups = mutableListOf<MutableList<View>>()
        for (i in 0 until box.childCount) {
            val c = box.getChildAt(i)
            if (c.visibility == View.GONE) continue
            if (groups.isEmpty() || startsSetting(c) || c.tag == FOLD) groups += mutableListOf(c) else groups.last() += c
        }
        var any = false
        for (g in groups) {
            val head = g.first().takeIf { startsSetting(it) }
            if (head != null && holdsHit(head)) { any = true; continue }
            var shown = false
            for (v in g) {
                if (v === head) continue
                val keep = holdsHit(v) && (v !is android.widget.LinearLayout || v is android.widget.RadioGroup ||
                    v.orientation == android.widget.LinearLayout.HORIZONTAL || narrow(v, hits, byName))
                if (keep) shown = true else hide(v)
            }
            if (shown) any = true else head?.let { hide(it) }
        }
        // The best-named settings first.
        if (byName.isNotEmpty()) {
            val moved = groups.sortedByDescending { score(it) }.flatten()
            val rest = (0 until box.childCount).map { box.getChildAt(it) }.filter { it !in moved }
            reorder(box, moved + rest)
        }
        return any
    }

    /** Containers the search reordered, with their children's order before it. */
    private val searchOrder = mutableListOf<Pair<android.view.ViewGroup, List<View>>>()

    /** Puts [box]'s children in the order [kids], remembering the old one for [restoreOrder]. */
    private fun reorder(box: android.view.ViewGroup, kids: List<View>) {
        val before = (0 until box.childCount).map { box.getChildAt(it) }
        if (before == kids) return
        if (searchOrder.none { it.first === box }) searchOrder += box to before
        box.removeAllViews()
        kids.forEach { box.addView(it) }
    }

    private fun restoreOrder() {
        searchOrder.asReversed().forEach { (box, kids) -> box.removeAllViews(); kids.forEach { box.addView(it) } }
        searchOrder.clear()
    }

    /** The groups' header rows and bodies in the order [ordered]. */
    private fun reorderBlocks(ordered: List<Block>) {
        val list = binding.root.getChildAt(0) as? android.view.ViewGroup ?: return
        reorder(list, listOf(links, nothingFound) + ordered.flatMap { listOf(it.row, it.body) })
    }

    /** Visible settings under [v] whose label, text or hint contains [q]. */
    private fun collectMatches(v: View, q: String, out: MutableList<View>, byName: MutableMap<View, Int>) {
        if (v is android.view.ViewGroup) {
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i)
                if (c.visibility == View.VISIBLE) collectMatches(c, q, out, byName)
            }
        } else if (v.tag is InfoText) {
            // An ⓘ that matches: the setting beside it lights up.
            if ((v.tag as InfoText).text.lowercase().contains(q)) ((v.parent as? android.view.ViewGroup)?.getChildAt(0))?.let { if (it !in out) out += it }
        } else if (v is android.widget.TextView) {
            val text = v.text?.toString().orEmpty().lowercase()
            val hint = v.hint?.toString().orEmpty().lowercase()
            if (text.contains(q) || hint.contains(q)) { out += v; byName[v] = maxOf(matchScore(text, q), matchScore(hint, q)) }
        }
    }

    // ---- RTL-SDR radio -------------------------------------------------------------------

    /** Settings > Data > Back up settings: writes the backup where you choose. */
    private val backupPicker = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val whitelist = com.rfsentinel.app.data.AppDatabase.getInstance(this@SettingsActivity).whitelistDao().list()
                    val text = com.rfsentinel.app.util.SettingsBackup.create(this@SettingsActivity, whitelist = whitelist)
                    contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                }.isSuccess
            }
            Toast.makeText(this@SettingsActivity, if (ok) "Settings backed up. API keys and risk acknowledgements are not in the file." else "Couldn't write the file", Toast.LENGTH_LONG).show()
        }
    }

    /** Settings > Data > Restore settings: reads a backup, asks, applies it and restarts the app. */
    private val restorePicker = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val backup = com.rfsentinel.app.util.SettingsBackup
        val text = runCatching { contentResolver.openInputStream(uri)!!.use { backup.read(it) } }.getOrNull()
        if (text == null) {
            MaterialAlertDialogBuilder(this).setTitle("Not restored").setMessage("Couldn't read that file, or it is too big for a settings backup. " +
                "A device export (Export > Everything) goes back in with Import device history, match log included.").setPositiveButton("OK", null).show()
            return@registerForActivityResult
        }
        val found = when (val i = backup.inspect(text)) {
            is com.rfsentinel.app.util.SettingsBackup.Inspect.Bad -> {
                MaterialAlertDialogBuilder(this).setTitle("Not restored").setMessage(i.why).setPositiveButton("OK", null).show()
                return@registerForActivityResult
            }
            is com.rfsentinel.app.util.SettingsBackup.Inspect.Ok -> i
        }
        // A box per section: what is ticked is replaced by the file's, the rest is left as it is.
        val chosen = found.sections.toMutableSet()
        val labels = found.sections.map { s ->
            if (s == com.rfsentinel.app.util.SettingsBackup.Section.THEMES) "${s.label}: ${found.themes}" else s.label
        }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Restore what? Ticked parts are replaced, then RF Sentinel restarts")
            .setMultiChoiceItems(labels, BooleanArray(labels.size) { true }) { _, which, on ->
                if (on) chosen += found.sections[which] else chosen -= found.sections[which]
            }
            .setPositiveButton("Restore") { _, _ ->
                if (chosen.isEmpty()) { Toast.makeText(this, "Nothing ticked: nothing restored", Toast.LENGTH_SHORT).show(); return@setPositiveButton }
                when (val r = backup.restore(this, text, chosen)) {
                    is com.rfsentinel.app.util.SettingsBackup.Result.Refused -> MaterialAlertDialogBuilder(this)
                        .setTitle("Not restored").setMessage(r.why).setPositiveButton("OK", null).show()
                    is com.rfsentinel.app.util.SettingsBackup.Result.Restored -> lifecycleScope.launch {
                        restored = true
                        // The whitelist table is written before the restart.
                        r.whitelist?.let { list ->
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                com.rfsentinel.app.data.AppDatabase.getInstance(this@SettingsActivity).whitelistDao().replaceAll(list)
                            }
                        }
                        Toast.makeText(this@SettingsActivity, "Restored ${r.count} settings: restarting", Toast.LENGTH_LONG).show()
                        // A fresh start picks everything up (themes, filters, services read their settings at start-up).
                        packageManager.getLaunchIntentForPackage(packageName)?.let {
                            startActivity(it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
                        }
                        Runtime.getRuntime().exit(0)
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private val freqListPicker = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val n = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val text = contentResolver.openInputStream(uri)?.use { com.rfsentinel.app.sdr.FreqNames.readLimited(it) }.orEmpty()
                    com.rfsentinel.app.sdr.FreqNames.importCsv(this@SettingsActivity, text, "your list")
                }.getOrDefault(-1)
            }
            Toast.makeText(this@SettingsActivity,
                if (n > 0) "$n frequencies imported" else "No frequencies found in that file (needs a frequency column in MHz)",
                Toast.LENGTH_LONG).show()
            updateFreqListText()
        }
    }

    private var pagerFreqField: android.widget.EditText? = null

    /** Adds a file's frequencies to the Pager frequencies list: a CSV as for the frequency list, or the lines Export writes. */
    private val pagerImport = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val text = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { contentResolver.openInputStream(uri)?.use { com.rfsentinel.app.sdr.FreqNames.readLimited(it) } }.getOrNull().orEmpty()
            }
            val (merged, added, _) = com.rfsentinel.app.sdr.RadioSettings.addPagerFile(Prefs.pagerFreqs(this@SettingsActivity), text)
            if (added > 0) pagerFreqField?.setText(merged)
            Toast.makeText(this@SettingsActivity, if (added > 0) "$added frequencies added" else "No new frequencies in that file", Toast.LENGTH_LONG).show()
        }
    }

    private val pagerExport = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null) return@registerForActivityResult
        val ok = runCatching {
            contentResolver.openOutputStream(uri, "wt")!!.use { it.write(Prefs.pagerFreqs(this).toByteArray(Charsets.UTF_8)) }
        }.isSuccess
        Toast.makeText(this, if (ok) "Pager frequencies saved" else "Couldn't write the file", Toast.LENGTH_LONG).show()
    }

    private var freqListText: android.widget.TextView? = null

    private fun updateFreqListText() {
        val n = com.rfsentinel.app.sdr.FreqNames.importedCount
        freqListText?.text = if (n == 0) "No frequency list imported" else "$n named frequencies imported"
    }

    /** Settings > RTL-SDR radio, built in code; everything is saved as you change it. */
    private fun setupRadioSection() {
        val section = binding.sectionRadio
        var box = section // the open group's body: everything below goes in it
        fun slider(from: Int, to: Int, value: Int, text: (Int) -> String, step: Int = 1, save: (Int) -> Unit) {
            val l = box.label(text(value))
            box.addView(this@SettingsActivity.slider(from, to, value, step, description = text(value)) {
                save(it)
                l.text = text(it)
            })
        }
        fun lines(title: String, hint: String, value: String, details: String? = null, save: (String) -> Unit): android.widget.EditText {
            val label = box.label(title).also { if (details != null) info(it, details) }
            return android.widget.EditText(this).apply {
                // The screen reader names the field by its label, not by the example in its hint.
                id = View.generateViewId(); label.labelFor = id
                setText(value); this.hint = hint
                minLines = 2; maxLines = 8; gravity = android.view.Gravity.TOP
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                androidx.core.view.ViewCompat.setImportantForAutofill(this, View.IMPORTANT_FOR_AUTOFILL_NO)
                doAfterTextChanged { save(it?.toString().orEmpty()) }
            }.also { box.addView(it) }
        }

        // Groups: the section is long, and only some of its groups apply at a time. Each heading folds what follows it,
        // remembered like the sections; a search opens them all.
        val foldPrefs = getSharedPreferences("settings_sections", MODE_PRIVATE)
        val ripple = android.util.TypedValue().also { theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true) }.resourceId
        fun group(key: String, title: String, openFirst: Boolean = false, details: String? = null): View {
            val whole = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
            section.addView(whole)
            val head = whole.label(title).apply {
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(com.rfsentinel.app.ui.ChipStyle.accent(context).first)
                setPadding(0, dp(18), 0, dp(2))
                minHeight = dp(48); gravity = android.view.Gravity.BOTTOM
                setBackgroundResource(ripple)
            }
            if (details != null) info(head, details, title)
            val body = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
            whole.addView(body)
            val pref = "radio_$key"
            // Opened from a screen that needs a scan ticked: the scans show, folded or not.
            var open = foldPrefs.getBoolean(pref, openFirst) || (key == "scan" && intent.getStringExtra(EXTRA_SECTION) == SECTION_RADIO)
            fun show(searching: Boolean) {
                val shown = open || searching
                body.shownIf(shown)
                head.text = (if (shown) "▾  " else "▸  ") + title
                head.contentDescription = "$title, ${if (shown) "expanded" else "collapsed"}"
            }
            head.setOnClickListener { open = !open; foldPrefs.edit().putBoolean(pref, open).apply(); show(false) }
            show(false)
            radioFolds += { show(it) }
            box = body
            return whole
        }

        // What the SDR does: any mix; with more than one ticked it takes turns.
        var showSdrOptions: () -> Unit = {}
        group("scan", "Scan with the SDR", true, "Tick what the RTL-SDR or HackRF does while scanning. One SDR hears one thing at a time: " +
            "with more than one ticked it takes turns, and each scan hears nothing while another has its turn. " +
            "Tick only one to give it all the time.")
        fun scan(t: String, on: Boolean, details: String, save: (Boolean) -> Unit) = android.widget.CheckBox(this).apply {
            text = t; isChecked = on
            setOnCheckedChangeListener { _, v -> save(v); showSdrOptions() }
        }.also { box.addView(infoRow(it, details)) }
        val sweepBox = scan("Radio activity sweep", Prefs.sdrSweep(this),
            "Sweeps the radio bands below for strong two-way radio transmissions nearby, by signal strength. A new one gets a " +
            "listen of about half a second: one that decodes as P25 is reported as a P25 radio. Nothing else is decoded. " +
            "Needs Two-way radio turned on.") { Prefs.setSdrSweep(this, it) }
        val adsbBox = scan("ADS-B aircraft receiver", Prefs.sdrAdsb(this),
            "Listens on 1090 MHz for aircraft: police aircraft are found without internet. Needs Police aircraft turned on. " +
            "A 1090 MHz antenna helps; the stock one hears out to about 50 km.") { Prefs.setSdrAdsb(this, it) }
        val p25Box = scan("P25 control channel", Prefs.sdrP25(this),
            "Experimental. Finds the P25 trunked-radio control channel here (on the bands to search, below; used in the United States and Canada) and " +
            "follows it: which talkgroups get a channel, and when (Tools › P25 talkgroups). Voice is only played with Listen to P25 voice, below. " +
            "Needs Two-way radio turned on. On by default when your region is the United States or Canada. Receiving radio " +
            "signalling is legal in many places but not all, and some forbid it in a vehicle or passing on what you hear: " +
            "check the law where you are.") { Prefs.setSdrP25(this, it) }
        val pagerBox = scan("Pager messages", Prefs.sdrPager(this),
            "Experimental. Finds paging channels and decodes POCSAG and FLEX pages (Tools › Pager messages). Pages stay in the " +
            "phone's memory: never saved, exported or sent, and gone when the app closes or you untick this. Pages can hold " +
            "private or medical details. Canada, the United States and many other places restrict using or passing on " +
            "messages you intercept, and some forbid listening at all: check the law where you are. " +
            "Needs Two-way radio turned on.") {
            Prefs.setSdrPager(this, it)
            if (!it) com.rfsentinel.app.sdr.SdrRadio.pagerLog.clear()
        }
        val tpmsBox = scan("Tire sensors", Prefs.sdrTpms(this),
            "Experimental. Listens on 315 and 433.92 MHz for the tire-pressure sensors every car's wheels send while driving. " +
            "The same sensor heard with you at three places or more (the follow settings) is a car following you. The first " +
            "sensors to do that are taken as your own car's and never alert: use Forget my car's tire sensors after new tires " +
            "or another car. Also lists the remotes, key fobs and weather sensors heard on those bands (Remotes & sensors), " +
            "links key fobs to the cars around you, and warns when a band is drowned out the way a key-fob jammer does. " +
            "Sensor IDs stay on this phone, out of logs and backups, except a following car's in its alert. Needs Two-way radio " +
            "turned on.") { Prefs.setSdrTpms(this, it) }
        val smartNetBox = scan("SmartNet control channel", Prefs.sdrSmartNet(this),
            "Experimental. The Motorola trunked radio system before P25 (SmartNet and SmartZone), still used in the United States and Canada " +
            "on 800 and 900 MHz. Finds its control channel and follows it: its talkgroups show in Tools › P25 talkgroups, and Watch " +
            "these talkgroups, Hold and Listen to P25 voice work for its calls too, analog and digital. " +
            "Needs Two-way radio turned on. Receiving radio signalling is legal in many places but not all: check " +
            "the law where you are.") { Prefs.setSdrSmartNet(this, it) }
        val uatBox = scan("UAT aircraft receiver", Prefs.sdrUat(this),
            "Experimental, United States only. Listens on 978 MHz for the small aircraft and helicopters that don't show on 1090 MHz. " +
            "They join the aircraft ADS-B finds: same list, map and police aircraft check. Needs Police aircraft turned on.") { Prefs.setSdrUat(this, it) }
        val aisBox = scan("AIS ships", Prefs.sdrAis(this),
            "Experimental. Listens on 162 MHz for the position reports of ships and boats, near the sea, big rivers and lakes. Lists " +
            "police, rescue and other ships with their distance, and alerts for police and rescue boats close to you. Many patrol boats " +
            "don't send one. Needs Two-way radio turned on.") { Prefs.setSdrAis(this, it) }
        val airbandBox = scan("Airband listening", Prefs.sdrAirband(this),
            "Experimental. Plays aircraft radio between 118 and 137 MHz, AM, one transmission after the other: police and rescue " +
            "helicopters talk there to each other and to the tower. Channels that never stop, like recorded weather, are skipped for " +
            "10 minutes. Save played calls keeps them. Needs Two-way radio turned on. Listening to aircraft is not allowed everywhere: " +
            "check the law where you are.") { Prefs.setSdrAirband(this, it) }
        val weatherBox = scan("Weather radio alerts", Prefs.sdrWeather(this),
            "Experimental, United States and Canada. Waits on the seven weather radio channels around 162 MHz for alerts: law enforcement, " +
            "civil emergency and child abduction ones alert you, the others are only kept in the history. Each shows in Tools › Pager " +
            "messages. You need to be in range of a weather transmitter. Needs Two-way radio turned on.") { Prefs.setSdrWeather(this, it) }
        val aprsBox = scan("APRS positions", Prefs.sdrAprs(this),
            "Experimental. Listens on 144.390 MHz in North America or 144.800 MHz in Europe, by your region, for the positions amateur " +
            "radio stations send, and lists the nearest with a place on the map. Needs Two-way radio turned on.") { Prefs.setSdrAprs(this, it) }
        val acarsBox = scan("ACARS aircraft messages", Prefs.sdrAcars(this),
            "Experimental. Reads the short text messages airliners and the ground send each other around 131 MHz, on the channels of your " +
            "region. They show in Tools › Pager messages with the flight and registration; when that aircraft is on the aircraft list, " +
            "tap the message to see it on the map. Messages stay in the phone's memory: never saved, exported or sent, and gone when " +
            "the app closes or you untick this. Receiving or passing them on is not allowed everywhere: check the law where you are. " +
            "Needs Two-way radio turned on.") {
            Prefs.setSdrAcars(this, it)
            if (!it) com.rfsentinel.app.sdr.SdrRadio.acarsLog.clear()
        }
        val airbandAt = box.childCount
        lines("Airband frequencies", "123.025 Helicopters", Prefs.airbandFreqs(this),
            "Leave empty to look through the whole band. If you know the ones you want, enter them in MHz with an optional name, one per " +
            "line: only those are played.") { Prefs.setAirbandFreqs(this, it) }
        val airbandViews = (airbandAt until box.childCount).map { box.getChildAt(it) }
        scan("Stay on activity", Prefs.sdrStay(this),
            "With more than one scan ticked, a scan that hears something keeps the SDR instead of handing it to the next one: " +
            "P25 or SmartNet calls, aircraft radio, a police aircraft in alert range, a page, a car following you, or a P25 radio found by the sweep. " +
            "It moves on 30 s after it goes quiet, and after 10 min at most so the other scans still get a turn.") { Prefs.setSdrStay(this, it) }
        val stayRow = box.getChildAt(box.childCount - 1)
        // Each ticked scan's own turn length, shown while it shares the SDR.
        val turnViews = listOf(sweepBox to com.rfsentinel.app.sdr.SdrRadio.Mode.SWEEP, adsbBox to com.rfsentinel.app.sdr.SdrRadio.Mode.ADSB,
            p25Box to com.rfsentinel.app.sdr.SdrRadio.Mode.P25, pagerBox to com.rfsentinel.app.sdr.SdrRadio.Mode.PAGER,
            tpmsBox to com.rfsentinel.app.sdr.SdrRadio.Mode.TPMS, smartNetBox to com.rfsentinel.app.sdr.SdrRadio.Mode.SMARTNET,
            uatBox to com.rfsentinel.app.sdr.SdrRadio.Mode.UAT, aisBox to com.rfsentinel.app.sdr.SdrRadio.Mode.AIS,
            airbandBox to com.rfsentinel.app.sdr.SdrRadio.Mode.AIRBAND, weatherBox to com.rfsentinel.app.sdr.SdrRadio.Mode.WEATHER,
            aprsBox to com.rfsentinel.app.sdr.SdrRadio.Mode.APRS, acarsBox to com.rfsentinel.app.sdr.SdrRadio.Mode.ACARS).map { (ticked, m) ->
            slider(30, 300, Prefs.sdrTurnS(this, m), { "Time for ${m.label}: $it s" }) { Prefs.setSdrTurnS(this, m, it) }
            info(box.getChildAt(box.childCount - 2), "With more than one scan ticked, the SDR gives ${m.label} this long before the next scan takes " +
                "its turn. Longer misses less of it; shorter comes back to the other scans sooner.",
                "Time for ${m.label}")
            ticked to listOf(box.getChildAt(box.childCount - 2), box.getChildAt(box.childCount - 1))
        }
        box.addView(com.google.android.material.button.MaterialButton(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "Forget my car's tire sensors"
            setOnClickListener {
                Prefs.forgetTpmsOwn(this@SettingsActivity)
                android.widget.Toast.makeText(this@SettingsActivity, "Your car's tire sensors will be learned again", android.widget.Toast.LENGTH_SHORT).show()
            }
        })
        val sweepGroup = group("sweep", "Radio sweep")
        slider(com.rfsentinel.app.sdr.RadioWatch.MIN_SNR_SETTING, com.rfsentinel.app.sdr.RadioWatch.MAX_SNR_SETTING, Prefs.radioMinSnr(this),
            { "Sensitivity: $it dB above the noise" }) {
            Prefs.setRadioMinSnr(this, it)
        }
        info(box.getChildAt(box.childCount - 2), "A radio is reported once its signal is this far above the noise. Lower hears farther, with more false alarms. " +
            "Below about 10 dB the noise's own flicker sets off some alerts: good for testing how far a known radio carries " +
            "(a fire station's TETRA, say), noisy for everyday use.", "Sensitivity")
        box.label("Bands to sweep")
        val off = Prefs.radioBandsOff(this).toMutableSet()
        for ((key, band) in com.rfsentinel.app.sdr.RadioSettings.BUILT_IN) {
            box.addView(android.widget.CheckBox(this).apply {
                text = "%s · %.1f-%.1f MHz".format(java.util.Locale.US, band.label, band.startHz / 1e6, band.endHz / 1e6)
                isChecked = key !in off
                setOnCheckedChangeListener { _, on ->
                    if (on) off -= key else off += key
                    Prefs.setRadioBandsOff(this@SettingsActivity, off.toSet())
                }
            })
        }
        lines("Your own bands", "380-400 TETRA\n220-222", Prefs.radioCustomBands(this), "One per line, in MHz, with an optional name.") { Prefs.setRadioCustomBands(this, it) }
        lines("Never report these ranges", "462-469 business band\n151.8-152.0", Prefs.radioExcluded(this), "One per line, in MHz.") { Prefs.setRadioExcluded(this, it) }
        val watched = lines("Watch these frequencies", "154.4300 County fire dispatch\n460.125", Prefs.radioTargets(this),
            "Always reported when active, whatever the sensitivity. One per line, in MHz, with an optional name.") { Prefs.setRadioTargets(this, it) }
        box.toggle("Say the frequency", Prefs.radioSpeakFreq(this), "Says the frequency (and its name) instead of \"Radio transmitting nearby\".") { Prefs.setRadioSpeakFreq(this, it) }
        box.toggle("Alerts talk over the radio", Prefs.voiceOverRadio(this),
            "Spoken alerts play right away while radio or P25 voice is playing, the radio turned down under them. " +
            "Off: an alert waits for a pause in the radio, up to 45 s. Something following you never waits.") { Prefs.setVoiceOverRadio(this, it) }
        box.toggle("Play voice transmissions", Prefs.radioListen(this),
            "Experimental. When the sweep hears a new transmission, the SDR tunes to it and plays the voice through the speaker, " +
            "headphones or car like other audio, then sweeps on once it goes quiet (at most 1 minute). Walkie-talkies and other " +
            "analog radios, and P25 radios that aren't encrypted. Encrypted and other digital radios can't be played. Not while " +
            "the radio waterfall is open. Listening to radio calls is not allowed everywhere: check the law where you are.") {
            Prefs.setRadioListen(this, it); com.rfsentinel.app.sdr.SdrRadio.sweepListen = it
        }
        box.toggle("Record voice transmissions", Prefs.radioRecord(this),
            "Experimental. Like Play voice transmissions, without the sound: each new transmission is tuned to and kept until it " +
            "goes quiet, to listen to later in Tools › Voice history, with its text when Transcribe saved voice is on. The sweep " +
            "waits meanwhile, as when playing. The last ${com.rfsentinel.app.sdr.P25Record.CALLS_KEEP} calls and transmissions are " +
            "kept, about 4 MB per minute of walkie-talkie voice. Recording radio calls is not allowed everywhere: check the law where you are.") {
            Prefs.setRadioRecord(this, it); com.rfsentinel.app.sdr.SdrRadio.sweepRecord = it
        }
        box.toggle("Skip transmissions without speech", Prefs.radioSpeechOnly(this),
            "Experimental. For Play and Record voice transmissions above: when nobody talks in the first 3 seconds (static, a tone, " +
            "data), the sweep goes on, nothing is kept and that channel is left alone for 30 seconds. After someone talked it waits " +
            "6 seconds for a reply. Works in any language, on the phone, with nothing to download. A voice buried in static can be " +
            "missed, and so can someone who starts talking late.") {
            Prefs.setRadioSpeechOnly(this, it); com.rfsentinel.app.sdr.SdrRadio.sweepSpeechOnly = it
        }
        box.toggle("Detect cellular transmitters", Prefs.radioCellOn(this),
            "Experimental. Watches the phone / modem side of the LTE bands (uplink) for a transmitter travelling near you: a vehicle modem, a " +
            "Cradlepoint-style router, a camera with a SIM. Energy only, nothing decoded. Adds time to each sweep; " +
            "a phone counts too, so it is a weak sign on its own.") { Prefs.setRadioCellOn(this, it) }
        box.toggle("Detect TETRA radios", Prefs.radioTetraOn(this),
            "Watches the TETRA band chosen below for handsets transmitting near you. " +
            "A handset sends short time-slot bursts; that rhythm marks it as a TETRA radio. Energy only: TETRA is encrypted " +
            "and nothing is decoded. On by default when the phone's region is in Europe.\n\n" +
            "A second SDR plugged in (through a powered USB hub) watches this band nonstop on its own while the first keeps sweeping; " +
            "a third takes the other half, so no burst is missed.\n\n" +
            "Antenna: vertical, ideally on the roof. A telescopic or whip antenna about 19.5 cm long is a quarter wave for 380-385 MHz. " +
            "Two RTL-SDRs share one antenna through a 2-way splitter.\n\n" +
            "The sensitivity setting never asks more than ${com.rfsentinel.app.sdr.RadioWatch.TETRA_CAP_DB} dB above the noise of a " +
            "TETRA burst: the burst rhythm already keeps false alarms out.") {
            Prefs.setRadioTetraOn(this, it); com.rfsentinel.app.sdr.SdrRadio.tetraSettingsChanged()
        }
        val starts = com.rfsentinel.app.sdr.RadioWatch.TETRA_STARTS
        info(box.label("TETRA band"),
            "380-385 MHz is where emergency-service handsets transmit in Europe and many other countries. Keep it unless you know " +
            "the network near you uses another band: on the others, TETRA is often transport, airports or industry, and it alerts all the same.\n\n" +
            "Pick the band the handsets send on, not the masts' one, usually 10 MHz higher in the 400s and 45 MHz higher in the 800s. " +
            "The antenna has to suit the band: a quarter wave is about 17.5 cm at 425 MHz and 9 cm at 810 MHz.")
        box.addView(spinner(starts.map { "$it-${it + 5} MHz" }, starts.indexOf(Prefs.radioTetraStart(this)), "TETRA band") {
            if (starts[it] != Prefs.radioTetraStart(this)) {
                Prefs.setRadioTetraStart(this, starts[it])
                if (com.rfsentinel.app.sdr.SdrRadio.running) com.rfsentinel.app.sdr.SdrRadio.config = com.rfsentinel.app.sdr.RadioSettings.config(this)
            }
        })
        box.toggle("TETRA only", Prefs.radioTetraOnly(this),
            "Every SDR watches the TETRA band nonstop and the other SDR scans pause: a dedicated TETRA detector. With two RTL-SDRs on a " +
            "splitter each watches half of the band, so no burst is missed; one alone swaps halves every 2 s. Needs Detect TETRA radios.") {
            Prefs.setRadioTetraOnly(this, it); com.rfsentinel.app.sdr.SdrRadio.tetraSettingsChanged()
        }
        val hops = Prefs.radioTetraHops(this)
        box.toggle("Three hops", hops.three,
            "One SDR alone: three hops instead of two halves, so the 0.2 MHz between the halves is watched too. Each hop " +
            "gets a look a third of the time instead of half.") { Prefs.setRadioTetraHop(this, "three", it) }
        box.toggle("Fast hops", hops.fast,
            "One SDR alone: hops every ${com.rfsentinel.app.sdr.TetraWatch.FAST_SWAP_MS} ms instead of every 2 s, still several " +
            "TETRA frames per hop. Catches a short burst on the other hop sooner.") { Prefs.setRadioTetraHop(this, "fast", it) }
        box.toggle("Hold on a burst", hops.hold,
            "One SDR alone: stays on a hop while a TETRA radio keeps sending there, so hopping doesn't cut it off. Hops on after " +
            "${com.rfsentinel.app.sdr.TetraWatch.MAX_HOLD_MS / 1000} s at most, so the rest of the band still gets a look.") {
            Prefs.setRadioTetraHop(this, "hold", it)
        }
        box.toggle("City mode", Prefs.radioTetraCity(this),
            "TETRA counts only stronger bursts, so radios streets away stay quiet in town. Off: Highway, the most sensitive, " +
            "for open roads (up to about 1 km with a roof antenna).") {
            Prefs.setRadioTetraCity(this, it)
            if (com.rfsentinel.app.sdr.SdrRadio.running) com.rfsentinel.app.sdr.SdrRadio.config = com.rfsentinel.app.sdr.RadioSettings.config(this)
        }
        box.toggle("TETRA beeps", Prefs.radioTetraBeep(this),
            "Beeps while a TETRA radio is heard, faster as it gets closer, with the TETRA bar on the main screen. Quiet while Locate " +
            "beeps for a device, or a flagged device's radar beeps play.") { Prefs.setRadioTetraBeep(this, it) }
        box.toggle("Detect DMR radios", Prefs.radioDmrOn(this),
            "Experimental. On the VHF and UHF bands, marks a handset sending DMR's 60 ms time-slot bursts. Energy only, nothing " +
            "decoded. Businesses use DMR too, and a P25 Phase 2 radio looks the same, so it is a weak sign on its own. " +
            "NXDN has no time slots and can't be told apart. Adds time to each sweep.") { Prefs.setRadioDmrOn(this, it) }
        slider(0, 20, Prefs.radioTrendDb(this), { if (it == 0) "Closer / moving away: off" else "Say \"getting closer\" / \"moving away\" when the signal changes by $it dB" }) {
            Prefs.setRadioTrendDb(this, it)
        }
        slider(1, 50, Prefs.radioMatchKhz(this), { "A hit takes a frequency's name within ± $it kHz" }) { Prefs.setRadioMatchKhz(this, it) }
        val p25Group = group("p25", "P25")
        info(box.label("Bands to search"), "Where the SDR looks for a P25 control channel. Most systems are on 700 and 800 MHz; " +
            "some state, county and federal ones on VHF or UHF. Each band ticked adds time to a search. Control channels found " +
            "before, and the ones the site names, are tried first.", "Bands to search")
        val p25Bands = Prefs.p25Bands(this).toMutableSet()
        for (band in com.rfsentinel.app.sdr.P25Hunt.ALL_BANDS) {
            box.addView(android.widget.CheckBox(this).apply {
                text = "%s · %.0f-%.0f MHz".format(java.util.Locale.US, band.label, band.range.first / 1e6, band.range.last / 1e6)
                isChecked = band.key in p25Bands
                setOnCheckedChangeListener { v, on ->
                    // At least one band: the last one stays ticked.
                    if (!on && p25Bands == setOf(band.key)) { v.isChecked = true; return@setOnCheckedChangeListener }
                    if (on) p25Bands += band.key else p25Bands -= band.key
                    Prefs.setP25Bands(this@SettingsActivity, p25Bands.toSet())
                }
            })
        }
        slider(0, 15, Prefs.p25TurnMinutes(this), { if (it == 0) "Several systems in turn: off" else "Several systems in turn: $it min each" }) {
            Prefs.setP25TurnMinutes(this, it)
        }
        info(box.getChildAt(box.childCount - 2), "Where more than one P25 system is heard, a town's and a state or provincial police's for " +
            "example: the SDR stays this long on one, then goes to the next. Every 15 minutes it searches the ticked bands for one " +
            "more, which takes up to a minute. Calls on the other systems are missed meanwhile. Holding a talkgroup, or a call being " +
            "played, keeps its system.\n\nWide-area police systems are often on VHF: tick it above. It needs a longer antenna than the " +
            "one most receivers come with.", "Several systems in turn")
        lines("Watch these talkgroups", "1234 Sheriff dispatch\n2001", Prefs.p25Talkgroups(this),
            "P25: alerts when a call starts on one of them, and names them on the P25 talkgroups screen. One per line: the " +
            "talkgroup number, with an optional name. 23* watches every talkgroup starting with 23 (2300, 2301, 2307...), and * every " +
            "talkgroup; a line with the exact number keeps its own name.") { Prefs.setP25Talkgroups(this, it) }
        info(box.label("Talkgroup alerts"), "How P25 alerts reach you: a watched talkgroup's call starting, a radio keying up nearby and " +
            "unusual talkgroup activity. Untick Voice or Sound so they don't talk or beep over P25 voice. Other radio alerts follow " +
            "the Two-way radio category in What to detect.", "Talkgroup alerts")
        box.addView(alertKindChips(Prefs.p25AlertsOff(this), false, "P25 talkgroups") { Prefs.setP25AlertsOff(this, it) })
        slider(0, 60, Prefs.p25LogDays(this), { if (it == 0) "Keep the P25 call log: off" else "Keep the P25 call log: $it days" }) {
            Prefs.setP25LogDays(this, it)
        }
        info(box.getChildAt(box.childCount - 2), "Every call the control channel grants (time, talkgroup, radio, channel) is kept on the " +
            "phone this long, for P25 talkgroups › History and Export: no internet or talkgroup list needed. About 1 MB per busy day. " +
            "0 keeps nothing and deletes the log.", "Keep the P25 call log")
        scan("Alert on unusual talkgroup activity", Prefs.p25Unusual(this),
            "Law enforcement talkgroups only, known or probable. Compares each one's calls in the last hour with what the days before gave for as long a " +
            "listen on the same sites, from the call log. Alerts when one is at least three times busier than usual, or busy for the " +
            "first time. Starts on a site once it was heard on ${com.rfsentinel.app.sdr.P25History.BASELINE_DAYS} days, for " +
            "${com.rfsentinel.app.sdr.P25History.BASELINE_MINUTES} minutes in all, and needs the call log kept: more days help if you listen " +
            "a few minutes a day.\n\nWhose talkgroup it is comes from the system heard and your region: RadioReference's list, asked " +
            "about once a month per system when Name hits from RadioReference is on, a list you import in P25 talkgroups › Talkgroup names, or " +
            "the names you gave watched talkgroups. Fire, medical, transit and other services, and those nobody knows, show in " +
            "the list and the history without any sound or banner. One no list has, between two police numbers, alerts too, as probably " +
            "law enforcement: a guess, right about 96% of the time when tested. P25 talkgroups says when the system heard has no list.") { Prefs.setP25Unusual(this, it) }
        scan("Listen for radios keying up nearby", Prefs.p25Inputs(this),
            "When a call starts, the SDR leaves the control channel for a fraction of a second and listens where that call's radio " +
            "transmits. A strong signal there means the radio talking is close to you, not just somewhere the site covers. At most " +
            "once every few seconds; the control channel misses a few messages each time. Also every 20 s it listens 1.5 s where " +
            "radios call the site: a radio switching on, changing talkgroup or sending status or data shows there, nobody talking. " +
            "Uses the radio sweep's sensitivity.") {
            Prefs.setP25Inputs(this, it)
        }
        scan("Record P25 voice calls", Prefs.p25Record(this),
            "For testing P25 voice: when a clear (not encrypted) call starts, the SDR leaves the control channel for " +
            "${com.rfsentinel.app.sdr.P25Record.SECONDS} s and saves that call's radio signal to a file, about 1 MB each. Nothing " +
            "is decoded or played. At most one call every 20 s; the last ${com.rfsentinel.app.sdr.P25Record.KEEP} are kept. " +
            "Share them with the button below. Recording radio calls is not allowed everywhere: check the law where you are.") {
            Prefs.setP25Record(this, it)
        }
        box.addView(com.google.android.material.button.MaterialButton(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "Share P25 recordings"
            setOnClickListener { shareP25Recordings() }
        })
        box.addView(infoRow(choiceRow("Listen to P25 voice", listOf("Off", "Watched talkgroups", "All clear calls"), Prefs.p25Listen(this)) {
            Prefs.setP25Listen(this, it)
        }, "Experimental. Plays clear (not encrypted) P25 calls as they happen, through the speaker, headphones or car like other audio. " +
            "The SDR leaves the control channel for the call and misses its messages meanwhile: one call at a time, at most " +
            "2 minutes each. With a second SDR plugged in (and Detect TETRA radios off), the second one plays the calls and the first stays on the control channel. Watched talkgroups: only those in Watch these talkgroups. Mute on the P25 talkgroups screen pauses it; Hold there (or tapping a talkgroup) plays only that talkgroup and keeps the SDR on P25 until Release. " +
            "Encrypted calls can't be played. Listening to radio calls is not allowed everywhere, and some places forbid it in " +
            "a vehicle: check the law where you are.", "Listen to P25 voice"))
        val voiceGroup = group("voice", "Saved voice")
        scan("Save played calls", Prefs.p25SaveCalls(this),
            "Keeps the sound of each P25 call played, and of each transmission Play voice transmissions plays (walkie-talkies...), " +
            "on the phone only, to listen to again in Tools › Voice history. The last ${com.rfsentinel.app.sdr.P25Record.CALLS_KEEP} are kept, " +
            "about 1 MB per minute of P25 voice, 4 MB of walkie-talkie voice. " +
            "Recording radio calls is not allowed everywhere: check the law where you are.") {
            Prefs.setP25SaveCalls(this, it); com.rfsentinel.app.sdr.SdrRadio.saveCalls = it
        }
        transcribeBox = scan("Transcribe saved voice", Prefs.p25Transcribe(this),
            "Experimental, Android 13 and newer. Each saved call and transmission (Save played calls, above, and Record voice " +
            "transmissions in Radio sweep) is turned into text by Android's own on-device speech recognition, shown under it in " +
            "Tools › Voice history. Everything stays " +
            "on the phone. Android lets an app use its speech recognition only with the microphone permission, so it asks for " +
            "it: transcription never opens the microphone, it gives the recognizer the call's sound. Radio speech is noisy and " +
            "full of codes, so expect mistakes. For other languages, download them for offline speech in Android's settings." +
            (if (com.rfsentinel.app.sdr.WhisperNative.available) " With the Whisper model (button below) Whisper transcribes instead: English only, " +
                "on any Android version, no microphone permission. The model (75 MB) is downloaded from Hugging Face only when you tap " +
                "the button, and stays on the phone." else "")) {
            when {
                !it -> setP25Transcribe(false)
                com.rfsentinel.app.sdr.P25Whisper.ready(this) -> setP25Transcribe(true)
                android.os.Build.VERSION.SDK_INT < 33 && com.rfsentinel.app.sdr.WhisperNative.available -> {
                    Toast.makeText(this, "Download the Whisper model below first", Toast.LENGTH_LONG).show(); transcribeBox?.isChecked = false
                }
                android.os.Build.VERSION.SDK_INT < 33 -> {
                    Toast.makeText(this, "Needs Android 13 or newer", Toast.LENGTH_LONG).show(); transcribeBox?.isChecked = false
                }
                checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED -> setP25Transcribe(true)
                else -> speechPermission.launch(android.Manifest.permission.RECORD_AUDIO)
            }
        }
        if (com.rfsentinel.app.sdr.WhisperNative.available) box.addView(whisperButton())
        val pagerGroup = group("pagers", "Pagers")
        pagerFreqField = lines("Pager frequencies", "466.075 Fire dispatch", Prefs.pagerFreqs(this),
            "Leave empty to scan for paging channels. If you know yours, enter it in MHz with an optional name, one per line: the SDR " +
            "listens there and doesn't scan, so a quiet channel isn't missed. With two or more, the Pager messages screen gets a " +
            "button for each, to stay on one.") { Prefs.setPagerFreqs(this, it) }
        box.addView(android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            addView(com.google.android.material.button.MaterialButton(this@SettingsActivity, null,
                android.R.attr.borderlessButtonStyle).apply {
                text = "Import"
                setOnClickListener { pagerImport.launch(arrayOf("text/*", "application/csv", "application/vnd.ms-excel", "*/*")) }
            })
            addView(com.google.android.material.button.MaterialButton(this@SettingsActivity, null,
                android.R.attr.borderlessButtonStyle).apply {
                text = "Export"
                setOnClickListener { pagerExport.launch("pager-frequencies.txt") }
            })
        })
        info(box.label("POCSAG speeds"), "Which POCSAG speeds to decode. Fewer use less battery. FLEX is always decoded.", "POCSAG speeds")
        box.addView(com.google.android.material.chip.ChipGroup(this).apply {
            chipSpacingHorizontal = dp(6); chipSpacingVertical = 0
            var now = Prefs.pagerSpeeds(this@SettingsActivity)
            com.rfsentinel.app.sdr.PagerDemod.SPEEDS.forEach { speed ->
                addView(com.rfsentinel.app.ui.FitChip(this@SettingsActivity).apply {
                    text = "$speed"; isCheckable = true
                    com.rfsentinel.app.ui.ChipStyle.apply(this)
                    isChecked = speed in now
                    contentDescription = "POCSAG $speed baud"
                    setOnClickListener {
                        now = if (isChecked) now + speed else now - speed
                        Prefs.setPagerSpeeds(this@SettingsActivity, now)
                    }
                })
            }
        })
        lines("Watch these pagers", "1234567 Station 4\ncardiac arrest", Prefs.pagerWatch(this),
            "Alerts when a page matches. One per line: a capcode, also called a RIC, with an optional name, or words to find in the " +
            "page. A line starting with a number is a capcode. One alert a minute at most for each line.") { Prefs.setPagerWatch(this, it) }
        lines("Ignore these pagers", "1234567", Prefs.pagerIgnore(this),
            "Pages to these capcodes, one per line, are dropped: no list entry, no alert.") { Prefs.setPagerIgnore(this, it) }
        info(box.label("Pager alerts"), "How a watched page reaches you. Untick Sound and Voice for silent alerts.", "Pager alerts")
        box.addView(alertKindChips(Prefs.pagerAlertsOff(this), false, "pager watches") { Prefs.setPagerAlertsOff(this, it) })
        scan("Show page text in alerts", Prefs.pagerAlertText(this),
            "Off: the alert only says a page matched, and you read it in Tools › Pager messages. On: the page's text is also on the " +
            "notification, and in Android Auto when connected. It is still never saved or spoken.") { Prefs.setPagerAlertText(this, it) }
        showSdrOptions = {
            val ticked = listOf(sweepBox, adsbBox, p25Box, pagerBox, tpmsBox, smartNetBox, uatBox, aisBox, airbandBox, weatherBox, aprsBox, acarsBox).count { it.isChecked }
            turnViews.forEach { (scan, views) -> views.forEach { it.shownIf(ticked > 1 && scan.isChecked) } }
            stayRow.shownIf(ticked > 1)
            sweepGroup.shownIf(sweepBox.isChecked)
            p25Group.shownIf(p25Box.isChecked || smartNetBox.isChecked)
            voiceGroup.shownIf(sweepBox.isChecked || p25Box.isChecked || smartNetBox.isChecked || airbandBox.isChecked)
            airbandViews.forEach { it.shownIf(airbandBox.isChecked) }
            pagerGroup.shownIf(pagerBox.isChecked)
        }
        showSdrOptions()

        group("names", "Frequency names")
        freqListText = box.label("", small = true)
        com.rfsentinel.app.sdr.FreqNames.load(this)
        updateFreqListText()
        box.addView(android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            addView(com.google.android.material.button.MaterialButton(this@SettingsActivity, null,
                android.R.attr.borderlessButtonStyle).apply {
                text = "Import CSV"
                setOnClickListener { freqListPicker.launch(arrayOf("text/*", "application/csv", "application/vnd.ms-excel", "*/*")) }
            })
            addView(com.google.android.material.button.MaterialButton(this@SettingsActivity, null,
                android.R.attr.borderlessButtonStyle).apply {
                text = "Clear list"
                setOnClickListener {
                    val n = com.rfsentinel.app.sdr.FreqNames.importedCount
                    if (n == 0) { Toast.makeText(this@SettingsActivity, "No list imported", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
                    // Can't be undone: the imported file is gone, so ask first, as Forget saved places does.
                    MaterialAlertDialogBuilder(this@SettingsActivity)
                        .setTitle("Clear the frequency list?")
                        .setMessage("Removes the $n imported frequency names from this phone. Watched frequencies stay.")
                        .setPositiveButton("Clear") { _, _ -> com.rfsentinel.app.sdr.FreqNames.clearImported(this@SettingsActivity); updateFreqListText() }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            })
        })
        // Its own row: three buttons side by side would be cut off on a narrow screen.
        box.addView(com.google.android.material.button.MaterialButton(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "Watch this list"
            setOnClickListener {
                val names = com.rfsentinel.app.sdr.FreqNames.importedNames
                val (merged, added, left) = com.rfsentinel.app.sdr.RadioSettings.addTargets(watched.text.toString(), names)
                if (added > 0) watched.setText(merged)
                Toast.makeText(this@SettingsActivity, when {
                    names.isEmpty() -> "Import a frequency list first"
                    left > 0 -> "$added added, $left did not fit: the limit is ${com.rfsentinel.app.sdr.RadioSettings.MAX_TARGETS} watched frequencies"
                    else -> "$added added to Watch these frequencies"
                }, Toast.LENGTH_LONG).show()
            }
        }, android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))

        group("radioreference", "RadioReference")
        val rrSwitch = box.toggle("Name hits from RadioReference", Prefs.radioReferenceOn(this),
            "Names a hit from RadioReference's database. Needs your own RadioReference Premium login" +
                (if (com.rfsentinel.app.sdr.RadioReference.builtInKey.isEmpty()) " and developer key" else "") + ", stored encrypted on this phone. " +
                "With Alert on unusual talkgroup activity on, also asks which talkgroups of the P25 system heard are law enforcement: sends " +
                "the system ID, about once a month per system.") {
            Prefs.setRadioReferenceOn(this, it)
        }
        fun secret(title: String, key: String, password: Boolean): TextView {
            // A label that stays above the field: a hint disappears once something is typed.
            val label = box.label(title)
            box.addView(android.widget.EditText(this).apply {
                id = View.generateViewId(); label.labelFor = id
                setText(com.rfsentinel.app.util.SecureStore.get(this@SettingsActivity, key).orEmpty())
                isSingleLine = true
                inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    (if (password) android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD else android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
                androidx.core.view.ViewCompat.setImportantForAutofill(this, View.IMPORTANT_FOR_AUTOFILL_NO)
                setOnFocusChangeListener { v, has ->
                    if (!has) com.rfsentinel.app.util.SecureStore.put(this@SettingsActivity, key, (v as android.widget.EditText).text.toString().trim())
                }
                secretFields += this to key
            })
            return label
        }
        secret("Username, not your email", com.rfsentinel.app.sdr.RadioReference.USER_KEY, false)
        secret("Password", com.rfsentinel.app.sdr.RadioReference.PASS_KEY, true)
        val builtInRrKey = com.rfsentinel.app.sdr.RadioReference.builtInKey.isNotEmpty()
        info(secret(if (builtInRrKey) "Your own developer key, optional" else "Developer key", com.rfsentinel.app.sdr.RadioReference.APPKEY_KEY, true),
            "RadioReference's database service answers only apps that send a developer key with your login: it's the " +
                "app's key, not yours, and RadioReference issues it to each app on request. Other scanner apps have theirs " +
                "built in. " + (if (builtInRrKey) "This version has RF Sentinel's built in, so your login is enough."
                else "This version has none built in, so it needs one you requested from RadioReference."), "Why a developer key?")
        val rrStatus = box.label(com.rfsentinel.app.sdr.RadioReference.status.ifEmpty { "Stored encrypted on this phone." }, small = true)
        box.addView(com.google.android.material.button.MaterialButton(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "Test login"
            setOnClickListener {
                saveSecrets()
                rrStatus.text = "Checking…"
                lifecycleScope.launch { rrStatus.text = com.rfsentinel.app.sdr.RadioReference.test(this@SettingsActivity) }
            }
        })
        rrSwitch.isChecked = Prefs.radioReferenceOn(this)

        group("connection", "Connection")
        val networkLabel = box.label("Network SDR")
        info(networkLabel, "Uses an RTL-SDR on another device over WiFi, such as an ESP32 board or a computer running " +
            "rtl_tcp. Enter its address and port; the port is ${com.rfsentinel.app.sdr.RtlTcp.DEFAULT_PORT} if left out. A plugged-in " +
            "USB SDR is used first. Streaming takes about 5 MB/s of WiFi.", "Network SDR")
        box.addView(android.widget.EditText(this).apply {
            id = View.generateViewId(); networkLabel.labelFor = id
            setText(Prefs.networkSdr(this@SettingsActivity)); hint = "192.168.4.1:1234"
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            androidx.core.view.ViewCompat.setImportantForAutofill(this, View.IMPORTANT_FOR_AUTOFILL_NO)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    Prefs.setNetworkSdr(this@SettingsActivity, s?.toString().orEmpty().trim())
                    com.rfsentinel.app.sdr.SdrRadio.networkChanged()
                }
            })
        })
        box.toggle("Log everything the RTL-SDR hears", Prefs.sdrLogAll(this),
            "The SDR log also names what it hears: the frequencies found in each sweep and scan, P25 control channels and " +
            "calls, aircraft addresses and callsigns, and each page's capcode and length. Page text is never logged. " +
            "Frequencies can tell where you are, so read the log before you share it. The log keeps about the last 2 MB, " +
            "roughly half an hour with this on. Off, it keeps counts and levels only. With this on, raw I/Q is " +
            "also saved on this phone, to decode again in SDR++, SDRTrunk or dsd-fme: each transmission and P25 call the SDR " +
            "follows, at most ${com.rfsentinel.app.sdr.P25Record.RAW_MAX_S} s and 6 MB each, and once a minute at most a signal " +
            "nothing here could name, from the sweep, the waterfall's Listen, or a burst on the tire sensor and remote bands. A " +
            "WAV with the signal at 0 Hz, I left and Q right, 48 kHz or wider, and a small text file with the time, frequency, " +
            "gain, level and what the decoders said, talkgroup and radio numbers included, never where you were. A recording can hold voices, radio numbers or a " +
            "car sensor's number. The newest ${com.rfsentinel.app.sdr.IqCapture.PER_CHANNEL} of each kind on each channel are " +
            "kept, ${com.rfsentinel.app.sdr.IqCapture.BUDGET shr 20} MB in all at most; recordings from older versions are never removed. " +
            "Each file is named with its frequency.") { Prefs.setSdrLogAll(this, it) }
        box.addView(com.google.android.material.button.MaterialButton(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "Share raw SDR captures"
            setOnClickListener { shareRawSdr() }
        })
        box.toggle("Bias-tee power", Prefs.sdrBiasTee(this),
            "Sends power up the antenna cable for an active antenna or an amplifier. Works on RTL-SDR Blog V3 and V4 dongles, " +
            "the HackRF, and a network SDR whose rtl_tcp supports it. Use it only with an antenna or amplifier made for it: an " +
            "antenna that shorts the cable to ground can damage the SDR. The power goes off when scanning stops.") {
            Prefs.setSdrBiasTee(this, it); com.rfsentinel.app.sdr.SdrRadio.deviceSettingsChanged()
        }
        val hackRfRows = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
        box.toggle("Automatic HackRF gain", Prefs.hackRfAuto(this),
            "Measures what the HackRF's converter receives and settles on the gain that lifts faint signals without overload, for " +
            "each band. It never uses the RF amplifier. Turn it off to set the gain by hand. RTL-SDR dongles aren't affected.") {
            Prefs.setHackRfAuto(this, it); hackRfRows.shownIf(!it)
        }
        box.addView(hackRfRows)
        hackRfRows.shownIf(!Prefs.hackRfAuto(this))
        val connectionBox = box
        box = hackRfRows
        val hackRfNow = Prefs.hackRfManual(this)
        slider(0, 40, hackRfNow.lna, { "HackRF LNA gain: $it dB" }, 8) { Prefs.setHackRfLna(this, it) }
        slider(0, 62, hackRfNow.vga, { "HackRF VGA gain: $it dB" }, 2) { Prefs.setHackRfVga(this, it) }
        box.toggle("HackRF RF amplifier", hackRfNow.amp,
            "Adds about 11 dB right at the antenna, for faint signals far from any transmitter. It takes in everything the antenna " +
            "hears before any filter, so a radio, phone or broadcast tower nearby overloads it and hides what you want to hear. A " +
            "strong transmitter close to the antenna can destroy it for good: that is why the automatic gain never turns it on. Off when scanning stops.") {
            Prefs.setHackRfAmp(this, it)
        }
        box = connectionBox
        box.toggle("Correct the frequency automatically", Prefs.sdrPpmAuto(this),
            "Learns how far off the SDR's crystal is from a P25 control channel, which broadcasts its own exact frequency, and " +
            "corrects every frequency after that. Cheap dongles can be 20 to 50 ppm off, more than a whole radio channel at " +
            "800 MHz; RTL-SDR Blog dongles are within about 1 ppm. Needs the P25 scan ticked and a P25 system in range. " +
            "Each SDR learns its own; after a correction the radio sweep learns the bands again.") {
            Prefs.setSdrPpmAuto(this, it); com.rfsentinel.app.sdr.SdrRadio.deviceSettingsChanged()
        }
        val ppmLabel = box.label("Frequency correction, ppm")
        info(ppmLabel, "The SDR's crystal error in parts per million, taken out of every frequency. Learned automatically when " +
            "that is on, or type it here, from another SDR app's calibration for example. Leave it at 0 if you don't know.",
            "Frequency correction")
        box.addView(android.widget.EditText(this).apply {
            id = View.generateViewId(); ppmLabel.labelFor = id
            val now = Prefs.sdrPpmShown(this@SettingsActivity)
            setText(if (now == 0f) "" else "%.1f".format(java.util.Locale.US, now)); hint = "0"
            isSingleLine = true
            keyListener = android.text.method.DigitsKeyListener.getInstance("0123456789.,-")
            setRawInputType(android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED)
            androidx.core.view.ViewCompat.setImportantForAutofill(this, View.IMPORTANT_FOR_AUTOFILL_NO)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    val t = s?.toString().orEmpty().trim().replace(',', '.')
                    // Half-typed ("-", "1.") or out of range: keep the last good value.
                    val v = if (t.isEmpty()) 0f else t.toFloatOrNull()?.takeIf { kotlin.math.abs(it) <= com.rfsentinel.app.sdr.FreqCorrection.MAX_PPM } ?: return
                    if (v == Prefs.sdrPpmShown(this@SettingsActivity)) return
                    Prefs.setSdrPpm(this@SettingsActivity, v, "")
                    com.rfsentinel.app.sdr.SdrRadio.deviceSettingsChanged(afterTyping = true)
                }
            })
        })
    }

    /** The RadioReference fields, saved (encrypted) when they lose focus and when leaving Settings. */
    private val secretFields = mutableListOf<Pair<android.widget.EditText, String>>()

    private fun saveSecrets() {
        for ((field, key) in secretFields) com.rfsentinel.app.util.SecureStore.put(this, key, field.text.toString().trim())
    }

    /** Settings > Data: the WiGLE account used by "Find on WiGLE" (requested networks, WiFi devices). */
    private fun setupWigleAccount() {
        val box = binding.sectionData
        val button = com.google.android.material.button.MaterialButton(this, null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "WiGLE account"
            setOnClickListener { com.rfsentinel.app.probes.WigleUi.account(this@SettingsActivity) }
        }
        box.addView(infoRow(button, com.rfsentinel.app.probes.WigleUi.PRIVACY, "WiGLE account"),
            box.indexOfChild(binding.importHistoryButton))
    }

    // ---- Live export (Settings > Data) ---------------------------------------------------

    private val liveExportFolder = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) { if (Prefs.liveExportTree(this) == null) binding.liveExportSwitch.isChecked = false; return@registerForActivityResult }
        runCatching {
            contentResolver.takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        Prefs.setLiveExportTree(this, uri.toString())
        com.rfsentinel.app.util.LiveExport.reset()
        updateLiveExportText()
    }

    private fun setupLiveExport() {
        binding.liveExportSwitch.isChecked = Prefs.liveExport(this)
        binding.liveExportSwitch.setOnCheckedChangeListener { _, on ->
            Prefs.setLiveExport(this, on)
            if (on && Prefs.liveExportTree(this) == null) liveExportFolder.launch(null)
            updateLiveExportText()
        }
        binding.liveExportFolderButton.setOnClickListener { liveExportFolder.launch(null) }
        updateLiveExportText()
    }

    private fun updateLiveExportText() {
        val tree = Prefs.liveExportTree(this)?.let { android.net.Uri.parse(it) }
        val folder = tree?.let { runCatching { android.provider.DocumentsContract.getTreeDocumentId(it).substringAfter(':') }.getOrNull() }
        binding.liveExportText.text = when {
            !Prefs.liveExport(this) -> "Off"
            tree == null -> "Choose a folder"
            else -> "Folder: ${folder?.ifEmpty { "storage root" } ?: tree}" +
                com.rfsentinel.app.util.LiveExport.status.takeIf { it.isNotEmpty() }?.let { "\n$it" }.orEmpty()
        }
    }

    /** Settings > Navigation: directions, route preferences, distance units and the places kept for it. */
    private fun setupNavSection() {
        val box = binding.sectionNav

        box.toggle("Spoken directions", Prefs.navVoice(this), "Turn-by-turn directions spoken aloud. Muting them never mutes the detection alerts.") { Prefs.setNavVoice(this, it) }
        box.toggle("Scan when a route starts", Prefs.navStartScan(this),
            "Starts scanning when you start a destination. A scan already running is left alone, and the scan keeps going after you arrive.") { Prefs.setNavStartScan(this, it) }
        box.toggle("Keep the screen on while guiding", Prefs.navKeepScreenOn(this)) { Prefs.setNavKeepScreenOn(this, it) }
        box.toggle("Night map after sunset", Prefs.navAutoNight(this),
            "While guiding, the map turns dark after sunset, worked out on the phone from your position and the time. " +
            "Picking Light map or Dark map in the map's ••• menu keeps that look instead.") { Prefs.setNavAutoNight(this, it) }
        box.addView(infoRow(box.label("Routes avoid").also { box.removeView(it) },
            "Ticking one while you plan a route is remembered here for the next one.\n\n" +
            "Speed cameras and plate readers: routes go round the cameras of the camera map (Known cameras) where there is a way round, " +
            "and each route says what is left on it. The cameras along the route are fetched first if they are not on the phone. " +
            "A camera right at the start or end, or on the only bridge, can't be avoided. A detour can be longer."))
        box.toggle("Tolls", Prefs.navAvoidTolls(this)) { Prefs.setNavAvoidTolls(this, it) }
        box.toggle("Highways", Prefs.navAvoidHighways(this)) { Prefs.setNavAvoidHighways(this, it) }
        box.toggle("Ferries", Prefs.navAvoidFerries(this)) { Prefs.setNavAvoidFerries(this, it) }
        box.toggle("Speed cameras", Prefs.navAvoidSpeedCameras(this)) { Prefs.setNavAvoidSpeedCameras(this, it) }
        box.toggle("Plate readers", Prefs.navAvoidPlateReaders(this)) { Prefs.setNavAvoidPlateReaders(this, it) }

        box.label("Places")
        val places = android.widget.TextView(this).apply { textSize = 14f; alpha = 0.8f }
        fun showPlaces() {
            places.text = "Home: ${Prefs.navHome(this@SettingsActivity)?.name ?: "not set"}\n" +
                "Work: ${Prefs.navWork(this@SettingsActivity)?.name ?: "not set"}\n" +
                "${Prefs.navFavorites(this@SettingsActivity).size} starred · ${Prefs.recentDestinations(this@SettingsActivity).size} recent"
        }
        showPlaces()
        box.addView(places)
        box.addView(com.google.android.material.button.MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Forget saved and recent places"
            setOnClickListener {
                MaterialAlertDialogBuilder(this@SettingsActivity)
                    .setTitle("Forget your places?")
                    .setMessage("Removes Home, Work, starred and recent destinations from this phone.")
                    .setPositiveButton("Forget") { _, _ ->
                        Prefs.clearNavPlaces(this@SettingsActivity); Prefs.clearRecentDestinations(this@SettingsActivity); showPlaces()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        })
    }

    /** Settings > General > Units: metric or imperial for the whole app ([com.rfsentinel.app.util.Units]). */
    private fun setupDeviceUnits() {
        val box = binding.sectionGeneral
        val title = android.widget.TextView(this).apply {
            text = "Units"; textSize = 14f
            setPadding(0, (10 * resources.displayMetrics.density).toInt(), 0, (2 * resources.displayMetrics.density).toInt())
        }
        box.addView(infoRow(title, "Metric or imperial everywhere in the app: how far a device is guessed to be, navigation " +
            "distances and the speedometer, the map's scale, cameras, Waze reports, aircraft and drones, and the car screens. " +
            "Automatic uses imperial where the phone's region drives in miles (US, UK...) and metric elsewhere. Imperial shows " +
            "feet, then miles past 1000 ft. Posted speed limits are shown as signed."))
        val group = android.widget.RadioGroup(this)
        for ((key, text) in listOf("auto" to "Automatic", "m" to "Metric · m, km", "ft" to "Imperial · ft, mi")) {
            group.addView(android.widget.RadioButton(this).apply {
                id = View.generateViewId(); this.text = text; tag = key
                isChecked = Prefs.units(this@SettingsActivity) == key
                minHeight = (48 * resources.displayMetrics.density).toInt() // the same row height as the other choices
            })
        }
        group.setOnCheckedChangeListener { g, id ->
            g.findViewById<View>(id)?.tag?.let { Prefs.setUnits(this, it as String); com.rfsentinel.app.util.Units.apply(this) }
        }
        box.addView(group)
    }

    /** Alerts > Snooze length, under Vibration: how long the toolbar speaker, a notification's Mute and the car's snooze last. */
    private fun setupSnoozeLength() {
        val section = binding.sectionAlerts
        val at = (0 until section.childCount).firstOrNull { i ->
            val v = section.getChildAt(i)
            v === binding.vibrateSwitch || (v as? android.view.ViewGroup)?.indexOfChild(binding.vibrateSwitch)?.let { it >= 0 } == true
        } ?: return
        val choices = Prefs.SNOOZE_CHOICES
        val row = choiceRow("Snooze length", choices.map { "$it min" }, choices.indexOf(Prefs.snoozeMinutes(this))) {
            Prefs.setSnoozeMinutes(this, choices[it])
        }
        section.addView(infoRow(row, "How long a snooze silences the alert sound and voice, like a radar detector's mute: the " +
            "speaker button at the top of the main screen (tap it), Mute on an alert notification, and the car's snooze. " +
            "Alerts still show on screen and in the list while snoozed. Long-press the speaker button for other lengths or " +
            "to mute until you turn the sound back on.", "Snooze length"), at + 1)
        // Under it: what a swipe on a flagged row of the main list does, each side.
        val actions = Prefs.SWIPE_ACTIONS
        for ((i, right) in listOf(true, false).withIndex()) {
            val label = if (right) "Swipe right on an alert" else "Swipe left on an alert"
            val swipe = choiceRow(label, listOf("Mute / unmute", "Hide", "None", "Whitelist", "Watchlist"), actions.indexOf(Prefs.swipeAction(this, right))) {
                Prefs.setSwipeAction(this, right, actions[it])
            }
            section.addView(infoRow(swipe, "What swiping a flagged row of the main list does. Both sides can do the same thing.\n\n" +
                "Mute / unmute: no alerts from it for 30 min, as its mute button; swiped again, alerts are back on.\n\n" +
                "Hide: a flagged device or radio transmission stays listed as an ordinary one, a Waze report or an aircraft " +
                "leaves the list. No alerts from it for 30 min or until the scan stops, then it comes back as it was. " +
                "Undo at the bottom puts it back at once.\n\n" +
                "Whitelist / Watchlist: asks to add the device to your whitelist (never flagged) or watchlist, as on its page. " +
                "Devices only.\n\n" +
                "None: that swipe does nothing. Aircraft and radio rows have no mute: only Hide works on them.", label), at + 2 + i)
        }
    }

    /** A setting's label with a drop-down of [items] on its right (Snooze length, the swipes); [onPick] gets the index. */
    private fun choiceRow(label: String, items: List<String>, selected: Int, onPick: (Int) -> Unit): View {
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = (48 * resources.displayMetrics.density).toInt()
        }
        row.addView(android.widget.TextView(this).apply {
            text = label
            setTextAppearance(android.R.style.TextAppearance_Material_Body1)
        }, android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(androidx.appcompat.widget.AppCompatSpinner(this).apply {
            adapter = android.widget.ArrayAdapter(this@SettingsActivity, android.R.layout.simple_spinner_item, items).also {
                it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setSelection(selected.coerceAtLeast(0))
            contentDescription = label
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) = onPick(position)
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            }
        // Long choices (an adapter's full name): at most half the row. Sized to its longest choice, the spinner squeezed
        // the label to nothing, one letter per line, and the row grew tall and blank.
        }, if (items.any { it.length > 16 }) android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            else android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))
        return row
    }

    /** Map > Re-center after, under Auto-recenter: how long after your last touch the map goes back to you. */
    private var recenterDelay: android.widget.Spinner? = null

    private fun setupRecenterDelay() {
        // Under the Auto-recenter row (with its ⓘ).
        val switchRow = binding.mapAutoRecenterSwitch.parent as? android.view.ViewGroup ?: return
        val section = switchRow.parent as? android.view.ViewGroup ?: return
        val choices = Prefs.RECENTER_CHOICES
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = (48 * resources.displayMetrics.density).toInt()
        }
        row.addView(android.widget.TextView(this).apply {
            text = "Re-center after"
            setTextAppearance(android.R.style.TextAppearance_Material_Body1)
        }, android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        recenterDelay = androidx.appcompat.widget.AppCompatSpinner(this).apply {
            adapter = android.widget.ArrayAdapter(this@SettingsActivity, android.R.layout.simple_spinner_item,
                choices.map { if (it < 60) "$it s" else "${it / 60} min" }).also {
                it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setSelection(choices.indexOf(Prefs.mapRecenterSec(this@SettingsActivity)).coerceAtLeast(0))
            isEnabled = binding.mapAutoRecenterSwitch.isChecked
            contentDescription = "Re-center after"
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                    Prefs.setMapRecenterSec(this@SettingsActivity, choices[position])
                }
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            }
        }
        row.addView(recenterDelay)
        section.addView(infoRow(row, "After you pan or zoom the map while driving, it goes back to following you once you " +
            "haven't touched it for this long. Turn Auto-recenter off to leave it where you put it.", "Re-center after"),
            section.indexOfChild(switchRow) + 1)
    }

    /** Settings > Map: what the map shows (moved here from the map's menu). Saved as you switch. */
    private fun setupMapSection() {
        setupMapProvider()
        setupMapZoom()
        setupMapTilt()
        binding.mapMarkerButton.text = com.rfsentinel.app.ui.MarkerPicker.summary(this) + "  ▾"
        binding.mapMarkerButton.setOnClickListener {
            com.rfsentinel.app.ui.MarkerPicker.show(this) { binding.mapMarkerButton.text = com.rfsentinel.app.ui.MarkerPicker.summary(this) + "  ▾" }
        }
        binding.mapKnownCamerasSwitch.isChecked = Prefs.showKnownAlpr(this)
        binding.mapKnownCamerasSwitch.setOnCheckedChangeListener { _, on -> Prefs.setShowKnownAlpr(this, on) }
        binding.mapAutoRecenterSwitch.isChecked = Prefs.mapAutoRecenter(this)
        binding.mapAutoRecenterSwitch.setOnCheckedChangeListener { _, on -> Prefs.setMapAutoRecenter(this, on); recenterDelay?.isEnabled = on }
        binding.mapSpeedometerSwitch.isChecked = Prefs.mapSpeedometer(this)
        binding.mapSpeedLimitLiveSwitch.isChecked = Prefs.mapSpeedLimitLive(this)
        binding.mapSpeedLimitLiveSwitch.isEnabled = binding.mapSpeedometerSwitch.isChecked
        binding.mapSpeedometerSwitch.setOnCheckedChangeListener { _, on ->
            Prefs.setMapSpeedometer(this, on); binding.mapSpeedLimitLiveSwitch.isEnabled = on
        }
        binding.mapSpeedLimitLiveSwitch.setOnCheckedChangeListener { _, on ->
            Prefs.setMapSpeedLimitLive(this, on)
            if (on) com.rfsentinel.app.util.Online.ask(this, com.rfsentinel.app.util.Online.Service.NAV)
            if (!on) com.rfsentinel.app.nav.SpeedLimits.Live.reset()
        }
        binding.mapTowersSwitch.bindLive(Prefs.showCellTowers(this)) { Prefs.setShowCellTowers(this, it) }
        binding.mapCctvSwitch.isChecked = Prefs.showCctv(this)
        binding.mapCctvPrivateSwitch.isChecked = Prefs.cctvPrivate(this)
        binding.mapCctvPrivateSwitch.isEnabled = binding.mapCctvSwitch.isChecked
        binding.mapCctvSwitch.setOnCheckedChangeListener { _, on ->
            Prefs.setShowCctv(this, on)
            binding.mapCctvPrivateSwitch.isEnabled = on
        }
        binding.mapCctvPrivateSwitch.setOnCheckedChangeListener { _, on -> Prefs.setCctvPrivate(this, on) }
        binding.mapTracesButton.setOnClickListener {
            startActivity(Intent(this, com.rfsentinel.app.ui.TripsActivity::class.java))
        }
        binding.mapDeleteCamerasButton.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Delete downloaded cameras?")
                .setMessage("Removes the saved plate, speed, red-light and CCTV cameras. They download again as you use the map.")
                .setPositiveButton("Delete") { _, _ ->
                    // Stop a running download first, or it would put cameras back afterwards.
                    com.rfsentinel.app.alpr.DeflockBulk.cancel()
                    com.rfsentinel.app.alpr.AlprStore.clear(this)
                    com.rfsentinel.app.alpr.CctvStore.clear(this)
                    // A running scan drops the deleted cameras from its warnings too.
                    if (com.rfsentinel.app.service.ScanForegroundService.isRunning) runCatching {
                        startService(Intent(this, com.rfsentinel.app.service.ScanForegroundService::class.java)
                            .setAction(com.rfsentinel.app.service.ScanForegroundService.ACTION_REFRESH_LOCATION))
                    }
                    Toast.makeText(this, "Downloaded cameras deleted", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    /** Settings > Map > 3D view angle: how far the driving view leans back (flatter = more overhead, steeper = further down the road). */
    private fun setupMapTilt() {
        binding.map3dTiltSlider.setLabelFormatter { "${it.toInt()}°" }
        binding.map3dTiltSlider.addOnChangeListener { _, v, fromUser ->
            if (!fromUser) return@addOnChangeListener
            Prefs.setMap3dTilt(this, v.toDouble()); showMapTilt(v.toDouble())
        }
        refreshMapTilt()
    }

    /** The slider reaches as far as the chosen map tilts: 60° on OpenFreeMap, 85° on Mapbox. */
    private fun refreshMapTilt() {
        val max = com.rfsentinel.app.ui.MapEngine.chosen(this).maxTilt
        val t = Prefs.map3dTilt(this).coerceAtMost(max)
        binding.map3dTiltSlider.valueTo = max.toFloat()
        binding.map3dTiltSlider.value = (Math.round(t / 5) * 5).toFloat() // the slider crashes on a value off its step
        showMapTilt(t)
    }

    private fun showMapTilt(t: Double) {
        val what = when { t < 15 -> "top-down"; t <= 40 -> "flatter, more overhead"; t <= 55 -> "balanced, like Waze"; else -> "steep: far down the road" }
        binding.map3dTiltText.text = "3D view angle: ${t.toInt()}° · $what"
    }

    /** Settings > Map > Default zoom: how close the map follows you (the "Waze-like" button is the default). */
    private fun setupMapZoom() {
        fun show(z: Double) {
            val what = when {
                z <= 15.25 -> "wide: a neighbourhood"
                z <= 16.25 -> "a few blocks"
                z <= 17.25 -> "street level, close to Waze"
                else -> "very close: the next intersection"
            }
            binding.mapZoomText.text = "Default zoom: ${"%.2f".format(java.util.Locale.US, z).trimEnd('0').trimEnd('.')} · $what"
        }
        val z = Prefs.mapDefaultZoom(this)
        // The slider counts quarter levels (58 = 14.5 ... 74 = 18.5): whole numbers, no rounding errors.
        binding.mapZoomSlider.value = Math.round(z * 4).toFloat(); show(z)
        binding.mapZoomSlider.setLabelFormatter { "%.2f".format(java.util.Locale.US, it / 4.0).trimEnd('0').trimEnd('.') }
        binding.mapZoomSlider.addOnChangeListener { _, v, fromUser ->
            if (!fromUser) return@addOnChangeListener
            Prefs.setMapDefaultZoom(this, v / 4.0); show(v / 4.0)
        }
        binding.mapZoomReset.setOnClickListener {
            Prefs.setMapDefaultZoom(this, Prefs.MAP_ZOOM_WAZE)
            binding.mapZoomSlider.value = (Prefs.MAP_ZOOM_WAZE * 4).toFloat(); show(Prefs.MAP_ZOOM_WAZE)
        }
    }

    /** Settings > Map > Map: OpenFreeMap or Mapbox (the open maps follow it when you're back). */
    private fun setupMapProvider() {
        val btn = binding.mapProviderButton
        fun show() { btn.text = com.rfsentinel.app.ui.MapEngine.chosen(this).label.substringBefore(" (") + "  ▾" }
        show()
        // Built here, not in the XML: the Settings binding is at Java's parameter limit.
        if (com.rfsentinel.app.ui.MapboxSupport.INCLUDED) (btn.parent as android.view.ViewGroup).let { box ->
            box.addView(com.google.android.material.button.MaterialButton(this, null, android.R.attr.borderlessButtonStyle).apply {
                text = "Your Mapbox token"
                setOnClickListener { editMapboxToken { show(); refreshMapTilt() } }
            }, box.indexOfChild(btn) + 1)
        }
        btn.setOnClickListener {
            val all = com.rfsentinel.app.ui.MapEngine.Provider.entries
            if (!com.rfsentinel.app.ui.MapboxSupport.INCLUDED) {
                Toast.makeText(this, "Mapbox isn't available in this build", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!com.rfsentinel.app.ui.MapEngine.mapboxAvailable(this)) {
                editMapboxToken { show(); refreshMapTilt() }
                return@setOnClickListener
            }
            val current = all.indexOf(com.rfsentinel.app.ui.MapEngine.chosen(this))
            MaterialAlertDialogBuilder(this)
                .setTitle("Map provider")
                .setSingleChoiceItems(all.map { it.label }.toTypedArray(), current) { d, which ->
                    Prefs.setMapProvider(this, all[which].key)
                    show()
                    refreshMapTilt()
                    d.dismiss()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    /** Settings › Map › Your Mapbox token: a free public token (pk.…) from account.mapbox.com, kept encrypted on the phone. */
    private fun editMapboxToken(done: () -> Unit) {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val own = com.rfsentinel.app.util.SecureStore.get(this, "mapbox_token").orEmpty()
        val input = android.widget.EditText(this).apply {
            setText(own)
            hint = "pk.…"
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            androidx.core.view.ViewCompat.setImportantForAutofill(this, View.IMPORTANT_FOR_AUTOFILL_NO)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Your Mapbox token")
            .setForm(android.widget.FrameLayout(this).apply { setPadding(pad, 0, pad, 0); addView(input) },
                (if (com.rfsentinel.app.ui.MapEngine.mapboxRefused) "Mapbox refused the map this time. " else "") +
                "Make a free account at account.mapbox.com, copy your default public token, which starts with pk., and paste it here. " +
                "Leave it empty to use the built-in one.")
            .setPositiveButton("Save") { _, _ ->
                val t = input.text.toString().trim()
                if (t.isNotEmpty() && !t.startsWith("pk.")) {
                    Toast.makeText(this, "That isn't a public token: it starts with pk.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                com.rfsentinel.app.ui.MapEngine.setMapboxToken(this, t)
                if (t.isNotEmpty()) Prefs.setMapProvider(this, com.rfsentinel.app.ui.MapEngine.Provider.MAPBOX.key)
                done()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showNote(view: android.widget.TextView?, text: String) {
        view ?: return
        view.text = text
        view.shownIf(text.isNotBlank())
    }

    /**
     * How long ordinary devices stay in the list and radar after they're last heard
     * (favourite ones always stay 3 minutes). Saved as you slide.
     */
    /** True while the "Test intro" button's intro plays. */
    private var introTesting = false

    private val detectorEffectNames = arrayOf(
        "By strength (1 strong, 2 probable, 3 weak, 4 following)",
        "Effect 1", "Effect 2", "Effect 3", "Effect 4"
    )

    private fun updateDetectorEffectButton() {
        binding.detectorEffectButton.text = "Detector sound effect: " +
            detectorEffectNames[Prefs.detectorEffect(this)].substringBefore(" (")
    }

    /** Pick the radar-detector sound effect; each choice plays as a preview. */
    private fun chooseDetectorEffect() {
        var picked = Prefs.detectorEffect(this)
        MaterialAlertDialogBuilder(this)
            .setTitle("Detector sound effect")
            .setSingleChoiceItems(detectorEffectNames, picked) { _, which ->
                picked = which
                com.rfsentinel.app.util.AlertPlayer.previewEffect(this, which)
            }
            .setPositiveButton("Save") { _, _ ->
                Prefs.setDetectorEffect(this, picked)
                updateDetectorEffectButton()
            }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { com.rfsentinel.app.util.AlertPlayer.stopPreview(false) }
            .show()
    }

    private fun addLiveWindowSliders() {
        fun slider(
            label: (Int) -> String, from: Int, to: Int, value: Int,
            info: String = "How long a device stays in the list and radar after it was last heard. " +
                "Favourite devices always stay 3 minutes.",
            step: Int = 5,
            unit: (Int) -> String = { "$it s" },
            title: String = "Out of range",
            save: (Int) -> Unit
        ): Pair<com.google.android.material.slider.Slider, android.widget.TextView> {
            val text = android.widget.TextView(this).apply {
                textSize = 14f
                setPadding(0, (10 * resources.displayMetrics.density).toInt(), 0, 0)
                this.text = label(value)
            }
            binding.sectionScanning.addView(infoRow(text, info, title))
            val s = com.google.android.material.slider.Slider(this).apply {
                valueFrom = from.toFloat(); valueTo = to.toFloat(); stepSize = step.toFloat()
                this.value = (value - value % step).coerceIn(from, to).toFloat()
                setLabelFormatter { unit(it.toInt()) }
                contentDescription = label(value)
                addOnChangeListener { _, v, fromUser ->
                    if (!fromUser) return@addOnChangeListener
                    save(v.toInt()); text.text = label(v.toInt())
                }
            }
            binding.sectionScanning.addView(s)
            return s to text
        }
        slider({ "Bluetooth: off the list after $it s" }, 5, 180, Prefs.liveBleSec(this)) {
            Prefs.setLiveBleSec(this, it)
        }
        slider({ if (it == 0) "Bluetooth signal bars: normal" else "Bluetooth signal bars: +$it dB" }, 0, 30, Prefs.btBarBoost(this),
            "Bluetooth devices send weaker than WiFi, so even one right next to you can show 3 bars. This fills the " +
                "bars on Bluetooth rows sooner. Only the bars change: the dBm shown, the distance and the alerts stay the same. " +
                "All 4 bars light from about -39 dBm, so +10 dB lights them from -49 dBm.",
            step = 2, unit = { "+$it dB" }, title = "Bluetooth signal bars") {
            Prefs.setBtBarBoost(this, it)
        }
        // Below 30 s only with "Wi-Fi scan throttling" off in Developer options (see updateWifiSliderMin).
        liveWifiSlider = slider(wifiLabel, Prefs.minLiveWifiSec(this), 180, Prefs.liveWifiSec(this)) {
            Prefs.setLiveWifiSec(this, it)
        }
        slider({ "External hardware: off the list after $it s" }, 5, 180, Prefs.liveExternalSec(this),
            "How long a device heard only by an ESP32 board or a USB WiFi adapter stays in the list and radar after it " +
                "was last heard. Favourite devices always stay 3 minutes.") {
            Prefs.setLiveExternalSec(this, it)
        }
        val meshTime = { sec: Int -> if (sec < 60) "$sec s" else if (sec % 60 == 0) "${sec / 60} min" else "${sec / 60} min ${sec % 60} s" }
        slider({ "Other Sentinels and remote boards: off the list after ${meshTime(it)}" }, 30, 960, Prefs.liveMeshSec(this),
            "How long a device another Sentinel sent over the Meshtastic mesh or the internet relay stays in the list and " +
                "radar after it arrived. Over the internet relay a phone repeats each device it still hears every 20 s, " +
                "so any time works. An RFS-32 board on its own sends less often, every 5 min unless you chose another time: its devices " +
                "stay until its next sends could be here, even with a shorter time here. Over the mesh LoRa has little air time: the sender goes through every device it hears in " +
                "turn, flagged ones first, one packet per send interval, so with many devices a short time can empty the list " +
                "between repeats. The sender's own setting changes nothing " +
                "here. Flagged, favourite and following devices stay longer.", 30, meshTime) {
            Prefs.setLiveMeshSec(this, it)
        }
    }

    private val wifiLabel = { s: Int -> "WiFi: off the list after $s s" }
    private var liveWifiSlider: Pair<com.google.android.material.slider.Slider, android.widget.TextView>? = null

    /** The WiFi slider goes down to 5 s while scan throttling is off (the user may be back from Developer options). */
    private fun updateWifiSliderMin() {
        val (slider, text) = liveWifiSlider ?: return
        val min = Prefs.minLiveWifiSec(this)
        if (slider.valueFrom.toInt() == min) return
        if (slider.value < min) slider.value = min.toFloat()
        slider.valueFrom = min.toFloat()
        // Back to the chosen value when throttling goes off again ([Prefs.liveWifiSec] keeps it).
        slider.value = (Prefs.liveWifiSec(this).let { it - it % 5 }).coerceIn(min, 180).toFloat()
        text.text = wifiLabel(slider.value.toInt())
    }

    /**
     * Under a category's switch: a chip per way it alerts you (the same chips as a watchlist entry's), on unless you
     * turn it off. Opened by the category's ▾ ([fold]); saved at once.
     */
    private fun addCategoryAlertChips(c: Category, sw: SwitchMaterial, fold: android.widget.TextView) {
        val dp = resources.displayMetrics.density
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding((24 * dp).toInt(), 0, 0, (4 * dp).toInt())
        }
        val own = Prefs.categoryThreshold(this, c)
        val level = choiceRow("Alert from", listOf("Alerts setting", "Weak", "Probable", "Strong only"),
            when { own == null -> 0; own < 50 -> 1; own < 80 -> 2; else -> 3 }) {
            Prefs.setCategoryThreshold(this, c, listOf(null, 0, 50, 80)[it])
        }
        box.addView(level)
        info(level, "How sure a match must be before this category alerts you. \"Alerts setting\" follows Settings › Alerts & sound; " +
            "pick Weak, Probable or Strong only to set this category on its own. Weaker matches are still listed.", "Alert from")
        box.addView(android.widget.TextView(this).apply {
            text = "Alerts you with"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.text_caption))
            setTextColor(com.google.android.material.color.MaterialColors.getColor(this, android.R.attr.textColorSecondary))
        })
        box.addView(alertKindChips(Prefs.categoryAlertsOff(this, c), Prefs.hasRadarTicks(c), "${sw.contentDescription ?: sw.text}") {
            Prefs.setCategoryAlertsOff(this, c, it)
        })
        binding.categoryContainer.addView(box)
        folds[sw] = Fold(sw, fold).also { it.add(box) }
    }

    /** A chip per way of alerting (Beep only with [beep]), ticked when it is on; [save] gets the ones turned off. */
    private fun alertKindChips(off: Set<com.rfsentinel.app.data.AlertKind>, beep: Boolean, what: String,
                               save: (Set<com.rfsentinel.app.data.AlertKind>) -> Unit) =
        com.google.android.material.chip.ChipGroup(this).apply {
            chipSpacingHorizontal = dp(6); chipSpacingVertical = 0
            var now = off
            com.rfsentinel.app.data.AlertKind.entries.forEach { kind ->
                if (kind == com.rfsentinel.app.data.AlertKind.BEEP && !beep) return@forEach
                addView(com.rfsentinel.app.ui.FitChip(this@SettingsActivity).apply {
                    text = kind.label; isCheckable = true
                    com.rfsentinel.app.ui.ChipStyle.apply(this)
                    isChecked = kind !in now
                    contentDescription = "${kind.label} alerts for $what"
                    setOnClickListener {
                        now = if (isChecked) now - kind else now + kind
                        save(now)
                    }
                })
            }
        }

    private val folds = HashMap<SwitchMaterial, Fold>()

    /** A category's ▾ and what it opens: its alert chips, then its own settings (aircraft, Waze). */
    private inner class Fold(val sw: SwitchMaterial, val arrow: android.widget.TextView) {
        private var open = false
        private val panels = mutableListOf<View>()
        init {
            arrow.setOnClickListener { open = !open; show() }
            // Turning on a category that has its own settings opens them.
            sw.onToggle { on -> if (on && panels.size > 1) open = true; show() }
        }
        fun add(panel: View) { panels += panel; show() }
        /** Search only looks at what's shown: while searching, a category's own settings show, folded or not (not its chips). */
        fun searching(on: Boolean) { show(); if (on) panels.drop(1).forEach { it.shownIf(sw.isChecked) } }
        private fun show() {
            panels.forEach { it.shownIf(open && sw.isChecked) }
            arrow.text = if (open) "▴" else "▾"
            // Off: nothing to open, but the slot stays so the switches line up.
            arrow.visibility = if (sw.isChecked) View.VISIBLE else View.INVISIBLE
            arrow.contentDescription = "Options for ${sw.contentDescription ?: sw.text}, ${if (open) "expanded" else "collapsed"}"
        }
    }

    /** Aircraft alert distance (1-20 km), search radius (10-50 km) and the feed status, under the aircraft switch. */
    private fun addAircraftControls(sw: SwitchMaterial) {
        val dp = resources.displayMetrics.density
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding((24 * dp).toInt(), 0, 0, (6 * dp).toInt())
        }
        box.addView(detectRow(SwitchMaterial(this).apply {
            text = "Online aircraft feeds"; isChecked = Prefs.aircraftOnline(this@SettingsActivity)
            setOnCheckedChangeListener { _, v -> Prefs.setAircraftOnline(this@SettingsActivity, v); if (v) com.rfsentinel.app.util.Online.ask(this@SettingsActivity, com.rfsentinel.app.util.Online.Service.AIRCRAFT) }
        }, "Asks adsb.fi / adsb.lol for aircraft near a position rounded to about 1 km. Turn off to use only " +
            "the aircraft your RTL-SDR hears itself (Settings › Hardware › RTL-SDR radio › ADS-B aircraft receiver): nothing leaves the phone."))
        box.addView(detectRow(SwitchMaterial(this).apply {
            text = "Alert for circling aircraft"; isChecked = Prefs.aircraftCircling(this@SettingsActivity)
            setOnCheckedChangeListener { _, v -> Prefs.setAircraftCircling(this@SettingsActivity, v) }
        }, "Police and government aircraft within the alert distance always alert. Turn this on to also hear about any other aircraft " +
            "circling within it (news, training, survey and unlisted police flights orbit too). Off: they're only listed and logged."))
        fun kmSlider(label: String, about: String, km: Int, from: Int, to: Int, step: Int,
                     format: (Int) -> String = { com.rfsentinel.app.util.Units.km(it) }, save: (Int) -> Unit) {
            val text = android.widget.TextView(this).apply { textSize = 12f; alpha = 0.75f }
            fun show(v: Int) { text.text = "$label ${format(v)}" }
            show(km)
            box.addView(text)
            box.addView(com.google.android.material.slider.Slider(this).apply {
                valueFrom = from.toFloat(); valueTo = to.toFloat(); stepSize = step.toFloat()
                value = (km - km % step).coerceIn(from, to).toFloat()
                contentDescription = about
                setLabelFormatter { format(it.toInt()) }
                addOnChangeListener { _, v, fromUser ->
                    if (!fromUser) return@addOnChangeListener
                    save(v.toInt())
                    show(v.toInt())
                }
            })
        }
        kmSlider("Alert for aircraft within", "Aircraft alert distance in kilometres", Prefs.aircraftAlertKm(this), 1, 20, 1) {
            Prefs.setAircraftAlertKm(this, it)
        }
        kmSlider("Look for aircraft within", "Aircraft search radius in kilometres", Prefs.aircraftRadiusKm(this), 10, 50, 5) {
            Prefs.setAircraftRadiusKm(this, it)
        }
        kmSlider("Refresh online aircraft every", "Online aircraft refresh in seconds", Prefs.aircraftPollSec(this),
            Prefs.AIRCRAFT_POLL_MIN, Prefs.AIRCRAFT_POLL_MAX, 5, { "$it s" }) { Prefs.setAircraftPollSec(this, it) }
        aircraftStatusText = android.widget.TextView(this).apply { textSize = 12f; alpha = 0.75f }
        box.addView(aircraftStatusText)
        showNote(aircraftStatusText, com.rfsentinel.app.online.OnlineWatch.aircraftStatus)
        binding.categoryContainer.addView(box)
        folds[sw]?.add(box)
    }

    /**
     * Waze police reports: off by default, enabled only after the use-at-your-own-risk
     * warning is accepted; the user's OpenWeb Ninja key is kept encrypted (SecureStore).
     */
    private fun addWazeControls(sw: SwitchMaterial) {
        val dp = resources.displayMetrics.density
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding((24 * dp).toInt(), 0, 0, (8 * dp).toInt())
        }
        box.addView(infoRow(android.widget.TextView(this).apply { text = "Source"; textSize = 12f; alpha = 0.75f },
            "OpenWeb Ninja: your own API key; Waze never sees you. It doesn't offer traffic jams as alerts.\n\n" +
            "Waze direct: free and live, no key. Uses an anonymous Waze account on this phone and sends a position rounded to 1 km to Waze."))
        val ninjaBtn = android.widget.RadioButton(this).apply { id = View.generateViewId(); text = "OpenWeb Ninja" }
        val directBtn = android.widget.RadioButton(this).apply { id = View.generateViewId(); text = "Waze direct" }
        val backendGroup = android.widget.RadioGroup(this).apply { addView(ninjaBtn); addView(directBtn) }
        box.addView(backendGroup)
        // Two independent ranges (both backends): how close a report must be to alert, and how far the map shows them.
        // The alert range steps through fixed distances, from 100 m up.
        val steps = Prefs.WAZE_ALERT_STEPS_M
        val alertText = android.widget.TextView(this).apply { textSize = 12f; alpha = 0.75f }
        fun showAlert(m: Int) { alertText.text = "Alert when a report is within ${Prefs.formatRange(m)}" }
        val alertNow = Prefs.wazeAlertM(this)
        showAlert(alertNow)
        box.addView(alertText)
        val fastText = android.widget.TextView(this).apply { textSize = 12f; alpha = 0.75f }
        fun showFast(m: Int) { fastText.text = "On highways, alert within ${Prefs.formatRange(m)}" }
        lateinit var fastSlider: Slider
        box.addView(slider(0, steps.lastIndex, steps.indexOf(alertNow).coerceAtLeast(0), description = "Waze alert distance",
            format = { Prefs.formatRange(steps[it]) }) {
            Prefs.setWazeAlertM(this, steps[it])
            showAlert(steps[it])
            // Follows this one until it is set on its own.
            val fast = Prefs.wazeFastAlertM(this)
            fastSlider.value = steps.indexOf(fast).coerceAtLeast(0).toFloat()
            showFast(fast)
        })
        val fastNow = Prefs.wazeFastAlertM(this)
        showFast(fastNow)
        box.addView(infoRow(fastText, "At highway speed a report comes up sooner, so a longer distance gives more warning.", "Highway distance"))
        fastSlider = slider(0, steps.lastIndex, steps.indexOf(fastNow).coerceAtLeast(0), description = "Waze alert distance on highways",
            format = { Prefs.formatRange(steps[it]) }) {
            Prefs.setWazeFastAlertM(this, steps[it])
            showFast(steps[it])
        }
        box.addView(fastSlider)
        val viewText = TextView(this).apply { textSize = 12f; alpha = 0.75f }
        fun showView(km: Int) { viewText.text = "Show reports on the map within ${com.rfsentinel.app.util.Units.km(km)}" }
        showView(Prefs.wazeViewKm(this))
        box.addView(viewText)
        box.addView(slider(1, 20, Prefs.wazeViewKm(this), description = "Waze map view range in kilometres",
            format = { com.rfsentinel.app.util.Units.km(it) }) {
            Prefs.setWazeViewKm(this, it)
            showView(it)
        })
        // How often Waze is asked. Each backend has its own steps; only the chosen backend's slider shows.
        fun intervalBlock(direct: Boolean): android.widget.LinearLayout {
            val steps = if (direct) Prefs.WAZE_DIRECT_INTERVALS_S else Prefs.WAZE_NINJA_INTERVALS_S
            val col = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
            val text = android.widget.TextView(this).apply { textSize = 12f; alpha = 0.75f }
            val hint = android.widget.TextView(this).apply { textSize = 12f; alpha = 0.75f }
            fun show(sec: Int) {
                text.text = "Check for new reports every ${Prefs.formatInterval(sec)}"
                hint.text = when {
                    !direct -> "OpenWeb Ninja bills every check (about half a cent each on pay-as-you-go, check your plan): ${3600 / sec} an hour at this setting."
                    sec < 60 -> "Fresher reports, but your position goes to Waze more often."
                    sec > 90 -> "Over 90 s Waze ends the session in between, so each check logs in again (more data)."
                    else -> ""
                }
                hint.shownIf(hint.text.isNotEmpty())
            }
            val now = Prefs.wazeIntervalS(this, direct)
            show(now)
            col.addView(text)
            col.addView(slider(0, steps.lastIndex, steps.indexOf(now).coerceAtLeast(0), description = "How often to check Waze",
                format = { Prefs.formatInterval(steps[it]) }) {
                Prefs.setWazeIntervalS(this, direct, steps[it])
                show(steps[it])
            })
            col.addView(hint)
            return col
        }
        val directInterval = intervalBlock(true)
        val ninjaInterval = intervalBlock(false)
        box.addView(directInterval)
        box.addView(ninjaInterval)
        // Behaviour switches: each has a line under it saying what it does.
        box.toggle("Slower when parked, faster on fast roads", Prefs.wazeAdaptive(this),
            "Parked for 90 s: checks run 4 times less often. Over 80 km/h: twice as often (Waze direct only).") { Prefs.setWazeAdaptive(this, it) }
        box.toggle("Only alert for reports ahead of me", Prefs.wazeAheadOnly(this),
            "While you drive, only reports on the road you're on, ahead of you, alert, flash or speak - checked on the map's " +
                "roads, so one on a parallel road, a cross street, an overpass or behind you stays quiet (it stays on the list, " +
                "marked \"not on your way\" unless you hide them below). While you are being guided to a destination the route " +
                "decides: only reports on the part of it still ahead count, round corners too. Where the map can't tell yet, " +
                "reports behind you stay quiet. Parked, or before you've driven off, there is no \"ahead\" yet, so reports " +
                "stay quiet until you move.") { Prefs.setWazeAheadOnly(this, it) }
        box.toggle("Hide reports that aren't on my way", Prefs.wazeHideOffWay(this),
            "With the switch above on, a report behind you, on another street or off your route is left off the list (the map " +
                "still shows it). Off: it stays listed, quiet, marked \"not on your way\".") { Prefs.setWazeHideOffWay(this, it) }
        box.toggle("Call out again as I get closer", Prefs.wazeApproach(this),
            "Speaks at 1 km, 500 m and 200 m when voice alerts are on, or in the car.") { Prefs.setWazeApproach(this, it) }
        // What to watch (ticked) and what an alert of that kind does (the menu beside it).
        box.addView(android.widget.TextView(this).apply { text = "What to alert on, and how loud"; textSize = 12f; alpha = 0.75f })
        val levels = com.rfsentinel.app.online.WazePolice.Level.entries
        for (t in com.rfsentinel.app.online.WazePolice.Type.entries) {
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            row.addView(com.google.android.material.checkbox.MaterialCheckBox(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                text = t.label
                isChecked = t.name in Prefs.wazeTypes(this@SettingsActivity)
                setOnCheckedChangeListener { _, on ->
                    val now = Prefs.wazeTypes(this@SettingsActivity).toMutableSet()
                    if (on) now.add(t.name) else now.remove(t.name)
                    if (now.isEmpty()) { isChecked = true; return@setOnCheckedChangeListener } // keep at least one
                    Prefs.setWazeTypes(this@SettingsActivity, now)
                }
            })
            row.addView(spinner(levels.map { it.label }, Prefs.wazeLevel(this, t).ordinal, "What a ${t.label.lowercase()} alert does") {
                Prefs.setWazeLevel(this, t, levels[it])
            })
            box.addView(row)
        }
        val forgetBtn = android.widget.Button(this).apply {
            text = "Forget Waze account"
            setOnClickListener {
                com.rfsentinel.app.online.wazert.WazeRtFetcher.forgetStoredAccount(this@SettingsActivity)
                android.widget.Toast.makeText(this@SettingsActivity, "Waze account forgotten; a new one is made on the next poll", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        val directBox = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(forgetBtn)
        }
        box.addView(directBox)
        wazeKeyInput = android.widget.EditText(this).apply {
            hint = "OpenWeb Ninja API key"
            isSingleLine = true
            androidx.core.view.ViewCompat.setImportantForAutofill(this, View.IMPORTANT_FOR_AUTOFILL_NO)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(com.rfsentinel.app.util.SecureStore.get(this@SettingsActivity, com.rfsentinel.app.online.OnlineWatch.WAZE_KEY_NAME).orEmpty())
        }
        box.addView(wazeKeyInput)
        fun showBackend(direct: Boolean) {
            wazeKeyInput?.shownIf(!direct)
            directInterval.shownIf(direct)
            ninjaInterval.shownIf(!direct)
            directBox.shownIf(direct)
        }
        val directNow = Prefs.wazeBackend(this) == Prefs.WAZE_DIRECT
        backendGroup.check(if (directNow) directBtn.id else ninjaBtn.id)
        showBackend(directNow)
        backendGroup.setOnCheckedChangeListener { _, id ->
            if (id == directBtn.id) {
                if (Prefs.wazeDirectAccepted(this)) { Prefs.setWazeBackend(this, Prefs.WAZE_DIRECT); showBackend(true) }
                else {
                    backendGroup.check(ninjaBtn.id)
                    MaterialAlertDialogBuilder(this)
                        .setTitle("Waze direct: use at your own risk")
                        .setMessage(WAZE_DIRECT_WARNING)
                        .setPositiveButton("I understand, use direct") { _, _ ->
                            Prefs.setWazeDirectAccepted(this, true)
                            Prefs.setWazeBackend(this, Prefs.WAZE_DIRECT)
                            backendGroup.check(directBtn.id)
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            } else { Prefs.setWazeBackend(this, Prefs.WAZE_NINJA); showBackend(false) }
        }
        wazeStatusText = android.widget.TextView(this).apply { textSize = 12f; alpha = 0.75f }
        box.addView(wazeStatusText)
        showNote(wazeStatusText, com.rfsentinel.app.online.OnlineWatch.wazeStatus)
        box.addView(android.widget.Button(this).apply {
            text = "Waze status"
            setOnClickListener { com.rfsentinel.app.ui.WazeUi.openStatus(this@SettingsActivity) }
        })
        binding.categoryContainer.addView(box)
        folds[sw]?.add(box)
        sw.onToggle { on ->
            if (on && !Prefs.wazeReady(this)) {
                sw.isChecked = false
                val direct = Prefs.wazeBackend(this) == Prefs.WAZE_DIRECT
                MaterialAlertDialogBuilder(this)
                    .setTitle("Waze reports: use at your own risk")
                    .setMessage(if (direct) WAZE_DIRECT_WARNING else WAZE_WARNING)
                    .setPositiveButton("I understand, enable") { _, _ ->
                        Prefs.setWazeAccepted(this, true)
                        if (direct) Prefs.setWazeDirectAccepted(this, true)
                        sw.isChecked = true
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    private fun updateBannerButtons() {
        binding.bannerClearButton.isEnabled = ThemeManager.hasGlobalBanner(this)
    }

    /** The built-in themes, then your own (long-press one to edit it), then the buttons to make or import one. */
    private fun buildThemeList() {
        binding.themeGroup.removeAllViews()
        val current = ThemeManager.current(this)
        val custom = ThemeManager.custom(this)
        fun choice(title: String, checked: Boolean, selected: () -> Boolean, choose: () -> Unit) = RadioButton(this).apply {
            id = View.generateViewId()
            text = title
            isChecked = checked
            setOnCheckedChangeListener { _, checked ->
                if (checked && !selected()) {
                    resumeScroll = binding.root.scrollY
                    choose()
                    recreate()
                }
            }
        }.also { binding.themeGroup.addView(it) }
        ThemeManager.builtIn.forEach { theme ->
            choice(theme.title, theme == current, { theme == ThemeManager.current(this) }) { ThemeManager.set(this, theme) }
        }
        CustomThemes.all(this).forEach { theme ->
            choice(theme.name, current == ThemeManager.AppTheme.CUSTOM && custom?.id == theme.id,
                { ThemeManager.current(this) == ThemeManager.AppTheme.CUSTOM && ThemeManager.custom(this)?.id == theme.id }) {
                ThemeManager.setCustom(this, theme.id)
            }.setOnLongClickListener { editTheme(theme.id); true }
        }
    }

    private fun editTheme(id: String?) {
        startActivity(Intent(this, com.rfsentinel.app.ui.ThemeMakerActivity::class.java).apply { if (id != null) putExtra(com.rfsentinel.app.ui.ThemeMakerActivity.EXTRA_ID, id) })
    }

    private val themeFilePicker = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        ThemeImport.open(this, uri) { resumeScroll = binding.root.scrollY; recreate() }
    }

    private fun setupThemeButtons() {
        val box = binding.sectionAppearance
        val at = box.indexOfChild(binding.themeGroup) + 1
        val row = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
        fun btn(text: String, onClick: () -> Unit) = com.google.android.material.button.MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            this.text = text; setOnClickListener { onClick() }
        }.also { row.addView(it, android.widget.LinearLayout.LayoutParams(-1, -2)) }
        // The themes' descriptions, in the ⓘ of a "Theme" label above the list.
        val themesInfo = ThemeManager.builtIn.joinToString("\n\n") { t ->
            t.title + ": " + t.description +
                if (t == ThemeManager.AppTheme.MATERIAL_YOU && !ThemeManager.isDynamicColorAvailable) " (this phone: standard Material 3 colours)" else ""
        } + "\n\nYour own themes are listed after these: long-press one to edit it."
        box.addView(infoRow(android.widget.TextView(this).apply {
            text = "Theme"; setPadding(0, (10 * resources.displayMetrics.density).toInt(), 0, 0); textSize = 14f
        }, themesInfo), at - 1)
        btn("Create a custom theme...") { editTheme(null) }
        btn("Edit a theme...") {
            val all = CustomThemes.all(this)
            if (all.isEmpty()) Toast.makeText(this, "You have no custom themes yet", Toast.LENGTH_SHORT).show()
            else MaterialAlertDialogBuilder(this).setTitle("Edit which theme?")
                .setItems(all.map { it.name }.toTypedArray()) { _, i -> editTheme(all[i].id) }.show()
        }
        btn("Import a theme file...") { themeFilePicker.launch(arrayOf("application/json", "text/plain", "*/*")) }
        info(row.getChildAt(0), "Make your own theme: colours, font, banner, header and map marker. Export it as a file to share it.")
        box.addView(row, at + 1)
        setupScreenStyle()
    }

    /** Per screen: the visual style (gauges, bars, charts) or the plain list it had before. */
    private fun setupScreenStyle() {
        val box = binding.sectionAppearance
        val dp = resources.displayMetrics.density
        box.addView(infoRow(android.widget.TextView(this).apply {
            text = "Screen style"; setPadding(0, (14 * dp).toInt(), 0, 0); textSize = 14f
        }, "On: the screen shows gauges, signal bars and charts.\n\nOff: the plain text list it had before.\n\n" +
            "Each of these screens also has a list / visual button at the top to switch it there."))
        com.rfsentinel.app.ui.VisualMode.Screen.values().forEach { s ->
            box.addView(SwitchMaterial(this).apply {
                text = s.label
                isChecked = com.rfsentinel.app.ui.VisualMode.on(this@SettingsActivity, s)
                setOnCheckedChangeListener { _, on -> com.rfsentinel.app.ui.VisualMode.set(this@SettingsActivity, s, on) }
            }, android.widget.LinearLayout.LayoutParams(-1, -2))
        }
    }

    override fun onDestroy() {
        com.rfsentinel.app.esp.EspBoards.onStatusChanged = null
        com.rfsentinel.app.sdr.Uniden.onStatusChanged = null
        com.rfsentinel.app.esp.OuiSpyBle.onStatusChanged = null
        com.rfsentinel.app.esp.MeshBle.onStatusChanged = null
        com.rfsentinel.app.esp.SentinelBoard.onStatusChanged = null
        com.rfsentinel.app.esp.RadarDetector.onStatusChanged = null
        stopObservingPrefetch?.invoke()
        stopObservingDeflock?.invoke()
        super.onDestroy()
    }

    /** True once the screen shows the saved values, so leaving it can save them back. */
    private var loaded = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.getInt(KEY_OWN_SOUND)?.let { ownSoundFor = com.rfsentinel.app.util.OwnSounds.Level.entries[it] }
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        // The search field stays pinned above the pages.
        val page = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            // The page holds focus, so opening Settings doesn't pop the keyboard up.
            isFocusableInTouchMode = true
            addView(searchBar())
            addView(binding.root, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(page)
        page.applySystemBarInsets()
        page.requestFocus()
        title = "Settings"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        // Appearance: applied immediately (the screen restyles itself).
        buildThemeList()
        setupThemeButtons()

        resumeScroll?.let { y ->
            binding.root.post {
                if (isFinishing || isDestroyed) return@post
                binding.root.scrollTo(0, y)
                resumeScroll = null
            }
        }

        binding.runSetupButton.setOnClickListener {
            startActivity(android.content.Intent(this, com.rfsentinel.app.ui.SetupActivity::class.java))
            finish()
        }
        binding.bannerPickButton.setOnClickListener { bannerPicker.launch("image/*") }
        binding.bannerClearButton.setOnClickListener {
            ThemeManager.clearBanner(this)
            updateBannerButtons()
            Toast.makeText(this, "Banner removed", Toast.LENGTH_SHORT).show()
        }
        updateBannerButtons()

        // Scanning
        binding.bleSwitch.isChecked = Prefs.bleEnabled(this)
        binding.wifiSwitch.isChecked = Prefs.wifiEnabled(this)
        binding.wifiBandGroup.checkIndex(Prefs.wifiBand(this).ordinal)
        binding.wifiRawGroup.checkIndex(Prefs.wifiRaw(this).ordinal)
        binding.scanModeGroup.checkIndex(SCAN_MODES.indexOf(Prefs.bleScanMode(this)).coerceAtLeast(0))
        binding.bleEaseSwitch.isChecked = Prefs.bleEaseForAudio(this)
        binding.blePassiveSwitch.isChecked = Prefs.blePassive(this)
        binding.blePassiveSwitch.shownIf(com.rfsentinel.app.service.BleScanEngine.passiveSupported())
        binding.bleScreenOffAllSwitch.isChecked = Prefs.bleScreenOffAll(this)
        binding.bleScreenOffAllSwitch.shownIf(android.os.Build.VERSION.SDK_INT >= 33)
        binding.intervalInput.setText((Prefs.scanIntervalMs(this) / 1000).toString())
        binding.wifiThrottleButton.setOnClickListener { openWifiThrottleSetting() }
        binding.disable2gButton.setOnClickListener {
            val opened = runCatching { startActivity(Intent(Settings.ACTION_NETWORK_OPERATOR_SETTINGS)) }.isSuccess ||
                runCatching { startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) }.isSuccess
            Toast.makeText(
                this,
                if (opened) "Look for \"Allow 2G\" and turn it off (on some phones: SIMs > your SIM)"
                else "Open Settings > Network > SIMs and turn off \"Allow 2G\"",
                Toast.LENGTH_LONG
            ).show()
        }
        binding.cellSecurityButton.setOnClickListener {
            // The Cellular security page (Android 15+); else the general security page.
            val opened = runCatching { startActivity(Intent("android.settings.CELLULAR_NETWORK_SECURITY")) }.isSuccess ||
                runCatching { startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }.isSuccess
            Toast.makeText(
                this,
                if (opened) "Look for Cellular security > Network notifications (Android 15+ only)"
                else "Open Settings > Security & privacy > More security & privacy > Cellular security",
                Toast.LENGTH_LONG
            ).show()
        }
        updateWifiThrottleHint()
        addLiveWindowSliders()
        binding.bootSwitch.isChecked = Prefs.autoStartOnBoot(this)
        binding.bootSwitch.setOnCheckedChangeListener { _, on -> if (on) offerBackgroundLocation() }
        binding.carAutoSwitch.isChecked = Prefs.carAutoStart(this)
        binding.carAutoSwitch.setOnCheckedChangeListener { _, on ->
            if (on && Prefs.carDevices(this).isEmpty()) chooseCarDevices()
            if (on) offerBackgroundLocation()
        }
        binding.carRecordSwitch.isChecked = Prefs.carAutoRecord(this)
        binding.carRecordSwitch.setOnCheckedChangeListener { _, on ->
            if (on && Prefs.carDevices(this).isEmpty()) chooseCarDevices()
        }
        binding.carStopWaitSwitch.isChecked = Prefs.carStopWait(this)
        binding.carDevicesButton.setOnClickListener { chooseCarDevices() }
        updateCarDevicesText()
        binding.carMusicSwitch.isChecked = Prefs.carMusic(this)
        binding.carMusicSwitch.setOnCheckedChangeListener { _, on ->
            if (on && Prefs.carMusicApp(this) == null) chooseMusicApp()
            else if (on && Prefs.carDevices(this).isEmpty()) chooseCarDevices()
            updateMusicButton()
        }
        binding.carMusicButton.setOnClickListener { chooseMusicApp() }
        updateMusicButton()
        binding.batteryButton.setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                .onFailure { Toast.makeText(this, "Open Android Settings > Apps > RF Sentinel > Battery", Toast.LENGTH_LONG).show() }
        }

        // Categories
        for (c in Category.entries) {
            val (short, more) = splitTitle(c.title)
            val sw = SwitchMaterial(this).apply {
                text = short
                isChecked = Prefs.categoryEnabled(this@SettingsActivity, c)
            }
            val details = listOfNotNull(more, if (c == Category.POLICE_REPORT) WAZE_WARNING_SHORT else null).joinToString("\n\n")
            val fold = foldIcon()
            binding.categoryContainer.addView(detectRow(sw, details.ifEmpty { null }, short, fold))
            categorySwitches[c] = sw
            switchWas[sw] = sw.isChecked
            addCategoryAlertChips(c, sw, fold)
            if (c == Category.TRACKER) {
                airTagSwitch = SwitchMaterial(this).apply {
                    text = "Exclude Apple AirTags"
                    isChecked = Prefs.excludeAirTags(this@SettingsActivity)
                    isEnabled = sw.isChecked
                }
                sw.onToggle { on -> airTagSwitch?.isEnabled = on }
                binding.categoryContainer.addView(detectRow(airTagSwitch!!).apply {
                    setPadding((24 * resources.displayMetrics.density).toInt(), 0, 0, 0)
                })
            }
            if (c == Category.ALPR) addCameraControls(sw)
            if (c == Category.AIRCRAFT) addAircraftControls(sw)
            if (c == Category.POLICE_REPORT) addWazeControls(sw)
        }
        val enabledPresets = OuiWatchlist.getEnabledPresets(this)
        presetSwitches().forEach { (key, control) ->
            control.isChecked = key in enabledPresets
            if (key == "france" || key == "germany") control.setOnCheckedChangeListener { _, on ->
                if (on) com.rfsentinel.app.ui.RegionNotice.show(this, key)
            }
        }

        // Alerts
        val threshold = Prefs.alertThreshold(this)
        binding.thresholdGroup.checkIndex(when {
            threshold >= 80 -> 2
            threshold >= 50 -> 1
            else -> 0
        })
        binding.soundSwitch.isChecked = Prefs.soundEnabled(this)
        binding.soundSameLevelSwitch.bindLive(Prefs.soundSameLevel(this)) { Prefs.setSoundSameLevel(this, it) }
        binding.alertVolumeGroup.checkIndex(Prefs.alertVolume(this).ordinal)
        // Each choice plays the alert sound at that volume.
        binding.alertVolumeGroup.setOnCheckedChangeListener { g, _ ->
            Prefs.setAlertVolume(this, Prefs.AlertVolume.entries[g.checkedIndex.coerceAtLeast(0)])
            com.rfsentinel.app.util.AlertPlayer.previewEffect(this, Prefs.detectorEffect(this))
        }
        fun soundLabel(percent: Int) = "Alert sound loudness: $percent%"
        binding.alertSoundSlider.value = (Prefs.alertSoundPercent(this) / 5 * 5).toFloat()
        binding.alertSoundLabel.text = soundLabel(Prefs.alertSoundPercent(this))
        binding.alertSoundSlider.setLabelFormatter { "${it.toInt()}%" }
        binding.alertSoundSlider.clearOnChangeListeners()
        binding.alertSoundSlider.addOnChangeListener { _, v, fromUser ->
            binding.alertSoundLabel.text = soundLabel(v.toInt())
            if (fromUser) Prefs.setAlertSoundPercent(this, v.toInt())
        }
        binding.alertSoundSlider.clearOnSliderTouchListeners()
        binding.alertSoundSlider.addOnSliderTouchListener(object : com.google.android.material.slider.Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: com.google.android.material.slider.Slider) {}
            override fun onStopTrackingTouch(slider: com.google.android.material.slider.Slider) =
                com.rfsentinel.app.util.AlertPlayer.testSound(this@SettingsActivity)
        })
        binding.radarTopGroup.checkIndex(if (Prefs.radarNorthUp(this)) 1 else 0)
        binding.radarDotsGroup.checkIndex(if (Prefs.radarSpinDots(this)) 1 else 0)
        binding.radarNamesSwitch.isChecked = Prefs.radarNames(this)
        binding.radarSweepSwitch.isChecked = Prefs.radarSweepLine(this)
        binding.vibrateSwitch.isChecked = Prefs.vibrateEnabled(this)
        binding.carMessagesSwitch.isChecked = Prefs.carMessages(this)
        setupSnoozeLength()
        binding.radarBeepSwitch.isChecked = Prefs.radarBeep(this)
        addLocateFeedback()
        binding.usbQuickClearSwitch.isChecked = Prefs.usbQuickClear(this)
        binding.detectorSoundSwitch.isChecked = Prefs.detectorSound(this)
        binding.startupSweepSwitch.isChecked = Prefs.startupSweep(this)
        binding.gpsVoiceSwitch.isChecked = Prefs.gpsVoice(this)
        binding.scanIntroSwitch.isChecked = Prefs.scanIntro(this)
        updateDetectorEffectButton()
        binding.detectorEffectButton.isEnabled = binding.detectorSoundSwitch.isChecked
        binding.detectorSoundSwitch.setOnCheckedChangeListener { _, on -> binding.detectorEffectButton.isEnabled = on }
        binding.detectorEffectButton.setOnClickListener { chooseDetectorEffect() }
        binding.ownSoundsButton.setOnClickListener { chooseOwnSounds() }
        info(binding.ownSoundsButton, "A sound file of yours for each kind of alert, copied into the app and played instead of the beeps or " +
            "the detector effect. Short ones work best: a sound is cut after 5 seconds, and spoken alerts wait for it. " +
            "The loudness and volume settings above apply to it too.")
        binding.testIntroButton.setOnClickListener {
            introTesting = com.rfsentinel.app.util.AlertPlayer.testIntro(this) {
                introTesting = false
                binding.testIntroButton.text = "Test intro"
            }
            binding.testIntroButton.text = if (introTesting) "Stop intro" else "Test intro"
        }
        binding.voiceSwitch.isChecked = Prefs.voiceEnabled(this)
        binding.shortVoiceSwitch.isChecked = Prefs.shortVoice(this)
        binding.voiceSsidSwitch.isChecked = Prefs.voiceSsid(this)
        setupVoiceControls()
        binding.discreetSwitch.isChecked = Prefs.discreetMode(this)
        binding.fullscreenSwitch.isChecked = Prefs.fullscreen(this)
        binding.fullscreenSwitch.setOnCheckedChangeListener { _, on ->
            Prefs.setFullscreen(this, on)
            (application as com.rfsentinel.app.RFSentinelApp).applyFullscreen(this) // right away
        }
        // Built here, not in the XML: the Settings binding is at Java's parameter limit.
        (binding.listSizeGroup.parent as android.view.ViewGroup).let { box ->
            val sw = SwitchMaterial(this).apply {
                text = "Status colours"
                bindLive(Prefs.statusColours(this@SettingsActivity)) { Prefs.setStatusColours(this@SettingsActivity, it) }
            }
            box.addView(sw, box.indexOfChild(binding.listSizeGroup) + 1)
            info(sw, "A box on each flagged row while it's in range: green far, yellow nearby, orange close, red very close, " +
                "and CLOSING when its signal is rising fast. Signal strength only roughly tells distance, so take it as a hint. " +
                "Alert rows still flash as before.")
        }
        binding.listSizeGroup.checkIndex(Prefs.listSize(this).ordinal)
        binding.listSizeGroup.setOnCheckedChangeListener { group, _ ->
            Prefs.ListSize.entries.getOrNull(group.checkedIndex)?.let { Prefs.setListSize(this, it) }
        }
        binding.rotationGroup.checkIndex(Prefs.rotation(this).ordinal)
        binding.rotationGroup.setOnCheckedChangeListener { group, _ ->
            Prefs.Rotation.entries.getOrNull(group.checkedIndex)?.let { Prefs.setRotation(this, it) }
            (application as com.rfsentinel.app.RFSentinelApp).applyOrientation(this) // turns right away
        }
        binding.floatingMapSwitch.isChecked = Prefs.floatingMap(this) && Settings.canDrawOverlays(this)
        binding.floatingMapSwitch.setOnCheckedChangeListener { sw, on ->
            if (on && !Settings.canDrawOverlays(this)) {
                sw.isChecked = false
                com.rfsentinel.app.ui.OverlayPermission.ask(this, "floating map", "come back and switch the map on")
            }
        }
        binding.bubbleSwitch.isChecked = Prefs.threatBubble(this) && Settings.canDrawOverlays(this)
        val bubbleSizeText = findViewById<android.widget.TextView>(R.id.bubbleSizeText)
        val bubbleSizeSlider = findViewById<com.google.android.material.slider.Slider>(R.id.bubbleSizeSlider)
        fun showBubbleSize(dp: Int) { bubbleSizeText.text = "Bubble size: ${dp * 100 / Prefs.BUBBLE_DP}%" }
        bubbleSizeSlider.value = Prefs.threatBubbleDp(this).toFloat(); showBubbleSize(Prefs.threatBubbleDp(this))
        bubbleSizeSlider.setLabelFormatter { "${it.toInt() * 100 / Prefs.BUBBLE_DP}%" }
        bubbleSizeSlider.addOnChangeListener { _, v, fromUser ->
            if (!fromUser) return@addOnChangeListener
            Prefs.setThreatBubbleDp(this, v.toInt()); showBubbleSize(v.toInt())
            com.rfsentinel.app.ui.ThreatBubble.relayout(this)
        }
        findViewById<android.view.View>(R.id.bubbleResetButton).setOnClickListener {
            com.rfsentinel.app.ui.ThreatBubble.resetPosition(this)
            android.widget.Toast.makeText(this, "Bubble back at the top left", android.widget.Toast.LENGTH_SHORT).show()
        }
        binding.bubbleSwitch.setOnCheckedChangeListener { sw, on ->
            if (on && !Settings.canDrawOverlays(this)) {
                sw.isChecked = false
                com.rfsentinel.app.ui.OverlayPermission.ask(this, "floating bubble", "come back and switch the bubble on")
            }
        }
        binding.dedupeInput.setText((Prefs.dedupeWindowMs(this) / 60000).toString())

        // Location
        binding.followSwitch.isChecked = Prefs.followerAlerts(this)
        binding.placeWatchSwitch.isChecked = Prefs.placeWatch(this)
        updateTrackerIgnoreText()
        updateEspStatus()
        com.rfsentinel.app.esp.EspBoards.onStatusChanged = { runOnUiThread { updateEspStatus() } }
        com.rfsentinel.app.sdr.Uniden.onStatusChanged = { runOnUiThread { updateEspStatus() } }
        com.rfsentinel.app.esp.OuiSpyBle.onStatusChanged = { runOnUiThread { updateEspStatus() } }
        com.rfsentinel.app.esp.MeshBle.onStatusChanged = { runOnUiThread { updateEspStatus() } }
        com.rfsentinel.app.esp.SentinelBoard.onStatusChanged = { runOnUiThread { updateEspStatus() } }
        com.rfsentinel.app.esp.RadarDetector.onStatusChanged = { runOnUiThread { updateEspStatus() } }
        binding.ouiSpyButton.setOnClickListener { pairOuiSpy() }
        binding.meshRadioButton.setOnClickListener { pairMeshRadio() }
        binding.boardFlashButton.setOnClickListener { startActivity(Intent(this, com.rfsentinel.app.ui.BoardFlashActivity::class.java)) }
        binding.ouiSpyEnginesButton.setOnClickListener { chooseOuiSpyEngines() }
        binding.linkButton.setOnClickListener { startActivity(Intent(this, com.rfsentinel.app.ui.SentinelLinkActivity::class.java)) }
        binding.linkSaveSwitch.isChecked = Prefs.saveLinked(this)
        binding.linkSaveSwitch.setOnCheckedChangeListener { _, on -> Prefs.setSaveLinked(this, on) }
        binding.linkWifiShareSwitch.isChecked = Prefs.linkWifiShare(this)
        binding.linkWifiShareSwitch.setOnCheckedChangeListener { _, on -> Prefs.setLinkWifiShare(this, on) }
        binding.usbWifiLogButton.setOnClickListener { pickHardwareLog() }
        binding.allLogsButton.setOnClickListener { exportAllHardwareLogs() }
        // FOSS build: an adapter waiting for its chip firmware asks to download it.
        binding.usbWifiText.setOnClickListener { com.rfsentinel.app.usb.FirmwarePrompt.show(this) { updateEspStatus() } }
        binding.usbBtText.setOnClickListener { com.rfsentinel.app.usb.FirmwarePrompt.show(this) { updateEspStatus() } }
        if (intent.getBooleanExtra(com.rfsentinel.app.usb.FirmwarePrompt.EXTRA, false)) {
            intent.removeExtra(com.rfsentinel.app.usb.FirmwarePrompt.EXTRA)
            com.rfsentinel.app.usb.FirmwarePrompt.show(this) { updateEspStatus() }
        }
        binding.pcapButton.setOnClickListener { togglePcap() }
        binding.pcapShareButton.setOnClickListener { sharePcap() }
        updatePcap()
        binding.trackerIgnoreButton.setOnClickListener {
            com.rfsentinel.app.data.TrackerMutes.clear(this)
            Prefs.setTrackerFollowPausedUntil(this, 0L)
            updateTrackerIgnoreText()
            Toast.makeText(this, "Tracker warnings back to normal", Toast.LENGTH_SHORT).show()
        }
        binding.followMinutesInput.setText(Prefs.followMinMinutes(this).toString())
        placeFields.forEach { (key, field) -> field.setText(Prefs.placeWatchValue(this, key).toString()) }
        binding.placeWatchOptions.shownIf(binding.placeWatchSwitch.isChecked)
        binding.placeWatchSwitch.onToggle { binding.placeWatchOptions.shownIf(it) }
        binding.followMetersInput.setText(Prefs.followMinMeters(this).toString())
        binding.gpsSwitch.isChecked = Prefs.gpsTaggingEnabled(this)
        binding.pinpointSwitch.isChecked = Prefs.pinpointFlagged(this)
        binding.pinpointAlertsSwitch.isChecked = Prefs.pinpointAlertsOnly(this)
        binding.autoRecordSwitch.isChecked = Prefs.autoRecordTrace(this)
        binding.traceEveryPingSwitch.isChecked = Prefs.traceEveryPing(this)
        binding.ouiSpyRelaySwitch.isChecked = Prefs.ouiSpyRelayAll(this)
        binding.ouiSpyPhoneBleSwitch.isChecked = Prefs.ouiSpyPhoneBle(this)
        binding.screenModeGroup.checkIndex(Prefs.screenMode(this).ordinal)
        binding.knownAlprSwitch.isChecked = Prefs.knownAlprAlerts(this)
        binding.cellChangeSwitch.isChecked = Prefs.cellChangeAlerts(this)
        binding.speedCameraSwitch.isChecked = Prefs.speedCameraAlerts(this)
        binding.autoCamerasSwitch.isChecked = Prefs.autoCameras(this)
        binding.autoCamerasSwitch.setOnCheckedChangeListener { _, on -> if (on) com.rfsentinel.app.util.Online.ask(this, com.rfsentinel.app.util.Online.Service.CAMERAS) }
        setupMapSection()
        setupNavSection()
        setupDeviceUnits()
        setupRadioSection()
        setupLiveExport()
        setupWigleAccount()
        addDetails()
        setupRecenterDelay()
        binding.hideTrustedSwitch.isChecked = Prefs.hideWhitelisted(this)
        binding.hideTrustedSwitch.setOnCheckedChangeListener { _, on -> Prefs.setHideWhitelisted(this, on) }
        binding.usbLightSwitch.isChecked = Prefs.usbAdapterLight(this)
        binding.usbLightSwitch.setOnCheckedChangeListener { _, on ->
            Prefs.setUsbAdapterLight(this, on)
            com.rfsentinel.app.usb.Rtl8821auMonitor.lightEnabled = on // live, also while scanning
        }
        binding.usbBtSwitch.isChecked = Prefs.usbBluetooth(this)
        binding.usbBtSwitch.setOnCheckedChangeListener { _, on ->
            Prefs.setUsbBluetooth(this, on)
            com.rfsentinel.app.usb.UsbBluetooth.settingChanged(this) // starts or stops it live while scanning
            updateEspStatus()
        }
        binding.usbLogAllSwitch.isChecked = Prefs.usbWifiLogAll(this)
        binding.usbLogAllSwitch.setOnCheckedChangeListener { _, on ->
            Prefs.setUsbWifiLogAll(this, on)
            com.rfsentinel.app.usb.UsbWifi.logAll = on // live, also while scanning
        }
        usbV2xSwitch.isChecked = Prefs.usbV2x(this)
        usbV2xSwitch.setOnCheckedChangeListener { _, on ->
            Prefs.setUsbV2x(this, on)
            com.rfsentinel.app.usb.Rtl8822buMonitor.v2xOn = on // live, also while scanning
        }
        mt7921FwSwitch.isChecked = Prefs.mt7921NewFw(this)
        mt7921FwSwitch.setOnCheckedChangeListener { _, on ->
            val missing = if (on) com.rfsentinel.app.usb.Firmware.missing(this, com.rfsentinel.app.usb.Firmware.MT7961_NEWER) else emptyList()
            if (missing.isEmpty()) Prefs.setMt7921NewFw(this, on)
            else com.rfsentinel.app.usb.FirmwarePrompt.offer(this, "newer MT7921AU", missing,
                "Experimental: a newer firmware from the adapter's maker. The usual one is used if it doesn't start.") { here ->
                Prefs.setMt7921NewFw(this, here)
                mt7921FwSwitch.isChecked = here
            }
        }
        binding.rtl5gSwitch.isChecked = Prefs.rtl8821au5g(this)
        binding.rtl5gSwitch.setOnCheckedChangeListener { _, on -> Prefs.setRtl8821au5g(this, on) }
        binding.autoUpdateSwitch.isChecked = Prefs.autoUpdateCheck(this)
        binding.prereleaseSwitch.isChecked = Prefs.updatePrereleases(this)
        fun showRadius(km: Int) {
            binding.cameraRadiusText.text = "Download radius: ${com.rfsentinel.app.util.Units.km(km)}"
            binding.prefetchCamerasButton.text = "Download cameras around me"
        }
        Prefs.cameraRadiusKm(this).let { km -> binding.cameraRadiusSlider.value = ((km + 5) / 10 * 10).coerceIn(10, 200).toFloat(); showRadius(km) }
        binding.cameraRadiusSlider.setLabelFormatter { com.rfsentinel.app.util.Units.km(it.toInt()) }
        binding.cameraRadiusSlider.addOnChangeListener { _, value, fromUser ->
            if (!fromUser) return@addOnChangeListener
            Prefs.setCameraRadiusKm(this, value.toInt())
            showRadius(value.toInt())
        }
        binding.prefetchCamerasButton.setOnClickListener { com.rfsentinel.app.alpr.CameraPrefetch.start(this) }
        updateIgnoredCamerasText()
        binding.ignoredCamerasButton.setOnClickListener {
            com.rfsentinel.app.alpr.IgnoredCameras.clear(this)
            updateIgnoredCamerasText()
            Toast.makeText(this, "Every camera alerts again", Toast.LENGTH_SHORT).show()
        }
        stopObservingPrefetch = com.rfsentinel.app.alpr.CameraPrefetch.observe { s ->
            val located = com.rfsentinel.app.alpr.CameraPrefetch.canRun(this)
            binding.prefetchCamerasButton.isEnabled = located &&
                s !is com.rfsentinel.app.alpr.CameraPrefetch.State.Locating && s !is com.rfsentinel.app.alpr.CameraPrefetch.State.Downloading
            binding.prefetchCamerasText.text = com.rfsentinel.app.ui.cameraPrefetchText(s, located)
        }
        binding.deflockButton.setOnClickListener { com.rfsentinel.app.alpr.DeflockBulk.start(this) }
        setupExcam()
        setupRadarDetector()
        setupBoardRelay()
        setupPages()
        // Where you were, else the page another screen asked for, else the first page.
        savedInstanceState?.getStringArrayList(KEY_TRAIL)?.filter { it in pages }?.let { trail += it }
        val asked = intent.getStringExtra(EXTRA_SECTION)
        if (trail.isEmpty()) trail += pageOf(asked) ?: HOME
        showPage()
        // A group further down its page: brought into view.
        if (savedInstanceState == null) blocks[asked]?.takeIf { it.key in current.blocks.drop(1) }?.let { b ->
            binding.root.post { if (!isDestroyed) binding.root.scrollTo(0, b.row.top) }
        }
        loaded = true
    }

    private lateinit var excamButton: android.widget.Button
    private lateinit var excamText: TextView

    /** Known cameras › Import an ExCam camera file. Built here, not in the XML: the Settings binding is at Java's parameter limit. */
    private fun setupExcam() {
        val box = binding.deflockText.parent as android.view.ViewGroup
        excamButton = com.google.android.material.button.MaterialButton(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "Import an ExCam camera file"
        }
        excamText = TextView(this, null, 0, R.style.SettingsLabel).apply {
            setPadding(paddingLeft, 0, paddingRight, paddingBottom)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.text_caption))
            text = com.rfsentinel.app.alpr.ExcamImport.describe(this@SettingsActivity) ?: ""
        }
        box.addView(excamButton, box.indexOfChild(binding.deflockText) + 1)
        box.addView(excamText, box.indexOfChild(excamButton) + 1)
        info(excamButton, "ExCam is an open camera-database format (.xz or plain JSON lines). Its speed, red-light, " +
            "average-speed and plate cameras warn like the OpenStreetMap ones, also offline. A link file is followed: its newest " +
            "database is fetched now and weekly on Wi-Fi, and its server sees your IP address. Delete downloaded cameras leaves imported ones; tap this again to remove them.")
        excamButton.setOnClickListener {
            val pick = { excamPicker.launch(arrayOf("*/*")) }
            if (com.rfsentinel.app.alpr.ExcamImport.describe(this) == null) pick()
            else MaterialAlertDialogBuilder(this)
                .setTitle("ExCam cameras")
                .setMessage(com.rfsentinel.app.alpr.ExcamImport.describe(this))
                .setPositiveButton("Replace") { _, _ -> pick() }
                .setNeutralButton("Remove") { _, _ ->
                    com.rfsentinel.app.alpr.ExcamImport.remove(this)
                    excamText.text = ""
                    refreshCameraWarnings()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        stopObservingDeflock = com.rfsentinel.app.alpr.DeflockBulk.observe { s ->
            binding.deflockButton.isEnabled = !com.rfsentinel.app.alpr.DeflockBulk.isRunning
            val last = Prefs.deflockUpdated(this)
            binding.deflockText.text = when (s) {
                is com.rfsentinel.app.alpr.DeflockBulk.State.Downloading ->
                    "Downloading · ${s.detail.ifEmpty { "${s.done}/${s.total} regions" }} · ${s.found} plate cameras so far"
                is com.rfsentinel.app.alpr.DeflockBulk.State.CheckingExtras ->
                    "${s.cameras} plate cameras saved · checking OpenStreetMap for more (up to 45 s)..."
                is com.rfsentinel.app.alpr.DeflockBulk.State.Done ->
                    "${s.cameras} plate cameras saved - they work offline and refresh weekly on Wi-Fi."
                is com.rfsentinel.app.alpr.DeflockBulk.State.Failed -> s.reason
                else -> if (last > 0) "Last downloaded " +
                    android.text.format.DateUtils.getRelativeTimeSpanString(last) + "; refreshes weekly on Wi-Fi."
                else "From DeFlock's OpenStreetMap snapshot"
            }
        }

        // Data
        binding.retentionInput.setText(Prefs.retentionDays(this).toString())
        binding.exportAllButton.setOnClickListener { com.rfsentinel.app.util.Exporter.showExportMenu(this) }
        binding.importHistoryButton.setOnClickListener {
            startActivity(Intent(this, com.rfsentinel.app.ui.DeviceHistoryActivity::class.java)
                .putExtra(com.rfsentinel.app.ui.DeviceHistoryActivity.EXTRA_IMPORT, true))
        }
        binding.backupSettingsButton.setOnClickListener { backupPicker.launch(com.rfsentinel.app.util.SettingsBackup.fileName()) }
        binding.restoreSettingsButton.setOnClickListener { restorePicker.launch(arrayOf("application/json", "text/plain", "*/*")) }
        // Lists, tools & about (moved here from the main screen's menu).
        binding.openWatchlistButton.setOnClickListener { startActivity(Intent(this, com.rfsentinel.app.ouilist.OuiListActivity::class.java)) }
        binding.openWhitelistButton.setOnClickListener { startActivity(Intent(this, com.rfsentinel.app.whitelist.WhitelistActivity::class.java)) }
        binding.ignoredSsidsButton.setOnClickListener { editIgnoredSsids() }
        updateIgnoredSsidsButton()
        binding.checkUpdateButton.setOnClickListener { com.rfsentinel.app.util.UpdateChecker.check(this) }
        // Built here, not in the layout: its binding class is at Java's 255-parameter limit.
        val online = com.google.android.material.button.MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Online services"
            setOnClickListener { com.rfsentinel.app.util.Online.askAll(this@SettingsActivity) }
        }
        (binding.checkUpdateButton.parent as android.view.ViewGroup).let { p ->
            p.addView(online, p.indexOfChild(binding.checkUpdateButton) + 1, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        onlineButton = online
        info(online, "Which services may contact their servers: map tiles, road ahead, camera locations, aircraft overhead, " +
            "flight restrictions, the cell tower database, search and routes. Each is off until you allow it; the server sees your IP " +
            "address and what the service needs (named in the list). Nothing about your scans is sent.")
        binding.aboutButton.setOnClickListener { com.rfsentinel.app.ui.AboutDialog.show(this) }
        binding.feedbackButton.setOnClickListener { com.rfsentinel.app.ui.AboutDialog.feedback(this) }
        binding.exportCrashLogButton.setOnClickListener { com.rfsentinel.app.util.CrashLog.share(this) }
        binding.clearCrashLogButton.setOnClickListener {
            com.rfsentinel.app.util.CrashLog.clear(this)
            Toast.makeText(this, "Crash log cleared", Toast.LENGTH_SHORT).show()
        }
        binding.forgetHistoryButton.setOnClickListener {
            confirm("Forget device history?", "New/returning status, detect counts and the cell towers remembered for the fake-cell checks start over. Favorites, devices you named or noted, and your photos are kept.") {
                lifecycleScope.launch {
                    AppDatabase.getInstance(this@SettingsActivity).knownDeviceDao().clearNonFavorites()
                    AppDatabase.getInstance(this@SettingsActivity).deviceDetailsDao().pruneOrphans()
                    com.rfsentinel.app.service.CellMonitor.forget(this@SettingsActivity)
                    com.rfsentinel.app.service.CellTowerStore.forget(this@SettingsActivity)
                    Toast.makeText(this@SettingsActivity, "Device history cleared", Toast.LENGTH_SHORT).show()
                }
            }
        }
        binding.clearLogButton.setOnClickListener {
            confirm("Clear match history?", "Deletes every logged match. Export first if you need a copy.") {
                lifecycleScope.launch {
                    AppDatabase.getInstance(this@SettingsActivity).detectionDao().clearAll()
                    com.rfsentinel.app.data.AlertLog.clear(this@SettingsActivity)
                    Toast.makeText(this@SettingsActivity, "Match history cleared", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(com.rfsentinel.app.usb.FirmwarePrompt.EXTRA, false))
            com.rfsentinel.app.usb.FirmwarePrompt.show(this) { updateEspStatus() }
    }

    override fun onResume() {
        super.onResume()
        updateLinkStatus()
        // Back from the theme maker: its themes may have changed.
        if (loaded) buildThemeList()
        updatePcap()
        updateUsbPickers()
        refreshLinks()
        // The user may be coming back from Developer options.
        updateWifiThrottleHint()
        showNote(aircraftStatusText, com.rfsentinel.app.online.OnlineWatch.aircraftStatus)
        showNote(wazeStatusText, com.rfsentinel.app.online.OnlineWatch.wazeStatus)
    }

    private fun updateWifiThrottleHint() {
        updateWifiSliderMin()
        val throttled = Prefs.wifiScanThrottled(this)
        binding.wifiThrottleText.text = if (throttled)
            "Android throttles WiFi scans: under 30 s is wasted unless you turn it off"
        else
            "Scan throttling is off: down to 5 s works"
        binding.wifiThrottleButton.shownIf(throttled)
    }

    /**
     * Opens Developer options scrolled to "Wi-Fi scan throttling", highlighted (Settings'
     * fragment-args key; ignored on phones that don't support it, which just open the
     * list). If they aren't unlocked yet, opens About phone instead and says how.
     */
    private fun openWifiThrottleSetting() {
        val devEnabled = runCatching {
            Settings.Global.getInt(contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) != 0
        }.getOrDefault(false)
        if (devEnabled && runCatching {
                startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                    .putExtra(":settings:fragment_args_key", "wifi_scan_throttling")
                    .putExtra(":settings:show_fragment_args",
                        android.os.Bundle().apply { putString(":settings:fragment_args_key", "wifi_scan_throttling") }))
            }.isSuccess
        ) {
            Toast.makeText(this, "Turn off the highlighted \"Wi-Fi scan throttling\"", Toast.LENGTH_LONG).show()
            return
        }
        // Explain first, then open About phone: a dialog shown behind it would go unseen.
        MaterialAlertDialogBuilder(this)
            .setTitle("Unlock Developer options first")
            .setMessage(
                "1. In About phone, tap \"Build number\" 7 times (enter your PIN if asked).\n" +
                    "2. Come back here and tap \"Open Developer options\" again.\n" +
                    "3. Under Networking, turn off \"Wi-Fi scan throttling\"."
            )
            .setPositiveButton("Open About phone") { _, _ ->
                runCatching { startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)) }
                    .onFailure { Toast.makeText(this, "Open Settings → About phone", Toast.LENGTH_LONG).show() }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirm(title: String, message: String, action: () -> Unit) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("Clear") { _, _ -> action() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Settings save themselves: whenever this screen is left (back, home, another screen). */
    /** A restored backup is in place: leaving Settings must not write the old on-screen values over it. */
    private var restored = false

    override fun onPause() {
        if (restored) { super.onPause(); return }
        saveSecrets()
        // Leaving Settings ends any sound preview (not an intro played by a starting scan).
        com.rfsentinel.app.util.AlertPlayer.stopPreview(stopIntro = introTesting)
        if (introTesting) { introTesting = false; binding.testIntroButton.text = "Test intro" }
        super.onPause()
        if (loaded) save()
    }

    private fun save() {
        Prefs.setBleEnabled(this, binding.bleSwitch.isChecked)
        Prefs.setWifiEnabled(this, binding.wifiSwitch.isChecked)
        Prefs.setWifiBand(this, Prefs.WifiBand.entries.getOrElse(binding.wifiBandGroup.checkedIndex) { Prefs.WifiBand.ALL })
        Prefs.setWifiRaw(this, Prefs.WifiRaw.entries.getOrElse(binding.wifiRawGroup.checkedIndex) { Prefs.WifiRaw.AUTO })
        Prefs.setBleScanMode(this, SCAN_MODES.getOrElse(binding.scanModeGroup.checkedIndex) { ScanSettings.SCAN_MODE_LOW_LATENCY })
        Prefs.setBleEaseForAudio(this, binding.bleEaseSwitch.isChecked)
        Prefs.setBlePassive(this, binding.blePassiveSwitch.isChecked)
        Prefs.setBleScreenOffAll(this, binding.bleScreenOffAllSwitch.isChecked)
        val intervalSec = binding.intervalInput.text.toString().toLongOrNull() ?: 30L
        Prefs.setScanIntervalMs(this, intervalSec.coerceAtLeast(5) * 1000L)
        Prefs.setAutoStartOnBoot(this, binding.bootSwitch.isChecked)
        Prefs.setCarAutoStart(this, binding.carAutoSwitch.isChecked)
        Prefs.setCarAutoRecord(this, binding.carRecordSwitch.isChecked)
        Prefs.setCarStopWait(this, binding.carStopWaitSwitch.isChecked)
        Prefs.setCarMusic(this, binding.carMusicSwitch.isChecked)

        categorySwitches.forEach { (c, sw) -> if (c != Category.MOBILE_PRINTER || moved(sw)) Prefs.setCategoryEnabled(this, c, sw.isChecked) }
        airTagSwitch?.let { Prefs.setExcludeAirTags(this, it.isChecked) }
        flockSwitch?.let { Prefs.setFlockCameras(this, it.isChecked) }
        mappedCamerasSwitch?.let { if (moved(it)) Prefs.setMappedCameras(this, it.isChecked) }
        wazeKeyInput?.let { input ->
            val key = input.text.toString().trim()
            val name = com.rfsentinel.app.online.OnlineWatch.WAZE_KEY_NAME
            if (key != com.rfsentinel.app.util.SecureStore.get(this, name).orEmpty()) com.rfsentinel.app.util.SecureStore.put(this, name, key)
        }
        OuiWatchlist.setEnabledPresets(this, presetSwitches().filterValues { it.isChecked }.keys)

        Prefs.setAlertThreshold(this, intArrayOf(0, 50, 80).getOrElse(binding.thresholdGroup.checkedIndex) { 50 })
        Prefs.setSoundEnabled(this, binding.soundSwitch.isChecked)
        Prefs.setRadarNorthUp(this, binding.radarTopGroup.checkedIndex == 1)
        Prefs.setRadarSpinDots(this, binding.radarDotsGroup.checkedIndex == 1)
        Prefs.setRadarNames(this, binding.radarNamesSwitch.isChecked)
        Prefs.setRadarSweepLine(this, binding.radarSweepSwitch.isChecked)
        Prefs.setRadarBeep(this, binding.radarBeepSwitch.isChecked)
        locateFeedbackGroup?.let { g -> Prefs.setLocateFeedback(this, Prefs.LocateFeedback.entries[g.checkedIndex.coerceAtLeast(0)]) }
        Prefs.setUsbQuickClear(this, binding.usbQuickClearSwitch.isChecked)
        Prefs.setDetectorSound(this, binding.detectorSoundSwitch.isChecked)
        Prefs.setStartupSweep(this, binding.startupSweepSwitch.isChecked)
        Prefs.setGpsVoice(this, binding.gpsVoiceSwitch.isChecked)
        Prefs.setScanIntro(this, binding.scanIntroSwitch.isChecked)
        Prefs.setVibrateEnabled(this, binding.vibrateSwitch.isChecked)
        Prefs.setCarMessages(this, binding.carMessagesSwitch.isChecked)
        Prefs.setVoiceEnabled(this, binding.voiceSwitch.isChecked)
        Prefs.setShortVoice(this, binding.shortVoiceSwitch.isChecked)
        Prefs.setVoiceSsid(this, binding.voiceSsidSwitch.isChecked)
        Prefs.setDiscreetMode(this, binding.discreetSwitch.isChecked)
        Prefs.setThreatBubble(this, binding.bubbleSwitch.isChecked)
        if (!binding.bubbleSwitch.isChecked) com.rfsentinel.app.ui.ThreatBubble.hide(this)
        Prefs.setFloatingMap(this, binding.floatingMapSwitch.isChecked)
        if (!binding.floatingMapSwitch.isChecked) com.rfsentinel.app.ui.FloatingMap.hide(this)
        val dedupeMin = binding.dedupeInput.text.toString().toLongOrNull() ?: 5L
        Prefs.setDedupeWindowMs(this, dedupeMin.coerceAtLeast(1) * 60000L)

        Prefs.setFollowerAlerts(this, binding.followSwitch.isChecked)
        Prefs.setPlaceWatch(this, binding.placeWatchSwitch.isChecked)
        placeFields.forEach { (key, field) ->
            // "60" for the signal means -60: a level is never positive.
            val v = field.text.toString().trim().toIntOrNull()?.let { if (key == "min_rssi" && it > 0) -it else it }
            Prefs.setPlaceWatchValue(this, key, v)
        }
        Prefs.setFollowMinMinutes(this, (binding.followMinutesInput.text.toString().toIntOrNull() ?: 10).coerceIn(2, 240))
        Prefs.setFollowMinMeters(this, (binding.followMetersInput.text.toString().toIntOrNull() ?: 800).coerceIn(100, 50_000))
        Prefs.setGpsTaggingEnabled(this, binding.gpsSwitch.isChecked)
        Prefs.setFixedPosition(this, fixedPosSwitch.isChecked, fixedLatInput.text.toString(), fixedLonInput.text.toString())
        Prefs.setPinpointFlagged(this, binding.pinpointSwitch.isChecked)
        Prefs.setPinpointAlertsOnly(this, binding.pinpointAlertsSwitch.isChecked)
        Prefs.setAutoRecordTrace(this, binding.autoRecordSwitch.isChecked)
        Prefs.setTraceEveryPing(this, binding.traceEveryPingSwitch.isChecked)
        Prefs.setOuiSpyRelayAll(this, binding.ouiSpyRelaySwitch.isChecked)
        Prefs.setOuiSpyPhoneBle(this, binding.ouiSpyPhoneBleSwitch.isChecked)
        Prefs.setScreenMode(this, Prefs.ScreenMode.entries.getOrElse(binding.screenModeGroup.checkedIndex) { Prefs.ScreenMode.ON_WHILE_CHARGING })
        com.rfsentinel.app.ui.ScreenAwake.apply(this)
        Prefs.setKnownAlprAlerts(this, binding.knownAlprSwitch.isChecked)
        Prefs.setCellChangeAlerts(this, binding.cellChangeSwitch.isChecked)
        Prefs.setSpeedCameraAlerts(this, binding.speedCameraSwitch.isChecked)
        Prefs.setAutoCameras(this, binding.autoCamerasSwitch.isChecked)
        // Turning the check on or off here answers the one-time question too.
        if (binding.autoUpdateSwitch.isChecked != Prefs.autoUpdateCheck(this)) Prefs.setUpdateCheckAsked(this, true)
        Prefs.setAutoUpdateCheck(this, binding.autoUpdateSwitch.isChecked)
        Prefs.setUpdatePrereleases(this, binding.prereleaseSwitch.isChecked)

        Prefs.setRetentionDays(this, (binding.retentionInput.text.toString().toIntOrNull() ?: 90).coerceAtLeast(0))

        // Re-deliver a start command so a running scanner picks up the changes.
        if (ScanForegroundService.isRunning) ScanForegroundService.start(this)
    }

    override fun onSupportNavigateUp(): Boolean {
        if (goBack.isEnabled) goBack.handleOnBackPressed() else finish()
        return true
    }
}
