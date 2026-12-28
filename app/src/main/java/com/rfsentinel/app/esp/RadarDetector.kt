package com.rfsentinel.app.esp

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.online.AmbientThreats
import com.rfsentinel.app.util.HwLog
import com.rfsentinel.app.util.HwLogs
import com.rfsentinel.app.util.Prefs
import java.util.UUID

/**
 * The paired radar detector, whatever its brand, read while scanning: its alerts become RF Sentinel's headline on the
 * phone banner and car screens, and rows in the list. Only listens: no setting of a detector is ever changed.
 * One link per way of talking: [ValentineOne], [TextRadarLink] (Uniden, Radenso), [CobraLink].
 */
@SuppressLint("MissingPermission")
object RadarDetector {
    enum class Kind(val label: String) { V1("Valentine One"), UNIDEN("Uniden"), RADENSO("Radenso"), COBRA("Cobra iRadar") }

    private val main by lazy { Handler(Looper.getMainLooper()) } // lazy: the names are unit-tested
    private const val NO_ADDRESS = "00:00:00:00:00:00"

    @Volatile var status = ""; private set
    var onStatusChanged: (() -> Unit)? = null
    internal fun setStatus(s: String) { if (s != status) { HwLogs.radarDetector.logStatus("Radar detector", s); status = s; onStatusChanged?.invoke() } }
    internal fun log(s: String) = HwLogs.radarDetector.log("Radar detector: $s")

    private val list = RadarSignals()
    /** A signal it didn't have a moment ago, for the linked Sentinels. */
    @Volatile var onNew: ((RadarAlert) -> Unit)? = null
    /** What it reported in the last minutes, newest first. */
    fun signals(now: Long): List<RadarSignals.Signal> = list.recent(now)

    /** All it hears now (empty: all clear). Called again at least every few seconds: the headline drops by itself otherwise. */
    internal fun show(name: String, alerts: List<RadarAlert>) {
        val now = System.currentTimeMillis()
        list.feed(alerts, now).forEach { onNew?.invoke(it) }
        val head = RadarAlert.headline(alerts)
        AmbientThreats.radar = head?.let { (score, label) -> now to AmbientThreats.Threat(score, label, Category.ALPR) }
        setStatus("$name · live" + (head?.let { " · ${it.second.removePrefix(RadarAlert.HEADLINE)}" } ?: " · no alert"))
    }

    fun kind(name: String?, v1Service: Boolean = false): Kind? = when {
        v1Service || name?.startsWith("V1", ignoreCase = true) == true -> Kind.V1
        TextRadar.brand(name) == TextRadar.Brand.UNIDEN -> Kind.UNIDEN
        TextRadar.brand(name) == TextRadar.Brand.RADENSO -> Kind.RADENSO
        CobraIradar.isDetector(name) -> Kind.COBRA
        else -> null
    }

    /** "Uniden R8" from "R8@1A": the rest of the name is part of its address, so it stays out of the logs. */
    fun label(kind: Kind, name: String?): String = when (kind) {
        Kind.UNIDEN, Kind.RADENSO -> listOfNotNull(kind.label, name?.substringBefore('@')?.uppercase()?.ifEmpty { null }).joinToString(" ")
        else -> kind.label
    }

    /** [rssi]: null when Android has it paired but it wasn't heard. */
    class Found(val kind: Kind, val device: BluetoothDevice, val name: String?, val rssi: Int?)

    /** Looks for detectors nearby for [ms], and among the phone's paired devices (one that is paired doesn't always advertise). */
    fun find(context: Context, ms: Long = 6_000L, done: (List<Found>) -> Unit) {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { runCatching { it.isEnabled }.getOrDefault(false) }
        if (adapter == null) { done(emptyList()); return }
        val seen = LinkedHashMap<String, Found>()
        for (d in runCatching { adapter.bondedDevices }.getOrNull().orEmpty()) {
            val name = runCatching { d.name }.getOrNull()
            kind(name)?.let { seen[d.address] = Found(it, d, name, null) }
        }
        val scanner = runCatching { adapter.bluetoothLeScanner }.getOrNull()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, r: ScanResult) {
                val name = r.scanRecord?.deviceName ?: runCatching { r.device.name }.getOrNull()
                val kind = kind(name, r.scanRecord?.serviceUuids?.any { it.uuid == V1Protocol.SERVICE } == true) ?: return
                val at = r.device.address
                // A paired R8 can show up without an address: the phone's own entry stands for it.
                if (at != NO_ADDRESS) main.post { seen[at] = Found(kind, r.device, name ?: seen[at]?.name, r.rssi) }
            }
        }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).setReportDelay(0).build()
        try { scanner?.startScan(null, settings, cb) } catch (e: Exception) { log("Bluetooth search failed: ${HwLog.describe(e)}") }
        main.postDelayed({
            runCatching { scanner?.stopScan(cb) }
            log("search found ${seen.values.groupingBy { it.kind.label }.eachCount().ifEmpty { "none" }}")
            done(seen.values.sortedByDescending { it.rssi ?: -127 })
        }, ms)
    }

    /** Uniden and Radenso only talk to a phone Android has paired. */
    fun needsPairing(f: Found) = (f.kind == Kind.UNIDEN || f.kind == Kind.RADENSO) &&
        runCatching { f.device.bondState }.getOrDefault(BluetoothDevice.BOND_NONE) != BluetoothDevice.BOND_BONDED

    /** Pairs [f] in Android while its pairing menu is open. Asks once: a refusal means the menu closed. */
    fun pair(f: Found, done: (Boolean) -> Unit) {
        val name = label(f.kind, f.name)
        val started = runCatching { f.device.bondState == BluetoothDevice.BOND_BONDING || f.device.createBond() }.getOrDefault(false)
        log("$name: pairing ${if (started) "started" else "not started"}")
        if (!started) { done(false); return }
        val since = System.currentTimeMillis()
        var bonding = false
        lateinit var look: Runnable
        look = Runnable {
            val state = runCatching { f.device.bondState }.getOrDefault(BluetoothDevice.BOND_NONE)
            if (state == BluetoothDevice.BOND_BONDING) bonding = true
            val waited = System.currentTimeMillis() - since
            when {
                state == BluetoothDevice.BOND_BONDED -> { log("$name: paired"); done(true) }
                (state == BluetoothDevice.BOND_NONE && (bonding || waited > 5_000)) || waited > 45_000 -> { log("$name: pairing refused or timed out"); done(false) }
                else -> main.postDelayed(look, 500)
            }
        }
        main.postDelayed(look, 500)
    }

    /** Starts (or keeps) the link to the paired detector while scanning; none paired: stops. */
    fun start(context: Context) {
        val address = Prefs.radarDetector(context) ?: return stop()
        val kind = Prefs.radarDetectorKind(context)
        val name = Prefs.radarDetectorName(context) ?: kind.label
        if (kind != Kind.V1) ValentineOne.stop()
        if (kind != Kind.COBRA) CobraLink.stop()
        if (kind != Kind.UNIDEN && kind != Kind.RADENSO) TextRadarLink.stop()
        when (kind) {
            Kind.V1 -> ValentineOne.start(context, address)
            Kind.UNIDEN, Kind.RADENSO -> TextRadarLink.start(context, address, name, kind)
            Kind.COBRA -> CobraLink.start(context, address)
        }
    }

    fun stop() {
        ValentineOne.stop(); TextRadarLink.stop(); CobraLink.stop()
        main.post { list.clear() }
    }
}

/** Uniden R4, R8 and R9w and the Radenso DS1 ([TextRadar]). They are read, never written to, and serve one app at a time. */
@SuppressLint("MissingPermission")
internal object TextRadarLink {
    private const val RECONNECT_MS = 10_000L
    private const val SETUP_TIMEOUT_MS = 30_000L
    /** A read without an answer for this long: the link hangs. */
    private const val READ_TIMEOUT_MS = 5_000L
    private const val INSUFFICIENT_AUTH = 5
    private const val INSUFFICIENT_ENCRYPTION = 15
    private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private val main = Handler(Looper.getMainLooper())
    private var ctx: Context? = null
    private var address = ""
    private var name = ""
    private var kind = RadarDetector.Kind.UNIDEN
    private var active = false
    private var gatt: BluetoothGatt? = null
    private var alerts: BluetoothGattCharacteristic? = null
    private var last: List<RadarAlert>? = null
    private var lastAt = 0L
    private var readAt = 0L
    private var notified = false
    private var unreadable = 0

    fun start(context: Context, detector: String, label: String, brand: RadarDetector.Kind) { main.post {
        if (active && address == detector) return@post
        stopNow()
        ctx = context.applicationContext; address = detector; name = label; kind = brand
        active = true
        connect()
    } }

    fun stop() { main.post { stopNow() } }

    private fun stopNow() {
        if (!active) return
        active = false
        main.removeCallbacks(connector)
        drop()
        RadarDetector.setStatus("")
    }

    private fun drop() {
        main.removeCallbacks(setup); main.removeCallbacks(tick)
        gatt?.let { g -> runCatching { g.disconnect(); g.close() } }
        gatt = null; alerts = null; last = null; lastAt = 0; readAt = 0; notified = false
        AmbientThreats.radar = null
    }

    private val connector = Runnable { connect() }
    private val setup = Runnable { lost("no answer, reconnecting…") }

    private fun lost(why: String) {
        if (RadarDetector.status != "$name: $why") RadarDetector.log("$name: $why") // still unpaired: said once
        drop()
        if (!active) return
        RadarDetector.setStatus("$name: $why")
        main.removeCallbacks(connector); main.postDelayed(connector, RECONNECT_MS)
    }

    private fun unpaired() = lost("not paired with this phone. Open Bluetooth pairing in its menu, then pair it again in Settings")

    private fun connect() {
        val c = ctx ?: return
        if (!active) return
        if (!OuiSpyBle.canConnect(c)) return RadarDetector.setStatus("$name: allow \"Nearby devices\" to connect to it")
        val adapter = c.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        if (!adapter.isEnabled) return lost("Bluetooth is off")
        val device = runCatching { adapter.getRemoteDevice(address) }.getOrNull() ?: return RadarDetector.setStatus("$name: saved address unreadable, pair it again")
        // Connecting unpaired only makes it drop the link at once, over and over.
        if (device.bondState != BluetoothDevice.BOND_BONDED) return unpaired()
        RadarDetector.setStatus("$name: connecting…")
        gatt = device.connectGatt(c, false, callback, BluetoothDevice.TRANSPORT_LE)
        main.postDelayed(setup, SETUP_TIMEOUT_MS)
    }

    /** Its signals come when they change: between two changes a read shows that it is still there, and keeps the alert up. */
    private val tick = object : Runnable {
        override fun run() {
            val g = gatt ?: return
            val c = alerts ?: return
            val now = System.currentTimeMillis()
            if (readAt != 0L && now - readAt > READ_TIMEOUT_MS) return lost("went quiet, reconnecting…")
            if (readAt == 0L && now - lastAt >= TextRadar.POLL_MS - 100) {
                if (@Suppress("DEPRECATION") g.readCharacteristic(c)) readAt = now
                else if (lastAt != 0L && now - lastAt > 3 * READ_TIMEOUT_MS) return lost("went quiet, reconnecting…")
            }
            main.postDelayed(this, TextRadar.POLL_MS)
        }
    }

    private fun onValue(value: ByteArray, notify: Boolean) {
        lastAt = System.currentTimeMillis()
        // Unidens notify every change, so what they sent last stands; the DS1 often doesn't, so its reads count.
        if (notify || !notified || kind == RadarDetector.Kind.RADENSO) {
            val list = TextRadar.alerts(value)
            if (list != null) { if (last == null) RadarDetector.log("$name: live"); last = list }
            else if (++unreadable <= 3) RadarDetector.log("$name: unreadable message, ${value.size} bytes")
        }
        if (notify && !notified) { notified = true; RadarDetector.log("$name: sends its changes by itself") }
        last?.let { main.removeCallbacks(setup); RadarDetector.show(name, it) }
    }

    private val callback = object : BluetoothGattCallback() {
        private fun on(g: BluetoothGatt, what: () -> Unit) { main.post { if (g === gatt) what() } }

        override fun onConnectionStateChange(g: BluetoothGatt, st: Int, newState: Int) = on(g) {
            RadarDetector.log("$name: Bluetooth state $newState (status $st)")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                RadarDetector.setStatus("$name: connected, setting up…")
                if (!g.requestMtu(TextRadar.MTU)) g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) lost("out of reach or used by another app, reconnecting…")
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, st: Int) = on(g) {
            RadarDetector.log("$name: message size $mtu (status $st)")
            if (alerts == null) g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, st: Int) = on(g) {
            if (alerts != null) return@on
            val c = g.getService(TextRadar.SERVICE)?.getCharacteristic(TextRadar.ALERTS)
            if (c == null) {
                // Service UUIDs only, no addresses: says what the device is.
                RadarDetector.log("$name: no alerts service (status $st, services: ${g.services.joinToString { it.uuid.toString().take(8) }})")
                return@on lost("doesn't offer its alerts, trying again…")
            }
            alerts = c
            g.setCharacteristicNotification(c, true)
            val d = c.getDescriptor(CCCD)
            val sent = d != null && if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == android.bluetooth.BluetoothStatusCodes.SUCCESS
                else @Suppress("DEPRECATION") run { d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; g.writeDescriptor(d) }
            if (!sent) { RadarDetector.log("$name: no notifications, reading it instead"); main.post(tick) }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, st: Int) = on(g) {
            if (st == INSUFFICIENT_AUTH || st == INSUFFICIENT_ENCRYPTION) return@on unpaired()
            if (st != BluetoothGatt.GATT_SUCCESS) RadarDetector.log("$name: notification setup failed ($st), reading it instead")
            main.post(tick)
        }

        private fun read(g: BluetoothGatt, value: ByteArray?, st: Int) = on(g) {
            readAt = 0
            if (st == INSUFFICIENT_AUTH || st == INSUFFICIENT_ENCRYPTION) unpaired()
            else if (st == BluetoothGatt.GATT_SUCCESS && value != null) onValue(value, notify = false)
            else RadarDetector.log("$name: read failed ($st)")
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, st: Int) = read(g, value, st)

        @Deprecated("Android 12 and older")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, st: Int) {
            if (Build.VERSION.SDK_INT < 33) read(g, c.value?.copyOf(), st)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) = on(g) { onValue(value, notify = true) }

        @Deprecated("Android 12 and older")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= 33) return
            val v = c.value?.copyOf() ?: return
            on(g) { onValue(v, notify = true) }
        }
    }
}

/** Older Cobra iRadar detectors ([CobraIradar]): a serial link over classic Bluetooth, after pairing in Android's settings. */
@SuppressLint("MissingPermission")
internal object CobraLink {
    private const val RECONNECT_MS = 10_000L
    /** It isn't known how often an ongoing alert is repeated: the last word stands this long. */
    private const val HOLD_MS = 10_000L
    private const val NAME = "Cobra iRadar"

    private class Link(val context: Context, val address: String) : Thread("cobra-iradar") {
        @Volatile var on = true
        @Volatile var socket: BluetoothSocket? = null
        private val main = Handler(Looper.getMainLooper())
        private var last: List<RadarAlert> = emptyList()
        private var lastAt = 0L

        private fun say(s: String) = main.post { if (on) RadarDetector.setStatus("$NAME: $s") }

        private val tick = object : Runnable {
            override fun run() {
                if (!on || socket == null) return
                if (last.isNotEmpty() && System.currentTimeMillis() - lastAt > HOLD_MS) last = emptyList()
                RadarDetector.show(NAME, last)
                main.postDelayed(this, 1_000)
            }
        }

        private fun open(): BluetoothSocket {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: throw java.io.IOException("no Bluetooth")
            val device = adapter.getRemoteDevice(address)
            runCatching { adapter.cancelDiscovery() } // a search in progress makes connecting slow or fail
            var failed: Exception? = null
            for (secure in listOf(true, false)) {
                if (!on) break
                val s = if (secure) device.createRfcommSocketToServiceRecord(CobraIradar.SPP) else device.createInsecureRfcommSocketToServiceRecord(CobraIradar.SPP)
                socket = s
                try { s.connect(); RadarDetector.log("$NAME: connected (${if (secure) "secure" else "insecure"})"); return s }
                catch (e: Exception) { failed = e; socket = null; runCatching { s.close() } }
            }
            throw failed ?: java.io.IOException("stopped")
        }

        override fun run() {
            while (on) {
                if (!OuiSpyBle.canConnect(context)) { say("allow \"Nearby devices\" to connect to it"); return }
                say("connecting…")
                var bytes = 0L; var messages = 0L
                try {
                    val input = open().inputStream
                    main.post { last = emptyList(); tick.run() }
                    val reader = CobraIradar.Reader()
                    val buf = ByteArray(256)
                    while (on) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (bytes == 0L) RadarDetector.log("$NAME: first bytes, $n")
                        bytes += n
                        for (alerts in reader.feed(buf, n)) {
                            if (messages++ == 0L) RadarDetector.log("$NAME: first alert message")
                            main.post { if (on) { last = alerts; lastAt = System.currentTimeMillis(); RadarDetector.show(NAME, alerts) } }
                        }
                    }
                } catch (e: Exception) {
                    if (on) RadarDetector.log("$NAME: link ended: ${HwLog.describe(e)}")
                }
                runCatching { socket?.close() }; socket = null
                RadarDetector.log("$NAME: $bytes bytes, $messages alert messages")
                if (!on) return
                main.post { if (on) { main.removeCallbacks(tick); AmbientThreats.radar = null } }
                say("out of reach or used by another app, reconnecting…")
                try { sleep(RECONNECT_MS) } catch (_: InterruptedException) { }
            }
        }

        fun end() { on = false; main.removeCallbacks(tick); runCatching { socket?.close() }; interrupt() }
    }

    private val main = Handler(Looper.getMainLooper())
    private var link: Link? = null

    fun start(context: Context, address: String) { main.post {
        if (link?.address == address && link?.isAlive == true) return@post
        stopNow()
        link = Link(context.applicationContext, address).also { it.start() }
    } }

    fun stop() { main.post { stopNow() } }

    private fun stopNow() {
        link?.end() ?: return
        link = null
        AmbientThreats.radar = null
        RadarDetector.setStatus("")
    }
}
