package com.rfsentinel.app.esp

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.Deflater

/**
 * Writes firmware to an ESP32, ESP32-S3 or ESP32-C5 through the loader in the chip's own ROM, as esptool does with --no-stub
 * (protocol: docs.espressif.com/projects/esptool, "Serial Protocol"; reset sequences and registers from esptool 4.11).
 * That loader can't be erased: a board cut off halfway is written again the same way.
 */
class EspFlasher(
    private val line: Line,
    private val log: (String) -> Unit = {},
    private val progress: (Int) -> Unit = {},
    private val pause: (Long) -> Unit = { Thread.sleep(it) }
) {
    /** The cable: a native USB board comes back as a new USB device when it restarts, so it is opened again each time. */
    interface Line {
        /** The board's port at 115200 baud, waiting for the board to show up; throws when it doesn't. */
        fun open(): Port
        /** The board [open] gave is still plugged in as the same USB device. */
        fun same(): Boolean
    }

    class Port(val io: SerialPort, val kind: Kind)
    /** BRIDGE: a USB-serial chip. ESPRESSIF: the ESP32's own USB. OTHER_USB: a native port under another maker's id. */
    enum class Kind { BRIDGE, ESPRESSIF, OTHER_USB }

    class Part(val offset: Int, val data: ByteArray)

    /** Trying again at once won't help: the wrong board, a locked one, or something the user has to do first. */
    open class Refused(message: String) : IOException(message)

    enum class Chip(val title: String, val id: Int, val bootAt: Int) {
        ESP32("ESP32", 0, 0x1000), S3("ESP32-S3", 9, 0), C5("ESP32-C5", 23, 0x2000)
    }

    /** Writes [parts] and restarts the board. What the board already holds is skipped, so a second try picks up where the first stopped. */
    fun flash(parts: List<Part>) {
        try {
            attempt(parts, fast = true)
        } catch (e: Refused) {
            throw e
        } catch (e: IOException) {
            log("Flash: ${e.message}; again, slower")
            attempt(parts, fast = false)
        }
    }

    private fun attempt(parts: List<Part>, fast: Boolean) {
        val port = connect()
        try {
            val rom = Rom(port.io)
            val chip = chip(rom)
            log("Flash: ${chip.title} answers, ${port.kind}")
            val flashSize = check(parts, chip)
            if (port.kind != Kind.BRIDGE) keepAwake(rom, chip)
            if (fast && port.kind == Kind.BRIDGE) speedUp(rom, chip, port.io)
            rom.command(SPI_ATTACH, words(0, 0))
            rom.command(SPI_SET_PARAMS, words(0, flashSize, 0x10000, 0x1000, 0x100, 0xFFFF))
            write(rom, chip, parts)
            restart(rom, chip, port)
        } finally {
            port.io.close()
        }
    }

    // ---- into the loader

    private fun connect(): Port {
        var port = line.open()
        try {
            if (sync(port.io, 2)) return port // already there: BOOT was held
            for (reset in resets(port.kind)) {
                runCatching { reset(port.io) } // the board may leave the USB port halfway through
                pause(100)
                if (!line.same()) { port.io.close(); port = line.open() }
                if (sync(port.io, 5)) return port
                if (!line.same()) { port.io.close(); port = line.open(); if (sync(port.io, 5)) return port }
            }
        } catch (e: Throwable) {
            port.io.close()
            throw e
        }
        port.io.close()
        throw IOException("the board doesn't enter its update mode")
    }

    private fun lines(p: SerialPort, vararg steps: Triple<Boolean, Boolean, Long>) = steps.forEach { (dtr, rts, ms) -> p.setLines(dtr, rts); if (ms > 0) pause(ms) }

    /** DTR and RTS sequences that restart the chip into its loader, in the order to try them. */
    private fun resets(kind: Kind): List<(SerialPort) -> Unit> {
        // RTS holds the chip in reset, DTR pulls its BOOT pin low.
        fun bridge(boot: Long): (SerialPort) -> Unit = { p ->
            lines(p, Triple(false, false, 0), Triple(true, true, 0), Triple(false, true, 100), Triple(true, false, boot), Triple(false, false, 0))
        }
        // The chip's USB-Serial/JTAG port.
        val jtag: (SerialPort) -> Unit = { p ->
            lines(p, Triple(false, false, 100), Triple(true, false, 100), Triple(true, true, 0), Triple(false, true, 100), Triple(false, false, 0))
        }
        // A program that drives USB itself (Arduino's USBCDC) watches for these four steps.
        val arduino: (SerialPort) -> Unit = { p ->
            lines(p, Triple(false, false, 50), Triple(false, true, 50), Triple(true, true, 50), Triple(true, false, 50), Triple(false, false, 400))
        }
        // The other sign Arduino programs know. Not for other makers' boards: it also sends an nRF52 into its own update mode.
        val touch: (SerialPort) -> Unit = { p -> p.setBaud(1200); pause(500) }
        return when (kind) {
            Kind.BRIDGE -> listOf(bridge(50), bridge(550), bridge(50), bridge(550))
            Kind.ESPRESSIF -> listOf(jtag, arduino, touch, jtag)
            Kind.OTHER_USB -> listOf(arduino, jtag)
        }
    }

    private fun sync(p: SerialPort, tries: Int): Boolean {
        val rom = Rom(p)
        repeat(tries) {
            rom.drain(20)
            if (runCatching { rom.command(SYNC, byteArrayOf(7, 7, 0x12, 0x20) + ByteArray(32) { 0x55 }, timeoutMs = 200) }.isSuccess) {
                rom.drain(100) // it answers eight times
                return true
            }
            pause(50)
        }
        return false
    }

    // ---- which chip

    private fun chip(rom: Rom): Chip {
        val info = try {
            rom.command(SECURITY_INFO, ByteArray(0), answer = 20).body
        } catch (e: IOException) {
            rom.drain(200)
            if (rom.read(MAGIC_REG) != ESP32_MAGIC) throw Refused("this chip isn't an ESP32, ESP32-S3 or ESP32-C5")
            return Chip.ESP32
        }
        val b = ByteBuffer.wrap(info).order(ByteOrder.LITTLE_ENDIAN)
        // Secure boot, secure download, or encrypted flash (an odd number of bits set).
        if (b.getInt(0) and 0b101 != 0 || Integer.bitCount(info[4].toInt() and 0xFF) % 2 == 1) throw Refused("its maker locked this board: it only takes their firmware")
        val id = b.getInt(12)
        return Chip.entries.firstOrNull { it.id == id && it != Chip.ESP32 } ?: throw Refused("this chip isn't an ESP32, ESP32-S3 or ESP32-C5")
    }

    /** Checks the bootloader in [parts] is for [chip]; the flash size it is built for. */
    private fun check(parts: List<Part>, chip: Chip): Int {
        val part = parts.firstOrNull { chip.bootAt >= it.offset && chip.bootAt + 24 <= it.offset + it.data.size }
        val at = part?.let { chip.bootAt - it.offset } ?: 0
        val d = part?.data
        if (d == null || d[at] != 0xE9.toByte() || (d[at + 12].toInt() and 0xFF or (d[at + 13].toInt() and 0xFF shl 8)) != chip.id)
            throw Refused("this firmware isn't for the ${chip.title} on this board: choose the right board")
        return 0x100000 shl (d[at + 3].toInt() and 0xF0 shr 4)
    }

    /** On its own USB port the chip's watchdogs keep running in the loader and would restart it halfway. */
    private fun keepAwake(rom: Rom, chip: Chip) {
        val (wdt, wdtLock, swd, swdLock) = when (chip) {
            Chip.S3 -> listOf(0x60008098, 0x600080B0, 0x600080B4, 0x600080B8)
            Chip.C5 -> listOf(0x600B1C00, 0x600B1C18, 0x600B1C1C, 0x600B1C20)
            Chip.ESP32 -> return
        }
        rom.write(wdtLock, WDT_KEY); rom.write(wdt, 0); rom.write(wdtLock, 0)
        rom.write(swdLock, if (chip == Chip.S3) 0x8F1D312A.toInt() else WDT_KEY)
        rom.write(swd, rom.read(swd) or if (chip == Chip.S3) 1 shl 31 else 1 shl 18)
        rom.write(swdLock, 0)
    }

    private fun speedUp(rom: Rom, chip: Chip, p: SerialPort) {
        var ask = FAST_BAUD
        if (chip == Chip.ESP32) {
            // Its loader measures its crystal against a clock that drifts: ask for the speed that comes out right (as esptool does).
            val crystal = (rom.read(ESP32_CALIBRATION) ushr 7).toLong() * 15_625 * (rom.read(ESP32_CLOCK_FUSE) and 0xFF) / 40
            if (crystal !in 20_000_000L..50_000_000L) return // no telling: stay at 115200
            ask = (FAST_BAUD * crystal / if (crystal > 33_000_000) 40_000_000 else 26_000_000).toInt()
        }
        rom.command(CHANGE_BAUD, words(ask, 0))
        p.setBaud(FAST_BAUD)
        pause(50)
        rom.drain(50)
        rom.read(MAGIC_REG) // no answer: the slow attempt follows
    }

    // ---- writing

    private fun write(rom: Rom, chip: Chip, parts: List<Part>) {
        val total = parts.sumOf { it.data.size }.coerceAtLeast(1)
        var done = 0; var skipped = 0
        progress(0)
        for (p in parts) for (from in p.data.indices step CHUNK) {
            val data = p.data.copyOfRange(from, minOf(from + CHUNK, p.data.size))
            val at = p.offset + from
            val sum = md5(data)
            if (rom.md5(at, data.size) == sum) skipped++
            else {
                var tries = 0
                while (true) {
                    val why = try {
                        chunk(rom, chip, at, data) { progress(((done + it.toLong()) * 100 / total).toInt()) }
                        if (rom.md5(at, data.size) == sum) break
                        "reads back different"
                    } catch (e: IOException) { e.message }
                    log("Flash: 0x%x: %s".format(at, why))
                    if (++tries == 3) throw IOException("the board stopped taking the firmware")
                    rom.drain(300)
                }
            }
            done += data.size
            progress((done * 100L / total).toInt())
        }
        log("Flash: ${total / 1024} KB written and read back" + if (skipped > 0) ", $skipped blocks were already there" else "")
    }

    private fun chunk(rom: Rom, chip: Chip, at: Int, data: ByteArray, written: (Int) -> Unit) {
        val z = deflate(data)
        val blocks = (z.size + BLOCK - 1) / BLOCK
        val size = (data.size + BLOCK - 1) / BLOCK * BLOCK
        // The loader erases the whole chunk before it answers.
        val begin = words(size, blocks, BLOCK, at) + if (chip == Chip.ESP32) ByteArray(0) else words(0) // not encrypted
        rom.command(DEFL_BEGIN, begin, timeoutMs = 30_000)
        for (n in 0 until blocks) {
            val b = z.copyOfRange(n * BLOCK, minOf((n + 1) * BLOCK, z.size))
            rom.command(DEFL_DATA, words(b.size, n, 0, 0) + b, check = b.fold(0xEF) { a, x -> a xor (x.toInt() and 0xFF) }, timeoutMs = 10_000)
            written((data.size.toLong() * (n + 1) / blocks).toInt())
        }
    }

    private fun restart(rom: Rom, chip: Chip, port: Port) {
        // The new firmware is in: a board that needs its reset button pressed is not a failed update.
        runCatching {
            if (chip == Chip.S3 && port.kind != Kind.BRIDGE) {
                rom.write(S3_OPTION1, 0, mask = 1) // or it comes back into the loader
                if (rom.read(S3_UART_NO) and 0xFF == S3_USB_OTG) { // this port has no reset line
                    rom.write(0x600080B0, WDT_KEY); rom.write(0x6000809C, 2000)
                    rom.write(0x60008098, (1 shl 31) or (5 shl 28) or (1 shl 8) or 2); rom.write(0x600080B0, 0)
                    pause(500)
                    return
                }
            }
            lines(port.io, Triple(false, true, 200), Triple(false, false, 200))
        }.onFailure { log("Flash: no restart: ${it.message}") }
    }

    // ---- one packet out, one back

    private class Answer(val value: Int, val body: ByteArray)

    private class Rom(private val port: SerialPort) {
        private val buf = ByteArray(4096)
        private var at = 0
        private var end = 0
        private val frame = ByteArrayOutputStream()
        private var inFrame = false
        private var escaped = false

        fun drain(ms: Long) {
            val until = now() + ms
            do port.read(buf, 20) while (now() < until)
            at = 0; end = 0; frame.reset(); inFrame = false; escaped = false
        }

        /** Sends one command and waits for its answer; [answer]: how many bytes come before the status. */
        fun command(op: Int, data: ByteArray, check: Int = 0, answer: Int = 0, timeoutMs: Long = 3_000): Answer {
            val head = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).put(0).put(op.toByte()).putShort(data.size.toShort()).putInt(check).array()
            port.write(slip(head + data))
            val until = now() + timeoutMs
            while (true) {
                val f = next(until) ?: throw IOException("no answer to command 0x%02x".format(op))
                if (f.size < 10 || f[0] != 1.toByte()) continue
                val body = f.copyOfRange(8, f.size)
                val same = f[1] == op.toByte()
                // An error is shorter than the answer it stands for.
                val status = if (same && body.size >= answer + 2) answer else 0
                if (body[status] != 0.toByte() && (same || body[1] == 5.toByte())) throw IOException("command 0x%02x refused: 0x%02x".format(op, body[status + 1]))
                if (!same) continue
                if (body.size < answer + 2) throw IOException("command 0x%02x: short answer".format(op))
                return Answer(ByteBuffer.wrap(f).order(ByteOrder.LITTLE_ENDIAN).getInt(4), body.copyOf(answer))
            }
        }

        fun read(reg: Int) = command(READ_REG, words(reg)).value
        fun write(reg: Int, value: Int, mask: Int = -1) { command(WRITE_REG, words(reg, value, mask, 0)) }
        fun md5(at: Int, size: Int) = String(command(FLASH_MD5, words(at, size, 0, 0), answer = 32, timeoutMs = 10_000).body, Charsets.US_ASCII).lowercase()

        private fun next(until: Long): ByteArray? {
            while (true) {
                while (at < end) {
                    val b = buf[at++]
                    when {
                        b == END -> {
                            val whole = inFrame && frame.size() > 0
                            inFrame = !whole
                            escaped = false
                            val f = frame.toByteArray()
                            frame.reset()
                            if (whole) return f
                        }
                        !inFrame -> {} // the chip's start-up text
                        escaped -> { frame.write(if (b == 0xDC.toByte()) 0xC0 else 0xDB); escaped = false }
                        b == ESC -> escaped = true
                        else -> frame.write(b.toInt())
                    }
                }
                val left = until - now()
                if (left <= 0) return null
                at = 0
                end = port.read(buf, left.coerceIn(1, 100).toInt()).coerceAtLeast(0)
            }
        }

        private fun slip(p: ByteArray): ByteArray {
            val o = ByteArrayOutputStream(p.size + 64)
            o.write(0xC0)
            for (b in p) when (b) {
                END -> { o.write(0xDB); o.write(0xDC) }
                ESC -> { o.write(0xDB); o.write(0xDD) }
                else -> o.write(b.toInt())
            }
            o.write(0xC0)
            return o.toByteArray()
        }

        private fun now() = System.nanoTime() / 1_000_000
    }

    private companion object {
        const val SYNC = 0x08; const val WRITE_REG = 0x09; const val READ_REG = 0x0A
        const val SPI_SET_PARAMS = 0x0B; const val SPI_ATTACH = 0x0D; const val CHANGE_BAUD = 0x0F
        const val DEFL_BEGIN = 0x10; const val DEFL_DATA = 0x11; const val FLASH_MD5 = 0x13; const val SECURITY_INFO = 0x14
        const val END = 0xC0.toByte(); const val ESC = 0xDB.toByte()
        const val MAGIC_REG = 0x40001000; const val ESP32_MAGIC = 0x00F01D83
        const val ESP32_CALIBRATION = 0x3FF5F06C; const val ESP32_CLOCK_FUSE = 0x3FF5A010
        const val WDT_KEY = 0x50D83AA1
        const val S3_OPTION1 = 0x6000812C; const val S3_UART_NO = 0x3FCEF14C; const val S3_USB_OTG = 3
        const val BLOCK = 0x400 // the most the ROM loader takes at once
        const val CHUNK = 0x20000 // written, then read back; whole erase sectors
        const val FAST_BAUD = 460_800

        fun words(vararg v: Int): ByteArray = ByteBuffer.allocate(v.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply { v.forEach(::putInt) }.array()
        fun md5(b: ByteArray) = MessageDigest.getInstance("MD5").digest(b).joinToString("") { "%02x".format(it) }
        fun deflate(b: ByteArray): ByteArray {
            val d = Deflater(9)
            try {
                d.setInput(b); d.finish()
                val o = ByteArrayOutputStream(b.size / 2)
                val buf = ByteArray(16_384)
                while (!d.finished()) o.write(buf, 0, d.deflate(buf))
                return o.toByteArray()
            } finally { d.end() }
        }
    }
}
