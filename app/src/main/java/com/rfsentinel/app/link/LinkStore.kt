package com.rfsentinel.app.link

import android.content.Context
import android.util.Base64
import androidx.core.content.edit
import com.rfsentinel.app.util.SecureStore

/**
 * This phone's Sentinel Link: its own id and name, the group key (Keystore-encrypted, never backed up) and
 * the Sentinels of the group. Kept out of backups and phone-to-phone transfers: a copied id or key would
 * make two phones the same Sentinel.
 */
object LinkStore {
    private const val PREFS = "sentinel_link"
    private const val KEY_NAME = "sentinel_link_key"

    private fun sp(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Volatile private var cachedKey: ByteArray? = null

    /** This phone's id in every group it joins. */
    fun myId(c: Context): Long {
        val sp = sp(c)
        sp.getLong("node_id", 0L).takeIf { it != 0L }?.let { return it }
        val id = LinkCrypto.randomId()
        sp.edit(commit = true) { putLong("node_id", id) }
        return id
    }

    /** What the other Sentinels call this phone. */
    fun myName(c: Context): String = sp(c).getString("name", null) ?: android.os.Build.MODEL.take(40)
    fun setMyName(c: Context, name: String) = sp(c).edit { putString("name", name.trim().take(40).ifEmpty { null }) }

    fun me(c: Context) = LinkCodec.Member(myId(c), myName(c))

    /** Sharing over Bluetooth on (Sentinel Link screen); a group alone doesn't start the radio. */
    fun enabled(c: Context) = sp(c).getBoolean("enabled", true)
    fun setEnabled(c: Context, on: Boolean) = sp(c).edit { putBoolean("enabled", on) }

    /** "Show only the other Sentinels" switch (Sentinel Link screen). */
    fun watchOnly(c: Context) = sp(c).getBoolean("watch_only", false)
    fun setWatchOnly(c: Context, on: Boolean) = sp(c).edit { putBoolean("watch_only", on) }
    /** This phone's own scans and online feeds are off: the switch is on and the phone is in a group. */
    fun ownSensorsOff(c: Context) = watchOnly(c) && hasGroup(c)

    fun groupKey(c: Context): ByteArray? {
        cachedKey?.let { return it }
        val k = SecureStore.get(c, KEY_NAME)?.let { runCatching { Base64.decode(it, Base64.NO_WRAP) }.getOrNull() }
            ?.takeIf { it.size == LinkCrypto.KEY_BYTES }
        if (k == null && !keyLost && sp(c).contains("members")) {
            keyLost = true
            log("the group key can't be read from Android's keystore, link the phones again")
        }
        cachedKey = k
        return k
    }

    private var keyLost = false
    private fun log(s: String) = com.rfsentinel.app.util.HwLogs.link.log("Sentinel Link: $s")

    fun hasGroup(c: Context) = groupKey(c) != null

    /** A new group with just this phone (the first link-up). */
    fun createGroup(c: Context): ByteArray {
        val key = LinkCrypto.random(LinkCrypto.KEY_BYTES)
        saveGroup(c, key, emptyList())
        return key
    }

    /** Joined a group: its key and Sentinels replace any group this phone was in. */
    fun saveGroup(c: Context, key: ByteArray, members: List<LinkCodec.Member>) {
        SecureStore.put(c, KEY_NAME, Base64.encodeToString(key, Base64.NO_WRAP))
        cachedKey = key
        if (SecureStore.get(c, KEY_NAME) == null) log("Android's keystore didn't keep the group key: the group is lost when the app restarts")
        sp(c).edit { remove("members") }
        addMembers(c, members)
    }

    /** Leaves the group: forgets the key and the Sentinels. */
    fun leave(c: Context) {
        SecureStore.put(c, KEY_NAME, null)
        cachedKey = null
        sp(c).edit { remove("members") }
    }

    /** The other Sentinels of the group (not this phone). */
    fun members(c: Context): List<LinkCodec.Member> {
        val me = myId(c)
        return sp(c).getString("members", null).orEmpty().lines().mapNotNull { line ->
            val cut = line.indexOf('|')
            if (cut <= 0) null else line.substring(0, cut).toLongOrNull()?.let { LinkCodec.Member(it, line.substring(cut + 1)) }
        }.filter { it.id != me }
    }

    /** [members] for the screen: two boards of one phone may sign with the same name, the later ones get a number. */
    fun named(c: Context): List<LinkCodec.Member> = numbered(members(c))

    fun numbered(list: List<LinkCodec.Member>): List<LinkCodec.Member> {
        val taken = list.mapTo(HashSet()) { it.name }
        val seen = HashSet<String>()
        return list.map { m ->
            if (seen.add(m.name)) m else m.copy(name = generateSequence(2) { it + 1 }.map { "${m.name} $it" }.first { taken.add(it) })
        }
    }

    /** Adds Sentinels (or updates their names); true when something changed. */
    @Synchronized
    fun addMembers(c: Context, list: List<LinkCodec.Member>): Boolean {
        val me = myId(c)
        val now = members(c).associateBy { it.id }.toMutableMap()
        var changed = false
        for (m in list) {
            if (m.id == me || m.id == 0L) continue
            val name = m.name.replace('\n', ' ').replace('|', ' ').trim().take(40).ifEmpty { "Sentinel" }
            if (now[m.id]?.name != name) { now[m.id] = LinkCodec.Member(m.id, name); changed = true }
        }
        if (changed) sp(c).edit { putString("members", now.values.joinToString("\n") { "${it.id}|${it.name}" }) }
        return changed
    }

    /** The Sentinel Link id of this phone's own paired board at [address]. */
    fun ownBoard(c: Context, address: String): Long? = sp(c).getLong("own_board_${address.uppercase()}", 0).takeIf { it != 0L }
    fun setOwnBoard(c: Context, address: String, id: Long) { if (ownBoard(c, address) != id) sp(c).edit { putLong("own_board_${address.uppercase()}", id) } }

    /** Alerts (sound, voice, notification) for what comes this way; listed and logged either way. */
    fun alerts(c: Context, path: PhoneLink.Path) = sp(c).getBoolean("alerts_" + path.name.lowercase(), true)
    fun setAlerts(c: Context, path: PhoneLink.Path, on: Boolean) = sp(c).edit { putBoolean("alerts_" + path.name.lowercase(), on) }

    /** A notification when a running adapter on another Sentinel stops (off until turned on). */
    fun hardwareAlerts(c: Context) = sp(c).getBoolean("hardware_alerts", false)
    fun setHardwareAlerts(c: Context, on: Boolean) = sp(c).edit { putBoolean("hardware_alerts", on) }

    /** [PushToTalk]: talk to the group and hear it (off until turned on). */
    fun talkOn(c: Context) = sp(c).getBoolean("talk_on", false)
    fun setTalkOn(c: Context, on: Boolean) = sp(c).edit { putBoolean("talk_on", on) }
    /** Its button on the main screen too, while someone is in reach. */
    fun talkOnMain(c: Context) = sp(c).getBoolean("talk_main", false)
    fun setTalkOnMain(c: Context, on: Boolean) = sp(c).edit { putBoolean("talk_main", on) }
    /** Clips wait until they're tapped instead of playing by themselves. */
    fun talkHeld(c: Context) = sp(c).getBoolean("talk_held", false)
    fun setTalkHeld(c: Context, on: Boolean) = sp(c).edit { putBoolean("talk_held", on) }
    /** Over the Meshtastic node too, as [MeshVoice]. */
    fun talkMesh(c: Context) = sp(c).getBoolean("talk_mesh", false)
    fun setTalkMesh(c: Context, on: Boolean) = sp(c).edit { putBoolean("talk_mesh", on) }

    // ---- Meshtastic node

    /** Sentinel Link goes over a Meshtastic node, with or without Bluetooth sharing (off until turned on). */
    fun meshOn(c: Context) = sp(c).getBoolean("mesh_on", false)
    fun setMeshOn(c: Context, on: Boolean) = sp(c).edit { putBoolean("mesh_on", on) }
    /** The node's Bluetooth address and name, null until one is chosen. */
    fun meshNode(c: Context): String? = sp(c).getString("mesh_node", null)
    fun meshNodeName(c: Context): String? = sp(c).getString("mesh_node_name", null)
    fun setMeshNode(c: Context, address: String, name: String) =
        sp(c).edit { putString("mesh_node", address); putString("mesh_node_name", name.take(40)) }
    /** The node's buzzer and alert LED silenced while RF Sentinel uses it (its external notification turned off). */
    fun meshQuiet(c: Context) = sp(c).getBoolean("mesh_quiet", false)
    fun setMeshQuiet(c: Context, on: Boolean) = sp(c).edit { putBoolean("mesh_quiet", on) }
    /** RF Sentinel turned the external notification of node [address] off: turned back on when silencing stops. */
    fun meshBuzzerWasOn(c: Context, address: String) = sp(c).getBoolean("mesh_buzzer_was_on_$address", false)
    fun setMeshBuzzerWasOn(c: Context, address: String, on: Boolean) = sp(c).edit {
        if (on) putBoolean("mesh_buzzer_was_on_$address", true) else remove("mesh_buzzer_was_on_$address")
    }
    /** Seconds between two packets (watchlist matches can go sooner); [MESH_INTERVAL_AUTO]: [MeshPace] decides. */
    fun meshIntervalSec(c: Context) = sp(c).getInt("mesh_interval", MESH_INTERVAL_AUTO)
        .let { if (it == MESH_INTERVAL_AUTO) it else it.coerceIn(MESH_INTERVAL_MIN, MESH_INTERVAL_MAX) }
    const val MESH_INTERVAL_AUTO = 0
    fun setMeshIntervalSec(c: Context, s: Int) = sp(c).edit { putInt("mesh_interval", s) }
    /** A small "still here" packet at every interval even with nothing new, so the group hears each other regularly. */
    fun meshCheckIn(c: Context) = sp(c).getBoolean("mesh_check_in", false)
    fun setMeshCheckIn(c: Context, on: Boolean) = sp(c).edit { putBoolean("mesh_check_in", on) }
    const val MESH_INTERVAL_MIN = 15
    const val MESH_INTERVAL_MAX = 300

    /** The node's channel slot for RF Sentinel's channel: 0 picks the first empty one of 1-7. Never 0, the primary. */
    fun meshSlot(c: Context) = sp(c).getInt("mesh_slot", 0).coerceIn(0, 7)
    fun setMeshSlot(c: Context, slot: Int) = sp(c).edit { putInt("mesh_slot", slot) }

    /** How many times other nodes pass a packet on (at most the node's own hop limit). 1: only nodes in range of
     *  yours relay it, so a city mesh isn't flooded with it. */
    fun meshHops(c: Context) = sp(c).getInt("mesh_hops", 1).coerceIn(MESH_HOPS_MIN, MESH_HOPS_MAX)
    fun setMeshHops(c: Context, hops: Int) = sp(c).edit { putInt("mesh_hops", hops) }
    const val MESH_HOPS_MIN = 1
    const val MESH_HOPS_MAX = 7

    /** The last packet number of a Sentinel whose packets carry no time ([CounterGuard]); 0: none. */
    fun lastCounter(c: Context, origin: Long) = sp(c).getInt("counter_$origin", 0)
    fun setLastCounter(c: Context, origin: Long, n: Int) = sp(c).edit { putInt("counter_$origin", n) }
    /** Node [address] takes a phone without pairing (its Bluetooth is set to "No PIN"). */
    fun meshOpen(c: Context, address: String) = sp(c).getString("mesh_open", null).equals(address, ignoreCase = true)
    fun setMeshOpen(c: Context, address: String, open: Boolean) {
        if (open) sp(c).edit { putString("mesh_open", address) } else if (meshOpen(c, address)) sp(c).edit { remove("mesh_open") }
    }

    // ---- Internet relay (MQTT)

    /** Sentinel Link goes through an MQTT broker, with or without Bluetooth sharing (off until turned on). */
    fun mqttOn(c: Context) = sp(c).getBoolean("mqtt_on", false)
    fun setMqttOn(c: Context, on: Boolean) = sp(c).edit { putBoolean("mqtt_on", on) }
    /** "mqtts://host:8883" as typed, "" until set. */
    fun mqttBroker(c: Context): String = sp(c).getString("mqtt_broker", "") ?: ""
    fun setMqttBroker(c: Context, url: String) = sp(c).edit { putString("mqtt_broker", url.trim()) }
    /** Filled in when the relay is switched on with no broker set: free, public, TLS; it only ever sees sealed packets. */
    const val MQTT_DEFAULT_BROKER = "mqtts://broker.emqx.io:8883"
    fun mqttUser(c: Context): String = sp(c).getString("mqtt_user", "") ?: ""
    fun setMqttUser(c: Context, user: String) = sp(c).edit { putString("mqtt_user", user.trim()) }
    /** Kept encrypted ([SecureStore]), out of backups. */
    fun mqttPassword(c: Context): String? = SecureStore.get(c, "mqtt_password")
    fun setMqttPassword(c: Context, password: String) = SecureStore.put(c, "mqtt_password", password)
    /** mqtts:// only takes a certificate a public authority signed (on) or any, like a self-signed one (off). */
    fun mqttCheckCert(c: Context) = sp(c).getBoolean("mqtt_check_cert", true)
    fun setMqttCheckCert(c: Context, on: Boolean) = sp(c).edit { putBoolean("mqtt_check_cert", on) }
    /** Also publish each packet as readable JSON on <topic>/json (off): for the user's own tools, never on a public broker. */
    fun mqttPlain(c: Context) = sp(c).getBoolean("mqtt_plain", false) && !publicBroker(mqttBroker(c))
    fun setMqttPlain(c: Context, on: Boolean) = sp(c).edit { putBoolean("mqtt_plain", on) }
    /** The default broker is open to anyone: readable JSON there would publish where you are. */
    fun publicBroker(url: String) = MqttRelay.parse(url)?.host.equals(MqttRelay.parse(MQTT_DEFAULT_BROKER)?.host, ignoreCase = true)

    /** The number of the last command [id] took or was sent; null when it isn't a board that takes commands ([BoardControl]). */
    fun boardSeq(c: Context, id: Long): Long? = sp(c).getLong("board_seq_$id", -1L).takeIf { it >= 0 }
    fun setBoardSeq(c: Context, id: Long, seq: Long) = sp(c).edit { putLong("board_seq_$id", seq) }

    // ---- The board sends over the home WiFi by itself ([com.rfsentinel.app.esp.BoardNet])
    fun boardNetOn(c: Context) = sp(c).getBoolean("board_net_on", false)
    fun setBoardNetOn(c: Context, on: Boolean) = sp(c).edit { putBoolean("board_net_on", on) }
    /** Seconds between the board's sends over WiFi ([com.rfsentinel.app.esp.BoardNet.EVERY_S]). */
    fun boardNetEvery(c: Context) = sp(c).getInt("board_net_every", com.rfsentinel.app.esp.BoardNet.EVERY_S.last())
    fun setBoardNetEvery(c: Context, s: Int) = sp(c).edit { putInt("board_net_every", s) }
    /** The board's word on its last try ([com.rfsentinel.app.esp.BoardNet.stateText]), kept for when it isn't linked. */
    fun boardNetWord(c: Context): String? = sp(c).getString("board_net_word", null)
    fun setBoardNetWord(c: Context, word: String?) { if (word != boardNetWord(c)) sp(c).edit { putString("board_net_word", word) } }
    fun boardWifi(c: Context): String = sp(c).getString("board_wifi", "") ?: ""
    fun boardWifiPassword(c: Context): String = SecureStore.get(c, "board_wifi_password").orEmpty()
    fun setBoardWifi(c: Context, name: String, password: String) {
        sp(c).edit { putString("board_wifi", name); remove("board_net_word") }
        SecureStore.put(c, "board_wifi_password", password.ifEmpty { null })
    }
    /** The paired board's firmware can (0.5.0 and later, with a pairing PIN). */
    fun boardNetCapable(c: Context) = sp(c).getBoolean("board_net_capable", false)
    fun setBoardNetCapable(c: Context, can: Boolean) = sp(c).edit { putBoolean("board_net_capable", can) }

    private var meshNext = -1L
    private var meshReserved = 0L

    /** A message counter never used before by this phone (blocks of 256 are saved ahead, so a restart skips ahead). */
    @Synchronized
    fun nextMeshCounter(c: Context): Int {
        if (meshNext < 0) { meshNext = sp(c).getLong("mesh_counter", 0L); meshReserved = meshNext }
        if (meshNext >= meshReserved) {
            meshReserved = meshNext + 256
            sp(c).edit(commit = true) { putLong("mesh_counter", meshReserved) }
        }
        return (meshNext++ and 0x7FFFFFFFL).toInt()
    }
}
