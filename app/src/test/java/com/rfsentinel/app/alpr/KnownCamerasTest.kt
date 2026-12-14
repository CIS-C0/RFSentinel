package com.rfsentinel.app.alpr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KnownCamerasTest {

    // Synthetic positions (not real places).
    private val sample = """
        {"elements":[
          {"type":"node","id":101,"lat":10.5000,"lon":-20.5000,
           "tags":{"surveillance:type":"ALPR","manufacturer":"Flock Safety","operator":"Example PD","direction":"135"}},
          {"type":"way","id":202,"center":{"lat":10.5020,"lon":-20.5000},
           "tags":{"surveillance:type":"ALPR","brand":"Motorola","camera:direction":"SE"}},
          {"type":"node","id":303,"tags":{"surveillance:type":"ALPR"}}
        ]}
    """.trimIndent()

    @Test
    fun parsesNodesAndWayCentres() {
        val cams = KnownCameras.parse(sample)
        assertEquals(2, cams.size) // the element without a position is skipped
        val flock = cams.first { it.osmId == "node/101" }
        assertEquals("Flock Safety (ALPR)", flock.label)
        assertEquals("Example PD", flock.operator)
        assertEquals(135, flock.direction)
        val way = cams.first { it.osmId == "way/202" }
        assertEquals(10.5020, way.lat, 1e-9)
        assertEquals(135, way.direction) // "SE"
    }

    @Test
    fun directionsAndQuery() {
        assertEquals(90, KnownCameras.parseDirection("90;270"))
        assertEquals(350, KnownCameras.parseDirection("-10"))
        assertEquals(0, KnownCameras.parseDirection("n"))
        assertNull(KnownCameras.parseDirection("forward"))
        val q = KnownCameras.query(1.0, 2.0, 3.0, 4.0)
        assertTrue(q.contains("\"surveillance:type\"=\"ALPR\"") && q.contains("(1.0,2.0,3.0,4.0)"))
    }

    @Test
    fun warnRadiusScalesWithSpeed() {
        assertEquals(150.0, KnownCameras.warnRadius(null), 0.0)
        assertEquals(150.0, KnownCameras.warnRadius(3f), 0.0)    // walking
        assertEquals(400.0, KnownCameras.warnRadius(20f), 0.0)   // 72 km/h
        assertEquals(600.0, KnownCameras.warnRadius(40f), 0.0)   // capped
    }

    // Synthetic: a speed camera mapped twice (node + enforcement relation), a red-light
    // relation, an mph camera elsewhere, and an unrelated element.
    private val enforcement = """
        {"elements":[
          {"type":"node","id":1,"lat":10.5000,"lon":-20.5000,"tags":{"highway":"speed_camera"}},
          {"type":"relation","id":2,"center":{"lat":10.5009,"lon":-20.5000},
           "tags":{"type":"enforcement","enforcement":"maxspeed","maxspeed":"50"}},
          {"type":"relation","id":3,"center":{"lat":10.5000,"lon":-20.5000},
           "tags":{"type":"enforcement","enforcement":"traffic_signals"}},
          {"type":"node","id":4,"lat":11.0,"lon":-21.0,"tags":{"highway":"speed_camera","maxspeed":"30 mph"}},
          {"type":"node","id":5,"lat":11.5,"lon":-21.5,"tags":{"highway":"traffic_signals"}}
        ]}
    """.trimIndent()

    @Test
    fun speedAndRedLightCameras() {
        val cams = KnownCameras.parse(enforcement)
        assertEquals(3, cams.size) // duplicate speed camera merged, traffic light ignored
        val speed = cams.first { it.type == KnownCamera.Kind.SPEED && it.lat < 10.6 }
        assertEquals(50, speed.maxspeed) // kept the copy that has the limit (relation ~100 m away)
        assertEquals(10.5000, speed.lat, 1e-9) // ...at the camera node's exact position
        assertEquals("Speed camera (50 km/h)", speed.label)
        assertEquals("Speed camera ahead, 50", speed.spoken)
        assertEquals(48, cams.first { it.osmId == "node/4" }.maxspeed) // 30 mph
        assertEquals("Red-light camera", cams.first { it.type == KnownCamera.Kind.RED_LIGHT }.label)
        val q = KnownCameras.query(1.0, 2.0, 3.0, 4.0)
        assertTrue(q.contains("\"highway\"=\"speed_camera\"") && q.contains("relation[\"type\"=\"enforcement\"]"))
        assertTrue(q.startsWith("[out:json][timeout:25]")) // short timeout: busy servers refuse long ones first
    }

    @Test
    fun dedupeStaysFastWithThousandsOfPlateReaders() {
        // Synthetic grid: 6000 plate readers and 600 speed cameras (a dense metro area).
        val cams = (0 until 6000).map { KnownCamera("node/$it", 10.0 + (it % 80) * 0.01, -21.0 + (it / 80) * 0.01, null, null, null, KnownCamera.Kind.ALPR) } +
            (0 until 600).map { KnownCamera("node/s$it", 10.0 + (it % 30) * 0.03, -21.0 + (it / 30) * 0.03, null, null, null, KnownCamera.Kind.SPEED, 50) }
        val t = System.nanoTime()
        val out = KnownCameras.dedupe(cams)
        val ms = (System.nanoTime() - t) / 1_000_000
        assertEquals(6600, out.size) // nothing here is a duplicate
        assertTrue("dedupe took $ms ms", ms < 1500)
    }

    @Test
    fun oldCacheEntriesArePlateReaders() {
        val old = com.google.gson.Gson().fromJson(
            """{"osmId":"node/9","lat":1.0,"lon":2.0}""", KnownCamera::class.java
        )
        assertEquals(KnownCamera.Kind.ALPR, old.type)
    }

    @Test
    fun speedCamerasWarnEarlier() {
        assertEquals(300.0, KnownCameras.warnRadius(null, KnownCamera.Kind.SPEED), 0.0)
        assertEquals(840.0, KnownCameras.warnRadius(28f, KnownCamera.Kind.SPEED), 0.01) // ~100 km/h
        assertEquals(900.0, KnownCameras.warnRadius(40f, KnownCamera.Kind.RED_LIGHT), 0.0)
    }

    @Test
    fun nearFindsCamerasInRadiusNearestFirst() {
        val cams = KnownCameras.parse(sample)
        val found = KnownCameras.near(cams, 10.5010, -20.5000, 150.0) // ~111 m from each
        assertEquals(2, found.size)
        assertTrue(found[0].second <= found[1].second)
        assertTrue(KnownCameras.near(cams, 10.6, -20.5, 150.0).isEmpty())
    }

    @Test
    fun aCameraFacingAcrossYourWayWatchesAnotherRoad() {
        fun cam(dir: Int?) = KnownCamera("n1", 10.5, -20.5, null, null, dir)
        // Driving north (0°): facing you (180°), away (0° / 350°) or slightly off all watch your road.
        for (d in listOf(180, 0, 350, 30, 200)) assertTrue("$d", KnownCameras.watchesYourWay(cam(d), 0.0))
        // Facing east or west: a cross street.
        for (d in listOf(90, 270, 110, 245)) assertFalse("$d", KnownCameras.watchesYourWay(cam(d), 0.0))
        assertTrue(KnownCameras.watchesYourWay(cam(null), 0.0))
        assertTrue(KnownCameras.watchesYourWay(cam(90), null))
    }

    @Test
    fun aDirectionYouSetCountsLikeAMappedOne() {
        val cam = KnownCamera("n2", 10.5, -20.5, null, null, null)
        assertFalse(KnownCameras.watchesYourWay(cam, 0.0, direction = 90))
        assertEquals(mapOf("node/1" to 90, "way/2" to 315), CameraDirections.parse(setOf("node/1=90", "way/2=315", "bad", "node/3=400")))
    }

    @Test
    fun overpassAnswerCutShortByATimeoutIsRejected() {
        val ok = """{"version":0.6,"elements":[{"type":"node","id":1,"lat":1.0,"lon":2.0}]}"""
        val cut = """{"version":0.6,"elements":[],"remark":"runtime error: Query timed out in \"query\" at line 3 after 26 seconds."}"""
        assertFalse(AlprStore.isCutShort(ok))
        assertTrue(AlprStore.isCutShort(cut))
        // A camera's own tags mentioning a remark are not an error.
        assertFalse(AlprStore.isCutShort("""{"elements":[{"tags":{"note":"remark"}}]}"""))
    }

    // Two average-speed sections one after the other (1 -> 2 -> 3), and the opposite carriageway's
    // section (4 -> 5) whose start sits 20 m from section 1's end. Synthetic positions.
    private val sections = """
        {"elements":[
          {"type":"relation","id":10,"center":{"lat":10.505,"lon":-20.5},
           "tags":{"type":"enforcement","enforcement":"average_speed","maxspeed":"100","operator":"Example Agency"},
           "members":[{"type":"node","ref":1,"role":"from"},{"type":"node","ref":9,"role":"device"},
                      {"type":"way","ref":77,"role":"section"},{"type":"node","ref":2,"role":"to"}]},
          {"type":"relation","id":11,"center":{"lat":10.515,"lon":-20.5},
           "tags":{"type":"enforcement","enforcement":"average_speed","maxspeed":"80"},
           "members":[{"type":"node","ref":2,"role":"from"},{"type":"node","ref":3,"role":"to"}]},
          {"type":"relation","id":12,"center":{"lat":10.505,"lon":-20.4998},
           "tags":{"type":"enforcement","enforcement":"average_speed","maxspeed":"100"},
           "members":[{"type":"node","ref":4,"role":"from"},{"type":"node","ref":5,"role":"to"}]},
          {"type":"relation","id":13,"center":{"lat":12.0,"lon":-22.0},
           "tags":{"type":"enforcement","enforcement":"average_speed","maxspeed":"60"},
           "members":[{"type":"node","ref":6,"role":"from"},{"type":"node","ref":7,"role":"to"}]},
          {"type":"node","id":1,"lat":10.5,"lon":-20.5},
          {"type":"node","id":9,"lat":10.5001,"lon":-20.5,"tags":{"highway":"speed_camera"}},
          {"type":"node","id":2,"lat":10.51,"lon":-20.5,"tags":{"ref":"A1"}},
          {"type":"node","id":3,"lat":10.52,"lon":-20.5},
          {"type":"node","id":4,"lat":10.5102,"lon":-20.5},
          {"type":"node","id":5,"lat":10.5,"lon":-20.4998}
        ]}
    """.trimIndent()

    @Test
    fun averageSpeedSectionsStartAndEndWhereTheyAreMapped() {
        val cams = KnownCameras.parse(sections).associateBy { it.osmId }
        val start = cams.getValue("node/1")
        assertEquals(KnownCamera.Section.START, start.section)
        assertEquals(100, start.maxspeed)
        assertEquals("Example Agency", start.operator)
        assertEquals("Average speed section (100 km/h)", start.label)
        assertEquals("Average speed section ahead, 100", start.spoken)
        // Node 2 ends section 10 and starts section 11.
        assertEquals(KnownCamera.Section.MIDDLE, cams.getValue("node/2").section)
        assertEquals(KnownCamera.Section.END, cams.getValue("node/3").section)
        assertEquals("Average speed section ends, 80", cams.getValue("node/3").spoken)
        // The other carriageway's start, 20 m from node 2, stays.
        assertEquals(KnownCamera.Section.START, cams.getValue("node/4").section)
        assertEquals(KnownCamera.Section.END, cams.getValue("node/5").section)
        // The spot camera 11 m from the start merges into it; resolved relations leave no camera mid-road.
        assertNull(cams["node/9"])
        assertNull(cams["relation/10"])
        assertNull(cams["relation/11"])
        // A section whose ends didn't come back still warns at its centre, as before.
        assertEquals(null, cams.getValue("relation/13").section)
        assertEquals(60, cams.getValue("relation/13").maxspeed)
        val q = KnownCameras.query(1.0, 2.0, 3.0, 4.0)
        assertTrue(q.contains("node(r.e:\"from\");node(r.e:\"to\");") && q.endsWith("out center body;"))
    }
}

