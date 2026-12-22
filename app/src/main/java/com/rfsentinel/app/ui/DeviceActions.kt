package com.rfsentinel.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.rfsentinel.app.BuildConfig
import com.rfsentinel.app.data.AppDatabase
import com.rfsentinel.app.data.Favorites
import com.rfsentinel.app.data.TrustRules
import com.rfsentinel.app.data.TrustedNetworks
import com.rfsentinel.app.data.WhitelistCache
import com.rfsentinel.app.data.WhitelistEntity
import com.rfsentinel.app.databinding.DialogAddWatchlistBinding
import com.rfsentinel.app.detect.SignatureReport
import com.rfsentinel.app.oui.OuiEntry
import com.rfsentinel.app.oui.OuiWatchlist
import com.rfsentinel.app.service.DeviceRegistry
import com.rfsentinel.app.util.MacUtil
import kotlinx.coroutines.launch

/** Actions on one device, shared by the list, the radar and the detail screen. */
object DeviceActions {

    /**
     * A logged match: the device's details, or for a police aircraft or a Waze report the map on it -
     * where it is now while the feed still has it, else where it was logged.
     */
    fun openDetection(activity: AppCompatActivity, d: com.rfsentinel.app.data.DetectionEntity) {
        // Internet alerts are logged as "AIR <ICAO address>" / "WAZE <report id>" (their alert key).
        val key = d.mac.takeIf { d.source == "ONLINE" && ' ' in it }?.let { it.substringBefore(' ').lowercase() + ":" + it.substringAfter(' ') }
        val intent = key?.let { MapActivity.onlineIntent(activity, it, d.latitude, d.longitude) }
        if (key == null || intent == null) { openDetails(activity, d.mac); return }
        if (d.latitude == null && !MapActivity.onlineIsLive(key)) {
            android.widget.Toast.makeText(activity, "Its position wasn't saved (GPS tagging off) and it's no longer current",
                android.widget.Toast.LENGTH_LONG).show()
            return
        }
        activity.startActivity(intent)
    }

    fun openDetails(activity: AppCompatActivity, mac: String) {
        activity.startActivity(
            Intent(activity, DeviceDetailActivity::class.java).putExtra(DeviceDetailActivity.EXTRA_MAC, mac)
        )
    }

    /**
     * Your own watchlist entries this device is on: its address, its WPS UUID, probe fingerprint or probe shape,
     * and a name-start rule its [name] matches. The device page's button, its click and the long-press menu all
     * use this, so they agree.
     */
    fun watchEntries(mac: String, name: String?): List<OuiEntry> {
        val probe = com.rfsentinel.app.usb.ProbeIntel.of(mac)
        val named = name?.trimStart().orEmpty()
        return listOfNotNull(OuiWatchlist.customAddressEntry(mac)) + listOfNotNull(
            probe?.wps?.uuid?.let { com.rfsentinel.app.usb.ProbeIntel.uuidKey(it) },
            probe?.fingerprint,
            probe?.skeleton?.let { com.rfsentinel.app.usb.ProbeIntel.shapeKey(it) }
        ).mapNotNull { OuiWatchlist.customEntry(OuiEntry.FINGERPRINT + it) } +
            if (named.isEmpty()) emptyList() else OuiWatchlist.allEntries().filter {
                it.isCustom && it.isStartsRule && named.startsWith(it.ruleText, ignoreCase = true)
            }
    }

    /** Takes [entry] off the watchlist, with Undo. */
    fun removeWatch(activity: AppCompatActivity, entry: OuiEntry) {
        OuiWatchlist.removeCustomEntry(activity, entry.prefix)
        com.rfsentinel.app.util.Undo.show(activity, "Removed ${entry.prefix} from the watchlist") {
            OuiWatchlist.addCustomEntry(activity, entry)
        }
    }

    /** A device already on the watchlist: take it off one of the ways it is on, or add another way. */
    fun watchlistMenu(activity: AppCompatActivity, mac: String, name: String?, wifi: Boolean, done: () -> Unit = {}) {
        val entries = watchEntries(mac, name)
        if (entries.isEmpty()) { addToWatchlist(activity, mac, name, wifi); return }
        val items = entries.map { "Remove: ${it.label} (${it.prefix})" } + "Add another way..."
        MaterialAlertDialogBuilder(activity)
            .setTitle("Watchlist")
            .setItems(items.toTypedArray()) { _, which ->
                if (which < entries.size) { removeWatch(activity, entries[which]); done() } else addToWatchlist(activity, mac, name, wifi)
            }
            .show().big()
    }

    /** Long-press menu. */
    fun showQuickActions(activity: AppCompatActivity, mac: String) {
        val snap = DeviceRegistry.get(mac)
        val watched = watchEntries(mac, snap?.name)
        val whitelisted = WhitelistCache.inTable(mac)
        val ignoredTracker = com.rfsentinel.app.data.TrackerMutes.isMuted(mac)
        // Trackers that change their address can't be whitelisted: offer ignoring instead.
        val rotatingTracker = snap?.best?.category == com.rfsentinel.app.detect.Category.TRACKER &&
            snap.addressType != com.rfsentinel.app.detect.AddressType.PUBLIC
        val favorite = Favorites.contains(mac)
        val items = mutableListOf<Pair<String, () -> Unit>>()
        items += "Show details" to { openDetails(activity, mac) }
        watched.forEach { e -> items += "Remove from watchlist (${e.prefix})" to { removeWatch(activity, e) } }
        items += (if (watched.isEmpty()) "Add to watchlist..." else "Add to watchlist another way...") to {
            addToWatchlist(activity, mac, snap?.name, snap?.advert?.isWifi == true)
        }
        val trustedName = !whitelisted && TrustedNetworks.contains(mac)
        val trustRule = if (whitelisted) null else TrustRules.ruleOf(mac)
        when {
            trustedName -> items += "Remove network name from whitelist" to { untrustNetwork(activity, ssidOf(snap)) }
            trustRule != null -> items += "Remove whitelist rule: ${trustRule.describe}" to { untrustRule(activity, trustRule) }
            ignoredTracker -> items += "Stop ignoring this tracker" to {
                com.rfsentinel.app.data.TrackerMutes.unmute(activity, mac)
                toast(activity, "Tracker no longer ignored")
            }
            rotatingTracker && !whitelisted -> items += "Ignore this tracker..." to { ignoreTracker(activity, mac) }
            else -> items += (if (whitelisted) "Remove from whitelist" else "Whitelist (trust & ignore)") to {
                if (whitelisted) unwhitelist(activity, mac) else whitelist(activity, mac, snap?.best?.label ?: snap?.name ?: "", ssidOf(snap))
            }
        }
        val best = TrustRules.likeHit(snap?.hits)
        if (best != null && !WhitelistCache.contains(mac)) items += "Ignore all like this (${best.label})" to { ignoreAllLikeThis(activity, mac) }
        items += (if (favorite) "Remove from favorites" else "Add to favorites ★") to {
            activity.lifecycleScope.launch {
                Favorites.set(activity, mac, !favorite, snap?.name, snap?.vendor, snap?.deviceType)
                com.rfsentinel.app.util.Undo.show(activity, if (favorite) "Removed from favorites" else "Added to favorites") {
                    activity.lifecycleScope.launch { Favorites.set(activity, mac, favorite, snap?.name, snap?.vendor, snap?.deviceType) }
                }
            }
        }
        if (com.rfsentinel.app.data.FalseAlerts.contains(activity, mac)) items += "Remove from false alerts" to { unmarkFalseAlert(activity, mac) }
        else if (snap?.best != null) items += "False alert..." to { markFalseAlert(activity, mac) }
        items += "Learn this device..." to { learn(activity, mac) }
        if (snap?.advert != null && snap.best == null) {
            items += "Report unknown device..." to { reportUnknown(activity, mac) }
        }
        // An access point's address is what WiGLE maps; a phone or laptop (client) isn't on it.
        if (snap?.advert?.isWifi == true && snap.advert.wifi?.client != true) {
            items += "Find on WiGLE" to { com.rfsentinel.app.probes.WigleUi.search(activity, mac) }
        }
        items += "Copy address" to { copy(activity, mac) }

        MaterialAlertDialogBuilder(activity)
            .setTitle(snap?.best?.label ?: snap?.name ?: mac)
            .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
            .show()
    }

    /** Logs the device's alert as false (History > False alerts) and mutes it, with an optional note. */
    fun markFalseAlert(activity: AppCompatActivity, mac: String, done: () -> Unit = {}) {
        val d = activity.resources.displayMetrics.density
        val note = EditText(activity).apply { hint = "What is it really? (optional)"; setSingleLine(false) }
        val like = TrustRules.likeHit(DeviceRegistry.get(mac)?.hits)
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val p = (20 * d).toInt()
            setPadding(p, (8 * d).toInt(), p, 0)
            addView(TextView(activity).apply { text = "Saved in History > False alerts to look at or export later. Alerts are muted for this one device until you take it off that list." +
                (like?.let { "\n\nThe same match on many devices, like a provider's routers? Ignore all like this stops every \"${it.label}\"." } ?: "") })
            addView(note)
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle("False alert")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                activity.lifecycleScope.launch {
                    val entry = com.rfsentinel.app.data.FalseAlerts.mark(activity, mac, note.text.toString())
                    if (entry == null) { toast(activity, "Nothing flagged on this device to log"); return@launch }
                    com.rfsentinel.app.util.Undo.show(activity, "Logged as a false alert and muted") {
                        com.rfsentinel.app.data.FalseAlerts.remove(activity, mac); done()
                    }
                    done()
                }
            }
            .apply { if (like != null) setNeutralButton("Ignore all like this") { _, _ -> ignoreAllLikeThis(activity, mac) } }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Takes the device off the false alerts and unmutes it. */
    fun unmarkFalseAlert(activity: AppCompatActivity, mac: String, done: () -> Unit = {}) {
        val entry = com.rfsentinel.app.data.FalseAlerts.all(activity).firstOrNull { it.match.mac == mac } ?: return
        com.rfsentinel.app.data.FalseAlerts.remove(activity, mac)
        com.rfsentinel.app.util.Undo.show(activity, "Removed from false alerts, alerts back on") {
            com.rfsentinel.app.data.FalseAlerts.add(activity, entry); done()
        }
        done()
    }

    /**
     * Adds a device to the watchlist, either as this exact device (full MAC, the
     * default), as its whole vendor prefix (disabled for randomized addresses), or
     * as every network / device whose name starts the same way (an SSID prefix).
     */
    fun addToWatchlist(activity: AppCompatActivity, mac: String, name: String?, wifi: Boolean = false) {
        val randomized = MacUtil.isRandomized(mac)
        val b = DialogAddWatchlistBinding.inflate(activity.layoutInflater)
        b.scopeDevice.text = "Only this device ($mac)"
        // The prefix length: the vendor's own IEEE block to start with, longer to narrow it to one batch of devices.
        var digits = com.rfsentinel.app.detect.VendorDb.blockDigits(mac) ?: 6
        fun showPrefix() {
            b.scopePrefix.text = "Every device whose address starts with ${MacUtil.prefix(mac, digits)} (${digits * 4} bits)"
        }
        showPrefix()
        b.prefixBitsSlider.value = digits * 4f
        b.prefixBitsSlider.setLabelFormatter { "${it.toInt()} bits" }
        b.prefixBitsSlider.addOnChangeListener { _, v, _ -> digits = v.toInt() / 4; showPrefix() }
        if (randomized) {
            b.warningText.visibility = View.VISIBLE
            b.warningText.text = "This is a randomized (private) address: it may change later, and its prefix " +
                "is not a real vendor, so prefix matching is disabled. Tip: add a name rule under " +
                "Watchlist & rules instead."
            b.scopePrefix.isEnabled = false
        }
        // A probe fingerprint (USB adapter) marks the device model / OS, even across random addresses.
        val fp = com.rfsentinel.app.usb.ProbeIntel.of(mac)?.fingerprint
        // FlipDeFlock's coarser probe shape: also survives random addresses, but many phones share one.
        val shape = com.rfsentinel.app.usb.ProbeIntel.of(mac)?.skeleton?.let { com.rfsentinel.app.usb.ProbeIntel.shapeKey(it) }
        // Its WPS UUID: one exact device, the same under every random address it uses.
        val uuid = com.rfsentinel.app.usb.ProbeIntel.of(mac)?.wps?.uuid?.let { com.rfsentinel.app.usb.ProbeIntel.uuidKey(it) }
        if (uuid != null) {
            b.scopeUuid.visibility = View.VISIBLE
            b.scopeUuid.text = "This exact device, under any address (WPS UUID ${uuid.removePrefix("uuid-")})"
        }
        if (shape != null) {
            b.scopeShape.visibility = View.VISIBLE
            b.scopeShape.text = "Every device whose probe requests are built the same way (${shape.removePrefix("shape-")}; " +
                "coarse: many phones share a shape)"
        }
        if (fp != null) {
            b.scopeFingerprint.visibility = View.VISIBLE
            b.scopeFingerprint.text = "Every device of this type (probe fingerprint $fp)"
            if (randomized) b.warningText.text = "This is a randomized (private) address: it may change later. " +
                "The probe fingerprint below stays the same - watch that to catch this type of device."
        }
        // The start of its name / SSID: catches the whole family ("Flock-..."), whatever the address.
        val named = name?.trim().orEmpty()
        if (named.isNotEmpty()) {
            b.scopeStarts.visibility = View.VISIBLE
            b.scopeStarts.text = if (wifi) "Every network whose name (SSID) starts with:" else "Every device whose name starts with:"
            b.startsInput.setText(named)
            if (randomized && fp == null) b.warningText.text = "This is a randomized (private) address: it may change later, and its " +
                "prefix is not a real vendor, so prefix matching is disabled. Tip: watch the start of its name instead."
        }
        b.scopeGroup.setOnCheckedChangeListener { _, id ->
            b.prefixBitsSlider.visibility = if (id == b.scopePrefix.id) View.VISIBLE else View.GONE
            b.startsInput.visibility = if (id == b.scopeStarts.id) View.VISIBLE else View.GONE
            if (id == b.scopeStarts.id) b.startsInput.requestFocus()
        }
        // Ways it is already watched can't be added twice: greyed out, and the first free way is picked.
        listOfNotNull(b.scopeDevice to mac, uuid?.let { b.scopeUuid to OuiEntry.FINGERPRINT + it },
            shape?.let { b.scopeShape to OuiEntry.FINGERPRINT + it }, fp?.let { b.scopeFingerprint to OuiEntry.FINGERPRINT + it })
            .filter { (_, key) -> OuiWatchlist.customEntry(key) != null }
            .forEach { (button, _) -> button.isEnabled = false; button.isChecked = false; button.text = "${button.text}\nAlready on your watchlist" }
        if (b.scopeGroup.checkedRadioButtonId == View.NO_ID) {
            listOf(b.scopeUuid, b.scopeFingerprint, b.scopeShape, b.scopeStarts, b.scopePrefix)
                .firstOrNull { it.isEnabled && it.visibility == View.VISIBLE }?.let { b.scopeGroup.check(it.id) }
        }
        b.labelInput.setText(name ?: "")
        MaterialAlertDialogBuilder(activity)
            .setTitle("Add to watchlist")
            .setView(b.root)
            .setPositiveButton("Add") { _, _ ->
                val wholePrefix = b.scopePrefix.isChecked
                val byFingerprint = fp != null && b.scopeFingerprint.isChecked
                val byShape = shape != null && b.scopeShape.isChecked
                val byUuid = uuid != null && b.scopeUuid.isChecked
                val start = b.startsInput.text.toString().trim()
                val byStart = named.isNotEmpty() && b.scopeStarts.isChecked
                if (byStart && start.isEmpty()) { toast(activity, "Not added: enter the start of the name"); return@setPositiveButton }
                val key = when {
                    byStart -> OuiEntry.STARTS + start
                    byUuid -> OuiEntry.FINGERPRINT + uuid
                    byShape -> OuiEntry.FINGERPRINT + shape; byFingerprint -> OuiEntry.FINGERPRINT + fp
                    wholePrefix -> MacUtil.prefix(mac, digits); else -> mac
                }
                if (b.scopeGroup.checkedRadioButtonId == View.NO_ID || OuiWatchlist.customEntry(key) != null) {
                    toast(activity, "Already on your watchlist: $key"); return@setPositiveButton
                }
                // The label box holds the device's own full name: for a name prefix, say what is watched instead.
                val typed = b.labelInput.text.toString().trim().takeUnless { byStart && it == named }.orEmpty()
                val label = typed.ifEmpty {
                    when {
                        byStart -> (if (wifi) "SSID starts with " else "Name starts with ") + start
                        byUuid -> "Device WPS UUID ${uuid!!.removePrefix("uuid-")}"
                        byShape -> "Probe shape ${shape!!.removePrefix("shape-")}"; byFingerprint -> "Device type $fp"
                        wholePrefix -> "Custom prefix $key"; else -> "Custom device $mac"
                    }
                }
                OuiWatchlist.addCustomEntry(activity, OuiEntry(key, label, "user-added from live list", "custom"))
                com.rfsentinel.app.util.Undo.show(activity, "Added $key to the watchlist") { OuiWatchlist.removeCustomEntry(activity, key) }
            }
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Custom rule...") { _, _ -> ComboRuleDialog.show(activity, facts(mac), name) }
            .show().big()
    }

    /** This device's values for a custom rule ([ComboRuleDialog]). */
    private fun facts(mac: String): com.rfsentinel.app.oui.ComboRule.Facts? {
        val s = DeviceRegistry.get(mac) ?: return null
        val probe = com.rfsentinel.app.usb.ProbeIntel.of(mac)
        return com.rfsentinel.app.oui.ComboRule.Facts(s.name, listOfNotNull(s.vendor),
            com.rfsentinel.app.oui.ComboRule.band(s.source == com.rfsentinel.app.detect.Advert.Source.BLE, s.advert?.wifi?.frequencyMhz),
            setOfNotNull(probe?.fingerprint, probe?.skeleton?.let { com.rfsentinel.app.usb.ProbeIntel.shapeKey(it) }), s.deviceType, s.rssi)
    }

    /**
     * "I saw it": the user confirmed what this device is (a camera on a pole, a patrol car...), so RF
     * Sentinel learns every stable thing that identifies it, to know it again next time, even under a new
     * address: its address when that is fixed, its Bluetooth advert pattern, its WiFi probe fingerprint.
     * A pattern many devices nearby share (one phone model) is refused, and patterns learned this way
     * stay probable matches ([LEARNED_SCORE]), never strong ones: only the exact address is certain.
     */
    fun learn(activity: AppCompatActivity, mac: String) {
        val snap = DeviceRegistry.get(mac)
        val advert = snap?.advert
        val randomized = MacUtil.isRandomized(mac)
        val d = activity.resources.displayMetrics.density
        val pad = (20 * d).toInt()
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (8 * d).toInt(), pad, 0)
        }
        box.addView(TextView(activity).apply {
            text = "Tell RF Sentinel what this is, so it knows it next time, even under a new address."
        })
        val label = EditText(activity).apply {
            hint = "What it is, e.g. pole camera on the bridge"
            setSingleLine(true)
            setText(snap?.best?.label ?: snap?.name ?: "")
        }
        box.addView(label)

        // Each stable identity: key, what it is, how sure a later match is, and why it can't be used.
        class Option(val key: String, val text: String, val score: Int?, val refused: String?)
        val options = mutableListOf<Option>()
        if (!randomized) options += Option(mac, "This exact address ($mac)", null, null)
        if (advert != null) com.rfsentinel.app.detect.AdvertFingerprint.of(advert)?.let { fp ->
            val key = com.rfsentinel.app.detect.AdvertFingerprint.key(advert)!!
            val shared = DeviceRegistry.sharingFingerprint(fp)
            options += Option(OuiEntry.ADVERT + key, "Its Bluetooth advert pattern ($key)", LEARNED_SCORE,
                if (shared >= MAX_SHARED) "$shared devices nearby send the same pattern" else null)
        }
        com.rfsentinel.app.usb.ProbeIntel.of(mac)?.wps?.uuid?.let { u ->
            options += Option(OuiEntry.FINGERPRINT + com.rfsentinel.app.usb.ProbeIntel.uuidKey(u), "Its WPS UUID ($u)", LEARNED_SCORE, null)
        }
        com.rfsentinel.app.usb.ProbeIntel.of(mac)?.fingerprint?.let { fp ->
            val shared = com.rfsentinel.app.usb.ProbeIntel.sharing(fp)
            options += Option(OuiEntry.FINGERPRINT + fp, "Its WiFi probe fingerprint ($fp)", LEARNED_SCORE,
                if (shared >= MAX_SHARED) "$shared addresses heard today share it" else null)
        }
        val boxes = options.map { o ->
            android.widget.CheckBox(activity).apply {
                val watched = OuiWatchlist.customEntry(o.key) != null
                text = o.text + when {
                    watched -> "\nAlready on your watchlist"
                    o.refused != null -> "\nNot usable: ${o.refused}, so it would match them too"
                    o.score != null -> "\nMatches as probable (${o.score}%): similar devices can share it"
                    else -> ""
                }
                isEnabled = o.refused == null && !watched
                isChecked = isEnabled
            }.also { box.addView(it) }
        }
        if (boxes.none { it.isEnabled }) box.addView(TextView(activity).apply {
            setPadding(0, (8 * d).toInt(), 0, 0)
            text = if (options.isEmpty()) "Nothing stable to learn: its address is private and changes, and it sends nothing " +
                "that marks it apart from similar devices. Tip: add a name rule under Watchlist & rules."
            else "Nothing new to learn from it."
        })
        val category = snap?.best?.category?.takeIf { it != com.rfsentinel.app.detect.Category.CUSTOM }
        MaterialAlertDialogBuilder(activity)
            .setTitle("Learn this device")
            .setView(ScrollView(activity).apply { addView(box) })
            .setPositiveButton("Learn") { _, _ ->
                val chosen = options.filterIndexed { i, _ -> boxes[i].isEnabled && boxes[i].isChecked }
                if (chosen.isEmpty()) { toast(activity, "Nothing learned"); return@setPositiveButton }
                val name = label.text.toString().trim().ifEmpty { "Seen device" }
                val entries = chosen.map { OuiEntry(it.key, name, OuiEntry.LEARNED, "custom", it.score, category?.name) }
                entries.forEach { OuiWatchlist.addCustomEntry(activity, it) }
                com.rfsentinel.app.util.Undo.show(activity, "Learned $name (${entries.size} " +
                    (if (entries.size == 1) "rule" else "rules") + ")") {
                    entries.forEach { OuiWatchlist.removeCustomEntry(activity, it.prefix) }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** How sure a later match on a learned pattern (not an exact address) is: probable, never strong. */
    const val LEARNED_SCORE = 60
    /** A pattern this many devices share is refused: it would match them all. */
    const val MAX_SHARED = 4

    /**
     * Shares a signature report (see [SignatureReport]) so a device RF Sentinel
     * doesn't know can be added. The user sees exactly what is shared first.
     */
    fun reportUnknown(activity: AppCompatActivity, mac: String) {
        val snap = DeviceRegistry.get(mac)
        val advert = snap?.advert ?: run { toast(activity, "Device no longer in range"); return }
        val d = activity.resources.displayMetrics.density
        val note = EditText(activity).apply { hint = "What do you think it is? (optional)"; setSingleLine(false) }
        val preview = TextView(activity).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextIsSelectable(true)
        }
        fun report() = SignatureReport.build(advert, snap.vendor, snap.deviceType, MacUtil.isRandomized(mac),
            note.text.toString(), BuildConfig.VERSION_NAME)
        preview.text = report()
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val p = (20 * d).toInt()
            setPadding(p, (8 * d).toInt(), p, 0)
            addView(TextView(activity).apply {
                text = "Shares only what a signature needs: vendor prefix, name pattern (serial digits hidden), " +
                    "service and manufacturer IDs. No full address, location or times."
            })
            addView(note)
            addView(preview)
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle("Report unknown device")
            .setView(ScrollView(activity).apply { addView(box) })
            .setPositiveButton("Share") { _, _ ->
                val text = "RF Sentinel signature report - please open an issue at\n" +
                    SignatureReport.ISSUE_URL + "\n\n" + report()
                activity.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "New device signature")
                    putExtra(Intent.EXTRA_TEXT, text)
                }, "Share signature report"))
            }
            .setNeutralButton("Copy") { _, _ -> copy(activity, report()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * AirTags and other Find My / Find Hub tags change their address (about daily
     * away from their owner), so a MAC whitelist can't hold them. Offers ignoring
     * it as your own tag (followed through address changes), for today, or
     * pausing tracker follow warnings.
     */
    fun ignoreTracker(activity: AppCompatActivity, mac: String) {
        val snap = DeviceRegistry.get(mac) ?: run { toast(activity, "Tracker no longer in range"); return }
        val kind = snap.best?.label ?: return
        val choices = arrayOf(
            "It's mine - keep ignoring it\n(follows it when its address changes; best effort)",
            "Ignore it today only\n(until its address changes, at most 24 h)",
            "Pause all tracker follow warnings for 24 h"
        )
        val title = android.widget.TextView(activity).apply {
            val d = resources.displayMetrics.density
            setPadding((24 * d).toInt(), (20 * d).toInt(), (24 * d).toInt(), (8 * d).toInt())
            textSize = 16f
            text = "Ignore this tracker?\n\nIts Bluetooth address changes about once a day, so it can't be " +
                "whitelisted like other devices. Only ignore a tag you know - a hidden tracker would stay silent too."
        }
        MaterialAlertDialogBuilder(activity)
            .setCustomTitle(title)
            .setItems(choices) { _, which ->
                when (which) {
                    0 -> {
                        com.rfsentinel.app.data.TrackerMutes.mute(activity, mac, kind, snap.rssi, follow = true)
                        com.rfsentinel.app.util.Undo.show(activity, "Ignored: RF Sentinel follows it when its address changes") {
                            com.rfsentinel.app.data.TrackerMutes.unmute(activity, mac)
                        }
                    }
                    1 -> {
                        com.rfsentinel.app.data.TrackerMutes.mute(activity, mac, kind, snap.rssi, follow = false)
                        com.rfsentinel.app.util.Undo.show(activity, "Ignored until its address changes (at most 24 h)") {
                            com.rfsentinel.app.data.TrackerMutes.unmute(activity, mac)
                        }
                    }
                    else -> {
                        val was = com.rfsentinel.app.util.Prefs.trackerFollowPausedUntil(activity)
                        com.rfsentinel.app.util.Prefs.setTrackerFollowPausedUntil(activity, System.currentTimeMillis() + 24 * 3600_000L)
                        com.rfsentinel.app.util.Undo.show(activity, "Tracker follow warnings paused for 24 hours") {
                            com.rfsentinel.app.util.Prefs.setTrackerFollowPausedUntil(activity, was)
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show().big()
    }

    /**
     * Whitelist one device, or every device like it: the watchlist's ways the other way round (same match, maker,
     * address prefix, name, Bluetooth advert pattern, probe fingerprint; [TrustRules]). [ssid]: a WiFi network's name,
     * kept with the network names ([TrustedNetworks]).
     */
    fun whitelist(activity: AppCompatActivity, mac: String, label: String, ssid: String? = null) {
        val snap = DeviceRegistry.get(mac)
        val wifiName = ssid?.trim().orEmpty()
        val nameText = wifiName.ifEmpty { snap?.name?.trim().orEmpty() }
        val best = TrustRules.likeHit(snap?.hits)
        val vendor = snap?.vendor?.trim()?.takeIf { it.isNotEmpty() }
        val advKey = snap?.advert?.takeIf { it.isBle }?.let { com.rfsentinel.app.detect.AdvertFingerprint.key(it) }
        val fp = com.rfsentinel.app.usb.ProbeIntel.of(mac)?.fingerprint
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        fun radio(t: String) = android.widget.RadioButton(activity).apply { id = View.generateViewId(); text = t }
        fun input(t: String) = EditText(activity).apply {
            setText(t); setSelection(t.length); visibility = View.GONE
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val device = radio("Only this device ($mac)")
        val like = best?.let { radio("Ignore all like this: every device matched as \"${it.label}\"") }
        val maker = vendor?.let { radio("Every device made by $it") }
        // A random (private) address has no real maker prefix.
        var digits = com.rfsentinel.app.detect.VendorDb.blockDigits(mac) ?: 6
        val prefix = if (MacUtil.isRandomized(mac)) null else radio("")
        fun showPrefix() { prefix?.text = "Every device whose address starts with ${MacUtil.prefix(mac, digits)} (${digits * 4} bits)" }
        showPrefix()
        val slider = prefix?.let {
            com.google.android.material.slider.Slider(activity).apply {
                valueFrom = 24f; valueTo = 44f; stepSize = 4f; value = (digits * 4f).coerceIn(24f, 44f); visibility = View.GONE
                setLabelFormatter { "${it.toInt()} bits" }
                addOnChangeListener { _, v, _ -> digits = v.toInt() / 4; showPrefix() }
            }
        }
        val what = if (wifiName.isNotEmpty()) "network whose name (SSID)" else "device whose name"
        val starts = nameText.takeIf { it.isNotEmpty() }?.let { radio("Every $what starts with:") }
        val startInput = starts?.let { input(nameText) }
        val contains = nameText.takeIf { it.isNotEmpty() }?.let { radio("Every $what contains:") }
        val containsInput = contains?.let { input(nameText) }
        val pattern = advKey?.let { radio("Every Bluetooth device with the same advert pattern ($it)") }
        val type = fp?.let { radio("Every device of this type (probe fingerprint $it)") }
        val warning = TextView(activity).apply {
            visibility = View.GONE; setPadding(0, pad / 2, 0, 0)
            text = if (best?.category == com.rfsentinel.app.detect.Category.PUBLIC_SAFETY)
                "Careful: police and emergency equipment matching this won't alert you any more, even ones you have never seen."
            else "Every matching device is trusted from now on, even ones you have never seen. Remove it under Whitelist > Rules."
        }
        val extras = listOf(prefix to slider, starts to startInput, contains to containsInput)
        val group = android.widget.RadioGroup(activity).apply {
            listOfNotNull(device, like, maker, prefix, slider, starts, startInput, contains, containsInput, pattern, type).forEach { addView(it) }
            check(device.id)
            setOnCheckedChangeListener { _, id ->
                extras.forEach { (r, v) -> v?.visibility = if (r != null && r.id == id) View.VISIBLE else View.GONE }
                warning.visibility = if (id == device.id) View.GONE else View.VISIBLE
                extras.firstOrNull { (r, _) -> r != null && r.id == id }?.second?.takeIf { it is EditText }?.requestFocus()
            }
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(TextView(activity).apply { text = "Trusted, never logged, flashed or alerted on." })
            addView(group); addView(warning)
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle("Whitelist")
            .setView(ScrollView(activity).apply { addView(box) })
            .setPositiveButton("Whitelist") { _, _ ->
                fun typed(e: EditText?) = e?.text?.toString()?.trim().orEmpty()
                fun byName(match: TrustedNetworks.Match, kind: TrustRules.Kind, text: String) {
                    if (text.isEmpty()) { toast(activity, "Not whitelisted: enter part of the name"); return }
                    if (wifiName.isEmpty()) { trustRule(activity, TrustRules.Rule(kind, text, label)); return }
                    val rule = TrustedNetworks.Rule(text, match)
                    TrustedNetworks.save(activity, rule)
                    com.rfsentinel.app.util.Undo.show(activity, "Whitelisted networks: ${rule.label} $text") { TrustedNetworks.remove(activity, rule) }
                }
                val id = group.checkedRadioButtonId
                when {
                    like != null && best != null && id == like.id -> trustRule(activity, TrustRules.Rule(TrustRules.Kind.LABEL, best.label, label))
                    maker != null && vendor != null && id == maker.id -> trustRule(activity, TrustRules.Rule(TrustRules.Kind.VENDOR, vendor, label))
                    prefix != null && id == prefix.id -> trustRule(activity, TrustRules.Rule(TrustRules.Kind.PREFIX, MacUtil.prefix(mac, digits), label))
                    starts != null && id == starts.id -> byName(TrustedNetworks.Match.STARTS, TrustRules.Kind.STARTS, typed(startInput))
                    contains != null && id == contains.id -> byName(TrustedNetworks.Match.CONTAINS, TrustRules.Kind.CONTAINS, typed(containsInput))
                    pattern != null && advKey != null && id == pattern.id -> trustRule(activity, TrustRules.Rule(TrustRules.Kind.ADVERT, advKey, label))
                    type != null && fp != null && id == type.id -> trustRule(activity, TrustRules.Rule(TrustRules.Kind.FINGERPRINT, fp, label))
                    else -> activity.lifecycleScope.launch {
                        val dao = AppDatabase.getInstance(activity).whitelistDao()
                        val entry = WhitelistEntity(mac, label)
                        dao.add(entry)
                        com.rfsentinel.app.util.Undo.show(activity, "Whitelisted $mac") {
                            activity.lifecycleScope.launch { dao.remove(entry) }
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show().big()
    }

    /** One tap from the long-press menu: whitelisting one Zebra printer this way hides every Zebra printer. */
    fun ignoreAllLikeThis(activity: AppCompatActivity, mac: String) {
        val best = TrustRules.likeHit(DeviceRegistry.get(mac)?.hits) ?: return
        val police = best.category == com.rfsentinel.app.detect.Category.PUBLIC_SAFETY
        MaterialAlertDialogBuilder(activity)
            .setTitle("Ignore all like this?")
            .setMessage("Every device matched as \"${best.label}\" will be trusted: never logged, flashed or alerted on, " +
                "even ones you have never seen." +
                (if (police) "\n\nCareful: this is police or emergency equipment." else "") +
                "\n\nUndo it under Whitelist > Rules.")
            .setPositiveButton("Ignore all") { _, _ -> trustRule(activity, TrustRules.Rule(TrustRules.Kind.LABEL, best.label, best.label)) }
            .setNegativeButton("Cancel", null)
            .show().big()
    }

    fun trustRule(activity: AppCompatActivity, rule: TrustRules.Rule) {
        TrustRules.add(activity, rule)
        com.rfsentinel.app.util.Undo.show(activity, "Whitelisted: ${rule.describe}") { TrustRules.remove(activity, rule) }
    }

    /** The device is trusted by a whitelist rule: that rule comes off (with Undo). */
    fun untrustRule(activity: AppCompatActivity, rule: TrustRules.Rule) {
        TrustRules.remove(activity, rule)
        com.rfsentinel.app.util.Undo.show(activity, "Removed rule: ${rule.describe}") { TrustRules.add(activity, rule) }
    }

    /** The device is trusted by its network name: that name comes off the whitelist (with Undo). */
    fun untrustNetwork(activity: AppCompatActivity, ssid: String?) {
        val rule = TrustedNetworks.ruleFor(ssid)
        if (rule == null) { toast(activity, "Edit network names under Whitelist"); return }
        TrustedNetworks.remove(activity, rule)
        com.rfsentinel.app.util.Undo.show(activity, "Removed ${rule.text} from the whitelist") { TrustedNetworks.save(activity, rule) }
    }

    /** A WiFi network's name, for whitelisting it by name; null for Bluetooth and hidden networks. */
    fun ssidOf(s: DeviceRegistry.Snapshot?): String? =
        s?.takeIf { it.source == com.rfsentinel.app.detect.Advert.Source.WIFI }?.name?.trim()?.takeIf { it.isNotEmpty() }

    fun unwhitelist(activity: AppCompatActivity, mac: String) {
        activity.lifecycleScope.launch {
            val dao = AppDatabase.getInstance(activity).whitelistDao()
            val was = dao.get(mac) ?: WhitelistEntity(mac)
            dao.remove(was)
            com.rfsentinel.app.util.Undo.show(activity, "Removed $mac from the whitelist") {
                activity.lifecycleScope.launch { dao.add(was) }
            }
        }
    }

    fun copy(activity: AppCompatActivity, text: String) {
        val cm = activity.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("RF Sentinel", text))
        toast(activity, "Copied")
    }

    /**
     * The whitelist / watchlist dialogs, big enough to use while driving: text at least 18 sp, choices and buttons
     * at least 56 dp tall. List rows are made as they scroll in, so they're enlarged as they're added.
     */
    private fun androidx.appcompat.app.AlertDialog.big(): androidx.appcompat.app.AlertDialog {
        val d = context.resources.displayMetrics.density
        val sp18 = 18 * context.resources.displayMetrics.scaledDensity
        val tall = (56 * d).toInt()
        fun grow(v: View) {
            when (v) {
                is android.view.ViewGroup -> for (i in 0 until v.childCount) grow(v.getChildAt(i))
            }
            if (v is TextView) {
                if (v.textSize < sp18) v.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, sp18)
                if (v is android.widget.CompoundButton || v is android.widget.Button || v.parent is android.widget.ListView) v.minHeight = tall
            }
        }
        window?.decorView?.let(::grow)
        listView?.setOnHierarchyChangeListener(object : android.view.ViewGroup.OnHierarchyChangeListener {
            override fun onChildViewAdded(parent: View?, child: View?) { child?.let(::grow) }
            override fun onChildViewRemoved(parent: View?, child: View?) {}
        })
        return this
    }

    private fun toast(activity: AppCompatActivity, msg: String) =
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
}
