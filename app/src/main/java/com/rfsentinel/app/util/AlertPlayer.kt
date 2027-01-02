package com.rfsentinel.app.util

import com.rfsentinel.app.data.AlertKind
import android.content.Context
import android.media.AudioAttributes
import androidx.media.AudioFocusRequestCompat
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.rfsentinel.app.car.CarState
import com.rfsentinel.app.detect.Tier

/**
 * Plays match alerts directly (synthesized beeps, a vibration pattern
 * that encodes the confidence tier, optional spoken announcement) instead of
 * relying on the notification, so alerts still work when notifications are
 * denied or muted. On the phone, silent and vibrate ringer modes mute the
 * beeps; in the car they always play.
 *
 * Vibration: one pulse = weak, two = probable, three = strong, long-short-long
 * = something is following you.
 */
object AlertPlayer {

    /**
     * Phone sounds and voice play on the volume chosen in Settings › Alerts ([Prefs.AlertVolume]). The default,
     * navigation guidance, follows the media volume on most phones (usually up while driving) and dips music.
     */
    private fun phoneAttributes(context: Context, contentType: Int): AudioAttributes = AudioAttributes.Builder()
        .setUsage(Prefs.alertVolume(context).usage)
        .setContentType(contentType)
        .build()

    /** Alert beeps and ticks: the car's speakers in the car, else the chosen phone volume. */
    private fun toneAttributes(context: Context, inCar: Boolean = CarState.connected) =
        if (inCar) carToneAttributes else phoneAttributes(context, AudioAttributes.CONTENT_TYPE_SONIFICATION)

    /** Alert speech: navigation guidance in the car, else the chosen phone volume. */
    internal fun alertSpeech(context: Context) =
        if (CarState.connected) speechAttributes else phoneAttributes(context, AudioAttributes.CONTENT_TYPE_SPEECH)

    /**
     * On Android Auto, alerts use the navigation-guidance usage: the car plays
     * it through its speakers and ducks the music, exactly like a turn prompt.
     * (Plain notification sounds can be quiet or suppressed on car audio.)
     */
    private val carToneAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()
    /**
     * Speech too, on the phone as in the car: a notification usage is muted by Do Not Disturb, which
     * the phone's driving mode turns on when it joins the car's Bluetooth - silent voice, even the test.
     */
    private val speechAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    /** How long an alert waits at most for a phrase being said: a strong one or something following you sounds soon anyway. */
    private const val VOICE_WAIT_MS = 6_000L
    private const val URGENT_WAIT_MS = 2_000L
    /** Music stays dipped this long after the beeps: the words take over the dip within it. */
    private const val DUCK_TAIL_MS = 600L

    private val main = Handler(Looper.getMainLooper())
    private var focusRequest: AudioFocusRequestCompat? = null

    /**
     * [off]: the ways this device's watchlist entry says not to alert ([AlertKind]). [voiceKey]: what the
     * words are about ([VoiceQueue.Item.key]), when two devices can share them.
     */
    fun play(context: Context, tier: Tier, spoken: String?, following: Boolean = false, off: Set<AlertKind> = emptySet(),
             voiceKey: String? = null) {
        val rank = when {
            following -> VoiceQueue.FOLLOWING
            tier == Tier.STRONG -> VoiceQueue.STRONG
            tier == Tier.MEDIUM -> VoiceQueue.PROBABLE
            else -> VoiceQueue.WEAK
        }
        if (AlertKind.VIBRATE !in off && Prefs.vibrateEnabled(context)) {
            val pattern = when {
                following -> longArrayOf(0, 600, 150, 150, 150, 600)
                tier == Tier.STRONG -> longArrayOf(0, 220, 120, 220, 120, 220)
                tier == Tier.MEDIUM -> longArrayOf(0, 250, 150, 250)
                else -> longArrayOf(0, 300)
            }
            // A new vibration cancels the one running: a weak one mustn't cut a stronger one short.
            val now = System.currentTimeMillis()
            if (vibeGate.foldedFor(rank, now) == 0L) {
                vibeGate.sounds(rank, now, pattern.sum().toInt())
                vibrate(context, pattern)
            }
        }
        sound(context.applicationContext, rank, tier, spoken, following, off, voiceKey,
            System.currentTimeMillis() + if (rank >= VoiceQueue.STRONG) URGENT_WAIT_MS else VOICE_WAIT_MS)
    }

    /** The beeps, then the words. Waits (to [deadline] at most) for a phrase at least as urgent to finish. */
    private fun sound(context: Context, rank: Int, tier: Tier, spoken: String?, following: Boolean, off: Set<AlertKind>,
                      voiceKey: String?, deadline: Long) {
        if (Prefs.alertsSilenced(context)) return
        val now = System.currentTimeMillis()
        if (Voice.busyPriority >= rank && now < deadline) {
            main.postDelayed({ sound(context, rank, tier, spoken, following, off, voiceKey, deadline) }, 300L)
            return
        }
        val inCar = CarState.connected
        val willSpeak = spoken != null && AlertKind.VOICE !in off && (Prefs.voiceEnabled(context) || (inCar && Prefs.carVoice(context)))
        val beeping = AlertKind.SOUND !in off && Prefs.soundEnabled(context) && (inCar || ringerAllowsSound(context))
        // An alert matters more than the scan intro.
        if (beeping || willSpeak) SoundClips.stopIntro()
        // One as urgent or more is still sounding: that tone stands for this one too, instead of two on top of each other
        // (unless the same level may sound again: then it starts over).
        if (beeping && toneGate.foldedFor(rank, now, Prefs.soundSameLevel(context)) == 0L) {
            SoundClips.stopAlert()
            OwnSounds.stop()
            // Speech holds its own audio focus for exactly as long as it talks; this covers the beeps.
            duckOthers(context)
            // Our own beeps (1 weak, 2 probable, 3 strong, long-short-long following) at
            // media volume, like Locate: the notification chime was too soft and too quiet.
            val beeps = when (tier) { Tier.STRONG -> 3; Tier.MEDIUM -> 2; else -> 1 }
            val attrs = toneAttributes(context, inCar)
            val own = OwnSounds.play(context, attrs, OwnSounds.level(rank))
            val beepMs = if (own > 0) own else if (Prefs.detectorSound(context)) {
                val chosen = Prefs.detectorEffect(context)
                val clip = SoundClips.Clip.effect(when {
                    chosen != 0 -> chosen
                    following -> 4
                    beeps == 3 -> 1
                    beeps == 2 -> 2
                    else -> 3
                })
                SoundClips.playAlert(context, attrs, clip).takeIf { it > 0 }
                    ?: Beeper.playTones(attrs, Beeper.detectorAlert(if (following) 3 else beeps), gain(context))
            } else Beeper.play(attrs, Beeper.pattern(beeps, following), gain(context))
            toneGate.sounds(rank, now, beepMs)
            releaseDuckAfter(context, beepMs + DUCK_TAIL_MS)
        }
        if (willSpeak) {
            val attrs = alertSpeech(context)
            // Speak after the beeps, not over them.
            fun speak() {
                val left = toneGate.left(System.currentTimeMillis())
                if (left > 0) main.postDelayed({ speak() }, left + 150L)
                // Muted or snoozed while the beeps played: nothing more is said.
                else if (!Prefs.alertsSilenced(context)) Voice.say(context, spoken!!, rank, attrs, voiceKey ?: spoken)
            }
            speak()
        }
    }

    /** Muted or snoozed: cuts the alert sound and the intro that are playing. */
    fun hush() {
        SoundClips.stopAlert()
        OwnSounds.stop()
        SoundClips.stopIntro()
        toneGate.clear()
    }

    /**
     * One short radar-detector tick (no vibration, no voice). Same rules as the alert
     * beeps: off when alerts are muted or the sound is off, and on the phone also in
     * silent / vibrate / Do Not Disturb.
     */
    fun tick(context: Context) {
        val inCar = CarState.connected
        if (Prefs.alertsSilenced(context) || !Prefs.soundEnabled(context) || !(inCar || ringerAllowsSound(context))) return
        // Never over an alert sound that is still playing, or over words being said.
        if (toneGate.left(System.currentTimeMillis()) > 0 || Voice.busyPriority > 0) return
        val attrs = toneAttributes(context, inCar)
        if (Prefs.detectorSound(context)) detectorTick(context, attrs) else Beeper.play(attrs, listOf(70 to 0), gain(context))
    }

    /** The recorded detector pulse, or the synthesized chirp until the clips are loaded. */
    private fun detectorTick(context: Context, attrs: AudioAttributes) {
        val tick = SoundClips.Clip.tick(Prefs.detectorEffect(context).takeIf { it != 0 } ?: 1)
        if (SoundClips.play(context, attrs, tick) == 0) Beeper.playTones(attrs, Beeper.detectorTick, gain(context))
    }

    /** Settings preview of a detector effect (0 = the strong one), whatever the alert settings. */
    fun previewEffect(context: Context, effect: Int) {
        main.removeCallbacks(retryPreview)
        OwnSounds.stop()
        val clip = SoundClips.Clip.effect(effect.takeIf { it != 0 } ?: 1)
        val attrs = toneAttributes(context, false)
        if (SoundClips.playPreview(context, attrs, clip)) return
        // First use: the clips are still loading.
        retryPreview = Runnable { SoundClips.playPreview(context, attrs, clip) }
        main.postDelayed(retryPreview, 250L)
    }

    private fun gain(context: Context) = Beeper.gain(Prefs.alertSoundPercent(context))

    /** Settings: [level]'s own sound, as an alert plays it. */
    fun previewOwn(context: Context, level: OwnSounds.Level): Boolean {
        stopPreview(false)
        return OwnSounds.play(context, toneAttributes(context, false), level) > 0
    }

    /** The Settings loudness slider: the strong alert in the sound style in use. */
    fun testSound(context: Context) {
        if (previewOwn(context, OwnSounds.Level.STRONG)) return
        if (Prefs.detectorSound(context)) previewEffect(context, Prefs.detectorEffect(context))
        else Beeper.play(toneAttributes(context, false), Beeper.pattern(3, false), gain(context))
    }

    private var retryPreview = Runnable { }

    /** Stops a Settings preview (an effect or the intro test). */
    fun stopPreview(stopIntro: Boolean) {
        main.removeCallbacks(retryPreview)
        SoundClips.stopPreview()
        OwnSounds.stop()
        if (stopIntro) SoundClips.stopIntro()
    }

    /** The Settings "Test intro" button: plays the intro, or stops it if playing. True if it started. */
    fun testIntro(context: Context, onDone: () -> Unit): Boolean {
        stopPreview(false)
        if (SoundClips.introPlaying()) { SoundClips.stopIntro(); return false }
        SoundClips.playIntro(context, toneAttributes(context, false)) { main.post(onDone) }
        return true
    }

    private val toneGate = SoundGate()
    /** An alert's beeps are sounding now. */
    internal val sounding get() = toneGate.left(System.currentTimeMillis()) > 0
    private val vibeGate = SoundGate()

    /** Loads the recorded sounds and starts the speech engine (when alerts are spoken), so the first alert waits for neither. */
    fun preload(context: Context) {
        SoundClips.preload(context, toneAttributes(context))
        if (Prefs.voiceEnabled(context) || (CarState.connected && Prefs.carVoice(context))) Voice.warmUp(context)
    }

    /**
     * One Locate tick (the device screen's proximity beeps): a pulse in the radar-detector sound style, else a
     * short beep. Started by the user, so it plays whatever the alert settings, on the chosen phone volume.
     */
    fun locateTick(context: Context, rssi: Int) {
        val how = Prefs.locateFeedback(context)
        if (how != Prefs.LocateFeedback.VIBRATION) {
            val attrs = toneAttributes(context, false)
            if (Prefs.detectorSound(context)) detectorTick(context, attrs) else Beeper.play(attrs, listOf(60 to 0), gain(context))
        }
        if (how != Prefs.LocateFeedback.BEEPS) Beeper.vibeTap(rssi).let { (ms, amp) ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) vibrator(context)?.vibrate(VibrationEffect.createOneShot(ms, amp))
            else @Suppress("DEPRECATION") vibrator(context)?.vibrate(ms)
        }
    }

    /** Locate: the device was just heard stronger than ever on this hunt ("warmer"): a short rising chirp and a tap (a double tap when silent). */
    fun locateWarmer(context: Context) {
        if (Prefs.locateFeedback(context) == Prefs.LocateFeedback.VIBRATION) { vibrate(context, longArrayOf(0, 25, 70, 25)); return }
        Beeper.playTones(toneAttributes(context, false), listOf(Beeper.Tone(70, 2_100.0, 3_100.0)), gain(context))
        vibrate(context, longArrayOf(0, 25))
    }

    /**
     * Lock-on ([com.rfsentinel.app.usb.LockOn]): the followed police hit's signal turned. [direction] 1 getting closer
     * (two rising chirps), -1 moving away (one falling sweep), 2 past it (two falling sweeps). Same rules as the alert
     * beeps; spoken too ("Closer", "Farther", "Passing") when voice alerts are on, unless [voice] is off.
     */
    fun lockTrend(context: Context, direction: Int, voice: Boolean = true) {
        val inCar = CarState.connected
        if (Prefs.alertsSilenced(context) || !Prefs.soundEnabled(context) || !(inCar || ringerAllowsSound(context))) return
        if (toneGate.left(System.currentTimeMillis()) > 0 || Voice.busyPriority > 0) return // never over an alert or words
        val tones = when (direction) {
            1 -> listOf(Beeper.Tone(60, 1_400.0, 2_400.0, 40), Beeper.Tone(60, 1_800.0, 3_000.0))
            -1 -> listOf(Beeper.Tone(170, 2_400.0, 900.0))
            2 -> listOf(Beeper.Tone(120, 2_000.0, 1_000.0, 60), Beeper.Tone(170, 1_600.0, 700.0))
            else -> return
        }
        Beeper.playTones(toneAttributes(context, inCar), tones, gain(context))
        if (voice) callout(context, when (direction) { 1 -> "Closer"; -1 -> "Farther"; else -> "Passing" })
    }

    /**
     * A police-type hit's direction became clear ([com.rfsentinel.app.detect.Direction]): "Ahead", "Behind you" or "Moving
     * with you, behind", spoken when voice alerts are on. Moving with you also has a sound of its own, three short even
     * beeps: it is the one state that isn't over in a few seconds.
     */
    fun direction(context: Context, read: com.rfsentinel.app.detect.Direction.Read) {
        val inCar = CarState.connected
        if (read.where == com.rfsentinel.app.detect.Direction.Where.WITH && !Prefs.alertsSilenced(context) && Prefs.soundEnabled(context) &&
            (inCar || ringerAllowsSound(context)) && toneGate.left(System.currentTimeMillis()) <= 0 && Voice.busyPriority <= 0)
            Beeper.playTones(toneAttributes(context, inCar), List(3) { Beeper.Tone(90, 1_250.0, 1_250.0, 70) }, gain(context))
        callout(context, read.text)
    }

    /**
     * When a scan starts: the optional intro sound, else the radar-detector power-on sweep
     * (in that sound style). Same rules as the alert sound.
     */
    fun startup(context: Context) {
        val inCar = CarState.connected
        val intro = Prefs.scanIntro(context)
        // The power-on sweep only with the detector sound style and its start beep on (off by default).
        if (!intro && !(Prefs.detectorSound(context) && Prefs.startupSweep(context))) return
        if (Prefs.alertsSilenced(context) || !Prefs.soundEnabled(context) || !(inCar || ringerAllowsSound(context))) return
        val attrs = toneAttributes(context, inCar)
        if (intro) SoundClips.playIntro(context, attrs) else Beeper.playTones(attrs, Beeper.detectorStartup, gain(context))
    }

    fun stopIntro() = SoundClips.stopIntro()

    /** Radar-detector sound style: "GPS connected" once the first good fix arrives. */
    fun gpsConnected(context: Context) {
        if (Prefs.detectorSound(context) && Prefs.gpsVoice(context)) announce(context, "GPS connected")
    }

    /** A spoken navigation instruction (no beep, no vibration); silent when alerts are muted. */
    fun announce(context: Context, text: String) {
        if (Prefs.alertsSilenced(context)) return
        Voice.say(context.applicationContext, text, VoiceQueue.WEAK, alertSpeech(context))
    }

    /**
     * A spoken driving direction. Not an alert: it follows the navigation voice setting, not the alert
     * mute or snooze, and plays as navigation guidance (the car's speakers, music ducked, the
     * navigation volume) on the phone too.
     */
    fun navigate(context: Context, text: String, urgent: Boolean) {
        if (!Prefs.navVoice(context)) return
        Voice.sayNav(context.applicationContext, text, urgent, speechAttributes)
    }

    /**
     * A spoken call-out only, no beep or vibration (Waze reports getting closer). It follows the voice
     * settings: spoken when voice alerts are on or Android Auto is connected, and never when muted or snoozed.
     */
    fun callout(context: Context, text: String, priority: Int = VoiceQueue.STRONG) {
        val inCar = CarState.connected
        if (Prefs.alertsSilenced(context) || !(Prefs.voiceEnabled(context) || (inCar && Prefs.carVoice(context)))) return
        Voice.say(context.applicationContext, text, priority, alertSpeech(context))
    }

    /** The Settings "Test voice" button: speaks right away with the chosen voice and speed. */
    fun testVoice(context: Context, short: Boolean = Prefs.shortVoice(context)) {
        Voice.test(context.applicationContext, if (short) "Body cam" else "RF Sentinel voice alerts. Axon body camera nearby.",
            alertSpeech(context))
    }

    /**
     * Silent and vibrate ringer modes, and Do Not Disturb, mute the beeps on the
     * phone (vibration still runs) - like the notification sound they replace.
     */
    internal fun ringerAllowsSound(context: Context): Boolean {
        val mode = context.getSystemService(AudioManager::class.java)?.ringerMode
        if (mode == AudioManager.RINGER_MODE_SILENT || mode == AudioManager.RINGER_MODE_VIBRATE) return false
        val filter = context.getSystemService(android.app.NotificationManager::class.java)?.currentInterruptionFilter
        return filter == null || filter == android.app.NotificationManager.INTERRUPTION_FILTER_ALL ||
            filter == android.app.NotificationManager.INTERRUPTION_FILTER_UNKNOWN
    }

    /** "May duck" focus so music dips under the alert; one request spans alerts that follow each other. */
    @Synchronized
    private fun duckOthers(context: Context) {
        main.removeCallbacks(releaseDuck)
        if (focusRequest != null) return
        val am = context.getSystemService(AudioManager::class.java) ?: return
        val req = AudioFocusRequestCompat.Builder(androidx.media.AudioManagerCompat.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(androidx.media.AudioAttributesCompat.wrap(speechAttributes)!!)
            .setOnAudioFocusChangeListener { }
            .build()
        focusRequest = req
        androidx.media.AudioManagerCompat.requestAudioFocus(am, req)
    }

    private var releaseDuck = Runnable { }

    /** Gives the music back [ms] from now: just after the sound, not a fixed few seconds later. */
    @Synchronized
    private fun releaseDuckAfter(context: Context, ms: Long) {
        main.removeCallbacks(releaseDuck)
        releaseDuck = Runnable {
            synchronized(this) {
                val req = focusRequest ?: return@Runnable
                focusRequest = null
                context.getSystemService(AudioManager::class.java)
                    ?.let { androidx.media.AudioManagerCompat.abandonAudioFocusRequest(it, req) }
            }
        }
        main.postDelayed(releaseDuck, ms)
    }

    fun vibrate(context: Context, pattern: LongArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) vibrator(context)?.vibrate(VibrationEffect.createWaveform(pattern, -1))
        else @Suppress("DEPRECATION") vibrator(context)?.vibrate(pattern, -1)
    }

    /** The phone's vibrator, null when it has none. */
    private fun vibrator(context: Context): Vibrator? {
        val v: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        return v?.takeIf { it.hasVibrator() }
    }

    fun shutdown() = Voice.shutdown()
}
