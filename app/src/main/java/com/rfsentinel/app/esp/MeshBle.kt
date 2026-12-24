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
import android.util.Log
import com.rfsentinel.app.link.MeshNode
import com.rfsentinel.app.link.MeshProto
import java.util.UUID

/**
 * A Meshtastic or MeshCore radio paired over Bluetooth, read while scanning: every node it hears lands on the map.
 * Only listens: it asks for the node list and never changes the radio. The radio serves one app at a time.
 */
@SuppressLint("MissingPermission")
object MeshBle {
    private const val TAG = "MeshBle"
    private const val MTU = 512
    private const val RECONNECT_MS = 10_000L
    /** The first tries after [start] come sooner: someone is waiting. */
    private const val QUICK_MS = 2_000L
    private const val QUICK_TRIES = 2
    private const val RELAY_REPEAT_MS = 15_000L
    /** A second connection to a radio the phone is already linked to may get no MTU answer (older Android). */
    private const val MTU_WAIT_MS = 3_000L
    /** Refused writes in a row (200 ms apart) before reconnecting: 30 s. */
    private const val MAX_BUSY_TRIES = 150
    private const val SETUP_TIMEOUT_MS = 45_000L // leaves time for the pairing prompt
    private val NUS: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
    private val NUS_WRITE = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
    private val NUS_NOTIFY = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
    private val TO_RADIO = UUID.fromString("f75c76d2-129e-4dad-a1dd-7866124401e7")
    private val FROM_RADIO = UUID.fromString("2c55e69e-4993-11ed-b878-0242ac120002")
    private val FROM_NUM = UUID.fromString("ed9da18c-a800-4f66-a670-aa7547e34453")
    private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private val main = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private var address: String? = null
    private var gatt: BluetoothGatt? = null
    private var onSightings: ((List<EspSighting>) -> Unit)? = null
    private var active = false
    private var live = false
    private var quickTries = 0
    private val stages = com.rfsentinel.app.util.Stages("Mesh radio") { com.rfsentinel.app.util.HwLogs.meshRadio.log(it) }
    /** Sentinel Link holds this radio's Meshtastic service (MeshNode): use only its RFS-32 relay service, if it has one. */
    private var relayOnly = false

    private var toRadio: BluetoothGattCharacteristic? = null
    private var fromRadio: BluetoothGattCharacteristic? = null
    private var meshtastic: MeshtasticLog? = null
    private var meshCore: MeshCoreLog? = null
    /** Connected to a Meshtastic node (not MeshCore, not a relay-only board). */
    val meshtasticLive get() = live && meshtastic != null
    // RFS-32 board firmware: its relay service, when the radio has it ([SentinelBoard]).
    private var relayInfo: BluetoothGattCharacteristic? = null
    private var relayControl: BluetoothGattCharacteristic? = null
    private var relayFrames: BluetoothGattCharacteristic? = null
    private val relayWrites = ArrayDeque<ByteArray>()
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
            val ctx = appContext ?: return
            if (relayControl == null) return
            if (relayWrites.isEmpty()) { relayWrites.addAll(SentinelBoard.repeat(ctx)); pump(g) }
            main.postDelayed(this, RELAY_REPEAT_MS)
        }
    }

    @Volatile var status = ""; private set
    var onStatusChanged: (() -> Unit)? = null
    private fun setStatus(s: String) { com.rfsentinel.app.util.HwLogs.meshRadio.logStatus("Mesh radio", s); status = s; onStatusChanged?.invoke() }

    class Found(val address: String, val name: String?, val rssi: Int)

    /** Looks for radios nearby for [ms]. MeshCore has no service of its own (Nordic UART): the name tells them apart in the list. */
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
                main.post { seen[addr] = Found(addr, name ?: seen[addr]?.name, r.rssi) }
            }
        }
        val filters = listOf(MeshNode.SERVICE, NUS, SentinelBoardProtocol.SERVICE).map { ScanFilter.Builder().setServiceUuid(ParcelUuid(it)).build() }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).setReportDelay(0).build()
        try { scanner.startScan(filters, settings, cb) } catch (e: Exception) { Log.w(TAG, "search failed", e); com.rfsentinel.app.util.HwLogs.meshRadio.log("Mesh radio: Bluetooth search failed: ${com.rfsentinel.app.util.HwLog.describe(e)}"); done(emptyList()); return }
        main.postDelayed({
            runCatching { scanner.stopScan(cb) }
            done(seen.values.sortedByDescending { it.rssi })
        }, ms)
    }

    /** Starts (or keeps) the link to the radio at [radio] while scanning; [relayOnly]: see the field. */
    fun start(context: Context, radio: String, relayOnly: Boolean = false, sightings: (List<EspSighting>) -> Unit) = main.post {
        onSightings = sightings
        if (active && address == radio && this.relayOnly == relayOnly) return@post
        stopNow()
        appContext = context.applicationContext
        address = radio
        this.relayOnly = relayOnly
        active = true
        quickTries = QUICK_TRIES
        connect()
    }

    fun stop() = main.post { stopNow() }

    private fun stopNow() {
        active = false
        main.removeCallbacks(connector); main.removeCallbacks(stall)
        stages.failed("switched off")
        drop()
        setStatus("")
    }

    private fun drop() {
        gatt?.let { g -> runCatching { g.disconnect(); g.close() } }
        gatt = null; live = false; busy = false; wantRead = false; busyTries = 0; servicesAsked = false
        main.removeCallbacks(retry); main.removeCallbacks(relayRepeat)
        writes.clear(); toRadio = null; fromRadio = null; meshtastic = null; meshCore = null
        if (relayFrames != null) SentinelBoard.reset()
        relayInfo = null; relayControl = null; relayFrames = null; relayWrites.clear()
    }

    /** Sends the relay choices from Settings to the board, if the linked radio runs RFS-32 firmware. */
    fun applyRelay() = main.post {
        val g = gatt ?: return@post
        val ctx = appContext ?: return@post
        if (relayControl == null) return@post
        relayWrites.addAll(SentinelBoard.commands(ctx)); pump(g)
    }

    private fun enableNotify(g: BluetoothGatt, c: BluetoothGattCharacteristic): Boolean {
        val cccd = c.getDescriptor(CCCD) ?: return false
        if (!g.setCharacteristicNotification(c, true)) return false
        return if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == android.bluetooth.BluetoothStatusCodes.SUCCESS
        else @Suppress("DEPRECATION") run { cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; g.writeDescriptor(cccd) }
    }

    private val connector = Runnable { connect() }
    private val stall = Runnable {
        if (active && !live) lost("Mesh radio: gave up waiting" + (stages.name?.let { " while $it" } ?: "") +
            ". Keep it close and powered, close the Meshtastic app - reconnecting…")
    }

    private fun lost(why: String) {
        drop()
        if (!active) return
        stages.failed("lost")
        setStatus(why)
        main.removeCallbacks(stall); main.removeCallbacks(connector)
        main.postDelayed(connector, if (quickTries-- > 0) QUICK_MS else RECONNECT_MS)
    }

    private fun connect() {
        val ctx = appContext ?: return
        if (!active) return
        if (!OuiSpyBle.canConnect(ctx)) { setStatus("Mesh radio: allow \"Nearby devices\" to connect to it"); return }
        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        if (!adapter.isEnabled) { lost("Mesh radio: Bluetooth is off"); return }
        val device = runCatching { adapter.getRemoteDevice(address) }.getOrNull() ?: return
        // Sentinel Link pairs this node first: two askers at once made the pairing fail.
        if (relayOnly && device.bondState != BluetoothDevice.BOND_BONDED && !com.rfsentinel.app.link.LinkStore.meshOpen(ctx, device.address)) {
            lost("Mesh radio: waiting for the Meshtastic node to be paired"); return
        }
        stages.enter("connecting")
        setStatus("Mesh radio: connecting…")
        gatt = device.connectGatt(ctx, false, callback, BluetoothDevice.TRANSPORT_LE)
        main.postDelayed(stall, SETUP_TIMEOUT_MS)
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
        if (++busyTries == 10) com.rfsentinel.app.util.HwLogs.meshRadio.log("Mesh radio: the phone's Bluetooth is busy with another connection's write, still trying")
        if (busyTries > MAX_BUSY_TRIES) { com.rfsentinel.app.util.HwLogs.meshRadio.log("Mesh radio: the phone's Bluetooth kept refusing to write"); lost("Mesh radio: stopped answering - reconnecting…"); return }
        main.postDelayed(retry, 200L)
    }

    /** Subscribes to the relay's frames, again shortly when the stack is busy with the other connection's write. */
    private fun subscribeRelay(g: BluetoothGatt, rf: BluetoothGattCharacteristic, tries: Int = 0) {
        if (g !== gatt) return
        if (enableNotify(g, rf)) { busy = true; return }
        if (tries < 25) { main.postDelayed({ subscribeRelay(g, rf, tries + 1) }, 200L); return }
        SentinelBoard.failed("could not subscribe"); relayControl = null
        pump(g)
    }

    private fun report(s: EspSighting?, count: Int, what: String) {
        if (!live) { live = true; main.removeCallbacks(stall); stages.enter(null) }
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
                val nus = g.getService(NUS)
                g.getService(SentinelBoardProtocol.SERVICE)?.let { rs ->
                    relayInfo = rs.getCharacteristic(SentinelBoardProtocol.INFO)
                    relayControl = rs.getCharacteristic(SentinelBoardProtocol.CONTROL)
                    relayFrames = rs.getCharacteristic(SentinelBoardProtocol.FRAMES)
                    if (relayInfo == null || relayControl == null || relayFrames == null) {
                        SentinelBoard.failed("the board's relay service is incomplete: update its firmware")
                        relayInfo = null; relayControl = null; relayFrames = null
                    }
                }
                val rf = relayFrames
                if (relayOnly && rf == null) { stopNow(); return@post } // a plain Meshtastic node: Sentinel Link has it all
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
                        SentinelBoard.failed("could not subscribe (GATT status $st)"); relayControl = null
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
            val ctx = appContext
            if (st != BluetoothGatt.GATT_SUCCESS || ctx == null) { SentinelBoard.failed("could not read the firmware details (GATT status $st)"); relayControl = null }
            else {
                SentinelBoard.found(ctx, SentinelBoardProtocol.info(value)); relayWrites.addAll(SentinelBoard.commands(ctx))
                main.removeCallbacks(relayRepeat); main.postDelayed(relayRepeat, RELAY_REPEAT_MS)
                if (meshtastic == null && meshCore == null) { live = true; main.removeCallbacks(stall); stages.enter(null); setStatus("Relay board · connected") }
            }
            pump(g)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, st: Int) {
            main.post {
                if (g !== gatt) return@post
                busy = false
                if (c.uuid == SentinelBoardProtocol.CONTROL) {
                    if (st != BluetoothGatt.GATT_SUCCESS) SentinelBoard.failed("the board refused the relay choices (GATT status $st)")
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
            if (c.uuid == SentinelBoardProtocol.FRAMES) { if (g === gatt) SentinelBoard.feed(value); return }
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
