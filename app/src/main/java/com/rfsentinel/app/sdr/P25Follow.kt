package com.rfsentinel.app.sdr

/**
 * P25 voice, fourth step: one call heard live. A voice channel's samples (as [P25Demod.feed] takes them) to speech:
 * its voice frames ([P25Voice]) through the vocoder ([ImbeDecoder]) to [onSpeech], 20 ms (8 kHz) at a time.
 * [ended] once the call's terminator is heard with no voice right after it, or it turns out encrypted; [quietS]: seconds
 * since the last voice frame. Terminators before any voice don't end it: a site fills a new call's channel with them until
 * its radio talks. A terminator that says the site took the channel back ends it at once.
 * [lsm]: the LSM path (a symbol's phase change): simulcast sites need it, and real recordings decoded C4FM sites at least as well.
 * [onOtherCall]: another talkgroup's call going on, as the link control announces it (channel, talkgroup), each time
 * after the first; [talker] the radio talking, from its link control, and [alias] its name when it sends one (L3Harris).
 * [onPosition]: a radio's GPS position from a data packet on the channel ([P25Pdu]); [dataPackets] how many were heard.
 */
class P25Follow(offsetHz: Double, lsm: Boolean = false, private val grantClear: Boolean = false,
                private val onOtherCall: ((Int, Int) -> Unit)? = null, private val onPosition: ((P25Tsbk.Position) -> Unit)? = null,
                private val onSpeech: (ShortArray) -> Unit) {

    private val imbe = ImbeDecoder()
    private var samples = 0L
    private var lastVoice = 0L
    /** Voice frames played (each 180 ms). */
    var frames = 0; private set
    var ended = false; private set
    /** Why it [ended]: "terminator" or "encrypted". */
    var endedBy: String? = null; private set
    /** LDU2s that read as encrypted once, not confirmed by the next ([P25Voice.confirmsEncryption]): skipped. */
    var garbled = 0; private set
    private var lastAlgid: Int? = null
    /**
     * Speech waits until the call is known clear (the grant, a link control or an encryption sync says so): an encrypted
     * call's voice decodes to screech, and was played until two encryption syncs confirmed it.
     */
    private var clear = grantClear
    /** The grant, a link control or a sync said clear: nothing mutes it again. */
    private var known = grantClear
    private val held = ArrayList<ShortArray>()
    /** When the terminator that may end the call was heard (the last one before any voice, the first one after it), or -1. */
    private var overAt = -1L
    private var talked = false
    var talker: Int? = null; private set
    /** The [talker]'s name, as far as it was heard; null when it sends none. Only read from clear calls. */
    var alias: String? = null; private set
    /** The name's four parts as they come in, and the radio they are from: the one named after the first part, or null. */
    private val parts = arrayOfNulls<String>(4)
    private var partsOf: Int? = null
    private val updates = HashSet<Long>()
    var dataPackets = 0; private set
    /** The channel's NAC once two frames in a row said it, for damaged NIDs ([P25Frame.nid]). */
    private var nac: Int? = null
    private var nacRead: Int? = null

    private val demod: P25Demod = P25Demod(offsetHz, P25Voice.LDU_DIBITS, if (lsm) P25Demod.Mod.LSM else P25Demod.Mod.C4FM) { f ->
        val v = P25Voice.decode(f, demod.soft, nac)
        val nid = v?.nid ?: P25Frame.nid(P25Frame.stripStatus(f), P25Frame.soft(f, demod.soft), nac)
        if (nid != null) { if (nid.nac == nacRead) nac = nid.nac; nacRead = nid.nac }
        when {
            // Of this channel's own network code: a word of noise reads as some NID once in a while, and cut the call.
            v == null -> if (nid != null && nid.duid in TERMINATORS && (nac == null || nid.nac == nac)) {
                if (!talked || overAt < 0) overAt = samples
                if (talked && nid.duid == TERMINATOR_LC && P25Voice.endLc(P25Frame.stripStatus(f))?.let(::released) == true) {
                    ended = true; endedBy = "terminator, channel released"
                }
            }
            v.encrypted -> {
                voiceHeard()
                // A grant that said clear takes a real cipher ID: weak clear calls were cut by two garbled LDU2s alike.
                if (P25Voice.confirmsEncryption(lastAlgid, v.algid!!) && (!grantClear || v.algid in P25Voice.CIPHERS)) {
                    ended = true; endedBy = "encrypted (ALGID 0x%02X)".format(v.algid)
                }
                else { garbled++; lastVoice = samples } // still a voice frame: the call goes on
                lastAlgid = v.algid
                // Released after the hold with nothing said: a cipher named now mutes it again until something says clear.
                if (!known && v.algid in P25Voice.CIPHERS) clear = false
            }
            v.lc?.let(P25Voice::lcEncrypted) == true -> { ended = true; endedBy = "encrypted (link control)"; held.clear() }
            else -> {
                voiceHeard()
                if (v.algid != null) lastAlgid = v.algid
                if (v.lc?.let(P25Voice::lcEncrypted) == false || v.algid == P25Voice.ALGID_CLEAR) { known = true; clear = true }
                frames++; lastVoice = samples
                for (c in v.voice) held += imbe.decode(c.bits, c.errors)
                // Nothing said either way for a while (damaged link control and sync): played as before, unless a
                // Reed-Solomon checked sync named a cipher once.
                if (held.size >= HOLD_FRAMES * v.voice.size && lastAlgid !in P25Voice.CIPHERS) clear = true
                if (clear) { held.forEach(onSpeech); held.clear() }
                v.lc?.let(::linkControl)
            }
        }
    }

    init {
        onPosition?.let { send -> demod.onPdu = { f, s -> P25Pdu.decode(f, s)?.takeIf { it.stage != P25Pdu.Stage.HEADER }?.let { p -> dataPackets++; p.positions.forEach(send) } } }
    }

    /**
     * LCO 0x00 group voice channel user (who talks), 0x02 group voice channel update (other calls). Standard ones only: the
     * implicit-MFID flag set, or vendor byte 0 (SDRTrunk's LinkControlWord); protected ones skipped. And L3Harris's
     * 0x32 to 0x35, a part of the talker's name each.
     */
    internal fun linkControl(lc: IntArray) {
        if (lc[0] in ALIAS_LCF && lc[1] == MFID_L3HARRIS) { aliasPart(lc); return }
        if (lc[0] and 0x80 != 0 || (lc[0] and 0x40 == 0 && lc[1] != 0)) return
        when (lc[0] and 0x3F) {
            0x00 -> run {
                // Reed-Solomon checked ([P25Voice.lc]): one read is enough.
                val id = lc[6] shl 16 or (lc[7] shl 8) or lc[8]
                if (id != 0) talks(id)
            }
            0x02 -> for ((ch, tg) in listOf((lc[1] shl 8 or lc[2]) to (lc[3] shl 8 or lc[4]), (lc[5] shl 8 or lc[6]) to (lc[7] shl 8 or lc[8])))
                if (tg != 0 && !updates.add(ch.toLong() shl 16 or tg.toLong())) onOtherCall?.invoke(ch, tg)
        }
    }

    /** Radio [id] talks. The name's parts don't say whose they are, and may start before its radio is named. */
    private fun talks(id: Int) {
        if (id != talker) alias = null
        if (partsOf != null && partsOf != id) parts.fill(null)
        talker = id
        partsOf = id.takeIf { parts[0] != null }
        name()
    }

    private fun aliasPart(lc: IntArray) {
        if (!clear) return
        val k = lc[0] - ALIAS_LCF.first
        if (k == 0) { parts.fill(null); partsOf = null } else if (parts[0] == null) return
        parts[k] = lc.drop(2).takeWhile { it != 0 }.joinToString("") { if (it in 0x20..0x7E) it.toChar().toString() else " " }
        name()
    }

    /** Shows the name from its first two parts on; one of two parts is sent twice to fill the four. */
    private fun name() {
        if (partsOf == null || parts[1] == null) return
        val got = parts.takeWhile { it != null }
        val text = got.filterIndexed { i, p -> i < 2 || p != got[i - 2] }.joinToString("").trim()
        // The radio repeats it: a name already known in full isn't cut short meanwhile.
        if (text.isNotEmpty() && alias?.startsWith(text) != true) alias = text
    }

    /** Call termination naming the network, not a radio: the channel is free, the next voice on it is another call's. */
    private fun released(lc: IntArray) = lc[0] == CALL_TERMINATION && (lc[6] shl 16 or (lc[7] shl 8) or lc[8]) in NETWORK

    /** A voice frame came: after a terminator it is another radio's turn, which has to say for itself that it is clear. */
    private fun voiceHeard() {
        if (talked && overAt >= 0) {
            clear = false; known = false; lastAlgid = null; held.clear(); imbe.newCall()
            parts.fill(null); partsOf = null; alias = null
        }
        talked = true; overAt = -1
    }

    private fun checkOver() {
        if (!ended && overAt >= 0 && samples - overAt > (if (talked) REPLY_S else START_S) * P25Demod.SAMPLE_RATE) {
            ended = true; endedBy = if (talked) "terminator" else "terminator, no voice"
        }
    }

    fun feed(buf: ByteArray, count: Int) {
        if (ended) return
        demod.feed(buf, count)
        samples += count
        checkOver()
    }

    /** One channel sample, as [P25Record] saves them: recorded calls played through on a computer. */
    internal fun feedChannel(r: Double, i: Double) {
        if (ended) return
        demod.feedChannel(r, i)
        samples += P25Demod.DECIM
        checkOver()
    }

    val quietS get() = (samples - lastVoice).toDouble() / P25Demod.SAMPLE_RATE

    companion object {
        private const val TERMINATOR_LC = 0xF
        /** The end of a call: a terminator, plain or with link control. */
        private val TERMINATORS = setOf(0x3, TERMINATOR_LC)
        /** Link control formats: call termination (standard), and L3Harris's talker name in four parts of 7 characters. */
        private const val CALL_TERMINATION = 0x4F
        private val ALIAS_LCF = 0x32..0x35
        private const val MFID_L3HARRIS = 0xA4
        /** Addresses that mean the network itself. */
        private val NETWORK = setOf(0, 0xFFFFFD, 0xFFFFFF)
        /** Another radio's voice this soon after a terminator is still followed (real calls: within 0.1 s, or not before a new grant). */
        private const val REPLY_S = 0.25
        /** Before any voice, terminators come every 45 ms until the radio talks: gone this long, nobody will. */
        private const val START_S = 1.0
        /** Voice frames held at most (180 ms each) while nothing says whether the call is clear. */
        internal const val HOLD_FRAMES = 4
    }
}
