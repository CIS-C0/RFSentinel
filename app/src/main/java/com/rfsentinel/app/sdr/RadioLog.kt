package com.rfsentinel.app.sdr

/**
 * The RTL-SDR transmissions heard recently, one entry per frequency, for the main list: last
 * signal strength, strongest, and whether the transmitter is getting closer or farther. A
 * trend is called when the signal moved by at least the step set in Settings (in dB) since the
 * last call - signal strength only, so it's a rough guide (antenna, terrain and power all count).
 */
object RadioLog {

    enum class Trend { NEW, CLOSER, FARTHER, STEADY }

    data class Entry(
        val freqHz: Long,
        val bandLabel: String,
        val kind: RadioWatch.Kind,
        val firstSeen: Long,
        val lastSeen: Long,
        val snrDb: Int,
        val peakSnrDb: Int,
        val confidence: Int,
        /** From the imported frequency list or RadioReference, when one matched. */
        val name: String?,
        val trend: Trend,
        /** The signal when the trend was last called: the next call compares to it. */
        val refSnrDb: Int,
        /** What it decoded as when looked at or played: "P25 digital radio", "digital radio (NXDN) · clear". */
        val digital: String? = null
    ) {
        val mhz: String get() = "%.4f".format(java.util.Locale.US, freqHz / 1e6)
    }

    /** A gap this long starts a new episode (a fresh "new", no trend from last time). */
    private const val EPISODE_GAP_MS = 90_000L
    /** Entries leave the list this long after they were last heard. */
    const val KEEP_MS = 5 * 60_000L

    private val entries = LinkedHashMap<Long, Entry>()

    /** Records a reading; returns CLOSER / FARTHER when that should be called out, else null. */
    @Synchronized
    fun observe(e: RadioWatch.Event, name: String?, stepDb: Int, now: Long): Trend? {
        val prev = entries[e.freqHz]
        if (prev == null || now - prev.lastSeen > EPISODE_GAP_MS) {
            entries[e.freqHz] = Entry(e.freqHz, e.band.label, e.band.kind, now, now, e.snrDb, e.snrDb, e.confidence,
                name, Trend.NEW, e.snrDb, decodedAs(e))
            prune(now)
            return null
        }
        val delta = e.snrDb - prev.refSnrDb
        val trend = when {
            stepDb > 0 && delta >= stepDb -> Trend.CLOSER
            stepDb > 0 && delta <= -stepDb -> Trend.FARTHER
            else -> null
        }
        entries[e.freqHz] = prev.copy(
            lastSeen = now, snrDb = e.snrDb, peakSnrDb = maxOf(prev.peakSnrDb, e.snrDb),
            confidence = maxOf(prev.confidence, e.confidence), name = name ?: prev.name,
            trend = trend ?: (if (prev.trend == Trend.NEW) Trend.STEADY else prev.trend),
            refSnrDb = if (trend != null) e.snrDb else prev.refSnrDb,
            digital = prev.digital ?: decodedAs(e)
        )
        return trend
    }

    /** What a transmission being played decoded as, for its row; nothing when the channel isn't listed (a walkie-talkie). */
    @Synchronized
    fun digital(freqHz: Long, note: String) {
        entries[freqHz]?.let { entries[freqHz] = it.copy(digital = note) }
    }

    /** The row (and alert key "radio:<hz>") of a raw-signal shape: 100 kHz steps, one row for each sort of hopper. */
    fun rawHz(f: RawSignatures.Found) = when (f.kind) {
        RawSignatures.Kind.HOPPER -> HOPPER_HZ
        RawSignatures.Kind.UNKNOWN -> UNKNOWN_HZ
        else -> f.centerHz / 100_000 * 100_000
    }

    /** Hops across 2.4 GHz: one row at the band's start, so muting it holds as it moves. */
    const val HOPPER_HZ = 2_400_000_000L
    const val UNKNOWN_HZ = 2_400_100_000L
    /** Rows that never alert. */
    val LISTED_ONLY = setOf(HOPPER_HZ, UNKNOWN_HZ)

    /**
     * A raw-signal shape ([RawSignatures]), listed like a transmission heard: its kind as the band, what heard it as the
     * decode note. A slow hopper is one row ([HOPPER_HZ]).
     */
    @Synchronized
    fun raw(f: RawSignatures.Found, now: Long) {
        val hz = rawHz(f)
        val prev = entries[hz]?.takeIf { now - it.lastSeen <= EPISODE_GAP_MS }
        entries[hz] = prev?.copy(lastSeen = now, snrDb = f.snrDb, peakSnrDb = maxOf(prev.peakSnrDb, f.snrDb), trend = Trend.STEADY)
            ?: Entry(hz, f.kind.label, RadioWatch.Kind.CUSTOM, now, now, f.snrDb, f.snrDb, f.kind.confidence, null, Trend.NEW, f.snrDb,
                f.source.takeIf { it.isNotEmpty() }?.let { "heard by $it" })
        prune(now)
    }

    private const val P25 = "P25 digital radio"
    private fun decodedAs(e: RadioWatch.Event) = if (e.p25Nac != null) P25 else if (e.tdma && e.band.kind == RadioWatch.Kind.TETRA) "TETRA radio" else null

    /** Heard within [KEEP_MS], most recent first. */
    @Synchronized
    fun current(now: Long = System.currentTimeMillis()): List<Entry> {
        prune(now)
        return entries.values.sortedByDescending { it.lastSeen }
    }

    @Synchronized
    fun clear() = entries.clear()

    private fun prune(now: Long) {
        entries.values.removeAll { now - it.lastSeen > KEEP_MS }
    }
}
