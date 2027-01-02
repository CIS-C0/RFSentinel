package com.rfsentinel.app.detect

/**
 * Tells a patrol car's router from the same maker's router on a bus, a truck or a shop's counter. The address only says
 * "Cradlepoint" or "Sierra Wireless"; the network's name and the radio say more:
 *  - a fleet's car network ("...-Veh", "...-MDT") or one of the routers sold for first responders raises the match;
 *  - a passenger, company or kiosk network, a branch router or a pocket hotspot lowers it: listed, never an alert, and
 *    no part of a patrol car ([PatrolCluster]).
 * Entries of your own watchlist are never lowered.
 */
object VehicleRouter {

    enum class Use { FLEET_CAR, FLEET, ORDINARY, HOTSPOT, UNKNOWN }

    /** Words for the police cars of a fleet and their computers. */
    private val CAR_WORDS = setOf("veh", "vehs", "vehicle", "vehicles", "vehicule", "vehicules", "véhicule", "véhicules", "fahrzeug",
        "cruiser", "cruisers", "squad", "squadcar", "patrolcar", "patrouille", "mdt", "mdc", "mvr", "incar")
    /** Any fleet's words, a plumber's too: they only back something else. */
    private val FLEET_WORDS = setOf("fleet", "flotte", "flota", "unit", "car")
    /** Passengers, shops, goods: whatever the router is in, it isn't a patrol car. */
    private val ORDINARY_WORDS = setOf("bus", "buses", "autobus", "schoolbus", "minibus", "transit", "coach", "shuttle", "navette", "tram", "metro", "circuit",
        "taxi", "limo", "truck", "trucks", "trucking", "camion", "camions", "transport", "transports", "logistics", "logistique", "freight", "cargo",
        "delivery", "livraison", "waste", "recycling", "recyclage", "construction", "excavation", "crane", "towing", "remorquage",
        "guest", "guests", "invite", "invites", "public", "passenger", "passengers", "passager", "passagers", "customer", "customers", "client", "clients",
        "hotel", "motel", "store", "shop", "magasin", "boutique", "restaurant", "kiosk", "kiosque", "atm", "signage", "school", "ecole", "clinic", "farm",
        "camping", "marina", "rv", "hotspot")
    /** Pocket hotspots on their own name: a person's, in a bag. */
    private val HOTSPOT = Regex("^(mifi|ins-m|jetpack|m[23]\\d{3}-)", RegexOption.IGNORE_CASE)

    private val PUBLIC_SAFETY = Regex("public[^a-z0-9]?safety", RegexOption.IGNORE_CASE)
    private val WORD_BREAK = Regex("[^\\p{L}\\p{N}]+|(?<=\\p{Ll})(?=\\p{Lu})|(?<=\\p{L})(?=\\p{N})|(?<=\\p{N})(?=\\p{L})")

    private val useMemo = Memo<Use> { name ->
        val words = name.split(WORD_BREAK).map { it.lowercase() }
        when {
            HOTSPOT.containsMatchIn(name) -> Use.HOTSPOT
            FixedRouter.isBranchName(name) -> Use.ORDINARY
            SignatureEngine.namesPolice(name) || PUBLIC_SAFETY.containsMatchIn(name) -> Use.FLEET_CAR
            words.any { it in ORDINARY_WORDS } -> Use.ORDINARY
            words.any { it in CAR_WORDS } -> Use.FLEET_CAR
            words.any { it in FLEET_WORDS } -> Use.FLEET
            else -> Use.UNKNOWN
        }
    }

    /** What a vehicle router's network [name] says it rides in. */
    fun use(name: String?): Use = if (name.isNullOrBlank()) Use.UNKNOWN else useMemo(name.trim())

    /** The name says it's no patrol car's router. */
    fun ordinary(name: String?) = use(name).let { it == Use.ORDINARY || it == Use.HOTSPOT }

    /** Makers of the routers sold for vehicles, as the IEEE register names them. */
    private val ROUTER_MAKER = Regex("cradlepoint|sierra wireless|peplink|pepwave|inseego|novatel wireless|digi international|teltonika|netmodule|westermo", RegexOption.IGNORE_CASE)
    /** Industrial WiFi modules and bridges, wired into vehicles but also into cabinets, printers and machines. */
    private val BRIDGE_MAKER = Regex("silex|moxa|lantronix|advantech|compex|mikrotik|routerboard", RegexOption.IGNORE_CASE)

    /**
     * Who made the radio at [mac]. A router's extra networks use its own address with the "locally administered" bit
     * set: such an address counts only when clearing that bit gives a vehicle router or bridge maker, as a phone's
     * random address can give anyone's.
     */
    private fun maker(mac: String): String? = VendorDb.macVendor(mac) ?: run {
        val first = mac.take(2).toIntOrNull(16) ?: return null
        if (first and 0x02 == 0) return null
        VendorDb.macVendor("%02X".format(first and 0xFD) + mac.drop(2))?.takeIf { ROUTER_MAKER.containsMatchIn(it) || BRIDGE_MAKER.containsMatchIn(it) }
    }

    /**
     * A network name that only hints at police ([h]), weighed by who made the access point: the same words on a home or
     * office router are a joke, initials or a house number far more often than a patrol car.
     */
    fun weigh(h: Hit, name: String, mac: String): Hit {
        val maker = maker(mac)
        if (maker != null && ROUTER_MAKER.containsMatchIn(maker)) return h
        fun lowered(to: Int, why: String) = h.copy(confidence = minOf(h.confidence, to), evidence = h.evidence + ". " + why)
        return when (h.label) {
            SignatureEngine.VEHICLE_NUMBER_LABEL -> lowered(25, "This one isn't on a vehicle router" + (maker?.let { " ($it)" } ?: ""))
            SignatureEngine.POLICE_NAME_LABEL -> when {
                maker != null && !BRIDGE_MAKER.containsMatchIn(maker) -> lowered(30, "This one is on $maker hardware, not a vehicle router")
                SignatureEngine.onlyInitials(name) -> lowered(30, "\"PD\" alone is also a person's initials")
                else -> h
            }
            else -> h
        }
    }

    /** A vehicle router or bridge that looks for WiFi ([names] it asked for) and asks for a fleet's car network: its own depot's or car's. */
    fun seeking(mac: String, names: Collection<String>): Hit? {
        val name = names.firstOrNull { use(it) == Use.FLEET_CAR } ?: return null
        val maker = maker(mac)?.takeIf { ROUTER_MAKER.containsMatchIn(it) || BRIDGE_MAKER.containsMatchIn(it) } ?: return null
        return Hit(Category.PUBLIC_SAFETY, "Vehicle radio looking for a fleet car network, possibly police", 45,
            "A $maker radio asks for the network \"$name\", named for a fleet's cars or their computers. Police, but also other public services",
            NAME_SOURCE)
    }

    /** AirLink XR80 / XR90: the only AirLink routers with WiFi 6, on four antennas (MP70, RV55, RX55 and MG90 are WiFi 5). */
    private fun isXr(w: Advert.WifiInfo) =
        (w.standard?.contains("802.11ax") == true || w.infoElements.any { (id, d) -> id == 255 && d.isNotEmpty() && Bytes.u8(d, 0) == 35 }) &&
            (WifiFingerprint.parse(w.infoElements).streams ?: 0) >= 4

    /** [hits] of one advert, its vehicle-router matches raised or lowered by what its network says. */
    fun refine(hits: List<Hit>, a: Advert): List<Hit> {
        val w = a.wifi ?: return hits
        if (w.client) return hits
        fun maker(h: Hit) = h.source != com.rfsentinel.app.oui.OuiEntry.YOURS && FixedRouter.routerOnly(listOf(h))
        val router = hits.filter(::maker).maxByOrNull { it.confidence } ?: return hits + listOfNotNull(unlisted(a))
        val use = use(a.name)
        return when (use) {
            Use.ORDINARY, Use.HOTSPOT -> hits.filterNot(::maker) + Hit(Category.PUBLIC_SAFETY,
                brand(router.label) + if (use == Use.HOTSPOT) " pocket hotspot" else " router (bus, truck, shop or company)", ORDINARY_SCORE,
                "${router.evidence}, but its network \"${a.name}\" " +
                    if (use == Use.HOTSPOT) "is a pocket hotspot's own name" else "is a passenger, company or fixed router's", router.source)
            else -> hits + listOfNotNull(
                // A name with a police word has its own match already.
                if (SignatureEngine.namesPolice(a.name.orEmpty())) null
                else if (use == Use.FLEET_CAR) Hit(Category.PUBLIC_SAFETY, "Fleet car network, possibly police", 45,
                    "A vehicle router whose network \"${a.name}\" is named for a fleet's cars or their computers. Police, but also " +
                        "other public services", NAME_SOURCE)
                else if (use == Use.FLEET) Hit(Category.PUBLIC_SAFETY, "Cellular router of a vehicle fleet", 30,
                    "A vehicle router whose network \"${a.name}\" is named for a fleet", NAME_SOURCE)
                else null,
                if (router.label.startsWith("Sierra", ignoreCase = true) && isXr(w)) Hit(Category.PUBLIC_SAFETY,
                    "Sierra Wireless AirLink XR80 / XR90 (router sold for first responders)", 30,
                    "WiFi 6 on four antennas: of the AirLink routers only the XR80 and XR90 have it. Also in buses and utility trucks",
                    "Sierra Wireless AirLink comparison chart") else null)
        }
    }

    /**
     * A fleet's car network whose address no watchlist entry covers: a vehicle router's extra network alerts like its
     * main one; an industrial bridge's only when it's locked (fleets wire them into cars, factories into machines).
     */
    private fun unlisted(a: Advert): Hit? {
        if (use(a.name) != Use.FLEET_CAR) return null
        val maker = maker(a.mac) ?: return null
        val router = ROUTER_MAKER.containsMatchIn(maker)
        // A name with a police word has its own match already.
        if (!router && (!BRIDGE_MAKER.containsMatchIn(maker) || SignatureEngine.namesPolice(a.name.orEmpty()))) return null
        val locked = a.wifi?.capabilities.orEmpty().let { c -> "PSK" in c || "SAE" in c || "EAP" in c }
        return Hit(Category.PUBLIC_SAFETY, "Fleet car network, possibly police", if (router) 55 else if (locked) 50 else 40,
            "Network \"${a.name}\", named for a fleet's cars or their computers, on ${if (router) "a vehicle router" else "an industrial WiFi bridge"} " +
                "($maker). Police, but also other public services", NAME_SOURCE)
    }

    private const val NAME_SOURCE = "Network-name keywords on a vehicle router"
    internal const val ORDINARY_SCORE = 15
    private val BRANDS = listOf("Cradlepoint", "Sierra Wireless", "Peplink", "Inseego")
    private fun brand(label: String) = BRANDS.firstOrNull { label.contains(it, ignoreCase = true) } ?: "Cellular"
}
