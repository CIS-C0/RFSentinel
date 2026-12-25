package com.rfsentinel.app.nav

import android.location.Location
import com.rfsentinel.app.alpr.KnownCamera
import com.rfsentinel.app.alpr.KnownCameras
import com.rfsentinel.app.online.WazePolice
import com.rfsentinel.app.service.DeviceRegistry
import com.rfsentinel.app.util.Units
import kotlin.math.sin

/**
 * The limit of your road, for a speed camera that has none of its own. Only from what [SpeedLimits] has already
 * fetched (never asks), and only for a camera on the road you are on: a missing limit is better than a wrong one.
 */
object RoadLimit {
    /** How far a camera may stand beside the road. */
    private const val BESIDE_M = 20.0

    /** Off a route the road ahead is only your heading, so not far. */
    private const val STRAIGHT_M = 500.0
    private const val ON_ROUTE_AHEAD_M = 1_500.0

    /** The limit (km/h) at ([lat], [lon]) when that spot is just ahead of [me] on the same road; else null. */
    fun at(lat: Double, lon: Double, me: Location?): Int? {
        if (me == null) return null
        if (Navigator.active) {
            val r = Navigator.route ?: return null
            val s = Navigator.state ?: return null
            if (s.offM > BESIDE_M * 2) return null
            val along = alongAhead(r, s.alongM, lat, lon) ?: return null
            return Navigator.knownLimitKmh(along)
        }
        if (!me.hasBearing() || !me.hasSpeed() || me.speed < 2f) return null
        val bearing = me.bearing.toDouble()
        if (!straightAhead(me.latitude, me.longitude, bearing, lat, lon)) return null
        return SpeedLimits.Live.now(me.latitude, me.longitude, bearing = bearing)
    }

    /** Where ([lat], [lon]) lies along [route], when it is beside the route and ahead of [myAlongM]. */
    fun alongAhead(route: Route, myAlongM: Double, lat: Double, lon: Double): Double? {
        val (along, off) = RouteProgress.project(route, lat, lon)
        return along.takeIf { off <= BESIDE_M && along - myAlongM in -30.0..ON_ROUTE_AHEAD_M }
    }

    fun straightAhead(meLat: Double, meLon: Double, bearing: Double, lat: Double, lon: Double): Boolean {
        val d = DeviceRegistry.metersBetween(meLat, meLon, lat, lon)
        val turn = RouteProgress.angleDiff(KnownCameras.bearingTo(meLat, meLon, lat, lon), bearing)
        return d <= STRAIGHT_M && turn < 90 && d * sin(Math.toRadians(turn)) <= BESIDE_M
    }

    /** [cam] with the road's limit when it is a speed camera that has none. */
    fun fill(cam: KnownCamera, me: Location?): KnownCamera {
        if (cam.type != KnownCamera.Kind.SPEED || cam.maxspeed != null) return cam
        return at(cam.lat, cam.lon, me)?.let { cam.copy(maxspeed = it) } ?: cam
    }

    /** The road's limit for a Waze mobile speed camera report; null for every other report. */
    fun waze(r: WazePolice.Report, me: Location?): Int? =
        if (r.subtype?.trim()?.uppercase() == "POLICE_WITH_MOBILE_CAMERA") at(r.lat, r.lon, me) else null

    /** "(mobile speed camera)" becomes "(mobile speed camera, 50 km/h)". */
    fun labelled(label: String, kmh: Int?): String =
        if (kmh == null) label else label.removeSuffix(")") + ", ${Units.limit(kmh)})"

    fun said(spoken: String, kmh: Int?): String =
        if (kmh == null) spoken else "$spoken, speed limit ${Units.limitNumber(kmh)}"
}
