package com.rfsentinel.app.esp

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.rfsentinel.app.util.Permissions

/**
 * Connects to an OUI-SPY board running the "App-Controlled" (Bluetooth)
 * firmware, like its companion app does, but only for detection: it switches
 * on the Flock-BLE, Flock-WiFi, Sky Spy and Detector engines (plus, by default,
 * the survey engine that relays every network and device it hears), listens to
 * Detection Events, and switches them off again when scanning stops. No cable
 * needed; the board just needs power. Reconnects when the board comes back. Up to [MAX] boards at once, each on a link of its own.
 */
object OuiSpyBle {
    private val NUS: java.util.UUID = java.util.UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")

    private const val TAG = "OuiSpyBle"
    private const val MTU = 247 // detections are up to 155 bytes
    private const val RECONNECT_MS = 8_000L
    private const val MTU_FALLBACK_MS = 2_500L
    /** How often a board looks whether another one is done pairing. */
    private const val TURN_MS = 500L
    private const val SETUP_TIMEOUT_MS = 20_000L
    /** Let a just-closed link go before reconnecting, or the new client shares (and inherits) it. */
    private const val CLOSE_SETTLE_MS = 1_000L
    /** Time for Android to drop the cached table before the board is read again. */
    private const val REDISCOVER_MS = 600L
    /** How often a board that dropped its pairing (reflashed) is looked for again until it opens its pairing window. */
    private const val REPAIR_SEARCH_MS = 10_000L
    /** How often a board without the App-Controlled service is tried again. */
    private const val WRONG_FIRMWARE_RETRY_MS = 60_000L

    /** Boards at once: the headset, watch, car and other boards share the phone's few Bluetooth links. */
    const val MAX = 3

    private val main = Handler(Looper.getMainLooper())
    private val closer = Handler(Looper.getMainLooper())
    /** When the link to an address that was just let go is really gone. */
    private val closingUntil = HashMap<String, Long>()
    private var onSightings: ((List<EspSighting>) -> Unit)? = null
    /** One per chosen board, in the order they were chosen. Changed on the main thread only. */
    @Volatile private var links: List<Link> = emptyList()

    /** An OUI-SPY board is set to run (its reports keep devices marked as heard by external hardware). */
    val connected: Boolean get() = links.isNotEmpty()
    /** At least one board is set up and reporting. */
    val live: Boolean get() = links.any { it.live }
    /** Told when [live] changes (the scan hands the phone's Bluetooth scan to the board, or takes it back). */
    var onLiveChanged: ((Boolean) -> Unit)? = null

    /** One line per board, numbered when there are several ("OUI-SPY 2 · live"). */
    @Volatile var statuses: List<String> = emptyList()
        private set
    /** Every board's line, "" while there are none. */
    val status: String get() = statuses.joinToString("\n")
    var onStatusChanged: (() -> Unit)? = null

    private fun changed() {
        val all = links
        statuses = all.mapIndexedNotNull { i, l -> numbered(l.status, i, all.size).takeIf { it.isNotBlank() } }
        onStatusChanged?.invoke()
    }

    /** [line] of the board at [index] of [count]. */
    internal fun numbered(line: String, index: Int, count: Int) = if (count < 2) line else line.replaceFirst("OUI-SPY", "OUI-SPY ${index + 1}")

    fun canConnect(context: Context) = Build.VERSION.SDK_INT < 31 ||
        Permissions.granted(context, android.Manifest.permission.BLUETOOTH_CONNECT)

    /** [Found.rssi] of a board paired in Android but not heard by the search (its pairing window was closed). */
    const val NOT_HEARD = -127

    /** A board heard by [find]. */
    class Found(val address: String, val name: String?, val rssi: Int)

    private val finder = Handler(Looper.getMainLooper())

    /**
     * Looks for OUI-SPY boards nearby for [ms], whether or not RF Sentinel is scanning. Boards advertise the
     * OUI-SPY service; their "OUI-SPY-xxxx" name is only in the scan response, which a busy scan can miss.
     * A board connected to another phone app doesn't advertise and isn't found. Newer firmware (bonded, secure) only
     * advertises its service and name for 2 minutes after power-on, or while it has no pairing: boards already paired in
     * Android are added from the paired list then, as [NOT_HEARD].
     */
    @SuppressLint("MissingPermission")
    fun find(context: Context, ms: Long = 6_000L, done: (List<Found>) -> Unit) {
        val scanner = runCatching {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
        }.getOrNull()
        if (scanner == null) { done(emptyList()); return }
        val seen = LinkedHashMap<String, Found>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, r: ScanResult) {
                val name = r.scanRecord?.deviceName ?: runCatching { r.device.name }.getOrNull()
                val addr = r.device.address
                val ours = r.scanRecord?.serviceUuids?.any { it.uuid == OuiSpyBleProtocol.SERVICE } == true
                // A UART (NUS) device counts only when it's named like a board: other firmware builds advertise that instead.
                if (!ours && name?.startsWith(OuiSpyBleProtocol.NAME_PREFIX) != true) return
                finder.post {
                    if (addr !in seen && !ours) com.rfsentinel.app.util.HwLogs.ouiSpy.log("OUI-SPY: found a board by its name only (it advertises the UART service, not the OUI-SPY one)")
                    seen[addr] = Found(addr, name ?: seen[addr]?.name, r.rssi)
                }
            }
        }
        // Some boards advertise only the UART service (as a mesh radio would) and are found by their name.
        val filters = listOf(OuiSpyBleProtocol.SERVICE, NUS).map { ScanFilter.Builder().setServiceUuid(ParcelUuid(it)).build() }
        // Legacy, active, fastest: the scan response with the name comes along.
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).setReportDelay(0).build()
        try { scanner.startScan(filters, settings, cb) } catch (e: Exception) { Log.w(TAG, "OUI-SPY search failed", e); com.rfsentinel.app.util.HwLogs.ouiSpy.log("OUI-SPY: Bluetooth search failed: ${com.rfsentinel.app.util.HwLog.describe(e)}"); done(emptyList()); return }
        finder.postDelayed({
            runCatching { scanner.stopScan(cb) }
            val paired = runCatching {
                context.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices.orEmpty()
                    .filter { d -> d.name?.startsWith(OuiSpyBleProtocol.NAME_PREFIX) == true && d.address !in seen }
                    .map { d -> Found(d.address, d.name, NOT_HEARD) }
            }.getOrDefault(emptyList())
            com.rfsentinel.app.util.HwLogs.ouiSpy.log("OUI-SPY: search found ${seen.size} advertising, ${paired.size} more paired in Android")
            done(seen.values.sortedByDescending { it.rssi } + paired)
        }, ms)
    }

    /** Starts (or keeps) a link to each of [boards] while scanning, and ends the others. */
    fun start(context: Context, boards: List<String>, relayEverything: Boolean, chosen: List<Int> = OuiSpyBleProtocol.ENGINES,
              sightings: (List<EspSighting>) -> Unit) = main.post {
        onSightings = sightings
        val before = links
        val keep = boards.take(MAX).map { a -> a to before.firstOrNull { it.address == a && it.relayAll == relayEverything && it.engines == chosen } }
        before.filter { l -> keep.none { it.second === l } }.forEach { it.stopNow() }
        val new = ArrayList<Link>()
        links = keep.map { (a, l) -> l ?: Link(context.applicationContext, a, relayEverything, chosen).also { new += it } }
        changed()
        new.forEach { it.connect() }
    }

    fun stop() = main.post {
        links.forEach { it.stopNow() }
        links = emptyList()
        changed()
    }

    /** Forgets the remembered boards, connected or not: no more reconnect attempts. Other paired radios stay. */
    fun forget(context: Context) {
        com.rfsentinel.app.util.Prefs.setOuiSpyBoards(context, emptyList())
        stop()
    }

    /** The link to one board: everything known about it, and its own timers. */
    private class Link(private val appContext: Context, var address: String, val relayAll: Boolean,
                       /** The detection engines to switch on (Settings > OUI-SPY engines). */
                       val engines: List<Int>) {
        private val main = Handler(Looper.getMainLooper())
        private var gatt: BluetoothGatt? = null
        private var active = true
        private var inSpool = false
        private var discovering = false
        /** Set up and reporting. */
        @Volatile var live = false; private set
        /** Android may be asking for this board's PIN. */
        private var pairing = false
        /** The board's name, once Android told it: another link never takes it for its own. */
        private var name: String? = null
        /** Links to a phone-paired board that dropped before going live, in a row (a pairing only one side still has). */
        private var bondedFails = 0
        /** This link got as far as connected (a board out of reach never does: not a pairing problem). */
        private var reached = false
        private var detections = 0
        /** Android's copy of the board's service table was dropped once on this link (it goes stale after a reflash). */
        private var cacheRefreshed = false
        /** A re-pairing of a reflashed board was already tried since the last time it went live. */
        private var repaired = false
        /** Bumped by every stop or new search: a search that finishes after that is ignored. */
        private var searchGen = 0
        /** This link is to a board on the OUI SPY Recon app firmware (a text console over the UART service). */
        private var recon = false
        private var reconLines = OuiSpyRecon.Lines()
        /** Lines of the Recon firmware's console RF Sentinel didn't use, counted for the log (never their content). */
        private var reconOther = 0
        /** GATT writes must be sent one at a time. */
        private val pending = ArrayDeque<ByteArray>()

        var status = ""; private set

        private val who get() = links.indexOf(this).let { if (links.size < 2 || it < 0) "OUI-SPY" else "OUI-SPY ${it + 1}" }
        private fun log(s: String) = com.rfsentinel.app.util.HwLogs.ouiSpy.log("$who: $s")

        private fun setStatus(s: String) {
            com.rfsentinel.app.util.HwLogs.ouiSpy.logStatus(who, s.replaceFirst("OUI-SPY", who))
            status = s
            changed()
        }

        private fun setLive(v: Boolean) {
            val before = OuiSpyBle.live
            live = v
            if (v) pairing = false
            if (OuiSpyBle.live != before) onLiveChanged?.invoke(!before)
        }

        /** Lets go of the board at once. */
        @SuppressLint("MissingPermission")
        private fun close(g: BluetoothGatt) {
            runCatching { g.disconnect(); g.close() }
            gatt = null
            pairing = false
            closingUntil[address] = System.currentTimeMillis() + CLOSE_SETTLE_MS
        }

        @SuppressLint("MissingPermission") // checked by canConnect()
        fun stopNow() {
            active = false
            setLive(false)
            searchGen++
            main.removeCallbacksAndMessages(null)
            // Also between reconnect attempts (no link open), or "reconnecting…" stays on screen.
            setStatus("")
            val g = gatt ?: return
            // Switch our engines off so the board goes quiet, then let go.
            val ctl = g.getService(OuiSpyBleProtocol.SERVICE)?.getCharacteristic(OuiSpyBleProtocol.ENGINE_CONTROL)
            if (ctl != null) runCatching { write(g, ctl, OuiSpyBleProtocol.disableAll()) }
            // Own handler: a quick restart clears `main`, and must not cancel this close.
            closer.postDelayed({ runCatching { g.disconnect(); g.close() } }, 300)
            closingUntil[address] = System.currentTimeMillis() + 300 + CLOSE_SETTLE_MS
            gatt = null
            pairing = false
        }

        @SuppressLint("MissingPermission")
        fun connect() {
            val ctx = appContext
            val addr = address
            if (!active) return
            val wait = (closingUntil[addr] ?: 0L) - System.currentTimeMillis()
            if (wait > 0) { main.postDelayed({ connect() }, wait); return }
            if (!canConnect(ctx)) { setStatus("OUI-SPY: allow \"Nearby devices\" to connect to the board"); return }
            val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter ?: return
            if (!adapter.isEnabled) { setStatus("OUI-SPY: Bluetooth is off"); retry(); return }
            val device = runCatching { adapter.getRemoteDevice(addr) }.getOrNull() ?: return
            // Newer firmware needs the link paired with its PIN (Android pairs on the first encrypted read or write and asks
            // for the PIN the board was given: 123456 unless changed with "blepin" on USB); older firmware
            // keeps no pairing keys, so a phone-side pairing breaks every connection there. Either way, a pairing that only
            // one side still has fails before going live: after two of those in a row, say how to pair again.
            if (device.bondState == BluetoothDevice.BOND_BONDED && bondedFails >= 2) {
                bondedFails = 0
                repair(device, "its pairing no longer opens")
                return
            }
            setStatus(if (device.bondState == BluetoothDevice.BOND_BONDED) "OUI-SPY: connecting…"
                else "OUI-SPY: connecting… if Android asks for a PIN, it's 123456 unless you changed it")
            Log.i(TAG, "connecting")
            reached = false
            log("connecting, " + when (device.bondState) {
                BluetoothDevice.BOND_BONDED -> "paired in Android"
                BluetoothDevice.BOND_BONDING -> "pairing in Android"
                else -> "not paired (newer firmware pairs now with its PIN, within 2 minutes of power-on)"
            })
            gatt = device.connectGatt(ctx, false, callback, BluetoothDevice.TRANSPORT_LE)
        }

        private fun others() = links.filter { it !== this }

        /** The same board under another address. */
        private fun moveTo(ctx: Context, new: String) {
            val old = address
            address = new
            val prefs = com.rfsentinel.app.util.Prefs
            prefs.setOuiSpyBoards(ctx, prefs.ouiSpyBoards(ctx).map { if (it == old) new else it })
        }

        /** Connected: reads the board and switches it on. One board at a time while Android may ask for a PIN: a second pairing would end the first. */
        @SuppressLint("MissingPermission")
        private fun setUp(g: BluetoothGatt) {
            if (g !== gatt || !active) return
            val unpaired = runCatching { g.device.bondState != BluetoothDevice.BOND_BONDED }.getOrDefault(true)
            if (unpaired && others().any { it.pairing }) {
                setStatus("OUI-SPY: connected, waiting for the other board to be paired")
                main.postDelayed({ setUp(g) }, TURN_MS)
                return
            }
            pairing = unpaired
            setStatus("OUI-SPY: connected, setting up…")
            // On a reused link Android may never answer the MTU request: go on anyway.
            if (!g.requestMtu(MTU)) discover(g)
            else main.postDelayed({ if (g === gatt) discover(g) }, MTU_FALLBACK_MS)
            main.postDelayed({
                if (g === gatt && !live && active) {
                    Log.w(TAG, "setup stalled, reconnecting")
                    countBondedFail(g)
                    close(g)
                    setStatus("OUI-SPY: setup stalled - reconnecting…")
                    retry()
                }
            }, SETUP_TIMEOUT_MS)
        }

        private fun retry() {
            if (!active) return
            main.removeCallbacksAndMessages(null)
            main.postDelayed({ connect() }, RECONNECT_MS)
        }

        @SuppressLint("MissingPermission")
        private fun write(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            } else {
                @Suppress("DEPRECATION")
                c.value = value
                @Suppress("DEPRECATION")
                g.writeCharacteristic(c)
            }
        }

        /**
         * Newer firmware changes its Bluetooth address every 5-15 minutes and gives its fixed one only to a paired phone:
         * once paired, the board is remembered by the address Android lists it under, so the next connection still finds it.
         */
        @SuppressLint("MissingPermission")
        private fun keepPairedAddress(g: BluetoothGatt) {
            val ctx = appContext
            val paired = runCatching { ctx.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices.orEmpty() }.getOrDefault(emptySet())
            val called = runCatching { g.device.name }.getOrNull()?.also { name = it }
            if (called == null || paired.any { it.address == address }) return
            val fixed = paired.singleOrNull { d -> runCatching { d.name }.getOrNull() == called && others().none { it.address == d.address } }?.address ?: return
            moveTo(ctx, fixed)
            log("remembering the board by its paired address")
        }

        @SuppressLint("MissingPermission")
        private fun writeNext(g: BluetoothGatt) {
            val next = pending.removeFirstOrNull() ?: run {
                bondedFails = 0
                repaired = false
                keepPairedAddress(g)
                setLive(true)
                Log.i(TAG, "live")
                val names = engines.mapNotNull { OuiSpyBleProtocol.ENGINE_NAMES[it] }
                setStatus(when {
                    relayAll -> "OUI-SPY · live · relaying everything it hears"
                    names.isEmpty() -> "OUI-SPY · live · every engine off"
                    else -> "OUI-SPY · live · ${names.joinToString()} on"
                })
                return
            }
            val ctl = g.getService(OuiSpyBleProtocol.SERVICE)?.getCharacteristic(OuiSpyBleProtocol.ENGINE_CONTROL) ?: return
            write(g, ctl, next)
        }

        /**
         * A reflashed board forgets its pairing and may start under a new address, while Android keeps the old pairing:
         * the two never match again. Drops Android's pairing, then finds the board again and pairs from scratch
         * (Android asks for its PIN). Keeps looking while the board's pairing window is closed.
         */
        @SuppressLint("MissingPermission")
        private fun repair(device: BluetoothDevice?, why: String) {
            if (!active) return
            repaired = true
            val called = runCatching { device?.name }.getOrNull() ?: name
            val bonded = runCatching { device?.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
            val unpaired = !bonded || runCatching { device!!.javaClass.getMethod("removeBond").invoke(device) as Boolean }.getOrDefault(false)
            log("re-pairing, $why (" + when {
                !bonded -> "not paired in Android"
                unpaired -> "removed Android's old pairing"
                else -> "Android's old pairing could not be removed"
            } + ")")
            if (!unpaired) {
                // Android won't let this app drop the pairing: only the user can, then the search below picks the board up.
                setStatus("OUI-SPY: the board changed (new firmware?). Tap Forget on ${called ?: "it"} in Android's Bluetooth settings, " +
                    "then unplug the board and plug it back in: RF Sentinel pairs it again")
            } else setStatus("OUI-SPY: the board changed (new firmware?) - pairing it again…")
            searchAgain(called)
        }

        /** Looks for the board advertising its pairing window; [oldName] picks it among several boards. */
        private fun searchAgain(oldName: String?) {
            val ctx = appContext
            if (!active) return
            val gen = ++searchGen
            find(ctx) { found ->
                main.post {
                    if (!active || gen != searchGen) return@post
                    val heard = found.filter { f -> f.rssi != NOT_HEARD && others().none { it.address == f.address || (it.name != null && it.name == f.name) } }
                    val pick = OuiSpyBleProtocol.pickBoard(heard.map { it.address to it.name }, oldName)
                    when {
                        pick != null -> {
                            log("board found again, pairing")
                            moveTo(ctx, pick)
                            connect()
                        }
                        heard.size > 1 -> setStatus("OUI-SPY: several boards nearby - pick yours in Settings > Pair OUI-SPY board")
                        else -> {
                            if (!status.contains("Android's Bluetooth settings"))
                                setStatus("OUI-SPY: unplug the board and plug it back in - RF Sentinel pairs it again on its own")
                            main.postDelayed({ searchAgain(oldName) }, REPAIR_SEARCH_MS)
                        }
                    }
                }
            }
        }

        /** Drops Android's cached service table of this board (hidden but long-standing BluetoothGatt.refresh()); false when it can't. */
        private fun refreshCache(g: BluetoothGatt): Boolean =
            runCatching { g.javaClass.getMethod("refresh").invoke(g) as Boolean }.getOrDefault(false)

        @SuppressLint("MissingPermission")
        private fun subscribe(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            g.setCharacteristicNotification(c, true)
            val cccd = c.getDescriptor(OuiSpyBleProtocol.CCCD) ?: run { log("no notification switch on the board's feed"); return }
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
        }

        /** The Recon app firmware's console: detections, drones and wardrive lines; the rest is only counted. */
        private fun handleRecon(value: ByteArray) {
            for (line in reconLines.feed(value)) {
                when (val l = OuiSpyRecon.parse(line)) {
                    is OuiSpyRecon.Line.Sighting -> {
                        detections++
                        onSightings?.invoke(listOf(l.s))
                        setStatus("OUI-SPY · live (Recon app firmware) · $detections report${if (detections == 1) "" else "s"}")
                    }
                    is OuiSpyRecon.Line.Mode -> {
                        // Mode names are the firmware's own (detector, skyspy...): no device data.
                        log("board mode " + (l.running ?: "none running"))
                        if (l.running == null) setStatus("OUI-SPY · live (Recon app firmware) · no mode running on the board: " +
                            "pick Detector or Sky Spy in the OUI SPY Recon app (Fleet > Board > Switch mode)")
                    }
                    OuiSpyRecon.Line.Other -> if (++reconOther % 200 == 1)
                        log("$reconOther console lines not used so far (first word of the latest: ${line.substringBefore(' ').take(12)})")
                }
            }
        }

        @SuppressLint("MissingPermission")
        private fun discover(g: BluetoothGatt) {
            if (discovering) return
            discovering = true
            g.discoverServices()
        }

        private fun handle(value: ByteArray) {
            when {
                OuiSpyBleProtocol.isSpoolHeader(value) -> { inSpool = true; return }
                OuiSpyBleProtocol.isSpoolEnd(value) -> { inSpool = false; return }
                inSpool -> return // stored while no phone was connected: old, no location
            }
            val s = OuiSpyBleProtocol.decode(value) ?: return
            detections++
            onSightings?.invoke(listOf(s))
            setStatus("OUI-SPY · live · $detections report${if (detections == 1) "" else "s"}")
        }

        @SuppressLint("MissingPermission")
        private fun countBondedFail(g: BluetoothGatt) {
            val bonded = runCatching { g.device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
            if (bonded) bondedFails++ else bondedFails = 0
            log("dropped before going live (" + (if (bonded) "paired in Android, $bondedFails in a row" else "not paired") + ")")
        }

        private val callback = object : BluetoothGattCallback() {
            @SuppressLint("MissingPermission")
            override fun onConnectionStateChange(g: BluetoothGatt, st: Int, newState: Int) {
                Log.i(TAG, "connection state $newState (status $st)")
                log("Bluetooth state $newState (status $st)")
                main.post {
                    if (g !== gatt) return@post
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        reached = true
                        setLive(false)
                        discovering = false
                        cacheRefreshed = false
                        recon = false
                        setUp(g)
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        if (!live && reached) countBondedFail(g)
                        runCatching { g.close() }
                        gatt = null
                        pairing = false
                        setLive(false)
                        if (active) { setStatus("OUI-SPY: out of reach - reconnecting…"); retry() }
                    }
                }
            }

            @SuppressLint("MissingPermission")
            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, st: Int) {
                Log.i(TAG, "mtu $mtu (status $st)")
                log("MTU $mtu (status $st)")
                main.post { if (g === gatt) discover(g) }
            }

            @SuppressLint("MissingPermission")
            override fun onServicesDiscovered(g: BluetoothGatt, st: Int) {
                main.post {
                    if (g !== gatt) return@post
                    val svc = g.getService(OuiSpyBleProtocol.SERVICE)
                    val det = svc?.getCharacteristic(OuiSpyBleProtocol.DETECTION_EVENTS)
                    val reconTx = g.getService(NUS)?.getCharacteristic(OuiSpyRecon.NUS_TX)
                    if (det == null && reconTx != null && g.getService(NUS)?.getCharacteristic(OuiSpyRecon.NUS_RX) != null) {
                        // colonelpanichacks' "OUI SPY for the app" firmware: read its console.
                        log("board runs the OUI SPY Recon app firmware, reading its console")
                        recon = true
                        reconLines = OuiSpyRecon.Lines()
                        reconOther = 0
                        subscribe(g, reconTx)
                        return@post
                    }
                    if (det == null) {
                        // Firmware UUIDs only, no addresses: says which firmware the board runs.
                        val found = g.services.joinToString { it.uuid.toString().substring(0, 8) }.ifEmpty { "none" }
                        if (!cacheRefreshed) {
                            // After a reflash Android may still hold the old firmware's service table: drop it and look again.
                            cacheRefreshed = true
                            val dropped = refreshCache(g)
                            log("no App-Controlled service (services: $found), " +
                                if (dropped) "cleared Android's Bluetooth cache, looking again" else "Android's Bluetooth cache could not be cleared, looking again")
                            setStatus("OUI-SPY: connected, reading the board again…")
                            discovering = false
                            main.postDelayed({ if (g === gatt) discover(g) }, REDISCOVER_MS)
                            return@post
                        }
                        log("still no App-Controlled service after a fresh look (services: $found)")
                        // A UART-only board (not the Recon firmware's console): another firmware, its pairing is not ours to drop.
                        val uart = g.getService(NUS) != null
                        if (!repaired && !uart) {
                            // Just reflashed: the phone's old pairing no longer matches the board. Pair it again from scratch.
                            close(g)
                            repair(g.device, "it shows no App-Controlled service")
                            return@post
                        }
                        setStatus("OUI-SPY: this board doesn't run firmware RF Sentinel can read. Flash it with OUI-APEX " +
                            "(github.com/colonelpanichacks/oui-spy-unified-blue, your board's (node) line) or OUI SPY for the app (colonelpanichacks.github.io/oui-spy-recon-app/flasher)")
                        // Let go, and look again now and then: the board may get the right firmware meanwhile.
                        close(g)
                        main.removeCallbacksAndMessages(null)
                        main.postDelayed({ connect() }, WRONG_FIRMWARE_RETRY_MS)
                        return@post
                    }
                    subscribe(g, det)
                }
            }

            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, st: Int) {
                if (st != BluetoothGatt.GATT_SUCCESS) log("notification setup failed ($st)")
                main.post {
                    if (g !== gatt) return@post
                    if (recon) {
                        // A pairing only the phone still has fails here: the setup timeout counts it and re-pairs.
                        if (st != BluetoothGatt.GATT_SUCCESS) return@post
                        // Writing claims the board's console for this link; `mode` changes nothing on the board.
                        val rx = g.getService(NUS)?.getCharacteristic(OuiSpyRecon.NUS_RX) ?: return@post
                        write(g, rx, OuiSpyRecon.HELLO.toByteArray())
                        bondedFails = 0
                        repaired = false
                        keepPairedAddress(g)
                        setLive(true)
                        setStatus("OUI-SPY · live (Recon app firmware) · listening")
                        return@post
                    }
                    inSpool = false
                    pending.clear()
                    // Engines turned off in Settings go off on the board too (its own app may have left them on).
                    (OuiSpyBleProtocol.ENGINES - engines.toSet()).forEach { pending.addLast(OuiSpyBleProtocol.disable(it)) }
                    OuiSpyBleProtocol.engines(relayAll, engines).forEach { pending.addLast(OuiSpyBleProtocol.enable(it)) }
                    writeNext(g)
                }
            }

            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, st: Int) {
                main.post {
                    if (g !== gatt) return@post
                    if (recon) { if (st != BluetoothGatt.GATT_SUCCESS) log("console write failed ($st)"); return@post }
                    if (st != BluetoothGatt.GATT_SUCCESS) { Log.w(TAG, "engine write failed: $st"); log("command write failed ($st)") }
                    else Log.i(TAG, "engine command sent")
                    writeNext(g)
                }
            }

            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
                if (c.uuid == OuiSpyBleProtocol.DETECTION_EVENTS) main.post { handle(value) }
                else if (c.uuid == OuiSpyRecon.NUS_TX) main.post { if (g === gatt) handleRecon(value) }
            }

            @Deprecated("Android 12 and older")
            @Suppress("DEPRECATION")
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
                if (Build.VERSION.SDK_INT >= 33) return
                val v = c.value ?: return
                if (c.uuid == OuiSpyBleProtocol.DETECTION_EVENTS) main.post { handle(v) }
                else if (c.uuid == OuiSpyRecon.NUS_TX) main.post { if (g === gatt) handleRecon(v) }
            }
        }
    }
}
