package com.rfsentinel.app.detect

import kotlin.math.sqrt

/**
 * Spots a likely police vehicle from the *combination* of equipment around it.
 * A lone Motorola radio, Zebra printer or Cradlepoint router is weak evidence
 * (stores and couriers use them too), but several different kinds of
 * police-type gear that arrive together and whose signals rise and fall
 * together are most likely installed in the same vehicle.
 *
 * Pure Kotlin: the registry feeds it recent tracks, it returns one extra
 * [Hit] per device that belongs to a group.
 */
object PatrolCluster {

    /** One device that can be part of a patrol-vehicle kit. */
    class Member(
        val mac: String,
        val role: String,
        val firstSeen: Long,
        val lastSeen: Long,
        /** RSSI samples (time ms, dBm), roughly one per second. */
        val samples: List<Pair<Long, Int>>,
        /** Bolted down at a spot you pass often ([FixedRouter.isFamiliar]). */
        val fixed: Boolean = false
    )

    class Group(val members: List<Member>, val roles: Set<String>, val correlated: Boolean) {
        val confidence: Int
            get() = (24 + 12 * roles.size + if (correlated) 10 else 0).coerceAtMost(88)
    }

    const val SOURCE = "RF Sentinel co-location analysis; each device alone is only weak evidence"

    private const val RECENT_MS = 60_000L
    private const val ARRIVAL_WINDOW_MS = 30_000L
    private const val WINDOW_MS = 120_000L
    private const val MIN_OVERLAP = 8
    private const val MIN_CORRELATION = 0.6
    private const val MIN_SPREAD_DB = 2.0

    private const val ROLE_SCREENING = "impairment-screening device"
    private const val ROLE_INTERFACE = "vehicle interface module"
    private const val ROLE_PRINTER = "mobile printer"
    /** The ZQ511 / ZQ521, the Zebra made for patrol cars' e-tickets. */
    private const val ROLE_CAR_PRINTER = "in-car ticket printer"
    private const val ROLE_RADIO = "two-way radio"
    private const val ROLE_ROUTER = "vehicle cellular router"
    /** Getac's laptops and tablets ride in utility trucks and ambulances as well. */
    private const val ROLE_RUGGED = "rugged laptop / body cam"
    /** i-PRO makes police body and in-car cameras, and the surveillance cameras of shops. */
    private const val ROLE_IPRO = "i-PRO camera"
    /**
     * Roles from makers whose products are mostly civilian (remote starters, medical and
     * gas-detection gear, label printers): they add to a group but can't make one on their own, so an
     * office, a stockroom or a driveway full of them never reads as a police vehicle.
     */
    private val SUPPORT_ROLES = setOf(ROLE_SCREENING, ROLE_INTERFACE, ROLE_PRINTER, ROLE_CAR_PRINTER)
    /**
     * Gear that police cars carry but so do guards, utility trucks and shops: one of these needs a
     * second, different one (a radio and a router) or a police-specific role to make a group.
     */
    private val DUAL_USE_ROLES = setOf(ROLE_RADIO, ROLE_ROUTER, ROLE_RUGGED, ROLE_IPRO)

    /** Plate readers made for patrol cars. The others (Flock, Jenoptik, toll gantries...) stand on poles, next to a router of their own. */
    private val CAR_PLATE_READER = Regex("genetec|autovu|neology|elsag|selex|adaptive recognition", RegexOption.IGNORE_CASE)

    private val ROLE_BY_VENDOR = listOf(
        Regex("axon|taser", RegexOption.IGNORE_CASE) to "Axon / TASER gear",
        Regex("motorola solutions|harris corp|l3harris", RegexOption.IGNORE_CASE) to ROLE_RADIO,
        Regex("cradlepoint|sierra wireless|peplink|inseego", RegexOption.IGNORE_CASE) to ROLE_ROUTER,
        Regex("zebra zq511", RegexOption.IGNORE_CASE) to ROLE_CAR_PRINTER,
        Regex("zebra|ruggedjet|pocketjet", RegexOption.IGNORE_CASE) to ROLE_PRINTER,
        Regex("dräger|draeger", RegexOption.IGNORE_CASE) to ROLE_SCREENING,
        Regex("fortin vehicle|fortin electronic", RegexOption.IGNORE_CASE) to ROLE_INTERFACE,
        Regex("cyberkar", RegexOption.IGNORE_CASE) to "in-car computer / console",
        Regex("getac", RegexOption.IGNORE_CASE) to ROLE_RUGGED,
        Regex("genetec", RegexOption.IGNORE_CASE) to "plate reader",
        Regex("\\bstalker|\\bdecatur|police speed radar", RegexOption.IGNORE_CASE) to "police radar",
        Regex("lightbar|siren controller|patrol products|police vehicle upfit", RegexOption.IGNORE_CASE) to "emergency-vehicle equipment",
        Regex("\\bi-pro\\b", RegexOption.IGNORE_CASE) to ROLE_IPRO,
        // WatchGuard Technologies makes office firewalls; WatchGuard Video made police cameras.
        Regex("\\butility,? inc|digital ally|watchguard(?! tech)|zepcam", RegexOption.IGNORE_CASE) to "police camera"
    )

    private val ROLE_BY_NAME = listOf(
        Regex("^(RJ-4|PJ-[78])", RegexOption.IGNORE_CASE) to ROLE_PRINTER,
        Regex("^(BC-0\\d|HS-01)", RegexOption.IGNORE_CASE) to ROLE_RUGGED
    )

    /** The patrol-kit role of a device, or null if it's ordinary. */
    fun roleOf(allHits: List<Hit>, vendor: String?, name: String?): String? {
        val hits = allHits.filter { it.source != SOURCE }
        // Not on a hint: a pairing name anyone can type, or a Getac known only by its name.
        if (hits.any { it.category == Category.BODY_CAM && it.confidence >= MIN_SPECIFIC && !it.label.contains("getac", ignoreCase = true) }) return "body camera"
        if (hits.any { it.category == Category.ALPR && it.confidence >= MIN_SPECIFIC && CAR_PLATE_READER.containsMatchIn(it.label) }) return "plate reader"
        // Motorola's former Avigilon address block: a building's surveillance camera, not a radio.
        val avigilon = hits.any { it.label.contains("avigilon", ignoreCase = true) }
        // A printer by its own match only: Zebra's address is also on store access points, scanners and tablets.
        val text = listOfNotNull(vendor?.takeUnless { roleByVendor(it) == ROLE_PRINTER }) + hits.filter {
            it.category == Category.PUBLIC_SAFETY || it.category == Category.MOBILE_PRINTER && it.confidence >= MIN_PRINTER
        }.map { it.label }
        text.forEach { t -> roleByVendor(t)?.let {
            return it.takeUnless { r -> r == ROLE_ROUTER && VehicleRouter.ordinary(name) || r == ROLE_RADIO && avigilon }
        } }
        return name?.let { roleByName(it) }
    }
    /** Under this a printer match is only its maker's name. */
    private const val MIN_PRINTER = 35
    /** Under this a body camera or plate reader match is only a hint. */
    private const val MIN_SPECIFIC = 45
    private val roleByVendor = Memo { t -> ROLE_BY_VENDOR.firstOrNull { it.first.containsMatchIn(t) }?.second }
    private val roleByName = Memo { n -> ROLE_BY_NAME.firstOrNull { it.first.containsMatchIn(n) }?.second }

    /**
     * Whether these roles together are worth calling a vehicle: a police-specific role, or two different
     * dual-use ones (a radio and a router). Support roles only add to the score.
     */
    fun isVehicle(roles: Set<String>, moving: Set<String> = roles): Boolean {
        if (roles.size < 2) return false
        val core = roles - SUPPORT_ROLES
        // Dual-use gear only counts when it isn't bolted down ([moving]: the roles of gear that isn't). A router and the
        // ticket printer made for patrol cars is a kit too. Not a radio and that printer: stockrooms have both.
        return (core - DUAL_USE_ROLES).isNotEmpty() || (core intersect moving).size >= 2 || (ROLE_ROUTER in moving && ROLE_CAR_PRINTER in moving)
    }

    /** Groups of at least two different roles that are travelling / parked together. */
    fun groups(members: List<Member>, now: Long): List<Group> {
        val live = members.filter { now - it.lastSeen <= RECENT_MS }
        if (live.size < 2) return emptyList()
        val parent = IntArray(live.size) { it }
        fun find(i: Int): Int { var x = i; while (parent[x] != x) x = parent[x]; return x }
        val correlatedPairs = HashSet<Int>()
        for (i in live.indices) for (j in i + 1 until live.size) {
            val a = live[i]; val b = live[j]
            if (a.role == b.role) continue
            val m = motion(a.samples, b.samples, now)
            val together = when (m) {
                is Motion.Moving -> m.r >= MIN_CORRELATION
                // Both parked: signals can't correlate, so arriving together is the only clue.
                Motion.BothFlat -> kotlin.math.abs(a.firstSeen - b.firstSeen) <= ARRIVAL_WINDOW_MS
                // One moves while the other sits still: not the same vehicle. Too little
                // overlap: no evidence either way, so don't group.
                Motion.OneFlat, Motion.TooShort -> false
            }
            if (together) {
                parent[find(i)] = find(j)
                if (m is Motion.Moving) { correlatedPairs += i; correlatedPairs += j }
            }
        }
        return live.indices.groupBy { find(it) }.values
            .map { idx -> Group(idx.map { live[it] }, idx.map { live[it].role }.toSet(), idx.any { it in correlatedPairs }) }
            .filter { g -> isVehicle(g.roles, g.members.filter { !it.fixed }.map { it.role }.toSet()) }
    }

    /** The cluster hit for [mac], if it belongs to a group. */
    fun hitFor(mac: String, groups: List<Group>): Hit? {
        val g = groups.firstOrNull { grp -> grp.members.any { it.mac == mac } } ?: return null
        val me = g.members.first { it.mac == mac }
        val others = g.members.filter { it.mac != mac }
        return Hit(
            Category.PUBLIC_SAFETY,
            me.role.replaceFirstChar { it.uppercase() } + " in a possible police vehicle (${g.roles.size} kinds of gear together)",
            g.confidence,
            "Heard together with " + others.joinToString { "${it.role} ${it.mac}" } +
                if (g.correlated) " - their signals rise and fall together (same vehicle)"
                else " - they arrived within 30 s of each other",
            SOURCE
        )
    }

    /** How two devices' signals behave over the same seconds. */
    sealed interface Motion {
        /** Both signals vary: [r] is their Pearson correlation. */
        data class Moving(val r: Double) : Motion
        /** Both signals are flat: both parked relative to you. */
        data object BothFlat : Motion
        /** One varies while the other is flat: they aren't moving together. */
        data object OneFlat : Motion
        /** Fewer than [MIN_OVERLAP] shared seconds. */
        data object TooShort : Motion
    }

    /**
     * Compares two RSSI series over the last [WINDOW_MS], aligned by second.
     * A signal whose standard deviation is under [MIN_SPREAD_DB] counts as flat.
     */
    fun motion(a: List<Pair<Long, Int>>, b: List<Pair<Long, Int>>, now: Long): Motion {
        fun bucket(s: List<Pair<Long, Int>>) =
            s.filter { now - it.first <= WINDOW_MS }.associate { it.first / 1000 to it.second.toDouble() }
        val ba = bucket(a); val bb = bucket(b)
        val keys = ba.keys.intersect(bb.keys)
        if (keys.size < MIN_OVERLAP) return Motion.TooShort
        val xs = keys.map { ba.getValue(it) }; val ys = keys.map { bb.getValue(it) }
        val mx = xs.average(); val my = ys.average()
        val sx = sqrt(xs.sumOf { (it - mx) * (it - mx) } / xs.size)
        val sy = sqrt(ys.sumOf { (it - my) * (it - my) } / ys.size)
        val flatX = sx < MIN_SPREAD_DB; val flatY = sy < MIN_SPREAD_DB
        if (flatX && flatY) return Motion.BothFlat
        if (flatX || flatY) return Motion.OneFlat
        val cov = xs.indices.sumOf { (xs[it] - mx) * (ys[it] - my) } / xs.size
        return Motion.Moving(cov / (sx * sy))
    }
}
