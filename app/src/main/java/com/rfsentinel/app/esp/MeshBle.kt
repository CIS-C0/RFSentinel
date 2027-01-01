package com.rfsentinel.app.esp

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import com.rfsentinel.app.link.MeshNode
import com.rfsentinel.app.link.MeshProto
import com.rfsentinel.app.link.NodePairing
import com.rfsentinel.app.util.HwLogs
import java.util.UUID

/**
 * The RFS-32 boards and the Meshtastic or MeshCore radios chosen in Settings ([BoardList]), linked over Bluetooth while
 * scanning, one [RadioLink] each. They connect one at a time ([LinkTurns]), and not while a node is being paired or
 * Sentinel Link's own node connects.
 */
@SuppressLint("MissingPermission")
object MeshBle {
    private const val TAG = "MeshBle"
    /** A look again at whether pairing or Sentinel Link's node still needs the phone's Bluetooth. */
    private const val BUSY_LOOK_MS = 1_000L
    private var watchingBluetooth = false
    internal val NUS: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")

    internal val main = Handler(Looper.getMainLooper())
    // Main thread only.
    private val links = LinkedHashMap<String, RadioLink>()
    internal val turns = LinkTurns()
    private val looker = Runnable { look() }

    /** How one chosen radio is doing. [status] is "" when Sentinel Link has all of it (a plain Meshtastic node). */
    class State(val address: String, val status: String, val live: Boolean, val meshtastic: Boolean)

    /** Every chosen radio while scanning, in the order they were added. */
    @Volatile var states: List<State> = emptyList(); private set
    /** One line for them all, "" while there are none. */
    @Volatile var status = ""; private set
    var onStatusChanged: (() -> Unit)? = null
    /** A connection attempt is under way: Sentinel Link's node waits for it to end. */
    @Volatile var linking = false; internal set

    fun of(address: String) = states.firstOrNull { it.address.equals(address, ignoreCase = true) }

    internal fun changed() {
        states = links.values.map { it.state() }
        status = summary(states)
        onStatusChanged?.invoke()
    }

    /** One radio speaks for itself; of several, how many are connected. */
    internal fun summary(states: List<State>): String {
        val on = states.filter { it.status.isNotEmpty() }
        val live = on.count { it.live }
        return when {
            on.size <= 1 -> on.firstOrNull()?.status.orEmpty()
            live == 0 -> "Boards: connecting, 0 of ${on.size} connected"
            else -> "Boards · $live of ${on.size} connected"
        }
    }

    class Found(val address: String, val name: String?, val rssi: Int)

    /**
     * Looks for radios nearby for [ms]: [each] result as it comes, then [done] with whether the search ran. MeshCore has
     * no service of its own (Nordic UART): the name tells them apart in the list. Returns how to stop early.
     */
    fun find(context: Context, ms: Long, each: (Found) -> Unit, done: (Boolean) -> Unit): () -> Unit {
        val scanner = runCatching {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
        }.getOrNull()
        if (scanner == null) { done(false); return {} }
        var over = false
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, r: ScanResult) {
                val found = Found(r.device.address, r.scanRecord?.deviceName ?: runCatching { r.device.name }.getOrNull(), r.rssi)
                main.post { if (!over) each(found) }
            }
            override fun onScanFailed(errorCode: Int) {
                HwLogs.meshRadio.log("Mesh radio: Bluetooth search failed, error $errorCode")
                main.post { if (!over) { over = true; done(false) } }
            }
        }
        val filters = listOf(MeshNode.SERVICE, NUS, SentinelBoardProtocol.SERVICE).map { ScanFilter.Builder().setServiceUuid(ParcelUuid(it)).build() }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).setReportDelay(0).build()
        try { scanner.startScan(filters, settings, cb) } catch (e: Exception) {
            Log.w(TAG, "search failed", e)
            HwLogs.meshRadio.log("Mesh radio: Bluetooth search failed: ${com.rfsentinel.app.util.HwLog.describe(e)}")
            done(false); return {}
        }
        fun stop() { if (!over) { over = true; runCatching { scanner.stopScan(cb) } } }
        main.postDelayed({ if (!over) { stop(); done(true) } }, ms)
        return ::stop
    }

    /**
     * Links to the radios at [radios] while scanning, and only to them: those already linked stay as they are. [held]:
     * the one Sentinel Link uses as its node, null for none ([RadioLink.relayOnly]).
     */
    fun start(context: Context, radios: List<String>, held: String?, sightings: (List<EspSighting>) -> Unit) = main.post {
        if (!watchingBluetooth) {
            watchingBluetooth = true
            com.rfsentinel.app.link.PhoneLink.onBluetoothOff(context.applicationContext, main) { links.values.forEach { it.bluetoothOff() } }
        }
        val now = SystemClock.elapsedRealtime()
        fun relayOnly(address: String) = address.equals(held, ignoreCase = true)
        val gone = links.values.filter { it.address !in radios || !it.active || it.relayOnly != relayOnly(it.address) }
        gone.forEach { links.remove(it.address); turns.remove(it.address, now); it.stop() }
        val fresh = radios.filter { it !in links }
        // In the order of the list, for the log's numbers and the screens.
        val kept = LinkedHashMap(links); links.clear()
        radios.forEach { a ->
            links[a] = kept[a] ?: run {
                val taken = (kept.values + links.values).map { it.number }
                RadioLink(context.applicationContext, a, relayOnly(a), (1..radios.size).first { it !in taken }).also { turns.add(a, now) }
            }
            links.getValue(a).onSightings = sightings
        }
        if (gone.isNotEmpty() || fresh.isNotEmpty()) {
            if (radios.size > 1 || gone.size > 1) HwLogs.meshRadio.log("Boards: ${radios.size} chosen, ${fresh.size} started, ${gone.size} stopped")
            changed()
        }
        look()
    }

    fun stop() = main.post {
        val now = SystemClock.elapsedRealtime()
        val all = links.values.toList()
        links.clear()
        all.forEach { turns.remove(it.address, now); it.stop() }
        main.removeCallbacks(looker)
        if (all.isNotEmpty()) changed()
    }

    /** Connects the next one when it's time; called whenever one connected, failed or was added. */
    internal fun look() {
        main.removeCallbacks(looker)
        val now = SystemClock.elapsedRealtime()
        val wait = turns.wait(now) ?: return
        if (wait > 0) { main.postDelayed(looker, wait); return }
        if (NodePairing.active != null || MeshNode.linking) { main.postDelayed(looker, BUSY_LOOK_MS); return }
        links[turns.next(now) ?: return]?.connect()
    }
}

/**
 * The Bluetooth link to one radio, read while scanning: every node it hears lands on the map.
 * Only listens: it asks for the node list and never changes the radio. The radio serves one app at a time.
 * Main thread. [number] tells it from the others in the log. [relayOnly]: Sentinel Link holds this radio's Meshtastic
 * service (MeshNode), so use only its RFS-32 relay service, if it has one.
 */
@SuppressLint("MissingPermission")
internal class RadioLink(private val ctx: Context, val address: String, val relayOnly: Boolean, val number: Int) {
    private companion object {
        const val MTU = 512
        const val RELAY_REPEAT_MS = 15_000L
        /** A second connection to a radio the phone is already linked to may get no MTU answer (older Android). */
        const val MTU_WAIT_MS = 3_000L
        /** Refused writes in a row (200 ms apart) before reconnecting: 30 s. */
        const val MAX_BUSY_TRIES = 150
        /** No link at all this long: a board left at home must not keep the others waiting (Android itself gives up after 30 s). */
        const val NO_LINK_MS = 15_000L
        const val SETUP_TIMEOUT_MS = 45_000L // leaves time for the pairing prompt
        val NUS_WRITE = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        val NUS_NOTIFY = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        val TO_RADIO = UUID.fromString("f75c76d2-129e-4dad-a1dd-7866124401e7")
        val FROM_RADIO = UUID.fromString("2c55e69e-4993-11ed-b878-0242ac120002")
        val FROM_NUM = UUID.fromString("ed9da18c-a800-4f66-a670-aa7547e34453")
        val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private val main = MeshBle.main
    private val turns = MeshBle.turns
    private val who = if (number == 1) "Mesh radio" else "Mesh radio $number"
    private val board = if (number == 1) "" else "Board $number"
    private var gatt: BluetoothGatt? = null
    var onSightings: ((List<EspSighting>) -> Unit)? = null
    var active = true; private set
    private var live = false
    /** Asked to connect, no link yet. */
    private var linking = false
        set(on) { if (on != field) { field = on; MeshBle.linking = on } }
    private val stages = com.rfsentinel.app.util.Stages(who) { HwLogs.meshRadio.log(it) }

    private var toRadio: BluetoothGattCharacteristic? = null
    private var fromRadio: BluetoothGattCharacteristic? = null
    private var meshtastic: MeshtasticLog? = null
    private var meshCore: MeshCoreLog? = null
    // RFS-32 board firmware: its relay service, when the radio has it.
    private var relayInfo: BluetoothGattCharacteristic? = null
    private var relayControl: BluetoothGattCharacteristic? = null
    private var relayFrames: BluetoothGattCharacteristic? = null
    private val relayWrites = ArrayDeque<ByteArray>()
    /** What that service says and hears; read on Bluetooth's own thread too. */
    @Volatile private var relay: BoardRelay? = null
    // GATT runs one operation at a time.
    private val writes = ArrayDeque<ByteArray>()
    private var busy = false
    private var wantRead = false
    /** Writes the stack turned away in a row: Android lets one connection of the phone write to a device at a time. */
    private var busyTries = 0
    private val retry = Runnable { gatt?.let { pump(it) } }
    private var servicesAsked = false
    /** The relay choices again now and then, like over USB: a board that missed them (or restarted its relay) catches up. */
    private val relayRepeat = object : Runnable {
        override fun run() {
            val g = gatt ?: return
            val r = relay ?: return
            if (relayControl == null) return
            if (relayWrites.isEmpty()) { relayWrites.addAll(r.repeat(ctx)); pump(g) }
            main.postDelayed(this, RELAY_REPEAT_MS)
        }
    }

    private var status = ""
    private fun setStatus(s: String) {
        HwLogs.meshRadio.logStatus(who, if (s.isEmpty() || number == 1) s else "$who · $s")
        if (s == status) return
        status = s
        MeshBle.changed()
    }

    fun state() = MeshBle.State(address, status, live, live && meshtastic != null)

    fun stop() {
        active = false
        main.removeCallbacks(stall); main.removeCallbacks(noLink)
        stages.failed("switched off")
        drop()
        setStatus("")
    }

    /** Nothing to do on this radio: the others have their turn. */
    private fun giveUp() { turns.remove(address, SystemClock.elapsedRealtime()); stop(); MeshBle.look() }

    private fun drop() {
        gatt?.let { g -> runCatching { g.disconnect(); g.close() } }
        gatt = null; live = false; linking = false; busy = false; wantRead = false; busyTries = 0; servicesAsked = false
        main.removeCallbacks(retry); main.removeCallbacks(relayRepeat)
        writes.clear(); toRadio = null; fromRadio = null; meshtastic = null; meshCore = null
        relay?.close(); relay = null
        relayInfo = null; relayControl = null; relayFrames = null; relayWrites.clear()
    }

    /** Sends the relay choices from Settings to the board. */
    private fun applyRelay() = main.post {
        val g = gatt ?: return@post
        val r = relay ?: return@post
        if (relayControl == null) return@post
        relayWrites.addAll(r.commands(ctx)); pump(g)
    }

    private fun enableNotify(g: BluetoothGatt, c: BluetoothGattCharacteristic): Boolean {
        val cccd = c.getDescriptor(CCCD) ?: return false
        if (!g.setCharacteristicNotification(c, true)) return false
        return if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == android.bluetooth.BluetoothStatusCodes.SUCCESS
        else @Suppress("DEPRECATION") run { cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; g.writeDescriptor(cccd) }
    }

    /** Connected and set up: the next one may connect. */
    private fun up() {
        live = true
        main.removeCallbacks(stall)
        stages.enter(null)
        turns.connected(address, SystemClock.elapsedRealtime())
        MeshBle.look()
    }

    private val noLink = Runnable {
        if (linking && turns.othersDue(address, SystemClock.elapsedRealtime()))
            lost("Mesh radio: out of reach - reconnecting…")
    }
    private val stall = Runnable {
        if (active && !live) lost("Mesh radio: gave up waiting" + (stages.name?.let { " while $it" } ?: "") +
            ". Keep it close and powered, close the Meshtastic app - reconnecting…")
    }

    private fun lost(why: String) {
        drop()
        if (!active) return
        stages.failed("lost")
        setStatus(why)
        val wait = turns.failed(address, SystemClock.elapsedRealtime())
        if (wait > 2_000L) HwLogs.meshRadio.log("$who: next try in ${wait / 1000} s")
        ended()
    }

    /** Can't connect now, and it isn't the radio's fault: again in [ms]. */
    private fun later(why: String, ms: Long = 10_000L) {
        setStatus(why)
        turns.later(address, SystemClock.elapsedRealtime(), ms)
        ended()
    }

    /** Android doesn't always say that the link went with it. */
    fun bluetoothOff() {
        if (!active) return
        drop()
        stages.failed("Bluetooth is off")
        later("Mesh radio: Bluetooth is off")
    }

    private fun ended() {
        main.removeCallbacks(stall); main.removeCallbacks(noLink)
        MeshBle.look()
    }

    /** Its turn to connect. */
    fun connect() {
        if (!OuiSpyBle.canConnect(ctx)) { later("Mesh radio: allow \"Nearby devices\" to connect to it"); return }
        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter?.isEnabled != true) { later("Mesh radio: Bluetooth is off"); return }
        val device = runCatching { adapter.getRemoteDevice(address) }.getOrNull() ?: run { giveUp(); return }
        // Sentinel Link pairs this node first: two askers at once made the pairing fail.
        if (relayOnly && device.bondState != BluetoothDevice.BOND_BONDED && !com.rfsentinel.app.link.LinkStore.meshOpen(ctx, device.address)) {
            later("Mesh radio: waiting for the Meshtastic node to be paired"); return
        }
        stages.enter("connecting")
        setStatus("Mesh radio: connecting…")
        linking = true
        gatt = runCatching { device.connectGatt(ctx, false, callback, BluetoothDevice.TRANSPORT_LE) }.getOrNull()
        if (gatt == null) { lost("Mesh radio: can't connect - reconnecting…"); return }
        main.postDelayed(stall, SETUP_TIMEOUT_MS)
        main.postDelayed(noLink, NO_LINK_MS)
    }

    private fun send(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray): Boolean =
        if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(c, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == android.bluetooth.BluetoothStatusCodes.SUCCESS
        else {
            @Suppress("DEPRECATION") run { c.value = value; g.writeCharacteristic(c) }
        }

    /**
     * Next GATT operation. One the stack turns away is kept and tried again shortly: while Sentinel Link writes to the
     * same radio (Android 13+ lets one connection write at a time), a dropped write meant the relay never started.
     */
    private fun pump(g: BluetoothGatt) {
        if (busy) return
        main.removeCallbacks(retry)
        val rc = relayControl
        val c = toRadio
        val ok = when {
            rc != null && relayWrites.isNotEmpty() -> send(g, rc, relayWrites.first()).also { if (it) relayWrites.removeFirst() }
            c != null && writes.isNotEmpty() -> send(g, c, writes.first()).also { if (it) writes.removeFirst() }
            wantRead -> {
                val fr = fromRadio ?: run { wantRead = false; return }
                g.readCharacteristic(fr).also { if (it) wantRead = false }
            }
            else -> return
        }
        if (ok) { busy = true; busyTries = 0; return }
        stackBusy()
    }

    private fun stackBusy() {
        // Writes are refused the moment Bluetooth goes off, before Android announces it: that isn't the radio's fault.
        if (ctx.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == false) { bluetoothOff(); return }
        if (++busyTries == 10) HwLogs.meshRadio.log("$who: the phone's Bluetooth is busy with another connection's write, still trying")
        if (busyTries > MAX_BUSY_TRIES) { HwLogs.meshRadio.log("$who: the phone's Bluetooth kept refusing to write"); lost("Mesh radio: stopped answering - reconnecting…"); return }
        main.postDelayed(retry, 200L)
    }

    /** Subscribes to the relay's frames, again shortly when the stack is busy with the other connection's write. */
    private fun subscribeRelay(g: BluetoothGatt, rf: BluetoothGattCharacteristic, tries: Int = 0) {
        if (g !== gatt) return
        if (enableNotify(g, rf)) { busy = true; return }
        if (tries < 25) { main.postDelayed({ subscribeRelay(g, rf, tries + 1) }, 200L); return }
        relay?.failed("could not subscribe"); relayControl = null
        pump(g)
    }

    private fun report(s: EspSighting?, count: Int, what: String) {
        if (!live) up()
        s?.let { onSightings?.invoke(listOf(it)) }
        setStatus("$what · live · $count node${if (count == 1) "" else "s"} heard")
    }

    private fun onFrame(g: BluetoothGatt, f: ByteArray) {
        val log = meshCore ?: return
        if (MeshCoreLog.isSelfInfo(f)) { writes.addLast(MeshCoreLog.GET_CONTACTS); pump(g) }
        report(log.feed(f), log.heard.size, "MeshCore radio")
    }

    private fun onRead(g: BluetoothGatt, value: ByteArray) {
        busy = false
        val log = meshtastic
        if (value.isNotEmpty() && log != null) {
            wantRead = true
            val m = runCatching { MeshProto.readFromRadio(value) }.getOrNull()
            if (m != null) report(log.feed(m), log.heard.size, "Meshtastic radio")
        }
        pump(g)
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, st: Int, newState: Int) {
            main.post {
                if (g !== gatt) return@post
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    linking = false
                    main.removeCallbacks(noLink)
                    if (g.device.bondState == BluetoothDevice.BOND_BONDED) {
                        stages.enter("setting up"); setStatus("Mesh radio: connected, setting up…")
                    } else { stages.enter("pairing"); setStatus("Mesh radio: pairing - enter the PIN if Android asks for one") }
                    if (!g.requestMtu(MTU)) discover(g)
                    else main.postDelayed({ if (g === gatt) discover(g) }, MTU_WAIT_MS)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) lost("Mesh radio: out of reach - reconnecting…")
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, st: Int) { main.post { if (g === gatt) discover(g) } }

        private fun discover(g: BluetoothGatt) {
            if (servicesAsked) return
            servicesAsked = true
            if (!g.discoverServices()) lost("Mesh radio: could not read its services - reconnecting…")
        }

        override fun onServicesDiscovered(g: BluetoothGatt, st: Int) {
            main.post {
                if (g !== gatt) return@post
                val mt = g.getService(MeshNode.SERVICE)
                val nus = g.getService(MeshBle.NUS)
                g.getService(SentinelBoardProtocol.SERVICE)?.let { rs ->
                    relayInfo = rs.getCharacteristic(SentinelBoardProtocol.INFO)
                    relayControl = rs.getCharacteristic(SentinelBoardProtocol.CONTROL)
                    relayFrames = rs.getCharacteristic(SentinelBoardProtocol.FRAMES)
                    relay?.close()
                    relay = SentinelBoard.open(address, board) { applyRelay() }
                    if (relayInfo == null || relayControl == null || relayFrames == null) {
                        relay?.failed("the board's relay service is incomplete: update its firmware")
                        relayInfo = null; relayControl = null; relayFrames = null
                    }
                }
                val rf = relayFrames
                if (relayOnly && rf == null) { giveUp(); return@post } // a plain Meshtastic node: Sentinel Link has it all
                if ((relayOnly || mt == null && nus == null) && rf != null) {
                    // A relay-only board (ESP32-C5): no mesh, only the relay. Reading its details asks for the PIN.
                    setStatus("Relay board: connected, setting up…")
                    subscribeRelay(g, rf)
                    return@post
                }
                val notify = if (mt != null) {
                    toRadio = mt.getCharacteristic(TO_RADIO); fromRadio = mt.getCharacteristic(FROM_RADIO)
                    meshtastic = MeshtasticLog()
                    mt.getCharacteristic(FROM_NUM)
                } else {
                    toRadio = nus?.getCharacteristic(NUS_WRITE)
                    meshCore = MeshCoreLog()
                    relayInfo = null; relayControl = null; relayFrames = null
                    relay?.close(); relay = null
                    nus?.getCharacteristic(NUS_NOTIFY)
                }
                val cccd = notify?.getDescriptor(CCCD)
                if (cccd == null || toRadio == null) { setStatus("Mesh radio: not a Meshtastic, MeshCore or RF Sentinel board"); return@post }
                enableNotify(g, notify)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, st: Int) {
            main.post {
                if (g !== gatt) return@post
                if (d.characteristic.uuid == SentinelBoardProtocol.FRAMES) {
                    // Relay subscribed: read the firmware details, then the choices go out (onCharacteristicRead).
                    busy = false
                    if (st != BluetoothGatt.GATT_SUCCESS || !g.readCharacteristic(relayInfo)) {
                        relay?.failed("could not subscribe (GATT status $st)"); relayControl = null
                    } else busy = true
                    pump(g)
                    return@post
                }
                if (!live) { stages.enter("reading its settings"); setStatus("Mesh radio: reading its settings…") }
                writes.addLast(if (meshtastic != null) MeshProto.wantConfig(MeshProto.NODES_ONLY) else MeshCoreLog.APP_START)
                val rf = relayFrames
                if (rf != null) { subscribeRelay(g, rf); return@post }
                pump(g)
            }
        }

        private fun relayInfoRead(g: BluetoothGatt, value: ByteArray, st: Int) {
            busy = false
            val r = relay
            if (st != BluetoothGatt.GATT_SUCCESS || r == null) { r?.failed("could not read the firmware details (GATT status $st)"); relayControl = null }
            else {
                r.found(ctx, SentinelBoardProtocol.info(value)); relayWrites.addAll(r.commands(ctx))
                main.removeCallbacks(relayRepeat); main.postDelayed(relayRepeat, RELAY_REPEAT_MS)
                if (meshtastic == null && meshCore == null) { up(); setStatus("Relay board · connected") }
            }
            pump(g)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, st: Int) {
            main.post {
                if (g !== gatt) return@post
                busy = false
                if (c.uuid == SentinelBoardProtocol.CONTROL) {
                    if (st != BluetoothGatt.GATT_SUCCESS) relay?.failed("the board refused the relay choices (GATT status $st)")
                } else if (meshtastic != null) wantRead = true
                pump(g)
            }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, st: Int) {
            main.post { if (g === gatt) { if (c.uuid == SentinelBoardProtocol.INFO) relayInfoRead(g, value, st) else onRead(g, value) } }
        }

        @Deprecated("Android 12 and older")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, st: Int) {
            if (Build.VERSION.SDK_INT >= 33) return
            val v = c.value?.copyOf() ?: ByteArray(0)
            main.post { if (g === gatt) { if (c.uuid == SentinelBoardProtocol.INFO) relayInfoRead(g, v, st) else onRead(g, v) } }
        }

        private fun changed(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            // The relay can send dozens a second: decoded on its own thread, not queued on the main one.
            if (c.uuid == SentinelBoardProtocol.FRAMES) { if (g === gatt) relay?.feed(value); return }
            main.post {
                if (g !== gatt) return@post
                if (c.uuid == FROM_NUM) { wantRead = true; pump(g) } else if (c.uuid == NUS_NOTIFY) onFrame(g, value)
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) = changed(g, c, value)

        @Deprecated("Android 12 and older")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= 33) return
            changed(g, c, c.value ?: return)
        }
    }
}
