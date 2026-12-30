package com.rfsentinel.app.sdr

import android.content.Context
import com.rfsentinel.app.util.Prefs
import com.rfsentinel.app.util.SecureStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Names RTL-SDR hits from RadioReference.com's database (Settings > RTL-SDR radio, off by
 * default): the FCC licences within a few km of you (fccGetProxCallsigns), then each licence's
 * frequencies (fccGetCallsign), so a hit within ± the tolerance gets the licensee's name.
 * Needs the user's own RadioReference Premium login and a RadioReference developer key (both
 * stored encrypted on the phone; the full build carries the app's own key, used when none is typed). What's sent: the login and your position rounded to ~1 km,
 * only when you're somewhere not looked up in the last day. FCC licences cover the US.
 * P25 talkgroups › Talkgroup names: the P25 system's talkgroup names (getTrsBySysid, getTrsTalkgroups), when asked;
 * sends the system ID heard on the control channel (or the RadioReference system number typed in). Kept in a file.
 * With the switch on, unusual talkgroup alerts ask the same on their own, once a month per system, to tell law
 * enforcement from the rest ([talkgroupsHeard], [P25Services]).
 */
object RadioReference {

    const val USER_KEY = "radioreference_user"
    const val PASS_KEY = "radioreference_password"
    const val APPKEY_KEY = "radioreference_appkey"

    private const val ENDPOINT = "https://api.radioreference.com/soap2/index.php"
    private const val NS = "http://api.radioreference.com/soap2"
    /** RadioReference asks to keep proximity searches under ~3 miles. */
    private const val RANGE_KM = 4.5
    private const val MAX_CALLSIGNS = 25
    private const val MAX_SYSTEMS = 6
    /** Half the closest P25 channel spacing. */
    private const val SAME_CHANNEL_HZ = 3_000L
    private const val REFRESH_MS = 24 * 3600_000L

    @Volatile var status: String = ""; private set
    @Volatile private var lastArea: Pair<Double, Double>? = null
    @Volatile private var lastAreaAt = 0L
    @Volatile private var busy = false

    data class Auth(val user: String, val password: String, val appKey: String)

    fun auth(context: Context): Auth? {
        val u = SecureStore.get(context, USER_KEY)?.takeIf { it.isNotBlank() } ?: return null
        val p = SecureStore.get(context, PASS_KEY)?.takeIf { it.isNotBlank() } ?: return null
        val k = SecureStore.get(context, APPKEY_KEY)?.takeIf { it.isNotBlank() } ?: builtInKey.ifEmpty { return null }
        return Auth(u, p, k)
    }

    /** The app's own developer key (full build, from local.properties), so a Premium login is enough. */
    val builtInKey: String get() = com.rfsentinel.app.BuildConfig.RR_APP_KEY

    fun ready(context: Context) = Prefs.radioReferenceOn(context) && auth(context) != null

    /** ~1 km grid, so the exact position never leaves the phone. */
    fun snap(lat: Double, lon: Double) = Math.round(lat * 100) / 100.0 to Math.round(lon * 100) / 100.0

    /**
     * Looks up the licences around [lat] / [lon] unless that ~1 km area was done in the last day;
     * fills [FreqNames.nearby]. Safe to call on every hit.
     */
    suspend fun refreshAround(context: Context, lat: Double, lon: Double) {
        if (!ready(context) || busy) return
        val area = snap(lat, lon)
        if (area == lastArea && System.currentTimeMillis() - lastAreaAt < REFRESH_MS) return
        val a = auth(context) ?: return
        busy = true
        try {
            withContext(Dispatchers.IO) {
                status = "RadioReference: looking up licences near you…"
                val calls = proxCallsigns(a, area.first, area.second)
                val names = ArrayList<FreqNames.Name>()
                for (c in calls.take(MAX_CALLSIGNS)) {
                    runCatching { callsignFreqs(a, c.callsign) }.getOrNull()?.forEach { hz ->
                        names += FreqNames.Name(hz, "${c.licensee.take(60)} (${c.callsign}, ${com.rfsentinel.app.util.Units.distance(c.km * 1000)})", "RadioReference")
                    }
                }
                FreqNames.nearby = names
                lastArea = area; lastAreaAt = System.currentTimeMillis()
                status = if (calls.isEmpty()) "RadioReference: no FCC licences within ${com.rfsentinel.app.util.Units.distance(RANGE_KM * 1000)}. It only covers the United States."
                    else "RadioReference: ${calls.size} licences, ${names.size} frequencies near you"
            }
        } catch (e: Exception) {
            status = "RadioReference: " + (e.message ?: "lookup failed").removePrefix("RadioReference ")
        } finally {
            busy = false
        }
    }

    /** Settings "Test login": one small query; returns a human answer. */
    suspend fun test(context: Context): String = withContext(Dispatchers.IO) {
        val a = auth(context) ?: return@withContext if (builtInKey.isEmpty()) "Enter the username, password and developer key first" else "Enter the username and password first"
        // Its own small call: sends nothing about where you are, and a proximity search can take too long to answer.
        runCatching {
            val until = parseExpiry(call("getUserData", "", a))
            if (until == null) "Login works" else "Login works, subscription until $until"
        }.getOrElse { it.message ?: "Failed" }
    }

    data class Callsign(val callsign: String, val licensee: String, val km: Double)

    /** A trunked system in RadioReference's database: [sid] its number there (radioreference.com/db/sid/…). */
    data class TrsSystem(val sid: Int, val name: String)

    /** The systems RadioReference lists under P25 system ID [sysId] (several systems can share one). */
    suspend fun systems(a: Auth, sysId: Int): List<TrsSystem> = withContext(Dispatchers.IO) {
        parseSystems(call("getTrsBySysid", "<sysid xsi:type=\"xsd:string\">%X</sysid>".format(sysId), a))
    }

    /** The talkgroups of system [sid]: name, and service from RadioReference's service tag. */
    suspend fun talkgroups(a: Auth, sid: Int): List<P25Services.Entry> = withContext(Dispatchers.IO) {
        val xml = call("getTrsTalkgroups", "<sid xsi:type=\"xsd:int\">$sid</sid><tgCid xsi:type=\"xsd:int\">0</tgCid>" +
            "<tgTag xsi:type=\"xsd:int\">0</tgTag><tgDec xsi:type=\"xsd:int\">0</tgDec>", a)
        // Tags can come as bare numbers: their names are asked, a missing one leaves the talkgroup's name to decide.
        val tags = HashMap<Int, String>()
        for (id in unnamedTags(xml)) runCatching { parseTag(call("getTag", "<id xsi:type=\"xsd:int\">$id</id>", a)) }.getOrNull()?.let { tags[id] = it }
        parseEntries(xml, tags)
    }

    /** What tells apart systems that share a system ID. */
    data class TrsDetails(val sid: Int, val country: String, val wacns: Set<Int>, val freqs: List<Long>)

    /**
     * The name and talkgroups of the system heard at [site], on the frequencies [heard]; none when RadioReference lists none that
     * fits it and the region set in the app. Throws when it can't be reached.
     */
    suspend fun talkgroupsHeard(context: Context, site: P25Tsbk.Site, heard: List<Long>): Pair<String?, List<P25Services.Entry>> = withContext(Dispatchers.IO) {
        val a = auth(context) ?: throw java.io.IOException("RadioReference: no login")
        val listed = systems(a, site.sysId).take(MAX_SYSTEMS)
        val found = listed.map { s ->
            val sid = "<sid xsi:type=\"xsd:int\">${s.sid}</sid>"
            parseDetails(s.sid, call("getTrsDetails", sid, a), call("getTrsSites", sid, a))
        }
        pick(found, site.wacn, heard, com.rfsentinel.app.oui.OuiWatchlist.getEnabledPresets(context))
            ?.let { sid -> listed.firstOrNull { it.sid == sid }?.name to talkgroups(a, sid) } ?: (null to emptyList())
    }

    /** The imported names, "1234 Name" lines ([P25Log.watched] reads them). */
    fun namesFile(context: Context) = java.io.File(context.filesDir, "p25_talkgroup_names.txt")
    fun saveNames(context: Context, names: Map<Int, String>) =
        namesFile(context).writeText(names.toSortedMap().entries.joinToString("\n") { (tg, n) -> "$tg ${n.replace('\n', ' ')}" })
    fun names(context: Context): P25Log.Watched =
        P25Log.watched(P25Services.nameLines(context) + "\n" + namesFile(context).takeIf { it.exists() }?.readText().orEmpty())

    private fun proxCallsigns(a: Auth, lat: Double, lon: Double): List<Callsign> {
        val xml = call("fccGetProxCallsigns",
            "<lat xsi:type=\"xsd:decimal\">$lat</lat><lon xsi:type=\"xsd:decimal\">$lon</lon>" +
                "<range xsi:type=\"xsd:decimal\">$RANGE_KM</range><unit xsi:type=\"xsd:string\">k</unit>", a)
        return parseProx(xml)
    }

    private fun callsignFreqs(a: Auth, callsign: String): List<Long> =
        parseFrequencies(call("fccGetCallsign", "<callsign xsi:type=\"xsd:string\">${esc(callsign)}</callsign>", a))

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    /** One SOAP (rpc / encoded) call; throws with RadioReference's own message on a fault. */
    private fun call(op: String, params: String, a: Auth): String {
        val body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
            "<SOAP-ENV:Envelope xmlns:SOAP-ENV=\"http://schemas.xmlsoap.org/soap/envelope/\" xmlns:ns1=\"$NS\" " +
            "xmlns:xsd=\"http://www.w3.org/2001/XMLSchema\" xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" " +
            "xmlns:SOAP-ENC=\"http://schemas.xmlsoap.org/soap/encoding/\" SOAP-ENV:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<SOAP-ENV:Body><ns1:$op>$params<authInfo xsi:type=\"ns1:authInfo\">" +
            "<username xsi:type=\"xsd:string\">${esc(a.user)}</username><password xsi:type=\"xsd:string\">${esc(a.password)}</password>" +
            "<appKey xsi:type=\"xsd:string\">${esc(a.appKey)}</appKey><version xsi:type=\"xsd:string\">latest</version>" +
            "<style xsi:type=\"xsd:string\">rpc</style></authInfo></ns1:$op></SOAP-ENV:Body></SOAP-ENV:Envelope>"
        val conn = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; connectTimeout = 15_000; readTimeout = 30_000
            setRequestProperty("Content-Type", "text/xml; charset=utf-8")
            setRequestProperty("SOAPAction", "\"$NS#$op\"")
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream ?: conn.inputStream
            val text = stream.use { String(it.readBytes(), Charsets.UTF_8) }
            fault(text)?.let { throw java.io.IOException(it) }
            return text
        } catch (e: java.net.SocketTimeoutException) {
            throw java.io.IOException("RadioReference didn't answer in time. Try again.", e)
        } finally {
            conn.disconnect()
        }
    }

    // ---- response parsing (pure; unit-tested) ----

    /** When the Premium subscription ends, from a getUserData answer. */
    fun parseExpiry(xml: String): String? =
        Regex("<subExpireDate[^>]*>([^<]+)</subExpireDate>").find(xml)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

    /** The faultstring of a SOAP fault, or null. */
    fun fault(xml: String): String? {
        if (!xml.contains("Fault")) return null
        return Regex("<faultstring[^>]*>(.*?)</faultstring>", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1)?.trim()
    }

    /** The child elements' text of each <item> in the response (the answers are flat). */
    private fun items(xml: String): List<Map<String, String>> =
        Regex("<item\\b[^>]*>(.*?)</item>", RegexOption.DOT_MATCHES_ALL).findAll(xml).map { item ->
            Regex("<([A-Za-z0-9_]+)\\b[^>]*>([^<]*)</\\1>").findAll(item.groupValues[1])
                .associate { it.groupValues[1] to unescape(it.groupValues[2].trim()) }
        }.toList()

    private fun unescape(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
        .replace("&apos;", "'").replace("&amp;", "&")

    fun parseSystems(xml: String): List<TrsSystem> = items(xml).mapNotNull { m ->
        m["sid"]?.toIntOrNull()?.let { TrsSystem(it, m["sName"]?.takeIf { n -> n.isNotBlank() } ?: "System $it") }
    }.distinctBy { it.sid }

    /** Each talkgroup's number, and its fields. Read per <tgDec> (its tags are a nested list, which [items] would cut short); they come after it. */
    private fun talkgroupFields(xml: String): List<Pair<Int, String>> {
        val decs = Regex("<tgDec[^>]*>\\s*(\\d+)\\s*</tgDec>").findAll(xml).toList()
        return decs.mapIndexedNotNull { i, m ->
            m.groupValues[1].toIntOrNull()?.takeIf { it in 1..0xFFFF }
                ?.let { it to xml.substring(m.range.last + 1, if (i + 1 < decs.size) decs[i + 1].range.first else xml.length) }
        }
    }

    private fun field(xml: String, tag: String) =
        Regex("<$tag\\b[^>]*>([^<]*)</$tag>").find(xml)?.groupValues?.get(1)?.let(::unescape)?.trim()?.takeIf { it.isNotEmpty() }

    /** Each talkgroup's description, or its alpha tag when it has none. */
    fun parseTalkgroups(xml: String): Map<Int, String> = parseEntries(xml, emptyMap()).filter { it.name.isNotEmpty() }.associate { it.tg to it.name }

    /** Each talkgroup with its service; [tags]: the names of the tags that came as numbers only. */
    fun parseEntries(xml: String, tags: Map<Int, String>): List<P25Services.Entry> = talkgroupFields(xml).map { (tg, f) ->
        val alpha = field(f, "tgAlpha").orEmpty(); val descr = field(f, "tgDescr").orEmpty()
        val tag = field(f, "tagDescr") ?: field(f, "tagId")?.toIntOrNull()?.let { tags[it] }.orEmpty()
        P25Services.Entry(tg, descr.ifEmpty { alpha }.take(60), P25Services.of(tag, "$alpha $descr"))
    }.distinctBy { it.tg }

    /** The tag numbers of talkgroups whose tag has no name in the answer. */
    fun unnamedTags(xml: String): Set<Int> = talkgroupFields(xml).filter { (_, f) -> field(f, "tagDescr") == null }
        .mapNotNull { (_, f) -> field(f, "tagId")?.toIntOrNull() }.toSet()

    fun parseTag(xml: String): String? = field(xml, "tagDescr")

    fun parseDetails(sid: Int, details: String, sites: String) = TrsDetails(sid, field(details, "sCountry").orEmpty(),
        Regex("<wacn\\b[^>]*>\\s*([0-9A-Fa-f]+)\\s*</wacn>").findAll(details).mapNotNull { it.groupValues[1].toIntOrNull(16) }.toSet(),
        Regex("<freq\\b[^>]*>\\s*([0-9.]+)\\s*</freq>").findAll(sites).mapNotNull { m -> m.groupValues[1].toDoubleOrNull()?.let { Math.round(it * 1e6) } }
            .distinct().toList())

    /** The preset a country is, as RadioReference may write it (its own country numbers 1 and 2 included); null for the others. */
    private fun preset(country: String) = when (country.trim().lowercase()) {
        "1", "us", "usa", "united states", "united states of america" -> "us"
        "2", "ca", "canada" -> "canada"
        else -> null
    }

    /**
     * Which of the systems sharing the system ID heard is the one here: not one of another country than the [regions] set,
     * nor of another network ([wacn]); then the one listed on most of the frequencies [heard]. Null when none is surely it.
     */
    fun pick(found: List<TrsDetails>, wacn: Int?, heard: List<Long>, regions: Set<String>): Int? {
        val set = regions - "global"
        val fits = found.filter { s ->
            val country = preset(s.country)
            (set.isEmpty() || country == null || country in set) && (wacn == null || s.wacns.isEmpty() || wacn in s.wacns)
        }
        val scored = fits.map { s -> s to heard.count { h -> s.freqs.any { kotlin.math.abs(it - h) <= SAME_CHANNEL_HZ } } }
        val best = scored.maxOfOrNull { it.second } ?: return null
        if (best == 0) return fits.singleOrNull()?.takeIf { wacn != null && wacn in it.wacns }?.sid
        return scored.filter { it.second == best }.singleOrNull()?.first?.sid
    }

    fun parseProx(xml: String): List<Callsign> = items(xml).mapNotNull { m ->
        val cs = m["callsign"]?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val dist = m["distance"]?.toDoubleOrNull() ?: 0.0
        Callsign(cs, m["licensee"]?.takeIf { it.isNotBlank() } ?: cs, dist)
    }.sortedBy { it.km }

    /** The frequencies (MHz → Hz) of an fccGetCallsign answer. */
    fun parseFrequencies(xml: String): List<Long> =
        Regex("<frequency[^>]*>([0-9.]+)</frequency>").findAll(xml)
            .mapNotNull { it.groupValues[1].toDoubleOrNull()?.let { mhz -> (mhz * 1_000_000).toLong() } }
            .filter { it in 25_000_000L..1_800_000_000L }.distinct().toList()
}
