package com.rfsentinel.app.esp

/**
 * North American V2X message bodies (SAE J2735, 2016 ASN.1, unaligned PER) as far as RF Sentinel needs them: a traffic
 * light's preemption / priority state (SPaT), who asks a light for green and from where (SRM), the light's answer (SSM),
 * an emergency vehicle's own alert (EVA, recognised by its id only) and an emergency vehicle's light bar and siren (BSM
 * part II). Each reader stops at the fields it uses and returns null on anything that doesn't fit. Receive-only.
 */
internal object J2735 {
    const val SPAT = 19
    const val BSM = 20
    const val EVA = 22
    const val SRM = 29
    const val SSM = 30

    /** DE_BasicVehicleRole, by value. */
    private val ROLES = arrayOf("vehicle", "public transport vehicle", "special transport", "dangerous goods truck", "road works vehicle",
        "rescue vehicle", "emergency vehicle", "safety car", "vehicle", "truck", "motorcycle", "roadside unit", "police car",
        "fire truck", "ambulance", "transport department vehicle", "transit bus", "slow-moving vehicle", "stop-and-go vehicle",
        "cyclist", "pedestrian", "non-motorized vehicle", "military vehicle")

    fun roleName(role: Int?): String? = role?.let { ROLES.getOrNull(it) }
    fun isResponder(role: Int?) = role in RESPONDERS
    fun isTransit(role: Int?) = role == 1 || role == 16
    private val RESPONDERS = setOf(5, 6, 12, 13, 14)

    data class Spat(val intersection: Int, val preempt: Boolean, val priority: Boolean)
    data class Request(val intersection: Int?, val cancel: Boolean, val approach: String?, val role: Int?,
                       val lat: Double?, val lon: Double?, val headingDeg: Double?, val speedMps: Double?)
    data class Status(val intersection: Int?, val role: Int?, val status: Int?)
    /** [siren] / [lights]: DE_SirenInUse / DE_LightbarInUse (2 = in use); null when the vehicle sent no alerts container. */
    data class Bsm(val lat: Double?, val lon: Double?, val speedMps: Double?, val headingDeg: Double?,
                   val siren: Int?, val lights: Int?, val response: Int?)

    // ---- SPaT -------------------------------------------------------------------------------------

    /** The first intersection's status bits: preemptIsActive (3), signalPriorityIsActive (4). */
    fun spat(p: ByteArray, at: Int): Spat? = runCatching {
        val b = Bits(p, at)
        b.bit()
        val ts = b.bit(); val name = b.bit(); b.bit()
        if (ts) b.skip(20)
        if (name) skipName(b)
        b.skip(5) // intersections - 1
        b.bit()
        val iName = b.bit(); b.skip(5) // moy, timeStamp, enabledLanes, maneuverAssistList, regional
        if (iName) skipName(b)
        val id = refId(b)
        b.skip(7) // revision
        val s = b.int(16)
        if (s and 0x3 != 0) return null // bits 14-15 aren't defined
        Spat(id, s and 0x1000 != 0, s and 0x0800 != 0)
    }.getOrNull()

    // ---- SRM ----------------------------------------------------------------------------------------

    fun srm(p: ByteArray, at: Int): Request? = runCatching {
        val b = Bits(p, at)
        b.bit()
        val ts = b.bit(); val seq = b.bit(); val req = b.bit(); b.bit()
        if (ts) b.skip(20)
        b.skip(16)
        if (seq) b.skip(7)
        var inter: Int? = null; var cancel = false; var approach: String? = null
        if (req) repeat(b.int(5) + 1) { i ->
            val pkgExt = b.bit(); val min = b.bit(); val sec = b.bit(); val dur = b.bit(); val pkgReg = b.bit()
            val srExt = b.bit(); val out = b.bit(); val srReg = b.bit()
            val id = refId(b)
            b.skip(8) // request id
            if (b.bit()) error("request type extension")
            val type = b.int(2)
            val inbound = access(b)
            if (out) access(b)
            if (srReg) skipRegional(b)
            if (srExt) b.skipExtensions()
            if (min) b.skip(20); if (sec) b.skip(16); if (dur) b.skip(16)
            if (pkgReg) skipRegional(b)
            if (pkgExt) b.skipExtensions()
            if (i == 0) { inter = id; cancel = type == 3; approach = inbound }
        }
        b.bit()
        val opt = b.int(8) // type, position, name, routeName, transitStatus, transitOccupancy, transitSchedule, regional
        b.bit(); b.skip(32) // VehicleID: either choice is 32 bits
        val role = if (opt and 0x80 != 0) requestorType(b) else null
        var lat: Double? = null; var lon: Double? = null; var heading: Double? = null; var speed: Double? = null
        if (opt and 0x40 != 0) {
            b.bit(); val hasHeading = b.bit(); val hasSpeed = b.bit()
            val (la, lo) = position3d(b)
            lat = la; lon = lo
            if (hasHeading) heading = angle(b.int(15))
            if (hasSpeed) { b.skip(3); speed = velocity(b.int(13)) }
        }
        Request(inter, cancel, approach, role, lat, lon, heading, speed)
    }.getOrNull()

    // ---- SSM ----------------------------------------------------------------------------------------

    fun ssm(p: ByteArray, at: Int): Status? = runCatching {
        val b = Bits(p, at)
        b.bit()
        val ts = b.bit(); val seq = b.bit(); b.bit()
        if (ts) b.skip(20)
        b.skip(16)
        if (seq) b.skip(7)
        b.skip(5) // status list - 1
        b.bit(); b.bit() // SignalStatus extension, regional
        b.skip(7)
        val id = refId(b)
        b.skip(5) // packages - 1
        b.bit()
        val opt = b.int(6) // requester, outboundOn, minute, second, duration, regional
        var role: Int? = null
        if (opt and 0x20 != 0) {
            val rExt = b.bit(); val hasRole = b.bit(); val hasType = b.bit()
            b.bit(); b.skip(32) // VehicleID
            b.skip(8 + 7) // request id, sequence number
            if (hasRole) role = roleEnum(b)
            if (hasType) requestorType(b)?.let { if (role == null) role = it }
            if (rExt) b.skipExtensions()
        }
        access(b)
        if (opt and 0x10 != 0) access(b)
        if (opt and 0x08 != 0) b.skip(20)
        if (opt and 0x04 != 0) b.skip(16)
        if (opt and 0x02 != 0) b.skip(16)
        if (b.bit()) error("status extension")
        Status(id, role, b.int(3))
    }.getOrNull()

    // ---- BSM ----------------------------------------------------------------------------------------

    /**
     * Position, speed and heading from the core data; light bar and siren from the special-vehicle part II. The
     * transmission state's width is read both ways (3 bits, or 4 with an extension bit) and the one whose part II makes
     * sense is kept, so a different edition of the standard doesn't silently misread the alerts.
     */
    fun bsm(p: ByteArray, at: Int, end: Int): Bsm? = bsmWith(p, at, end, 3) ?: bsmWith(p, at, end, 4)

    private fun bsmWith(p: ByteArray, at: Int, end: Int, transmissionBits: Int): Bsm? = runCatching {
        val b = Bits(p, at)
        b.bit()
        val hasPart2 = b.bit(); b.bit()
        b.skip(7 + 32 + 16)
        val lat = latitude(b.long(31)); val lon = longitude(b.long(32))
        b.skip(16 + 32 + transmissionBits)
        val speed = velocity(b.int(13))
        val heading = angle(b.int(15))
        b.skip(8 + 48 + 15 + 22)
        var siren: Int? = null; var lights: Int? = null; var response: Int? = null
        if (hasPart2) repeat(b.int(3) + 1) {
            val id = b.int(6)
            if (id > 2) error("unknown part II")
            val len = b.length()
            val start = b.pos
            if (start + len * 8L > end * 8L) error("part II past the end")
            if (id == 1) {
                b.bit()
                val alerts = b.bit(); b.skip(2)
                if (alerts) {
                    b.bit(); val events = b.bit(); val resp = b.bit()
                    b.skip(5)
                    siren = b.int(2); lights = b.int(3)
                    b.skip(2)
                    response = runCatching {
                        if (events) { val pe = b.bit(); b.skip(5 + 16); if (pe) b.skipExtensions() }
                        if (resp && !b.bit()) b.int(3).takeIf { it <= 6 } else null
                    }.getOrNull()
                }
            }
            b.pos = start + len * 8L
        } else if (transmissionBits == 4) return null // nothing to tell the two widths apart: the 3-bit read stands
        if (b.pos > end * 8L) error("past the end")
        Bsm(lat, lon, speed, heading, siren, lights, response)
    }.getOrNull()

    // ---- shared pieces ------------------------------------------------------------------------------

    private fun skipName(b: Bits) = b.skip(7 * (b.int(6) + 1))

    private fun refId(b: Bits): Int { if (b.bit()) b.skip(16); return b.int(16) }

    private fun access(b: Bits): String {
        if (b.bit()) error("access point extension")
        return when (b.int(2)) { 0 -> "lane ${b.int(8)}"; 1 -> "approach ${b.int(4)}"; 2 -> "lane ${b.int(8)}"; else -> error("access point") }
    }

    private fun roleEnum(b: Bits): Int { if (b.bit()) error("role extension"); return b.int(5).also { if (it > 22) error("role") } }

    /** RequestorType: its role, the rest skipped. */
    private fun requestorType(b: Bits): Int {
        val ext = b.bit()
        val opt = b.int(5) // subrole, request, iso3883, hpmsType, regional
        val role = roleEnum(b)
        if (opt and 0x10 != 0) b.skip(4)
        if (opt and 0x08 != 0) b.skip(4)
        if (opt and 0x04 != 0) b.skip(7)
        if (opt and 0x02 != 0) { if (b.bit()) error("vehicle type extension"); b.skip(4) }
        if (opt and 0x01 != 0) skipRegional(b)
        if (ext) b.skipExtensions()
        return role
    }

    private fun position3d(b: Bits): Pair<Double?, Double?> {
        val ext = b.bit(); val elev = b.bit(); val reg = b.bit()
        val lat = latitude(b.long(31)); val lon = longitude(b.long(32))
        if (elev) b.skip(16)
        if (reg) skipRegional(b)
        if (ext) b.skipExtensions()
        return lat to lon
    }

    private fun skipRegional(b: Bits) = repeat(b.int(2) + 1) { b.skip(8); b.skipLength() }

    private fun latitude(raw: Long): Double? = (raw - 900_000_000L).takeIf { it in -900_000_000L..900_000_000L }?.let { it / 1e7 }
    private fun longitude(raw: Long): Double? = (raw - 1_799_999_999L).takeIf { it in -1_799_999_999L..1_800_000_000L }?.let { it / 1e7 }
    private fun velocity(raw: Int): Double? = raw.takeIf { it < 8191 }?.let { it * 0.02 }
    private fun angle(raw: Int): Double? = raw.takeIf { it < 28800 }?.let { it * 0.0125 }
}
