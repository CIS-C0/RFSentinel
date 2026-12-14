package com.rfsentinel.app.alpr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExcamTest {
    // Synthetic positions (not real places).
    private val text = """
        {"_meta":{"name":"Test cameras","date":"2026-12-01","revision":3,"future":true}}
        {"lat":10.5,"lon":-20.5,"flg":1,"dir":[90],"spd":80,"str":"Main road"}
        {"lat":10.6,"lon":-20.6,"flg":2,"dir":null,"spd":null,"str":null}
        {"lat":10.7,"lon":-20.7,"flg":5,"dir":[90,270],"spd":100}
        {"lat":10.8,"lon":-20.8,"flg":12,"dir":[179,90],"spd":90}
        {"lat":10.9,"lon":-20.9,"flg":8,"spd":90}
        {"lat":11.0,"lon":-21.0,"flg":8192}
        {"lat":11.1,"lon":-21.1,"flg":32}
        {"lat":11.2,"lon":-21.2,"flg":65}
        not json
        {"lat":95,"lon":0,"flg":1}
        {"lat":10.5,"lon":-20.5,"flg":1}

    """.trimIndent()

    @Test
    fun readsCamerasAndSkipsWhatItCantWarnAbout() {
        val db = Excam.read(text.reader().buffered())
        assertEquals("Test cameras", db.name)
        assertEquals("2026-12-01", db.date)
        assertEquals(3, db.revision)
        val c = db.cameras
        assertEquals(6, c.size)
        assertEquals(5, db.skipped) // bus lane, dummy, broken line, bad latitude, duplicate
        val speed = c[0]
        assertEquals(KnownCamera.Kind.SPEED, speed.type)
        assertEquals(80, speed.maxspeed)
        assertEquals(90, speed.direction)
        assertEquals("Main road", speed.operator)
        assertNull(speed.section)
        assertEquals(KnownCamera.Kind.RED_LIGHT, c[1].type)
        assertNull(c[1].maxspeed)
        assertEquals(KnownCamera.Section.START, c[2].section) // speed + section start
        assertEquals(90, c[2].direction) // both ways along one road
        assertEquals(KnownCamera.Section.MIDDLE, c[3].section)
        assertNull(c[3].direction) // two roads: always warn
        assertEquals(KnownCamera.Section.END, c[4].section)
        assertEquals(KnownCamera.Kind.ALPR, c[5].type)
        assertNull(c[5].section)
        assertTrue(c.all { it.osmId.startsWith(Excam.ID_PREFIX) })
    }

    @Test
    fun xzPackedFilesAreUnpacked() {
        val packed = java.io.ByteArrayOutputStream()
        org.tukaani.xz.XZOutputStream(packed, org.tukaani.xz.LZMA2Options()).use { it.write(text.toByteArray()) }
        val db = Excam.read(Excam.reader(packed.toByteArray().inputStream()))
        assertEquals(6, db.cameras.size)
        // Plain text works too.
        assertEquals(6, Excam.read(Excam.reader(text.toByteArray().inputStream())).cameras.size)
    }

    @Test
    fun linksAndWrongFiles() {
        val link = Excam.link("""{"_link":{"dataUrl":"https://example.org/cams.xz","date":"2026-12-02","revision":1}}""")!!
        assertEquals("https://example.org/cams.xz", link.dataUrl)
        assertNull(Excam.link("""{"_link":{"dataUrl":"file:///sdcard/x"}}"""))
        assertTrue(Excam.newer("2026-12-02", 1, "2026-12-01", 9))
        assertTrue(Excam.newer("2026-12-01", 4, "2026-12-01", 3))
        assertTrue(!Excam.newer("2026-12-01", 3, "2026-12-01", 3))
        val msg = runCatching { Excam.read("""{"_link":{"dataUrl":"https://example.org/x"}}""".reader().buffered()) }.exceptionOrNull()?.message
        assertTrue(msg!!.contains("link"))
        assertTrue(runCatching { Excam.read("hello".reader().buffered()) }.isFailure)
        assertTrue(runCatching { Excam.read("".reader().buffered()) }.isFailure)
    }
}
