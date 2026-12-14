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
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.online.AmbientThreats
import com.rfsentinel.app.util.HwLogs
import java.util.UUID

/**
 * A Valentine One radar detector (V1connection LE, or a Gen2's own Bluetooth), read while scanning: its alerts become
 * RF Sentinel's headline on the phone banner and car screens. Only listens: one request to start the alert table, and
 * no setting of the detector is ever changed. The V1 serves one app at a time.
 */
@SuppressLint("MissingPermission")
object ValentineOne {
    private const val TAG = "ValentineOne"
    private const val RECONNECT_MS = 10_000L
    private const val SETUP_TIMEOUT_MS = 45_000L // leaves time for a pairing prompt
    /** The V1 sends its display several times a second: this long without a frame means the link is gone. */
    private const val SILENT_MS = 15_000L
    private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private val main = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private var address: String? = null
    private var gatt: BluetoothGatt? = null
    private var toV1: BluetoothGattCharacteristic? = null
    private var active = false
    private var live = false

    private var v1Id = -1
    private var asked = false
    private var display: V1Protocol.Display? = null
    private var table: List<V1Protocol.Alert>? = null
    private var alerts = V1Protocol.AlertTable()
    private var frames = 0L
    private var badFrames = 0
    private val seenIds = HashSet<Int>()

    @Volatile var status = ""; private set
    var onStatusChanged: (() -> Unit)? = null
    private fun setStatus(s: String) { if (s != status) { HwLogs.radarDetector.logStatus("Valentine One", s); status = s; onStatusChanged?.invoke() } }
    private fun log(s: String) = HwLogs.radarDetector.log("Valentine One: $s")

    class Found(val address: String, val name: String?, val rssi: Int)

    /** Looks for detectors nearby for [ms]: the V1 service, or a name starting with V1 when the service isn't advertised. */
    fun find(context: Context, ms: Long = 6_000L, done: (List<Found>) -> Unit) {
        val scanner = runCatching {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
        }.getOrNull()
        if (scanner == null) { done(emptyList()); return }
        val seen = LinkedHashMap<String, Found>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, r: ScanResult) {
                val name = r.scanRecord?.deviceName ?: runCatching { r.device.name }.getOrNull()
                val ours = r.scanRecord?.serviceUuids?.any { it.uuid == V1Protocol.SERVICE } == true
                if (!ours && name?.startsWith("V1", ignoreCase = true) != true) return
                val addr = r.device.address
                main.post { seen[addr] = Found(addr, name ?: seen[addr]?.name, r.rssi) }
            }
        }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).setReportDelay(0).build()
        try { scanner.startScan(null, settings, cb) } catch (e: Exception) {
            Log.w(TAG, "search failed", e); log("Bluetooth search failed: ${com.rfsentinel.app.util.HwLog.describe(e)}"); done(emptyList()); return
        }
        main.postDelayed({
            runCatching { scanner.stopScan(cb) }
            log("search found ${seen.size} detector(s)")
            done(seen.values.sortedByDescending { it.rssi })
        }, ms)
    }

    /** Starts (or keeps) the link to the detector at [detector] while scanning. */
    fun start(context: Context, detector: String) = main.post {
        if (active && address == detector) return@post
        stopNow()
        appContext = context.applicationContext
        address = detector
        active = true
        connect()
    }

    fun stop() = main.post { stopNow() }

    private fun stopNow() {
        active = false
        main.removeCallbacks(connector); main.removeCallbacks(silent)
        drop()
        setStatus("")
    }

    private fun drop() {
        gatt?.let { g -> runCatching { g.disconnect(); g.close() } }
        gatt = null; toV1 = null; live = false; asked = false; v1Id = -1
        display = null; table = null; alerts = V1Protocol.AlertTable()
        AmbientThreats.radar = null
    }

    private val connector = Runnable { connect() }
    private val silent = Runnable { if (active) lost(if (live) "Valentine One: went quiet, reconnecting…" else "Valentine One: no answer, reconnecting…") }

    private fun lost(why: String) {
        log("$why ($frames frames so far, $badFrames unreadable)")
        drop()
        if (!active) return
        setStatus(why)
        main.removeCallbacks(silent); main.removeCallbacks(connector)
        main.postDelayed(connector, RECONNECT_MS)
    }

    private fun connect() {
        val ctx = appContext ?: return
        if (!active) return
        if (!OuiSpyBle.canConnect(ctx)) { setStatus("Valentine One: allow \"Nearby devices\" to connect to it"); return }
        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        if (!adapter.isEnabled) { lost("Valentine One: Bluetooth is off"); return }
        val device = runCatching { adapter.getRemoteDevice(address) }.getOrNull() ?: run { setStatus("Valentine One: saved address unreadable, pair it again"); return }
        setStatus("Valentine One: connecting…")
        gatt = device.connectGatt(ctx, false, callback, BluetoothDevice.TRANSPORT_LE)
        main.postDelayed(silent, SETUP_TIMEOUT_MS)
    }

    private fun write(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray): Boolean {
        val type = if (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        return if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(c, value, type) == android.bluetooth.BluetoothStatusCodes.SUCCESS
        else @Suppress("DEPRECATION") run { c.writeType = type; c.value = value; g.writeCharacteristic(c) }
    }

    private fun onBytes(g: BluetoothGatt, value: ByteArray) {
        val list = V1Protocol.frames(value)
        if (list.isEmpty()) { if (++badFrames <= 3) log("unreadable notification, ${value.size} bytes"); return }
        main.removeCallbacks(silent); main.postDelayed(silent, SILENT_MS)
        for (f in list) {
            frames++
            if (f.id !in seenIds && seenIds.size < 32) { seenIds += f.id; log("first packet 0x%02X from id %X".format(f.id, f.origin)) }
            if (!f.fromV1) continue
            if (v1Id != f.origin) { v1Id = f.origin; log(if (v1Id == 0xA) "detector sends checksums" else "detector sends no checksums") }
            when (f.id) {
                V1Protocol.INF_DISPLAY -> {
                    display = V1Protocol.display(f.payload)
                    if (!asked) askForAlerts(g)
                }
                V1Protocol.RESP_ALERT -> V1Protocol.alert(f.payload)?.let { alerts.feed(it) }?.let { table = it }
            }
        }
        if (!live) { live = true; log("live") }
        val head = V1Protocol.headline(display, table)
        AmbientThreats.radar = head?.let { (score, label) -> System.currentTimeMillis() to AmbientThreats.Threat(score, label, Category.ALPR) }
        setStatus("Valentine One · live" + (head?.let { " · ${it.second.removePrefix("Radar detector: ")}" } ?: " · no alert"))
    }

    /** The alert table adds the frequency; without it the display alone still works. */
    private fun askForAlerts(g: BluetoothGatt) {
        val c = toV1 ?: return
        asked = true
        val ok = write(g, c, V1Protocol.request(V1Protocol.REQ_START_ALERTS, v1Id))
        log(if (ok) "asked for the alert table" else "alert table request not sent: display only")
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, st: Int, newState: Int) {
            main.post {
                if (g !== gatt) return@post
                log("Bluetooth state $newState (status $st)")
                if (newState == BluetoothProfile.STATE_CONNECTED) { setStatus("Valentine One: connected, setting up…"); g.discoverServices() }
                else if (newState == BluetoothProfile.STATE_DISCONNECTED) lost("Valentine One: out of reach, reconnecting…")
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, st: Int) {
            main.post {
                if (g !== gatt) return@post
                val s = g.getService(V1Protocol.SERVICE)
                val notify = s?.getCharacteristic(V1Protocol.FROM_V1)
                toV1 = s?.getCharacteristic(V1Protocol.TO_V1)
                val cccd = notify?.getDescriptor(CCCD)
                if (cccd == null) {
                    // Service UUIDs only, no addresses: says what the device is.
                    log("no V1 service (status $st, services: ${g.services.joinToString { it.uuid.toString().take(8) }})")
                    setStatus("Valentine One: this device isn't a V1connection LE or a Gen2")
                    return@post
                }
                if (toV1 == null) log("no write characteristic: display only")
                g.setCharacteristicNotification(notify, true)
                if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                else @Suppress("DEPRECATION") run { cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; g.writeDescriptor(cccd) }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, st: Int) {
            main.post {
                if (g !== gatt) return@post
                if (st != BluetoothGatt.GATT_SUCCESS) log("notification setup failed ($st)")
                setStatus("Valentine One: connected, waiting for its display…")
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, st: Int) {
            if (st != BluetoothGatt.GATT_SUCCESS) main.post { log("request write failed ($st)") }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            main.post { if (g === gatt) onBytes(g, value) }
        }

        @Deprecated("Android 12 and older")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= 33) return
            val v = c.value?.copyOf() ?: return
            main.post { if (g === gatt) onBytes(g, v) }
        }
    }
}
