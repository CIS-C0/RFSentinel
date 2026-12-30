package com.rfsentinel.app.ui

import android.content.Context
import com.rfsentinel.app.R
import com.rfsentinel.app.data.DeviceNames
import com.rfsentinel.app.data.Favorites
import com.rfsentinel.app.data.TripDeviceEntity
import com.rfsentinel.app.data.WhitelistCache
import com.rfsentinel.app.detect.Advert
import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.detect.DeviceIntel
import com.rfsentinel.app.detect.Tier
import com.rfsentinel.app.util.ProximityUtil
import java.text.DateFormat
import java.util.Date

/** The device list's row look, shared by the main list and saved snapshots so both read the same. */
object DeviceRows {
    const val BLUETOOTH_TAG_COLOR = 0xFF1565C0.toInt()
    const val WIFI_TAG_COLOR = 0xFF00838F.toInt()
    const val WEAK_COLOR = 0xFFB26A00.toInt()
    const val WHITELIST_COLOR = 0xFF6B7B80.toInt()

    private val STATUS = listOf("FAR" to 0xFF2E7D32.toInt(), "NEARBY" to 0xFFB8A000.toInt(),
        "CLOSE" to 0xFFE65100.toInt(), "VERY CLOSE" to 0xFFC62828.toInt())

    /**
     * Settings › Appearance › Status colours: a box on a flagged row, green far, yellow nearby, orange close, red very
     * close, from its last 3 signal readings; one step up, as CLOSING, when that is 6 dB or more over what it was
     * 15 s to 1 min before. Signal is a rough distance: a hint beside the flashing rows, which it never replaces.
     */
    fun status(history: List<com.rfsentinel.app.service.DeviceRegistry.Sample>): Pair<String, Int>? {
        if (history.isEmpty()) return null
        val level = median(history.takeLast(3).map { it.rssi })
        val closing = trend(history) > 0
        val step = (when { level >= -55 -> 3; level >= -67 -> 2; level >= -80 -> 1; else -> 0 } + if (closing) 1 else 0).coerceAtMost(3)
        return (if (closing) "CLOSING" else STATUS[step].first) to STATUS[step].second
    }

    private fun median(l: List<Int>) = l.sorted()[l.size / 2]

    /** 1 closing in, -1 moving away, 0 neither: the last 3 readings 6 dB or more off what they were 15 s to 1 min before. */
    fun trend(history: List<com.rfsentinel.app.service.DeviceRegistry.Sample>): Int {
        if (history.isEmpty()) return 0
        val last = history.last().time
        val before = history.filter { last - it.time in 15_000L..60_000L }.map { it.rssi }
        if (before.isEmpty()) return 0
        val change = median(history.takeLast(3).map { it.rssi }) - median(before)
        return if (change >= 6) 1 else if (change <= -6) -1 else 0
    }

    /**
     * What kind of thing it is, before any reading: the same picture on the list's rows and the map's alert card.
     * [label] and [type] (the match's, the device's) make it the thing itself where the category is a wide one.
     */
    fun icon(category: Category, label: String? = null, type: String? = null): Int = when (category) {
        Category.BODY_CAM -> R.drawable.ic_row_videocam
        Category.ALPR, Category.OTHER_CAMERA -> R.drawable.ic_set_camera
        // Their maker's address flags cameras, but also their hub, a dashcam or a car's adapter.
        Category.NETWORK_CAMERA -> RowIcons.of(type).takeIf { it in NOT_CCTV } ?: R.drawable.ic_row_cctv
        Category.AUDIO_SENSOR -> R.drawable.ic_car_voice
        Category.PUBLIC_SAFETY -> RowIcons.of(label, type).takeIf { it != 0 } ?: R.drawable.ic_row_shield
        Category.POLICE_REPORT -> when (label?.substringBefore(' ')) {
            null, "Police" -> R.drawable.ic_row_police
            "Accident" -> R.drawable.ic_row_crash
            "Traffic" -> R.drawable.ic_row_car
            else -> R.drawable.ic_car_warning
        }
        Category.MOBILE_PRINTER -> R.drawable.ic_row_print
        Category.DRONE -> R.drawable.ic_row_drone
        Category.AIRCRAFT -> R.drawable.ic_car_drone // a plane, whatever its name says
        Category.TRACKER -> R.drawable.ic_nav_place
        Category.GLASSES -> R.drawable.ic_row_glasses
        Category.CELL_ANOMALY -> R.drawable.ic_car_tower
        Category.GNSS -> R.drawable.ic_my_location
        Category.RADIO -> R.drawable.ic_row_two_way_radio
        Category.SKIMMER -> R.drawable.ic_row_card
        Category.CUSTOM -> RowIcons.of(type, label).takeIf { it != 0 } ?: R.drawable.ic_nav_flag
        Category.HACKER -> R.drawable.ic_row_bug
        Category.V2X -> when {
            label?.startsWith("Bus") == true -> R.drawable.ic_row_bus
            label?.startsWith("Traffic light") == true -> R.drawable.ic_row_traffic_light
            else -> R.drawable.ic_row_siren
        }
    }

    private val NOT_CCTV = setOf(R.drawable.ic_row_router, R.drawable.ic_set_camera, R.drawable.ic_row_car)

    /** An ordinary row's picture: what it is when that's known, else the radio it was heard on. */
    fun icon(sources: Set<Advert.Source>, type: String?, vendor: String? = null): Int = RowIcons.ofMaker(type, vendor).takeIf { it != 0 }
        ?: RowIcons.of(type).takeIf { it != 0 }
        ?: if (Advert.Source.BLE in sources) R.drawable.ic_row_bluetooth else R.drawable.ic_row_wifi

    /** [text] starts with the title's own first word ("Axon Enterprise, Inc." under "Axon body camera"): nothing new on the row. */
    fun repeats(title: String, text: String?): Boolean {
        fun first(s: String) = s.trim().split(' ', ',', '/').first().lowercase()
        return text != null && first(title).length > 2 && first(title) == first(text)
    }

    /** A match's tag, the same on every kind of row: "BODY CAM · strong 90%". */
    fun matchTag(name: String, confidence: Int) = "$name · ${Tier.of(confidence).label} $confidence%"

    /** The network name a flagged router's row shows next to its address, or null for every other row. */
    fun routerSsid(flagged: Boolean, sources: Set<Advert.Source>, name: String?, type: String?): String? =
        name?.takeIf { flagged && Advert.Source.WIFI in sources && type != null && DeviceIntel.isRouter(type) }

    /** A row's second line: the address, then [ssid] when it has one, then [vendor]. */
    fun subtitle(mac: String, ssid: String?, vendor: String?) =
        listOfNotNull(mac, ssid?.let { "\"$it\"" }, vendor).joinToString(" · ")

    /** How long ago, the same on every row. */
    fun ago(sec: Long) = when {
        sec < 2 -> "now"
        sec < 60 -> "${sec}s ago"
        else -> "${sec / 60} min ago"
    }

    /** The same in a narrow column: "now", "12s", "3 min". */
    fun agoShort(sec: Long) = ago(sec).removeSuffix(" ago")

    /** How strongly a row's picture and bars show, 1 just heard down to 0.35: WiFi is only heard once per scan, so it fades slower. */
    fun freshness(ageSec: Long, wifiOnly: Boolean): Float =
        (1f - (ageSec - 3) / (if (wifiOnly) 57f else 27f) * 0.65f).coerceIn(0.35f, 1f)

    /** An ordinary (not flagged) row's tag: the radios it was heard on. */
    fun radioTag(sources: Set<Advert.Source>, lora: Boolean = false): String = when {
        lora -> "LORA"
        Advert.Source.BLE in sources && Advert.Source.WIFI in sources -> "BLUETOOTH + WIFI"
        Advert.Source.WIFI in sources -> "WIFI"
        else -> "BLUETOOTH"
    }

    fun radioColor(sources: Set<Advert.Source>): Int = if (Advert.Source.BLE in sources) BLUETOOTH_TAG_COLOR else WIFI_TAG_COLOR

    /** A match's colour: weak matches amber, others their category's. */
    fun matchColor(context: Context, category: Category, tier: Tier): Int =
        ThemeManager.ink(context, if (tier == Tier.WEAK) WEAK_COLOR else category.colorArgb)

    /** [color] as text or a small dot on this theme's background, light or dark: leaned [by] towards the text colour. */
    fun legible(context: Context, color: Int, by: Float = 0.45f): Int {
        // Night Drive's inks are all dim reds: lean further to its text colour.
        val lean = if (ThemeManager.current(context) == ThemeManager.AppTheme.NIGHT_DRIVE) maxOf(by, 0.65f) else by
        return androidx.core.graphics.ColorUtils.blendARGB(ThemeManager.ink(context, color), ChipStyle.onSurface(context) or 0xFF000000.toInt(), lean)
    }

    private val timeFmt = DateFormat.getTimeInstance(DateFormat.SHORT)

    /** A device saved in a snapshot, as the main list shows a live one (heard from-to instead of "now"). */
    fun saved(context: Context, d: TripDeviceEntity): DeviceRow {
        val whitelisted = WhitelistCache.contains(d.mac)
        val category = Category.parse(d.category)?.takeIf { d.confidence > 0 }
        val tier = Tier.of(d.confidence)
        val alert = category != null && d.flagged && !whitelisted
        val sources = setOfNotNull(Advert.Source.entries.firstOrNull { it.name == d.source })
        val type = DeviceIntel.savedType(d.deviceType, d.vendor, d.mac) ?: d.deviceType
        val label = DeviceIntel.savedLabel(d.label, d.deviceType, d.vendor, d.mac)
        val alias = DeviceNames.of(d.mac)
        val tag = when {
            whitelisted -> "WHITELISTED"
            category != null -> matchTag(category.shortTag, d.confidence)
            else -> radioTag(sources)
        }
        val badges = buildList { if (Favorites.contains(d.mac)) add("★") }
        val ssid = routerSsid(category != null, sources, d.name, type)
        return DeviceRow(
            mac = d.mac,
            title = alias ?: label,
            icon = if (category != null && !whitelisted) icon(category, label, type) else icon(sources, type, d.vendor),
            subtitle = subtitle(d.mac, ssid, d.vendor?.takeUnless { category != null && repeats(alias ?: label, it) }),
            meta = (listOf(
                ProximityUtil.signal(d.bestRssi),
                timeFmt.format(Date(d.firstSeen)) + "–" + timeFmt.format(Date(d.lastSeen))
            ) + badges + listOfNotNull(
                if (alias != null) label
                else if (ssid != null) null
                else if (category != null && d.name != null && d.name != label) "\"${d.name}\"" else type?.takeIf { it != label },
                if (category != null) sources.joinToString("+") { if (it == Advert.Source.BLE) "BLE" else "WiFi" }.ifEmpty { null } else null
            )).joinToString(" · "),
            tag = tag,
            tagColor = when {
                whitelisted -> ThemeManager.ink(context, WHITELIST_COLOR)
                category == null -> ThemeManager.ink(context, radioColor(sources))
                else -> matchColor(context, category, tier)
            },
            highlight = if (alert) matchColor(context, category!!, tier) else null,
            flashing = false,
            bold = alert,
            rssi = d.bestRssi.takeIf(ProximityUtil::known),
            confidence = d.confidence.takeIf { category != null && !whitelisted }
        )
    }
}
