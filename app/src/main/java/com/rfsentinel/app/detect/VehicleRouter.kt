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
        "camping", "marina", "rv")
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

    /** AirLink XR80 / XR90: the only AirLink routers with WiFi 6, on four antennas (MP70, RV55, RX55 and MG90 are WiFi 5). */
    private fun isXr(w: Advert.WifiInfo) =
        (w.standard?.contains("802.11ax") == true || w.infoElements.any { (id, d) -> id == 255 && d.isNotEmpty() && Bytes.u8(d, 0) == 35 }) &&
            (WifiFingerprint.parse(w.infoElements).streams ?: 0) >= 4

    /** [hits] of one advert, its vehicle-router matches raised or lowered by what its network says. */
    fun refine(hits: List<Hit>, a: Advert): List<Hit> {
        val w = a.wifi ?: return hits
        if (w.client) return hits
        fun maker(h: Hit) = h.source != com.rfsentinel.app.oui.OuiEntry.YOURS && FixedRouter.routerOnly(listOf(h))
        val router = hits.filter(::maker).maxByOrNull { it.confidence } ?: return hits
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
                        "other public services", "Network-name keywords on a vehicle router")
                else if (use == Use.FLEET) Hit(Category.PUBLIC_SAFETY, "Cellular router of a vehicle fleet", 30,
                    "A vehicle router whose network \"${a.name}\" is named for a fleet", "Network-name keywords on a vehicle router")
                else null,
                if (router.label.startsWith("Sierra", ignoreCase = true) && isXr(w)) Hit(Category.PUBLIC_SAFETY,
                    "Sierra Wireless AirLink XR80 / XR90 (router sold for first responders)", 30,
                    "WiFi 6 on four antennas: of the AirLink routers only the XR80 and XR90 have it. Also in buses and utility trucks",
                    "Sierra Wireless AirLink comparison chart") else null)
        }
    }

    private const val ORDINARY_SCORE = 15
    private val BRANDS = listOf("Cradlepoint", "Sierra Wireless", "Peplink", "Inseego")
    private fun brand(label: String) = BRANDS.firstOrNull { label.contains(it, ignoreCase = true) } ?: "Cellular"
}
