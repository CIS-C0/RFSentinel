package com.rfsentinel.app.oui

import android.content.Context
import androidx.core.content.edit
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import com.rfsentinel.app.data.AlertKind
import com.rfsentinel.app.detect.Hit
import com.rfsentinel.app.util.MacUtil
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * The editable watchlist: bundled regional preset JSON assets plus user-added
 * custom entries (SharedPreferences). Entries match by MAC prefix, exact MAC,
 * name substring or manufacturer substring (see [OuiEntry.prefix]).
 *
 * Matching runs on scanner threads while [load] may run on the UI thread, so
 * the lookup state is rebuilt off to the side and swapped in atomically.
 */
object OuiWatchlist {

    private const val PREFS = "oui_watchlist_prefs"
    private const val KEY_CUSTOM = "custom_entries"
    private const val KEY_ENABLED_PRESETS = "enabled_presets"
    private val DEFAULT_PRESETS = setOf("global")

    private val gson = Gson()
    private val listType = object : TypeToken<List<OuiEntry>>() {}.type

    private class State(
        /** Address entries keyed by hex digits: 12 = one device, 6 to 11 = a prefix (IEEE blocks are 9/7/6). */
        val byHex: Map<String, OuiEntry>,
        val nameRules: List<OuiEntry>,
        /** Name / SSID prefix rules. */
        val startsRules: List<OuiEntry>,
        val vendorRules: List<OuiEntry>,
        /** Requested-network rules keyed by the lower-cased network name. */
        val probeRules: Map<String, OuiEntry>,
        val fingerprintRules: Map<String, OuiEntry>,
        /** Bluetooth advert-pattern rules keyed by [com.rfsentinel.app.detect.AdvertFingerprint.key]. */
        val advertRules: Map<String, OuiEntry>,
        /** Rules of several conditions at once ([ComboRule]). */
        val comboRules: List<Pair<ComboRule, OuiEntry>>,
        val all: List<OuiEntry>
    )

    /**
     * False when a European region is on without the United States: Flock isn't deployed there, so its matches are
     * ignored (see FlockNoise). Canada doesn't count: it was on by default, so a European user may never have unticked it.
     */
    @Volatile
    var flockRegion = true
        private set

    /** Canada on without the United States: a few Flock cameras at most, so its weakest clues only list (FlockNoise). */
    @Volatile
    var flockRare = false
        private set

    /** Bumped on every (re)load, so a running scan can re-check devices against the new list. */
    @Volatile
    var version = 0
        private set

    @Volatile
    private var state = State(emptyMap(), emptyList(), emptyList(), emptyList(), emptyMap(), emptyMap(), emptyMap(), emptyList(), emptyList())

    /** Load order: regional presets after "global", so their labels win for shared prefixes. */
    val availablePresets = listOf("global", "canada", "us", "france", "uk", "portugal", "germany", "spain", "italy", "netherlands", "sweden", "bulgaria")

    /** Regions where Flock isn't deployed: their presets turn Flock detection off (FlockNoise). */
    private val NON_FLOCK_REGIONS = setOf("france", "uk", "portugal", "germany", "spain", "italy", "netherlands", "sweden", "bulgaria")

    @Synchronized
    fun load(context: Context) {
        val byKey = linkedMapOf<String, OuiEntry>()
        val enabled = getEnabledPresets(context)
        flockRegion = enabled.none { it in NON_FLOCK_REGIONS } || "us" in enabled
        flockRare = "canada" in enabled && "us" !in enabled
        for (preset in availablePresets.filter { it in enabled }) {
            loadPresetAsset(context, preset).forEach { byKey[it.prefix] = it }
        }
        readCustom(context).forEach { byKey[it.prefix] = it }
        val all = byKey.values.toList()
        state = State(
            byHex = all.filter { !it.isNameRule && !it.isStartsRule && !it.isVendorRule && !it.isProbeRule && !it.isFingerprintRule && !it.isAdvertRule && !it.isComboRule }
                .associateBy { MacUtil.hex(it.prefix) },
            nameRules = all.filter { it.isNameRule && it.ruleText.isNotEmpty() },
            startsRules = all.filter { it.isStartsRule && it.ruleText.isNotEmpty() },
            vendorRules = all.filter { it.isVendorRule && it.ruleText.isNotEmpty() },
            probeRules = all.filter { it.isProbeRule && it.ruleText.isNotEmpty() }.associateBy { it.ruleText.lowercase() },
            fingerprintRules = all.filter { it.isFingerprintRule && it.ruleText.isNotEmpty() }.associateBy { it.ruleText.lowercase() },
            advertRules = all.filter { it.isAdvertRule && it.ruleText.isNotEmpty() }.associateBy { it.ruleText.lowercase() },
            comboRules = all.mapNotNull { e -> if (e.isComboRule) ComboRule.parse(e.prefix)?.let { it to e } else null },
            all = all
        )
        version++
    }

    private fun loadPresetAsset(context: Context, preset: String): List<OuiEntry> {
        return try {
            val stream = context.assets.open("oui_presets/$preset.json")
            val text = BufferedReader(InputStreamReader(stream)).use { it.readText() }
            sanitize(gson.fromJson(text, listType))
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Gson bypasses Kotlin defaults/non-null types, so fill in anything a JSON file omitted. */
    private fun sanitize(list: List<OuiEntry>?): List<OuiEntry> =
        list.orEmpty().mapNotNull { e ->
            @Suppress("SENSELESS_COMPARISON", "USELESS_ELVIS")
            if (e.prefix == null || !isValidKey(e.prefix)) null
            else e.copy(
                prefix = normalizeKey(e.prefix),
                label = e.label ?: "",
                source = e.source ?: "",
                confidence = e.confidence ?: "confirmed"
            )
        }

    fun normalizeKey(key: String): String {
        val k = key.trim()
        return when {
            k.startsWith(OuiEntry.NAME, ignoreCase = true) -> OuiEntry.NAME + k.substringAfter(':').trim()
            k.startsWith(OuiEntry.STARTS, ignoreCase = true) -> OuiEntry.STARTS + k.substringAfter(':').trim()
            k.startsWith(OuiEntry.VENDOR, ignoreCase = true) -> OuiEntry.VENDOR + k.substringAfter(':').trim()
            k.startsWith(OuiEntry.PROBE, ignoreCase = true) -> OuiEntry.PROBE + k.substringAfter(':').trim()
            k.startsWith(OuiEntry.FINGERPRINT, ignoreCase = true) -> OuiEntry.FINGERPRINT + k.substringAfter(':').trim().lowercase()
            k.startsWith(OuiEntry.ADVERT, ignoreCase = true) -> OuiEntry.ADVERT + k.substringAfter(':').trim().lowercase()
            k.startsWith(ComboRule.PREFIX, ignoreCase = true) -> ComboRule.parse(k)?.key ?: k
            else -> MacUtil.normalize(k)
        }
    }

    private fun readCustom(context: Context): List<OuiEntry> {
        val json = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_CUSTOM, null) ?: return emptyList()
        return try {
            sanitize(gson.fromJson(json, listType))
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun writeCustom(context: Context, entries: List<OuiEntry>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putString(KEY_CUSTOM, gson.toJson(entries))
        }
    }

    /** With no saved choice: an install set up before Canada stopped being a default keeps it, so its detection doesn't silently change. */
    fun defaultPresets(setupDone: Boolean) = if (setupDone) DEFAULT_PRESETS + "canada" else DEFAULT_PRESETS

    /** The watchlist for a country code ("FR"), or null when there's none: setup ticks it, so nobody has to know it exists. */
    fun presetFor(country: String?): String? = when (country?.uppercase()) {
        "CA" -> "canada"; "US" -> "us"; "FR" -> "france"; "GB" -> "uk"; "PT" -> "portugal"; "DE" -> "germany"
        "ES" -> "spain"; "IT" -> "italy"; "NL" -> "netherlands"; "SE" -> "sweden"; "BG" -> "bulgaria"
        else -> null
    }?.takeIf { it in availablePresets }

    fun getEnabledPresets(context: Context): Set<String> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val default = defaultPresets(com.rfsentinel.app.util.Prefs.onboardingDone(context))
        val set = prefs.getStringSet(KEY_ENABLED_PRESETS, default) ?: default
        // Presets that no longer exist were merged into "canada".
        return set.map { if (it in availablePresets) it else "canada" }.toSet()
    }

    fun setEnabledPresets(context: Context, presets: Set<String>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putStringSet(KEY_ENABLED_PRESETS, presets)
        }
        load(context)
    }

    fun addCustomEntry(context: Context, entry: OuiEntry) {
        val key = normalizeKey(entry.prefix)
        val list = readCustom(context)
        val i = list.indexOfFirst { it.prefix == key }
        // An edit (label, alerts off) keeps its place: the saved order is the "last added" order.
        writeCustom(context, if (i < 0) list + entry.copy(prefix = key) else list.mapIndexed { j, e -> if (j == i) entry.copy(prefix = key) else e })
        load(context)
    }

    /** Your own entries' keys, oldest added first. */
    fun customKeys(context: Context): List<String> = readCustom(context).map { it.prefix }

    fun removeCustomEntry(context: Context, prefix: String) {
        val target = normalizeKey(prefix)
        writeCustom(context, readCustom(context).filterNot { it.prefix == target })
        load(context)
    }

    /** [entries] as compact JSON, the format [importCustomJson] reads. */
    fun entriesJson(entries: List<OuiEntry>): String = gson.toJson(entries)

    /** User entries as pretty JSON, for sharing between devices. */
    fun exportCustomJson(context: Context): String =
        GsonBuilder().setPrettyPrinting().create().toJson(readCustom(context))

    /** The valid entries in exported JSON, as your own entries; throws when it isn't a watchlist. */
    fun parseCustomJson(json: String): List<OuiEntry> =
        sanitize(gson.fromJson(json, listType)).map { it.copy(confidence = "custom") }

    /** Merges entries from exported JSON; returns how many were imported. */
    fun importCustomJson(context: Context, json: String): Int {
        val incoming = parseCustomJson(json)
        val keys = incoming.map { it.prefix }.toSet()
        writeCustom(context, readCustom(context).filterNot { it.prefix in keys } + incoming)
        load(context)
        return incoming.size
    }

    fun allEntries(): List<OuiEntry> = state.all

    /** Valid keys: address prefix (24 to 44 bits), full MAC, or a non-empty name:/starts:/vendor:/probe:/fp:/adv: rule. */
    fun isValidKey(prefix: String): Boolean {
        val k = prefix.trim()
        if (k.startsWith(ComboRule.PREFIX, true)) return ComboRule.parse(k) != null
        if (k.startsWith(OuiEntry.NAME, true) || k.startsWith(OuiEntry.STARTS, true) || k.startsWith(OuiEntry.VENDOR, true) ||
            k.startsWith(OuiEntry.PROBE, true) || k.startsWith(OuiEntry.FINGERPRINT, true) || k.startsWith(OuiEntry.ADVERT, true)) {
            return k.substringAfter(':').isNotBlank()
        }
        return MacUtil.isValidPrefix(k) || MacUtil.isValidMac(k)
    }

    /**
     * Returns the address-keyed entry for a MAC, or null. The most specific
     * entry wins: exact device, then the longest prefix.
     */
    fun match(mac: String): OuiEntry? {
        val table = state.byHex
        val hex = MacUtil.hex(mac)
        for (len in 12 downTo 6) {
            if (hex.length >= len) table[hex.take(len)]?.let { return it }
        }
        return null
    }

    /**
     * Every watchlist entry that matches, as signature hits. [random]: its address is a random one, which only looks
     * like a maker's block: a listed prefix means nothing then, one of your own entries or an exact address still does.
     */
    fun hits(mac: String, name: String?, vendors: List<String>, random: Boolean = false): List<Hit> {
        val s = state
        val out = mutableListOf<Hit>()
        match(mac)?.takeIf { !random || it.isCustom || MacUtil.hex(it.prefix).length == 12 }?.let {
            out += it.toHit(
                if (MacUtil.hex(it.prefix).length == 12) "Exact address $mac is on the watchlist"
                else "Address starts with the watchlisted prefix ${it.prefix}"
            )
        }
        if (name != null) {
            s.nameRules.filter { name.contains(it.ruleText, ignoreCase = true) }
                .forEach { out += it.toHit("Name \"$name\" contains \"${it.ruleText}\"") }
            s.startsRules.filter { name.trimStart().startsWith(it.ruleText, ignoreCase = true) }
                .forEach { out += it.toHit("Name \"$name\" starts with \"${it.ruleText}\"") }
        }
        if (vendors.isNotEmpty()) {
            s.vendorRules.forEach { rule ->
                vendors.firstOrNull { it.contains(rule.ruleText, ignoreCase = true) }
                    ?.let { out += rule.toHit("Manufacturer \"$it\" contains \"${rule.ruleText}\"") }
            }
        }
        return out
    }

    /** Hits for devices asking for watched network names ([probed]: names one device requested). */
    fun probeHits(probed: Collection<String>): List<Hit> = probeHits(state.probeRules, probed)

    /** Hits for a device whose probe requests have a watched fingerprint. */
    fun fingerprintHits(fp: String?): List<Hit> = fp?.let { state.fingerprintRules[it.lowercase()] }
        ?.let { listOf(it.toHit("Its probe requests match the watched fingerprint $fp")) }.orEmpty()

    fun isFingerprintWatched(fp: String): Boolean = fp.lowercase() in state.fingerprintRules

    /** Hits for a Bluetooth device whose adverts have a watched pattern ("adv:" rules), whatever its address. */
    fun advertHits(a: com.rfsentinel.app.detect.Advert): List<Hit> {
        if (state.advertRules.isEmpty()) return emptyList()
        val key = com.rfsentinel.app.detect.AdvertFingerprint.key(a) ?: return emptyList()
        return listOfNotNull(state.advertRules[key]?.toHit("Its Bluetooth adverts match the watched pattern $key"))
    }

    fun isAdvertWatched(key: String): Boolean = key.lowercase() in state.advertRules

    /** Hits for your rules of several conditions ([ComboRule]) that all hold for a device. */
    fun comboHits(f: ComboRule.Facts): List<Hit> =
        state.comboRules.filter { it.first.matches(f) }.map { (rule, e) -> e.toHit("Matches every condition: ${rule.describe()}") }

    /** Watchlist name / maker rules against what a device's WPS block names. */
    fun wpsHits(wps: com.rfsentinel.app.usb.ProbeIntel.Wps?): List<Hit> =
        if (wps == null) emptyList() else hits("", wps.text.ifEmpty { null }, listOfNotNull(wps.manufacturer))

    /** Whether requests for [ssid] raise an alert. */
    fun isProbeWatched(ssid: String): Boolean = ssid.trim().lowercase() in state.probeRules

    internal fun probeHits(rules: Map<String, OuiEntry>, probed: Collection<String>): List<Hit> {
        if (rules.isEmpty()) return emptyList()
        return probed.mapNotNull { ssid ->
            rules[ssid.trim().lowercase()]?.toHit("Asked for the watched network \"${ssid.trim()}\"")
        }.distinctBy { it.label }
    }

    /** The custom (user-added) entry keyed exactly by [prefix], if any. */
    fun customEntry(prefix: String): OuiEntry? =
        state.all.firstOrNull { it.prefix == normalizeKey(prefix) && it.isCustom }

    /**
     * The ways a device doesn't alert you, from your own entries it matches ([OuiEntry.alertsOff]): its address
     * entry first, then the entries behind its watchlist matches.
     */
    fun alertsOff(mac: String, hits: List<Hit>): Set<AlertKind> {
        if (hits.isEmpty()) return emptySet()
        val all = state.all
        val entries = listOfNotNull(customAddressEntry(mac)) +
            hits.filter { it.source == OuiEntry.YOURS }.mapNotNull { h -> all.firstOrNull { it.isCustom && it.label == h.label } }
        return entries.firstOrNull { it.alertsOff != null }?.alertsOffSet.orEmpty()
    }

    /** The user's own entry for this address or the longest of their prefixes it starts with, or null. */
    fun customAddressEntry(mac: String): OuiEntry? {
        val hex = MacUtil.hex(mac)
        return (12 downTo 6).firstNotNullOfOrNull { len -> state.byHex[hex.take(len)]?.takeIf { hex.length >= len && it.isCustom } }
    }
}
