package com.rfsentinel.app.ui

import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.InputType
import com.rfsentinel.app.util.Prefs
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ListView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.switchmaterial.SwitchMaterial
import com.rfsentinel.app.link.BoardControl
import com.rfsentinel.app.link.LinkGuide
import com.rfsentinel.app.link.LinkHardware
import com.rfsentinel.app.link.LinkStore
import com.rfsentinel.app.link.MeshNode
import com.rfsentinel.app.link.MqttRelay
import com.rfsentinel.app.link.PhoneLink
import com.rfsentinel.app.link.PushToTalk
import com.rfsentinel.app.service.ScanForegroundService
import com.rfsentinel.app.util.applySystemBarInsets

/**
 * Sentinel Link: this phone's name, sharing on / off, linking a new phone ("Link up a Sentinel" on one,
 * "Join a Sentinel" on the other, same 6 digits on both), the Sentinels of the group, and leaving it.
 */
class SentinelLinkActivity : AppCompatActivity() {

    companion object {
        private const val INTRO_LINKED = "Linked phones show the same devices on their list, radar and map, with what any phone's external " +
            "hardware hears, whichever phone heard them first. They share while they scan. A Meshtastic node and an internet relay below " +
            "reach Sentinels further away, each on its own switch, with Bluetooth sharing on or off."
        private const val LOOKING = "Looking for phones… On the other one, open Sentinel Link and tap \"Link up a Sentinel\". It shows up here while that stays open."
        private const val PICK = "Tap the phone to link with. Both then show 6 digits to compare: anyone can use any name, so the digits decide."
        /** Opened from the "Pair your Meshtastic node" notification: pair now. */
        const val EXTRA_PAIR = "pair_mesh_node"
        /** Opens straight on the window of the board's WiFi. */
        const val EXTRA_BOARD_WIFI = "board_wifi"
    }

    private lateinit var intro: TextView
    private lateinit var status: TextView
    private lateinit var share: SwitchMaterial
    private lateinit var watchOnlyBox: LinearLayout
    /** Whether the running scan last had this phone's own scans off; joining or leaving a group changes it too. */
    private var ownOffApplied: Boolean? = null
    private lateinit var list: LinearLayout
    private lateinit var hardwareAlertRow: LinearLayout
    /** Draws the other Sentinels' hardware cards the way the main screen draws this phone's. */
    private val hardwareCards by lazy { StatusPanel(this) }
    private lateinit var leave: MaterialButton
    private lateinit var aloneButton: MaterialButton
    private lateinit var talkSection: LinearLayout
    private lateinit var talkOptions: LinearLayout
    private lateinit var talkMesh: SwitchMaterial
    private lateinit var talkButton: MaterialButton
    private lateinit var talkState: TextView
    private lateinit var talkClips: LinearLayout
    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) Toast.makeText(this, "Without the microphone you hear the others but can't talk", Toast.LENGTH_LONG).show()
        refresh()
    }
    private lateinit var meshSection: LinearLayout
    private lateinit var meshSwitch: SwitchMaterial
    private lateinit var meshNodeText: TextView
    private lateinit var meshStatus: TextView
    private lateinit var mqttSection: LinearLayout
    private lateinit var mqttStatus: TextView
    private var pairDialog: AlertDialog? = null
    private var pending: (() -> Unit)? = null
    private val onLinkChanged: () -> Unit = { refresh() }

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val action = pending ?: return@registerForActivityResult
        pending = null
        if (PhoneLink.canUse(this)) action()
        else Toast.makeText(this, "Sentinel Link needs \"Nearby devices\"", Toast.LENGTH_LONG).show()
    }

    private val dp get() = resources.displayMetrics.density
    private fun pad(v: Int) = (v * dp).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Sentinel Link"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        intro = TextView(this).apply {
            textSize = 14f
            setLineSpacing(0f, 1.2f)
        }
        status = TextView(this).apply { textSize = 14f; setTypeface(typeface, Typeface.BOLD); setPadding(0, pad(12), 0, 0) }

        val nameLabel = TextView(this).apply { textSize = 13f; text = "This phone's name"; setPadding(0, pad(16), 0, 0) }
        val name = EditText(this).apply {
            setSingleLine(true)
            setText(LinkStore.myName(this@SentinelLinkActivity))
            setOnFocusChangeListener { _, focused -> if (!focused) saveName(text.toString()) }
            setOnEditorActionListener { v, _, _ -> saveName(v.text.toString()); v.clearFocus(); false }
        }
        share = SwitchMaterial(this).apply {
            text = "Share over Bluetooth"
            isChecked = LinkStore.enabled(this@SentinelLinkActivity)
            setOnCheckedChangeListener { _, on ->
                LinkStore.setEnabled(this@SentinelLinkActivity, on)
                ScanForegroundService.refreshLink(this@SentinelLinkActivity)
                refresh()
            }
            setPadding(0, pad(8), 0, pad(8))
        }

        val watchOnly = SwitchMaterial(this).apply {
            text = "Show only the other Sentinels"
            isChecked = LinkStore.watchOnly(this@SentinelLinkActivity)
            setOnCheckedChangeListener { _, on ->
                LinkStore.setWatchOnly(this@SentinelLinkActivity, on)
                refresh()
            }
            setPadding(0, pad(8), 0, 0)
        }
        val watchOnlyAbout = TextView(this).apply {
            textSize = 13f; alpha = 0.75f
            text = "While this phone is in a group, it stops its own Bluetooth, WiFi, cell tower, GPS spoofing and drone checks and the " +
                "online aircraft and Waze feeds, and sends nothing to the others: you only see what the other Sentinels send. " +
                "Your Settings stay as they are. Hardware plugged into this phone still shows here."
        }

        watchOnlyBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(watchOnly); addView(watchOnlyAbout) }

        fun button(label: String, onClick: () -> Unit) = MaterialButton(this).apply {
            text = label
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = pad(8) }
        }
        val hostButton = button("Link up a Sentinel") { pair(host = true) }
        val joinButton = button("Join a Sentinel") { pair(host = false) }
        aloneButton = button("Start a group with this phone only") { startAlone() }
        val listHeader = TextView(this).apply {
            textSize = 16f; setTypeface(typeface, Typeface.BOLD); text = "Sentinels"; setPadding(0, pad(20), 0, pad(4))
        }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val hardwareAlert = SwitchMaterial(this).apply {
            text = "Notify when their hardware stops"
            isChecked = LinkStore.hardwareAlerts(this@SentinelLinkActivity)
            setOnCheckedChangeListener { _, on -> LinkStore.setHardwareAlerts(this@SentinelLinkActivity, on) }
        }
        hardwareAlertRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(hardwareAlert, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(infoIcon(this@SentinelLinkActivity, "Each Sentinel shows the others which external hardware runs on it: USB WiFi and " +
                "Bluetooth adapters, SDR, ESP32, OUI-SPY and mesh radio, with their state and chip name, nothing else. They show " +
                "under each Sentinel above.\n\nWith this on, this phone notifies you when one that was running is unplugged or stops " +
                "with an error. Sentinels on an older version share no hardware.") { hardwareAlert.text.toString() })
        }
        leave = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Leave the group"
            setOnClickListener { confirmLeave() }
        }

        talkSection = talkSection()
        meshSection = meshSection(::button)
        mqttSection = mqttSection()

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad(16), pad(16), pad(16), pad(16))
            addView(intro); addView(status); addView(nameLabel); addView(name); addView(share); addView(alertSwitch(PhoneLink.Path.BLUETOOTH))
            addView(watchOnlyBox)
            addView(hostButton); addView(joinButton); addView(aloneButton); addView(listHeader); addView(list); addView(hardwareAlertRow); addView(talkSection); addView(meshSection); addView(mqttSection); addView(takSection()); addView(leave)
        }
        val scroll = ScrollView(this).apply { addView(column) }
        setContentView(scroll)
        scroll.applySystemBarInsets()

        refreshWhileStarted(5_000) { refresh() }
    }

    override fun onStart() {
        super.onStart()
        PhoneLink.addListener(onLinkChanged)
        MeshNode.addListener(onLinkChanged)
        MqttRelay.addListener(onLinkChanged)
    }

    override fun onPause() {
        PushToTalk.release(send = false)
        super.onPause()
    }

    override fun onStop() {
        PhoneLink.removeListener(onLinkChanged)
        MeshNode.removeListener(onLinkChanged)
        MqttRelay.removeListener(onLinkChanged)
        PhoneLink.screenLeft()
        super.onStop()
    }

    /** Push to talk: on / off, the button to hold, and the last clips heard. */
    private fun talkSection(): LinearLayout {
        val header = TextView(this).apply {
            textSize = 16f; setTypeface(typeface, Typeface.BOLD); text = "Push to talk"; setPadding(0, pad(20), 0, pad(4))
        }
        val switch = SwitchMaterial(this).apply {
            text = "Talk to the linked phones"
            isChecked = LinkStore.talkOn(this@SentinelLinkActivity)
            setOnCheckedChangeListener { _, on ->
                LinkStore.setTalkOn(this@SentinelLinkActivity, on)
                if (!on) PushToTalk.clear()
                else if (!PushToTalk.micAllowed(this@SentinelLinkActivity)) micPermission.launch(android.Manifest.permission.RECORD_AUDIO)
                refresh()
            }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(switch, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(infoIcon(this@SentinelLinkActivity, "Uses this phone's microphone and sends your voice to every phone of the group.\n\n" +
                "It records only while you hold the button, 10 seconds at most. Let go to send. A call or leaving the " +
                "screen stops it and nothing is sent.\n\nIt travels over Bluetooth to the phones close by, and through the internet relay when " +
                "you have it on. Both are encrypted with the group's key: a broker sees that something was sent, not what. It goes over " +
                "Meshtastic only if you turn that on below. A phone with the internet relay on passes on the clips it gets.\n\nThe others hear it once their alerts are done speaking, if they " +
                "have this on too and a recent version. Muting alerts mutes it. The last 5 clips can be played again; they stay in memory only, " +
                "nothing is saved.") { switch.text.toString() })
        }
        talkButton = MaterialButton(this).apply {
            minHeight = pad(72)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = pad(8) }
            TalkButton.hold(this@SentinelLinkActivity, this) { refresh() }
        }
        talkState = TextView(this).apply { textSize = 14f; setPadding(0, pad(4), 0, pad(4)) }
        fun option(label: String, about: String, on: Boolean, set: (Boolean) -> Unit): Pair<SwitchMaterial, LinearLayout> {
            val s = SwitchMaterial(this).apply { text = label; isChecked = on; setOnCheckedChangeListener { _, v -> set(v); refresh() } }
            return s to LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(s, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(infoIcon(this@SentinelLinkActivity, about) { label })
            }
        }
        val onMain = option("Button on the main screen", "The hold to talk button shows on the main screen too, while another phone, the relay or, " +
            "if you talk over it, the mesh is in reach. With nobody in reach it's hidden.", LinkStore.talkOnMain(this)) { LinkStore.setTalkOnMain(this, it) }
        val held = option("Play clips only when tapped", "A clip that comes in waits, without a sound, until you tap it here or on the main screen. " +
            "Off, it plays by itself once your alerts are done speaking.", LinkStore.talkHeld(this)) { LinkStore.setTalkHeld(this, it) }
        val mesh = option("Talk over Meshtastic", "Sends your voice through your Meshtastic node too, for phones out of Bluetooth's and the relay's reach. " +
            "Clips are then 5 seconds at most.\n\nThe voice is squeezed a lot, so it sounds like a robot. A clip takes 10 seconds or more to arrive on the usual " +
            "LongFast setting, and other packets, detections too, wait meanwhile. Everyone needs a recent version to hear it.",
            LinkStore.talkMesh(this)) { LinkStore.setTalkMesh(this, it) }
        talkMesh = mesh.first
        talkOptions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(onMain.second); addView(held.second); addView(mesh.second) }
        talkClips = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(header); addView(row); addView(talkButton); addView(talkState); addView(talkClips); addView(talkOptions)
        }
    }

    private fun refreshTalk(scanning: Boolean) {
        // A button that is being held stays as it is: disabled or hidden, it would miss the finger lifting.
        if (PushToTalk.recordingSince != 0L) return
        val on = LinkStore.talkOn(this)
        val ways = PushToTalk.ways(this)
        talkOptions.visibility = if (on) View.VISIBLE else View.GONE
        (talkMesh.parent as View).visibility = if (LinkStore.meshOn(this)) View.VISIBLE else View.GONE
        val mic = PushToTalk.micAllowed(this)
        talkButton.visibility = if (on) View.VISIBLE else View.GONE
        talkButton.isEnabled = mic && ways.isNotEmpty()
        talkButton.text = "Hold to talk"
        talkState.visibility = talkButton.visibility
        talkState.text = when {
            !mic -> "The microphone isn't allowed: you hear the others but can't talk. To allow it, turn this off and on, or use Android's settings for this app"
            !scanning -> "Works while scanning"
            ways.isEmpty() -> "No phone in reach"
            else -> "Goes to " + ways.joinToString(" and ") + ", ${PushToTalk.maxMs(this) / 1000} s at most"
        }
        talkClips.removeAllViews()
        if (on) for (h in PushToTalk.clips) talkClips.addView(MaterialButton(this, null, android.R.attr.borderlessButtonStyle).apply {
            val at = android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(h.at))
            text = "${if (h.played) "Play again" else "Play"} ${h.name}, $at, ${(h.clip.ms + 500) / 1000} s" + if (h.clip.complete) "" else ", parts missing"
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setOnClickListener { PushToTalk.play(context, h, asked = true) }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    /** Meshtastic node: on / off, which node, how it's doing, how often it sends. */
    private fun meshSection(button: (String, () -> Unit) -> MaterialButton): LinearLayout {
        val header = TextView(this).apply {
            textSize = 16f; setTypeface(typeface, Typeface.BOLD); text = "Meshtastic node"; setPadding(0, pad(20), 0, pad(4))
        }
        val about = TextView(this).apply {
            textSize = 14f
            setLineSpacing(0f, 1.2f)
            text = "Reach Sentinels kilometres away through a Meshtastic node: a LoRa board with the official firmware, " +
                "paired with this phone over Bluetooth. RF Sentinel adds a private channel named ${com.rfsentinel.app.link.MeshCodec.CHANNEL_NAME} " +
                "to the node, made from the group's key, so only your group reads it. It goes in an empty slot (1 to 7) and " +
                "RF Sentinel only sends on it: never on the primary channel 0 or a channel you set up, and never to MQTT. " +
                "Others only see encrypted packets. LoRa is slow: watchlist matches go " +
                "first, then flagged devices, then every other device, a few per packet. While RF Sentinel uses the node, " +
                "the Meshtastic app on this phone can't.\n\nEach phone needs its own board, on the same LoRa region. The mesh radio in " +
                "Settings is something else: it lists the nodes a board hears and shares nothing."
        }
        meshSwitch = SwitchMaterial(this).apply {
            text = "Use a Meshtastic node"
            isChecked = LinkStore.meshOn(this@SentinelLinkActivity)
            setOnCheckedChangeListener { _, on ->
                LinkStore.setMeshOn(this@SentinelLinkActivity, on)
                ScanForegroundService.refreshLink(this@SentinelLinkActivity)
                if (on && LinkStore.meshNode(this@SentinelLinkActivity) == null) chooseNode()
                refresh()
            }
            setPadding(0, pad(8), 0, pad(8))
        }
        meshNodeText = TextView(this).apply { textSize = 14f }
        meshStatus = TextView(this).apply {
            textSize = 14f; setPadding(0, pad(4), 0, 0)
            // "not paired - tap here to pair"
            setOnClickListener {
                if (MeshNode.needsRegion) MeshRegionDialog.show(this@SentinelLinkActivity)
                else LinkStore.meshNode(this@SentinelLinkActivity)?.let { pairMeshNode(it) }
            }
        }
        val choose = button("Choose a node") { chooseNode() }
        val quiet = SwitchMaterial(this).apply {
            text = "Silence the node's buzzer"
            isChecked = LinkStore.meshQuiet(this@SentinelLinkActivity)
            setOnCheckedChangeListener { _, on ->
                LinkStore.setMeshQuiet(this@SentinelLinkActivity, on)
                MeshNode.quietChanged()
            }
            setPadding(0, pad(8), 0, 0)
        }
        val quietAbout = TextView(this).apply {
            textSize = 13f; alpha = 0.75f
            text = "Turns off the node's external notification (buzzer, vibration and LED alerts); every other setting stays. " +
                "Switched back on when you turn this off. The node may restart once."
        }
        val intervalLabel = TextView(this).apply { textSize = 14f; setPadding(0, pad(12), 0, 0) }
        fun showInterval(s: Int) {
            intervalLabel.text = if (s == LinkStore.MESH_INTERVAL_AUTO) "Send packets: Auto, as fast as the channel allows - watchlist matches sooner"
                else "Send a packet every $s s - watchlist matches sooner"
        }
        val step = 15
        val interval = Slider(this).apply {
            valueFrom = LinkStore.MESH_INTERVAL_AUTO.toFloat()
            valueTo = LinkStore.MESH_INTERVAL_MAX.toFloat()
            stepSize = step.toFloat()
            value = (LinkStore.meshIntervalSec(this@SentinelLinkActivity) / step * step).toFloat()
                .coerceIn(valueFrom, valueTo)
            addOnChangeListener { _, v, fromUser ->
                showInterval(v.toInt())
                if (fromUser) LinkStore.setMeshIntervalSec(this@SentinelLinkActivity, v.toInt())
            }
        }
        showInterval(interval.value.toInt())
        val checkIn = SwitchMaterial(this).apply {
            text = "Check in at every interval"
            isChecked = LinkStore.meshCheckIn(this@SentinelLinkActivity)
            setOnCheckedChangeListener { _, on -> LinkStore.setMeshCheckIn(this@SentinelLinkActivity, on) }
        }
        val checkInAbout = TextView(this).apply {
            textSize = 13f; alpha = 0.75f
            text = "Sends a small packet with your position at the interval above even when nothing new was seen, so the " +
                "group hears each other regularly. Off: every 10 minutes. Uses more air time."
        }
        fun slotLabel(s: Int) = if (s == 0) "Channel slot: automatic" else "Channel slot: $s"
        lateinit var slotButton: MaterialButton
        slotButton = button(slotLabel(LinkStore.meshSlot(this))) {
            val names = arrayOf("Automatic - first empty slot") + (1..7).map { "Slot $it" }
            MaterialAlertDialogBuilder(this)
                .setTitle("Channel slot on the node")
                .setMessage("Slot 0 is the primary channel and is never used. A slot that already holds another channel isn't changed.")
                .setSingleChoiceItems(names, LinkStore.meshSlot(this)) { d, which ->
                    LinkStore.setMeshSlot(this, which)
                    slotButton.text = slotLabel(which)
                    MeshNode.slotChanged()
                    d.dismiss()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        val hopsLabel = TextView(this).apply { textSize = 14f; setPadding(0, pad(12), 0, 0) }
        fun showHops(n: Int) {
            hopsLabel.text = if (n == 1) "Hops: 1 - only nodes in range of yours pass it on"
                else "Hops: $n - relayed up to $n times (at most your node's own hop limit)"
        }
        val hops = Slider(this).apply {
            valueFrom = LinkStore.MESH_HOPS_MIN.toFloat()
            valueTo = LinkStore.MESH_HOPS_MAX.toFloat()
            stepSize = 1f
            value = LinkStore.meshHops(this@SentinelLinkActivity).toFloat()
            addOnChangeListener { _, v, fromUser ->
                showHops(v.toInt())
                if (fromUser) LinkStore.setMeshHops(this@SentinelLinkActivity, v.toInt())
            }
        }
        showHops(hops.value.toInt())
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(header); addView(about); addView(meshSwitch); addView(alertSwitch(PhoneLink.Path.MESH)); addView(meshNodeText); addView(meshStatus)
            addView(choose); addView(quiet); addView(quietAbout); addView(slotButton); addView(intervalLabel); addView(interval); addView(checkIn); addView(checkInAbout); addView(hopsLabel); addView(hops)
            setPadding(0, 0, 0, pad(12))
        }
    }

    /** Internet relay: on / off, the MQTT broker and its login, how it's doing. */
    /** Send matches to TAK ([com.rfsentinel.app.link.TakCot]): works with or without a group. */
    private fun takSection(): LinearLayout {
        val tak = com.rfsentinel.app.link.TakCot
        val header = TextView(this).apply {
            textSize = 16f; setTypeface(typeface, Typeface.BOLD); text = "TAK"; setPadding(0, pad(20), 0, pad(4))
        }
        val about = TextView(this).apply {
            textSize = 14f
            setLineSpacing(0f, 1.2f)
            text = "Each logged match also shows on ATAK, WinTAK or iTAK as a Cursor on Target marker where this phone was when " +
                "it heard it, refreshed at most every 30 seconds and greyed after 10 minutes. It goes over UDP, unencrypted, to " +
                "TAK's multicast ${tak.DEFAULT_TARGET}, which ATAK on this phone or the same WiFi hears, or to the host:port " +
                "of a TAK server's UDP input. Nothing is sent while it's off."
        }
        val address = EditText(this).apply {
            setSingleLine(true)
            hint = tak.DEFAULT_TARGET
            setText(Prefs.takTarget(this@SentinelLinkActivity))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            fun commit() {
                val t = text.toString().trim()
                if (t.isNotEmpty() && tak.parse(t) == null) {
                    Toast.makeText(this@SentinelLinkActivity, "Not an address: host or host:port", Toast.LENGTH_LONG).show()
                    setText(Prefs.takTarget(this@SentinelLinkActivity)); return
                }
                Prefs.setTakTarget(this@SentinelLinkActivity, t)
            }
            setOnFocusChangeListener { _, focused -> if (!focused) commit() }
            setOnEditorActionListener { v, _, _ -> commit(); v.clearFocus(); false }
        }
        val switch = SwitchMaterial(this).apply {
            text = "Send matches to TAK"
            isChecked = Prefs.takOn(this@SentinelLinkActivity)
            setOnCheckedChangeListener { _, on -> Prefs.setTakOn(this@SentinelLinkActivity, on) }
            setPadding(0, pad(8), 0, pad(8))
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(header); addView(about); addView(switch); addView(address)
            setPadding(0, 0, 0, pad(12))
        }
    }

    private fun mqttSection(): LinearLayout {
        val header = TextView(this).apply {
            textSize = 16f; setTypeface(typeface, Typeface.BOLD); text = "Internet relay"; setPadding(0, pad(20), 0, pad(4))
        }
        val about = TextView(this).apply {
            textSize = 14f
            setLineSpacing(0f, 1.2f)
            text = "Reach Sentinels anywhere through an MQTT broker you choose, like your own Mosquitto server. Every phone " +
                "of the group sets the same broker. Packets are encrypted with the group's key before they leave the phone, " +
                "on a topic made from it: the broker only sees encrypted bytes, your IP address and when you send. " +
                "mqtts:// connects with TLS (port 8883 unless you give one); mqtt:// doesn't, so the username and password " +
                "go unencrypted - use it only on a network you trust. A broker with its own self-signed certificate: turn " +
                "Check the certificate off. Uses mobile data: a few small packets a minute.\n\n" +
                "A phone that has the relay on passes on what it gets from the group over Bluetooth and its Meshtastic node, boards included. " +
                "With a node, it also passes watchlist matches and alerts from the internet on to the mesh, and commands to a board.\n\nNo server of your own? Just " +
                "switch it on: with no broker set it uses the free public broker ${LinkStore.MQTT_DEFAULT_BROKER.removePrefix("mqtts://")}. " +
                "Do the same on every phone of the group."
        }
        var brokerEdit: EditText? = null
        val switch = SwitchMaterial(this).apply {
            text = "Use an MQTT broker"
            isChecked = LinkStore.mqttOn(this@SentinelLinkActivity)
            setOnCheckedChangeListener { _, on ->
                LinkStore.setMqttOn(this@SentinelLinkActivity, on)
                if (on && LinkStore.mqttBroker(this@SentinelLinkActivity).isBlank()) {
                    LinkStore.setMqttBroker(this@SentinelLinkActivity, LinkStore.MQTT_DEFAULT_BROKER)
                    brokerEdit?.setText(LinkStore.MQTT_DEFAULT_BROKER)
                }
                ScanForegroundService.refreshLink(this@SentinelLinkActivity)
                refresh()
            }
            setPadding(0, pad(8), 0, pad(8))
        }
        fun field(label: String, hint: String, value: String, password: Boolean, save: (String) -> Unit): List<View> {
            val l = TextView(this).apply { textSize = 13f; text = label; setPadding(0, pad(8), 0, 0) }
            val e = EditText(this).apply {
                setSingleLine(true)
                this.hint = hint
                setText(value)
                inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                var saved = value
                fun commit() {
                    val t = text.toString()
                    if (t == saved) return
                    saved = t
                    save(t)
                    ScanForegroundService.refreshLink(this@SentinelLinkActivity)
                    refresh()
                }
                setOnFocusChangeListener { _, focused -> if (!focused) commit() }
                setOnEditorActionListener { v, _, _ -> commit(); v.clearFocus(); false }
            }
            return listOf(l, e)
        }
        val ctx = this
        val views = field("Broker", "mqtts://broker.example.com:8883", LinkStore.mqttBroker(ctx), false) { LinkStore.setMqttBroker(ctx, it) } +
            field("Username", "Optional", LinkStore.mqttUser(ctx), false) { LinkStore.setMqttUser(ctx, it) } +
            field("Password", "Optional", LinkStore.mqttPassword(ctx).orEmpty(), true) { LinkStore.setMqttPassword(ctx, it) }
        brokerEdit = views[1] as EditText
        val checkCert = SwitchMaterial(this).apply {
            text = "Check the certificate"
            isChecked = LinkStore.mqttCheckCert(ctx)
            setOnCheckedChangeListener { _, on ->
                LinkStore.setMqttCheckCert(ctx, on)
                ScanForegroundService.refreshLink(ctx)
                refresh()
            }
            setPadding(0, pad(8), 0, 0)
        }
        val plain = SwitchMaterial(this).apply {
            text = "Readable JSON for your own tools"
            isChecked = LinkStore.mqttPlain(ctx)
            setOnCheckedChangeListener { b, on ->
                if (on && LinkStore.publicBroker(LinkStore.mqttBroker(ctx))) {
                    b.isChecked = false
                    Toast.makeText(ctx, "Only on your own broker: the default one is public, anyone could read where you are", Toast.LENGTH_LONG).show()
                    return@setOnCheckedChangeListener
                }
                if (!on) { LinkStore.setMqttPlain(ctx, false); ScanForegroundService.refreshLink(ctx); refresh(); return@setOnCheckedChangeListener }
                MaterialAlertDialogBuilder(ctx)
                    .setTitle("Readable JSON")
                    .setMessage("Each packet also goes out unencrypted as JSON on the group's topic + /json: your position, the devices " +
                        "and what they matched. The position is left out while the phone has no GPS fix within 50 m. The encrypted packets " +
                        "still go out on the topic itself: other Sentinels read those.\n\nAnyone who can read your broker can read it. " +
                        "Use your own broker, with a password and mqtts://.")
                    .setPositiveButton("Turn on") { _, _ -> LinkStore.setMqttPlain(ctx, true); ScanForegroundService.refreshLink(ctx); refresh() }
                    .setNegativeButton("Cancel") { _, _ -> b.isChecked = false }
                    .setOnCancelListener { b.isChecked = false }
                    .show()
            }
            setPadding(0, pad(8), 0, 0)
        }
        mqttStatus = TextView(this).apply { textSize = 14f; setPadding(0, pad(8), 0, 0) }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(header); addView(about); addView(switch); addView(alertSwitch(PhoneLink.Path.NET))
            views.forEach { addView(it) }
            addView(checkCert); addView(plain); addView(mqttStatus)
            if (LinkStore.boardNetCapable(ctx)) addView(MaterialButton(ctx, null, android.R.attr.borderlessButtonStyle).apply {
                text = boardWifiLabel()
                setOnClickListener { boardWifi(this) }
                boardWifiButton = this
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(MaterialButton(ctx).apply {
                text = "Sign in to the board's WiFi"
                visibility = View.GONE
                setOnClickListener { BoardSignIn.show(this@SentinelLinkActivity) }
                boardSignIn = this
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            setPadding(0, 0, 0, pad(12))
        }
    }

    /** Alerts for what comes this way, so the mesh can stay quiet while Sentinels nearby still alert (or the reverse). */
    private fun alertSwitch(path: PhoneLink.Path) = SwitchMaterial(this).apply {
        text = "Alert for what they hear"
        isChecked = LinkStore.alerts(this@SentinelLinkActivity, path)
        setOnCheckedChangeListener { _, on -> LinkStore.setAlerts(this@SentinelLinkActivity, path, on) }
        setPadding(0, pad(4), 0, pad(8))
    }

    /** Lists the Meshtastic nodes nearby; the one tapped is paired (Android asks for its PIN) and used. */
    @android.annotation.SuppressLint("MissingPermission") // withPermission asks first
    private fun chooseNode() = withPermission {
        val names = ArrayList<String>()
        val addresses = ArrayList<String>()
        // The boards this phone already uses stop showing up in searches while they're connected.
        com.rfsentinel.app.esp.MeshBle.states.filter { it.meshtastic }.map { it.address }.forEach { board ->
            addresses += board
            names += (runCatching { getSystemService(android.bluetooth.BluetoothManager::class.java).adapter.getRemoteDevice(board).name }.getOrNull() ?: "RFS-32 board") + "  ·  connected"
        }
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, names)
        val hint = TextView(this).apply {
            textSize = 14f
            text = "Looking for Meshtastic nodes nearby… Turn the node on, keep it close, and close the Meshtastic app if it's connected to it."
            setPadding(pad(24), pad(12), pad(24), pad(8))
        }
        val listView = ListView(this).apply { this.adapter = adapter }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(hint); addView(listView) }
        var stop: (() -> Unit)? = null
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Choose a Meshtastic node")
            .setView(body)
            .setNegativeButton("Cancel", null)
            .create()
        listView.setOnItemClickListener { _, _, i, _ ->
            val address = addresses.getOrNull(i) ?: return@setOnItemClickListener
            stop?.invoke(); stop = null
            LinkStore.setMeshNode(this, address, names[i].substringBefore("  ·  "))
            LinkStore.setMeshOn(this, true)
            meshSwitch.isChecked = true
            pairMeshNode(address)
            ScanForegroundService.refreshLink(this)
            dialog.dismiss()
            refresh()
        }
        dialog.setOnDismissListener { stop?.invoke(); stop = null }
        stop = MeshNode.find(this) { name, address, rssi ->
            val label = "$name  ·  $rssi dBm"
            val i = addresses.indexOf(address)
            if (i >= 0) names[i] = label else { addresses += address; names += label }
            adapter.notifyDataSetChanged()
        }
        if (stop == null) { Toast.makeText(this, "Turn Bluetooth on first", Toast.LENGTH_LONG).show(); return@withPermission }
        dialog.show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // From the "Pair your Meshtastic node" notification: asked here, in front, Android shows its PIN dialog.
        if (intent.getBooleanExtra(EXTRA_PAIR, false)) {
            intent.removeExtra(EXTRA_PAIR)
            LinkStore.meshNode(this)?.let { pairMeshNode(it) }
        }
        if (intent.getBooleanExtra(EXTRA_BOARD_WIFI, false)) {
            intent.removeExtra(EXTRA_BOARD_WIFI)
            if (LinkStore.hasGroup(this)) boardWifiButton?.let { boardWifi(it) }
        }
    }

    /** Asks Android to pair with the node, from this screen so its PIN dialog shows (not a notification). */
    private fun pairMeshNode(address: String) {
        com.rfsentinel.app.util.NotificationHelper.cancelMeshPairing(this)
        if (MeshNode.pair(this, address))
            Toast.makeText(this, "Android asks for a PIN: it's on the node's screen, or 123456", Toast.LENGTH_LONG).show()
    }

    override fun onDestroy() {
        if (pairDialog?.isShowing == true) PhoneLink.cancelPairing()
        pairDialog = null
        super.onDestroy()
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    /** A group of one: enough for boards that watch by themselves, a mesh node or the relay. Phones can join later. */
    private fun startAlone() {
        if (!LinkStore.hasGroup(this)) {
            LinkStore.createGroup(this)
            PhoneLink.groupChanged()
            ScanForegroundService.refreshLink(this)
        }
        refresh()
    }

    private fun saveName(text: String) {
        if (text.trim() == LinkStore.myName(this)) return
        LinkStore.setMyName(this, text)
        PhoneLink.meChanged()
    }

    private fun refresh() {
        if (isFinishing) return
        val ownOff = LinkStore.ownSensorsOff(this)
        if (ownOffApplied != null && ownOff != ownOffApplied && ScanForegroundService.isRunning) ScanForegroundService.start(this)
        ownOffApplied = ownOff
        val grouped = LinkStore.hasGroup(this)
        val scanning = ScanForegroundService.isRunning
        intro.text = if (!grouped) LinkGuide.STEPS else INTRO_LINKED
        status.text = if (!grouped) "Not linked yet" else listOfNotNull(
            LinkGuide.phones(LinkStore.members(this).size, PhoneLink.linked.size),
            LinkGuide.bluetooth(LinkStore.enabled(this), scanning, PhoneLink.status),
            LinkGuide.mesh(LinkStore.meshOn(this), LinkStore.meshNode(this) != null, scanning, MeshNode.needsRegion, MeshNode.status),
            LinkGuide.relay(LinkStore.mqttOn(this), scanning, MqttRelay.status)
        ).joinToString("\n")
        share.visibility = if (grouped) View.VISIBLE else View.GONE
        watchOnlyBox.visibility = if (grouped) View.VISIBLE else View.GONE
        leave.visibility = if (grouped) View.VISIBLE else View.GONE
        aloneButton.visibility = if (grouped) View.GONE else View.VISIBLE
        hardwareAlertRow.visibility = if (grouped) View.VISIBLE else View.GONE
        talkSection.visibility = if (grouped) View.VISIBLE else View.GONE
        refreshTalk(scanning)
        meshSection.visibility = if (grouped) View.VISIBLE else View.GONE
        mqttSection.visibility = if (grouped) View.VISIBLE else View.GONE
        boardSignIn?.visibility = if (com.rfsentinel.app.esp.SentinelBoard.signInWanted(this) != null) View.VISIBLE else View.GONE
        mqttStatus.text = when {
            !LinkStore.mqttOn(this) -> "Off"
            LinkStore.mqttBroker(this).isBlank() -> "Set the broker"
            MqttRelay.parse(LinkStore.mqttBroker(this)) == null -> "Not a broker address: mqtts://host or mqtt://host:port"
            !ScanForegroundService.isRunning -> "Starts while scanning"
            else -> MqttRelay.status.ifBlank { "Starting…" } +
                (MqttRelay.lastSent.takeIf { it > 0 && MqttRelay.ready }?.let { LinkGuide.sent(System.currentTimeMillis() - it) } ?: "") +
                com.rfsentinel.app.esp.BoardNet.line(LinkStore.boardNetOn(this), com.rfsentinel.app.esp.SentinelBoard.links.firstNotNullOfOrNull { it.netWord })
        }
        meshNodeText.text = LinkStore.meshNodeName(this)?.let { "Node: $it" } ?: "No node chosen yet"
        meshStatus.text = when {
            !LinkStore.meshOn(this) -> "Off"
            LinkStore.meshNode(this) == null -> "Choose a node"
            !ScanForegroundService.isRunning -> "Starts while scanning"
            else -> MeshNode.status.ifBlank { "Starting…" } +
                (MeshNode.lastSent.takeIf { it > 0 }?.let { " · sent " + DateUtils.getRelativeTimeSpanString(it, System.currentTimeMillis(), DateUtils.SECOND_IN_MILLIS) } ?: "") +
                // Heard: an RF Sentinel packet came in on the channel (sent but never heard: the other node isn't reached).
                (MeshNode.lastHeard.takeIf { it > 0 }?.let { " · heard " + DateUtils.getRelativeTimeSpanString(it, System.currentTimeMillis(), DateUtils.SECOND_IN_MILLIS) } ?: MeshNode.quietWords().let { if (it.isEmpty()) "" else " · $it" }) +
                (PhoneLink.meshForeign.takeIf { it > 0 }?.let { " · $it from another group or version" } ?: "") +
                (PhoneLink.meshStale.takeIf { it > 0 }?.let { " · $it too old (check the phones' clocks)" } ?: "")
        }

        list.removeAllViews()
        val members = LinkStore.members(this)
        if (members.isEmpty()) {
            list.addView(TextView(this).apply {
                textSize = 14f
                text = if (grouped) "Only this phone so far. Boards you let watch without the phone show up here once they send something. " +
                    "To add a phone, tap \"Link up a Sentinel\" here and \"Join a Sentinel\" on it."
                else "None yet. On two phones near each other, tap \"Link up a Sentinel\" on one and \"Join a Sentinel\" on the other."
            })
            return
        }
        val linked = PhoneLink.linked.associateBy { it.id }
        val now = System.currentTimeMillis()
        for (m in members) {
            val heard = PhoneLink.lastHeard[m.id]
            val overMesh = PhoneLink.lastHeardMesh[m.id]
            val overNet = PhoneLink.lastHeardNet[m.id]
            val detail = when {
                // The mesh too, so it can be checked with both phones side by side.
                linked.containsKey(m.id) -> "Linked now" + listOfNotNull(
                    overMesh?.let { " · over the mesh " + DateUtils.getRelativeTimeSpanString(it, now, DateUtils.MINUTE_IN_MILLIS) },
                    overNet?.let { " · over the internet relay " + DateUtils.getRelativeTimeSpanString(it, now, DateUtils.MINUTE_IN_MILLIS) }
                ).joinToString("")
                overMesh != null && overMesh == heard ->
                    "Over the mesh · last heard " + DateUtils.getRelativeTimeSpanString(overMesh, now, DateUtils.MINUTE_IN_MILLIS)
                overNet != null && overNet == heard ->
                    "Over the internet relay · last heard " + DateUtils.getRelativeTimeSpanString(overNet, now, DateUtils.MINUTE_IN_MILLIS)
                heard != null -> "Last heard " + DateUtils.getRelativeTimeSpanString(heard, now, DateUtils.MINUTE_IN_MILLIS)
                com.rfsentinel.app.esp.SentinelBoard.linked(m.id) != null -> "Paired with this phone · nothing sent by itself yet"
                BoardControl.isBoard(this, m.id) -> "Nothing received from it yet"
                else -> "Not in reach"
            }
            list.addView(TextView(this).apply {
                textSize = 15f
                setPadding(0, pad(6), 0, pad(6))
                text = "${m.name}\n$detail" + BoardControl.text(m.id).let { if (it.isEmpty()) "" else "\n$it" }
            })
            if (BoardControl.isBoard(this, m.id)) list.addView(MaterialButton(this, null, android.R.attr.borderlessButtonStyle).apply {
                text = "Control this board"
                contentDescription = "Control ${m.name}"
                setOnClickListener { controlBoard(m.id, m.name) }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            for (hw in LinkHardware.of(m.id, now)) {
                list.addView(hardwareCards.cardFor(hw.status), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = pad(4) })
            }
        }
    }

    /** What a board of the group can be told, over its own link, the mesh or another phone ([BoardControl]). */
    private fun controlBoard(id: Long, name: String) {
        val s = BoardControl.state(id)
        val items = ArrayList<Pair<String, Int>>()
        items += "Ask how it is" to BoardControl.STATE
        if (s?.watching != true) items += "Start watching" to BoardControl.WATCH
        if (s?.watching != false) items += "Stop watching" to BoardControl.STOP
        if (s?.saving != true) items += "Save power: listen 15 seconds a minute" to BoardControl.SAVE_POWER
        if (s?.saving != false) items += "Listen all the time" to BoardControl.FULL_POWER
        items += "Restart the board" to BoardControl.RESTART
        MaterialAlertDialogBuilder(this)
            .setTitle(name)
            .setItems(items.map { it.first }.toTypedArray()) { _, i ->
                val restart = "The board restarts once it gets this. It's back in about a minute.".takeIf { items[i].second == BoardControl.RESTART }
                (BoardControl.send(this, id, items[i].second) ?: restart)?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private var boardSignIn: MaterialButton? = null
    private var boardWifiButton: MaterialButton? = null

    /** The board sends to the broker by itself over the user's WiFi ([com.rfsentinel.app.esp.BoardNet]). */
    private fun boardWifi(button: MaterialButton) {
        val name = EditText(this).apply {
            hint = "Choose your WiFi  ▾"; setSingleLine(true); setText(LinkStore.boardWifi(this@SentinelLinkActivity))
            // A list to tap, not a name to type: one wrong sign and the board never finds it.
            keyListener = null; isFocusable = false; showSoftInputOnFocus = false
            setOnFocusChangeListener { _, has -> if (!has && keyListener == null) isFocusable = false }
        }
        // An error's words show only on a field with the focus.
        fun wrong(why: String) { name.isFocusableInTouchMode = true; name.requestFocus(); name.error = why }
        val password = EditText(this).apply {
            hint = "WiFi password"; setSingleLine(true); setText(LinkStore.boardWifiPassword(this@SentinelLinkActivity))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        fun typeName() {
            name.setOnClickListener(null)
            name.hint = "WiFi name, 2.4 GHz"
            name.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            name.showSoftInputOnFocus = true
            name.isFocusableInTouchMode = true
            name.requestFocus()
            name.setSelection(name.text.length)
        }
        fun choose() = pickWifi(::typeName) { if (it != name.text.toString()) password.setText(""); name.setText(it); name.error = null; password.requestFocus() }
        name.setOnClickListener { choose() }
        val see = com.google.android.material.checkbox.MaterialCheckBox(this).apply {
            text = "Show password"
            setOnCheckedChangeListener { _, on ->
                password.transformationMethod = if (on) null else android.text.method.PasswordTransformationMethod.getInstance()
                password.setSelection(password.text.length)
            }
        }
        val times = com.rfsentinel.app.esp.BoardNet.EVERY_S
        var every = LinkStore.boardNetEvery(this).takeIf { it in times } ?: times.last()
        fun time(s: Int) = if (s < 60) "$s s" else "${s / 60} min"
        val everyText = TextView(this).apply { textSize = 14f; setPadding(0, pad(12), 0, 0); text = "Sends every ${time(every)}" }
        val slider = Slider(this).apply {
            valueFrom = 0f; valueTo = (times.size - 1).toFloat(); stepSize = 1f; value = times.indexOf(every).toFloat()
            contentDescription = "Time between two sends"
            setLabelFormatter { time(times[it.toInt()]) }
            addOnChangeListener { _, v, _ -> every = times[v.toInt()]; everyText.text = "Sends every ${time(every)}" }
        }
        val mac = com.rfsentinel.app.esp.SentinelBoard.links.firstNotNullOfOrNull { l -> l.address?.let(com.rfsentinel.app.esp.BoardNet::routerMac) }
        // Under the fields: with it above them, the password and the buttons were off the screen.
        val more = TextView(this).apply {
            textSize = 14f; setPadding(0, pad(8), 0, pad(8))
            text = "Keep watching without the phone is off: the board sends nothing by itself. Tap Turn on to start it.\n\n"
                .takeIf { LinkStore.boardNetOn(this@SentinelLinkActivity) && !com.rfsentinel.app.util.Prefs.boardAlone(this@SentinelLinkActivity) }.orEmpty() +
                com.rfsentinel.app.esp.SentinelBoard.links.map { it.netState }.firstOrNull { it.isNotEmpty() }
                ?.takeIf { LinkStore.boardNetOn(this@SentinelLinkActivity) }?.let { "Board: $it\n\n" }.orEmpty() +
                "A new watchlist match goes out within a minute. While it sends, the board doesn't listen on WiFi, only on Bluetooth: " +
                "the shorter the time, the more WiFi devices it misses and the more battery it uses. Less than 5 min needs firmware 0.5.4.\n\n" +
                mac?.let { "In your router's list, the board is $it.\n\n" }.orEmpty() +
                "The packets are " +
                "encrypted with the group's key, but the board doesn't check the broker's certificate.\n\n" +
                "If the WiFi has a sign-in page, like in a hotel or a café, a Sign in button shows up on the Sentinel Link screen: you " +
                "sign in on this phone. To find that page, the board asks a Google address, as Android does. Needs firmware 0.5.2.\n\n" +
                "With the board connected, Turn on also tests the WiFi right away and says what's wrong. It sends once the phone is out " +
                "of its reach or Bluetooth is off."
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(pad(24), pad(8), pad(24), 0); addView(name); addView(password); addView(see); addView(everyText); addView(slider); addView(more)
        }
        fun save(on: Boolean) {
            LinkStore.setBoardNetOn(this, on)
            // Without it the board does nothing on its own, over WiFi either.
            if (on && !com.rfsentinel.app.util.Prefs.boardAlone(this)) {
                com.rfsentinel.app.esp.SentinelBoard.control(com.rfsentinel.app.link.BoardControl.WATCH)
                com.rfsentinel.app.util.Prefs.setBoardAlone(this, true)
            }
            com.rfsentinel.app.esp.SentinelBoard.applyRelay()
            button.text = boardWifiLabel()
            refresh()
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Board sends over your WiFi")
            .setForm(box, "With no phone near, the board joins this WiFi for a few seconds and sends what it heard to the broker above.\n\n" +
                "The network and the broker see the board's IP address, and anyone holding the board could read the passwords it keeps. " +
                "A guest network is a good choice.\n\nThis also turns on Keep watching without the phone, in Settings › Hardware: " +
                "the board listens by itself when the phone leaves, and sends over LoRa too if it has it.")
            .setPositiveButton("Turn on", null)
            .setNegativeButton("Cancel", null)
        if (LinkStore.boardNetOn(this)) dialog.setNeutralButton("Turn off") { _, _ -> LinkStore.setBoardWifi(this, "", ""); save(false) }
        val shown = dialog.show()
        if (name.text.isEmpty() || LinkStore.boardNetWord(this) == "nonet") choose()
        var kept: String? = null // a name the user insists on, a network that isn't in range now
        // Stays open when something doesn't fit.
        shown.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val n = name.text.toString(); val p = password.text.toString()
            val size = p.toByteArray().size
            val meant = com.rfsentinel.app.esp.BoardNet.meant(n, wifiNearby())
            when {
                meant != null && n != kept -> { kept = n; wrong("Nearby it's written $meant. Tap Turn on again to keep yours") }
                n.isEmpty() || n.toByteArray().size > 32 -> wrong(if (n.isEmpty()) "Choose your WiFi" else "32 characters at most")
                size != 0 && size !in 8..63 -> password.error = "8 to 63 characters, or empty for an open network"
                else -> {
                    if (LinkStore.mqttBroker(this).isBlank()) LinkStore.setMqttBroker(this, LinkStore.MQTT_DEFAULT_BROKER)
                    if (MqttRelay.parse(LinkStore.mqttBroker(this))?.host?.endsWith(".local", ignoreCase = true) == true) {
                        wrong("The board can't find a .local broker: use its IP address"); return@setOnClickListener
                    }
                    LinkStore.setBoardWifi(this, n, p)
                    LinkStore.setBoardNetEvery(this, every)
                    if (com.rfsentinel.app.esp.BoardNet.setup(n, p, MqttRelay.parse(LinkStore.mqttBroker(this)) ?: run {
                            wrong("Set a valid broker first"); return@setOnClickListener
                        }, LinkStore.mqttUser(this), LinkStore.mqttPassword(this).orEmpty(), ByteArray(8)) == null) {
                        wrong("The broker's name, username or password is too long for the board"); return@setOnClickListener
                    }
                    save(true); shown.dismiss()
                    BoardSignIn.test(this, change = { boardWifi(button) }) {
                        if (!isFinishing && BoardNetOffer.missing(true, LinkStore.mqttOn(this), LinkStore.hasGroup(this))) BoardNetOffer.show(this) { recreate() }
                    }
                    if (com.rfsentinel.app.esp.SentinelBoard.links.none { it.linkedId != null })
                        Toast.makeText(this, "The board gets it when this phone next connects to it", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** The 2.4 GHz networks the board or this phone heard lately. */
    @android.annotation.SuppressLint("MissingPermission") // refused: an empty list, and the text says why
    private fun wifiNearby(): List<String> {
        val wifi = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
        @Suppress("DEPRECATION")
        return com.rfsentinel.app.esp.BoardNet.choices(runCatching { wifi.scanResults }.getOrNull().orEmpty().map {
            com.rfsentinel.app.esp.BoardNet.Seen(it.SSID?.removeSurrounding("\"").orEmpty(), it.frequency, it.level, it.capabilities.orEmpty())
        } + com.rfsentinel.app.esp.SentinelBoard.networks())
    }

    private fun pickWifi(type: () -> Unit, picked: (String) -> Unit) {
        val names = wifiNearby()
        val dialog = MaterialAlertDialogBuilder(this).setTitle("Choose your WiFi, 2.4 GHz").setNegativeButton("Cancel", null)
            .setNeutralButton("Type its name") { _, _ -> type() }
        if (names.isEmpty()) dialog.setMessage("None heard yet. Scan for a minute with the board connected, then come back, or type the name.")
        else dialog.setItems(names.toTypedArray()) { _, i -> picked(names[i]) }
        dialog.show()
    }

    private fun boardWifiLabel() = "Board sends over your WiFi: " + if (LinkStore.boardNetOn(this)) "on" else "off"

    private fun confirmLeave() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Leave the group?")
            .setMessage("This phone stops sharing with the other Sentinels and forgets the group. The others keep it on their " +
                "list; to link again, join one of them.")
            .setPositiveButton("Leave") { _, _ ->
                LinkStore.leave(this)
                PhoneLink.groupChanged()
                ScanForegroundService.refreshLink(this)
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pair(host: Boolean) {
        val others = LinkStore.members(this).size
        if (!host && others > 0) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Join another group?")
                .setMessage("This phone is linked with $others Sentinel${if (others == 1) "" else "s"}. Joining leaves that group for the " +
                    "other phone's. To add a phone to this group instead, tap \"Link up a Sentinel\" here and \"Join a Sentinel\" on the new phone.")
                .setPositiveButton("Join") { _, _ -> withPermission { startPairing(false) } }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        withPermission { startPairing(host) }
    }

    private fun withPermission(action: () -> Unit) {
        if (PhoneLink.canUse(this) && (Build.VERSION.SDK_INT < 31 ||
                checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN) == android.content.pm.PackageManager.PERMISSION_GRANTED)) {
            action(); return
        }
        pending = action
        permissions.launch(if (Build.VERSION.SDK_INT >= 31) arrayOf(
            android.Manifest.permission.BLUETOOTH_CONNECT, android.Manifest.permission.BLUETOOTH_ADVERTISE,
            android.Manifest.permission.BLUETOOTH_SCAN) else emptyArray())
    }

    private fun startPairing(host: Boolean) {
        val messageView = TextView(this).apply { textSize = 15f; gravity = Gravity.CENTER }
        val codeView = TextView(this).apply {
            textSize = 40f
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.15f
            gravity = Gravity.CENTER
            setPadding(0, pad(16), 0, pad(8))
            visibility = View.GONE
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad(24), pad(16), pad(24), 0)
            addView(codeView); addView(messageView)
        }
        // Joining: the phones waiting nearby, under the same text the code shows in, in the look of the board chooser.
        val phones = object : ArrayAdapter<PhoneLink.Nearby>(this, android.R.layout.simple_list_item_1) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply {
                    val p = getItem(position)!!
                    text = BoardPicker.twoLines(p.name.ifEmpty { "RF Sentinel phone" }, "waiting to be linked · ${p.rssi} dBm")
                    BoardPicker.asRow(this)
                }
        }
        val view = if (host) body else ListView(this).apply {
            addHeaderView(body, null, false)
            adapter = phones
            setOnItemClickListener { _, _, i, _ -> phones.getItem(i - headerViewsCount)?.let { PhoneLink.pick(it.tag) } }
        }
        if (!host) messageView.text = LOOKING
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(if (host) "Link up a Sentinel" else "Join a Sentinel")
            .setView(view)
            .setPositiveButton("Confirm", null)
            .setNegativeButton("Cancel") { _, _ -> PhoneLink.cancelPairing() }
            .setCancelable(false)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
                isEnabled = false
                setOnClickListener {
                    isEnabled = false
                    PhoneLink.confirmCode()
                }
            }
        }
        dialog.show()
        pairDialog = dialog

        val listener = object : PhoneLink.PairListener {
            // Any news but the list means a phone was picked.
            override fun onStatus(text: String) { messageView.text = text; phones.clear() }
            override fun onPhones(list: List<PhoneLink.Nearby>) {
                messageView.text = if (list.isEmpty()) LOOKING else PICK
                phones.setNotifyOnChange(false)
                phones.clear(); phones.addAll(list)
                phones.notifyDataSetChanged()
            }
            override fun onCode(code: String, old: Boolean) {
                codeView.text = code.substring(0, 3) + " " + code.substring(3)
                codeView.visibility = View.VISIBLE
                messageView.text = if (old) "Less secure: the other phone seems to have an older RF Sentinel. Better update it first. " +
                    "Already up to date, or a different code? Cancel, someone may be interfering."
                    else "Check that the other phone shows the same code and no warning, then tap Confirm on both. Different code or a warning? Cancel."
                dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply { isEnabled = true; if (old) text = "Link anyway" }
            }
            override fun onLinked(name: String) {
                if (pairDialog === dialog) pairDialog = null
                dialog.dismiss()
                ScanForegroundService.refreshLink(this@SentinelLinkActivity)
                refresh()
                MaterialAlertDialogBuilder(this@SentinelLinkActivity)
                    .setTitle("Linked")
                    .setMessage("Linked with $name. " + (if (ScanForegroundService.isRunning) "Sharing starts now."
                        else "Sharing starts when both phones scan.") +
                        " Close together they use Bluetooth. To share far apart, set up a LoRa board on each phone, or the internet relay, on this screen.")
                    .setPositiveButton("OK", null)
                    .show()
            }
            override fun onEnded(message: String) {
                if (pairDialog === dialog) pairDialog = null
                dialog.dismiss()
                Toast.makeText(this@SentinelLinkActivity, message, Toast.LENGTH_LONG).show()
            }
        }
        if (host) PhoneLink.host(this, listener) else PhoneLink.join(this, listener)
    }
}
