package com.rfsentinel.app.ui

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.rfsentinel.app.databinding.ActivityLogBinding
import com.rfsentinel.app.databinding.ItemDetectionBinding
import com.rfsentinel.app.sdr.P25History
import com.rfsentinel.app.sdr.P25Log
import com.rfsentinel.app.sdr.P25Tsbk
import com.rfsentinel.app.sdr.SdrRadio
import com.rfsentinel.app.util.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * The P25 control channel the SDR follows (Settings > RTL-SDR radio > P25 control channel): its site, and the
 * talkgroups and private calls granted a channel there, most recent first. Watched talkgroups are named and
 * marked. History: the kept call log ([P25History]) per talkgroup over the last day and week, and its busiest hour.
 * With Settings › Listen to P25 voice on, the call playing is marked, and Mute pauses listening.
 * Hold (or tapping a talkgroup) keeps the SDR on that talkgroup's calls alone until Release ([SdrRadio.p25Hold]).
 * Long-press: Priority (plays first, cuts other calls) or Never play. Radio events: status, messages, call alerts,
 * remote monitoring the site relayed. Talkgroup names: imported from RadioReference for this system, shown after
 * the watched list's own names.
 */
class P25Activity : AppCompatActivity() {

    private lateinit var binding: ActivityLogBinding
    private var rows: List<P25Log.Row> = emptyList()
    /** History mode: the kept log per talkgroup, read every [HISTORY_MS] (null: showing the live control channel). */
    private var history: List<P25History.Summary>? = null
    /** History mode: whose talkgroup each row is, from the lists kept for its system. */
    private var services: Map<P25History.Summary, com.rfsentinel.app.sdr.P25Services.Service> = emptyMap()
    /** History mode: unlisted talkgroups that are probably law enforcement ([com.rfsentinel.app.sdr.P25Services.likelyLaw]). */
    private var likely: Set<P25History.Summary> = emptySet()
    private var historyAt = 0L
    private var watched = P25Log.Watched()
    /** Names imported from RadioReference (read once, and again after an import). */
    private var rrNames: P25Log.Watched? = null
    private fun rr(tg: Int?): String? = tg?.let { (rrNames ?: com.rfsentinel.app.sdr.RadioReference.names(this).also { n -> rrNames = n })[it] }
    private val header by lazy {
        TextView(this).apply {
            textSize = 12f; alpha = 0.8f
            val p = (8 * resources.displayMetrics.density).toInt(); setPadding(0, p, 0, p)
        }
    }

    private val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = history?.size ?: rows.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            object : RecyclerView.ViewHolder(ItemDetectionBinding.inflate(LayoutInflater.from(parent.context), parent, false).root) {}

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            holder.itemView.setOnClickListener(null); holder.itemView.setOnLongClickListener(null)
            history?.let { bindHistory(ItemDetectionBinding.bind(holder.itemView), it[position]); return }
            val r = rows[position]
            ItemDetectionBinding.bind(holder.itemView).apply {
                // A patch is named after its watched talkgroup.
                val name = r.tg?.let { watched[it] } ?: r.patch.firstNotNullOfOrNull { watched[it] }
                val playing = SdrRadio.p25Playing?.let { if (r.tg != null) it.tg == r.tg else it.tg == null && it.target == r.target } == true
                r.tg?.let { tg -> root.setOnClickListener { askHold(tg, r.encrypted, r.phase2) }; root.setOnLongClickListener { askPriority(tg); true } }
                labelText.text = listOfNotNull(title(r), r.patch.takeIf { it.isNotEmpty() }?.let { "patch " + it.joinToString(" + ") },
                    "playing".takeIf { playing }, "held".takeIf { r.tg != null && r.tg == SdrRadio.p25Hold }, name?.ifEmpty { "watched" },
                    rr(r.tg)?.takeIf { name.isNullOrEmpty() },
                    "priority".takeIf { r.tg != null && r.tg in SdrRadio.p25Priority }, "never played".takeIf { r.tg != null && r.tg in SdrRadio.p25Lockout },
                    "EMERGENCY".takeIf { r.emergency },
                    "encrypted".takeIf { r.encrypted }, "Phase 2".takeIf { r.phase2 }).joinToString("  ·  ")
                labelText.setTextColor(when {
                    r.emergency -> EMERGENCY
                    name != null -> ChipStyle.accent(this@P25Activity).first
                    else -> macText.currentTextColor
                })
                macText.text = listOfNotNull(
                    r.lastHz?.let { String.format(Locale.US, "%.4f MHz", it / 1e6) } ?: r.lastChannel?.let { "channel ${P25Tsbk.channelName(it)}" },
                    r.lastSource?.let { "last radio $it" }
                ).joinToString(" · ").ifEmpty { "No call yet: radios affiliated" }
                metaText.text = listOfNotNull(
                    "${r.calls} call${if (r.calls == 1) "" else "s"}",
                    "${r.radios} radio${if (r.radios == 1) "" else "s"}",
                    r.lastAt.takeIf { it > 0 }?.let { DateUtils.getRelativeTimeSpanString(it, System.currentTimeMillis(), DateUtils.SECOND_IN_MILLIS) }
                ).joinToString(" · ")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = logScreen("P25 talkgroups", adapter)
        binding.searchInput.doAfterTextChanged { refresh() }
        binding.root.addView(header, 2)
        refreshWhileStarted(1_000) { refresh() }
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, MENU_HISTORY, 0, if (history == null) "History" else "Live")
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        menu.add(0, MENU_EXPORT, 1, "Export call log")
        menu.add(0, MENU_CALLS, 2, "Voice history")
        menu.add(0, MENU_EVENTS, 3, "Radio events")
        menu.add(0, MENU_NAMES, 4, "Talkgroup names")
        if (VHF !in Prefs.p25Bands(this)) menu.add(0, MENU_VHF, 5, "Search VHF too")
        if (Prefs.p25Listen(this) != 0) menu.add(0, MENU_MUTE, 0, if (Prefs.p25Mute(this)) "Unmute" else "Mute")
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        heldInMenu = SdrRadio.p25Hold
        if (Prefs.p25Listen(this) != 0 || heldInMenu != null) menu.add(0, MENU_HOLD, 0, if (heldInMenu != null) "Release" else "Hold")
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        return true
    }

    /** The talkgroup held when the menu was built: the menu is rebuilt when that changes (Release, or scanning stopped). */
    private var heldInMenu: Int? = null

    private fun hold(tg: Int?) {
        SdrRadio.p25Hold = tg
        invalidateOptionsMenu(); refresh()
    }

    /** A talkgroup tapped: hold it, or release it when it is the one held. */
    private fun askHold(tg: Int, encrypted: Boolean, phase2: Boolean) {
        if (SdrRadio.p25Hold == tg) {
            com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle("Release talkgroup $tg?")
                .setMessage("The SDR goes back to all its scans in Settings › Hardware › RTL-SDR radio.")
                .setPositiveButton("Release") { _, _ -> hold(null) }
                .setNegativeButton("Cancel", null).show()
            return
        }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Hold talkgroup $tg?")
            .setMessage("Plays only this talkgroup's clear calls, with no time limit, and keeps the SDR on P25: the radio sweep, " +
                "cellular check and ADS-B pause, and so do recordings. Listening for radios keying up nearby stays on for its calls. " +
                "Until you tap Release or scanning stops.\n\nLong-press a talkgroup to make it a priority or never play it." +
                (if (encrypted) "\n\nIts last call was encrypted: encrypted calls can't be played." else "") +
                (if (phase2) "\n\nIts last call was on a Phase 2 (TDMA) channel: those calls can't be played yet." else ""))
            .setPositiveButton("Hold") { _, _ -> hold(tg) }
            .setNegativeButton("Cancel", null).show()
    }

    /** Long-press: Priority (its calls play first and cut others), Never play, or back to normal. */
    private fun askPriority(tg: Int) {
        val now = when (tg) { in SdrRadio.p25Priority -> 1; in SdrRadio.p25Lockout -> 2; else -> 0 }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Talkgroup $tg")
            .setSingleChoiceItems(arrayOf("Normal", "Priority: plays first, cuts other calls", "Never play"), now) { d, i ->
                val pri = SdrRadio.p25Priority - tg + (if (i == 1) setOf(tg) else emptySet())
                val lock = SdrRadio.p25Lockout - tg + (if (i == 2) setOf(tg) else emptySet())
                Prefs.setP25Priority(this, pri); Prefs.setP25Lockout(this, lock)
                SdrRadio.p25Priority = pri; SdrRadio.p25Lockout = lock
                d.dismiss(); refresh()
            }
            .setNegativeButton("Cancel", null).show()
    }

    /** Wide-area police systems are often on VHF, which isn't searched unless ticked; heard besides another system, they take turns. */
    private fun askVhf() {
        val turns = Prefs.p25TurnMinutes(this)
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Search VHF too?")
            .setMessage("State, provincial and other wide-area police systems are often on VHF, 136-174 MHz. Receiving it well takes a " +
                "longer antenna than the one most receivers come with: about 50 cm. Each search takes longer.\n\n" +
                (if (turns == 0) "The SDR will also take turns: $TURN_MINUTES minutes on each system it finds." else "Systems keep taking turns, $turns min each.") +
                "\n\nBoth are in Settings › Hardware › RTL-SDR radio.")
            .setPositiveButton("Search VHF") { _, _ ->
                Prefs.setP25Bands(this, Prefs.p25Bands(this) + VHF)
                if (turns == 0) Prefs.setP25TurnMinutes(this, TURN_MINUTES)
                invalidateOptionsMenu(); refresh()
            }
            .setNegativeButton("Cancel", null).show()
    }

    /** What to call the system heard now in the list and in alerts. */
    private fun askSystemName(system: String) {
        val services = com.rfsentinel.app.sdr.P25Services
        val input = android.widget.EditText(this).apply { hint = "County police"; setText(services.systemName(this@P25Activity, system).orEmpty()) }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Name system $system")
            .setForm(input, "Shown here and in its alerts. Leave it empty to remove the name.")
            .setPositiveButton("Save") { _, _ ->
                runCatching { services.nameSystem(this, system, input.text.toString()) }.onFailure { toast("Couldn't save the name") }
                refresh()
            }
            .setNegativeButton("Cancel", null).show()
    }

    /** Names, and which talkgroups are law enforcement (unusual-activity alerts), from RadioReference or a file. */
    private fun askNames() {
        val rrApi = com.rfsentinel.app.sdr.RadioReference
        val services = com.rfsentinel.app.sdr.P25Services
        val choices = listOfNotNull<Pair<String, () -> Unit>>(
            "From RadioReference" to { askRadioReference() },
            "From a file" to { askListSystem(); Unit },
            SdrRadio.p25Log.summary().site?.let { s -> "%03X".format(s.sysId).let { id -> "Name system $id" to { askSystemName(id) } } },
            ("Remove names" to { rrApi.namesFile(this).delete(); services.clear(this); namesChanged() })
                .takeIf { rrApi.namesFile(this).exists() || services.any(this) })
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this).setTitle("Talkgroup names")
            .setItems(choices.map { it.first }.toTypedArray()) { _, i -> choices[i].second() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun namesChanged() { rrNames = null; historyAt = 0L; refresh() }

    /** The system a list is for: the one heard now or one in the call log, asked when there are several. */
    private fun askListSystem() = lifecycleScope.launch {
        val calls = withContext(Dispatchers.IO) { P25History.read(this@P25Activity) }.mapNotNull { it.site?.substringBefore('-') }.groupingBy { it }.eachCount()
        val here = SdrRadio.p25Log.summary().site?.let { "%03X".format(it.sysId) }
        val systems = (listOfNotNull(here) + calls.entries.sortedByDescending { it.value }.map { it.key }).distinct()
        fun open(system: String) { listSystem = system; listPicker.launch(arrayOf("*/*")) }
        when (systems.size) {
            0 -> toast("No P25 system heard yet: listen to its control channel first, then import its list")
            1 -> open(systems[0])
            else -> com.google.android.material.dialog.MaterialAlertDialogBuilder(this@P25Activity).setTitle("Which system?")
                .setItems(systems.map { "System $it · " + (if (it == here) "heard now" else "${calls[it]} calls") }.toTypedArray()) { _, i -> open(systems[i]) }
                .setNegativeButton("Cancel", null).show()
        }
    }

    private val listPicker = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        val system = listSystem
        if (uri == null || system == null) return@registerForActivityResult
        lifecycleScope.launch {
            val api = com.rfsentinel.app.sdr.P25Services
            val done = withContext(Dispatchers.IO) {
                runCatching {
                    val list = contentResolver.openInputStream(uri)?.use { api.parse(com.rfsentinel.app.sdr.FreqNames.readLimited(it)) }.orEmpty()
                    if (list.isEmpty()) "No talkgroups found in that file: it needs a talkgroup number, a name and a service on each line"
                    else {
                        api.saveOwn(this@P25Activity, system, list)
                        "${list.size} talkgroups imported for system $system, " +
                            "${list.count { it.service == com.rfsentinel.app.sdr.P25Services.Service.LAW }} law enforcement"
                    }
                }.getOrDefault("Couldn't read that file")
            }
            toast(done); namesChanged()
        }
    }

    /** Talkgroup names from RadioReference for the system heard (its system ID), or the RadioReference system number typed in. */
    private fun askRadioReference() {
        val rrApi = com.rfsentinel.app.sdr.RadioReference
        val auth = rrApi.auth(this)
        val sysId = SdrRadio.p25Log.summary().site?.sysId
        val b = com.google.android.material.dialog.MaterialAlertDialogBuilder(this).setTitle("Talkgroup names")
        if (auth == null) {
            b.setMessage("Names come from RadioReference.com: enter your RadioReference Premium login and developer key in " +
                "Settings › Hardware › RTL-SDR radio first.").setPositiveButton("OK", null).show()
            return
        }
        b.setMessage((if (sysId != null) "Import the talkgroup names RadioReference lists for this system (ID %03X)? ".format(sysId)
            else "No control channel heard yet: import by the RadioReference system number instead? ") +
            "This sends the system ID and your login to RadioReference. Watched talkgroups keep their own names.")
            .setPositiveButton("Import") { _, _ -> if (sysId != null) importNames(auth, sysId) else askSystemNumber(auth, null) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun importNames(auth: com.rfsentinel.app.sdr.RadioReference.Auth, sysId: Int) = lifecycleScope.launch {
        val systems = runCatching { com.rfsentinel.app.sdr.RadioReference.systems(auth, sysId) }
            .onFailure { toast("RadioReference: " + (it.message ?: "lookup failed")) }.getOrNull() ?: return@launch
        when (systems.size) {
            0 -> askSystemNumber(auth, sysId, "RadioReference lists no system with ID %03X. ".format(sysId))
            1 -> importSystem(auth, systems[0].sid, sysId, systems[0].name)
            else -> com.google.android.material.dialog.MaterialAlertDialogBuilder(this@P25Activity)
                .setTitle("Which system?")
                .setItems(systems.map { it.name }.toTypedArray()) { _, i -> importSystem(auth, systems[i].sid, sysId, systems[i].name) }
                .setNegativeButton("Cancel", null).show()
        }
    }

    private fun askSystemNumber(auth: com.rfsentinel.app.sdr.RadioReference.Auth, sysId: Int?, why: String = "") {
        val input = android.widget.EditText(this).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER; hint = "System number" }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("RadioReference system")
            .setForm(input, why + "Its number is in the system page's address: radioreference.com/db/sid/1234.")
            .setPositiveButton("Import") { _, _ -> input.text.toString().toIntOrNull()?.let { importSystem(auth, it, sysId) } }
            .setNegativeButton("Cancel", null).show()
    }

    private fun importSystem(auth: com.rfsentinel.app.sdr.RadioReference.Auth, sid: Int, sysId: Int?, name: String? = null) = lifecycleScope.launch {
        val list = runCatching { com.rfsentinel.app.sdr.RadioReference.talkgroups(auth, sid) }
            .onFailure { toast("RadioReference: " + (it.message ?: "lookup failed")) }.getOrNull() ?: return@launch
        if (list.isEmpty()) { toast("RadioReference lists no talkgroups for this system"); return@launch }
        val names = list.filter { it.name.isNotEmpty() }.associate { it.tg to it.name }
        withContext(Dispatchers.IO) {
            com.rfsentinel.app.sdr.RadioReference.saveNames(this@P25Activity, names)
            if (sysId != null) with(com.rfsentinel.app.sdr.P25Services) {
                val system = "%03X".format(sysId)
                saveRr(this@P25Activity, system, list)
                if (name != null && systemName(this@P25Activity, system) == null) nameSystem(this@P25Activity, system, name)
            }
        }
        namesChanged()
        toast("${names.size} talkgroup names from RadioReference")
    }

    private fun toast(text: String) = android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show()

    /** What the site relayed between radios lately ([P25Log.events]), newest first. */
    private fun showEvents() {
        val events = SdrRadio.p25Log.events()
        val fixes = SdrRadio.p25Log.fixes()
        if (events.isEmpty() && fixes.isEmpty()) {
            android.widget.Toast.makeText(this, "No radio events heard yet: status updates, messages, call alerts, remote " +
                "monitoring and radio GPS positions show here as the site relays them", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        fun time(at: Long) = DateUtils.formatDateTime(this, at, DateUtils.FORMAT_SHOW_TIME)
        val lines = (events.map { e ->
            e.at to time(e.at) + " · " + e.kind.replaceFirstChar { it.uppercase() } +
                (e.code?.let { c -> if (e.kind == "status update") " ${c shr 8}/${c and 0xff}" else " $c" } ?: "") + (e.source?.let { " · from $it" } ?: "") + " · to radio ${e.target}" +
                (e.tg?.let { tg -> " (talkgroup $tg" + ((watched[tg]?.ifEmpty { null } ?: rr(tg))?.let { ", $it" } ?: "") + ")" } ?: "")
        } + fixes.map { f ->
            val p = f.position
            // Shown here only: positions are never logged or exported.
            f.at to time(f.at) + " · Position · " + (if (p.outbound) "to" else "from") + " radio ${p.radio} · " +
                String.format(Locale.US, "%.5f, %.5f", p.lat, p.lon) + (p.radiusM?.let { String.format(Locale.US, " ±%.0f m", it) } ?: "")
        }).sortedByDescending { it.first }.map { it.second }.toTypedArray()
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Radio events")
            .setItems(lines, null)
            .setPositiveButton("Close", null).show()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        MENU_HISTORY -> {
            history = if (history == null) emptyList() else null
            historyAt = 0L
            title = if (history == null) "P25 talkgroups" else "P25 history"
            invalidateOptionsMenu(); refresh(); true
        }
        MENU_EXPORT -> { exportLog(); true }
        MENU_CALLS -> { VoiceHistory.show(this); true }
        MENU_EVENTS -> { showEvents(); true }
        MENU_NAMES -> { askNames(); true }
        MENU_VHF -> { askVhf(); true }
        MENU_HOLD -> {
            val tg = SdrRadio.p25Playing?.tg
            when {
                SdrRadio.p25Hold != null -> hold(null)
                tg != null -> hold(tg)
                else -> android.widget.Toast.makeText(this, "Tap a talkgroup to hold it, or tap Hold while a call plays", android.widget.Toast.LENGTH_LONG).show()
            }
            true
        }
        MENU_MUTE -> {
            val mute = !Prefs.p25Mute(this)
            Prefs.setP25Mute(this, mute); SdrRadio.p25Mute = mute
            invalidateOptionsMenu(); true
        }
        else -> super.onOptionsItemSelected(item)
    }

    private fun exportLog() = lifecycleScope.launch {
        val text = withContext(Dispatchers.IO) { P25History.file(this@P25Activity).takeIf { it.exists() }?.readText() }
        if (text == null || text.lines().size <= 2) {
            android.widget.Toast.makeText(this@P25Activity, "No calls logged yet", android.widget.Toast.LENGTH_LONG).show()
            return@launch
        }
        com.rfsentinel.app.util.Exporter.share(this@P25Activity, "rf_sentinel_p25_calls_${com.rfsentinel.app.util.Exporter.stamp()}.csv",
            text, "text/csv", "Export P25 call log")
    }

    private fun bindHistory(b: ItemDetectionBinding, h: P25History.Summary) {
        val name = h.tg?.let { watched[it] }
        b.labelText.text = listOfNotNull(h.tg?.let { "Talkgroup $it" } ?: "Private call to radio ${h.target}", name?.ifEmpty { "watched" },
            rr(h.tg)?.takeIf { name.isNullOrEmpty() }, "EMERGENCY".takeIf { h.emergency }, "encrypted".takeIf { h.encrypted }).joinToString("  ·  ")
        b.labelText.setTextColor(when {
            h.emergency -> EMERGENCY
            name != null -> ChipStyle.accent(this).first
            else -> b.macText.currentTextColor
        })
        b.macText.text = "${h.lastDay} today · ${h.lastWeek} this week · ${h.all} kept"
        b.metaText.text = listOfNotNull(
            h.busiestHour?.let { String.format(Locale.US, "busiest %02d:00", it) },
            "${h.radios} radio${if (h.radios == 1) "" else "s"}",
            when (services[h]) {
                com.rfsentinel.app.sdr.P25Services.Service.LAW -> "law enforcement"
                com.rfsentinel.app.sdr.P25Services.Service.OTHER -> "other service"
                com.rfsentinel.app.sdr.P25Services.Service.UNKNOWN -> if (h in likely) "probably law enforcement" else "service unknown"
                null -> null
            },
            DateUtils.getRelativeTimeSpanString(h.lastAt, System.currentTimeMillis(), DateUtils.SECOND_IN_MILLIS)
        ).joinToString(" · ")
    }

    @SuppressLint("NotifyDataSetChanged")
    private fun refresh() {
        if (SdrRadio.p25Hold != heldInMenu) invalidateOptionsMenu()
        watched = P25Log.watched(Prefs.p25Talkgroups(this))
        val q = binding.searchInput.text?.toString()?.trim().orEmpty()
        if (history != null) { refreshHistory(q); return }
        rows = SdrRadio.p25Log.rows().filter { r ->
            q.isEmpty() || listOfNotNull(title(r), r.tg?.let { watched[it] }, rr(r.tg), r.lastSource?.toString()).any { it.contains(q, ignoreCase = true) }
        }
        val s = SdrRadio.p25Log.summary()
        header.text = listOfNotNull(
            SdrRadio.p25Hold?.let { "Holding talkgroup $it · other radio uses paused" },
            SdrRadio.status.ifBlank { "No SDR running" },
            s.site?.let { site ->
                listOfNotNull(com.rfsentinel.app.sdr.P25Services.systemName(this, "%03X".format(site.sysId)), site.wacn?.let { "WACN %05X".format(it) }, "system %03X".format(site.sysId),
                    site.rfss?.let { rfss -> "site $rfss-${site.site}" }).joinToString(" · ")
            },
            if (s.messages > 0) "${s.messages} messages · ${s.registrations} radios registered" else null,
            SdrRadio.p25Missed.line(System.currentTimeMillis()),
            s.site?.let { noList(listOf("%03X".format(it.sysId))) }
        ).joinToString("\n")
        adapter.notifyDataSetChanged()
        val p25Off = SdrRadio.Mode.P25 !in SdrRadio.modes && SdrRadio.Mode.SMARTNET !in SdrRadio.modes
        val offerVhf = SdrRadio.p25Nothing && VHF !in Prefs.p25Bands(this)
        val empty = when {
            rows.isNotEmpty() -> null
            q.isNotEmpty() -> "Nothing matches."
            p25Off -> "P25 is off.\nTap here to open Settings › Hardware › RTL-SDR radio and tick P25 control channel. It runs while scanning, with an RTL-SDR plugged in."
            offerVhf -> "No P25 system heard on the bands searched.\nTap here to search VHF too: wide-area police systems are often there. It needs a longer antenna."
            else -> "No calls heard yet.\nTalkgroups show up here as the control channel grants them a channel."
        }
        binding.recyclerView.visibility = if (empty == null) View.VISIBLE else View.GONE
        binding.emptyText.text = empty.orEmpty()
        binding.emptyText.visibility = if (empty != null) View.VISIBLE else View.GONE
        binding.emptyText.isClickable = false // whichever link it had last time
        settingsLink(binding.emptyText, empty != null && q.isEmpty() && p25Off)
        if (empty != null && q.isEmpty() && !p25Off && offerVhf) binding.emptyText.setOnClickListener { askVhf() }
    }

    /** Said for the [systems] without a talkgroup list: nothing tells their police talkgroups from the rest. */
    private fun noList(systems: List<String>) = systems.filterNot { com.rfsentinel.app.sdr.P25Services.listed(this, it) }.takeIf { it.isNotEmpty() }
        ?.let { "No talkgroup list for system ${it.joinToString(", ")}: only talkgroups you named police can alert. Add a list in the menu › Talkgroup names." }

    private var all: List<P25History.Summary> = emptyList()

    @SuppressLint("NotifyDataSetChanged")
    private fun refreshHistory(q: String) {
        val now = System.currentTimeMillis()
        if (now - historyAt >= HISTORY_MS) {
            historyAt = now
            lifecycleScope.launch {
                val names = watched
                val (rows, whose, maybe) = withContext(Dispatchers.IO) {
                    val s = P25History.summarize(P25History.read(this@P25Activity), System.currentTimeMillis())
                    val api = com.rfsentinel.app.sdr.P25Services
                    val lists = s.mapNotNull { it.system }.distinct().associateWith { api.load(this@P25Activity, it) }
                    val tgs = s.filter { it.tg != null }
                    Triple(s, tgs.associateWith { api.of(it.tg!!, names, lists[it.system].orEmpty()) },
                        tgs.filter { api.likelyLaw(it.tg!!, names, lists[it.system].orEmpty()) }.toSet())
                }
                all = rows; services = whose; likely = maybe
                if (history != null) refreshHistory(binding.searchInput.text?.toString()?.trim().orEmpty())
            }
        }
        history = all.filter { h ->
            q.isEmpty() || listOfNotNull(h.tg?.toString(), h.target?.toString(), h.tg?.let { watched[it] }, rr(h.tg)).any { it.contains(q, ignoreCase = true) }
        }
        val days = Prefs.p25LogDays(this)
        header.text = if (days == 0) "The call log is off (Settings › Hardware › RTL-SDR radio › Keep the P25 call log)."
            else "Calls kept for $days days: ${all.sumOf { it.all }} calls, ${all.size} talkgroups / private calls." +
                (noList(all.mapNotNull { it.system }.distinct())?.let { "\n" + it } ?: "")
        adapter.notifyDataSetChanged()
        val empty = when {
            history!!.isNotEmpty() -> null
            q.isNotEmpty() && all.isNotEmpty() -> "Nothing matches."
            else -> "No calls logged yet.\nCalls are kept as the control channel grants them while P25 runs."
        }
        binding.recyclerView.visibility = if (empty == null) View.VISIBLE else View.GONE
        binding.emptyText.text = empty.orEmpty()
        binding.emptyText.visibility = if (empty != null) View.VISIBLE else View.GONE
        settingsLink(binding.emptyText, false)
    }

    companion object {
        private const val MENU_HISTORY = 1
        private const val MENU_EXPORT = 2
        private const val MENU_MUTE = 3
        private const val MENU_HOLD = 4
        private const val MENU_CALLS = 5
        private const val MENU_EVENTS = 6
        private const val MENU_NAMES = 7
        private const val MENU_VHF = 20
        private const val VHF = "vhf"
        /** Minutes on each system when VHF is added: long enough to hear calls, short enough not to miss the other for long. */
        private const val TURN_MINUTES = 3
        private const val HISTORY_MS = 30_000L
        /** The system the file being picked is for: the picker can outlive this screen. */
        private var listSystem: String? = null
        private val EMERGENCY = 0xFFD0503C.toInt()

        /** "Talkgroup 1234", or "Private call to radio 123456". */
        fun title(r: P25Log.Row) = r.tg?.let { "Talkgroup $it" } ?: "Private call to radio ${r.target}"
    }
}
