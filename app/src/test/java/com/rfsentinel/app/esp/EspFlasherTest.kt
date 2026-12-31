package com.rfsentinel.app.esp

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.Inflater

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], application = android.app.Application::class)
class EspFlasherTest {

    /** A chip's ROM loader, as far as the flasher uses it. */
    private class Chip(val id: Int, var loader: Boolean = false, val native: Boolean = false) : SerialPort {
        val flash = ByteArray(16 shl 20) { 0x55 }
        val regs = HashMap<Int, Int>()
        val erased = ArrayList<Int>()
        var flags = 0
        /** What the plain ESP32 takes its crystal for: 41.5 MHz instead of 40. */
        private val crystal = 781L * 15_625 * 136 / 40
        init { if (id == 0) { regs[0x3FF5F06C] = 781 shl 7; regs[0x3FF5A010] = 136 } }
        var speed = 115_200; var chipBaud = 115_200; var worksUpTo = 1_000_000
        var spoil = 0; var fast = 0; var dieAfter = Int.MAX_VALUE
        var device = 1; var closed = false; var restarted = false
        private val out = ByteArrayOutputStream()
        private val lines = ArrayList<Pair<Boolean, Boolean>>()
        private var z: Inflater? = null; private var at = 0; private var seq = 0

        override fun write(text: String) = write(text.toByteArray())
        override fun setBaud(baud: Int) { speed = baud }
        override fun close() { closed = true }
        override fun setLines(dtr: Boolean, rts: Boolean) {
            lines += dtr to rts
            val boot = if (native) listOf(false to true, true to true, true to false, false to false) else listOf(false to true, true to false, false to false)
            if (lines.takeLast(boot.size) == boot) { loader = true; chipBaud = 115_200; speed = 115_200; if (native) device++ }
            else if (loader && lines.takeLast(2) == listOf(false to true, false to false)) { loader = false; restarted = true }
        }
        override fun read(buf: ByteArray, timeoutMs: Int): Int {
            val b = out.toByteArray(); out.reset()
            val n = minOf(b.size, 64, buf.size) // as USB hands it over
            b.copyInto(buf, 0, 0, n); out.write(b, n, b.size - n)
            if (n == 0) Thread.sleep(minOf(timeoutMs, 2).toLong())
            return n
        }
        override fun write(bytes: ByteArray) {
            if (!loader || kotlin.math.abs(speed - chipBaud) > chipBaud / 50 || speed > worksUpTo) return
            if (dieAfter <= 0) throw IOException("unplugged")
            assertTrue(bytes.first() == 0xC0.toByte() && bytes.last() == 0xC0.toByte())
            val p = ByteArrayOutputStream(); var i = 1
            while (i < bytes.size - 1) { if (bytes[i] == 0xDB.toByte()) p.write(if (bytes[++i] == 0xDC.toByte()) 0xC0 else 0xDB) else p.write(bytes[i].toInt()); i++ }
            val b = ByteBuffer.wrap(p.toByteArray()).order(ByteOrder.LITTLE_ENDIAN)
            val op = b.get(1).toInt(); val len = b.getShort(2).toInt() and 0xFFFF
            assertEquals(len, b.capacity() - 8)
            fun w(n: Int) = b.getInt(8 + 4 * n)
            when (op) {
                0x08 -> repeat(8) { answer(op) }
                0x14 -> if (id == 0) answer(op, error = 5) else answer(op, body = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN).putInt(0, flags).putInt(12, id).array())
                0x0A -> answer(op, if (w(0) == 0x40001000 && id == 0) 0x00F01D83 else regs[w(0)] ?: 0)
                0x09 -> { regs[w(0)] = w(1); answer(op) }
                0x0B, 0x0D -> answer(op)
                0x0F -> { answer(op); chipBaud = if (id == 0) (w(0) * 40_000_000L / crystal).toInt() else w(0); fast++ }
                0x10 -> {
                    assertEquals(if (id == 0) 16 else 20, len)
                    at = w(3); seq = 0; z = Inflater(); erased += at
                    flash.fill(-1, at, at + (w(0) + 0xFFF and 0xFFF.inv()))
                    answer(op)
                }
                0x11 -> {
                    dieAfter--
                    val d = b.array().copyOfRange(24, b.capacity())
                    assertEquals(w(0), d.size); assertEquals(seq++, w(1))
                    assertEquals(b.getInt(4), d.fold(0xEF) { a, x -> a xor (x.toInt() and 0xFF) })
                    z!!.setInput(d)
                    val o = ByteArray(4096)
                    while (true) { val n = z!!.inflate(o); if (n <= 0) break; o.copyInto(flash, at, 0, n); at += n }
                    if (spoil > 0 && z!!.finished()) { spoil--; flash[at - 1] = (flash[at - 1] + 1).toByte() }
                    answer(op)
                }
                0x13 -> answer(op, body = md5(flash.copyOfRange(w(0), w(0) + w(1))).toByteArray())
                else -> fail("command $op")
            }
        }
        private fun answer(op: Int, value: Int = 0, error: Int = 0, body: ByteArray = ByteArray(0)) {
            val f = ByteBuffer.allocate(12 + body.size).order(ByteOrder.LITTLE_ENDIAN).put(1).put(op.toByte()).putShort((body.size + 4).toShort()).putInt(value).put(body)
                .put(if (error > 0) 1 else 0).put(error.toByte()).array()
            out.write(0xC0)
            f.forEach { when (it) { 0xC0.toByte() -> { out.write(0xDB); out.write(0xDC) }; 0xDB.toByte() -> { out.write(0xDB); out.write(0xDD) }; else -> out.write(it.toInt()) } }
            out.write(0xC0)
        }
    }

    private class Line(val chip: Chip, val kind: EspFlasher.Kind) : EspFlasher.Line {
        private var device = 0
        override fun open(): EspFlasher.Port { device = chip.device; chip.closed = false; chip.speed = 115_200; return EspFlasher.Port(chip, kind) }
        override fun same() = device == chip.device
    }

    private val percents = ArrayList<Int>()
    private fun flash(c: Chip, parts: List<EspFlasher.Part>, kind: EspFlasher.Kind = if (c.native) EspFlasher.Kind.ESPRESSIF else EspFlasher.Kind.BRIDGE) =
        EspFlasher(Line(c, kind), progress = { percents += it }, pause = {}).flash(parts)

    private fun parts(chip: Int, bootAt: Int): List<EspFlasher.Part> {
        val r = java.util.Random(1)
        val first = ByteArray(0x9000) { -1 }
        first[bootAt] = 0xE9.toByte(); first[bootAt + 3] = 0x3F; first[bootAt + 12] = chip.toByte(); first[bootAt + 13] = 0
        val app = ByteArray(300_001).also(r::nextBytes).also { it.fill(0x11, 1000, 90_000) }
        return listOf(EspFlasher.Part(0, first), EspFlasher.Part(0xE000, app))
    }

    private fun holds(c: Chip, parts: List<EspFlasher.Part>) {
        for (p in parts) assertArrayEquals(p.data, c.flash.copyOfRange(p.offset, p.offset + p.data.size))
        assertTrue("the pairings", c.flash.slice(0x9000 until 0xE000).all { it == 0x55.toByte() })
    }

    @Test fun writesEachChipAndLeavesThePairings() {
        for ((id, boot) in listOf(0 to 0x1000, 9 to 0, 23 to 0x2000)) for (native in listOf(false, true)) {
            if (id == 0 && native) continue // the plain ESP32 has no USB of its own
            val c = Chip(id, native = native); val p = parts(id, boot)
            percents.clear()
            flash(c, p)
            holds(c, p)
            assertTrue(c.closed && c.restarted)
            assertEquals("at full speed, first try", if (native) 0 else 1, c.fast)
            assertTrue(native || c.chipBaud > 400_000)
            assertEquals(100, percents.last()); assertEquals(percents.sorted(), percents)
            assertEquals("its watchdogs", if (native) 1 else 0, c.regs.keys.count { it == 0x600080B4 || it == 0x600B1C1C })
        }
    }

    @Test fun nothingIsWrittenOnTheWrongOrALockedBoard() {
        fun refused(c: Chip, p: List<EspFlasher.Part>) {
            assertThrows(EspFlasher.Refused::class.java) { flash(c, p) }
            assertTrue(c.erased.isEmpty() && c.closed)
        }
        refused(Chip(9), parts(23, 0x2000)); refused(Chip(23), parts(9, 0)); refused(Chip(0), parts(9, 0)); refused(Chip(9), parts(0, 0x1000))
        refused(Chip(13), parts(9, 0)) // an ESP32-C6
        for (f in listOf(1, 4)) refused(Chip(9).apply { flags = f }, parts(9, 0))
    }

    @Test fun aSpoiledBlockIsWrittenAgain() {
        val c = Chip(9).apply { spoil = 2 }; val p = parts(9, 0)
        flash(c, p)
        holds(c, p)
        assertThrows(IOException::class.java) { flash(Chip(9).apply { spoil = 1000 }, p) }
    }

    @Test fun aCableTooSlowForTheFastSpeedStillWorks() {
        val c = Chip(9).apply { worksUpTo = 115_200 }; val p = parts(9, 0)
        flash(c, p)
        holds(c, p)
    }

    @Test fun aSecondTryPicksUpWhereTheFirstStopped() {
        val c = Chip(9, loader = true).apply { dieAfter = 200 }; val p = parts(9, 0)
        assertThrows(IOException::class.java) { flash(c, p) }
        c.dieAfter = Int.MAX_VALUE; c.erased.clear()
        flash(c, p)
        holds(c, p)
        assertFalse(c.erased.contains(0) || c.erased.contains(0xE000))
        c.erased.clear()
        flash(c, p)
        assertTrue(c.erased.isEmpty())
    }

    @Test fun aSilentBoardIsSaidSo() {
        val c = Chip(9).apply { dieAfter = 0 }
        assertTrue(assertThrows(IOException::class.java) { flash(c, parts(9, 0)) }.message!!.contains("update mode"))
        assertTrue(c.closed)
    }

    private val site = File("../docs/firmware")
    private fun local(name: String) = File(site, name).readBytes()

    @Test fun everyImageOnTheSiteGoesOnItsOwnChip() {
        val boards = BoardFirmware.boards(::local)
        assertEquals(9, boards.size)
        for (b in boards) {
            val c = Chip(when (b.env) { "tbeam" -> 0; "esp32c5" -> 23; else -> 9 }); val p = BoardFirmware.parts(b, ::local)
            flash(c, p)
            holds(c, p)
        }
    }

    @Test fun aDamagedListIsRefused() {
        for (s in listOf("", "{}", "[{}]")) assertThrows(IOException::class.java) { BoardFirmware.boards { s.toByteArray() } }
        val b = BoardFirmware.Board("x", "x", "1", "m.json")
        for (s in listOf("{}", """{"builds":[{"parts":[]}]}""", """{"builds":[{"parts":[{"path":"a.bin","offset":5}]}]}"""))
            assertThrows(IOException::class.java) { BoardFirmware.parts(b) { if (it == "m.json") s.toByteArray() else ByteArray(9) } }
    }

    /** Against the real ROM, in Espressif's QEMU held in download mode: RFS_QEMU=port:env, run by hand (firmware/README.md). */
    @Test fun aRealRomTakesIt() {
        val (port, env) = System.getenv("RFS_QEMU").orEmpty().split(':').also { assumeTrue(it.size == 2) }
        val board = BoardFirmware.boards(::local).first { it.env == env }
        val line = object : EspFlasher.Line {
            override fun same() = true
            override fun open(): EspFlasher.Port {
                val s = Socket("localhost", port.toInt())
                return EspFlasher.Port(object : SerialPort {
                    override fun write(text: String) = write(text.toByteArray())
                    override fun write(bytes: ByteArray) { s.getOutputStream().write(bytes); s.getOutputStream().flush() }
                    override fun read(buf: ByteArray, timeoutMs: Int): Int { s.soTimeout = timeoutMs; return try { s.getInputStream().read(buf) } catch (e: java.net.SocketTimeoutException) { 0 } }
                    override fun close() = s.close()
                }, EspFlasher.Kind.BRIDGE)
            }
        }
        val from = System.currentTimeMillis()
        EspFlasher(line, log = ::println).flash(BoardFirmware.parts(board, ::local))
        println("QEMU $env: ${(System.currentTimeMillis() - from) / 1000} s")
    }

    private companion object {
        fun md5(b: ByteArray) = MessageDigest.getInstance("MD5").digest(b).joinToString("") { "%02x".format(it) }
    }
}
