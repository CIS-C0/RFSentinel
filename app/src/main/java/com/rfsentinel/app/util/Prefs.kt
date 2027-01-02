package com.rfsentinel.app.util

import android.bluetooth.le.ScanSettings
import android.content.Context
import androidx.core.content.edit
import com.rfsentinel.app.detect.Category

object Prefs {
    private const val NAME = "rf_sentinel_prefs"

    private fun sp(context: Context) = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
    private fun bool(c: Context, key: String, def: Boolean) = sp(c).getBoolean(key, def)
    private fun setBool(c: Context, key: String, v: Boolean) = sp(c).edit { putBoolean(key, v) }
    private fun int(c: Context, key: String, def: Int) = sp(c).getInt(key, def)
    private fun setInt(c: Context, key: String, v: Int) = sp(c).edit { putInt(key, v) }

    // ---- Scanning -------------------------------------------------------------

    // Android allows ~4 WiFi scans per 2 minutes per app; polling faster than
    // ~30s just gets throttled (visible as "Scan request ... throttled" in logcat).
    fun scanIntervalMs(context: Context): Long =
        sp(context).getLong("scan_interval_ms", 30_000L)

    fun setScanIntervalMs(context: Context, value: Long) {
        sp(context).edit { putLong("scan_interval_ms", value) }
    }

    fun bleEnabled(context: Context): Boolean = bool(context, "ble_enabled", true)
    fun setBleEnabled(context: Context, value: Boolean) = setBool(context, "ble_enabled", value)

    fun wifiEnabled(context: Context): Boolean = bool(context, "wifi_enabled", true)
    fun setWifiEnabled(context: Context, value: Boolean) = setBool(context, "wifi_enabled", value)

    /** ScanSettings.SCAN_MODE_*; low latency catches the most but costs the most battery. */
    fun bleScanMode(context: Context): Int = int(context, "ble_scan_mode", ScanSettings.SCAN_MODE_LOW_LATENCY)
    /** Times the phone's Bluetooth stopped during an extended (long-range) scan on this Android build. */
    fun bleExtendedStrikes(context: Context, build: String = android.os.Build.FINGERPRINT): Int =
        if (sp(context).getString("ble_ext_build", null) == build) int(context, "ble_ext_strikes", 0) else 0
    /** One more of [bleExtendedStrikes]; returns how many now. */
    fun addBleExtendedStrike(context: Context, build: String = android.os.Build.FINGERPRINT): Int =
        (bleExtendedStrikes(context, build) + 1).also { n -> sp(context).edit { putString("ble_ext_build", build); putInt("ble_ext_strikes", n) } }
    /** Its Bluetooth stopped twice during extended scans: ordinary scans only, until Android is updated. */
    fun bleLegacyOnly(context: Context, build: String = android.os.Build.FINGERPRINT) = bleExtendedStrikes(context, build) >= 2
    /** An extended scan is running; still set at the next start when the app was killed during one. */
    fun bleExtendedRunning(context: Context): Boolean = bool(context, "ble_ext_running", false)
    fun setBleExtendedRunning(context: Context, v: Boolean) = setBool(context, "ble_ext_running", v)
    fun setBleScanMode(context: Context, value: Int) = setInt(context, "ble_scan_mode", value)
    /** Lighter Bluetooth scan while Bluetooth audio (headphones, car, speaker) is connected, so music doesn't stutter. */
    fun bleEaseForAudio(context: Context) = bool(context, "ble_ease_audio", false)
    fun setBleEaseForAudio(context: Context, on: Boolean) = setBool(context, "ble_ease_audio", on)
    /** Bluetooth listens only (Android 16 QPR2+): a device shows from one heard advert, without its scan response (often its name). */
    fun blePassive(context: Context) = bool(context, "ble_passive", false)
    fun setBlePassive(context: Context, on: Boolean) = setBool(context, "ble_passive", on)
    /** Every Bluetooth device stays heard with the screen off (Android 13+), not just the listed makers; more battery. */
    fun bleScreenOffAll(context: Context) = bool(context, "ble_screen_off_all", false)
    fun setBleScreenOffAll(context: Context, on: Boolean) = setBool(context, "ble_screen_off_all", on)

    fun autoStartOnBoot(context: Context): Boolean = bool(context, "auto_start_boot", false)
    fun setAutoStartOnBoot(context: Context, value: Boolean) = setBool(context, "auto_start_boot", value)

    // ---- Detection ------------------------------------------------------------

    fun categoryEnabled(context: Context, category: Category): Boolean =
        bool(context, "cat_" + category.name,
            if (category == Category.MOBILE_PRINTER) categoryEnabled(context, Category.PUBLIC_SAFETY) else category.defaultEnabled)

    fun setCategoryEnabled(context: Context, category: Category, value: Boolean) =
        setBool(context, "cat_" + category.name, value)

    /** The ways a category doesn't alert you (Settings › What to detect): banner, sound, voice, vibration, radar beep. */
    fun categoryAlertsOff(context: Context, category: Category): Set<com.rfsentinel.app.data.AlertKind> =
        (sp(context).getString("cat_alerts_off_" + category.name, null)?.let { com.rfsentinel.app.data.AlertKind.parse(it) }
            // Mobile printers are mostly store/office Zebra and Brother devices: listed and logged, silent until you turn alerts on.
            ?: if (category == Category.MOBILE_PRINTER) com.rfsentinel.app.data.AlertKind.entries.toSet() else emptySet()).let {
            // Saved before these had no Beep chip: Beep off meant "stop the beeping", which is their alert sound.
            if (!hasRadarTicks(category) && com.rfsentinel.app.data.AlertKind.BEEP in it)
                it - com.rfsentinel.app.data.AlertKind.BEEP + com.rfsentinel.app.data.AlertKind.SOUND else it
        }

    fun setCategoryAlertsOff(context: Context, category: Category, off: Set<com.rfsentinel.app.data.AlertKind>) = sp(context).edit {
        val key = "cat_alerts_off_" + category.name
        val kept = if (hasRadarTicks(category)) off else off - com.rfsentinel.app.data.AlertKind.BEEP
        // "" = all alerts on, kept so a category with alerts off by default stays on once you turn them on.
        putString(key, com.rfsentinel.app.data.AlertKind.format(kept) ?: "")
    }

    /** Radar beeps tick for devices heard nearby; these alerts aren't one (online reports, GPS, cell network). */
    fun hasRadarTicks(category: Category) =
        category !in setOf(Category.AIRCRAFT, Category.POLICE_REPORT, Category.GNSS, Category.CELL_ANOMALY)

    // ---- Alerts ---------------------------------------------------------------

    fun soundEnabled(context: Context): Boolean = bool(context, "sound_enabled", true)
    fun setSoundEnabled(context: Context, value: Boolean) = setBool(context, "sound_enabled", value)
    fun soundSameLevel(context: Context): Boolean = bool(context, "sound_same_level", false)
    fun setSoundSameLevel(context: Context, value: Boolean) = setBool(context, "sound_same_level", value)

    /** Which phone volume alert sounds, Locate beeps and the alert voice follow. In the car they always use the car's speakers. */
    enum class AlertVolume(val usage: Int) {
        NAVIGATION(android.media.AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE),
        MEDIA(android.media.AudioAttributes.USAGE_MEDIA),
        ALARM(android.media.AudioAttributes.USAGE_ALARM),
        NOTIFICATION(android.media.AudioAttributes.USAGE_NOTIFICATION),
        RING(android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
    }
    fun alertVolume(context: Context): AlertVolume =
        runCatching { AlertVolume.valueOf(sp(context).getString("alert_volume", null)!!) }.getOrDefault(AlertVolume.NAVIGATION)
    fun setAlertVolume(context: Context, v: AlertVolume) = sp(context).edit { putString("alert_volume", v.name) }

    /** How Locate leads you to a device: beeps, vibration taps, or both. */
    enum class LocateFeedback { BEEPS, VIBRATION, BOTH }
    fun locateFeedback(context: Context): LocateFeedback =
        runCatching { LocateFeedback.valueOf(sp(context).getString("locate_feedback", null)!!) }.getOrDefault(LocateFeedback.BEEPS)
    fun setLocateFeedback(context: Context, v: LocateFeedback) = sp(context).edit { putString("locate_feedback", v.name) }

    fun vibrateEnabled(context: Context): Boolean = bool(context, "vibrate_enabled", true)
    fun setVibrateEnabled(context: Context, value: Boolean) = setBool(context, "vibrate_enabled", value)

    /** Speak the alert ("Axon body camera nearby") via text-to-speech. */
    fun voiceEnabled(context: Context): Boolean = bool(context, "voice_enabled", false)
    fun setVoiceEnabled(context: Context, value: Boolean) = setBool(context, "voice_enabled", value)
    /** Speech rate for spoken alerts (1.0 = the engine's normal speed). */
    fun voiceRate(context: Context): Float = sp(context).getFloat("voice_rate", 1.0f)

    /** How loud alert sounds and beeps play next to the voice, in percent of the chosen volume. Never silent: Alert sound turns them off. */
    const val MIN_ALERT_SOUND = 20
    fun alertSoundPercent(context: Context): Int = int(context, "alert_sound_percent", 100).coerceIn(MIN_ALERT_SOUND, 100)
    fun setAlertSoundPercent(context: Context, percent: Int) = setInt(context, "alert_sound_percent", percent.coerceIn(MIN_ALERT_SOUND, 100))

    /** Extra loudness for spoken alerts, in dB (0..15): music in the car is often much louder than the voice. */
    fun voiceBoostDb(context: Context): Int = int(context, "voice_boost_db", 6).coerceIn(0, MAX_VOICE_BOOST_DB)
    fun setVoiceBoostDb(context: Context, db: Int) = setInt(context, "voice_boost_db", db.coerceIn(0, MAX_VOICE_BOOST_DB))
    const val MAX_VOICE_BOOST_DB = 15

    /** Pause music (instead of only lowering it) while an alert is spoken. */
    fun voicePausesMusic(context: Context): Boolean = bool(context, "voice_pauses_music", false)
    fun setVoicePausesMusic(context: Context, value: Boolean) = setBool(context, "voice_pauses_music", value)
    fun setVoiceRate(context: Context, rate: Float) = sp(context).edit { putFloat("voice_rate", rate) }
    /** The chosen speech-engine voice (null = best English voice on the phone). */
    fun voiceName(context: Context): String? = sp(context).getString("voice_name", null)
    fun setVoiceName(context: Context, name: String?) = sp(context).edit {
        if (name == null) remove("voice_name") else putString("voice_name", name)
    }

    /** Master mute for alert sound and voice (phone menu and Android Auto button). Vibration unaffected. */
    /** The user read and accepted the Waze / OpenWeb Ninja use-at-your-own-risk warning. */
    fun wazeAccepted(context: Context): Boolean = bool(context, "waze_accepted", false)
    fun setWazeAccepted(context: Context, value: Boolean) = setBool(context, "waze_accepted", value)

    /** Waze backend: "ninja" (OpenWeb Ninja key, default) or "direct" (Waze app protocol, anonymous account). */
    const val WAZE_NINJA = "ninja"
    const val WAZE_DIRECT = "direct"
    fun wazeBackend(context: Context): String =
        if (sp(context).getString("waze_backend", WAZE_NINJA) == WAZE_DIRECT) WAZE_DIRECT else WAZE_NINJA
    fun setWazeBackend(context: Context, value: String) = sp(context).edit { putString("waze_backend", value) }
    /** How far away (km, 1-20, default 5) Waze reports are drawn on the map. */
    fun wazeViewKm(context: Context): Int = int(context, "waze_view_km", 5).coerceIn(1, 20)
    fun setWazeViewKm(context: Context, km: Int) = setInt(context, "waze_view_km", km.coerceIn(1, 20))
    /** The distances the Waze alert-range slider steps through, in metres (100 m up to 10 km). */
    val WAZE_ALERT_STEPS_M = intArrayOf(100, 200, 300, 500, 750, 1000, 1500, 2000, 3000, 5000, 7500, 10000)
    /** How close (metres, default 2000) a Waze report must be to alert, independent of the view range. */
    fun wazeAlertM(context: Context): Int {
        val m = int(context, "waze_alert_m", 2000)
        return WAZE_ALERT_STEPS_M.minByOrNull { kotlin.math.abs(it - m) } ?: 2000
    }
    fun setWazeAlertM(context: Context, m: Int) = setInt(context, "waze_alert_m", m)
    /** The alert distance at highway speed, where reports come up sooner. Follows [wazeAlertM] until set. */
    fun wazeFastAlertM(context: Context): Int {
        val m = int(context, "waze_fast_alert_m", wazeAlertM(context))
        return WAZE_ALERT_STEPS_M.minByOrNull { kotlin.math.abs(it - m) } ?: 2000
    }
    fun setWazeFastAlertM(context: Context, m: Int) = setInt(context, "waze_fast_alert_m", m)
    /** How far around you reports are asked for: the view range or an alert distance, whichever is widest. */
    fun wazeReachM(context: Context): Int = maxOf(wazeViewKm(context) * 1000, wazeAlertM(context), wazeFastAlertM(context))
    /** "100 m", "750 m", "1.5 km", "10 km". */
    fun formatRange(m: Int): String = if (Units.imperial) Units.length(m.toDouble())
        else if (m < 1000) "$m m" else if (m % 1000 == 0) "${m / 1000} km" else "${m / 1000.0} km"
    /** How often Waze is asked for reports, in seconds: each backend has its own steps and default. */
    val WAZE_DIRECT_INTERVALS_S get() = com.rfsentinel.app.online.WazeTiming.DIRECT_STEPS_S
    val WAZE_NINJA_INTERVALS_S get() = com.rfsentinel.app.online.WazeTiming.NINJA_STEPS_S
    private fun wazeIntervalKey(direct: Boolean) = if (direct) "waze_interval_direct_s" else "waze_interval_ninja_s"
    fun wazeIntervalS(context: Context, direct: Boolean): Int {
        val steps = com.rfsentinel.app.online.WazeTiming.steps(direct)
        val v = int(context, wazeIntervalKey(direct),
            if (direct) com.rfsentinel.app.online.WazeTiming.DIRECT_DEFAULT_S else com.rfsentinel.app.online.WazeTiming.NINJA_DEFAULT_S)
        return steps.minByOrNull { kotlin.math.abs(it - v) } ?: steps[0]
    }
    fun setWazeIntervalS(context: Context, direct: Boolean, seconds: Int) = setInt(context, wazeIntervalKey(direct), seconds)
    /** "15 s", "90 s", "2 min", "10 min". */
    fun formatInterval(seconds: Int): String = if (seconds < 120) "$seconds s" else "${seconds / 60} min"

    /** Slower checks when parked and faster on fast roads (Waze direct only). On by default. */
    fun wazeAdaptive(context: Context): Boolean = bool(context, "waze_adaptive", true)
    fun setWazeAdaptive(context: Context, value: Boolean) = setBool(context, "waze_adaptive", value)
    /** Alert only for reports that are not behind you while you drive. Off by default. */
    fun wazeAheadOnly(context: Context): Boolean = bool(context, "waze_ahead_only", false)
    fun setWazeAheadOnly(context: Context, value: Boolean) = setBool(context, "waze_ahead_only", value)
    /** With "only ahead" on, reports that are not on your way are left off the list (the map keeps them). On by default. */
    fun wazeHideOffWay(context: Context): Boolean = bool(context, "waze_hide_off_way", true)
    fun setWazeHideOffWay(context: Context, value: Boolean) = setBool(context, "waze_hide_off_way", value)
    /** Speak again as a report gets closer (1 km, 500 m, 200 m). On by default. */
    fun wazeApproach(context: Context): Boolean = bool(context, "waze_approach", true)
    fun setWazeApproach(context: Context, value: Boolean) = setBool(context, "waze_approach", value)
    /** Waze checks paused from the Waze status screen (nothing is asked or shown). */
    fun wazePaused(context: Context): Boolean = bool(context, "waze_paused", false)
    fun setWazePaused(context: Context, value: Boolean) = setBool(context, "waze_paused", value)
    /** What an alert of one Waze event type does: sound and voice, a notification only, or nothing beyond the list and map. */
    fun wazeLevel(context: Context, type: com.rfsentinel.app.online.WazePolice.Type): com.rfsentinel.app.online.WazePolice.Level {
        val levels = com.rfsentinel.app.online.WazePolice.Level.entries
        return levels.getOrNull(int(context, "waze_level_${type.name}", type.defaultLevel.ordinal)) ?: type.defaultLevel
    }
    fun setWazeLevel(context: Context, type: com.rfsentinel.app.online.WazePolice.Type, level: com.rfsentinel.app.online.WazePolice.Level) =
        setInt(context, "waze_level_${type.name}", level.ordinal)

    /** Which Waze event kinds to alert on (WazePolice.Type names); police only by default. */
    fun wazeTypes(context: Context): Set<String> =
        sp(context).getStringSet("waze_types", null)?.takeIf { it.isNotEmpty() } ?: setOf("POLICE")
    fun setWazeTypes(context: Context, value: Set<String>) = sp(context).edit { putStringSet("waze_types", value) }

    /** The user read and accepted the warning that "direct" sends a (blurred) position to Waze, a Google service. */
    fun wazeDirectAccepted(context: Context): Boolean = bool(context, "waze_direct_accepted", false)
    fun setWazeDirectAccepted(context: Context, value: Boolean) = setBool(context, "waze_direct_accepted", value)
    /** True when the chosen Waze backend's warning has been accepted. */
    fun wazeReady(context: Context): Boolean =
        wazeAccepted(context) && (wazeBackend(context) != WAZE_DIRECT || wazeDirectAccepted(context))

    fun alertsMuted(context: Context): Boolean = bool(context, "alerts_muted", false)
    fun setAlertsMuted(context: Context, value: Boolean) = setBool(context, "alerts_muted", value)

    /** Alert sound and voice snoozed until this time (the toolbar speaker, a notification's Mute, the car); 0 = not snoozed. */
    fun alertsSnoozedUntil(context: Context): Long = sp(context).getLong("alerts_snoozed_until", 0L)
    fun setAlertsSnoozedUntil(context: Context, time: Long) = sp(context).edit { putLong("alerts_snoozed_until", time) }

    /** How long a snooze lasts, in minutes (one of [SNOOZE_CHOICES]; 30 as before). */
    fun snoozeMinutes(context: Context): Int = int(context, "snooze_minutes", 30).let { m -> if (m in SNOOZE_CHOICES) m else 30 }
    fun setSnoozeMinutes(context: Context, minutes: Int) = setInt(context, "snooze_minutes", minutes)
    val SNOOZE_CHOICES = listOf(5, 10, 15, 30, 60)

    /** What a swipe on a flagged row of the main list does, one of [SWIPE_ACTIONS]: right mutes and left hides by default. */
    fun swipeAction(context: Context, right: Boolean): String =
        (sp(context).getString(if (right) "swipe_right" else "swipe_left", null) ?: if (right) "mute" else "hide").takeIf { it in SWIPE_ACTIONS } ?: "none"
    fun setSwipeAction(context: Context, right: Boolean, action: String) =
        sp(context).edit { putString(if (right) "swipe_right" else "swipe_left", action) }
    val SWIPE_ACTIONS = listOf("mute", "hide", "none", "whitelist", "watchlist")

    /** Muted, or snoozed for a while: no alert sound or voice. */
    fun alertsSilenced(context: Context, now: Long = System.currentTimeMillis()): Boolean =
        alertsMuted(context) || now < alertsSnoozedUntil(context)

    /** Speak alerts whenever Android Auto is connected, even if phone voice alerts are off. */
    fun carVoice(context: Context): Boolean = bool(context, "car_voice", true)
    fun setCarVoice(context: Context, value: Boolean) = setBool(context, "car_voice", value)

    /** Alerts as messages on the Android Auto screen; off = sound and voice only while in the car. */
    fun carMessages(context: Context): Boolean = bool(context, "car_messages", true)
    fun setCarMessages(context: Context, value: Boolean) = setBool(context, "car_messages", value)

    /** Minimum confidence (0-100) that sounds an alert; weaker matches are only highlighted. */
    fun alertThreshold(context: Context): Int = int(context, "alert_threshold", 50)
    fun setAlertThreshold(context: Context, value: Int) = setInt(context, "alert_threshold", value)
    /** [category]'s own threshold (What to detect › its ▾), or null to follow [alertThreshold]. */
    fun categoryThreshold(context: Context, category: Category): Int? =
        int(context, "cat_threshold_" + category.name, -1).takeIf { it >= 0 }
    fun setCategoryThreshold(context: Context, category: Category, value: Int?) = sp(context).edit {
        if (value == null) remove("cat_threshold_" + category.name) else putInt("cat_threshold_" + category.name, value)
    }
    /** The threshold that sounds an alert for [category]: its own if set, else the Alerts setting. */
    fun alertThreshold(context: Context, category: Category): Int = categoryThreshold(context, category) ?: alertThreshold(context)

    /** Hide what was detected on the lock screen and in the status notification. */
    fun discreetMode(context: Context): Boolean = bool(context, "discreet_mode", false)
    fun setDiscreetMode(context: Context, value: Boolean) = setBool(context, "discreet_mode", value)

    fun dedupeWindowMs(context: Context): Long = sp(context).getLong("dedupe_window_ms", 5 * 60_000L)
    fun setDedupeWindowMs(context: Context, value: Long) {
        sp(context).edit { putLong("dedupe_window_ms", value) }
    }

    // ---- Location -------------------------------------------------------------

    fun gpsTaggingEnabled(context: Context): Boolean = bool(context, "gps_tagging_enabled", false)
    fun setGpsTaggingEnabled(context: Context, value: Boolean) = setBool(context, "gps_tagging_enabled", value)

    /** Warn when a tracker or flagged device keeps moving with you. Needs location updates. */
    /** Pinpoint flagged devices from many readings as you move (GPS runs precise every second while one is in range). */
    fun pinpointFlagged(context: Context): Boolean = bool(context, "pinpoint_flagged", true)
    fun setPinpointFlagged(context: Context, value: Boolean) = setBool(context, "pinpoint_flagged", value)
    /** Pinpoint (and show the live read card for) only devices that alerted, not every flagged one. */
    fun pinpointAlertsOnly(context: Context): Boolean = bool(context, "pinpoint_alerts_only", false)
    fun setPinpointAlertsOnly(context: Context, value: Boolean) = setBool(context, "pinpoint_alerts_only", value)

    /**
     * How the app turns: NORMAL follows auto-rotate (never upside down on phones like the Pixel), ALL_WAYS
     * follows auto-rotate including upside down, UPSIDE_DOWN always has the USB-C port at the top.
     */
    enum class Rotation { NORMAL, ALL_WAYS, UPSIDE_DOWN }

    fun rotation(context: Context): Rotation =
        sp(context).getString("rotation_mode", null)?.let { v -> Rotation.entries.firstOrNull { it.name == v } }
            // The earlier on/off switch.
            ?: if (bool(context, "upside_down", false)) Rotation.UPSIDE_DOWN else Rotation.NORMAL
    fun setRotation(context: Context, value: Rotation) = sp(context).edit { putString("rotation_mode", value.name) }

    /** How tall the device list's and History's rows are (Settings › Appearance › List size). */
    enum class ListSize { REGULAR, COMPACT, DENSE }

    fun listSize(context: Context): ListSize =
        sp(context).getString("list_size", null)?.let { v -> ListSize.entries.firstOrNull { it.name == v } } ?: ListSize.REGULAR
    fun setListSize(context: Context, value: ListSize) = sp(context).edit { putString("list_size", value.name) }

    /** Settings › Appearance › Status colours: a distance box on flagged rows, next to their flashing (off by default). */
    fun statusColours(context: Context): Boolean = bool(context, "status_colours", false)
    fun setStatusColours(context: Context, on: Boolean) = sp(context).edit { putBoolean("status_colours", on) }

    fun fullscreen(context: Context): Boolean = bool(context, "fullscreen", false)
    fun setFullscreen(context: Context, value: Boolean) = setBool(context, "fullscreen", value)

    /** ⋮ › Fold alike devices: many rows saying the same thing show as one ([com.rfsentinel.app.ui.Lookalikes]). */
    fun foldAlike(context: Context): Boolean = bool(context, "fold_alike", true)
    fun setFoldAlike(context: Context, value: Boolean) = setBool(context, "fold_alike", value)

    fun followerAlerts(context: Context): Boolean = bool(context, "follower_alerts", true)
    fun setFollowerAlerts(context: Context, value: Boolean) = setBool(context, "follower_alerts", value)

    /** Settings › Trackers & followers › Watch this place ([com.rfsentinel.app.service.PlaceWatch]). Off by default. */
    fun placeWatch(context: Context): Boolean = bool(context, "place_watch", false)
    fun setPlaceWatch(context: Context, value: Boolean) {
        // Turned on: a new watch, whatever an earlier one learned.
        if (value && !placeWatch(context)) sp(context).edit { putLong("place_watch_since", System.currentTimeMillis()) }
        setBool(context, "place_watch", value)
    }
    /** Watch this place forgets what it learned and learns again from now. */
    fun relearnPlace(context: Context) = sp(context).edit { putBoolean("place_watch", true); putLong("place_watch_since", System.currentTimeMillis()) }
    fun placeWatchSince(context: Context): Long = sp(context).getLong("place_watch_since", 0L)

    /** Watch this place's numbers, AntiHunter's by default; each kept within [PLACE_LIMITS]. */
    fun placeWatchSettings(context: Context): com.rfsentinel.app.service.PlaceWatch.Settings {
        fun v(key: String) = placeWatchValue(context, key)
        return com.rfsentinel.app.service.PlaceWatch.Settings(
            learnMs = v("learn_min") * 60_000L, minRssi = v("min_rssi"), newWindowMs = v("new_window_s") * 1_000L,
            absenceMs = v("gone_min") * 60_000L, reappearMs = v("back_min") * 60_000L, rssiChangeDb = v("jump_db"),
            movedAfter = v("jumps"), radiusM = v("radius_m").toDouble(),
        )
    }
    fun placeWatchValue(context: Context, key: String): Int =
        PLACE_LIMITS.getValue(key).let { (def, lo, hi) -> int(context, "place_$key", def).coerceIn(lo, hi) }
    /** Stores [value] for [key] within its limits; a blank or bad field ([value] null) goes back to the default. */
    fun setPlaceWatchValue(context: Context, key: String, value: Int?) =
        PLACE_LIMITS.getValue(key).let { (def, lo, hi) -> setInt(context, "place_$key", (value ?: def).coerceIn(lo, hi)) }
    /** Watch this place's settings: default, lowest, highest. */
    val PLACE_LIMITS = mapOf(
        "learn_min" to Triple(5, 1, 120),
        "min_rssi" to Triple(-60, -100, -20),
        "new_window_s" to Triple(60, 10, 600),
        "gone_min" to Triple(2, 1, 120),
        "back_min" to Triple(5, 1, 240),
        "jump_db" to Triple(20, 5, 60),
        "jumps" to Triple(3, 1, 20),
        "radius_m" to Triple(300, 50, 20_000),
    )

    /** Start recording a trace automatically whenever scanning starts. */
    /** Warn when approaching a plate reader mapped in OpenStreetMap (needs downloaded data). */
    /** Flock plate cameras among the detected ones (What to detect). */
    fun flockCameras(context: Context): Boolean = bool(context, "flock_cameras", true)
    fun setFlockCameras(context: Context, value: Boolean) = setBool(context, "flock_cameras", value)
    /** Alerts for cameras mapped in OpenStreetMap, apart from detected ones. Follows the plate camera switch until set. */
    fun mappedCameras(context: Context): Boolean = bool(context, "mapped_cameras", categoryEnabled(context, Category.ALPR))
    fun setMappedCameras(context: Context, value: Boolean) = setBool(context, "mapped_cameras", value)
    fun knownAlprAlerts(context: Context): Boolean = bool(context, "known_alpr_alerts", true)
    fun setKnownAlprAlerts(context: Context, value: Boolean) = setBool(context, "known_alpr_alerts", value)
    /** Warn when approaching a speed or red-light camera mapped in OpenStreetMap. */
    fun speedCameraAlerts(context: Context): Boolean = bool(context, "speed_camera_alerts", true)
    fun setSpeedCameraAlerts(context: Context, value: Boolean) = setBool(context, "speed_camera_alerts", value)
    /** Fetch known cameras for the map area on screen (and around you in the car) automatically. */
    /** Radius of "download the cameras around me" (Settings, setup wizard, map menu), in km. */
    /** How far to look for aircraft (ADS-B feeds), 10-50 km. */
    /** How long an ordinary device stays in the list / radar after it was last heard (seconds). */
    fun liveBleSec(context: Context): Int = int(context, "live_ble_sec", 30).coerceIn(5, 180)
    fun setLiveBleSec(context: Context, sec: Int) = setInt(context, "live_ble_sec", sec.coerceIn(5, 180))
    /** dB added to a Bluetooth device's signal for the list's bars only (its dBm and alerts unchanged). */
    fun btBarBoost(context: Context): Int = int(context, "bt_bar_boost", 0).coerceIn(0, 30)
    fun setBtBarBoost(context: Context, db: Int) = setInt(context, "bt_bar_boost", db.coerceIn(0, 30))
    fun liveWifiSec(context: Context): Int = int(context, "live_wifi_sec", 60).coerceIn(minLiveWifiSec(context), 180)

    /**
     * The WiFi list window can go below 30 s only when "Wi-Fi scan throttling" is turned off in
     * Developer options: otherwise Android scans about every 30 s and devices would drop out between two scans.
     */
    fun minLiveWifiSec(context: Context): Int = minLiveWifiSec(wifiScanThrottled(context))
    fun minLiveWifiSec(throttled: Boolean): Int = if (throttled) 30 else 5

    /** Android's WiFi scan throttle (Developer options), on unless the user disabled it. */
    /** Android 11+ keeps the developer toggle in the WiFi service; older versions in a global setting. */
    fun wifiScanThrottled(context: Context): Boolean =
        if (android.os.Build.VERSION.SDK_INT >= 30)
            runCatching { context.getSystemService(android.net.wifi.WifiManager::class.java).isScanThrottleEnabled }.getOrDefault(true)
        else runCatching { android.provider.Settings.Global.getInt(context.contentResolver, "wifi_scan_throttle_enabled", 1) != 0 }.getOrDefault(true)
    // Stored as chosen (down to 5 s); [liveWifiSec] raises it to 30 s while WiFi scans are throttled.
    fun setLiveWifiSec(context: Context, sec: Int) = setInt(context, "live_wifi_sec", sec.coerceIn(5, 180))
    /** How long a device heard only by external hardware (ESP32 board, USB WiFi adapter) stays in the list and radar. */
    fun liveExternalSec(context: Context): Int = int(context, "live_external_sec", 60).coerceIn(5, 180)
    fun setLiveExternalSec(context: Context, sec: Int) = setInt(context, "live_external_sec", sec.coerceIn(5, 180))
    /** How long a device another Sentinel sent over the mesh or the internet relay stays listed (16 min: until it's repeated). */
    fun liveMeshSec(context: Context): Int = int(context, "live_mesh_sec", 960).coerceIn(30, 960)
    fun setLiveMeshSec(context: Context, sec: Int) = setInt(context, "live_mesh_sec", sec.coerceIn(30, 960))

    /** Police aircraft from the online ADS-B feeds; off leaves only the RTL-SDR's own receiver (on by default). */
    fun aircraftOnline(context: Context): Boolean = bool(context, "aircraft_online", true)
    fun setAircraftOnline(context: Context, v: Boolean) = setBool(context, "aircraft_online", v)

    /** Traces keep every sighting of a device where you were, not only where it was strongest (off by default: much more data). */
    fun traceEveryPing(context: Context): Boolean = bool(context, "trace_every_ping", false)
    fun setTraceEveryPing(context: Context, v: Boolean) = setBool(context, "trace_every_ping", v)

    /** Words that make a WiFi network never flagged when its name contains one ("Rogers", "Bell"): carriers' home routers. */
    fun ignoredSsidWords(context: Context): List<String> =
        sp(context).getString("ignored_ssid_words", "").orEmpty().split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }
    fun setIgnoredSsidWords(context: Context, words: List<String>) =
        sp(context).edit { putString("ignored_ssid_words", words.joinToString("\n")) }

    /** Ready-made Ignored network names: the words popular telecoms put in their routers' default names. Off until picked. */
    val ISP_PRESETS = linkedMapOf(
        "Canada" to listOf("Bell", "Rogers", "Telus", "Videotron", "Helix", "Shaw", "Cogeco", "Fido", "Virgin", "Koodo",
            "Eastlink", "Freedom", "SaskTel", "Distributel", "TekSavvy", "Ebox", "Xplore"),
        "United States" to listOf("Xfinity", "ATT", "Spectrum", "Verizon", "Fios", "CenturyLink", "Frontier", "Cox",
            "Optimum", "Windstream", "TMobile", "T-Mobile", "Mediacom", "Sparklight", "GFiber"))
    /** MT7921AU adapters ("vid:pid") whose "no Bluetooth" notice was dismissed: not shown again. */
    fun usbBtNoticeHidden(context: Context): Set<String> = sp(context).getStringSet("usb_bt_notice_hidden", emptySet()).orEmpty()
    fun hideUsbBtNotice(context: Context, id: String) = sp(context).edit { putStringSet("usb_bt_notice_hidden", usbBtNoticeHidden(context) + id) }
    fun ignoredSsidPresets(context: Context): Set<String> = sp(context).getStringSet("ignored_ssid_presets", emptySet()).orEmpty()
    fun setIgnoredSsidPresets(context: Context, v: Set<String>) = sp(context).edit { putStringSet("ignored_ssid_presets", v) }
    /** Your words plus the picked presets' ([ISP_PRESETS]). */
    fun ignoredSsidAll(context: Context): List<String> =
        (ignoredSsidWords(context) + ignoredSsidPresets(context).flatMap { ISP_PRESETS[it].orEmpty() }).distinct()

    /** Alert (sound, voice) for any aircraft circling close, not only police and government ones (off by default). */
    fun aircraftCircling(context: Context): Boolean = bool(context, "aircraft_circling", false)
    fun setAircraftCircling(context: Context, v: Boolean) = setBool(context, "aircraft_circling", v)

    /** How close a police or government aircraft has to be to alert. */
    /** Seconds between two asks to the online ADS-B feeds. */
    fun aircraftPollSec(context: Context): Int = int(context, "aircraft_poll_sec", 60).coerceIn(AIRCRAFT_POLL_MIN, AIRCRAFT_POLL_MAX)
    fun setAircraftPollSec(context: Context, s: Int) = setInt(context, "aircraft_poll_sec", s.coerceIn(AIRCRAFT_POLL_MIN, AIRCRAFT_POLL_MAX))
    // The feeds are free community services: 5 s keeps under their rate limits (adsb.fi: 1 request a second).
    const val AIRCRAFT_POLL_MIN = 5
    const val AIRCRAFT_POLL_MAX = 120

    fun aircraftAlertKm(context: Context): Int = int(context, "aircraft_alert_km", 5).coerceIn(1, 20)
    fun setAircraftAlertKm(context: Context, km: Int) = setInt(context, "aircraft_alert_km", km.coerceIn(1, 20))

    fun aircraftRadiusKm(context: Context): Int = int(context, "aircraft_radius_km", 30).coerceIn(10, 50)
    fun setAircraftRadiusKm(context: Context, km: Int) = setInt(context, "aircraft_radius_km", km.coerceIn(10, 50))

    fun cameraRadiusKm(context: Context): Int = int(context, "camera_radius_km", 100).coerceIn(10, 200)
    fun setCameraRadiusKm(context: Context, km: Int) = setInt(context, "camera_radius_km", km.coerceIn(10, 200))

    /** Online services ([Online]): each off until allowed; whether the one-time question was shown. */
    fun onlineAllowed(context: Context, key: String): Boolean = bool(context, "online_ok_$key", false)
    fun setOnlineAllowed(context: Context, key: String, v: Boolean) = setBool(context, "online_ok_$key", v)
    fun onlineAsked(context: Context): Boolean = bool(context, "online_asked", false)
    fun setOnlineAsked(context: Context, v: Boolean) = setBool(context, "online_asked", v)

    /** Fetch the known cameras for the area in view (once camera locations are allowed, [Online]). */
    fun autoCameras(context: Context): Boolean = bool(context, "auto_cameras", true)
    /** Whether the FOSS build's earlier camera question was answered (carried over by [Online.init]). */
    fun camerasAsked(context: Context): Boolean = bool(context, "cameras_asked", false)
    fun setCamerasAsked(context: Context, value: Boolean) = setBool(context, "cameras_asked", value)
    fun setAutoCameras(context: Context, value: Boolean) = setBool(context, "auto_cameras", value)

    /** Check GitHub for a new release when the app opens. Off by default: it contacts GitHub. */
    fun autoUpdateCheck(context: Context): Boolean = bool(context, "auto_update_check", false)
    fun setAutoUpdateCheck(context: Context, value: Boolean) = setBool(context, "auto_update_check", value)
    /** Update checks also offer GitHub prereleases (test builds), off by default. */
    fun updatePrereleases(context: Context): Boolean = bool(context, "update_prereleases", false)
    fun setUpdatePrereleases(context: Context, value: Boolean) = setBool(context, "update_prereleases", value)
    /** Whether you were asked (once) if the app may check for updates; until then it never checks on its own. */
    fun listTipShown(context: Context): Boolean = bool(context, "list_tip_shown", false)
    fun setListTipShown(context: Context, value: Boolean) = setBool(context, "list_tip_shown", value)
    fun alertTipShown(context: Context): Boolean = bool(context, "alert_tip_shown", false)
    fun setAlertTipShown(context: Context, value: Boolean) = setBool(context, "alert_tip_shown", value)
    fun updateCheckAsked(context: Context): Boolean = bool(context, "update_check_asked", false)
    fun setUpdateCheckAsked(context: Context, value: Boolean) = setBool(context, "update_check_asked", value)
    fun lastUpdateCheck(context: Context): Long = sp(context).getLong("last_update_check", 0L)
    fun setLastUpdateCheck(context: Context, value: Long) = sp(context).edit { putLong("last_update_check", value) }
    /**
     * Map device filter (a [com.rfsentinel.app.ui.DeviceFilter] name). Older
     * versions had only "all devices" on/off: off becomes Flagged.
     */
    /** Where the live map last looked; remembered only with GPS tagging on, like the other saved positions. */
    fun lastMapCenter(context: Context): Pair<Double, Double>? {
        if (!gpsTaggingEnabled(context)) return null
        val parts = sp(context).getString("map_center", null)?.split(',') ?: return null
        val lat = parts.getOrNull(0)?.toDoubleOrNull() ?: return null
        val lon = parts.getOrNull(1)?.toDoubleOrNull() ?: return null
        return lat to lon
    }

    fun saveMapView(context: Context, lat: Double, lon: Double, zoom: Double) = sp(context).edit {
        putFloat("map_zoom", zoom.toFloat())
        if (gpsTaggingEnabled(context)) putString("map_center", "$lat,$lon") else remove("map_center")
    }

    fun mapFilter(context: Context): String =
        sp(context).getString("map_filter", null) ?: if (bool(context, "map_show_all", true)) "ALL" else "FLAGGED"
    fun setMapFilter(context: Context, name: String) = sp(context).edit { putString("map_filter", name) }

    /** The device lists' Sort by / Group by (see ui.DeviceOrder), shared by the main screen and snapshots. */
    fun listSort(context: Context): String? = sp(context).getString("list_sort", null)
    fun setListSort(context: Context, name: String) = sp(context).edit { putString("list_sort", name) }
    fun listGroup(context: Context): String? = sp(context).getString("list_group", null)
    fun setListGroup(context: Context, name: String) = sp(context).edit { putString("list_group", name) }

    /** Last destinations picked (newest first, kept on this phone only). */
    fun recentDestinations(context: Context): List<com.rfsentinel.app.nav.Place> = places(context, "recent_destinations")
    fun addRecentDestination(context: Context, d: com.rfsentinel.app.nav.Place) {
        val list = (listOf(d) + recentDestinations(context).filterNot { sameSpot(it, d) }).take(8)
        savePlaces(context, "recent_destinations", list)
    }
    fun clearRecentDestinations(context: Context) = placesSp(context).edit { remove("recent_destinations") }

    // ---- navigation ----

    /**
     * Home, Work, starred and recent places live in a file of their own, which the cloud backup rules leave out
     * (an address is not something to upload to a Google account). Recents used to sit in the main file, which is
     * backed up: they are moved over the first time this is opened.
     */
    private fun placesSp(c: Context): android.content.SharedPreferences {
        val own = c.getSharedPreferences(PLACES_FILE, Context.MODE_PRIVATE)
        val main = sp(c)
        for (key in PLACE_KEYS) if (main.contains(key)) {
            if (!own.contains(key)) main.getString(key, null)?.let { v -> own.edit { putString(key, v) } }
            main.edit { remove(key) }
        }
        return own
    }
    private const val PLACES_FILE = "nav_places"
    private val PLACE_KEYS = listOf("recent_destinations", "nav_home", "nav_work", "nav_favorites")

    private fun places(c: Context, key: String): List<com.rfsentinel.app.nav.Place> = runCatching {
        val json = placesSp(c).getString(key, null) ?: return emptyList()
        com.google.gson.Gson().fromJson(json, Array<com.rfsentinel.app.nav.Place>::class.java).toList()
    }.getOrDefault(emptyList())
    private fun savePlaces(c: Context, key: String, list: List<com.rfsentinel.app.nav.Place>) =
        placesSp(c).edit { putString(key, com.google.gson.Gson().toJson(list)) }
    private fun sameSpot(a: com.rfsentinel.app.nav.Place, b: com.rfsentinel.app.nav.Place) =
        kotlin.math.abs(a.lat - b.lat) < 0.0002 && kotlin.math.abs(a.lon - b.lon) < 0.0002

    /** Home and Work, saved from the search screen (null = not set). Kept on this phone only. */
    fun navHome(context: Context): com.rfsentinel.app.nav.Place? = places(context, "nav_home").firstOrNull()
    fun setNavHome(context: Context, p: com.rfsentinel.app.nav.Place?) =
        if (p == null) placesSp(context).edit { remove("nav_home") } else savePlaces(context, "nav_home", listOf(p))
    fun navWork(context: Context): com.rfsentinel.app.nav.Place? = places(context, "nav_work").firstOrNull()
    fun setNavWork(context: Context, p: com.rfsentinel.app.nav.Place?) =
        if (p == null) placesSp(context).edit { remove("nav_work") } else savePlaces(context, "nav_work", listOf(p))

    /** Starred places. */
    fun navFavorites(context: Context): List<com.rfsentinel.app.nav.Place> = places(context, "nav_favorites")
    fun isNavFavorite(context: Context, p: com.rfsentinel.app.nav.Place) = navFavorites(context).any { sameSpot(it, p) }
    /** Stars [p], or un-stars it when it already is. Returns whether it is a favourite now. */
    fun toggleNavFavorite(context: Context, p: com.rfsentinel.app.nav.Place): Boolean {
        val list = navFavorites(context)
        val now = list.none { sameSpot(it, p) }
        savePlaces(context, "nav_favorites", if (now) (listOf(p) + list).take(40) else list.filterNot { sameSpot(it, p) })
        return now
    }
    /** Gives a starred place your own name; the new place, or null when it isn't starred. */
    fun renameNavFavorite(context: Context, p: com.rfsentinel.app.nav.Place, name: String): com.rfsentinel.app.nav.Place? {
        val list = navFavorites(context)
        val i = list.indexOfFirst { sameSpot(it, p) }.takeIf { it >= 0 } ?: return null
        val renamed = list[i].copy(name = name.trim().ifEmpty { list[i].name })
        savePlaces(context, "nav_favorites", list.toMutableList().also { it[i] = renamed })
        return renamed
    }
    fun clearNavPlaces(context: Context) = placesSp(context).edit { remove("nav_home"); remove("nav_work"); remove("nav_favorites") }

    /** Spoken driving directions (default on). Separate from the alert voice and its mute / snooze. */
    fun navVoice(context: Context): Boolean = bool(context, "nav_voice", true)
    fun setNavVoice(context: Context, v: Boolean) = setBool(context, "nav_voice", v)
    /** While guiding, a map left on "automatic" turns to its night look after sunset (default on). */
    fun navAutoNight(context: Context): Boolean = bool(context, "nav_auto_night", true)
    fun setNavAutoNight(context: Context, v: Boolean) = setBool(context, "nav_auto_night", v)
    /** Starting guidance to a destination starts the scan too (default on); a scan already running is left alone. */
    fun navStartScan(context: Context): Boolean = bool(context, "nav_start_scan", true)
    fun setNavStartScan(context: Context, v: Boolean) = setBool(context, "nav_start_scan", v)
    /** Keep the screen on while guiding (default on, as navigation apps do). */
    fun navKeepScreenOn(context: Context): Boolean = bool(context, "nav_keep_screen_on", true)
    fun setNavKeepScreenOn(context: Context, v: Boolean) = setBool(context, "nav_keep_screen_on", v)
    /** Routes avoid tolls / highways / ferries when these are on (defaults for every route; each can be changed per route). */
    fun navAvoidTolls(context: Context): Boolean = bool(context, "nav_avoid_tolls", false)
    fun setNavAvoidTolls(context: Context, v: Boolean) = setBool(context, "nav_avoid_tolls", v)
    fun navAvoidHighways(context: Context): Boolean = bool(context, "nav_avoid_highways", false)
    fun setNavAvoidHighways(context: Context, v: Boolean) = setBool(context, "nav_avoid_highways", v)
    fun navAvoidFerries(context: Context): Boolean = bool(context, "nav_avoid_ferries", false)
    fun setNavAvoidFerries(context: Context, v: Boolean) = setBool(context, "nav_avoid_ferries", v)
    /** Routes go round the known speed cameras / plate readers (the camera map's), where there is a way round. */
    fun navAvoidSpeedCameras(context: Context): Boolean = bool(context, "nav_avoid_speed_cameras", false)
    fun setNavAvoidSpeedCameras(context: Context, v: Boolean) = setBool(context, "nav_avoid_speed_cameras", v)
    fun navAvoidPlateReaders(context: Context): Boolean = bool(context, "nav_avoid_plate_readers", false)
    fun setNavAvoidPlateReaders(context: Context, v: Boolean) = setBool(context, "nav_avoid_plate_readers", v)
    /**
     * The app's units ([Units]): "auto" (imperial where the phone's region uses miles), "m" or "ft". Before there was one
     * setting for the whole app, navigation had its own ("km" / "mi"): a choice made there carries over.
     */
    fun units(context: Context): String = sp(context).getString("device_units", null)
        ?: when (sp(context).getString("nav_units", null)) { "km" -> "m"; "mi" -> "ft"; else -> "auto" }
    fun setUnits(context: Context, v: String) = sp(context).edit { putString("device_units", v) }
    /** Tracker "following you" warnings paused until this time (epoch ms). */
    fun trackerFollowPausedUntil(context: Context): Long = sp(context).getLong("tracker_follow_paused_until", 0L)
    fun setTrackerFollowPausedUntil(context: Context, value: Long) = sp(context).edit { putLong("tracker_follow_paused_until", value) }
    /** Bluetooth address of the OUI-SPY board to connect to while scanning (null = none). */
    /** The RFS-32 boards and the Meshtastic or MeshCore radios used over Bluetooth ([com.rfsentinel.app.esp.BoardList]). */
    fun boards(context: Context): List<com.rfsentinel.app.esp.SavedBoard> = sp(context).let {
        com.rfsentinel.app.esp.BoardList.read(it.getString("mesh_radios", null), it.getString("mesh_radio", null), it.getString("board_firmware", null))
    }
    /** The first is also kept where versions with a single radio look for it. */
    fun setBoards(context: Context, list: List<com.rfsentinel.app.esp.SavedBoard>) = sp(context).edit {
        putString("mesh_radios", com.rfsentinel.app.esp.BoardList.write(list))
        putString("mesh_radio", list.firstOrNull()?.address)
        putString("board_firmware", list.firstOrNull()?.firmware)
    }
    /** Which of a Uniden scanner's calls alert. */
    fun scannerAlerts(context: Context) = com.rfsentinel.app.sdr.Uniden.Alerts.entries[int(context, "scanner_alerts", 1).coerceIn(0, 2)]
    /** The phone's position goes to the Uniden scanner, for its location-based scanning (off by default: it replaces the one set there). */
    fun scannerPosition(context: Context): Boolean = bool(context, "scanner_position", false)
    fun setScannerPosition(context: Context, value: Boolean) = setBool(context, "scanner_position", value)
    /** The Wear OS app on the user's paired watch shows this scan (off by default). */
    fun watchApp(context: Context): Boolean = bool(context, "watch_app", false)
    fun setWatchApp(context: Context, value: Boolean) = setBool(context, "watch_app", value)
    /** A Uniden scanner on the WiFi: its address; empty = off. */
    fun scannerAddress(context: Context) = str(context, "scanner_address")
    fun setScannerAddress(context: Context, v: String) = setStr(context, "scanner_address", v)
    fun setScannerAlerts(context: Context, v: Int) = sp(context).edit { putInt("scanner_alerts", v) }
    /** The paired radar detector's address. The key and the default kind are from when only the Valentine One was supported. */
    fun radarDetector(context: Context): String? = sp(context).getString("valentine_one", null)
    fun radarDetectorKind(context: Context) = com.rfsentinel.app.esp.RadarDetector.Kind.entries
        .firstOrNull { it.name == sp(context).getString("radar_detector_kind", null) } ?: com.rfsentinel.app.esp.RadarDetector.Kind.V1
    fun radarDetectorName(context: Context): String? = sp(context).getString("radar_detector_name", null)
    fun setRadarDetector(context: Context, address: String?, kind: com.rfsentinel.app.esp.RadarDetector.Kind? = null, name: String? = null) = sp(context).edit {
        putString("valentine_one", address); putString("radar_detector_kind", kind?.name); putString("radar_detector_name", name)
    }

    /** The OUI-SPY boards used over Bluetooth, in the order they were chosen (one address alone is how a single board was always kept). */
    fun ouiSpyBoards(context: Context): List<String> = sp(context).getString("ouispy_board", null)?.split(',')?.filter { it.isNotBlank() }.orEmpty()
    fun setOuiSpyBoards(context: Context, addresses: List<String>) = sp(context).edit {
        if (addresses.isEmpty()) remove("ouispy_board") else putString("ouispy_board", addresses.distinct().joinToString(","))
    }
    /** ESP32 boards used over their own USB port, newest first, by WiFi address ([com.rfsentinel.app.esp.OwnBoards]). */
    fun usbBoards(context: Context): List<String> = sp(context).getString("usb_boards", null)?.split(',').orEmpty()
    fun setUsbBoards(context: Context, list: List<String>) = sp(context).edit { putString("usb_boards", list.joinToString(",")) }
    /** The channels USB WiFi adapters hop (Settings › External hardware). The phone's own WiFi always lists every band. */
    /** POLICE: every channel, but 5 GHz 149-165, where police vehicle gear often sits, about 60 % of the time ([com.rfsentinel.app.usb.HopPlan]). */
    enum class WifiBand { ALL, MOSTLY_LOW, LOW, HIGH, POLICE }
    fun wifiBand(context: Context): WifiBand =
        runCatching { WifiBand.valueOf(sp(context).getString("wifi_band", null)!!) }.getOrDefault(WifiBand.ALL)
    fun setWifiBand(context: Context, band: WifiBand) = sp(context).edit { putString("wifi_band", band.name) }

    /** Settings › USB WiFi raw signals: what an MT7921AU adapter does with its raw-signal (I/Q) capture. */
    enum class WifiRaw { AUTO, MIX, ONLY, OFF }
    fun wifiRaw(context: Context): WifiRaw =
        runCatching { WifiRaw.valueOf(sp(context).getString("wifi_raw", null)!!) }.getOrDefault(WifiRaw.AUTO)
    fun setWifiRaw(context: Context, mode: WifiRaw) = sp(context).edit { putString("wifi_raw", mode.name) }

    /** Whether the screen stays on while an RF Sentinel screen is open. */
    enum class ScreenMode { ALWAYS_ON, ON_WHILE_CHARGING, NORMAL }
    fun screenMode(context: Context): ScreenMode =
        runCatching { ScreenMode.valueOf(sp(context).getString("screen_mode", null)!!) }.getOrDefault(ScreenMode.ON_WHILE_CHARGING)
    fun setScreenMode(context: Context, mode: ScreenMode) = sp(context).edit { putString("screen_mode", mode.name) }
    /** When the US & Canada plate readers were last downloaded from DeFlock (0 = never). */
    fun deflockUpdated(context: Context): Long = sp(context).getLong("deflock_updated", 0L)
    fun setDeflockUpdated(context: Context, time: Long) = sp(context).edit { putLong("deflock_updated", time) }
    /** The ExCam link page imported (its newest database is fetched weekly on Wi-Fi); "" for a plain file. */
    fun excamLink(context: Context): String = sp(context).getString("excam_link", "") ?: ""
    fun setExcamLink(context: Context, url: String) = sp(context).edit { putString("excam_link", url) }
    /** "name|date|revision|count|time" of the imported ExCam database; "" when none. */
    fun excamInfo(context: Context): String = sp(context).getString("excam_info", "") ?: ""
    fun setExcamInfo(context: Context, info: String) = sp(context).edit { putString("excam_info", info) }
    /** Have the OUI-SPY board relay every network and Bluetooth device it hears (its Wardrive engine). */
    fun ouiSpyRelayAll(context: Context): Boolean = bool(context, "ouispy_relay_all", true)
    fun setOuiSpyRelayAll(context: Context, value: Boolean) = setBool(context, "ouispy_relay_all", value)
    /** What a mesh radio running RFS-32 firmware relays: WiFi it hears, Bluetooth it hears, WiFi clients' traffic. */
    fun boardRelayWifi(context: Context): Boolean = bool(context, "board_relay_wifi", true)
    fun setBoardRelayWifi(context: Context, value: Boolean) = setBool(context, "board_relay_wifi", value)
    fun boardRelayBle(context: Context): Boolean = bool(context, "board_relay_ble", true)
    fun setBoardRelayBle(context: Context, value: Boolean) = setBool(context, "board_relay_ble", value)
    fun boardRelayClients(context: Context): Boolean = bool(context, "board_relay_clients", true)
    fun setBoardRelayClients(context: Context, value: Boolean) = setBool(context, "board_relay_clients", value)
    /** The ESP32-C5 relay board spends part of its time on 5.9 GHz vehicle radio. Off by default: it hears less WiFi meanwhile. */
    fun boardRelayV2x(context: Context): Boolean = bool(context, "board_relay_v2x", false)
    fun setBoardRelayV2x(context: Context, value: Boolean) = setBool(context, "board_relay_v2x", value)
    /** The board last linked can do that. */
    fun boardV2xCapable(context: Context): Boolean = bool(context, "board_v2x_capable", false)
    fun setBoardV2xCapable(context: Context, value: Boolean) = setBool(context, "board_v2x_capable", value)
    /** The RFS-32 Mesh board keeps watching once the phone leaves and sends matches to the Sentinel Link group ([com.rfsentinel.app.esp.BoardAlone]). */
    fun boardAlone(context: Context): Boolean = bool(context, "board_alone", false)
    fun setBoardAlone(context: Context, value: Boolean) = setBool(context, "board_alone", value)
    /** The paired board's firmware can watch without the phone (RFS-32 0.2.0 and later on a Meshtastic board). */
    fun boardAloneCapable(context: Context): Boolean = bool(context, "board_alone_capable", false)
    fun setBoardAloneCapable(context: Context, value: Boolean) = setBool(context, "board_alone_capable", value)
    /** The board at [address] runs RFS-32 [version]. */
    fun setBoardFirmware(context: Context, address: String, version: String) {
        val now = boards(context)
        val next = com.rfsentinel.app.esp.BoardList.update(now, address) { it.copy(firmware = version) }
        if (next != now) setBoards(context, next)
    }
    /** The OUI-SPY detection engines to switch on (all by default; Flock off where there are no Flock cameras). */
    fun ouiSpyEngines(context: Context): List<Int> {
        val off = sp(context).getStringSet("ouispy_engines_off", emptySet()).orEmpty()
        return com.rfsentinel.app.esp.OuiSpyBleProtocol.ENGINES.filter { it.toString() !in off }
    }
    fun setOuiSpyEngines(context: Context, on: List<Int>) = sp(context).edit {
        putStringSet("ouispy_engines_off", com.rfsentinel.app.esp.OuiSpyBleProtocol.ENGINES.filter { it !in on }.map { it.toString() }.toSet())
    }
    /** Keep the phone's own Bluetooth scan running while the OUI-SPY board is live (off: the board scans alone). */
    fun ouiSpyPhoneBle(context: Context): Boolean = bool(context, "ouispy_phone_ble", true)
    fun setOuiSpyPhoneBle(context: Context, value: Boolean) = setBool(context, "ouispy_phone_ble", value)
    /** Two- or three-word spoken alerts ("Body cam", "Speed camera, 50") instead of full labels. */
    fun shortVoice(context: Context): Boolean = bool(context, "short_voice", false)
    fun setShortVoice(context: Context, value: Boolean) = setBool(context, "short_voice", value)
    /** A WiFi alert also says the network's name ("Police car, network Fleet 12"). */
    fun voiceSsid(context: Context): Boolean = bool(context, "voice_ssid", false)
    fun setVoiceSsid(context: Context, value: Boolean) = setBool(context, "voice_ssid", value)

    /** Leave Apple Find My tags (AirTags and compatible) out of the Trackers category. */
    /** Keep the WiFi network names devices around you ask for (USB WiFi adapter / ESP32 Marauder). */
    fun recordProbes(context: Context): Boolean = bool(context, "record_probes", false)
    fun setRecordProbes(context: Context, value: Boolean) = sp(context).edit().putBoolean("record_probes", value).apply()

    fun excludeAirTags(context: Context): Boolean = bool(context, "exclude_airtags", false)
    fun setExcludeAirTags(context: Context, value: Boolean) {
        setBool(context, "exclude_airtags", value)
        com.rfsentinel.app.ui.DeviceFilter.excludeAirTags = value
    }

    /** Alert each time the phone switches to another serving cell tower (off by default: frequent while driving). */
    fun cellChangeAlerts(context: Context): Boolean = bool(context, "cell_change_alerts", false)
    fun setCellChangeAlerts(context: Context, value: Boolean) = setBool(context, "cell_change_alerts", value)
    /** Map layer: ordinary CCTV cameras mapped in OpenStreetMap (off by default); private ones on request. */
    fun showCctv(context: Context): Boolean = bool(context, "show_cctv", false)
    fun setShowCctv(context: Context, value: Boolean) = setBool(context, "show_cctv", value)
    /** US temporary flight restrictions (FAA) on the map; downloads only while the map shows the US. */
    fun showTfr(context: Context): Boolean = bool(context, "show_tfr", true)
    fun setShowTfr(context: Context, value: Boolean) = setBool(context, "show_tfr", value)
    fun cctvPrivate(context: Context): Boolean = bool(context, "cctv_private", false)
    fun setCctvPrivate(context: Context, value: Boolean) = setBool(context, "cctv_private", value)

    /** Live map turned to the direction of travel instead of north up (map button; off = north up). */
    fun mapHeadingUp(context: Context): Boolean = bool(context, "map_heading_up", false)
    fun setMapHeadingUp(context: Context, value: Boolean) = setBool(context, "map_heading_up", value)

    fun showCellTowers(context: Context): Boolean = bool(context, "show_cell_towers", false)
    fun setShowCellTowers(context: Context, value: Boolean) = setBool(context, "show_cell_towers", value)
    fun showKnownAlpr(context: Context): Boolean = bool(context, "show_known_alpr", true)
    fun setShowKnownAlpr(context: Context, value: Boolean) = setBool(context, "show_known_alpr", value)

    /** Start scanning when the phone connects to the car (chosen Bluetooth devices, or Android Auto). */
    fun carAutoStart(context: Context): Boolean = bool(context, "car_auto_start", false)
    fun setCarAutoStart(context: Context, value: Boolean) = setBool(context, "car_auto_start", value)
    /** Bluetooth addresses of the user's car(s). */
    fun carDevices(context: Context): Set<String> = sp(context).getStringSet("car_devices", emptySet()) ?: emptySet()
    fun setCarDevices(context: Context, value: Set<String>) = sp(context).edit { putStringSet("car_devices", value) }
    /** True while the running scan was started by the car (so leaving the car may stop it). */
    fun startedByCar(context: Context): Boolean = bool(context, "started_by_car", false)
    fun setStartedByCar(context: Context, value: Boolean) = setBool(context, "started_by_car", value)
    /** Record a trace while in the car (chosen Bluetooth devices, or Android Auto). */
    fun carAutoRecord(context: Context): Boolean = bool(context, "car_auto_record", false)
    fun setCarAutoRecord(context: Context, value: Boolean) = setBool(context, "car_auto_record", value)
    /** Leaving the car stops the scan after a minute instead of at once, so a short drop of wireless Android Auto doesn't end it. */
    fun carStopWait(context: Context): Boolean = bool(context, "car_stop_wait", false)
    fun setCarStopWait(context: Context, value: Boolean) = setBool(context, "car_stop_wait", value)
    /** Start the chosen music app playing when the phone connects to the car's Bluetooth ([carMusicApp]). */
    fun carMusic(context: Context): Boolean = bool(context, "car_music", false)
    fun setCarMusic(context: Context, value: Boolean) = setBool(context, "car_music", value)
    /** The music app's package name, or null before one is chosen. */
    fun carMusicApp(context: Context): String? = sp(context).getString("car_music_app", null)
    fun setCarMusicApp(context: Context, value: String?) = sp(context).edit { putString("car_music_app", value) }
    /** True while the trace being recorded was started by the car (so leaving the car saves it). */
    fun recordingByCar(context: Context): Boolean = bool(context, "recording_by_car", false)
    fun setRecordingByCar(context: Context, value: Boolean) = setBool(context, "recording_by_car", value)

    /** Floating threat bubble over other apps while scanning. */
    /** Floating mini map with the devices around you, drawn over other apps while scanning. */
    fun floatingMap(context: Context): Boolean = bool(context, "floating_map", false)
    fun setFloatingMap(context: Context, value: Boolean) = setBool(context, "floating_map", value)

    /** Radar-detector mode: after a device alert, keep beeping faster as its signal gets stronger. */
    fun radarBeep(context: Context): Boolean = bool(context, "radar_beep", false)
    fun setRadarBeep(context: Context, value: Boolean) = setBool(context, "radar_beep", value)
    /** A device a USB WiFi adapter stops hearing stops alerting and beeping right away, without waiting for a phone scan. */
    fun usbQuickClear(context: Context): Boolean = bool(context, "usb_quick_clear", true)
    /** USB WiFi: hold a police-type hit's channel and read it about ten times a second (closer / farther). */
    fun usbLockOn(context: Context): Boolean = bool(context, "usb_lock_on", true)
    fun setUsbLockOn(context: Context, value: Boolean) = setBool(context, "usb_lock_on", value)
    /** Police-type hits say whether they are ahead, behind or moving with you ([com.rfsentinel.app.detect.Direction]). */
    fun hitDirection(context: Context): Boolean = bool(context, "hit_direction", true)
    fun setHitDirection(context: Context, value: Boolean) = setBool(context, "hit_direction", value)
    /** USB WiFi: the adapter's two antennas point ahead (path A) and back (path B). */
    fun usbFrontRear(context: Context): Boolean = bool(context, "usb_front_rear", false)
    fun setUsbFrontRear(context: Context, value: Boolean) = setBool(context, "usb_front_rear", value)
    fun setUsbQuickClear(context: Context, value: Boolean) = setBool(context, "usb_quick_clear", value)

    /** Radar-detector sound style: Ka / K / X style tones, startup sweep, "GPS connected", short voice. */
    fun detectorSound(context: Context): Boolean = bool(context, "detector_sound", false)
    fun setDetectorSound(context: Context, value: Boolean) = setBool(context, "detector_sound", value)

    /**
     * Radar-detector sound effect: 0 = by strength (1 strong, 2 probable, 3 weak, 4 following),
     * 1-4 = always that effect. The proximity beeps use a pulse of the same effect.
     */
    /** The name of the user's own sound for an alert level ([OwnSounds]). */
    fun ownSoundName(context: Context, level: String): String = str(context, "own_sound_$level")
    fun setOwnSoundName(context: Context, level: String, name: String) = sp(context).edit { putString("own_sound_$level", name) }
    fun detectorEffect(context: Context): Int = int(context, "detector_effect", 0).coerceIn(0, 4)
    fun setDetectorEffect(context: Context, value: Int) = setInt(context, "detector_effect", value.coerceIn(0, 4))

    /** Radar-detector sound style: the power-on sweep when a scan starts (off by default). */
    fun startupSweep(context: Context): Boolean = bool(context, "startup_sweep", false)
    fun setStartupSweep(context: Context, value: Boolean) = setBool(context, "startup_sweep", value)

    /** Radar-detector sound style: say "GPS connected" when the GPS locks (on by default). */
    fun gpsVoice(context: Context): Boolean = bool(context, "gps_voice", true)
    fun setGpsVoice(context: Context, value: Boolean) = setBool(context, "gps_voice", value)

    /** Play the intro sound when a scan starts. */
    fun scanIntro(context: Context): Boolean = bool(context, "scan_intro", false)
    fun setScanIntro(context: Context, value: Boolean) = setBool(context, "scan_intro", value)

    // ---- RTL-SDR radio (Settings > RTL-SDR radio) ----

    private fun str(c: Context, key: String) = sp(c).getString(key, "").orEmpty()
    private fun setStr(c: Context, key: String, v: String) = sp(c).edit { putString(key, v) }

    /** Report a radio from this many dB above the noise (15-50; 30 = the original sensitivity). */
    fun radioMinSnr(context: Context): Int = int(context, "radio_min_snr", com.rfsentinel.app.sdr.RadioWatch.DEFAULT_MIN_SNR)
        .coerceIn(com.rfsentinel.app.sdr.RadioWatch.MIN_SNR_SETTING, com.rfsentinel.app.sdr.RadioWatch.MAX_SNR_SETTING)
    fun setRadioMinSnr(context: Context, v: Int) = setInt(context, "radio_min_snr",
        v.coerceIn(com.rfsentinel.app.sdr.RadioWatch.MIN_SNR_SETTING, com.rfsentinel.app.sdr.RadioWatch.MAX_SNR_SETTING))
    /** Built-in bands switched off ("700", "800", "vhf", "uhf"). */
    fun radioBandsOff(context: Context): Set<String> = sp(context).getStringSet("radio_bands_off", emptySet()).orEmpty()

    /** Also sweep the cellular UPLINK bands for a transmitter travelling near you (experimental, off by default). */
    fun radioCellOn(context: Context): Boolean = bool(context, "radio_cell_on", false)
    fun setRadioCellOn(context: Context, value: Boolean) = setBool(context, "radio_cell_on", value)
    /** Also look for DMR handsets' time slots on the shared bands (experimental, off by default: sweeps take longer). */
    fun radioDmrOn(context: Context): Boolean = bool(context, "radio_dmr_on", false)
    fun setRadioDmrOn(context: Context, value: Boolean) = setBool(context, "radio_dmr_on", value)
    /** The 5 MHz TETRA band to watch, by its start in MHz ([com.rfsentinel.app.sdr.RadioWatch.TETRA_STARTS]). */
    fun radioTetraStart(context: Context): Int = int(context, "radio_tetra_start", 380)
        .takeIf { it in com.rfsentinel.app.sdr.RadioWatch.TETRA_STARTS } ?: 380
    fun setRadioTetraStart(context: Context, mhz: Int) = setInt(context, "radio_tetra_start", mhz)
    /** Also sweep the TETRA handset band ([radioTetraStart]); on by default where the phone's region uses TETRA. */
    fun radioTetraOn(context: Context): Boolean = bool(context, "radio_tetra_on", tetraRegion(java.util.Locale.getDefault().country))
    fun setRadioTetraOn(context: Context, value: Boolean) = setBool(context, "radio_tetra_on", value)
    /** TETRA only: every SDR watches the TETRA band nonstop and the other SDR scans pause (off by default). */
    fun radioTetraOnly(context: Context): Boolean = bool(context, "radio_tetra_only", false)
    fun setRadioTetraOnly(context: Context, value: Boolean) = setBool(context, "radio_tetra_only", value)
    /** Spoken alerts don't wait for a pause in radio voice (GitHub issue #25). */
    /** Settings › Location › Fixed position: (lat, lon) when on and valid, else null. Stands in for GPS only while there's no fix. */
    fun fixedPosition(context: Context): Pair<Double, Double>? {
        if (!bool(context, "fixed_pos_on", false)) return null
        val lat = sp(context).getString("fixed_lat", null)?.toDoubleOrNull() ?: return null
        val lon = sp(context).getString("fixed_lon", null)?.toDoubleOrNull() ?: return null
        return (lat to lon).takeIf { lat in -90.0..90.0 && lon in -180.0..180.0 && !(lat == 0.0 && lon == 0.0) }
    }
    fun fixedPositionOn(context: Context): Boolean = bool(context, "fixed_pos_on", false)
    fun fixedPositionText(context: Context): Pair<String, String> =
        sp(context).getString("fixed_lat", null).orEmpty() to sp(context).getString("fixed_lon", null).orEmpty()
    fun setFixedPosition(context: Context, on: Boolean, lat: String, lon: String) = sp(context).edit {
        putBoolean("fixed_pos_on", on); putString("fixed_lat", lat.trim()); putString("fixed_lon", lon.trim())
    }
    fun voiceOverRadio(context: Context): Boolean = bool(context, "voice_over_radio", false)
    fun setVoiceOverRadio(context: Context, value: Boolean) = setBool(context, "voice_over_radio", value)

    /** TETRA City mode: only stronger bursts count (off: Highway, the most sensitive). */
    fun radioTetraCity(context: Context): Boolean = bool(context, "radio_tetra_city", false)
    fun setRadioTetraCity(context: Context, value: Boolean) = setBool(context, "radio_tetra_city", value)
    /** One SDR on TETRA: three hops, fast hops, hold on a burst (all off by default). */
    fun radioTetraHops(context: Context) = com.rfsentinel.app.sdr.TetraWatch.Hops(
        bool(context, "radio_tetra_three", false), bool(context, "radio_tetra_fast", false), bool(context, "radio_tetra_hold", false))
    fun setRadioTetraHop(context: Context, key: String, value: Boolean) = setBool(context, "radio_tetra_$key", value)
    /** Beeps while a TETRA radio is heard, faster as it gets stronger (on by default). */
    fun radioTetraBeep(context: Context): Boolean = bool(context, "radio_tetra_beep", true)
    fun setRadioTetraBeep(context: Context, value: Boolean) = setBool(context, "radio_tetra_beep", value)
    /** Europe's emergency services use TETRA on 380-385 MHz (from the phone's language region, not its location). */
    fun tetraRegion(country: String) = country.uppercase() in TETRA_REGIONS
    private val TETRA_REGIONS = setOf("AT", "BE", "BG", "CH", "CY", "CZ", "DE", "DK", "EE", "ES", "FI", "FR", "GB", "GR", "HR",
        "HU", "IE", "IS", "IT", "LI", "LT", "LU", "LV", "MT", "NL", "NO", "PL", "PT", "RO", "SE", "SI", "SK")
    fun setRadioBandsOff(context: Context, v: Set<String>) = sp(context).edit { putStringSet("radio_bands_off", v) }
    /** Settings › Network SDR: an rtl_tcp server as "host" or "host:port"; empty = off. */
    fun networkSdr(context: Context) = str(context, "network_sdr")
    fun setNetworkSdr(context: Context, v: String) = setStr(context, "network_sdr", v)
    /** The user's own bands, one "start-end MHz label" per line. */
    /** Sentinel Link: what linked Sentinels hear is saved in this phone's History too. */
    fun saveLinked(context: Context) = bool(context, "save_linked", true)
    fun setSaveLinked(context: Context, v: Boolean) = setBool(context, "save_linked", v)
    /** Each logged match also goes to TAK as a CoT marker ([com.rfsentinel.app.link.TakCot]), off by default. */
    fun takOn(context: Context) = bool(context, "tak_on", false)
    fun setTakOn(context: Context, v: Boolean) = setBool(context, "tak_on", v)
    /** "host:port" for TAK, TAK's own multicast by default. */
    fun takTarget(context: Context) = str(context, "tak_target").ifBlank { com.rfsentinel.app.link.TakCot.DEFAULT_TARGET }
    fun setTakTarget(context: Context, v: String) = setStr(context, "tak_target", v.trim())
    /** Linked phones with a USB WiFi adapter each visit part of the channels ([com.rfsentinel.app.usb.UsbWifi.linkSplit]). */
    fun linkWifiShare(context: Context) = bool(context, "link_wifi_share", false)
    fun setLinkWifiShare(context: Context, v: Boolean) = setBool(context, "link_wifi_share", v)
    fun radioCustomBands(context: Context) = str(context, "radio_custom_bands")
    fun setRadioCustomBands(context: Context, v: String) = setStr(context, "radio_custom_bands", v)
    /** Ranges never to report, one "start-end MHz" per line (e.g. a business band). */
    fun radioExcluded(context: Context) = str(context, "radio_excluded")
    fun setRadioExcluded(context: Context, v: String) = setStr(context, "radio_excluded", v)
    /** Frequencies to watch, one "MHz label" per line. */
    fun radioTargets(context: Context) = str(context, "radio_targets")
    fun setRadioTargets(context: Context, v: String) = setStr(context, "radio_targets", v)
    /** Say the frequency (and its name when known) instead of "Radio transmitting nearby". */
    fun radioSpeakFreq(context: Context): Boolean = bool(context, "radio_speak_freq", false)
    fun setRadioSpeakFreq(context: Context, v: Boolean) = setBool(context, "radio_speak_freq", v)
    /** Radio sweep › Play voice transmissions ([com.rfsentinel.app.sdr.SdrRadio.sweepListen]). */
    fun radioListen(context: Context): Boolean = bool(context, "radio_listen", false)
    fun setRadioListen(context: Context, v: Boolean) = setBool(context, "radio_listen", v)
    /** Radio sweep › Record voice transmissions ([com.rfsentinel.app.sdr.SdrRadio.sweepRecord]). */
    fun radioRecord(context: Context): Boolean = bool(context, "radio_record", false)
    fun setRadioRecord(context: Context, v: Boolean) = setBool(context, "radio_record", v)
    /** Radio sweep › Skip transmissions without speech ([com.rfsentinel.app.sdr.SdrRadio.sweepSpeechOnly]). */
    fun radioSpeechOnly(context: Context): Boolean = bool(context, "radio_speech_only", false)
    fun setRadioSpeechOnly(context: Context, v: Boolean) = setBool(context, "radio_speech_only", v)
    /** Call out "closer" / "farther" after the signal moved this many dB (0 = off). */
    fun radioTrendDb(context: Context): Int = int(context, "radio_trend_db", 6).coerceIn(0, 20)
    fun setRadioTrendDb(context: Context, v: Int) = setInt(context, "radio_trend_db", v.coerceIn(0, 20))
    /** A hit matches a named frequency within ± this many kHz. */
    fun radioMatchKhz(context: Context): Int = int(context, "radio_match_khz", 7).coerceIn(1, 50)
    fun setRadioMatchKhz(context: Context, v: Int) = setInt(context, "radio_match_khz", v.coerceIn(1, 50))
    /** The RTL-SDR as an ADS-B aircraft receiver on 1090 MHz (off by default). */
    fun sdrAdsb(context: Context): Boolean = bool(context, "sdr_adsb", false)
    fun setSdrAdsb(context: Context, v: Boolean) { keepSdrSweep(context); setBool(context, "sdr_adsb", v) }
    /** The SDR's radio-activity sweep: on by default, unless ADS-B or P25 was switched on when they replaced it. */
    fun sdrSweep(context: Context): Boolean = bool(context, "sdr_sweep", !sdrAdsb(context) && !bool(context, "sdr_p25", false))
    fun setSdrSweep(context: Context, v: Boolean) = setBool(context, "sdr_sweep", v)
    /** The SDR follows a P25 control channel: on by default where P25 is used (the United States or Canada region picked). */
    fun sdrP25(context: Context): Boolean = bool(context, "sdr_p25",
        com.rfsentinel.app.oui.OuiWatchlist.getEnabledPresets(context).any { it == "us" || it == "canada" })
    fun setSdrP25(context: Context, v: Boolean) { keepSdrSweep(context); setBool(context, "sdr_p25", v) }
    /** The SDR decodes pager messages (off by default); they stay in memory ([com.rfsentinel.app.sdr.PagerLog]). */
    fun sdrPager(context: Context): Boolean = bool(context, "sdr_pager", false)
    fun setSdrPager(context: Context, v: Boolean) { keepSdrSweep(context); setBool(context, "sdr_pager", v) }
    /** The SDR listens for tire-pressure sensors (a car following you). Off by default. */
    fun sdrTpms(context: Context): Boolean = bool(context, "sdr_tpms", false)
    fun setSdrTpms(context: Context, v: Boolean) { keepSdrSweep(context); setBool(context, "sdr_tpms", v) }
    /** The SDR follows a Motorola SmartNet / SmartZone control channel. Off by default. */
    fun sdrSmartNet(context: Context): Boolean = bool(context, "sdr_smartnet", false)
    fun setSdrSmartNet(context: Context, v: Boolean) { keepSdrSweep(context); setBool(context, "sdr_smartnet", v) }
    /** The SDR as a UAT aircraft receiver on 978 MHz. Off by default. */
    fun sdrUat(context: Context): Boolean = bool(context, "sdr_uat", false)
    fun setSdrUat(context: Context, v: Boolean) { keepSdrSweep(context); setBool(context, "sdr_uat", v) }
    /** The SDR lists ships from their AIS reports. Off by default. */
    fun sdrAis(context: Context): Boolean = bool(context, "sdr_ais", false)
    fun setSdrAis(context: Context, v: Boolean) { keepSdrSweep(context); setBool(context, "sdr_ais", v) }
    /** The SDR waits for weather radio alerts. Off by default. */
    fun sdrWeather(context: Context): Boolean = bool(context, "sdr_weather", false)
    fun setSdrWeather(context: Context, v: Boolean) { keepSdrSweep(context); setBool(context, "sdr_weather", v) }
    /** The SDR lists APRS positions. Off by default. */
    fun sdrAprs(context: Context): Boolean = bool(context, "sdr_aprs", false)
    fun setSdrAprs(context: Context, v: Boolean) { keepSdrSweep(context); setBool(context, "sdr_aprs", v) }
    /** The SDR reads aircraft text messages. Off by default; they stay in memory like pages. */
    fun sdrAcars(context: Context): Boolean = bool(context, "sdr_acars", false)
    fun setSdrAcars(context: Context, v: Boolean) { keepSdrSweep(context); setBool(context, "sdr_acars", v) }
    /** The SDR plays aircraft radio. Off by default. */
    fun sdrAirband(context: Context): Boolean = bool(context, "sdr_airband", false)
    fun setSdrAirband(context: Context, v: Boolean) { keepSdrSweep(context); setBool(context, "sdr_airband", v) }
    /** "123.025 Helicopters" lines; empty: the whole band. */
    fun airbandFreqs(context: Context): String = str(context, "airband_freqs")
    fun setAirbandFreqs(context: Context, v: String) = sp(context).edit { putString("airband_freqs", v) }
    /** Your own car's tire sensors ("protocol:id"), learned on the phone so they never alert. */
    fun tpmsOwn(context: Context): Set<String> = sdrPrivate(context).getStringSet("tpms_own", emptySet()).orEmpty()
    fun addTpmsOwn(context: Context, key: String) = sdrPrivate(context).edit { putStringSet("tpms_own", (tpmsOwn(context) + key).toSet()) }
    /** When learning your car's sensors started (0: not yet). */
    fun tpmsLearnAt(context: Context): Long = sdrPrivate(context).getLong("tpms_learn_at", 0L)
    fun setTpmsLearnAt(context: Context, at: Long) = sdrPrivate(context).edit { putLong("tpms_learn_at", at) }
    fun forgetTpmsOwn(context: Context) = sdrPrivate(context).edit { remove("tpms_own"); remove("tpms_learn_at") }
    /** Your car's tire-sensor IDs and the control channels found here: out of cloud backups (res/xml backup rules). */
    private fun sdrPrivate(context: Context) = context.getSharedPreferences("sdr_private", Context.MODE_PRIVATE)
    /** Paging frequencies typed by the user, one per line in MHz: listened to instead of scanning for a channel. */
    fun pagerFreqs(context: Context) = str(context, "pager_freqs")
    fun setPagerFreqs(context: Context, v: String) = sp(context).edit { putString("pager_freqs", v) }
    /** The channel picked on the Pager messages screen, in Hz; 0 listens to all of [pagerFreqs]. */
    fun pagerChannel(context: Context): Long = sp(context).getLong("pager_channel", 0L)
    fun setPagerChannel(context: Context, hz: Long) = sp(context).edit { putLong("pager_channel", hz) }
    /** Pager messages screen: tone-only pages (no text) left out of the list, only counted. */
    fun pagerHideTone(context: Context) = bool(context, "pager_hide_tone", false)
    fun setPagerHideTone(context: Context, v: Boolean) = setBool(context, "pager_hide_tone", v)
    /** The POCSAG speeds to decode; all by default. */
    fun pagerSpeeds(context: Context): Set<Int> = sp(context).getString("pager_speeds", null)
        ?.split(",")?.mapNotNull { it.toIntOrNull() }?.toSet() ?: com.rfsentinel.app.sdr.PagerDemod.SPEEDS
    fun setPagerSpeeds(context: Context, v: Set<Int>) = sp(context).edit { putString("pager_speeds", v.joinToString(",")) }
    /** Capcodes and words that alert ([com.rfsentinel.app.sdr.PagerRules]). */
    fun pagerWatch(context: Context) = str(context, "pager_watch")
    fun setPagerWatch(context: Context, v: String) = sp(context).edit { putString("pager_watch", v) }
    /** Capcodes whose pages are dropped. */
    fun pagerIgnore(context: Context) = str(context, "pager_ignore")
    fun setPagerIgnore(context: Context, v: String) = sp(context).edit { putString("pager_ignore", v) }
    /** Page text in watch alerts: off by default, pages can hold private details. */
    fun pagerAlertText(context: Context): Boolean = bool(context, "pager_alert_text", false)
    fun setPagerAlertText(context: Context, v: Boolean) = setBool(context, "pager_alert_text", v)
    /** The ways pager watch alerts don't alert you; none by default. */
    fun pagerAlertsOff(context: Context): Set<com.rfsentinel.app.data.AlertKind> =
        com.rfsentinel.app.data.AlertKind.parse(sp(context).getString("pager_alerts_off", null))
    fun setPagerAlertsOff(context: Context, off: Set<com.rfsentinel.app.data.AlertKind>) = sp(context).edit {
        com.rfsentinel.app.data.AlertKind.format(off)?.let { putString("pager_alerts_off", it) } ?: remove("pager_alerts_off")
    }
    /** The sweep's default follows the ADS-B and P25 settings: store it before they change, or ticking one would untick it. */
    private fun keepSdrSweep(context: Context) { if (!sp(context).contains("sdr_sweep")) setSdrSweep(context, sdrSweep(context)) }
    /** P25 talkgroups to alert on, "1234 Name" a line ([com.rfsentinel.app.sdr.P25Log.watched]). */
    fun p25Talkgroups(context: Context) = str(context, "p25_talkgroups")
    fun setP25Talkgroups(context: Context, v: String) = setStr(context, "p25_talkgroups", v)
    /** How many days the P25 call log is kept on the phone (0: not kept). */
    fun p25LogDays(context: Context): Int = int(context, "p25_log_days", 14).coerceIn(0, 60)
    fun setP25LogDays(context: Context, days: Int) = setInt(context, "p25_log_days", days.coerceIn(0, 60))
    /** Alert when a law enforcement talkgroup is much busier than usual ([com.rfsentinel.app.sdr.P25History.unusual]). Off by default. */
    fun p25Unusual(context: Context): Boolean = bool(context, "p25_unusual", false)
    fun setP25Unusual(context: Context, v: Boolean) = setBool(context, "p25_unusual", v)
    /** When each talkgroup's unusual activity was last reported ("system:talkgroup"): stopping the scan doesn't repeat it. */
    fun p25UnusualAt(context: Context): Map<String, Long> = sdrPrivate(context).getString("p25_unusual_at", null).orEmpty().split(';')
        .mapNotNull { e -> e.substringAfter('=', "").toLongOrNull()?.let { e.substringBefore('=') to it } }.toMap()
    fun setP25UnusualAt(context: Context, at: Map<String, Long>) =
        sdrPrivate(context).edit { putString("p25_unusual_at", at.entries.joinToString(";") { "${it.key}=${it.value}" }) }
    /** After a call starts, listen for a moment where its radio transmits: strong there, the radio is near you. Off by default. */
    fun p25Inputs(context: Context): Boolean = bool(context, "p25_inputs", false)
    fun setP25Inputs(context: Context, v: Boolean) = setBool(context, "p25_inputs", v)
    /** Save the radio signal of clear calls ([com.rfsentinel.app.sdr.P25Record]), for the voice decoder. Off by default. */
    fun p25Record(context: Context): Boolean = bool(context, "p25_record", false)
    fun setP25Record(context: Context, v: Boolean) = setBool(context, "p25_record", v)
    /** Keep the sound of P25 calls played ([com.rfsentinel.app.sdr.P25Record.saveSpeech]). On by default. */
    fun p25SaveCalls(context: Context): Boolean = bool(context, "p25_save_calls", true)
    fun setP25SaveCalls(context: Context, v: Boolean) = setBool(context, "p25_save_calls", v)
    /** Saved calls turned to text by Android's on-device speech recognizer ([com.rfsentinel.app.sdr.P25Transcribe]). */
    fun p25Transcribe(context: Context): Boolean = bool(context, "p25_transcribe", false)
    fun setP25Transcribe(context: Context, v: Boolean) = setBool(context, "p25_transcribe", v)
    /** Which clear P25 calls to play live: 0 none (default), 1 watched talkgroups, 2 all ([com.rfsentinel.app.sdr.SdrRadio.Listen]). */
    fun p25Listen(context: Context): Int = int(context, "p25_listen", 0).coerceIn(0, 2)
    fun setP25Listen(context: Context, v: Int) = setInt(context, "p25_listen", v.coerceIn(0, 2))
    /** P25 talkgroups › long-press: talkgroups whose calls play first and cut others ([com.rfsentinel.app.sdr.SdrRadio.p25Priority]). */
    fun p25Priority(context: Context): Set<Int> = intSet(context, "p25_priority")
    fun setP25Priority(context: Context, v: Set<Int>) = sp(context).edit { putStringSet("p25_priority", v.map { it.toString() }.toSet()) }
    /** P25 talkgroups › long-press › Never play ([com.rfsentinel.app.sdr.SdrRadio.p25Lockout]). */
    fun p25Lockout(context: Context): Set<Int> = intSet(context, "p25_lockout")
    fun setP25Lockout(context: Context, v: Set<Int>) = sp(context).edit { putStringSet("p25_lockout", v.map { it.toString() }.toSet()) }
    private fun intSet(context: Context, key: String): Set<Int> =
        sp(context).getStringSet(key, emptySet()).orEmpty().mapNotNull { it.toIntOrNull() }.toSet()
    /** P25 talkgroups › Mute: listening paused. */
    fun p25Mute(context: Context): Boolean = bool(context, "p25_mute", false)
    fun setP25Mute(context: Context, v: Boolean) = setBool(context, "p25_mute", v)
    /** Seconds the SDR gives [mode] in turn, 30-300 (a first P25 search takes up to about 15 s); defaults to the old shared time. */
    fun sdrTurnS(context: Context, mode: com.rfsentinel.app.sdr.SdrRadio.Mode): Int =
        int(context, "sdr_turn_s_" + mode.name, int(context, "sdr_turn_s", 60)).coerceIn(30, 300)
    fun setSdrTurnS(context: Context, mode: com.rfsentinel.app.sdr.SdrRadio.Mode, v: Int) =
        setInt(context, "sdr_turn_s_" + mode.name, v.coerceIn(30, 300))
    /** Settings › RTL-SDR radio › Stay on activity: a scan that hears something keeps the SDR. Off by default. */
    fun sdrStay(context: Context): Boolean = bool(context, "sdr_stay", false)
    fun setSdrStay(context: Context, v: Boolean) = setBool(context, "sdr_stay", v)
    /** The ways P25 talkgroup alerts don't alert you (Settings › RTL-SDR radio › Talkgroup alerts); none by default. */
    fun p25AlertsOff(context: Context): Set<com.rfsentinel.app.data.AlertKind> =
        com.rfsentinel.app.data.AlertKind.parse(sp(context).getString("p25_alerts_off", null))
    fun setP25AlertsOff(context: Context, off: Set<com.rfsentinel.app.data.AlertKind>) = sp(context).edit {
        com.rfsentinel.app.data.AlertKind.format(off)?.let { putString("p25_alerts_off", it) } ?: remove("p25_alerts_off")
    }

    /** Name hits from RadioReference (needs the user's own Premium login and developer key; off by default). */
    /** SDR log names every frequency, aircraft and page it hears (never page text). Off: counts and levels only. */
    fun sdrLogAll(context: Context): Boolean = bool(context, "sdr_log_all", false)
    fun setSdrLogAll(context: Context, v: Boolean) = setBool(context, "sdr_log_all", v)

    /** Power up the SDR's antenna cable (bias-tee), for an active antenna or amplifier. */
    fun sdrBiasTee(context: Context): Boolean = bool(context, "sdr_bias_tee", false)
    fun setSdrBiasTee(context: Context, v: Boolean) = setBool(context, "sdr_bias_tee", v)
    /** The HackRF's gain set by hand; null while it is automatic (the default). */
    internal fun hackRfGain(context: Context): com.rfsentinel.app.sdr.HackRfRx.Gains? = if (hackRfAuto(context)) null else hackRfManual(context)
    fun hackRfAuto(context: Context): Boolean = bool(context, "hackrf_gain_auto", true)
    fun setHackRfAuto(context: Context, v: Boolean) = setBool(context, "hackrf_gain_auto", v)
    internal fun hackRfManual(context: Context) = com.rfsentinel.app.sdr.HackRfRx.Gains(
        sp(context).getInt("hackrf_lna", 32).coerceIn(0, 40) / 8 * 8, sp(context).getInt("hackrf_vga", 30).coerceIn(0, 62) / 2 * 2, bool(context, "hackrf_amp", false))
    fun setHackRfLna(context: Context, db: Int) = sp(context).edit { putInt("hackrf_lna", db) }
    fun setHackRfVga(context: Context, db: Int) = sp(context).edit { putInt("hackrf_vga", db) }
    fun setHackRfAmp(context: Context, v: Boolean) = setBool(context, "hackrf_amp", v)
    /** Learn the SDR's frequency error from P25 control channels. */
    fun sdrPpmAuto(context: Context): Boolean = bool(context, "sdr_ppm_auto", true)
    fun setSdrPpmAuto(context: Context, v: Boolean) = setBool(context, "sdr_ppm_auto", v)
    /** The frequency correction last typed or learned, in ppm. */
    fun sdrPpmShown(context: Context): Float = sp(context).getFloat("sdr_ppm", 0f)
    /** [device]: the SDR it was learned on, or "" when typed (then it holds for any SDR). */
    fun setSdrPpm(context: Context, ppm: Float, device: String) = sp(context).edit { putFloat("sdr_ppm", ppm); putString("sdr_ppm_for", device) }
    /** The correction for [device]: typed, or learned on this one; with learning on, another SDR starts from 0. */
    fun sdrPpm(context: Context, device: String): Double {
        val v = sdrPpmShown(context).toDouble()
        if (!sdrPpmAuto(context)) return v
        val on = str(context, "sdr_ppm_for")
        return if (on.isEmpty() || on == device) v else 0.0
    }

    /** P25 › Bands to search for a control channel: [com.rfsentinel.app.sdr.P25Hunt.Band] keys; 700 and 800 MHz by default. */
    fun p25Bands(context: Context): Set<String> =
        sp(context).getStringSet("p25_bands", null)?.takeIf { it.isNotEmpty() } ?: com.rfsentinel.app.sdr.P25Hunt.DEFAULT_KEYS
    fun setP25Bands(context: Context, v: Set<String>) = sp(context).edit { putStringSet("p25_bands", v) }
    /** P25 › Several systems in turn: minutes on each, 0 for off. */
    fun p25TurnMinutes(context: Context): Int = sp(context).getInt("p25_turn_minutes", 0)
    fun setP25TurnMinutes(context: Context, v: Int) = sp(context).edit { putInt("p25_turn_minutes", v) }
    /** Control channels found before, newest first (on the phone only): tried before a band scan. */
    fun p25Known(context: Context): List<com.rfsentinel.app.sdr.P25Hunt.Lock> = sdrPrivate(context).getString("p25_known", "").orEmpty().lines().mapNotNull { l ->
        val f = l.split(',')
        val hz = f.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
        com.rfsentinel.app.sdr.P25Hunt.Lock(hz, f.getOrNull(1)?.toIntOrNull(16) ?: 0, f.getOrNull(2) == "lsm")
    }
    fun addP25Known(context: Context, lock: com.rfsentinel.app.sdr.P25Hunt.Lock) {
        // The same channel heard a few kHz apart (dongle drift) is one entry.
        val kept = listOf(lock) + p25Known(context).filter { kotlin.math.abs(it.hz - lock.hz) > 6_250L }
        sdrPrivate(context).edit { putString("p25_known", kept.take(P25_KNOWN).joinToString("\n") { "${it.hz},%X,${if (it.lsm) "lsm" else "c4fm"}".format(it.nac) }) }
    }
    private const val P25_KNOWN = 4

    fun radioReferenceOn(context: Context): Boolean = bool(context, "radio_reference_on", false)
    fun setRadioReferenceOn(context: Context, v: Boolean) = setBool(context, "radio_reference_on", v)

    // ---- Live export (Settings > Data) ----

    /** Keep a live copy of matches, devices and radio hits in a folder other apps can read (off by default). */
    fun liveExport(context: Context): Boolean = bool(context, "live_export", false)
    fun setLiveExport(context: Context, v: Boolean) = setBool(context, "live_export", v)
    /** The folder picked for it (a storage-access tree URI). */
    fun liveExportTree(context: Context): String? = sp(context).getString("live_export_tree", null)
    fun setLiveExportTree(context: Context, v: String?) = sp(context).edit { putString("live_export_tree", v) }

    /** ALFA AWUS036ACS / RTL8811AU-8821AU: also hop 5 GHz (experimental, off by default). */
    fun rtl8821au5g(context: Context): Boolean = bool(context, "rtl8821au_5g", false)
    /** The USB adapter's own light (only adapters whose light the app can drive: RTL8811AU / 8821AU): on by default. */
    fun usbAdapterLight(context: Context): Boolean = bool(context, "usb_adapter_light", true)
    fun setUsbAdapterLight(context: Context, value: Boolean) = setBool(context, "usb_adapter_light", value)
    /** Settings › Log everything the USB WiFi adapter hears. Off by default. */
    fun usbWifiLogAll(context: Context): Boolean = bool(context, "usb_wifi_log_all", false)
    fun setUsbWifiLogAll(context: Context, v: Boolean) = setBool(context, "usb_wifi_log_all", v)
    /** Scan Bluetooth with a USB adapter's Bluetooth part (dongle or combo adapter). */
    fun usbBluetooth(context: Context): Boolean = bool(context, "usb_bluetooth", true)
    fun setUsbBluetooth(context: Context, value: Boolean) = setBool(context, "usb_bluetooth", value)
    /** Unlisted USB WiFi adapters whose chip was recognised ([com.rfsentinel.app.usb.WifiProbe]): "0bda:1234=DRIVER|name". */
    fun usbWifiProbed(context: Context): Set<String> = sp(context).getStringSet("usb_wifi_probed", emptySet()).orEmpty()
    fun setUsbWifiProbed(context: Context, value: Set<String>) = sp(context).edit { putStringSet("usb_wifi_probed", value) }
    /** The USB ID of the adapter picked for [kind] ("wifi", "bt", "sdr"), null for Auto ([com.rfsentinel.app.usb.UsbPick]). */
    fun usbPick(context: Context, kind: String): String? = sp(context).getString("usb_pick_$kind", null)
    /** Its name, shown while it's unplugged. */
    fun usbPickName(context: Context, kind: String): String? = sp(context).getString("usb_pick_name_$kind", null)
    fun setUsbPick(context: Context, kind: String, id: String?, name: String?) = sp(context).edit {
        if (id == null) { remove("usb_pick_$kind"); remove("usb_pick_name_$kind") }
        else { putString("usb_pick_$kind", id); putString("usb_pick_name_$kind", name) }
    }
    /** RTL8812BU / 8822BU: also look for car-to-car radio at 5.9 GHz (experimental, off by default). */
    fun usbV2x(context: Context): Boolean = bool(context, "usb_v2x", false)
    fun setUsbV2x(context: Context, value: Boolean) = setBool(context, "usb_v2x", value)
    /** MT7921AU: MediaTek's newer firmware instead of the usual one (experimental, off by default; downloaded when chosen). */
    fun mt7921NewFw(context: Context): Boolean = bool(context, "mt7921_new_fw", false)
    fun setMt7921NewFw(context: Context, value: Boolean) = setBool(context, "mt7921_new_fw", value)
    fun setRtl8821au5g(context: Context, value: Boolean) = setBool(context, "rtl8821au_5g", value)

    /** Hide trusted (whitelisted) devices from the live list and radar (off by default). */
    fun hideWhitelisted(context: Context): Boolean = bool(context, "hide_whitelisted", false)
    fun setHideWhitelisted(context: Context, value: Boolean) = setBool(context, "hide_whitelisted", value)

    fun threatBubble(context: Context): Boolean = bool(context, "threat_bubble", false)
    fun setThreatBubble(context: Context, value: Boolean) = setBool(context, "threat_bubble", value)
    const val BUBBLE_DP = 52
    fun threatBubbleDp(context: Context): Int = int(context, "threat_bubble_dp", BUBBLE_DP).coerceIn(36, 100)
    fun setThreatBubbleDp(context: Context, value: Int) = setInt(context, "threat_bubble_dp", value)

    fun autoRecordTrace(context: Context): Boolean = bool(context, "auto_record_trace", false)
    fun setAutoRecordTrace(context: Context, value: Boolean) = setBool(context, "auto_record_trace", value)

    fun followMinMinutes(context: Context): Int = int(context, "follow_min_minutes", 10)
    fun setFollowMinMinutes(context: Context, value: Int) = setInt(context, "follow_min_minutes", value)

    fun followMinMeters(context: Context): Int = int(context, "follow_min_meters", 800)
    fun setFollowMinMeters(context: Context, value: Int) = setInt(context, "follow_min_meters", value)

    // ---- Data -----------------------------------------------------------------

    /** Days to keep logged matches and device history; 0 = forever. */
    fun retentionDays(context: Context): Int = int(context, "retention_days", 90)
    fun setRetentionDays(context: Context, value: Int) = setInt(context, "retention_days", value)

    fun onboardingDone(context: Context): Boolean = bool(context, "setup_wizard_done", false)
    fun setOnboardingDone(context: Context) = setBool(context, "setup_wizard_done", true)

    /** Settings › Radar: north at the top instead of the way you face. */
    fun radarNorthUp(context: Context): Boolean = bool(context, "radar_north_up", false)
    fun setRadarNorthUp(context: Context, value: Boolean) = setBool(context, "radar_north_up", value)
    /** Settings › Radar: dots without a known direction turn with north instead of staying put on screen. */
    fun radarSpinDots(context: Context): Boolean = bool(context, "radar_spin_dots", false)
    fun setRadarSpinDots(context: Context, value: Boolean) = setBool(context, "radar_spin_dots", value)
    fun radarNames(context: Context): Boolean = bool(context, "radar_names", true)
    fun setRadarNames(context: Context, value: Boolean) = setBool(context, "radar_names", value)
    fun radarSweepLine(context: Context): Boolean = bool(context, "radar_sweep_line", true)
    fun setRadarSweepLine(context: Context, value: Boolean) = setBool(context, "radar_sweep_line", value)

    fun radarView(context: Context): Boolean = bool(context, "radar_view", false)
    fun setRadarView(context: Context, value: Boolean) = setBool(context, "radar_view", value)

    /** The main screen's views, any mix of "map", "radar" and "list", shown in that order; older installs only knew list / radar. */
    fun viewPanes(context: Context): Set<String> =
        sp(context).getString("view_panes", null)?.split(',')?.filter { it in PANES }?.toSet()?.takeIf { it.isNotEmpty() }
            ?: if (radarView(context)) setOf("radar") else setOf("list")
    fun setViewPanes(context: Context, value: Set<String>) {
        val panes = PANES.filter { it in value }.ifEmpty { listOf("list") }
        sp(context).edit().putString("view_panes", panes.joinToString(",")).apply()
        setRadarView(context, panes == listOf("radar"))
    }
    val PANES = listOf("map", "radar", "list")

    /** Each view's share of the screen when several show together (dragging a handle moves it). */
    fun paneWeight(context: Context, pane: String): Float =
        sp(context).getFloat("pane_weight_$pane", if (pane == "list") 1.2f else 1f).coerceIn(0.1f, 10f)
    fun setPaneWeight(context: Context, pane: String, value: Float) = sp(context).edit().putFloat("pane_weight_$pane", value).apply()

    /** 3D driving view: heading up, tilted in perspective, your position low on screen (map button, third step). */
    fun map3d(context: Context): Boolean = bool(context, "map_3d", false)
    fun setMap3d(context: Context, value: Boolean) = setBool(context, "map_3d", value)

    /** Light or dark map tiles (Light / Dark map in the map's more menu); null = follow the phone's dark mode. */
    fun mapDark(context: Context): Boolean? =
        if (sp(context).contains("map_dark")) sp(context).getBoolean("map_dark", false) else null
    fun setMapDark(context: Context, value: Boolean) = setBool(context, "map_dark", value)

    /**
     * How close the map follows you: the zoom (vector map's level) at street speed; the 3D driving view
     * pulls back from it as you speed up, the flat views sit half a level wider. 17 is close to Waze.
     */
    const val MAP_ZOOM_WAZE = 17.0
    fun mapDefaultZoom(context: Context): Double =
        sp(context).getFloat("map_default_zoom", MAP_ZOOM_WAZE.toFloat()).toDouble().coerceIn(14.5, 18.5)
    fun setMapDefaultZoom(context: Context, value: Double) = sp(context).edit().putFloat("map_default_zoom", value.toFloat()).apply()

    /** The 3D driving view's tilt (degrees) at street speed; it leans further back by up to 10 degrees on fast roads. */
    const val MAP_TILT_DEFAULT = 50.0
    fun map3dTilt(context: Context): Double =
        sp(context).getFloat("map_3d_tilt", MAP_TILT_DEFAULT.toFloat()).toDouble().coerceIn(0.0, 85.0)
    fun setMap3dTilt(context: Context, value: Double) = sp(context).edit().putFloat("map_3d_tilt", value.toFloat()).apply()

    /** The marker for your position on the map ([com.rfsentinel.app.ui.MarkerArt]): its style, colour and size (1.0 = 56 dp tall). */
    fun markerStyle(context: Context): String = sp(context).getString("map_marker_style", "arrow") ?: "arrow"
    fun markerColor(context: Context): String = sp(context).getString("map_marker_color", "blue") ?: "blue"
    fun markerSize(context: Context): Float = sp(context).getFloat("map_marker_size", 1.0f).coerceIn(0.6f, 2.0f)
    fun setMarker(context: Context, style: String, color: String, size: Float) =
        sp(context).edit().putString("map_marker_style", style).putString("map_marker_color", color).putFloat("map_marker_size", size).apply()

    /** The live map goes back to following you a few seconds after you stop touching it while you drive (as Google Maps does). */
    fun mapAutoRecenter(context: Context): Boolean = bool(context, "map_auto_recenter", true)
    fun setMapAutoRecenter(context: Context, value: Boolean) = setBool(context, "map_auto_recenter", value)
    /** How long after your last touch the map goes back to you, in seconds (one of [RECENTER_CHOICES]). */
    fun mapRecenterSec(context: Context): Int = int(context, "map_recenter_sec", 30).let { if (it in RECENTER_CHOICES) it else 30 }
    fun setMapRecenterSec(context: Context, sec: Int) = setInt(context, "map_recenter_sec", sec)
    val RECENTER_CHOICES = listOf(10, 30, 60, 120)

    /** The speedometer in the corner of the live map: your speed, and the posted limit while it is known. */
    fun mapSpeedometer(context: Context): Boolean = bool(context, "map_speedometer", true)
    fun setMapSpeedometer(context: Context, value: Boolean) = setBool(context, "map_speedometer", value)
    /**
     * The posted limit when you are not navigating: asks the route server about the road you are on every ~12 s
     * while you drive (so it learns where you drive, unlike every other map feature) - off until you turn it on.
     * While guided the limits come with the route either way.
     */
    fun mapSpeedLimitLive(context: Context): Boolean = bool(context, "map_speed_limit_live", false)
    fun setMapSpeedLimitLive(context: Context, value: Boolean) = setBool(context, "map_speed_limit_live", value)
    /** The full screen map with the toolbar, the system bars and the bottom bar hidden (the button on the map). */
    fun mapImmersive(context: Context): Boolean = bool(context, "map_immersive", false)
    fun setMapImmersive(context: Context, value: Boolean) = setBool(context, "map_immersive", value)

    /** The map's provider ("openfreemap", the default, or "mapbox"), Settings > Map. */
    fun mapProvider(context: Context): String? = sp(context).getString("map_provider", null)
    fun setMapProvider(context: Context, value: String) = sp(context).edit().putString("map_provider", value).apply()
}
