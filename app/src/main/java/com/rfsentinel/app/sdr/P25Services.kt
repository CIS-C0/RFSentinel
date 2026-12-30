package com.rfsentinel.app.sdr

import android.content.Context
import com.rfsentinel.app.util.Prefs
import java.io.File

/**
 * Who uses a P25 talkgroup: law enforcement, another service, or unknown. Unusual-activity alerts are for law enforcement
 * only. Known from the names of the watched talkgroups, a list the user imports, and RadioReference's list for the system
 * heard ([refresh]), each kept per system: the same number is a police dispatch on one system and a bus on the next.
 */
object P25Services {
    enum class Service { LAW, OTHER, UNKNOWN }

    data class Entry(val tg: Int, val name: String, val service: Service)

    /** RadioReference's list is asked again after this long. */
    private const val FRESH_MS = 30 * 24 * 60 * 60_000L
    /** A system it doesn't list, sooner: a new one, or not yet told apart. */
    private const val NONE_MS = 24 * 60 * 60_000L
    /** After a failed lookup. */
    private const val RETRY_MS = 6 * 60 * 60_000L

    /** How far [likelyLaw] looks on each side. */
    private const val NEAR = 5

    private const val RR = "rr"
    private const val OWN = "own"

    // Generic words only: a force or an agency by its own name needs a list with a service column.
    private val LAW_WORDS = words("pol", "pd", "police\\w*", "polic[ií]a", "polizei\\w*", "polizia", "politie", "polis", "policja", "gendarmerie",
        "guardia", "carabinieri", "sheriff\\w*", "constable\\w*", "trooper\\w*", "highway patrol", "state patrol", "deput(y|ies)", "law")
    private val RESCUE_WORDS = words("fire\\w*", "fd", "ems", "medic\\w*", "ambulance\\w*", "hospital\\w*", "rescue", "incendie\\w*", "inc", "pompiers?",
        "feuerwehr", "rettung\\w*", "bomberos", "ambulan\\w*", "brandweer")
    private val CIVIL_WORDS = words("public works", "works", "road\\w*", "transit", "transport\\w*", "bus\\w*", "rail\\w*", "utilit\\w*", "water", "hydro",
        "electric\\w*", "gas", "school\\w*", "parks?", "parking", "security", "airport", "aircraft", "business", "media", "military", "ham",
        "corrections", "maintenance", "snow", "waste", "voirie", "travaux")
    /** Service tags that police share with others: the talkgroup's name decides. */
    private val SHARED_TAGS = listOf("multi", "interop", "federal", "other", "emergency ops", "deprecated", "data")

    private fun words(vararg w: String) = Regex("(?<![\\p{L}\\d])(${w.joinToString("|")})(?![\\p{L}\\d])", RegexOption.IGNORE_CASE)

    /** From a service tag ("Law Dispatch", "Fire-Tac"...; may be empty) and a talkgroup name. */
    fun of(tag: String, name: String): Service {
        val byTag = if (SHARED_TAGS.any { tag.trim().startsWith(it, ignoreCase = true) }) Service.UNKNOWN else byWords(tag)
        return if (byTag != Service.UNKNOWN) byTag else byWords(name)
    }

    /** Fire, ambulance or rescue by its words. */
    internal fun rescue(s: String) = RESCUE_WORDS.containsMatchIn(s)

    private fun byWords(s: String): Service {
        val law = LAW_WORDS.containsMatchIn(s); val rescue = RESCUE_WORDS.containsMatchIn(s)
        return when {
            law && !rescue -> Service.LAW
            law -> Service.UNKNOWN
            rescue || CIVIL_WORDS.containsMatchIn(s) -> Service.OTHER
            else -> Service.UNKNOWN
        }
    }

    /** The service of [tg] on [system] ("1A3"); a patch ([members]) is law enforcement when it carries such a talkgroup. */
    fun of(tg: Int, watched: P25Log.Watched, list: Map<Int, Entry>, members: List<Int> = emptyList()): Service {
        val byName = watched[tg]?.let { of("", it) } ?: Service.UNKNOWN
        val own = if (byName != Service.UNKNOWN) byName else list[tg]?.service ?: Service.UNKNOWN
        return if (own != Service.LAW && members.any { it != tg && of(it, watched, list) == Service.LAW }) Service.LAW else own
    }

    /**
     * A talkgroup nobody lists, between two listed ones that are both law enforcement: agencies get their numbers in blocks.
     * A guess (right 96% of the time over the lists of seven systems, half of their police found): it alerts, and says it is a guess.
     */
    fun likelyLaw(tg: Int, watched: P25Log.Watched, list: Map<Int, Entry>): Boolean {
        fun listed(n: Int) = n in list || !watched[n].isNullOrEmpty()
        fun nearest(step: Int) = (1..NEAR).map { tg + it * step }.firstOrNull(::listed)
        return !listed(tg) && listOf(-1, 1).all { step -> nearest(step)?.let { of(it, watched, list) } == Service.LAW }
    }

    private fun dir(context: Context) = File(context.filesDir, "p25")
    private fun file(context: Context, system: String, source: String) = File(dir(context), "services_${system}_$source.tsv")

    /** What is known of [system]'s talkgroups: your own list wins over RadioReference's. */
    fun load(context: Context, system: String?): Map<Int, Entry> = if (system == null) emptyMap() else
        listOf(RR, OWN).fold(HashMap<Int, Entry>()) { all, source ->
            file(context, system, source).takeIf { it.exists() }?.readLines()?.mapNotNull(::entry)?.forEach { all[it.tg] = it }
            all
        }

    /** Every list's names as "1234 Name" lines, for [RadioReference.names]. A number two systems name differently has none. */
    fun nameLines(context: Context): String = dir(context).list().orEmpty().filter { it.startsWith("services_") && it.endsWith(".tsv") }
        .map { it.split('_')[1] }.distinct().flatMap { load(context, it).values }.filter { it.name.isNotEmpty() }
        .groupBy { it.tg }.filterValues { l -> l.map { it.name }.distinct().size == 1 }
        .entries.joinToString("\n") { (tg, l) -> "$tg ${l[0].name}" }

    @Volatile private var systemNames: Map<String, String>? = null
    private fun systemsFile(context: Context) = File(dir(context), "system_names.tsv")
    private fun systemNames(context: Context): Map<String, String> = systemNames ?: synchronized(this) {
        systemNames ?: systemsFile(context).takeIf { it.exists() }?.readLines().orEmpty().mapNotNull { l ->
            l.split('\t').takeIf { it.size == 2 && it[1].isNotBlank() }?.let { it[0] to it[1] }
        }.toMap().also { systemNames = it }
    }

    /** What you, or RadioReference, call the P25 system with ID [system] ("3A1"); null when nobody named it. */
    fun systemName(context: Context, system: String): String? = systemNames(context)[system]

    /** Names [system]; a blank [name] forgets it. */
    @Synchronized fun nameSystem(context: Context, system: String, name: String) {
        val clean = name.replace(Regex("\\s+"), " ").trim().take(60)
        val all = if (clean.isEmpty()) systemNames(context) - system else systemNames(context) + (system to clean)
        replace(systemsFile(context), all.entries.joinToString("\n") { "${it.key}\t${it.value}" })
        systemNames = all
    }

    fun saveOwn(context: Context, system: String, list: List<Entry>) = save(file(context, system, OWN), list)
    fun saveRr(context: Context, system: String, list: List<Entry>) = save(file(context, system, RR), list)
    fun clear(context: Context) {
        dir(context).listFiles { f -> f.name.startsWith("services_") }?.forEach { it.delete() }
        systemsFile(context).delete(); systemNames = emptyMap()
    }
    /** Whether [system] has a list: without one, none of its talkgroups can be told apart. */
    fun listed(context: Context, system: String) = listOf(RR, OWN).any { file(context, system, it).length() > 0 }
    fun any(context: Context) = dir(context).listFiles { f -> f.name.startsWith("services_") && f.length() > 0 }?.isNotEmpty() == true

    private fun save(f: File, list: List<Entry>) = replace(f, list.joinToString("\n", transform = ::line))

    private fun replace(f: File, text: String) {
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".tmp")
        tmp.writeText(text)
        // The second try is for systems that don't rename over an existing file (the tests on Windows).
        if (!tmp.renameTo(f) && !(f.delete() && tmp.renameTo(f))) { tmp.delete(); throw java.io.IOException("couldn't save ${f.name}") }
    }

    internal fun line(e: Entry) = "${e.tg}\t${e.service}\t${e.name.replace(Regex("\\s+"), " ").trim()}"
    internal fun entry(line: String): Entry? {
        val f = line.split('\t')
        if (f.size < 3) return null
        return Entry(f[0].toIntOrNull() ?: return null, f[2], Service.entries.firstOrNull { it.name == f[1] } ?: return null)
    }

    /**
     * A talkgroup list: RadioReference's CSV download, any CSV with a talkgroup number, a name and a service
     * column (its header may come after other lines), or plain "1234 Sheriff dispatch" lines.
     */
    fun parse(text: String): List<Entry> {
        val rows = text.removePrefix("\uFEFF").lines().filter { it.isNotBlank() }.map { FreqNames.fields(it) }
        val numbers = listOf("decimal", "dec", "talkgroup", "tgid", "tg")
        val headAt = rows.indexOfFirst { r -> r.size > 1 && r.any { it.lowercase() in numbers } }
        val head = rows.getOrNull(headAt).orEmpty().map { it.lowercase() }
        fun col(vararg names: String) = names.firstNotNullOfOrNull { n -> head.indexOf(n).takeIf { it >= 0 } }
        val tgCol = head.indexOfFirst { it in numbers }.takeIf { it >= 0 }
        val nameCol = col("description", "name", "alpha tag"); val alphaCol = col("alpha tag"); val tagCol = col("tag", "service tag", "service")
        fun entry(tg: String?, name: String, tag: String) =
            tg?.toIntOrNull()?.takeIf { it in 1..0xFFFF }?.let { Entry(it, name.take(60), of(tag, name)) }
        return (if (tgCol != null) rows.drop(headAt + 1).mapNotNull { r ->
            fun at(i: Int?) = i?.let { r.getOrNull(it) }.orEmpty()
            entry(r.getOrNull(tgCol), at(nameCol).ifEmpty { at(alphaCol) }, at(tagCol))
        } else rows.mapNotNull { r ->
            val f = if (r[0].toIntOrNull() == null) r.joinToString(", ").split(Regex("\\s+"), 2) else r
            val texts = f.drop(1).filter { it.isNotBlank() && it.toDoubleOrNull() == null }
            entry(f[0], texts.firstOrNull().orEmpty(), if (texts.size > 1) texts.last() else "")
        }).distinctBy { it.tg }.take(20_000)
    }

    private val triedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Asks RadioReference for the talkgroups of the system heard at [site], once a month, when its switch is on and a login is
     * stored ([RadioReference.ready]). Sends the system ID, never where you are. Call off the main thread.
     */
    // shortcut: kept per system ID; two systems sharing one (rare, far apart) share the list until it is asked again. Add the site if it matters.
    suspend fun refresh(context: Context, site: P25Tsbk.Site, controlHz: Long?, now: Long) {
        // The network's number and the control channel tell apart systems sharing an ID: both come within seconds.
        if (!RadioReference.ready(context) || site.wacn == null || controlHz == null) return
        val system = "%03X".format(site.sysId)
        val f = file(context, system, RR)
        val fresh = if (f.length() > 0) FRESH_MS else NONE_MS
        if (f.exists() && now - f.lastModified() in 0 until fresh || now - (triedAt[system] ?: 0L) < RETRY_MS) return
        triedAt[system] = now
        val log = com.rfsentinel.app.util.HwLogs.sdr
        try {
            val here = listOfNotNull(system, site.rfss, site.site).joinToString("-")
            val heard = (P25History.read(context).filter { it.site == here }.mapNotNull { it.hz } + controlHz).distinct()
            val (name, list) = RadioReference.talkgroupsHeard(context, site, heard)
            saveRr(context, system, list)
            if (name != null && systemName(context, system) == null) nameSystem(context, system, name)
            log.log("P25 talkgroup services: " + if (list.isEmpty()) "RadioReference doesn't list this system for your region"
                else "${list.size} from RadioReference, ${list.count { it.service == Service.LAW }} law enforcement")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            log.log("P25 talkgroup services: RadioReference lookup failed (${e.javaClass.simpleName})")
        }
    }
}
