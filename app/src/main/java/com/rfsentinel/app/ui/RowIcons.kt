package com.rfsentinel.app.ui

import androidx.annotation.DrawableRes
import com.rfsentinel.app.R
import com.rfsentinel.app.detect.Memo

/** A device's picture from the words that say what it is: its type ("Home router - Bell") or its match's label. */
object RowIcons {
    /** First match wins, so what a word could be mistaken for comes first ("headphones" before "phone"). */
    private val KINDS: List<Pair<Regex, Int>> = listOf(
        // Several things at once, or only a way of talking: no picture would be right.
        "accessory$|^bluetooth device" to 0,
        "^apple device|^samsung device|^microsoft device|^google device|^wifi device|phone / computer" to R.drawable.ic_row_devices,
        "drone" to R.drawable.ic_row_drone,
        "\\btrain\\b" to R.drawable.ic_row_train,
        "phone hotspot|mobile hotspot|instant hotspot" to R.drawable.ic_row_hotspot,
        "router|access point|gateway|mifi|mesh wifi" to R.drawable.ic_row_router,
        "hotspot|open wifi|business wifi" to R.drawable.ic_row_wifi,
        "mesh radio|meshtastic|meshcore|\\blora\\b" to R.drawable.ic_row_mesh,
        "motorola solutions|two-way radio|push-to-talk|tetra|p25|safety radio" to R.drawable.ic_row_two_way_radio,
        "defibrillator|medical|breath|insulin|glucose|oximeter|blood" to R.drawable.ic_row_medical,
        "printer|zebra" to R.drawable.ic_row_print,
        "dashcam|action camera|gopro|insta360" to R.drawable.ic_set_camera,
        "body ?cam|body-worn|bodyworn" to R.drawable.ic_row_videocam,
        "vehicle computer|toughbook|docking|^computer|windows|laptop|macbook" to R.drawable.ic_row_computer,
        "police car|patrol car|vehicle|in-car|automotive" to R.drawable.ic_row_car,
        "camera|doorbell" to R.drawable.ic_row_cctv,
        "headphone|earbud|airpods|\\bbuds|^beats|^powerbeats|hearing aid" to R.drawable.ic_row_headphones,
        "\\btv\\b|streaming|^display" to R.drawable.ic_row_tv,
        "speaker|audio device" to R.drawable.ic_row_speaker,
        "keyboard|peripheral" to R.drawable.ic_row_keyboard,
        "\\blight|bulb|\\bplug\\b" to R.drawable.ic_row_light,
        "game|gaming|vr headset" to R.drawable.ic_row_game,
        "tablet|galaxy tab|\\bipad" to R.drawable.ic_row_tablet,
        "heart-rate|fitness|running|\\bbike" to R.drawable.ic_row_fitness,
        "\\bwatch\\b|wearable|^band$" to R.drawable.ic_row_watch,
        "phone|exposure notification" to R.drawable.ic_row_phone,
        "\\bscale$" to R.drawable.ic_row_scale,
        "thermometer|environmental|weather" to R.drawable.ic_row_thermometer,
        "iot board" to R.drawable.ic_row_chip,
        "smart-home|homekit" to R.drawable.ic_nav_home,
        "alarm" to R.drawable.ic_set_bell,
        "tracker|find my|key finder" to R.drawable.ic_nav_place,
        "beacon|eddystone" to R.drawable.ic_row_beacon,
        "navigation device" to R.drawable.ic_my_location,
        "wi-?fi|hidden network" to R.drawable.ic_row_wifi
    ).map { (re, icon) -> Regex(re, RegexOption.IGNORE_CASE) to icon }

    /** Asked for every row, every second. */
    private val memo = Memo { says: String -> KINDS.firstOrNull { it.first.containsMatchIn(says) }?.second ?: 0 }

    /** The first of [says] that names a kind of thing; 0: none does. */
    @DrawableRes fun of(vararg says: String?): Int = says.firstNotNullOfOrNull { s -> s?.let { memo(it) }?.takeIf { it != 0 } } ?: 0
}
