package com.rfsentinel.app.ui

import android.content.Context
import com.rfsentinel.app.data.Favorites
import com.rfsentinel.app.data.TripDeviceEntity
import com.rfsentinel.app.data.WhitelistCache
import com.rfsentinel.app.detect.Advert
import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.detect.DeviceIntel
import com.rfsentinel.app.detect.Hit
import com.rfsentinel.app.detect.Memo
import com.rfsentinel.app.service.DeviceRegistry
import com.rfsentinel.app.util.Prefs

/** The device filters shared by the list and the map, so both pick the same devices. */
enum class DeviceFilter(val label: String, val liveOnly: Boolean = false) {
    // Chip order: most useful first.
    ALL("All"),
    FLAGGED("Flagged"),
    /** What a paired radar detector hears: not devices, from [com.rfsentinel.app.esp.RadarDetector] (list and radar). */
    RADAR("Radar detector", liveOnly = true),
    TRACKERS("Trackers"),
    DRONES("Drones"),
    FAVORITES("Favorites"),
    NEW("New", liveOnly = true),
    BLE("Bluetooth"),
    WIFI("WiFi"),
    /** Cell towers: not devices, listed from the cell snapshot (list only, not the map). */
    CELLS("Cells", liveOnly = true),
    /** RTL-SDR radio hits: not devices, listed from the radio log (list only). */
    RADIO("Radio", liveOnly = true),
    /** P25 talkgroups watched or heard close by on the site's input: not devices, from the P25 log (list only). */
    TALKGROUPS("Talkgroups", liveOnly = true),
    /** Waze reports: not devices, drawn on the map from the Waze poll (map only). */
    WAZE("Waze", liveOnly = true),
    /** Aircraft from the RTL-SDR's ADS-B receiver and the online feeds: not devices (list and map). */
    AIRCRAFT("Aircraft", liveOnly = true),
    /** Heard by external hardware: an ESP32 board (USB or OUI-SPY over Bluetooth) or a USB WiFi adapter. */
    EXTERNAL("External", liveOnly = true),
    /** Heard by a linked Sentinel over Bluetooth (Sentinel Link). */
    SENTINELS("Sentinels", liveOnly = true),
    /** Heard by a Sentinel far away, over a Meshtastic node or the internet relay. */
    MESH("Mesh", liveOnly = true),
    /** Meshtastic / MeshCore nodes a mesh radio heard over LoRa (on the map where they share a GPS position). */
    LORA("LoRa"),
    // Kinds of device, from what identified them (see DeviceIntel).
    VEHICLES("Vehicles"),
    PHONES("Phones"),
    AUDIO("Audio"),
    CAMERAS("Cameras"),
    ROUTERS("Routers"),
    /** Business access points and account sign-in (enterprise) WiFi: offices, shops, schools, hotels. */
    ACCESS_POINTS("Access points"),
    HOTSPOTS("Hotspots"),
    TVS("TVs & consoles"),
    SMART_HOME("Smart home"),
    COMPUTERS("Computers"),
    /** Made by Apple, whatever kind (iPhone, Mac, AirPods, AirTag...). */
    APPLE("Apple"),
    /** In none of the kinds above (nor a tracker or drone): what Group by Category puts under "Other". */
    OTHER("Other");

    /**
     * What a filter looks at, the same for a device heard now and one saved in a snapshot or a trace,
     * so every filter (and any added later) works on both.
     */
    class Seen(
        val mac: String,
        val type: String,
        val name: String?,
        val hits: List<Hit>,
        val sources: Set<Advert.Source>,
        val flagged: Boolean,
        val facts: List<Pair<String, String>> = emptyList(),
        val isNew: Boolean = false,
        val remoteId: Boolean = false,
        /** The address registrant, when the address is a fixed one. */
        val vendor: String? = null
    ) {
        /** The type and every other kind the evidence points to ([DeviceIntel.hintTypes]): the category chips use them all. */
        /** The name is a network's name (an access point heard on WiFi only): it already decided the type. */
        val nameIsSsid get() = Advert.Source.BLE !in sources && Advert.Source.WIFI in sources
        val types: List<String> by lazy {
            // A device heard on someone's network only says it's some WiFi device: it counts for no category by itself.
            listOfNotNull(type.takeUnless { it.startsWith(DeviceIntel.WIFI_CLIENT_TYPE) }) + DeviceIntel.hintTypes(name, facts, vendor, nameIsSsid)
        }
        fun anyType(kind: Memo<Boolean>) = types.any { kind(it) }
    }

    fun matches(s: DeviceRegistry.Snapshot): Boolean = matches(seen(s))

    /** A device saved in a snapshot or a trace (its type read with today's names, see [DeviceIntel.savedType]). */
    fun matches(d: TripDeviceEntity): Boolean = !liveOnly && matches(seen(d))

    fun matches(s: Seen): Boolean = when (this) {
        ALL -> true
        FLAGGED -> s.flagged
        TRACKERS -> !(excludeAirTags && isAppleFindMy(s)) && (s.hits.any { it.category == Category.TRACKER } ||
            TRACKER_TYPE(s.type))
        DRONES -> s.hits.any { it.category == Category.DRONE } || s.remoteId || s.type.startsWith("Drone")
        NEW -> s.isNew
        CELLS, WAZE, RADIO, RADAR, TALKGROUPS, AIRCRAFT -> false
        // The LoRa nodes a Meshtastic / MeshCore node reports have their own chip: counted here too, External would
        // only ever repeat LoRa's number on a phone whose one piece of hardware is that node.
        EXTERNAL -> (com.rfsentinel.app.esp.HeardBy.esp.recent(s.mac) || com.rfsentinel.app.esp.HeardBy.usb.recent(s.mac) ||
            com.rfsentinel.app.esp.HeardBy.usbBt.recent(s.mac)) && !com.rfsentinel.app.esp.isLoRaNode(s.mac, s.name)
        SENTINELS -> com.rfsentinel.app.esp.HeardBy.peerBluetooth.recent(s.mac) && bySentinel(s.mac)
        MESH -> com.rfsentinel.app.esp.HeardBy.peerMesh.recent(s.mac) && bySentinel(s.mac)
        LORA -> com.rfsentinel.app.esp.isLoRaNode(s.mac, s.name)
        FAVORITES -> Favorites.contains(s.mac)
        // A LoRa node arrives as a Bluetooth sighting with a made-up address: it has its own chip, so the radio chips add up to All.
        BLE -> Advert.Source.BLE in s.sources && !com.rfsentinel.app.esp.isLoRaNode(s.mac, s.name)
        WIFI -> Advert.Source.WIFI in s.sources
        // The kinds below look at every clue (the type and the hints, see [Seen.types]), not only the type that won.
        VEHICLES -> s.anyType(VEHICLE_TYPE) || s.hits.any { it.category == Category.V2X }
        // A watch counts as its owner's phone for tracker checks, not on this chip.
        PHONES -> (s.types.any { DeviceIntel.isPhone(it, null) } || (!s.nameIsSsid && DeviceIntel.isPhone(null, s.name))) && !s.type.startsWith("Apple Watch")
        AUDIO -> (s.anyType(AUDIO_TYPE) || s.facts.contains("Identified by" to "Fast Pair model ID")) &&
            s.hits.none { it.category == Category.AUDIO_SENSOR }
        CAMERAS -> s.anyType(CAMERA_TYPE) || s.hits.any { it.category in CAMERA_CATEGORIES }
        ROUTERS -> s.types.any { DeviceIntel.isRouter(it) } && !s.anyType(VEHICLE_TYPE)
        ACCESS_POINTS -> s.anyType(ACCESS_POINT_TYPE)
        HOTSPOTS -> s.anyType(HOTSPOT_TYPE)
        TVS -> s.anyType(TV_TYPE)
        SMART_HOME -> s.anyType(SMART_HOME_TYPE) && !s.anyType(VEHICLE_TYPE)
        COMPUTERS -> s.anyType(COMPUTER_TYPE) || s.name?.let { COMPUTER_NAME(it) } == true
        APPLE -> s.anyType(APPLE_TYPE) || s.vendor?.startsWith("Apple", ignoreCase = true) == true ||
            s.hits.any { com.rfsentinel.app.detect.SignatureEngine.isAppleFindMy(it) }
        OTHER -> NOT_OTHER.none { it.matches(s) }
    }

    companion object {
        /** Settings > Exclude Apple AirTags: kept here so the list and map filters needn't read prefs per device. */
        @Volatile var excludeAirTags = false

        /** Sentinels and Mesh show only what this one hears, picked in the row under the chips; null: all of them. */
        @Volatile var sentinel: String? = null
        private fun bySentinel(mac: String) = sentinel?.let { com.rfsentinel.app.esp.HeardBy.bySentinel.recent(it, mac) } ?: true

        /** The device-kind filters (from the device's type), after the main ones. */
        val KINDS = listOf(VEHICLES, PHONES, COMPUTERS, AUDIO, CAMERAS, ROUTERS, ACCESS_POINTS, HOTSPOTS, TVS, SMART_HOME, APPLE)
        private val NOT_OTHER = listOf(TRACKERS, DRONES) + KINDS

        // Each kind from the types DeviceIntel gives (its own names, the Bluetooth appearance names and
        // older versions' names, so saved snapshots and traces sort the same way).
        private fun kind(re: String): Memo<Boolean> = Regex(re, RegexOption.IGNORE_CASE).let { r -> Memo { r.containsMatchIn(it) } }
        private val TRACKER_TYPE = kind("tracker|find my|airtag|key finder|^tag$|^keyring")
        private val VEHICLE_TYPE = kind("^vehicle|^general motors|^car connectivity|^rivian|^tesla|^motorized vehicle|^train wifi|tire pressure")
        private val AUDIO_TYPE = kind("headphone|earbud|airpods|beats|speaker|soundbar|\\bbuds\\b|audio|(?<!vr )headset|hearing aid|" +
            "bose|jbl|jabra|sennheiser|soundcore|skullcandy|sonos")
        private val CAMERA_TYPE = kind("^(dashcam|action camera|security camera|camera)|body cam|\\bcam(era)?\\b")
        /** Detection categories that are cameras (police, home security, action / hidden, recording glasses). */
        private val CAMERA_CATEGORIES = setOf(Category.BODY_CAM, Category.ALPR, Category.NETWORK_CAMERA, Category.OTHER_CAMERA, Category.GLASSES)
        // Business access points and account sign-in WiFi are neither routers nor hotspots: they have their own kind.
        private val ACCESS_POINT_TYPE = kind("^business (access point|wifi)")
        private val HOTSPOT_TYPE = kind("^(public wifi hotspot|mobile hotspot box|phone hotspot|train wifi|open wifi)")
        private val TV_TYPE = kind("^(smart tv|tv / streaming|game console|game controller|vr headset|apple tv)|television|set-top|media player|^gaming|gamepad|joystick")
        private val SMART_HOME_TYPE = kind("smart-home|smart home|^iot|smart plug|bthome|^sensor|environmental sensor|light|" +
            "thermostat|alarm / security panel|^hvac|^heating|air conditioning|humidifier|^fan\\b|access control|door lock|power device|domestic appliance|" +
            "window covering|motorized device")

        // Macs, PCs and laptops (not "phone or computer" guesses, nor a WiFi client that may be either).
        private val COMPUTER_TYPE = kind("^(computer|mac|imac|laptop|desktop|notebook|chromebook|windows pc)\\b|" +
            "\\bmac (mini|pro|studio)\\b|macbook|personal computer")
        /** Windows' default computer names (DESKTOP-1A2B3C4, LAPTOP-1A2B3C4D) and named laptops. */
        private val COMPUTER_NAME = kind("^(desktop|laptop)-[0-9a-z]{7,8}$|macbook|\\bimac\\b|thinkpad|chromebook|surface (pro|laptop|book)")
        private val APPLE_TYPE = kind("^apple|iphone|\\bipad|macbook|\\bimac\\b|^mac\\b|airpods|airtag|homepod|apple tv|find my|airplay|vision pro|^beats")

        private fun isAppleFindMy(s: Seen) =
            s.type.contains("Find My", true) || s.type.contains("AirTag", true) ||
                s.hits.any { com.rfsentinel.app.detect.SignatureEngine.isAppleFindMy(it) }

        fun seen(s: DeviceRegistry.Snapshot) = Seen(
            s.mac, s.deviceType, s.name, s.hits, s.sources, s.best != null && !WhitelistCache.contains(s.mac),
            s.facts, s.isNew, s.remoteId != null, s.vendor
        )

        fun seen(d: TripDeviceEntity) = Seen(
            d.mac, DeviceIntel.savedType(d.deviceType, d.vendor, d.mac).orEmpty(), d.name,
            listOfNotNull(Category.parse(d.category)?.let { Hit(it, d.label, d.confidence, d.evidence.orEmpty(), "") }),
            setOfNotNull(Advert.Source.entries.firstOrNull { it.name == d.source }), d.flagged, vendor = d.vendor
        )

        fun parse(name: String?) = entries.firstOrNull { it.name == name } ?: ALL

        /**
         * The All chip's number: every row the All list shows (search aside), so it adds up with the list and the other
         * chips - the devices, cell towers, Waze reports, radio and the talkgroups All lists, and of the aircraft the
         * flagged ones (the rest are only under Aircraft).
         */
        fun allCount(devices: Int, aircraft: List<com.rfsentinel.app.online.PoliceAircraft.Seen>, cells: Int, waze: Int,
                     radio: Int, talkgroups: Int) = devices + aircraft.count { it.hit != null } + cells + waze + radio + talkgroups

        /**
         * The main screen's chip order: the counts worth a glance first (flagged, then what's heard on each
         * radio), so they fit without scrolling; the narrower filters after them.
         */
        val MAIN_ORDER = listOf(ALL, FLAGGED, RADAR, BLE, WIFI, CELLS, TRACKERS, DRONES, AIRCRAFT, RADIO, TALKGROUPS, WAZE, EXTERNAL, SENTINELS, MESH, LORA, FAVORITES, NEW, CAMERAS) + (KINDS - CAMERAS) + OTHER

        /** The chips of a saved snapshot or trace: the main screen's, less those that only mean something live. */
        val SAVED_ORDER = MAIN_ORDER.filterNot { it.liveOnly }

        /** The main screen's chosen filter, when a saved snapshot or trace can use it (else All). */
        fun savedStart(context: Context) = parse(Prefs.mapFilter(context)).takeIf { it in SAVED_ORDER } ?: ALL
    }
}
