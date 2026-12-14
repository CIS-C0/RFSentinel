package com.rfsentinel.app.sdr

/**
 * What a page probably is, read from its text alone (Pager messages): "Ambulance call-out", "Callback number"...
 * A guess shown next to the page, never an alert by itself. Words in English, Dutch, German and French. Pure: unit-tested.
 */
object PagerMeaning {

    data class Meaning(val label: String, val why: String)

    private class Rule(val meaning: Meaning, words: String) {
        val regex = Regex("""(?<![\p{L}\d])(?:$words)(?![\p{L}\d])""", RegexOption.IGNORE_CASE)
    }

    // First match wins: call-outs before hospital words, since a dispatch often says "PT" too.
    private val rules = listOf(
        Rule(Meaning("Test page", "The word TEST: a network or a group checking its pagers work."), "test|testpage|proefalarm|probealarm|essai"),
        Rule(Meaning("Ambulance call-out",
            "Medical words or an ambulance priority (A1, A2): an ambulance or first-responder dispatch."),
            "ambulance|medic|ems|als|bls|cardiac|chest pains?|unconscious|unresponsive|breathing|overdose|seizure|stroke|" +
                "a1|a2|rettungsdienst|notarzt|rtw|nef|samu|smur|malaise|reanimatie|reanimation|ambu"),
        Rule(Meaning("Fire or rescue call-out",
            "Fire, alarm, rescue or crash words, or a fire priority (P 1): a fire brigade or rescue dispatch."),
            "fire|smoke|alarm|structure|brush|hazmat|gas leak|rescue|extrication|mva|mvc|rtc|accident|brand|feuer|incendie|feu|" +
                "ongeval|verkehrsunfall|hulpverlening|technische hilfe|sapeurs?|p ?1|p ?2|prio ?1|prio ?2"),
        Rule(Meaning("Hospital staff page",
            "Words like code blue, ward, room or extension: a hospital calling a doctor, nurse or team."),
            "code blue|code red|rapid response|crash team|trauma team|ward|bed \\d+|rm \\d+|room \\d+|ext \\d+|extension|bleep|icu|theatre|pt|patient|stat|please call|pls call"),
        Rule(Meaning("Weather or public warning", "Storm, flood or warning words: an alert service."),
            "weather|tornado|flood|storm|severe|nws|unwetter|onweer|orage|vigilance"),
        Rule(Meaning("Dispatch message", "Incident, unit or respond: a call-out for a team, kind not named."),
            "incident|inc|cad|unit|units|respond|responding|dispatch|call type|xst|x-st|einsatz|melding|intervention"),
        Rule(Meaning("Radio code", "A 10-code such as 10-50: radio shorthand, often police or security."), "10-\\d{1,2}"),
    )

    private val CALLBACK = Regex("""^\+?[\d -]{7,16}$""")
    private val URGENT_TAIL = Regex("""[- ]?911$""")

    fun of(page: PagerLog.Page): Meaning? {
        val text = page.text.trim()
        if (page.kind == PagerLog.Kind.TONE || text.isEmpty()) return TONE
        if (page.kind == PagerLog.Kind.NUMERIC) return numeric(text)
        if (unreadable(text)) return UNREADABLE
        return rules.firstOrNull { it.regex.containsMatchIn(text) }?.meaning
    }

    private fun numeric(text: String): Meaning {
        if ('U' in text) return Meaning("Urgent numeric page", "The U sign: the sender marked it urgent.")
        val digits = text.filter(Char::isDigit)
        if (digits == text && clock(digits)) return CLOCK
        if (CALLBACK.matches(text) && digits.length in 7..15) {
            return if (URGENT_TAIL.containsMatchIn(text) && digits.length >= 10) Meaning("Urgent callback",
                "A phone number ending in 911: by pager habit, call back right away.")
            else Meaning("Callback number", "A phone number: someone asks to be called back on it.")
        }
        return Meaning("Numeric code", "Digits only: a code agreed within the group (a unit, a room, a priority).")
    }

    /** A date and time in digits (YYMMDDHHMM, YYYYMMDDHHMM, with or without seconds): networks send it to set pagers' clocks. */
    internal fun clock(d: String): Boolean {
        fun ok(s: String, yearLen: Int): Boolean {
            if (s.length < yearLen + 8) return false
            val p = s.drop(yearLen)
            val (mo, day, h, mi) = List(4) { p.substring(it * 2, it * 2 + 2).toInt() }
            val sec = p.drop(8).takeIf { it.length == 2 }?.toInt()
            return (yearLen == 2 || s.startsWith("20")) && mo in 1..12 && day in 1..31 && h < 24 && mi < 60 &&
                (p.length == 8 || sec != null && sec < 60)
        }
        return when (d.length) {
            10 -> ok(d, 2)
            12 -> ok(d, 4) || ok(d, 2)
            14 -> ok(d, 4)
            else -> false
        }
    }

    /** Mostly characters no one types: data, a garbled page or an encrypted one. */
    internal fun unreadable(text: String): Boolean {
        val plain = text.count { it.isLetterOrDigit() || it == ' ' || it in ".,:;-/#()'&@+*=?!\"%<>_\n" }
        return plain < text.length * 0.85
    }

    private val TONE = Meaning("Tone alert",
        "The pager only beeps, with no text: often a volunteer fire or ambulance call-out, or someone told to phone in.")
    private val CLOCK = Meaning("Clock sync", "A date and time: the network setting its pagers' clocks. Nothing to act on.")
    private val UNREADABLE = Meaning("Unreadable", "Mostly symbols: data for a machine, a garbled page or an encrypted one.")
}
