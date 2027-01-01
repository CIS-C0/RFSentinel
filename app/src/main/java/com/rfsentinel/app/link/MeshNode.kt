package com.rfsentinel.app.link

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A Meshtastic node (LoRa board with the official firmware) used by Sentinel Link to reach Sentinels far away.
 *
 * Talks to the node over Bluetooth with Meshtastic's phone API, like the Meshtastic app does: asks for its config,
 * makes sure it has the group's private "RFSentinel" channel (adds it to a free slot when missing, key made from
 * the group key), then sends and receives RF Sentinel's packets on that channel. Reconnects on its own.
 * The node serves one app at a time: the Meshtastic app on this phone can't use it meanwhile.
 */
@SuppressLint("MissingPermission")
object MeshNode {
    private const val TAG = "MeshNode"
    private const val SUMMARY_MS = 10 * 60_000L
    val SERVICE: UUID = UUID.fromString("6ba1b218-15a8-461f-9fa8-5dcae273eafd")
    private val TO_RADIO = UUID.fromString("f75c76d2-129e-4dad-a1dd-7866124401e7")
    private val FROM_RADIO = UUID.fromString("2c55e69e-4993-11ed-b878-0242ac120002")
    internal val FROM_NUM: UUID = UUID.fromString("ed9da18c-a800-4f66-a670-aa7547e34453")
    private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private const val MTU = 512
    private const val TICK_MS = 5_000L
    private const val OP_TIMEOUT_MS = 15_000L
    private const val SETUP_TIMEOUT_MS = 45_000L
    private const val BOND_WAIT_MS = 90_000L
    private const val RETRY_MIN_MS = 10_000L
    private const val RETRY_MAX_MS = 120_000L
    private const val QUICK_TRIES = 3
    private const val QUICK_MS = 2_000L
    /** Android may not answer the MTU request while another link of this phone holds the node: go on without it. */
    private const val MTU_WAIT_MS = 3_000L
    /** A region change restarts the node: looked for this often, for this long. */
    private const val RESTART_RETRY_MS = 5_000L
    private const val RESTART_WAIT_MS = 120_000L
    /** While the node is out of reach, packets beyond this wait are dropped (they'd be stale). */
    private const val MAX_QUEUED = 12
    /** The node closes a phone session silent for 15 min (a watch-only phone sends nothing): a heartbeat keeps it open. */
    private const val HEARTBEAT_MS = 5 * 60_000L
    /** Nothing from the node this long: its settings are asked again to check it still answers (and reopen its session). */
    private const val QUIET_PROBE_MS = 10 * 60_000L

    private val thread = HandlerThread("rf-mesh").apply { start() }
    private val h = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())

    /** One line for the screens, "" while off. */
    @Volatile var status = ""; private set
    /** What the node reports, for the map (on this thread). */
    @Volatile var heard: ((MeshProto.From) -> Unit)? = null
    /** Connected, set up, and the RFSentinel channel in place. */
    @Volatile var ready = false; private set
    @Volatile var lastSent = 0L; private set
    @Volatile var lastHeard = 0L; private set
    /** Why nothing from the group came yet, from what the node does hear; "" when it did or can't be told. */
    fun quietWords(): String = when {
        !canSend || lastHeard > 0 -> ""
        PhoneLink.meshForeign > 0 -> "hears RF Sentinel packets of another group: link the phones again"
        lastAnyHeard > 0 -> "nothing from the group yet, the node hears other traffic: the others are off, out of range or not in this group"
        else -> "no other node heard yet: both nodes need the same region and preset" + if (radioName.isEmpty()) "" else " (this one: $radioName)"
    }
    /** Any packet from another node, on any channel: the node hears the mesh at all. */
    @Volatile var lastAnyHeard = 0L; private set
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }
    private fun changed() = main.post { listeners.forEach { it() } }

    private var ctx: Context? = null
    private var running = false
    private var address: String? = null
    private var channelPsk: ByteArray? = null
    private var onPacket: ((ByteArray) -> Unit)? = null

    private var gatt: BluetoothGatt? = null
    private var toRadio: BluetoothGattCharacteristic? = null
    private var fromRadio: BluetoothGattCharacteristic? = null
    private var connectStarted = 0L
    private var discovering = false
    /** A connection attempt is under way: the other boards wait for it ([com.rfsentinel.app.esp.MeshBle]). */
    @Volatile var linking = false; private set
    /** elapsedRealtime until which the node is restarting after its region was set (0: it isn't). */
    private var restartUntil = 0L
    private val stages = com.rfsentinel.app.util.Stages("Meshtastic node") { com.rfsentinel.app.util.HwLogs.meshNode.log(it) }
    private const val RESTARTING = "Meshtastic node: restarting after the region change…"
    private var bondStarted = 0L
    /** Connections in a row the paired node refused for lack of a shared key ([PairWords.FORGOT_AFTER]). */
    private var refused = 0
    /** A user is waiting for the node: the first tries to connect come soon after one another. */
    private var quickTries = 0
    private var retryMs = RETRY_MIN_MS
    private var retryPending = false
    private var ticking = false
    private var watchingBluetooth = false

    // What the node told us.
    private var myNode = 0L
    private var hopLimit = 3
    private var region = -1
    private var loraRaw: ByteArray? = null
    /** The node has no LoRa region: the main screen's tap asks for one ([setRegion]) instead of pairing. */
    @Volatile var needsRegion = false; private set
    /** The region the user picked, written at the next chance (0: none). */
    @Volatile private var pendingRegion = 0
    @Volatile private var txEnabled = true
    /** Its region and preset ("US, LongFast"), "" until read. */
    @Volatile private var radioName = ""
    private val channels = HashMap<Int, MeshProto.From.ChannelInfo>()
    /** Our channel was moved to a lower slot once since [start]: never in a loop. */
    private var tidied = false
    /** The node's buzzer / LED alert settings from this connection's config download. */
    private var extNotif: MeshProto.From.ExtNotif? = null
    /** The node's slot RF Sentinel sends on (1-7), -1 until set up. */
    @Volatile var channelIndex = -1; private set
    private var channelTries = 0
    /** Why the node can't be used as it is (no region, no free channel): kept on screen while it retries. */
    private var setupProblem: String? = null

    // One Bluetooth operation at a time.
    private sealed class Op {
        class Write(val data: ByteArray) : Op()
        object Read : Op()
    }
    private val ops = ArrayDeque<Op>()
    private var inFlight: Op? = null
    private var opSince = 0L
    private var busyTries = 0
    private var ioReady = false
    // Liveness (elapsedRealtime): last write sent, last message read, when the still-answering check began (0: none).
    private var lastWriteAt = 0L
    private var lastReadAt = 0L
    private var probeAt = 0L
    private var draining = false
    private var drainAgain = false
    // For the log's summary line (this thread only).
    private var summaryAt = 0L
    private var sentCount = 0
    private var gotCount = 0
    private var otherCount = 0
    private var droppedCount = 0
    /** Free places in the node's send queue from its last queue report (-1: none yet), for the automatic pace. */
    @Volatile var queueFree = -1
    private var badCount = 0

    /** Starts using the node at [nodeAddress]; [packets] gets RF Sentinel payloads from the mesh (on this thread). */
    fun start(context: Context, nodeAddress: String, groupKey: ByteArray, packets: (ByteArray) -> Unit) = h.post {
        ctx = context.applicationContext
        onPacket = packets
        val psk = MeshCodec.channelKey(groupKey)
        val changedNode = nodeAddress != address || !psk.contentEquals(channelPsk)
        address = nodeAddress
        channelPsk = psk
        if (running && !changedNode) return@post
        if (running) teardown()
        running = true
        if (!watchingBluetooth) {
            watchingBluetooth = true
            PhoneLink.onBluetoothOff(context.applicationContext, h) {
                // The link may have dropped a moment before, as "out of reach": the screen follows at once all the same.
                if (running) { if (gatt != null) lost("Bluetooth is off"); connect() }
            }
        }
        channelTries = 0
        tidied = false
        retryMs = RETRY_MIN_MS
        quickTries = QUICK_TRIES // just switched on or chosen: someone is waiting
        restartUntil = 0L
        startTicking()
        connect()
    }

    /** The chosen channel slot changed: set the channel up again where it now belongs. */
    fun slotChanged() = h.post {
        if (!running || !ioReady) return@post
        ready = false
        channelIndex = -1
        channelTries = 0
        setupProblem = null
        askConfig()
    }

    fun stop() = h.post {
        if (!running) return@post
        running = false
        onPacket = null
        stages.failed("switched off")
        restartUntil = 0L
        teardown()
        setStatus("")
    }

    /**
     * Whether [send] would go out: asked before taking devices from the outbox, which counts them as sent.
     * shortcut: a full write queue (a stalled node) still drops the packet, its devices repeat on their timer.
     */
    val canSend get() = ready && channelIndex >= 0 && txEnabled

    /** Sends one RF Sentinel payload on the RFSentinel channel; false when the node isn't ready. */
    fun send(payload: ByteArray, urgent: Boolean): Boolean {
        if (!canSend) return false
        h.post {
            if (!ready || channelIndex < 0 || !txEnabled) return@post
            if (ops.count { it is Op.Write } >= MAX_QUEUED) { droppedCount++; return@post }
            sentCount++
            val hops = minOf(ctx?.let { LinkStore.meshHops(it) } ?: LinkStore.MESH_HOPS_MIN, hopLimit)
            enqueue(Op.Write(MeshProto.packet(MeshProto.BROADCAST, channelIndex, MeshProto.PORT_PRIVATE_APP, payload,
                packetId(), hops, if (urgent) MeshProto.PRIORITY_RELIABLE else MeshProto.PRIORITY_BACKGROUND)))
            lastSent = System.currentTimeMillis()
            changed()
        }
        return true
    }

    // ---------------------------------------------------------------- finding and pairing a node

    /** Looks for nodes nearby; [found] (main thread) gets each one's name, address and signal. Returns how to stop. */
    fun find(context: Context, found: (name: String, address: String, rssi: Int) -> Unit): (() -> Unit)? {
        val scanner = runCatching {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
        }.getOrNull() ?: return null
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, r: ScanResult) {
                val name = r.scanRecord?.deviceName ?: runCatching { r.device.name }.getOrNull() ?: r.device.address
                main.post { found(name, r.device.address, r.rssi) }
            }
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner.startScan(listOf(filter), settings, cb)
        } catch (e: Exception) {
            return null
        }
        return { runCatching { scanner.stopScan(cb) } }
    }

    /**
     * Pairs with the node now, while the user is looking (from a screen, so Android shows its PIN dialog
     * rather than a notification): the PIN is on the node's screen, or 123456 ([NodePairing]). False when it's already paired.
     */
    fun pair(context: Context, nodeAddress: String): Boolean {
        NodePairing.changed = { h.post { lookAgain() } }
        return NodePairing.start(context, nodeAddress)
    }

    /** Pairing moved on: show it, and connect at once when it's done. */
    private fun lookAgain() {
        if (!running) return
        if (gatt != null && !ready && NodePairing.busy(address ?: return)) teardown() // the pairing needs the node to itself
        if (gatt != null) return
        if (NodePairing.active == null) { retryMs = RETRY_MIN_MS; quickTries = QUICK_TRIES }
        connect()
    }

    // ---------------------------------------------------------------- connection

    private fun adapter() = ctx?.getSystemService(BluetoothManager::class.java)?.adapter

    private fun connect() {
        if (!running || gatt != null) return
        if (com.rfsentinel.app.esp.MeshBle.linking) { scheduleRetry(1_000L); return } // one connection attempt at a time
        val c = ctx ?: return
        val addr = address ?: return
        if (!PhoneLink.canUse(c)) { setStatus("Meshtastic node: allow \"Nearby devices\""); scheduleRetry(); return }
        val adapter = adapter()
        if (adapter == null || !adapter.isEnabled) { setStatus("Meshtastic node: Bluetooth is off"); retryMs = RETRY_MIN_MS; scheduleRetry(5_000L); return }
        val device = runCatching { adapter.getRemoteDevice(addr) }.getOrNull()
            ?: run { setStatus("Meshtastic node: choose the node again"); return }
        // Meshtastic nodes want a paired phone (PIN on the node's screen, or 123456). Pairing asked from the
        // background only gets Android's small "pairing request" notification, often cut off with no PIN box:
        // ours opens Sentinel Link, which asks in the foreground so Android shows its PIN dialog.
        val pairing = NodePairing.words(addr)
        if (NodePairing.busy(addr)) { stages.enter("pairing"); setStatus("Meshtastic node: $pairing"); scheduleRetry(3_000L); return }
        if (device.bondState == BluetoothDevice.BOND_NONE) NodePairing.setForgotten(addr, false)
        when (device.bondState) {
            BluetoothDevice.BOND_NONE -> if (!LinkStore.meshOpen(c, addr)) {
                if (bondStarted == 0L || SystemClock.elapsedRealtime() - bondStarted > BOND_WAIT_MS) {
                    bondStarted = SystemClock.elapsedRealtime()
                    com.rfsentinel.app.util.NotificationHelper.showMeshPairing(c)
                }
                setStatus("Meshtastic node: ${pairing ?: "not paired - tap here to pair"}")
                scheduleRetry(5_000L)
                return
            }
            BluetoothDevice.BOND_BONDING -> { stages.enter("pairing"); setStatus("Meshtastic node: pairing - enter the PIN Android asks for"); scheduleRetry(3_000L); return }
        }
        if (bondStarted != 0L) com.rfsentinel.app.util.NotificationHelper.cancelMeshPairing(c)
        bondStarted = 0L
        if (SystemClock.elapsedRealtime() < restartUntil) setStatus(RESTARTING)
        else if (!NodePairing.forgotten(addr)) { stages.enter("connecting"); setStatus("Meshtastic node: connecting…") }
        connectStarted = SystemClock.elapsedRealtime()
        linking = true
        gatt = runCatching { device.connectGatt(c, false, callback, BluetoothDevice.TRANSPORT_LE) }.getOrNull()
        if (gatt == null) { linking = false; setStatus("Meshtastic node: can't connect"); scheduleRetry() }
    }

    private fun teardown() {
        gatt?.let { g -> runCatching { g.disconnect() }; runCatching { g.close() } }
        gatt = null
        discovering = false; linking = false
        toRadio = null; fromRadio = null
        val unsent = ops.count { it is Op.Write } + if (inFlight is Op.Write) 1 else 0
        if (ready && unsent > 0) com.rfsentinel.app.util.HwLogs.meshNode.log("Meshtastic node: $unsent messages lost with the link")
        ops.clear(); inFlight = null; ioReady = false; busyTries = 0; probeAt = 0L
        draining = false; drainAgain = false
        channels.clear(); channelIndex = -1; myNode = 0L; queueFree = -1; setupProblem = null; extNotif = null
        if (ready) { ready = false; changed() }
    }

    private fun scheduleRetry(delay: Long = retryMs) {
        if (!running || retryPending) return
        retryPending = true
        val quick = quickTries > 0 && delay == retryMs
        if (quick) quickTries-- else if (delay == retryMs) retryMs = (retryMs * 2).coerceAtMost(RETRY_MAX_MS)
        h.postDelayed({ retryPending = false; connect() }, if (quick) QUICK_MS else delay)
    }

    private fun lost(why: String) {
        Log.i(TAG, "lost: $why")
        teardown()
        if (SystemClock.elapsedRealtime() < restartUntil) { setStatus(RESTARTING); scheduleRetry(RESTART_RETRY_MS); return }
        stages.failed(why.substringBefore(" while "))
        // Still tried now and then: a refusal can pass by itself.
        setStatus(if (address?.let { NodePairing.forgotten(it) } == true) "Meshtastic node: ${PairWords.FORGOT}" else "Meshtastic node: $why - retrying")
        scheduleRetry()
    }

    /** The node refused an operation ([status]): for lack of a key again and again, it has forgotten this phone. */
    private fun refusedOp(status: Int, why: String) {
        val a = address
        if (a == null || !PairWords.authRefused(status)) { lost(why); return }
        val c = ctx
        if (c != null && LinkStore.meshOpen(c, a)) { LinkStore.setMeshOpen(c, a, false); lost("it wants a PIN now"); return }
        if (++refused >= PairWords.FORGOT_AFTER) {
            refused = 0
            NodePairing.setForgotten(a, true)
            com.rfsentinel.app.util.HwLogs.meshNode.log("Meshtastic node: refused this phone's key ${PairWords.FORGOT_AFTER} times (status $status)")
        }
        lost(why)
    }

    private fun startTicking() {
        if (ticking) return
        ticking = true
        h.postDelayed(::tick, TICK_MS)
    }

    private fun tick() {
        if (!running) { ticking = false; return }
        val now = SystemClock.elapsedRealtime()
        val problem = setupProblem
        // Android doesn't always say that its connections went with it.
        if (gatt != null && adapter()?.isEnabled != true) lost("Bluetooth is off")
        if (gatt != null && !ready && now - connectStarted > SETUP_TIMEOUT_MS) {
            // Settings the user has to change: say that, not "no answer", and look again later.
            if (problem != null) { teardown(); setStatus("Meshtastic node: $problem"); scheduleRetry() } else lost("gave up, no answer" + (stages.name?.let { " while $it" } ?: ""))
        }
        else if (inFlight != null && now - opSince > OP_TIMEOUT_MS) lost("stopped answering")
        else if (ready && ioReady) keepAlive(now)
        if (now - summaryAt >= SUMMARY_MS) {
            if (summaryAt > 0 && (sentCount + gotCount + otherCount + droppedCount + badCount) > 0)
                com.rfsentinel.app.util.HwLogs.meshNode.log("Meshtastic node: last ${SUMMARY_MS / 60_000} min: sent $sentCount, got $gotCount from Sentinels, " +
                    "$otherCount other mesh packets, $droppedCount dropped (queue full), $badCount unreadable")
            summaryAt = now; sentCount = 0; gotCount = 0; otherCount = 0; droppedCount = 0; badCount = 0
        }
        h.postDelayed(::tick, TICK_MS)
    }

    /**
     * A link can look connected while the node has stopped feeding the phone (it closed the session, or Bluetooth
     * stalled): a heartbeat after 5 min without a write, and after 10 min without a message its settings are asked
     * again; no answer within 45 s reconnects.
     */
    private fun keepAlive(now: Long) {
        when {
            probeAt > 0 && now - probeAt > SETUP_TIMEOUT_MS -> {
                com.rfsentinel.app.util.HwLogs.meshNode.log("Meshtastic node: no answer to the settings check, reconnecting")
                lost("stopped answering")
            }
            probeAt == 0L && now - lastReadAt > QUIET_PROBE_MS -> {
                probeAt = now
                com.rfsentinel.app.util.HwLogs.meshNode.log("Meshtastic node: nothing from it in ${QUIET_PROBE_MS / 60_000} min, checking it still answers")
                askConfig()
            }
            now - lastWriteAt > HEARTBEAT_MS && inFlight == null && ops.isEmpty() -> enqueue(Op.Write(MeshProto.heartbeat()))
        }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            h.post {
                if (gatt !== g) { runCatching { g.close() }; return@post }
                linking = false
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> if (!g.requestMtu(MTU)) discover(g) else h.postDelayed({ if (gatt === g) discover(g) }, MTU_WAIT_MS)
                    BluetoothProfile.STATE_DISCONNECTED -> {
                        if (!ready) com.rfsentinel.app.util.HwLogs.meshNode.log("Meshtastic node: link ended during setup, status $status")
                        // 5: Android could not encrypt with the key it kept.
                        if (ready) lost("out of reach") else refusedOp(if (status == 5) 5 else 0, "can't connect: off, out of range or linked to another phone")
                    }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) { h.post { if (gatt === g) discover(g) } }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            h.post {
                if (gatt !== g) return@post
                val svc = g.getService(SERVICE) ?: run { lost("not a Meshtastic node"); return@post }
                toRadio = svc.getCharacteristic(TO_RADIO)
                fromRadio = svc.getCharacteristic(FROM_RADIO)
                val num = svc.getCharacteristic(FROM_NUM)
                if (toRadio == null || fromRadio == null) { lost("not a Meshtastic node"); return@post }
                val cccd = num?.getDescriptor(CCCD)
                if (num == null || cccd == null) { onIoReady(); return@post }
                g.setCharacteristicNotification(num, true)
                subscribe(g, cccd)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            h.post {
                if (gatt !== g || ioReady) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) com.rfsentinel.app.util.HwLogs.meshNode.log("Meshtastic node: its notifications were refused, status $status")
                onIoReady()
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            h.post {
                if (gatt !== g) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) { refusedOp(status, "refused a message ($status)"); return@post }
                done()
            }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            h.post { if (gatt === g) onRead(value, status) }
        }

        @Deprecated("Android 12 and older")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT >= 33) return
            val v = c.value?.copyOf() ?: ByteArray(0)
            h.post { if (gatt === g) onRead(v, status) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (c.uuid == FROM_NUM) h.post { if (gatt === g) drain() }
        }

        @Deprecated("Android 12 and older")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= 33 || c.uuid != FROM_NUM) return
            h.post { if (gatt === g) drain() }
        }
    }

    private fun discover(g: BluetoothGatt) {
        if (discovering) return
        discovering = true
        if (!g.discoverServices()) lost("can't read the node")
    }

    /** Android refuses while another link of this phone (the board's relay) writes to the same node: without a retry the node is never heard. */
    private fun subscribe(g: BluetoothGatt, cccd: BluetoothGattDescriptor, tries: Int = 25) {
        if (gatt !== g || ioReady) return
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
            else {
                @Suppress("DEPRECATION") cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION") g.writeDescriptor(cccd)
            }
        }.getOrDefault(false)
        if (ok) return
        if (tries > 0) { h.postDelayed({ subscribe(g, cccd, tries - 1) }, 200L); return }
        com.rfsentinel.app.util.HwLogs.meshNode.log("Meshtastic node: Android wouldn't ask for its notifications, going on without")
        onIoReady()
    }

    private fun onIoReady() {
        ioReady = true
        lastReadAt = SystemClock.elapsedRealtime()
        lastWriteAt = lastReadAt
        stages.enter("reading its settings")
        setStatus("Meshtastic node: reading its settings…")
        askConfig()
    }

    /** The node's settings and channels (not its node list). */
    private fun askConfig() {
        channels.clear()
        enqueue(Op.Write(MeshProto.wantConfig(MeshProto.CONFIG_ONLY)))
        drain()
    }

    // ---------------------------------------------------------------- operations

    private fun enqueue(op: Op) { ops.addLast(op); next() }

    private fun next() {
        val g = gatt ?: return
        if (inFlight != null || !ioReady) return
        val op = ops.removeFirstOrNull() ?: return
        val ok = runCatching {
            when (op) {
                is Op.Write -> {
                    val c = toRadio ?: return
                    if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(c, op.data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
                    else {
                        c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        @Suppress("DEPRECATION") c.value = op.data
                        @Suppress("DEPRECATION") g.writeCharacteristic(c)
                    }
                }
                Op.Read -> g.readCharacteristic(fromRadio ?: return)
            }
        }.getOrDefault(false)
        if (!ok) {
            // The stack is busy for a moment: try again shortly, not forever.
            ops.addFirst(op)
            if (++busyTries > 50) { lost("stopped answering"); return }
            h.postDelayed(::next, 200L)
            return
        }
        busyTries = 0
        inFlight = op
        opSince = SystemClock.elapsedRealtime()
        if (op is Op.Write) lastWriteAt = opSince
    }

    private fun done() {
        inFlight = null
        opSince = 0L
        next()
    }

    /** Reads everything the node has for the phone. */
    private fun drain() {
        if (draining) { drainAgain = true; return }
        draining = true
        enqueue(Op.Read)
    }

    private fun onRead(value: ByteArray, status: Int) {
        if (status != BluetoothGatt.GATT_SUCCESS) { refusedOp(status, "can't read the node ($status)"); return }
        inFlight = null
        opSince = 0L
        if (value.isEmpty()) {
            draining = false
            if (drainAgain) { drainAgain = false; drain() }
        } else {
            lastReadAt = SystemClock.elapsedRealtime()
            runCatching { handle(MeshProto.readFromRadio(value)) }.onFailure {
                Log.w(TAG, "bad message from the node", it)
                if (++badCount <= 5) com.rfsentinel.app.util.HwLogs.meshNode.log("Meshtastic node: unreadable message: ${com.rfsentinel.app.util.HwLog.describe(it)}")
            }
            ops.addFirst(Op.Read)
        }
        next()
    }

    private fun handle(m: MeshProto.From) {
        heard?.invoke(m)
        when (m) {
            is MeshProto.From.MyInfo -> myNode = m.nodeNum
            is MeshProto.From.ChannelInfo -> channels[m.index] = m
            is MeshProto.From.ExtNotif -> extNotif = m
            is MeshProto.From.Lora -> {
                hopLimit = if (m.hopLimit in 1..7) m.hopLimit else 3; region = m.region; txEnabled = m.txEnabled; loraRaw = m.raw
                radioName = MeshProto.radioName(m)
                if (region != 0) { needsRegion = false; pendingRegion = 0 }
            }
            is MeshProto.From.ConfigComplete -> {
                if (probeAt > 0) com.rfsentinel.app.util.HwLogs.meshNode.log("Meshtastic node: answered the settings check")
                probeAt = 0L
                refused = 0; quickTries = 0
                address?.let { NodePairing.setForgotten(it, false) }
                configDone()
            }
            is MeshProto.From.Packet -> {
                if (m.from != myNode) { lastAnyHeard = System.currentTimeMillis(); otherCount++ }
                if (m.port == MeshProto.PORT_PRIVATE_APP && (channelIndex < 0 || m.channel == channelIndex)) {
                    otherCount--; gotCount++
                    lastHeard = System.currentTimeMillis()
                    onPacket?.invoke(m.payload)
                    changed()
                }
            }
            is MeshProto.From.Queue -> { queueFree = m.free; if (m.res != 0) { Log.i(TAG, "node queue: ${m.res}, ${m.free} free"); com.rfsentinel.app.util.HwLogs.meshNode.log("Meshtastic node: queue answer ${m.res}, ${m.free} free") } }
            MeshProto.From.Rebooted -> lost("restarted")
            is MeshProto.From.NodeInfo, MeshProto.From.Other -> Unit
        }
    }

    /** Settings read: use the RFSentinel channel, adding it first when it's missing or has another group's key. */
    private fun configDone() {
        val psk = channelPsk ?: return
        if (region == 0) {
            if (pendingRegion != 0) { writeRegion(); return }
            needsRegion = true
            stuck("no LoRa region set - tap to choose yours")
            return
        }
        // Never the primary (0): it's often a whole city's public channel.
        val wanted = ctx?.let { LinkStore.meshSlot(it) } ?: 0
        val ours = MeshSlots.ours(channels.values, psk, wanted)
        val move = if (ours != null && wanted == 0 && !tidied && myNode != 0L) MeshSlots.tidy(channels.values, psk) else null
        if (move != null) {
            tidied = true
            com.rfsentinel.app.util.HwLogs.meshNode.log("Meshtastic node: moving our channel from slot ${move.drop.joinToString()}" + (move.add?.let { " to $it" } ?: ""))
            fun admin(b: ByteArray) = enqueue(Op.Write(MeshProto.packet(myNode, 0, MeshProto.PORT_ADMIN_APP, b, packetId(), 0, MeshProto.PRIORITY_RELIABLE)))
            move.add?.let { admin(MeshProto.setChannel(it, MeshCodec.CHANNEL_NAME, psk)) }
            move.drop.forEach { admin(MeshProto.clearChannel(it)) }
            val g = gatt
            h.postDelayed({ if (gatt === g && g != null && !ready) askConfig() }, 3_000L)
            return
        }
        if (ours != null) {
            channelIndex = ours.index
            ready = true
            restartUntil = 0L
            stages.enter(null)
            retryMs = RETRY_MIN_MS
            setStatus(if (!txEnabled) "Meshtastic node: its LoRa transmit is off" else "Meshtastic node · channel ${ours.index}, encrypted")
            applyQuiet()
            return
        }
        if (channelTries >= 2 || myNode == 0L) {
            stuck("couldn't add the ${MeshCodec.CHANNEL_NAME} channel")
            return
        }
        val slot = MeshSlots.free(channels.values, wanted)
        if (slot == null) {
            stuck(if (wanted > 0) "channel $wanted is in use - pick another slot" else "no free channel - free one in the Meshtastic app")
            return
        }
        channelTries++
        stages.enter("adding the ${MeshCodec.CHANNEL_NAME} channel")
        setStatus("Meshtastic node: adding the ${MeshCodec.CHANNEL_NAME} channel…")
        // Admin message to the node itself (from this phone: no admin key needed); channels change without a restart.
        enqueue(Op.Write(MeshProto.packet(myNode, 0, MeshProto.PORT_ADMIN_APP,
            MeshProto.setChannel(slot, MeshCodec.CHANNEL_NAME, psk), packetId(), 0, MeshProto.PRIORITY_RELIABLE)))
        val g = gatt
        h.postDelayed({ if (gatt === g && g != null && !ready) askConfig() }, 3_000L)
    }

    /**
     * The user picked the node's LoRa [code] ([MeshProto.REGIONS]): written now when the node is connected and has none,
     * else at the next connection. Only ever set on a node without a region; RF Sentinel never changes one.
     */
    fun setRegion(code: Int) = h.post {
        if (code !in MeshProto.REGIONS) return@post
        pendingRegion = code
        com.rfsentinel.app.util.HwLogs.meshNode.log("Meshtastic node: region ${MeshProto.REGIONS[code]} chosen by the user")
        if (ioReady && myNode != 0L && region == 0 && loraRaw != null) writeRegion()
        else { retryMs = RETRY_MIN_MS; connect() }
    }

    private fun writeRegion() {
        val raw = loraRaw ?: return
        val code = pendingRegion
        pendingRegion = 0  // once: a node that doesn't take it asks again, no write loop
        stages.enter("restarting after the region change")
        restartUntil = SystemClock.elapsedRealtime() + RESTART_WAIT_MS
        setStatus("Meshtastic node: setting its LoRa region to ${MeshProto.REGIONS[code]}, it restarts, this can take a minute…")
        enqueue(Op.Write(MeshProto.packet(myNode, 0, MeshProto.PORT_ADMIN_APP, MeshProto.setRegion(raw, code), packetId(), 0, MeshProto.PRIORITY_RELIABLE)))
        // Restarting is the node's answer ([MeshProto.From.Rebooted] reconnects); if it doesn't, read its settings again.
        val g = gatt
        h.postDelayed({ if (gatt === g && g != null && !ready) askConfig() }, 8_000L)
    }

    /** The Sentinel Link screen's "Silence the node's buzzer" changed: done now if the node is connected, else when it is. */
    fun quietChanged() = h.post { if (ready) applyQuiet() }

    /**
     * Silenced: the node's external notification (its buzzer, vibration and LED alerts) is turned off, remembering it was
     * on; not silenced any more: turned back on, only if RF Sentinel turned it off. Every other setting is written back as
     * read. The node saves it and may restart (it reconnects).
     */
    private fun applyQuiet() {
        val c = ctx ?: return
        val node = address ?: return
        val e = extNotif ?: return
        val fields = e.fields ?: return
        if (myNode == 0L) return
        val quiet = LinkStore.meshQuiet(c)
        val turnOn = when {
            quiet && e.enabled -> { LinkStore.setMeshBuzzerWasOn(c, node, true); false }
            !quiet && !e.enabled && LinkStore.meshBuzzerWasOn(c, node) -> { LinkStore.setMeshBuzzerWasOn(c, node, false); true }
            else -> return
        }
        extNotif = MeshProto.From.ExtNotif(fields + (MeshProto.EXTNOTIF_ENABLED to if (turnOn) 1L else 0L))
        Log.i(TAG, "external notification ${if (turnOn) "back on" else "off"}")
        com.rfsentinel.app.util.HwLogs.meshNode.log("Meshtastic node: external notification ${if (turnOn) "back on" else "off"}")
        enqueue(Op.Write(MeshProto.packet(myNode, 0, MeshProto.PORT_ADMIN_APP,
            MeshProto.setExtNotif(fields, turnOn), packetId(), 0, MeshProto.PRIORITY_RELIABLE)))
    }

    private fun stuck(why: String) {
        setupProblem = why
        restartUntil = 0L
        stages.failed(why.substringBefore(" while "))
        setStatus("Meshtastic node: $why")
    }

    private fun packetId(): Long {
        var id = 0L
        while (id == 0L) id = LinkCrypto.randomId() and 0xFFFFFFFFL
        return id
    }

    private fun setStatus(s: String) {
        if (s == status) return
        com.rfsentinel.app.util.HwLogs.meshNode.logStatus("Meshtastic node", s)
        status = s
        changed()
    }
}
