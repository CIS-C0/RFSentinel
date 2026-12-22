package com.rfsentinel.app.link

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.rfsentinel.app.util.HwLogs

/** What pairing with a node came to, in words, and whether to try again by itself. Plain logic, for tests. */
object PairWords {
    const val TRIES = 4
    const val UNREACHED = "the node didn't answer. Keep it close and powered, and disconnect other phones and the Meshtastic app from it (it takes one at a time)"
    const val FORGOT = "the node forgot this phone (it was reflashed or reset) - tap here to pair again"

    /** Android's reason a pairing ended without one (BluetoothDevice.UNBOND_REASON_*, hidden but sent with the news). */
    fun failed(reason: Int): String = when (reason) {
        1 -> "wrong PIN, or the link dropped. The PIN is on the node's screen, or 123456 without a screen"
        2 -> "the node refused. Restart it, then try again"
        3, 8 -> "pairing was cancelled"
        4 -> UNREACHED
        6 -> "no PIN was entered in time"
        7 -> "too many tries. Restart the node, wait a minute, then try again"
        else -> "pairing didn't finish"
    }

    /** Worth another try without asking: the link dropped, not something the user did or must fix. */
    fun retry(reason: Int, tries: Int) = tries < TRIES && reason !in intArrayOf(1, 2, 3, 6, 7, 8)

    /** A GATT operation refused for lack of a shared key: 5 authentication, 8 authorization, 15 encryption, 137 pairing failed. */
    fun authRefused(status: Int) = status == 5 || status == 8 || status == 15 || status == 137

    /** A paired node that refuses the key this many connections in a row has forgotten the phone. */
    const val FORGOT_AFTER = 2
}

/**
 * Pairs with a Meshtastic node (or another mesh radio) while the user is looking: connects over Bluetooth LE first, then
 * reads something the node protects, so Android pairs on that link and shows its PIN box. Pairing without a link let
 * Android pick classic Bluetooth for a node it had never met, which these boards don't have. Tries again by itself when
 * the link drops. A node that forgot this phone (reflashed) is first forgotten here too, or it could never pair.
 */
@SuppressLint("MissingPermission")
object NodePairing {
    private const val LINK_MS = 20_000L
    private const val PIN_MS = 90_000L
    private const val AGAIN_MS = 2_000L

    private val h by lazy { Handler(HandlerThread("rf-node-pair").apply { start() }.looper) }
    private var ctx: Context? = null
    private var device: BluetoothDevice? = null
    private var gatt: BluetoothGatt? = null
    private var receiver: BroadcastReceiver? = null
    private var tries = 0
    private var since = 0L
    private var linked = false
    /** Counts attempts: a callback or timer of an earlier one is ignored. */
    private var run = 0

    /** The node being paired now, or null. */
    @Volatile var active: String? = null; private set
    /** Why the last pairing with [failedNode] ended without one. */
    @Volatile private var failure = ""
    @Volatile private var failedNode: String? = null
    /** Nodes that turned out to have forgotten this phone. */
    private val forgot = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private fun norm(address: String) = address.uppercase()

    /** Told on any change, to look again at the node. */
    @Volatile var changed: (() -> Unit)? = null

    /** The state for the node's status line, or null when there is nothing to add. */
    fun words(address: String): String? = when {
        norm(address) == active -> if (linked) "pairing - enter the PIN Android asks for" else "pairing - connecting" + if (tries > 1) ", try $tries of ${PairWords.TRIES}" else ""
        norm(address) == failedNode -> "$failure - tap here to try again"
        else -> null
    }

    fun busy(address: String) = norm(address) == active
    fun forgotten(address: String) = norm(address) in forgot
    fun setForgotten(address: String, yes: Boolean) { if (yes) forgot += norm(address) else forgot -= norm(address) }

    /** False when there is nothing to do: already paired, or Bluetooth off or not allowed. */
    fun start(context: Context, address: String): Boolean {
        val app = context.applicationContext
        if (!PhoneLink.canUse(app)) return false
        val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled } ?: return false
        val d = runCatching { adapter.getRemoteDevice(address) }.getOrNull() ?: return false
        if (d.bondState == BluetoothDevice.BOND_BONDED && !forgotten(address)) return false
        if (active == norm(address)) return true
        active = norm(address)
        h.post { begin(app, d) }
        return true
    }

    private fun begin(app: Context, d: BluetoothDevice) {
        run++
        closeGatt()
        unlisten()
        ctx = app; device = d; tries = 0; failedNode = null
        log("pairing asked, bond state ${d.bondState}")
        listen(app)
        if (d.bondState != BluetoothDevice.BOND_BONDED) { connect(); return }
        // Android's own key is the stale half: it has to go before the two can agree on a new one.
        val asked = runCatching { BluetoothDevice::class.java.getMethod("removeBond").invoke(d) as Boolean }.getOrDefault(false)
        log("old pairing removed: $asked")
        if (!asked) { end("this phone still has the old pairing. Forget the node in Android's Bluetooth settings"); return }
        val r = run
        fun gone(left: Int) {
            if (r != run) return
            when {
                d.bondState == BluetoothDevice.BOND_NONE -> { setForgotten(d.address, false); connect() }
                left == 0 -> end("this phone still has the old pairing. Forget the node in Android's Bluetooth settings")
                else -> h.postDelayed({ gone(left - 1) }, 250L)
            }
        }
        gone(20)
    }

    private fun connect() {
        val c = ctx ?: return
        val d = device ?: return
        val r = ++run
        tries++; linked = false
        closeGatt()
        changed?.invoke()
        gatt = runCatching { d.connectGatt(c, false, Callback(r), BluetoothDevice.TRANSPORT_LE) }.getOrNull()
        if (gatt == null) { again(4); return }
        since = SystemClock.elapsedRealtime()
        h.postDelayed({ if (r == run && !linked) { log("no link in ${LINK_MS / 1000} s"); again(4) } }, LINK_MS)
    }

    /** [reason]: see [PairWords.failed]. */
    private fun again(reason: Int) {
        run++
        closeGatt()
        linked = false
        if (!PairWords.retry(reason, tries)) { end(PairWords.failed(reason)); return }
        val r = run
        changed?.invoke()
        h.postDelayed({ if (r == run) connect() }, AGAIN_MS)
    }

    private fun end(why: String?) {
        run++
        closeGatt()
        unlisten()
        val node = active
        active = null; linked = false
        failure = why.orEmpty()
        failedNode = if (why == null) null else node
        log(if (why == null) "done after $tries ${if (tries == 1) "try" else "tries"}, ${SystemClock.elapsedRealtime() - since} ms" else "ended after $tries: $why")
        changed?.invoke()
    }

    private fun closeGatt() {
        gatt?.let { g -> runCatching { g.disconnect() }; runCatching { g.close() } }
        gatt = null
    }

    private fun listen(app: Context) {
        val b = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                @Suppress("DEPRECATION") val d = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                val state = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
                val before = i.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1)
                val reason = i.getIntExtra("android.bluetooth.device.extra.REASON", 0)
                h.post { if (d.address == device?.address) bond(state, before, reason) }
            }
        }
        receiver = b
        runCatching { ContextCompat.registerReceiver(app, b, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED) }
    }

    private fun unlisten() { receiver?.let { r -> runCatching { ctx?.unregisterReceiver(r) } }; receiver = null }

    private fun bond(state: Int, before: Int, reason: Int) {
        if (active == null) return
        log("bond state $before to $state" + if (state == BluetoothDevice.BOND_NONE) ", reason $reason" else "")
        when {
            state == BluetoothDevice.BOND_BONDED -> { setForgotten(device?.address ?: return, false); end(null) }
            state == BluetoothDevice.BOND_NONE && before == BluetoothDevice.BOND_BONDING -> again(reason)
        }
    }

    private class Callback(private val r: Int) : BluetoothGattCallback() {
        private var probed = false

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) { h.post {
            if (r != run) return@post
            if (state == BluetoothProfile.STATE_CONNECTED) {
                linked = true
                changed?.invoke()
                h.postDelayed({ if (r == run) { log("not paired in ${PIN_MS / 1000} s"); end(PairWords.failed(6)) } }, PIN_MS)
                if (!g.discoverServices()) ask(g)
            } else {
                log("link ended, status $status")
                // While Android's PIN box is up its own answer follows, with the reason.
                if (device?.bondState != BluetoothDevice.BOND_BONDING) again(4)
                else h.postDelayed({ if (r == run) again(4) }, 5_000L)
            }
        } }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { h.post {
            if (r != run) return@post
            val c = g.getService(MeshNode.SERVICE)?.getCharacteristic(MeshNode.FROM_NUM)
            probed = c != null && g.readCharacteristic(c)
            if (!probed) ask(g)
        } }

        /** A radio without Meshtastic's service, or one that didn't make Android pair: asked for outright, on this link. */
        private fun ask(g: BluetoothGatt) {
            if (g.device.bondState == BluetoothDevice.BOND_NONE && !g.device.createBond()) again(4)
        }

        private fun read(g: BluetoothGatt, status: Int) = h.post {
            if (r != run) return@post
            if (status != BluetoothGatt.GATT_SUCCESS) { log("protected read refused, status $status"); ask(g); return@post }
            // Read without a pairing: the node's Bluetooth is set to "No PIN" and there is nothing to pair.
            if (g.device.bondState == BluetoothDevice.BOND_NONE) {
                log("the node needs no pairing")
                ctx?.let { LinkStore.setMeshOpen(it, g.device.address, true) }
                end(null)
            }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) { read(g, status) }

        @Deprecated("Android 12 and older")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT < 33) read(g, status)
        }
    }

    private fun log(s: String) = HwLogs.meshNode.log("Node pairing: $s") // never the address
}

/** Which of the node's channel slots RF Sentinel uses. Plain logic, for tests. */
object MeshSlots {
    /** Our own channel (this group's key) in use, or null. [wanted]: the slot the user chose, 0 for automatic. */
    fun ours(channels: Collection<MeshProto.From.ChannelInfo>, psk: ByteArray, wanted: Int): MeshProto.From.ChannelInfo? =
        channels.filter { it.index in 1..7 && it.role != MeshProto.ROLE_DISABLED && it.name == MeshCodec.CHANNEL_NAME && it.psk.contentEquals(psk) }
            .let { l -> if (wanted > 0) l.firstOrNull { it.index == wanted } else l.minByOrNull { it.index } }

    /** Where to add it: an empty slot or our own channel of another group, never a channel someone set up. Null: none. */
    fun free(channels: Collection<MeshProto.From.ChannelInfo>, wanted: Int): Int? {
        val by = channels.associateBy { it.index }
        fun mine(i: Int) = by[i]?.let { it.role != MeshProto.ROLE_DISABLED && it.name == MeshCodec.CHANNEL_NAME } == true
        fun empty(i: Int) = by[i]?.role == MeshProto.ROLE_DISABLED
        return if (wanted > 0) wanted.takeIf { empty(it) || mine(it) } else (1..7).firstOrNull(::mine) ?: (1..7).firstOrNull(::empty)
    }

    /** Slots to change so our channel sits in the first free one: [add] it there (null: it's there already), then empty [drop]. */
    data class Move(val add: Int?, val drop: List<Int>)

    /**
     * Boards before RFS-32 0.4.0 put our channel in slot 7, and the Meshtastic app shows each empty slot below as an open
     * "LongFast" channel. Only our own channel, with this group's key, is ever moved or emptied. Null: nothing to do.
     */
    fun tidy(channels: Collection<MeshProto.From.ChannelInfo>, psk: ByteArray): Move? {
        val mine = channels.filter { ours(listOf(it), psk, 0) != null }.map { it.index }.sorted()
        if (mine.isEmpty()) return null
        val lower = channels.filter { it.index in 1 until mine[0] && it.role == MeshProto.ROLE_DISABLED }.minOfOrNull { it.index }
        val drop = if (lower != null) mine else mine.drop(1)
        return if (drop.isEmpty()) null else Move(lower, drop)
    }
}
