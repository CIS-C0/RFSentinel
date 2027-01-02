package com.rfsentinel.app.esp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * J2735 bodies built field by field from the 2016 ASN.1 (UPER) and wrapped as the board delivers them. Not captures:
 * real recordings are the next check (a different edition of the standard may lay fields out differently).
 */
class J2735Test {

    private class W {
        private val bits = StringBuilder()
        fun b(v: Boolean) = apply { bits.append(if (v) '1' else '0') }
        fun n(v: Long, width: Int) = apply { for (i in width - 1 downTo 0) bits.append(if ((v shr i) and 1L == 1L) '1' else '0') }
        fun n(v: Int, width: Int) = n(v.toLong(), width)
        fun bytes(): ByteArray {
            while (bits.length % 8 != 0) bits.append('0')
            return ByteArray(bits.length / 8) { i -> bits.substring(i * 8, i * 8 + 8).toInt(2).toByte() }
        }
    }

    private fun lat(d: Double) = Math.round(d * 1e7) + 900_000_000L
    private fun lon(d: Double) = Math.round(d * 1e7) + 1_799_999_999L

    /** 802.11 + LLC/SNAP (WSMP) + WSMP header + MessageFrame (id, length) + [body]. */
    private fun wsm(id: Int, body: ByteArray): ByteArray {
        val len = if (body.size < 128) byteArrayOf(body.size.toByte()) else byteArrayOf((0x80 or (body.size shr 8)).toByte(), body.size.toByte())
        return ByteArray(24) + byteArrayOf(0xAA.toByte(), 0xAA.toByte(), 3, 0, 0, 0, 0x88.toByte(), 0xDC.toByte()) +
            byteArrayOf(3, 0, 0x20, 12) + byteArrayOf(0, id.toByte()) + len + body
    }

    private fun spat(status: Int, intersection: Int = 1234) = W()
        .b(false).b(false).b(false).b(false) // ext, timeStamp, name, regional
        .n(0, 5) // one intersection
        .b(false).n(0, 6) // IntersectionState ext, no optionals
        .b(false).n(intersection, 16) // id without region
        .n(5, 7) // revision
        .n(status, 16)
        .n(0, 32).bytes() // the movement list, not read

    @Test fun preemptedLight() {
        val m = V2x.decode(wsm(J2735.SPAT, spat(0x1000)))!!
        assertEquals(V2x.Kind.SPAT, m.kind)
        assertTrue(m.preempt); assertEquals(1234, m.intersection)
        val h = V2x.hit(m)!!
        assertEquals("Traffic light preempted", h.label); assertEquals(90, h.confidence)
        assertEquals("V2X traffic light 1234", V2x.name(m))
    }

    @Test fun priorityForABusIsListedQuietly() {
        val h = V2x.hit(V2x.decode(wsm(J2735.SPAT, spat(0x0800)))!!)!!
        assertEquals("Traffic light giving priority", h.label)
        assertTrue(h.confidence < 50)
    }

    @Test fun anOrdinaryLightIsNotListed() {
        assertNull(V2x.hit(V2x.decode(wsm(J2735.SPAT, spat(0x0200)))!!))
    }

    private fun srm(role: Int, type: Int = 1, position: Boolean = true) = W()
        .b(false).b(false).b(false).b(true).b(false) // ext, timeStamp, sequenceNumber, requests, regional
        .n(12_000, 16) // second
        .n(0, 5) // one request
        .b(false).n(0, 4) // package ext, no minute/second/duration/regional
        .b(false).b(false).b(false) // SignalRequest ext, outBoundLane, regional
        .b(false).n(4321, 16) // intersection
        .n(7, 8) // request id
        .b(false).n(type, 2)
        .b(false).n(1, 2).n(3, 4) // inbound: approach 3
        .b(false).n(if (position) 0xC0 else 0x80, 8) // RequestorDescription: type (+ position)
        .b(true).n(0x12345678L, 32) // stationID
        .b(false).n(0, 5).b(false).n(role, 5) // RequestorType: role
        .apply {
            if (position) {
                b(false).b(true).b(true) // position vector: heading, speed
                b(false).b(false).b(false).n(lat(12.5), 31).n(lon(-23.5), 32)
                n(7200, 15) // 90°
                n(2, 3).n(1000, 13) // forward gears, 20 m/s
            }
        }.bytes()

    @Test fun policeCarAskingForGreenWithItsPositionAndHeading() {
        val m = V2x.decode(wsm(J2735.SRM, srm(12)))!!
        assertEquals(12, m.usRole); assertEquals(4321, m.intersection); assertEquals("approach 3", m.approach)
        assertEquals(12.5, m.lat!!, 1e-6); assertEquals(-23.5, m.lon!!, 1e-6)
        assertEquals(90.0, m.headingDeg!!, 0.01); assertEquals(20.0, m.speedMps!!, 0.01)
        val h = V2x.hit(m)!!
        assertEquals("Police car asking a light for green", h.label); assertEquals(97, h.confidence)
        assertTrue(h.evidence, h.evidence.contains("heading 90° E"))
        assertEquals("V2X police car", V2x.name(m))
    }

    @Test fun busRequestIsQuietAndACancellationToo() {
        assertTrue(V2x.hit(V2x.decode(wsm(J2735.SRM, srm(16, position = false)))!!)!!.confidence < 50)
        val done = V2x.hit(V2x.decode(wsm(J2735.SRM, srm(13, type = 3)))!!)!!
        assertEquals("Fire truck done with its green light", done.label); assertTrue(done.confidence < 50)
    }

    private fun ssm(status: Int, role: Int?) = W()
        .b(false).b(false).b(false).b(false) // ext, timeStamp, sequenceNumber, regional
        .n(500, 16)
        .n(0, 5) // one status
        .b(false).b(false).n(3, 7) // SignalStatus ext, regional, sequence number
        .b(false).n(4321, 16)
        .n(0, 5) // one package
        .b(false).n(if (role != null) 0x20 else 0, 6)
        .apply { if (role != null) b(false).b(true).b(false).b(false).n(99L, 32).n(7, 8).n(1, 7).b(false).n(role, 5) }
        .b(false).n(1, 2).n(3, 4) // inbound approach 3
        .b(false).n(status, 3).bytes()

    @Test fun lightGrantingAnAmbulance() {
        val m = V2x.decode(wsm(J2735.SSM, ssm(4, 14)))!!
        assertEquals(14, m.usRole); assertEquals(4, m.response)
        val h = V2x.hit(m)!!
        assertEquals("Traffic light giving priority to an ambulance", h.label)
        assertEquals(90, h.confidence)
        // It doesn't say who got the green: most often a bus.
        assertEquals(55, V2x.hit(V2x.decode(wsm(J2735.SSM, ssm(4, null)))!!)!!.confidence)
    }

    private fun bsm(siren: Int?, lights: Int?, response: Int? = null, transmissionBits: Int = 3) = W()
        .b(false).b(siren != null).b(false) // ext, partII, regional
        .n(1, 7).n(0xCAFEL, 32).n(100, 16)
        .n(lat(12.5), 31).n(lon(-23.5), 32)
        .n(0, 16).n(0, 32).n(2, transmissionBits)
        .n(1500, 13).n(14400, 15) // 30 m/s, 180°
        .n(0, 8 + 48 + 15 + 22)
        .apply {
            if (siren != null) {
                val ext = W().b(false).b(true).b(false).b(false) // SpecialVehicleExtensions: vehicleAlerts
                    .b(false).b(false).b(response != null) // EmergencyDetails ext, events, responseType
                    .n(1, 5).n(siren, 2).n(lights!!, 3).n(1, 2)
                    .apply { if (response != null) b(false).n(response, 3) }.bytes()
                n(0, 3) // one part II
                n(1, 6) // specialVehicleExt
                b(false).n(ext.size, 7)
                ext.forEach { n(it.toInt() and 0xff, 8) }
            }
        }.bytes()

    @Test fun emergencyVehicleWithLightsAndSirenAtItsPosition() {
        val m = V2x.decode(wsm(J2735.BSM, bsm(2, 2)))!!
        assertEquals(12.5, m.lat!!, 1e-6)
        assertEquals("Emergency vehicle - lights and siren on", V2x.hit(m)!!.label)
    }

    @Test fun theOtherTransmissionWidthToo() {
        val m = V2x.decode(wsm(J2735.BSM, bsm(1, 2, transmissionBits = 4)))!!
        assertEquals(true, m.lightBar); assertEquals(false, m.siren)
        assertEquals("Emergency vehicle - lights on", V2x.hit(m)!!.label)
    }

    @Test fun patrolCarWithLightsOffAlertsAndPursuitIsNamed() {
        val off = V2x.hit(V2x.decode(wsm(J2735.BSM, bsm(1, 1)))!!)!!
        assertEquals("Emergency vehicle", off.label); assertTrue(off.confidence >= 50)
        assertEquals("Police pursuit - lights and siren on", V2x.hit(V2x.decode(wsm(J2735.BSM, bsm(2, 2, response = 3)))!!)!!.label)
    }

    @Test fun towTruckIsQuietAndOrdinaryCarsAreNotListed() {
        assertTrue(V2x.hit(V2x.decode(wsm(J2735.BSM, bsm(1, 3)))!!)!!.confidence < 50)
        val car = V2x.decode(wsm(J2735.BSM, bsm(null, null)))!!
        assertEquals(V2x.Kind.BSM, car.kind); assertNull(V2x.hit(car)); assertNotNull(car.lat)
    }

    @Test fun emergencyVehicleAlertById() {
        val m = V2x.decode(wsm(J2735.EVA, ByteArray(10)))!!
        assertEquals("Emergency vehicle alert", V2x.hit(m)!!.label)
        assertFalse(V2x.isVehicle(V2x.decode(wsm(J2735.SPAT, spat(0)))!!))
    }

    @Test fun longFramesUseATwoByteLength() {
        val body = spat(0x1000) + ByteArray(200)
        assertTrue(V2x.decode(wsm(J2735.SPAT, body))!!.preempt)
    }

    @Test fun garbageNeverThrows() {
        val r = java.util.Random(7)
        for (id in listOf(J2735.SPAT, J2735.SRM, J2735.SSM, J2735.BSM, J2735.EVA)) repeat(300) {
            V2x.decode(wsm(id, ByteArray(4 + r.nextInt(100)).also { r.nextBytes(it) }))?.let { V2x.hit(it) }
        }
    }
}
