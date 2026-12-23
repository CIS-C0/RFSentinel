package com.rfsentinel.app.ui

import android.content.Context
import com.rfsentinel.app.data.AlertKind
import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.detect.Hit
import com.rfsentinel.app.service.DeviceRegistry
import com.rfsentinel.app.util.Prefs

/**
 * Why a flagged device in range made no sound, in one line for its details screen: the question testers ask most
 * ("why didn't it ping?"). Same checks, in the same order, as the scan's alert gate (ScanForegroundService.process
 * and maybeAlert); null when nothing stops an alert.
 */
object AlertWhy {

    /** What the gate looks at, read once so [reason] stays a plain function. */
    data class Facts(
        val category: Category,
        val tierLabel: String,
        val confidence: Int,
        val listOnly: Boolean,
        val threshold: Int,
        val following: Boolean,
        val followerAlertsOn: Boolean,
        val trackerPausedUntil: Long?,
        val trackerIgnored: Boolean,
        val whitelisted: Boolean,
        val fixedRouter: Boolean,
        val mutedUntil: Long?,
        val silenced: Boolean,
        val off: Set<AlertKind>,
        val soundOn: Boolean,
        val vibrateOn: Boolean,
        val ringerSilent: Boolean,
    )

    fun reason(f: Facts, time: (Long) -> String): String? = when {
        f.trackerIgnored -> "No alert: you ignored this tracker."
        f.whitelisted -> "No alert: it's on your whitelist."
        f.listOnly -> "No alert: this kind of match is listed, never alerted."
        // Moving with you: the follow alert, which skips the alert level.
        f.following && !f.followerAlertsOn -> "No follow alert: follower alerts are off. Settings › What to detect › Trackers & followers."
        f.following && f.trackerPausedUntil != null -> "No follow alert: tracker follow warnings are paused until ${time(f.trackerPausedUntil)}."
        f.following -> quiet(f, time)
        f.category == Category.TRACKER ->
            "No alert yet: a tracker alerts only when it moves with you, so someone else's tag nearby stays quiet."
        f.confidence < f.threshold ->
            "No alert: ${f.tierLabel.lowercase()} match ${f.confidence}%, under your alert level of ${f.threshold}% for this kind. Settings › Alerts & sound."
        f.fixedRouter -> "No alert: a router or printer you pass often, near its usual spot, or on open WiFi."
        else -> quiet(f, time)
    }

    /** It alerts, but these keep it silent. */
    private fun quiet(f: Facts, time: (Long) -> String): String? = when {
        f.mutedUntil != null -> "No alert: you muted it until ${time(f.mutedUntil)}."
        f.silenced -> "Alerts are muted or snoozed: it shows here, with no sound or voice."
        AlertKind.SOUND in f.off && AlertKind.VOICE in f.off && AlertKind.VIBRATE in f.off ->
            "No alert sound: your watchlist or alert settings turn sound, voice and vibration off for it."
        f.ringerSilent && f.soundOn ->
            "Phone on silent or Do Not Disturb: no alert sound on the phone" + (if (f.vibrateOn) ", vibration only." else ".")
        else -> null
    }

    /** [s]: the device as heard now. Only for a device with a match that's in range. */
    fun reason(context: Context, s: DeviceRegistry.Snapshot, best: Hit): String? {
        // In the car, alerts always sound: the phone's ringer doesn't apply.
        val ringer = !com.rfsentinel.app.car.CarState.connected && !com.rfsentinel.app.util.AlertPlayer.ringerAllowsSound(context)
        val f = Facts(
            category = best.category, tierLabel = best.tier.label, confidence = best.confidence, listOnly = best.listOnly,
            threshold = Prefs.alertThreshold(context, best.category), following = s.following,
            followerAlertsOn = Prefs.followerAlerts(context),
            trackerPausedUntil = Prefs.trackerFollowPausedUntil(context)
                .takeIf { best.category == Category.TRACKER && it > System.currentTimeMillis() },
            trackerIgnored = s.hits.any { it.category == Category.TRACKER } && com.rfsentinel.app.data.TrackerMutes.isMuted(s.mac),
            whitelisted = com.rfsentinel.app.data.WhitelistCache.contains(s.mac),
            fixedRouter = com.rfsentinel.app.detect.FixedRouter.quiet(s.mac, s.hits, s.advert?.name, s.advert?.wifi?.capabilities),
            mutedUntil = com.rfsentinel.app.data.AlertMutes.mutedUntil(context, s.mac),
            silenced = Prefs.alertsSilenced(context),
            off = Prefs.categoryAlertsOff(context, best.category) + com.rfsentinel.app.oui.OuiWatchlist.alertsOff(s.mac, s.hits),
            soundOn = Prefs.soundEnabled(context), vibrateOn = Prefs.vibrateEnabled(context), ringerSilent = ringer,
        )
        val fmt = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT)
        return reason(f) { fmt.format(java.util.Date(it)) }
    }
}
