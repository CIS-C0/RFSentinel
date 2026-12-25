package com.rfsentinel.app.esp

import android.content.Context
import com.rfsentinel.app.esp.SentinelBoardProtocol as P
import com.rfsentinel.app.link.MeshProto

/**
 * Reads one ESP32 board until [stop] is called. RF Sentinel only listens and
 * asks read-only questions: OUI-Spy may be sent `CMD:VERSION` and, in
 * Detector mode, `CMD:DUMP_LIVE` (what it has found so far); GhostESP is only
 * asked for `help`, to scan networks and to list them; ESP32 Marauder only for
 * `help` and its passive `sniffbeacon` / `sniffprobe` sniffers; a FREE-WiLi 2 ([freeWili])
 * only gets its console's WiFi-menu keys and its access-point scan. An ESP32-C5 with the
 * V2X2MAP firmware streams on its own and is never sent anything that changes it ([pollV2x]).
 * A Meshtastic or MeshCore radio is asked for its node list and left listening ([probeMesh]). A board running
 * RFS-32 firmware is asked for its details and its relay ([BoardLink]), the same as over Bluetooth.
 */
/** V2X frames carry no signal strength (the board sends the frame only); its position is what counts. */
private const val V2X_NOMINAL_RSSI = -70

class EspReader(
    private val port: SerialPort,
    private val onStatus: (String) -> Unit,
    private val freeWili: Boolean = false,
    private val context: Context? = null,
    private val onSightings: (List<EspSighting>) -> Unit
) {
    @Volatile private var stopped = false
    private val text = Utf8Chunks()

    fun stop() { stopped = true }

    fun run() {
        val buf = ByteArray(4096)
        if (freeWili) { pollFreeWili(buf); return }
        onStatus("ESP32 · listening…")
        // 1. OUI-Spy prints on its own (banners, status, detections).
        var heard = readFor(buf, 4_000) { OuiSpyReports.recognises(it) || it.contains(V2x.MAGIC) }
        if (stopped) return
        // An ESP32-C5 with the V2X2MAP firmware streams European V2X frames on its own.
        if (heard.contains(V2x.MAGIC)) { pollV2x(buf); return }
        // 2. Detector, PCAP and BLE-sniff modes answer a version request.
        if (!OuiSpyReports.recognises(heard)) {
            port.write("CMD:VERSION\n")
            heard += readFor(buf, 1_500) { OuiSpyReports.recognises(it) }
        }
        if (stopped) return
        if (!OuiSpyReports.recognises(heard)) {
            // 3. GhostESP answers `help` with its banner.
            port.write("help\r\n")
            val banner = readFor(buf, 2_500) { GhostEspReports.recognises(it) }
            if (GhostEspReports.recognises(banner)) { pollGhostEsp(buf); return }
            // 4. ESP32 Marauder answers `help` with its command list (a Flipper Zero in
            //    USB-UART bridge mode passes it through from its ESP32 board).
            if (MarauderReports.recognises(heard + banner)) { pollMarauder(buf); return }
            if (MarauderReports.isFlipperCli(heard + banner)) {
                onStatus("Flipper Zero connected - on the Flipper open GPIO > USB-UART Bridge so RF Sentinel can reach its ESP32 board (Marauder)")
                // Wait for the bridge, asking `help` now and then (the Flipper's own command
                // line just lists its commands) until Marauder answers through it.
                while (!stopped) {
                    port.write("help\r\n")
                    if (MarauderReports.recognises(readFor(buf, 3_000) { MarauderReports.recognises(it) })) {
                        pollMarauder(buf); return
                    }
                }
                return
            }
            heard += banner
            // 4b. ESP-SDR firmware answers `INFO` with its chip family.
            port.write("INFO\n")
            val sdrInfo = readFor(buf, 1_500) { EspSdr.recognises(it) }
            if (EspSdr.recognises(sdrInfo)) { pollEspSdr(buf); return }
            // 5. NoModem's LTE cell scanner answers `xtal` (its stored crystal value).
            port.write("xtal\n")
            if (CellScan.recognises(readFor(buf, 1_500) { CellScan.recognises(it) })) { pollCellScan(buf); return }
            // 5b. RF Sentinel's relay-only firmware (ESP32-C5) answers in its own framing.
            if (probeRelay(buf)) return
            // 6. A mesh radio answers only in its own framing.
            if (probeMesh(buf)) return
            heard += probeText
        }
        // 7. OUI-Spy - or a quiet board: Flock-You and Sky Spy say nothing until they find
        //    something, so keep listening rather than giving up on it.
        readOuiSpy(heard, buf)
    }

    /** What a board that isn't a mesh radio said meanwhile: a quiet OUI-Spy's first detection can land here. */
    private val probeText = StringBuilder()

    /**
     * RFS-32 board firmware on this line: asked for its details (Meshtastic ignores the request), then for the
     * relay chosen in Settings, repeated every 15 s; the board stops relaying 45 s after the last one.
     */
    private inner class BoardLink(var info: Map<String, String>? = null) {
        private var askedAt = 0L
        private var asks = 0
        private var configAt = 0L
        private var started = false
        @Volatile private var changed = false

        /** One frame of records, on this reader's thread. */
        fun frame(p: ByteArray) {
            if (info == null) P.decode(p).firstNotNullOfOrNull { it as? P.Info }?.let { info = P.info(it.text) }
            if (started) SentinelBoard.feed(p)
        }

        /** Asks again until the board answers, then keeps its relay going; call often. */
        fun tick() {
            val ctx = context ?: return
            val now = System.currentTimeMillis()
            if (info == null) {
                if (asks < 6 && now - askedAt >= 5_000) { askedAt = now; asks++; port.write(P.serial(P.INFO_REQUEST)) }
                return
            }
            if (!started) {
                started = true
                SentinelBoard.usbControl = { changed = true }
                SentinelBoard.found(ctx, info!!, remember = false)
                com.rfsentinel.app.util.HwLogs.esp.log("RFS-32 firmware over USB")
            }
            if (changed || configAt == 0L) { changed = false; configAt = now; SentinelBoard.commands(ctx).forEach { port.write(P.serial(it)) } }
            else if (now - configAt >= 15_000) { configAt = now; SentinelBoard.repeat(ctx).forEach { port.write(P.serial(it)) } }
        }

        fun status() = if (started) " · " + SentinelBoard.status.ifEmpty { "board relay starting…" } else ""

        fun close() {
            if (!started) return
            SentinelBoard.usbControl = null
            SentinelBoard.reset()
        }
    }

    /** Details from a mesh board that answered [probeRelay]: [probeMesh] takes the board over. */
    private var meshBoardInfo: Map<String, String>? = null

    private fun probeRelay(buf: ByteArray): Boolean {
        if (context == null) return false
        val board = BoardLink()
        val frames = MeshFrames(meshtastic = true, relay = board::frame)
        port.write(P.serial(P.INFO_REQUEST))
        val until = System.currentTimeMillis() + 1_000
        while (!stopped && board.info == null && System.currentTimeMillis() < until) {
            val n = port.read(buf, 300)
            if (n <= 0) continue
            if (probeText.length < 16_384) probeText.append(text.decode(buf, n))
            frames.feed(buf, n)
        }
        val info = board.info ?: return false
        if (!info["mesh"].isNullOrEmpty()) { meshBoardInfo = info; return false }
        try {
            var shown = 0L
            while (!stopped) {
                val n = port.read(buf, 300)
                if (n > 0) frames.feed(buf, n)
                board.tick()
                val now = System.currentTimeMillis()
                if (now - shown >= 1_000) { shown = now; onStatus("RF Sentinel relay (${info["env"] ?: "?"}) · USB" + board.status()) }
            }
        } finally {
            board.close()
        }
        return true
    }

    private fun meshFrames(frames: MeshFrames, buf: ByteArray, ms: Long, each: (ByteArray) -> Boolean): Boolean {
        val until = System.currentTimeMillis() + ms
        while (!stopped && System.currentTimeMillis() < until) {
            val n = port.read(buf, 300)
            if (n <= 0) continue
            if (probeText.length < 16_384) probeText.append(text.decode(buf, n))
            if (frames.feed(buf, n).map(each).any { it }) return true
        }
        return false
    }

    private fun probeMesh(buf: ByteArray): Boolean {
        val want = MeshFrames.meshtastic(MeshProto.wantConfig(MeshProto.NODES_ONLY))
        port.write(want)
        val log = MeshtasticLog()
        fun read(f: ByteArray) = runCatching { MeshProto.readFromRadio(f) }.getOrDefault(MeshProto.From.Other)
        fun take(m: MeshProto.From) {
            if (m == MeshProto.From.Rebooted) port.write(want)
            log.feed(m)?.let { onSightings(listOf(it)) }
        }
        val board = BoardLink(meshBoardInfo)
        val frames = MeshFrames(meshtastic = true, relay = board::frame)
        if (meshFrames(frames, buf, 2_500) { f -> read(f).also(::take) != MeshProto.From.Other }) {
            var beat = System.currentTimeMillis()
            try {
                while (!stopped) {
                    board.tick()
                    meshFrames(frames, buf, 1_000) { f -> take(read(f)); false }
                    onStatus("Meshtastic radio · live · ${log.heard.size} nodes heard" + board.status())
                    val now = System.currentTimeMillis()
                    if (now - beat > 300_000) { beat = now; port.write(MeshFrames.meshtastic(MeshProto.heartbeat())) }
                }
            } finally {
                board.close()
            }
            return true
        }
        val core = MeshCoreLog()
        val replies = MeshFrames(meshtastic = false)
        port.write(MeshFrames.meshCore(MeshCoreLog.APP_START))
        if (!meshFrames(replies, buf, 2_500) { MeshCoreLog.isSelfInfo(it) }) return false
        port.write(MeshFrames.meshCore(MeshCoreLog.GET_CONTACTS))
        while (!stopped) {
            meshFrames(replies, buf, 1_000) { f -> core.feed(f)?.let { onSightings(listOf(it)) }; false }
            onStatus("MeshCore radio · live · ${core.heard.size} nodes heard")
        }
        return true
    }

    /**
     * ESP-SDR: snapshots across 2.4 GHz (and 4.9 GHz on a C5) for the raw-signal checks and the waterfall. One reply
     * line per command, CAP16's binary samples after its DATA line, checked by CRC32 (protocol.md).
     */
    private fun pollEspSdr(buf: ByteArray) {
        var have = ByteArray(0)
        fun fill(ms: Long): Boolean {
            val n = port.read(buf, ms.toInt())
            if (n > 0) have += buf.copyOf(n)
            return n > 0
        }
        fun line(ms: Long): String? {
            val until = System.currentTimeMillis() + ms
            while (!stopped) {
                val nl = have.indexOf('\n'.code.toByte())
                if (nl >= 0) { val l = String(have, 0, nl, Charsets.US_ASCII); have = have.copyOfRange(nl + 1, have.size); return l }
                if (System.currentTimeMillis() > until) return null
                fill(200)
            }
            return null
        }
        fun bytes(n: Int, ms: Long): ByteArray? {
            val until = System.currentTimeMillis() + ms
            while (!stopped && have.size < n) { if (System.currentTimeMillis() > until) return null; fill(200) }
            if (have.size < n) return null
            return have.copyOf(n).also { have = have.copyOfRange(n, have.size) }
        }
        fun ask(cmd: String, ms: Long = 2_000): String? { port.write(cmd + "\n"); return line(ms) }
        // A port that resets the board on opening: resynchronise first, dropping whatever came before.
        val nonce = System.nanoTime() % 1_000_000
        port.write("SYNC $nonce\n")
        val until = System.currentTimeMillis() + 3_000
        while (!stopped && System.currentTimeMillis() < until) if (line(500)?.trim() == "SYNC $nonce") break
        val (code, rate) = EspSdr.pickRate(ask("LIMITS?").orEmpty())
        com.rfsentinel.app.util.HwLogs.esp.log("ESP-SDR over USB, ${rate / 1_000_000} MS/s")
        EspSdr.connected = true
        var sweeps = 0L; var bad = 0; var ps49: Boolean? = null; var found = 0
        val raw = com.rfsentinel.app.sdr.RawSignatures.Watch("ESP32 raw radio")
        try {
            // Always sweeping while plugged in (it's charging): the raw-signal checks run in the background too.
            while (!stopped) {
                val peaks = ArrayList<com.rfsentinel.app.sdr.SdrWaterfall.Segment>()
                val steadies = ArrayList<com.rfsentinel.app.sdr.SdrWaterfall.Segment>()
                val centers = EspSdr.CENTERS_MHZ.toList() + if (ps49 != false) EspSdr.PS49_CENTERS_MHZ.toList() else emptyList()
                for (mhz in centers) {
                    val center = mhz * 1_000_000L
                    val band = if (mhz > 4_000) "4.9 GHz" else "2.4 GHz"
                    val tuned = ask("FREQ $mhz")?.trim() == "OK"
                    // An S3 or other 2.4 GHz-only board refuses 4.9 GHz: ask once, then leave it out.
                    if (mhz > 4_000 && ps49 == null) { ps49 = tuned; if (!tuned) continue }
                    val caps = if (!tuned) emptyList() else (0 until 3).mapNotNull {
                        val h = EspSdr.header(ask("CAP16 ${EspSdr.SAMPLES} $code").orEmpty()) ?: return@mapNotNull null
                        val data = bytes(h.first * 2, 3_000) ?: return@mapNotNull null
                        val crc = java.util.zip.CRC32().apply { update(data) }.value
                        if (crc != h.second) { bad++; null } else EspSdr.spectrum(data, h.first)
                    }
                    if (caps.isEmpty()) { peaks += com.rfsentinel.app.sdr.SdrWaterfall.blank(center, rate, EspSdr.HALF_HZ, band); continue }
                    // Peak hold: a hop is shorter than a snapshot. Min hold: only what stayed on through all of them.
                    val peak = caps.reduce { a, b -> FloatArray(a.size) { maxOf(a[it], b[it]) } }
                    peaks += com.rfsentinel.app.sdr.SdrWaterfall.segment(center, peak, rate, EspSdr.HALF_HZ, band)
                    if (caps.size >= 2) steadies += com.rfsentinel.app.sdr.SdrWaterfall.segment(center, caps.reduce { a, b -> FloatArray(a.size) { minOf(a[it], b[it]) } }, rate, EspSdr.HALF_HZ, band)
                }
                val now = System.currentTimeMillis()
                raw.feed(peaks, steadies.takeIf { it.size == peaks.count { s -> s.db.any { d -> d > com.rfsentinel.app.sdr.SdrWaterfall.NO_DATA } } }, now)
                    .also { found += it.size }.forEach { com.rfsentinel.app.sdr.RawSignatures.onFound?.invoke(it) }
                com.rfsentinel.app.sdr.SdrWaterfall.background(com.rfsentinel.app.sdr.SdrWaterfall.Row(peaks.filter { it.band == "2.4 GHz" }, tuned = false, at = now, sweep = ++sweeps))
                EspSdr.status = "ESP32 SDR (ESP-SDR) · 2.4 GHz" + (if (ps49 == true) " + 4.9 GHz" else "") + " · raw-signal checks on"
                onStatus(EspSdr.status)
            }
        } finally {
            EspSdr.connected = false
            com.rfsentinel.app.util.HwLogs.esp.log("ESP-SDR closed after $sweeps sweeps, $found raw-signal matches, 4.9 GHz ${ps49 ?: "untried"}" + if (bad > 0) ", $bad bad CRC" else "")
        }
    }

    /**
     * NoModem's cell scanner: a full `scan` (every band it reaches, about 7 minutes), again and again. Each finished
     * scan's cells go to [CellScan.listener]; the board sends nothing over the air.
     */
    private fun pollCellScan(buf: ByteArray) {
        com.rfsentinel.app.util.HwLogs.esp.log("NoModem cell scanner over USB")
        val line = StringBuilder()
        var scans = 0; var lastCells = 0
        while (!stopped) {
            onStatus("LTE cell scanner (NoModem) · scanning, about 7 min" + (if (scans > 0) " · $lastCells cells last time" else ""))
            port.write("scan\n")
            val cells = ArrayList<com.rfsentinel.app.detect.CellAnalyzer.Cell>()
            val until = System.currentTimeMillis() + 12 * 60_000L
            var done = false
            while (!stopped && !done && System.currentTimeMillis() < until) {
                val n = port.read(buf, 500)
                if (n <= 0) continue
                for (ch in text.decode(buf, n)) {
                    if (ch != '\n') { if (line.length < 2_048) line.append(ch); continue }
                    val l = line.toString().trim(); line.setLength(0)
                    CellScan.parse(l)?.let { cells += it }
                    if (l.startsWith("scan: ") && l.contains(" cells, ")) onStatus("LTE cell scanner (NoModem) · " + l.removePrefix("scan: "))
                    else if (l.startsWith("scan: band")) onStatus("LTE cell scanner (NoModem) · " + l.removePrefix("scan: "))
                    // The table ends with a blank line, then the JSON lines and the crystal line.
                    if (l.startsWith("crystal:") || l.startsWith("lte>")) done = cells.isNotEmpty() || l.startsWith("lte>")
                }
            }
            scans++; lastCells = cells.size
            // Counts only: cell identities say where you are.
            com.rfsentinel.app.util.HwLogs.esp.log("cell scan $scans: ${cells.size} cells" + if (done) "" else " (no end line)")
            if (cells.isNotEmpty()) CellScan.listener?.invoke(cells)
        }
    }

    private val UNREAD_TIP = 20

    private fun readOuiSpy(already: String, buf: ByteArray) {
        var mode = OuiSpyReports.modeOf(already)
        val pending = StringBuilder()
        var count = 0
        // OUI SPY for the app (the Recon app firmware) prints `DET {...}` / `RID {...}` / `WD {...}` lines.
        var recon = false
        var reconIdle = false
        var unread = 0 // lines that were neither a detection nor a known mode: another firmware or format
        val app = "If the OUI-SPY app shows hits, the board runs its app firmware: unplug it, close that app and use Settings > Pair OUI-SPY board"
        fun status() = onStatus(when {
            reconIdle -> "OUI-SPY (Recon app firmware) · no mode running on the board: pick Detector or Sky Spy in the OUI SPY Recon app (Fleet > Board > Switch mode)"
            mode == OuiSpyReports.Mode.SELECTOR ->
                "OUI-Spy is in its mode selector - join its Wi-Fi \"oui-spy\", open 192.168.4.1 and pick Flock-You, Detector, Sky Spy or AXEOFF"
            mode == OuiSpyReports.Mode.OTHER ->
                "This OUI-Spy mode isn't used by RF Sentinel - pick Flock-You, Detector, Sky Spy or AXEOFF"
            mode == null && count == 0 && unread >= UNREAD_TIP -> "ESP32 connected · it sends text RF Sentinel can't read as detections. $app. Else export the ESP32 log"
            mode == null && count == 0 -> "ESP32 connected · waiting for detections. 0 is normal until the board finds something it looks for (a V2X board: until an equipped vehicle is near). $app"
            count == 0 -> "OUI-Spy ${if (recon) "(Recon app firmware)" else mode?.label ?: ""} · live · 0 detections, normal with nothing it looks for nearby. $app"
            else -> "OUI-Spy ${if (recon) "(Recon app firmware)" else mode?.label ?: ""} · live · $count detection${if (count == 1) "" else "s"}"
        })
        fun consume(text: String) {
            pending.append(text)
            while (true) {
                val nl = pending.indexOf('\n')
                if (nl < 0) break
                val line = pending.substring(0, nl)
                pending.delete(0, nl + 1)
                when (val r = OuiSpyRecon.parse(line)) {
                    is OuiSpyRecon.Line.Sighting -> { recon = true; reconIdle = false; count++; onSightings(listOf(r.s)); status(); continue }
                    is OuiSpyRecon.Line.Mode -> { recon = true; reconIdle = r.running == null; status(); continue }
                    OuiSpyRecon.Line.Other -> {}
                }
                OuiSpyReports.modeOf(line)?.let { if (it != mode) { mode = it; status() } }
                val hit = OuiSpyReports.parse(line)
                if (hit != null) {
                    count++
                    onSightings(listOf(hit))
                    status()
                } else if (mode == null && line.isNotBlank() && ++unread == UNREAD_TIP) {
                    com.rfsentinel.app.util.HwLogs.esp.log("ESP32: $unread lines read, none a detection (JSON: ${line.trim().startsWith("{")})") // never the text
                    status()
                }
            }
            if (pending.length > 16_384) pending.setLength(0) // binary output (PCAP modes) isn't for us
        }
        consume(already) // what was heard while identifying (a partial last line stays pending)
        status()
        // Detector keeps what it found in RAM: fetch it once (read-only).
        if (mode == OuiSpyReports.Mode.DETECTOR) port.write("CMD:DUMP_LIVE\n")
        var askedDump = mode == OuiSpyReports.Mode.DETECTOR
        while (!stopped) {
            val n = port.read(buf, 500)
            // A quiet V2X board only starts streaming once a vehicle is in range.
            if (n > 0 && V2x.looksLikeStream(buf, n)) { pollV2x(buf, buf.copyOf(n)); return }
            if (n > 0) consume(text.decode(buf, n))
            if (!askedDump && mode == OuiSpyReports.Mode.DETECTOR) {
                askedDump = true
                port.write("CMD:DUMP_LIVE\n")
            }
        }
    }

    private fun pollGhostEsp(buf: ByteArray) {
        onStatus("GhostESP · live")
        while (!stopped) {
            port.write("scanap\r\n")
            readFor(buf, 6_000)
            if (stopped) break
            port.write("stopscan\r\n")
            readFor(buf, 400)
            port.write("list -a\r\n")
            val networks = GhostEspReports.parseList(readFor(buf, 3_000))
            if (networks.isNotEmpty()) onSightings(networks)
            onStatus("GhostESP · live · ${networks.size} Wi-Fi networks")
        }
        runCatching { port.write("stopscan\r\n") }
    }

    /**
     * ESP32 Marauder: alternates its two passive sniffers - `sniffbeacon` (access points,
     * both bands on an ESP32-C5) and `sniffprobe` (client devices looking for networks) -
     * and passes on what it hears in batches. Nothing else is sent.
     */
    private fun pollMarauder(buf: ByteArray) {
        val seen = LinkedHashMap<String, EspSighting>()
        val channels = HashSet<Int>()
        // Devices heard this round (one beacon + one probe sniff), for the status counts.
        val apMacs = HashSet<String>(); val clientMacs = HashSet<String>()
        var fiveGhz = false
        var hint = ""
        val pending = StringBuilder()
        fun status() = onStatus(
            "Marauder · live · ${apMacs.size} networks, ${clientMacs.size} client devices" +
                (if (fiveGhz) " · 2.4 + 5 GHz" else "") + hint
        )
        fun flush() {
            if (seen.isEmpty()) return
            onSightings(seen.values.toList())
            seen.clear()
            status()
        }
        fun sniff(command: String, ms: Long) {
            port.write("$command\r\n")
            val until = System.currentTimeMillis() + ms
            var lastFlush = System.currentTimeMillis()
            var fresh = false
            while (!stopped && System.currentTimeMillis() < until) {
                val n = port.read(buf, 300)
                if (n > 0) {
                    pending.append(text.decode(buf, n))
                    while (true) {
                        val nl = pending.indexOf('\n')
                        if (nl < 0) break
                        val s = MarauderReports.parse(pending.substring(0, nl))
                        pending.delete(0, nl + 1)
                        if (s == null) continue
                        if (if (s.client) clientMacs.add(s.mac) else apMacs.add(s.mac)) fresh = true
                        // Keep the strongest reading per device in each batch.
                        val prev = seen[s.mac]
                        if (prev == null || s.rssi > prev.rssi) seen[s.mac] = s
                        if (s.frequencyMhz >= 5000) fiveGhz = true
                        channels += s.frequencyMhz
                    }
                    if (pending.length > 16_384) pending.setLength(0)
                }
                // A device not listed yet doesn't wait for the whole 2 s.
                if (System.currentTimeMillis() - lastFlush >= if (fresh) 300 else 2_000) { flush(); fresh = false; lastFlush = System.currentTimeMillis() }
            }
            flush()
            port.write("stopscan\r\n")
            readFor(buf, 500)
        }
        status()
        var rounds = 0
        while (!stopped) {
            channels.clear()
            sniff("sniffbeacon", 20_000)
            if (stopped) break
            sniff("sniffprobe", 10_000)
            rounds++
            // Marauder only hops channels with its ChanHop setting on; say so rather than change it.
            hint = if (rounds >= 2 && channels.size == 1) " · stuck on one channel: turn on Channel Hop in Marauder's settings" else ""
            status()
            apMacs.clear(); clientMacs.clear()
        }
        runCatching { port.write("stopscan\r\n") }
    }

    /**
     * FREE-WiLi 2 (its ESP32-C5 does WiFi): opens the console's WiFi menu (`w`), then runs its
     * access-point scan (`s`) over and over, passing on the `*wifiscan` lines it prints.
     * Leaves the menu (`q`) when stopped. Ported from Wardrive Go (RocketGod, GPL-3.0).
     */
    private fun pollFreeWili(buf: ByteArray) {
        onStatus("FREE-WiLi · connecting…")
        readFor(buf, 3_000) // boot banner / menu
        var inWifi = false
        for (attempt in 0 until 2) {
            if (stopped) return
            readFor(buf, 200); port.write("w\r"); readFor(buf, 1_500)
            port.write("w\r")
            if (FreeWiliReports.isWifiMenu(readFor(buf, 1_800))) { inWifi = true; break }
        }
        onStatus(if (inWifi) "FREE-WiLi · live · scanning…" else "FREE-WiLi · WiFi menu not confirmed · scanning anyway…")
        val seen = HashMap<String, Long>()
        var sweeps = 0
        while (!stopped) {
            readFor(buf, 200) // drain
            port.write("s\r")
            val found = FreeWiliReports.parseScan(readFor(buf, 9_000))
            if (stopped) break
            val now = System.currentTimeMillis()
            found.forEach { seen[it.mac] = now }
            seen.entries.removeAll { now - it.value > 60_000 }
            if (found.isNotEmpty()) onSightings(found)
            sweeps++
            onStatus("FREE-WiLi · live · ${seen.size} Wi-Fi networks (sweep $sweeps)")
        }
        runCatching { port.write("q\r") }
    }

    /**
     * ESP32-C5 with the V2X2MAP firmware (pit711/V2X2MAP): European V2X (ITS-G5) frames, streamed by
     * the board without being asked. Emergency vehicles (their role, light bar and siren, and their
     * "emergency vehicle approaching" warnings) are passed on at the position they broadcast;
     * ordinary traffic is only counted. Every frame also goes to a .pcap recording when one runs.
     * Nothing is ever sent to the board.
     */
    private fun pollV2x(buf: ByteArray, first: ByteArray? = null) {
        val stream = V2x.Stream()
        val stations = HashMap<String, Long>()
        /** Stations known to be emergency vehicles, with their last match (status-only frames carry no role). */
        val emergency = HashMap<String, Pair<Long, com.rfsentinel.app.detect.Hit>>()
        val batch = LinkedHashMap<String, EspSighting>()
        var frames = 0L
        /** An emergency vehicle just turned up: passed on now, not with the next second's batch. */
        var urgent = false
        fun status() {
            val now = System.currentTimeMillis()
            stations.entries.removeAll { now - it.value > 60_000 }
            emergency.entries.removeAll { now - it.value.first > 5 * 60_000 }
            val live = emergency.count { now - it.value.first < 60_000 }
            onStatus("V2X (ITS-G5) · live · ${stations.size} stations in range" +
                (if (live > 0) " · $live emergency vehicle${if (live == 1) "" else "s"}" else "") + " · $frames frames")
        }
        fun handle(bytes: ByteArray, n: Int) {
            val now = System.currentTimeMillis()
            for (f in stream.feed(bytes, n)) {
                frames++
                com.rfsentinel.app.usb.PcapRecorder.frame(f, 0, f.size, V2x.CCH_MHZ, null, now)
                val m = V2x.decode(f) ?: continue
                com.rfsentinel.app.util.PreemptionLog.v2x(m)
                stations[m.mac] = now
                // A vehicle's status-only frames keep its last match; a traffic light's state is only what it says now.
                val hit = V2x.hit(m) ?: (if (V2x.isVehicle(m)) emergency[m.mac]?.second else null) ?: continue
                if (emergency.put(m.mac, now to hit) == null) urgent = true
                // No position in the message (a traffic light's state, an alert): placed where the phone is.
                val at = m.lat?.let { la -> m.lon?.let { lo -> la to lo } }
                batch[m.mac] = EspSighting(
                    mac = m.mac, rssi = V2X_NOMINAL_RSSI, ble = false,
                    name = V2x.name(m), frequencyMhz = V2x.CCH_MHZ,
                    hits = listOf(hit), position = at
                )
            }
        }
        status()
        first?.let { handle(it, it.size) }
        var lastFlush = System.currentTimeMillis()
        while (!stopped) {
            val n = port.read(buf, 300)
            if (n > 0) handle(buf, n)
            val now = System.currentTimeMillis()
            if (urgent || now - lastFlush >= 1_000) {
                urgent = false
                if (batch.isNotEmpty()) { onSightings(batch.values.toList()); batch.clear() }
                status()
                lastFlush = now
            }
        }
    }

    /** Reads for up to [ms], stopping early once [done] is true for what was read. */
    private fun readFor(buf: ByteArray, ms: Long, done: ((String) -> Boolean)? = null): String {
        val sb = StringBuilder()
        val until = System.currentTimeMillis() + ms
        while (!stopped && System.currentTimeMillis() < until) {
            val n = port.read(buf, 300)
            if (n > 0) {
                sb.append(text.decode(buf, n))
                if (done?.invoke(sb.toString()) == true) break
            }
        }
        return sb.toString()
    }
}

/**
 * Serial reads as text: a character split across two reads (an accented or emoji network name)
 * waits for its last bytes instead of turning into two replacement characters.
 */
internal class Utf8Chunks {
    private var carry = ByteArray(0)

    fun decode(buf: ByteArray, n: Int): String {
        val all = if (carry.isEmpty()) buf.copyOf(n) else carry + buf.copyOf(n)
        var cut = all.size
        for (back in 1..minOf(3, all.size)) {
            val b = all[all.size - back].toInt() and 0xff
            if (b and 0xC0 == 0x80) continue // continuation byte: look further back for its lead byte
            val need = when { b >= 0xF0 -> 4; b >= 0xE0 -> 3; b >= 0xC0 -> 2; else -> 1 }
            if (need > back) cut = all.size - back
            break
        }
        carry = all.copyOfRange(cut, all.size)
        return String(all, 0, cut, Charsets.UTF_8)
    }
}
