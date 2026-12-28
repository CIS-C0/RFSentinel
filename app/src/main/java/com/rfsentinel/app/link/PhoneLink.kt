package com.rfsentinel.app.link

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.rfsentinel.app.util.Permissions
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Sentinel Link: RF Sentinel phones near each other share what they hear over Bluetooth LE, so every
 * linked phone shows the same devices, radar and map, whichever phone (or its ESP32 board, USB adapter,
 * SDR) heard a device first.
 *
 * No Android pairing: each phone runs a small GATT server and connects to the others as a client. Phones
 * find each other by an advert that only phones of the group can read ([LinkCrypto.groupTag]); everything
 * on a link is end-to-end encrypted with keys from the group key ([LinkCrypto]). A new phone joins by a
 * 6-digit code shown on both screens (see [host] / [join]).
 *
 * All state lives on the "rf-link" thread.
 */
@SuppressLint("MissingPermission") // every entry point checks canUse()
object PhoneLink {
    private const val TAG = "PhoneLink"

    val SERVICE: UUID = UUID.fromString("7c2f5a10-3b6e-4d1a-9f0e-52a1c0d3b7e1")
    /** Written by the phone that connected. */
    private val RX: UUID = UUID.fromString("7c2f5a11-3b6e-4d1a-9f0e-52a1c0d3b7e1")
    /** Notified to the phone that connected. */
    private val TX: UUID = UUID.fromString("7c2f5a12-3b6e-4d1a-9f0e-52a1c0d3b7e1")
    private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    /** Manufacturer id of the link adverts (reserved for tests: no real maker uses it). */
    const val COMPANY = 0xFFFF
    private const val AD_MEMBER = 0xA1
    private const val AD_PAIR = 0xA2
    /** The name of a phone waiting to be linked, in its scan response: another unassigned id, so older versions still read [AD_PAIR]. */
    private const val NAME_COMPANY = 0xFFFE

    private const val MTU = 517
    /** Longest value one write or notification can carry, whatever the MTU (Android refuses longer ones). */
    private const val MAX_PIECE = 512
    private const val MTU_FALLBACK_MS = 2_500L
    private const val SETUP_TIMEOUT_MS = 25_000L
    private const val IDLE_TIMEOUT_MS = 60_000L
    private const val KEEPALIVE_MS = 20_000L
    private const val SEND_STUCK_MS = 15_000L
    /** Refused writes in a row, 100 ms apart, before the link is dropped. */
    private const val WRITE_RETRIES = 600
    private const val MAX_LINKS = 6
    /** Phones connected to this one that haven't proved the group key yet. */
    private const val MAX_STRANGERS = 4
    private const val ADVERT_RETRY_MS = 30_000L
    /** Android has this long to say the Bluetooth service is up. */
    private const val SERVER_UP_MS = 15_000L
    private const val SERVER_FAILED = "Bluetooth link failed to start, trying again. If it stays, turn Bluetooth off and on"
    private const val CLOCK_OFF = "couldn't link, a Sentinel's clock is wrong: set the date and time to automatic on both phones"
    private const val SUMMARY_MS = 10 * 60_000L
    /** More waiting than this and the link is too slow: new batches skip it rather than pile up. */
    private const val MAX_QUEUED_BYTES = 256 * 1024
    private const val PAIR_TIMEOUT_MS = 3 * 60_000L
    private const val PAIR_LIST_MS = 1_000L
    private const val ADVERT_RECHECK_MS = 5_000L
    private const val TICK_MS = 5_000L
    /** Voice parts waiting on one link: two clips. */
    private const val MAX_TALK = 2 * TalkCodec.MAX_PARTS
    private const val MESH_MAX_SKEW_MS = 15 * 60_000L
    /** A Sentinel heard over the mesh this lately is on it: nothing of its is passed on there. Its "still here" comes every 10 minutes. */
    private const val ON_MESH_MS = 20 * 60_000L

    private val thread = HandlerThread("rf-link").apply { start() }
    private val h = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())

    private var ctx: Context? = null
    private var sharing = false
    private var groupKey: ByteArray? = null
    private var meshKey: ByteArray? = null
    private var myId = 0L
    private var names: Map<Long, String> = emptyMap()

    @Volatile private var server: BluetoothGattServer? = null
    private var serverCallback: ServerCallback? = null
    private var serverSince = 0L
    private var serverRetryAt = 0L
    private var serverRetryMs = TICK_MS
    private var advertRetryAt = 0L
    private var watchingBluetooth = false
    private var txChar: BluetoothGattCharacteristic? = null
    private var serverReady = false
    private val serverMtu = HashMap<String, Int>()

    private var advertised: String? = null
    private var advertCallback: AdvertiseCallback? = null
    private var pairTag = ByteArray(0)

    private val links = ArrayList<Link>()
    private val seen = SeenBatches()
    /** Mesh packets (negative numbers) can be played back for [MESH_MAX_SKEW_MS] either way: Bluetooth batches don't push them out. */
    private val seenMesh = SeenBatches(12_000)
    /** Push to talk's packets already taken and passed on, whichever way they came. */
    private val seenVoice = SeenBatches()
    private val talkIn = TalkInbox()
    private var talkOffLogged = false
    private var badVoice = 0
    private fun isNew(b: LinkCodec.Batch) = (if (b.seq < 0) seenMesh else seen).first(b.origin, b.seq)
    /** Sends a packet to the internet relay (the scan service does, off this thread). */
    @Volatile var onGateway: ((ByteArray) -> Unit)? = null
    private var toNet = 0
    private var toMesh = 0
    private val gateway = MeshGateway(
        { p -> if (MqttRelay.ready) onGateway?.let { it(p); if (toNet++ % 100 == 0) log("passed on to the internet relay: $toNet packets so far") } },
        { p -> if (MeshNode.send(p, urgent = false) && toMesh++ % 20 == 0) log("passed on to the mesh: $toMesh packets so far") })
    private val liveRefs = LiveRefs()
    private val counters = CounterGuard({ id -> ctx?.let { LinkStore.lastCounter(it, id) } ?: 0 }, { id, n -> ctx?.let { LinkStore.setLastCounter(it, id, n) } })
    private val policy = LinkPolicy()
    private val backlog = LinkBacklog()
    // For the log's summary line.
    private var summaryAt = 0L
    private var sentCount = 0
    private var gotCount = 0
    private var repeatCount = 0
    private var skipCount = 0
    private var resentCount = 0
    private var badCount = 0
    private var meshReplayed = 0
    private val lastAdvert = ConcurrentHashMap<String, Long>()
    private var tagSlot = Long.MIN_VALUE
    private var groupTags: Map<Int, Long> = emptyMap()
    private var clockLogged = false
    private var problem: String? = null
    private var ticking = false

    private var pairing: Pairing? = null

    /** The status line ("" while Sentinel Link isn't running). */
    @Volatile var status: String = ""
        private set

    /** A Sentinel this phone is linked to now. */
    data class Peer(val id: Long, val name: String, val since: Long)

    @Volatile var linked: List<Peer> = emptyList()
        private set

    /** When each Sentinel was last heard from (directly or relayed), wall clock. */
    val lastHeard = ConcurrentHashMap<Long, Long>()
    /** When each Sentinel was last heard over the mesh (Meshtastic node), and through the internet relay (MQTT). */
    val lastHeardMesh = ConcurrentHashMap<Long, Long>()
    val lastHeardNet = ConcurrentHashMap<Long, Long>()
    /** Mesh packets that came in but were dropped: not this group's (or another version), or sent too long ago. */
    @Volatile var meshForeign = 0; private set
    @Volatile var meshStale = 0; private set

    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }
    private fun changed() = main.post { listeners.forEach { it() } }
    /** [BoardControl] has news for the Sentinel Link screen. */
    fun boardChanged() { changed() }

    /** How a batch came: straight over Bluetooth, through the Meshtastic node, or through the internet relay (MQTT). */
    enum class Path { BLUETOOTH, MESH, NET }

    /** What another Sentinel heard ([LinkCodec.Batch]), that Sentinel's name and how it came; called on the link thread. */
    @Volatile private var onBatch: ((LinkCodec.Batch, String, Path) -> Unit)? = null
    /** Another Sentinel's Watch this place reports ([MeshCodec.sealPlace]), however they came, with its name. */
    @Volatile var onPlace: ((MeshCodec.Message, String, Path) -> Unit)? = null
    /** Another Sentinel's alerts that aren't about a device ([AirNote]). */
    @Volatile var onAir: ((MeshCodec.Message, String, Path) -> Unit)? = null

    fun canUse(context: Context) = Build.VERSION.SDK_INT < 31 ||
        (Permissions.granted(context, android.Manifest.permission.BLUETOOTH_CONNECT) &&
            Permissions.granted(context, android.Manifest.permission.BLUETOOTH_ADVERTISE))

    fun nameOf(id: Long): String = names[id] ?: "Sentinel"

    // ---------------------------------------------------------------- sharing (the scan service)

    /** Takes in what the group sends over the mesh or the internet relay, with Bluetooth sharing on or off. */
    fun listen(context: Context, batches: (LinkCodec.Batch, String, Path) -> Unit) = h.post {
        ctx = context.applicationContext
        onBatch = batches
        loadGroup()
    }

    /** Nothing takes in batches any more (the scan stopped, or every way of linking is off). */
    fun unlisten() = h.post { onBatch = null }

    /** Starts sharing with the group over Bluetooth (scanning started with a group and sharing on). */
    fun start(context: Context, batches: (LinkCodec.Batch, String, Path) -> Unit) {
        h.post {
            ctx = context.applicationContext
            onBatch = batches
            if (sharing) return@post
            sharing = true
            loadGroup()
            ensureServer()
            refreshAdvert()
            startTicking()
            updateStatus()
        }
    }

    fun stop() = h.post {
        if (!sharing) return@post
        sharing = false
        links.filter { !it.pairing }.forEach { close(it, "sharing stopped") }
        backlog.clear()
        refreshAdvert()
        maybeStopServer()
        updateStatus()
    }

    /** The group was joined, left or replaced: links of the old group end. */
    fun groupChanged() = h.post {
        links.filter { !it.pairing }.forEach { close(it, "the group changed") }
        seen.clear(); seenMesh.clear(); policy.clear(); backlog.clear(); clockLogged = false; liveRefs.clear(); gateway.clear()
        seenVoice.clear(); talkIn.clear(); talkOffLogged = false; PushToTalk.clear()
        links.forEach { it.talk.clear() }
        loadGroup()
        stopAdvert() // the slot is the same, the tag isn't: without this the old group's stays on air up to 15 minutes
        refreshAdvert()
        if (sharing && groupKey == null) { sharing = false; maybeStopServer() }
        updateStatus()
    }

    /** The names changed (this phone renamed): tell the linked Sentinels. */
    fun meChanged() = h.post { loadGroup(); links.filter { it.ready }.forEach { sendInfo(it) } }

    /** What this phone heard in the last second, to every linked Sentinel. */
    fun send(b: LinkCodec.Batch) = h.post {
        if (!sharing) return@post
        toAll(backlog.add(b, null, SystemClock.elapsedRealtime()))
    }

    /** Packed only when a Sentinel is linked; one that comes back within a minute gets it from the backlog. */
    private fun toAll(e: LinkBacklog.Entry) = links.filter { it.ready }.forEach {
        if (it.queuedBytes < MAX_QUEUED_BYTES) { sendSealed(it, e.bytes, e); sentCount++ } else skipCount++
    }

    /**
     * Which external hardware runs here ([MeshCodec.sealHardware]), Watch this place's reports ([MeshCodec.sealPlace]),
     * alerts ([MeshCodec.sealAir]) or a board's command, to every linked Sentinel.
     */
    fun sendHardware(packet: ByteArray) = h.post {
        if (!sharing) return@post
        toAll(backlog.add(null, byteArrayOf(LinkCodec.HARDWARE.toByte()) + packet, SystemClock.elapsedRealtime()))
    }

    /** A clip's sealed parts ([MeshCodec.sealVoice]) to every linked Sentinel. */
    fun sendVoice(packets: List<ByteArray>) = h.post {
        if (sharing) links.filter { it.ready }.forEach { l -> packets.forEach { talk(l, it) } }
    }

    /** Voice waits until the link has nothing else to send ([pump]): it never holds up what was detected. */
    private fun talk(l: Link, packet: ByteArray) {
        if (l.talk.size >= MAX_TALK) { if (!l.talkFull) log("link ${l.number} is too slow for voice, parts skipped"); l.talkFull = true; return }
        l.talkFull = false
        l.talk.addLast(packet)
        pump(l)
    }

    /** A part of a clip, over Bluetooth ([from]), the internet relay ([viaNet]) or the mesh: passed on once to the others linked here, then put together. */
    private fun voiceIn(packet: ByteArray, from: Link?, viaNet: Boolean = false) {
        val c = ctx ?: return
        val p = meshKey?.let { MeshCodec.openVoice(it, packet) } ?: run {
            if (badVoice++ % 100 == 0) log("a voice packet of another group or version ($badVoice so far)")
            return
        }
        if (p.origin == myId) return
        val now = System.currentTimeMillis()
        if (kotlin.math.abs(now - p.time) > MESH_MAX_SKEW_MS) {
            if (meshStale++ % 100 == 0) log("a voice packet ${(now - p.time) / 60_000} min old by this phone's clock, dropped")
            return
        }
        if (!seenVoice.first(p.origin, p.counter)) return
        lastHeard[p.origin] = now
        if (from == null) (if (viaNet) lastHeardNet else lastHeardMesh)[p.origin] = now
        links.filter { it !== from && it.ready && it.peer?.id != p.origin }.forEach { talk(it, packet) }
        if (!viaNet && MqttRelay.ready) onGateway?.invoke(packet)
        if (!LinkStore.talkOn(c)) {
            if (!talkOffLogged) log("voice came in, but push to talk is off here")
            talkOffLogged = true
            return
        }
        talkOffLogged = false
        val clip = talkIn.add(p, SystemClock.elapsedRealtime())
        if (clip != null) { log("a voice clip came in whole, ${clip.ms} ms"); PushToTalk.received(c, nameOf(clip.origin), clip) }
        else h.postDelayed(::lateVoice, TalkInbox.waitMs(p.mesh) + 100L)
    }

    /** Clips whose last parts never came: played as they are when enough did. */
    private fun lateVoice() {
        val c = ctx ?: return
        for ((clip, enough) in talkIn.late(SystemClock.elapsedRealtime())) {
            log("a voice clip came in with ${clip.parts.count { it != null }} of ${clip.parts.size} parts" + if (enough) "" else ", dropped")
            if (enough && LinkStore.talkOn(c)) PushToTalk.received(c, nameOf(clip.origin), clip)
        }
    }

    /**
     * A scan result from the scan service: true for a Sentinel Link advert (handled here, not a device to list).
     * Called on the scan's thread.
     */
    fun onScanResult(r: ScanResult): Boolean {
        val d = r.scanRecord?.getManufacturerSpecificData(COMPANY) ?: return false
        val type = d.firstOrNull()?.toInt()?.and(0xFF) ?: return false
        if (!(type == AD_MEMBER && d.size == 9) && !(type == AD_PAIR && d.size == 5)) return false
        if (type == AD_MEMBER) {
            val addr = r.device.address
            val now = SystemClock.elapsedRealtime()
            val last = lastAdvert[addr]
            if (last == null || now - last >= ADVERT_RECHECK_MS) {
                lastAdvert[addr] = now
                if (lastAdvert.size > 500) lastAdvert.entries.removeAll { now - it.value > 60_000L }
                h.post { onMemberAdvert(r.device, d) }
            }
        }
        return true
    }

    private fun loadGroup() {
        val c = ctx ?: return
        groupKey = LinkStore.groupKey(c)
        meshKey = groupKey?.let { MeshCodec.messageKey(it) }
        myId = LinkStore.myId(c)
        names = LinkStore.members(c).associate { it.id to it.name }
        tagSlot = Long.MIN_VALUE
    }

    private fun startTicking() {
        if (ticking) return
        ticking = true
        watchBluetooth()
        h.postDelayed(::tick, TICK_MS)
    }

    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        for (l in links.toList()) {
            when {
                !l.ready && !l.pairing && now - l.createdAt > SETUP_TIMEOUT_MS -> close(l, if (l.open) "no proof of the group in time" else "Bluetooth didn't connect in time")
                now - l.lastRx > IDLE_TIMEOUT_MS && !l.pairing -> close(l, "nothing heard for ${IDLE_TIMEOUT_MS / 1000} s")
                l.busy && now - l.busySince > SEND_STUCK_MS -> close(l, "a message didn't go out in ${SEND_STUCK_MS / 1000} s")
                l.ready && now - l.lastTx > KEEPALIVE_MS -> sendInfo(l)
            }
        }
        if (server != null && (ctx?.let { canUse(it) } != true || adapter()?.isEnabled != true)) bluetoothGone()
        // Android never said the service is up: open the server again.
        if (server != null && !serverReady && now - serverSince > SERVER_UP_MS) { log("the Bluetooth service didn't start, trying again"); serverFailed(); updateStatus() }
        // Bluetooth turned on or "Nearby devices" allowed since: start now.
        if (sharing && server == null && now >= serverRetryAt) { ensureServer(); updateStatus() }
        if (now - summaryAt >= SUMMARY_MS) {
            if (summaryAt > 0 && sentCount + gotCount + repeatCount + skipCount + resentCount + badCount > 0)
                log("last ${SUMMARY_MS / 60_000} min: ${links.count { it.ready }} linked, sent $sentCount, sent after a gap $resentCount, " +
                    "got $gotCount, $repeatCount came twice, $skipCount skipped (link too slow), $badCount unreadable")
            summaryAt = now; sentCount = 0; gotCount = 0; repeatCount = 0; skipCount = 0; resentCount = 0; badCount = 0
        }
        refreshAdvert()
        if (sharing || pairing != null || links.isNotEmpty()) h.postDelayed(::tick, TICK_MS) else ticking = false
    }

    private fun updateStatus() {
        val peers = links.filter { it.ready }.mapNotNull { l -> l.peer?.let { Peer(it.id, it.name, l.readyAt) } }
            .groupBy { it.id }.map { (_, v) -> v.minBy { it.since } }
        linked = peers
        val n = peers.size
        status = when {
            !sharing -> ""
            problem != null && (n == 0 || server == null) -> "Sentinel Link: $problem"
            n == 0 -> "Sentinel Link · waiting for Sentinels"
            else -> "Sentinel Link · $n Sentinel${if (n == 1) "" else "s"} linked"
        }
        // The count is a number, so this logs problems and "waiting" / "linked", not every phone coming and going.
        com.rfsentinel.app.util.HwLogs.link.logStatus("Sentinel Link", status)
        changed()
    }

    private fun adapter() = ctx?.getSystemService(BluetoothManager::class.java)?.adapter

    // ---------------------------------------------------------------- GATT server

    private fun ensureServer() {
        val c = ctx ?: return
        if (server != null) return
        if (!canUse(c)) { problem = "allow \"Nearby devices\" to link Sentinels"; return }
        val adapter = adapter()
        if (adapter == null || !adapter.isEnabled) { problem = "Bluetooth is off, turn it on to link"; return }
        if (problem != SERVER_FAILED) problem = null // that one stays until Android says the service is up
        val cb = ServerCallback()
        val s = runCatching { c.getSystemService(BluetoothManager::class.java)?.openGattServer(c, cb) }.getOrNull()
        if (s == null) { serverFailed(); return }
        val svc = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val rx = BluetoothGattCharacteristic(RX, BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE)
        val tx = BluetoothGattCharacteristic(TX, BluetoothGattCharacteristic.PROPERTY_NOTIFY, BluetoothGattCharacteristic.PERMISSION_READ)
        tx.addDescriptor(BluetoothGattDescriptor(CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        svc.addCharacteristic(rx); svc.addCharacteristic(tx)
        server = s
        serverCallback = cb
        serverSince = SystemClock.elapsedRealtime()
        txChar = tx
        serverReady = false
        if (runCatching { s.addService(svc) }.getOrDefault(false).not()) serverFailed()
    }

    /** Tried again later and later, up to every minute. */
    private fun serverFailed() {
        problem = SERVER_FAILED
        serverRetryAt = SystemClock.elapsedRealtime() + serverRetryMs
        serverRetryMs = (serverRetryMs * 2).coerceAtMost(60_000L)
        stopServer()
    }

    /**
     * Bluetooth went off (or its permission did): Android drops the server, the adverts and every connection without
     * always saying so. All of it goes, so the next tick starts over once Bluetooth is back.
     */
    private fun bluetoothGone() {
        log("Bluetooth went off")
        pairing?.let { endPairing(it, "Bluetooth went off: turn it on and try again") }
        links.toList().forEach { close(it, "Bluetooth went off") }
        stopServer()
        policy.clear()
        serverRetryAt = 0L; serverRetryMs = TICK_MS; advertRetryAt = 0L
        updateStatus()
    }

    /** Off and straight back on between two ticks looks like nothing happened, but the server is gone. */
    private fun watchBluetooth() {
        val c = ctx ?: return
        if (watchingBluetooth) return
        watchingBluetooth = true
        onBluetoothOff(c, h) { if (server != null || links.isNotEmpty() || pairing != null) bluetoothGone() }
    }

    /** Runs [block] on [on] each time Bluetooth goes off, for as long as the app lives. */
    internal fun onBluetoothOff(c: Context, on: Handler, block: () -> Unit) {
        val off = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context, i: android.content.Intent) {
                if (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) == BluetoothAdapter.STATE_OFF) block()
            }
        }
        androidx.core.content.ContextCompat.registerReceiver(c, off, android.content.IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), null, on,
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun stopServer() {
        stopAdvert()
        runCatching { server?.close() }
        server = null; serverCallback = null; txChar = null; serverReady = false
        serverMtu.clear()
    }

    private fun log(s: String) = com.rfsentinel.app.util.HwLogs.link.log("Sentinel Link: $s")

    private fun maybeStopServer() {
        if (sharing || pairing != null) return
        links.toList().forEach { close(it, "nothing to share") }
        stopServer()
    }

    private fun serverLink(device: BluetoothDevice, create: Boolean): ServerLink? {
        links.firstOrNull { it is ServerLink && it.address == device.address }?.let { return it as ServerLink }
        if (!create || server == null) return null
        // Phones that proved nothing yet can't take the places of the group's.
        if (links.count { it.ready } >= MAX_LINKS + 2 || links.count { !it.isClient && !it.ready } >= MAX_STRANGERS) return null
        return ServerLink(device).also { l ->
            serverMtu[device.address]?.let { l.payload = piece(it) }
            links += l
        }
    }

    private class ServerCallback : BluetoothGattServerCallback() {
        /** False once this server was closed: its late callbacks aren't about the one running now. */
        private val current get() = serverCallback === this
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            h.post {
                if (!current) return@post
                serverReady = status == BluetoothGatt.GATT_SUCCESS
                if (!serverReady) serverFailed()
                else { serverRetryMs = TICK_MS; if (problem == SERVER_FAILED) problem = null }
                refreshAdvert(); updateStatus()
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) h.post {
                if (!current) return@post
                serverMtu.remove(device.address)
                serverLink(device, false)?.let { close(it, "disconnected, status $status", cancel = false) }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            h.post {
                if (!current) return@post
                serverMtu[device.address] = mtu
                serverLink(device, false)?.payload = piece(mtu)
            }
        }

        override fun onDescriptorWriteRequest(device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
                                              preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?) {
            val ok = descriptor.uuid == CCCD && !preparedWrite
            if (ok) h.post {
                if (!current) return@post
                val on = value?.firstOrNull()?.toInt() == 1
                // It subscribes again on the same connection (its app restarted): a new session, not the old one's keys.
                if (on) serverLink(device, false)?.takeIf { it.open }?.let { close(it, "the other phone started over", cancel = false) }
                val l = serverLink(device, true) ?: return@post
                l.open = on
                pump(l)
            }
            if (responseNeeded) runCatching {
                server?.sendResponse(device, requestId, if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, offset, value)
            }
        }

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor) {
            runCatching { server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, byteArrayOf(0, 0)) }
        }

        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic) {
            runCatching { server?.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, 0, null) }
        }

        override fun onCharacteristicWriteRequest(device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
                                                  preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?) {
            val ok = characteristic.uuid == RX && !preparedWrite && offset == 0 && value != null
            // Queued before answering: the next piece is only written after the answer, so pieces stay in order.
            if (ok) h.post { if (current) serverLink(device, true)?.let { onData(it, value!!) } }
            if (responseNeeded) runCatching {
                server?.sendResponse(device, requestId, if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, 0, null)
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            // A piece that didn't go out breaks the message it belongs to: start the link over.
            h.post { if (current) serverLink(device, false)?.let { if (status == BluetoothGatt.GATT_SUCCESS) onSent(it) else close(it, "a message was refused, status $status") } }
        }
    }

    // ---------------------------------------------------------------- adverts

    private fun refreshAdvert() {
        val gk = groupKey
        val now = System.currentTimeMillis()
        val want: Pair<String, ByteArray>? = when {
            server == null || !serverReady -> null
            hosting() -> "pair" to (byteArrayOf(AD_PAIR.toByte()) + pairTag)
            sharing && gk != null -> {
                val slot = LinkCrypto.slot(now)
                "member $slot" to (byteArrayOf(AD_MEMBER.toByte()) + LinkCrypto.groupTag(gk, slot) + LinkCrypto.nodeTag(gk, slot, myId))
            }
            else -> null
        }
        if (want?.first == advertised) return
        stopAdvert()
        if (want == null || (!hosting() && SystemClock.elapsedRealtime() < advertRetryAt)) return
        val advertiser = runCatching { adapter()?.bluetoothLeAdvertiser }.getOrNull() ?: return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(if (hosting()) AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY else AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        // No name, no services: only the tag, meaningless without the group key. While its owner lets a phone join, the name
        // given here goes in the answer to a scan, for the other phone's list.
        val data = AdvertiseData.Builder().setIncludeDeviceName(false).setIncludeTxPowerLevel(false)
            .addManufacturerData(COMPANY, want.second).build()
        val name = ctx?.takeIf { hosting() }?.let { MeshCodec.utf8(LinkStore.myName(it), PairList.NAME_MAX) }
            ?.let { AdvertiseData.Builder().addManufacturerData(NAME_COMPANY, it).build() }
        val cb = object : AdvertiseCallback() {
            override fun onStartFailure(errorCode: Int) {
                h.post {
                    if (advertCallback !== this) return@post
                    Log.w(TAG, "advertising failed: $errorCode")
                    com.rfsentinel.app.util.HwLogs.link.log("Sentinel Link: Bluetooth advertising failed ($errorCode)")
                    advertised = null; advertCallback = null
                    advertRetryAt = SystemClock.elapsedRealtime() + ADVERT_RETRY_MS
                    pairing?.takeIf { hosting() }?.let { endPairing(it, "This phone can't advertise over Bluetooth ($errorCode)"); return@post }
                    problem = "this phone can't be found by other Sentinels (advertising failed), turn Bluetooth off and on"
                    updateStatus()
                }
            }
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                h.post { if (advertCallback === this && problem?.contains("advertising") == true) { problem = null; updateStatus() } }
            }
        }
        try {
            advertiser.startAdvertising(settings, data, name, cb)
            advertCallback = cb
            advertised = want.first
        } catch (e: Exception) {
            advertRetryAt = SystemClock.elapsedRealtime() + ADVERT_RETRY_MS
            log("Bluetooth advertising unavailable: ${e.javaClass.simpleName}")
        }
    }

    /** Waiting for a phone to join: only then does this one show up in "Join a Sentinel" lists. */
    private fun hosting() = pairing?.let { it.host && it.link == null } == true

    private fun stopAdvert() {
        val cb = advertCallback ?: return
        runCatching { adapter()?.bluetoothLeAdvertiser?.stopAdvertising(cb) }
        advertCallback = null
        advertised = null
    }

    /** Which Sentinel of the group sent this advert: (true, id) for a known one, (true, null) for one not met yet. */
    private fun identify(d: ByteArray): Pair<Boolean, Long?> {
        val gk = groupKey ?: return false to null
        val slot = LinkCrypto.slot(System.currentTimeMillis())
        if (slot != tagSlot) {
            tagSlot = slot
            groupTags = LinkCrypto.groupSlots(gk, slot)
        }
        val s = groupTags[java.nio.ByteBuffer.wrap(d, 1, 4).int] ?: return false to null
        if (kotlin.math.abs(s - slot) > 1) { clockOff((s - slot) * LinkCrypto.SLOT_MS / 60_000); return false to null }
        val n = d.copyOfRange(5, 9)
        return true to names.keys.firstOrNull { LinkCrypto.nodeTag(gk, s, it).contentEquals(n) }
    }

    /** One of ours, but its tag is of another time: said, not answered (an advert played back later would look the same). */
    private fun clockOff(minutes: Long) {
        if (!clockLogged) {
            clockLogged = true
            log("a Sentinel's clock is about ${kotlin.math.abs(minutes)} min ${if (minutes > 0) "ahead of" else "behind"} this phone's, not linking")
        }
        if (problem == null) { problem = CLOCK_OFF; updateStatus() }
    }

    private fun onMemberAdvert(device: BluetoothDevice, d: ByteArray) {
        if (!sharing || server == null) return
        val (ours, id) = identify(d)
        if (!ours || id == myId) return
        val now = SystemClock.elapsedRealtime()
        if (id != null) links.filter { it.ready && it.peer?.id == id && LinkPolicy.stale(it.lastRx, now) }
            .forEach { close(it, "silent though its phone is in range") }
        if (id != null && links.any { it.ready && it.peer?.id == id }) return
        if (links.any { it.address == device.address }) return
        if (links.count { !it.pairing && (it.ready || it.isClient) } >= MAX_LINKS) return
        if (!policy.connect(myId, id, device.address, now)) return
        connect(device, pairing = false)
    }

    // ---------------------------------------------------------------- links

    /** Part of a message to write; [last]: with it, all of that message went out. */
    private class Piece(val bytes: ByteArray, val last: LinkBacklog.Entry?)
    /** Links have no name in the log, only a number. */
    private var linkCount = 0

    private abstract class Link(val address: String) {
        var pairing = false
        var open = false
        var ready = false
        var readyAt = 0L
        var closed = false
        var peer: LinkCodec.Member? = null
        val reasm by lazy { LinkFrames.Reassembler(if (isClient) LinkFrames.MAX_FRAME else LinkFrames.MAX_STRANGER_FRAME) }
        var payload = 20
        val number = ++linkCount
        val queue = ArrayDeque<Piece>()
        var sending: Piece? = null
        var queuedBytes = 0
        /** Voice packets, sent one at a time while [queue] is empty. */
        val talk = ArrayDeque<ByteArray>()
        var talkFull = false
        var busy = false
        var busySince = 0L
        var refused = 0
        var retrying = false
        var closeWhenDrained = false
        val createdAt = SystemClock.elapsedRealtime()
        var lastRx = createdAt
        var lastTx = createdAt
        // Session.
        val nonce = LinkCrypto.random(LinkCrypto.NONCE_BYTES)
        var txKey: ByteArray? = null
        var rxKey: ByteArray? = null
        var txCounter = 0L
        var rxCounter = -1L
        abstract val isClient: Boolean
        /** Starts sending one piece; false when the radio can't take it now. */
        abstract fun write(chunk: ByteArray): Boolean
        abstract fun disconnect(cancel: Boolean)
    }

    private class ServerLink(val device: BluetoothDevice) : Link(device.address) {
        override val isClient = false
        override fun write(chunk: ByteArray): Boolean {
            val s = server ?: return false
            val c = txChar ?: return false
            return runCatching {
                if (Build.VERSION.SDK_INT >= 33) s.notifyCharacteristicChanged(device, c, false, chunk) == BluetoothStatusCodes.SUCCESS
                else {
                    @Suppress("DEPRECATION") c.value = chunk
                    @Suppress("DEPRECATION") s.notifyCharacteristicChanged(device, c, false)
                }
            }.getOrDefault(false)
        }
        override fun disconnect(cancel: Boolean) {
            // Not while this phone is also the client on the same connection: that would end both.
            if (cancel && links.none { it is ClientLink && it.address == address }) runCatching { server?.cancelConnection(device) }
        }
    }

    private class ClientLink(val device: BluetoothDevice) : Link(device.address) {
        override val isClient = true
        var gatt: BluetoothGatt? = null
        var rx: BluetoothGattCharacteristic? = null
        var discovering = false
        override fun write(chunk: ByteArray): Boolean {
            val g = gatt ?: return false
            val c = rx ?: return false
            return runCatching {
                if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(c, chunk, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
                else {
                    c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    @Suppress("DEPRECATION") c.value = chunk
                    @Suppress("DEPRECATION") g.writeCharacteristic(c)
                }
            }.getOrDefault(false)
        }
        override fun disconnect(cancel: Boolean) {
            val g = gatt ?: return
            gatt = null
            runCatching { g.disconnect() }
            runCatching { g.close() }
        }
    }

    private fun connect(device: BluetoothDevice, pairing: Boolean): ClientLink? {
        val c = ctx ?: return null
        val l = ClientLink(device).also { it.pairing = pairing }
        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                h.post {
                    if (l.closed || l.gatt !== g) { if (l.gatt !== g) runCatching { g.close() }; return@post }
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        if (!g.requestMtu(MTU)) discover(l, g)
                        else h.postDelayed({ if (l.gatt === g) discover(l, g) }, MTU_FALLBACK_MS)
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) close(l, "disconnected, status $status", cancel = false)
                }
            }
            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                h.post { if (l.gatt === g) { if (status == BluetoothGatt.GATT_SUCCESS) l.payload = piece(mtu); discover(l, g) } }
            }
            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                h.post {
                    if (l.gatt !== g) return@post
                    val svc = g.getService(SERVICE)
                    val rx = svc?.getCharacteristic(RX)
                    val tx = svc?.getCharacteristic(TX)
                    val cccd = tx?.getDescriptor(CCCD)
                    if (rx == null || cccd == null) { close(l, "its Sentinel Link service isn't there, status $status"); return@post }
                    l.rx = rx
                    g.setCharacteristicNotification(tx, true)
                    val ok = runCatching {
                        if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
                        else {
                            @Suppress("DEPRECATION") cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            @Suppress("DEPRECATION") g.writeDescriptor(cccd)
                        }
                    }.getOrDefault(false)
                    if (!ok) close(l, "Android refused to subscribe")
                }
            }
            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
                h.post {
                    if (l.gatt !== g) return@post
                    if (status != BluetoothGatt.GATT_SUCCESS) { close(l, "subscribing refused, status $status"); return@post }
                    l.open = true
                    onClientOpen(l)
                }
            }
            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                h.post {
                    if (l.gatt !== g) return@post
                    if (status != BluetoothGatt.GATT_SUCCESS) close(l, "a message was refused, status $status") else onSent(l)
                }
            }
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
                if (c.uuid == TX) h.post { if (l.gatt === g) onData(l, value) }
            }
            @Deprecated("Android 12 and older")
            @Suppress("DEPRECATION")
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
                if (Build.VERSION.SDK_INT >= 33 || c.uuid != TX) return
                val v = c.value?.copyOf() ?: return
                h.post { if (l.gatt === g) onData(l, v) }
            }
        }
        val g = runCatching { device.connectGatt(c, false, cb, BluetoothDevice.TRANSPORT_LE) }.getOrNull()
            ?: run { log("Android refused to connect"); return null }
        l.gatt = g
        links += l
        startTicking()
        return l
    }

    /** How much of a message fits in one piece at this MTU: 3 bytes go to the header, and never more than 512. */
    private fun piece(mtu: Int) = (mtu - 3).coerceIn(20, MAX_PIECE)

    private fun discover(l: ClientLink, g: BluetoothGatt) {
        if (l.discovering) return
        l.discovering = true
        if (!g.discoverServices()) close(l, "Android refused to look at its services")
    }

    private fun opener(l: Link) = if (l.isClient) "opened here" else "opened by the other phone"

    private fun close(l: Link, why: String, cancel: Boolean = true) {
        if (l.closed) return
        l.closed = true
        val took = SystemClock.elapsedRealtime() - l.createdAt
        log(when {
            l.ready -> "link ${l.number} ended after ${took / 1000} s: $why" + (if (l.queue.isEmpty()) "" else ", ${l.queuedBytes} bytes not sent") +
                if (l.talk.isEmpty()) "" else ", ${l.talk.size} parts of voice not sent"
            l.pairing -> "linking connection ${l.number} ended: $why"
            else -> "connection ${l.number}, ${opener(l)}, failed after $took ms: $why"
        })
        if (l.ready) l.peer?.let { backlog.dropped(it.id, l.lastRx) }
        links.remove(l)
        l.disconnect(cancel)
        val p = pairing
        if (p != null && p.link === l && !p.done) endPairing(p, "Lost the other phone")
        if (l.ready) updateStatus()
    }

    private fun send(l: Link, payload: ByteArray, entry: LinkBacklog.Entry? = null) {
        if (l.closed) return
        val pieces = LinkFrames.chunks(LinkFrames.frame(payload), l.payload)
        pieces.forEachIndexed { i, p -> l.queue.addLast(Piece(p, entry.takeIf { i == pieces.lastIndex })); l.queuedBytes += p.size }
        pump(l)
    }

    private fun pump(l: Link) {
        if (l.busy || l.retrying || !l.open || l.closed) return
        val next = l.queue.firstOrNull()
        if (next == null) {
            l.talk.removeFirstOrNull()?.let { sendSealed(l, byteArrayOf(LinkCodec.VOICE.toByte()) + it); return }
            if (l.closeWhenDrained) h.postDelayed({ close(l, "done") }, 1_500L)
            return
        }
        if (l.write(next.bytes)) {
            l.queue.removeFirst()
            l.queuedBytes -= next.bytes.size
            l.sending = next
            l.busy = true
            l.busySince = SystemClock.elapsedRealtime()
            l.refused = 0
        } else if (++l.refused >= WRITE_RETRIES) {
            close(l, "Android refused every write for a minute") // the stack refuses every write: without this the link retries for ever
        } else {
            // One retry waiting at a time: each new batch would start another chain and use up the tries.
            l.retrying = true
            h.postDelayed({ l.retrying = false; pump(l) }, 100L)
        }
    }

    private fun onSent(l: Link) {
        l.busy = false
        l.lastTx = SystemClock.elapsedRealtime()
        l.peer?.let { l.sending?.last?.taken?.put(it.id, l.lastTx) }
        l.sending = null
        pump(l)
    }

    private fun onData(l: Link, chunk: ByteArray) {
        if (l.closed) return
        l.lastRx = SystemClock.elapsedRealtime()
        val messages = try { l.reasm.feed(chunk) } catch (e: Exception) { close(l, "a broken message"); return }
        for (m in messages) {
            if (l.closed) return
            try { handle(l, m) } catch (e: Exception) { Log.w(TAG, "bad message", e); close(l, "bad message, ${com.rfsentinel.app.util.HwLog.describe(e)}"); return }
        }
    }

    private fun handle(l: Link, m: ByteArray) {
        when (m[0].toInt() and 0xFF) {
            LinkCodec.PAIR_HELLO -> hostPairHello(l, m)
            LinkCodec.PAIR_REPLY, LinkCodec.PAIR_COMMIT, LinkCodec.PAIR_NONCE, LinkCodec.PAIR_OPEN -> pairStep(l, m)
            LinkCodec.PAIR_CONFIRM -> hostPairConfirm(l, m)
            LinkCodec.PAIR_GROUP -> joinerPairGroup(l, m)
            LinkCodec.PAIR_CANCEL -> pairing?.takeIf { it.link === l }?.let { endPairing(it, "The other phone cancelled") } ?: close(l, "the other phone isn't linking")
            LinkCodec.HELLO -> serverHello(l, m)
            LinkCodec.HELLO_REPLY -> clientHelloReply(l, m)
            LinkCodec.SEALED -> sealedIn(l, m)
        }
    }

    // ---------------------------------------------------------------- linked Sentinels

    private fun onClientOpen(l: ClientLink) {
        if (l.pairing) { joinerOpen(l); return }
        val gk = groupKey ?: run { close(l, "no group"); return }
        send(l, LinkCodec.hello(LinkCodec.HELLO, l.nonce, LinkCrypto.proof(gk, "c", l.nonce)))
    }

    private fun serverHello(l: Link, m: ByteArray) {
        val gk = groupKey
        if (l.isClient || l.txKey != null || gk == null || !sharing) { close(l, "a hello out of turn"); return }
        val (nc, proof) = LinkCodec.readHello(m)
        if (!MessageDigest.isEqual(proof, LinkCrypto.proof(gk, "c", nc))) { close(l, "not of this group"); return }
        send(l, LinkCodec.hello(LinkCodec.HELLO_REPLY, l.nonce, LinkCrypto.proof(gk, "s", nc, l.nonce)))
        l.txKey = LinkCrypto.sessionKey(gk, nc, l.nonce, toServer = false)
        l.rxKey = LinkCrypto.sessionKey(gk, nc, l.nonce, toServer = true)
        l.reasm.maxFrame = LinkFrames.MAX_FRAME
        sendInfo(l)
    }

    private fun clientHelloReply(l: Link, m: ByteArray) {
        val gk = groupKey
        if (!l.isClient || l.txKey != null || gk == null) { close(l, "a hello out of turn"); return }
        val (ns, proof) = LinkCodec.readHello(m)
        if (!MessageDigest.isEqual(proof, LinkCrypto.proof(gk, "s", l.nonce, ns))) { close(l, "not of this group"); return }
        l.txKey = LinkCrypto.sessionKey(gk, l.nonce, ns, toServer = true)
        l.rxKey = LinkCrypto.sessionKey(gk, l.nonce, ns, toServer = false)
        sendInfo(l)
    }

    private fun sendSealed(l: Link, inner: ByteArray, entry: LinkBacklog.Entry? = null) {
        val key = l.txKey ?: return
        val c = l.txCounter++
        send(l, LinkCodec.sealed(c, LinkCrypto.seal(key, c, inner)), entry)
    }

    private fun sendInfo(l: Link) {
        val c = ctx ?: return
        sendSealed(l, LinkCodec.info(LinkStore.me(c), LinkStore.members(c)))
        l.lastTx = SystemClock.elapsedRealtime()
    }

    private fun sealedIn(l: Link, m: ByteArray) {
        val key = l.rxKey ?: run { close(l, "a sealed message before the hello"); return }
        val (counter, data) = LinkCodec.readSealed(m)
        if (counter <= l.rxCounter) { close(l, "a message came twice"); return }
        val plain = LinkCrypto.open(key, counter, data) ?: run { close(l, "a message that doesn't open"); return }
        l.rxCounter = counter
        when (plain[0].toInt() and 0xFF) {
            LinkCodec.INFO -> onInfo(l, plain)
            LinkCodec.BATCH -> onBatchIn(l, plain)
            LinkCodec.VOICE -> voiceIn(plain.copyOfRange(1, plain.size), l)
            LinkCodec.HARDWARE -> packetIn(plain.copyOfRange(1, plain.size), Path.BLUETOOTH, l)
        }
    }

    private fun onInfo(l: Link, plain: ByteArray) {
        val c = ctx ?: return
        val (them, known) = LinkCodec.readInfo(plain)
        if (them.id == myId || them.id == 0L) { close(l, "the other phone has this one's id"); return }
        val renamed = l.peer?.name != them.name
        l.peer = them
        lastHeard[them.id] = System.currentTimeMillis()
        if (LinkStore.addMembers(c, listOf(them) + known)) names = LinkStore.members(c).associate { it.id to it.name }
        if (!l.ready) {
            l.ready = true
            l.readyAt = System.currentTimeMillis()
            log("link ${l.number} up in ${SystemClock.elapsedRealtime() - l.createdAt} ms, ${opener(l)}")
            keepOneLink(l)
            links.firstOrNull { it.ready && it.peer?.id == them.id }?.let { policy.linked(them.id, it.address, it.isClient) }
            if (problem == CLOCK_OFF) problem = null
            if (!l.closed) for (e in backlog.missed(them.id, SystemClock.elapsedRealtime())) {
                if (l.queuedBytes > MAX_QUEUED_BYTES / 2) break
                sendSealed(l, e.bytes, e)
                resentCount++
            }
            updateStatus()
        } else if (renamed) updateStatus()
    }

    /** One link per Sentinel ([LinkPolicy.newStays]). */
    private fun keepOneLink(l: Link) {
        val id = l.peer?.id ?: return
        val now = SystemClock.elapsedRealtime()
        for (other in links.filter { it !== l && it.ready && it.peer?.id == id }) {
            val stays = LinkPolicy.newStays(myId, id, l.isClient, other.isClient, other.lastRx, now)
            close(if (stays) other else l, "two links to the same Sentinel", cancel = false)
            if (!stays) return
        }
    }

    private fun onBatchIn(l: Link, plain: ByteArray) {
        val b = LinkCodec.readBatch(plain) ?: run { badCount++; return }
        if (b.origin == myId) return
        if (!isNew(b)) { repeatCount++; return }
        gotCount++
        lastHeard[b.origin] = System.currentTimeMillis()
        l.peer?.id?.let { lastHeard[it] = System.currentTimeMillis() }
        onBatch?.invoke(b, nameOf(b.origin), Path.BLUETOOTH)
        relay(b, l)
    }

    /** Passes [b] on to the other linked Sentinels, up to [LinkCodec.MAX_HOPS] times. */
    private fun relay(b: LinkCodec.Batch, from: Link?) {
        if (b.hops >= LinkCodec.MAX_HOPS) return
        val targets = links.filter { it !== from && it.ready && it.peer?.id != b.origin && it.queuedBytes < MAX_QUEUED_BYTES }
        if (targets.isEmpty()) return
        val bytes = LinkCodec.batch(b.relayed())
        targets.forEach { sendSealed(it, bytes) }
    }

    /**
     * A packet from the Meshtastic node: what a Sentinel far away heard. Shown like a Bluetooth one and passed on
     * to the Sentinels linked here over Bluetooth (each one shows it once, whichever way it arrives first).
     */
    fun meshIn(payload: ByteArray, viaNet: Boolean = false) {
        // Anyone can publish on a broker: no Sentinel packet is longer, and a flood isn't piled up in memory.
        if (payload.size > MeshProto.MAX_PAYLOAD && !(viaNet && MeshCodec.isVoice(payload)) || meshWaiting.get() >= MAX_MESH_WAITING) return
        meshWaiting.incrementAndGet()
        h.post { meshWaiting.decrementAndGet(); packetIn(payload, if (viaNet) Path.NET else Path.MESH, null) }
    }
    private const val MAX_MESH_WAITING = 500
    private val meshWaiting = java.util.concurrent.atomic.AtomicInteger()

    /** A command for a board that came over the internet or Bluetooth: on to the mesh, where the board hears it. */
    private fun commandIn(key: ByteArray, payload: ByteArray, path: Path): Boolean {
        val (origin, counter, time) = MeshCodec.openCommand(key, payload) ?: return false
        if (origin == myId || path == Path.MESH || kotlin.math.abs(System.currentTimeMillis() - time) > MESH_MAX_SKEW_MS) return true
        if (!gateway.take(origin, counter, path, payload)) return true
        if (MeshNode.send(payload, urgent = true)) log("a command for a board passed on to the mesh")
        return true
    }

    /** A sealed packet from the mesh, the internet relay or a phone linked over Bluetooth ([from]). */
    private fun packetIn(payload: ByteArray, path: Path, from: Link?) {
        if (onBatch == null) return
        val viaNet = path == Path.NET
        val key = meshKey ?: return
        if (MeshCodec.isVoice(payload)) { voiceIn(payload, from, viaNet); return }
        if (commandIn(key, payload, path)) return
        val got = MeshCodec.open(key, payload) ?: run {
            if (meshForeign++ % 100 == 0) log("a mesh or relay packet of another group or version ($meshForeign so far)")
            changed()
            return
        }
        if (got.origin == myId) return
        val now = System.currentTimeMillis()
        // Kept from being replayed much later (phones' clocks are close enough; a board without one is held to its counter).
        // A Bluetooth link's own numbers do that already.
        if (from == null && got.time != 0L && kotlin.math.abs(now - got.time) > MESH_MAX_SKEW_MS) {
            if (meshStale++ % 100 == 0) log("a mesh or relay packet ${(now - got.time) / 60_000} min old by this phone's clock, dropped ($meshStale so far)")
            changed()
            return
        }
        if (!counters.ok(got.origin, got.counter, timed = got.time != 0L)) {
            if (meshReplayed++ % 100 == 0) log("a packet without a time whose number isn't new, dropped ($meshReplayed so far)")
            return
        }
        if (!gateway.take(got.origin, got.counter, path, payload)) return
        gateway.mesh(got, path, lastHeardMesh[got.origin].let { it != null && now - it < ON_MESH_MS }, payload, now)
        // Devices and aircraft go on as a batch ([relay]).
        if (got.hardware != null || got.place != null || got.air != null || got.board != null)
            links.filter { it !== from && it.ready && it.peer?.id != got.origin && it.queuedBytes < MAX_QUEUED_BYTES }
                .forEach { sendSealed(it, byteArrayOf(LinkCodec.HARDWARE.toByte()) + payload) }
        val m = liveRefs.resolve(if (got.time != 0L) got else got.with(now, got.devices), now)
        val c = ctx ?: return
        m.name?.let { if (LinkStore.addMembers(c, listOf(LinkCodec.Member(m.origin, it)))) names = LinkStore.members(c).associate { x -> x.id to x.name } }
        lastHeard[m.origin] = now
        if (from == null) (if (viaNet) lastHeardNet else lastHeardMesh)[m.origin] = now
        m.board?.let {
            if (LinkStore.members(c).none { x -> x.id == m.origin }) {
                LinkStore.addMembers(c, listOf(LinkCodec.Member(m.origin, "RFS-32 board"))); names = LinkStore.members(c).associate { x -> x.id to x.name }
            }
            BoardControl.received(c, m.origin, it, now); changed(); return
        }
        if (m.hardware != null) { hardwareIn(m); return }
        if (m.place != null) { placeIn(m, path); changed(); return }
        if (m.air != null) { onAir?.invoke(m, nameOf(m.origin), path); changed(); return }
        val b = MeshCodec.toBatch(m)
        // With the relay's alerts off, its copy doesn't count: the same packet may still come over the mesh, and alert.
        if (viaNet && !LinkStore.alerts(c, Path.NET) || isNew(b)) {
            onBatch?.invoke(b, nameOf(b.origin), path)
            relay(b, null)
        }
        changed()
    }

    private val placeOnce = PlaceOnce()

    /** Each report counts once, though it comes in another packet on every way of linking. */
    private fun placeIn(m: MeshCodec.Message, path: Path) {
        // A way with its alerts off only logs: the same report may still alert by another one.
        val quiet = ctx?.let { !LinkStore.alerts(it, path) } == true
        val fresh = m.place.orEmpty().filter { quiet || placeOnce.first(m.origin, it, path, System.currentTimeMillis()) }
        if (fresh.isNotEmpty()) onPlace?.invoke(MeshCodec.Message(m.origin, m.counter, m.time, m.lat, m.lon, m.name, emptyList(), place = fresh), nameOf(m.origin), path)
    }

    /** Another Sentinel's hardware summary: kept for the Sentinel Link screen; a running adapter that stopped may notify. */
    private fun hardwareIn(m: MeshCodec.Message) {
        val c = ctx ?: return
        val lost = LinkHardware.received(m.origin, m.time, m.hardware ?: return, System.currentTimeMillis())
        if (lost.isNotEmpty()) {
            // Kinds only: no chip, no name of the Sentinel.
            com.rfsentinel.app.util.HwLogs.link.log("Sentinel Link: a linked Sentinel's hardware stopped: ${lost.joinToString { it.kind.label }}")
            if (LinkStore.hardwareAlerts(c)) com.rfsentinel.app.util.NotificationHelper.showLinkHardwareLost(c, nameOf(m.origin), lost)
        }
        changed()
    }

    // ---------------------------------------------------------------- linking a new phone

    /** Tells the Sentinel Link screen how linking goes; called on the main thread. */
    interface PairListener {
        fun onStatus(text: String)
        /** Joining: the phones waiting nearby, each time that changes; tapped, one goes to [pick]. */
        fun onPhones(list: List<Nearby>)
        /** The 6 digits to compare with the other phone; [old]: it linked the older, weaker way ([PairExchange.old]). */
        fun onCode(code: String, old: Boolean)
        fun onLinked(name: String)
        fun onEnded(message: String)
    }

    /** A phone nearby waiting to be linked. [name]: "" from an older version. */
    data class Nearby(val tag: Int, val name: String, val rssi: Int)

    private class Pairing(val host: Boolean, val listener: PairListener) {
        val exchange = PairExchange(host)
        var link: Link? = null
        var confirmed = false
        var peer: LinkCodec.Member? = null
        var done = false
        var scan: ScanCallback? = null
        val found = PairList<BluetoothDevice>()
        var shown = emptyList<Nearby>()
    }

    private fun tell(p: Pairing, block: PairListener.() -> Unit) = main.post { p.listener.block() }

    /** Lets a new phone join: advertises for it and shows the code once it connects. */
    fun host(context: Context, listener: PairListener) = h.post {
        ctx = context.applicationContext
        pairing?.let { endPairing(it, null) }
        if (!canUse(context)) { main.post { listener.onEnded("Allow \"Nearby devices\" first") }; return@post }
        if (adapter()?.isEnabled != true) { main.post { listener.onEnded("Turn Bluetooth on first") }; return@post }
        if (!LinkStore.hasGroup(context)) { LinkStore.createGroup(context); loadGroup() }
        val p = Pairing(host = true, listener = listener)
        pairing = p
        pairTag = LinkCrypto.random(4)
        ensureServer()
        if (server == null) { endPairing(p, problem?.replaceFirstChar { it.uppercase() } ?: "Bluetooth link failed to start"); return@post }
        refreshAdvert()
        startTicking()
        h.postDelayed({ if (pairing === p && !p.done) endPairing(p, "No phone joined in time") }, PAIR_TIMEOUT_MS)
        log("linking a phone: waiting for it")
        tell(p) { onStatus("On the other phone, tap \"Join a Sentinel\", then \"${LinkStore.myName(context)}\" in its list. Phones nearby can read that name while this stays open.") }
    }

    /** Lists the phones hosting ("Link up a Sentinel") nearby; [pick] joins the group of one. */
    fun join(context: Context, listener: PairListener) = h.post {
        ctx = context.applicationContext
        pairing?.let { endPairing(it, null) }
        if (!canUse(context)) { main.post { listener.onEnded("Allow \"Nearby devices\" first") }; return@post }
        val scanner = runCatching { adapter()?.takeIf { it.isEnabled }?.bluetoothLeScanner }.getOrNull()
        if (scanner == null) { main.post { listener.onEnded("Turn Bluetooth on first") }; return@post }
        val p = Pairing(host = false, listener = listener)
        pairing = p
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, r: ScanResult) {
                val d = r.scanRecord?.getManufacturerSpecificData(COMPANY) ?: return
                val name = r.scanRecord?.getManufacturerSpecificData(NAME_COMPANY)?.let { String(it, Charsets.UTF_8) }
                if (d.size == 5 && (d[0].toInt() and 0xFF) == AD_PAIR) h.post {
                    if (pairing === p && p.link == null)
                        p.found.heard(java.nio.ByteBuffer.wrap(d, 1, 4).int, r.device, name, r.rssi, SystemClock.elapsedRealtime())
                }
            }
            override fun onScanFailed(errorCode: Int) { h.post { if (pairing === p) endPairing(p, "Bluetooth search failed ($errorCode)") } }
        }
        val filter = ScanFilter.Builder().setManufacturerData(COMPANY, byteArrayOf(AD_PAIR.toByte()), byteArrayOf(0xFF.toByte())).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).setReportDelay(0).build()
        try { scanner.startScan(listOf(filter), settings, cb); p.scan = cb } catch (e: Exception) {
            endPairing(p, "Bluetooth search failed"); return@post
        }
        startTicking()
        h.postDelayed({ if (pairing === p && !p.done) endPairing(p, "No Sentinel found - tap \"Link up a Sentinel\" on the other phone") }, PAIR_TIMEOUT_MS)
        log("linking a phone: looking for it")
        listPhones(p)
    }

    /** The screen was left before a phone answered: it must not stay findable, or go on searching, behind the user's back. */
    fun screenLeft() = h.post { pairing?.takeIf { it.link == null }?.let { endPairing(it, "Linking stopped: the screen was closed") } }

    /** This phone's user saw the same code on both screens. */
    fun confirmCode() = h.post {
        val p = pairing ?: return@post
        val l = p.link ?: return@post
        val key = p.exchange.toPeer ?: return@post
        if (p.confirmed) return@post
        p.confirmed = true
        if (p.host) {
            if (!hostFinish(p)) tell(p) { onStatus("Waiting for the other phone to confirm…") }
        } else {
            val c = ctx ?: return@post
            send(l, byteArrayOf(LinkCodec.PAIR_CONFIRM.toByte()) + LinkCrypto.seal(key, 0, LinkCodec.member(LinkStore.me(c))))
            tell(p) { onStatus("Waiting for the other phone to confirm…") }
        }
    }

    fun cancelPairing() = h.post { pairing?.let { endPairing(it, null) } }

    /** Ends linking: [message] for the screen, or null when this phone's user cancelled. */
    private fun endPairing(p: Pairing, message: String?) {
        if (pairing === p) pairing = null
        val wasDone = p.done
        p.done = true
        if (!wasDone) log("linking a phone ended: ${message ?: "cancelled here"}")
        p.scan?.let { cb -> runCatching { adapter()?.bluetoothLeScanner?.stopScan(cb) } }
        p.scan = null
        p.link?.let { l ->
            if (!l.closed && !wasDone) {
                send(l, byteArrayOf(LinkCodec.PAIR_CANCEL.toByte()))
                l.closeWhenDrained = true
                pump(l)
                h.postDelayed({ close(l, "linking ended") }, 3_000L)
            }
        }
        refreshAdvert()
        maybeStopServer()
        if (!wasDone && message != null) main.post { p.listener.onEnded(message) }
    }

    /** Once a second, so a signal that jumps about doesn't redraw the list at every advert. */
    private fun listPhones(p: Pairing) {
        if (pairing !== p || p.link != null) return
        val now = p.found.now(SystemClock.elapsedRealtime()).map { Nearby(it.tag, it.name, it.rssi) }
        if (now != p.shown) {
            if (now.size != p.shown.size) log("linking a phone: ${now.size} waiting nearby")
            p.shown = now
            tell(p) { onPhones(now) }
        }
        h.postDelayed({ listPhones(p) }, PAIR_LIST_MS)
    }

    /** This phone's user tapped a phone of the list: connects to it, then both show the code. */
    fun pick(tag: Int) = h.post {
        val p = pairing?.takeIf { !it.host && it.link == null } ?: return@post
        val device = p.found.find(tag)?.device ?: return@post
        p.scan?.let { cb -> runCatching { adapter()?.bluetoothLeScanner?.stopScan(cb) } }
        p.scan = null
        val l = connect(device, pairing = true)
        if (l == null) { endPairing(p, "Couldn't connect to the other phone"); return@post }
        p.link = l
        log("linking a phone: one picked, connecting")
        tell(p) { onStatus("Connecting…") }
    }

    private fun joinerOpen(l: ClientLink) {
        val p = pairing?.takeIf { it.link === l && !it.host } ?: run { close(l, "linking was over"); return }
        send(l, p.exchange.hello())
    }

    private fun hostPairHello(l: Link, m: ByteArray) {
        val p = pairing
        if (l.isClient || p == null || !p.host || p.link != null) {
            send(l, byteArrayOf(LinkCodec.PAIR_CANCEL.toByte())); l.closeWhenDrained = true; pump(l); return
        }
        // Taken first: a stranger's broken request closes its own link, not the linking.
        val answer = p.exchange.take(m)
        l.pairing = true
        p.link = l
        refreshAdvert() // taken: off the other phones' lists
        answer?.let { send(l, it) }
        showCode(p)
    }

    /** The rest of the exchange, on either phone. */
    private fun pairStep(l: Link, m: ByteArray) {
        val p = pairing?.takeIf { it.link === l } ?: run { close(l, "linking was over"); return }
        val answer = try { p.exchange.take(m) } catch (e: Exception) {
            log("linking stopped, the other phone's answer failed a check: ${com.rfsentinel.app.util.HwLog.describe(e)}")
            endPairing(p, "The other phone's answer failed a safety check. Try again")
            return
        }
        answer?.let { send(l, it) }
        showCode(p)
    }

    private fun showCode(p: Pairing) {
        val code = p.exchange.code ?: return
        log("linking a phone: code shown" + if (p.exchange.old) ", with the warning: the other phone seems to have an older version" else "")
        tell(p) { onCode(code, p.exchange.old) }
    }

    private fun hostPairConfirm(l: Link, m: ByteArray) {
        val p = pairing?.takeIf { it.link === l && it.host } ?: run { close(l, "linking was over"); return }
        val key = p.exchange.fromPeer ?: run { close(l, "a linking message out of turn"); return }
        val plain = LinkCrypto.open(key, 0, m.copyOfRange(1, m.size)) ?: run { endPairing(p, "The codes didn't match"); return }
        p.peer = LinkCodec.readMember(plain)
        if (!hostFinish(p)) tell(p) { onStatus("The other phone confirmed - check the code and tap Confirm") }
    }

    /** Both users confirmed: the new phone gets the group. */
    private fun hostFinish(p: Pairing): Boolean {
        val c = ctx ?: return false
        val l = p.link ?: return false
        val peer = p.peer ?: return false
        val key = p.exchange.toPeer ?: return false
        if (!p.confirmed) return false
        val gk = groupKey ?: LinkStore.groupKey(c) ?: return false
        LinkStore.addMembers(c, listOf(peer))
        names = LinkStore.members(c).associate { it.id to it.name }
        val members = listOf(LinkStore.me(c)) + LinkStore.members(c)
        send(l, byteArrayOf(LinkCodec.PAIR_GROUP.toByte()) + LinkCrypto.seal(key, 0, LinkCodec.group(gk, members)))
        l.closeWhenDrained = true
        pump(l)
        p.done = true
        pairing = null
        refreshAdvert()
        log("linking a phone: done, group sent")
        main.post { p.listener.onLinked(peer.name) }
        // Linked Sentinels learn about the new one.
        links.filter { it.ready }.forEach { sendInfo(it) }
        h.postDelayed({ maybeStopServer() }, 5_000L)
        return true
    }

    private fun joinerPairGroup(l: Link, m: ByteArray) {
        val c = ctx ?: return
        val p = pairing?.takeIf { it.link === l && !it.host && it.confirmed } ?: run { close(l, "a group before the code was confirmed"); return }
        val key = p.exchange.fromPeer ?: run { close(l, "a linking message out of turn"); return }
        val plain = LinkCrypto.open(key, 0, m.copyOfRange(1, m.size)) ?: run { endPairing(p, "The codes didn't match"); return }
        val (gk, members) = LinkCodec.readGroup(plain)
        if (gk.size != LinkCrypto.KEY_BYTES) { endPairing(p, "The other phone sent a bad answer"); return }
        LinkStore.saveGroup(c, gk, members)
        p.done = true
        pairing = null
        close(l, "linked")
        log("linking a phone: done, group received")
        main.post { p.listener.onLinked(members.firstOrNull()?.name ?: "Sentinel") }
        groupChanged()
        h.post { maybeStopServer() }
    }
}
