package com.rfsentinel.app.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The main screen's status in the visual style: a warning chip while scanning when there is one, and the USB / ESP32
 * hardware. The hardware starts folded into one thin strip of chips (a coloured dot for its state and,
 * for the WiFi adapter and the RTL-SDR, its packets per second); tap the strip to unfold a card per
 * device with a line of its rate. ✕ hides the hardware until one of them changes state, and the warning until a new one.
 * The device counts are on the filter chips below.
 */
class StatusPanel(private val context: Context) {

    /** One line of hardware status ("USB WiFi (MT7612U) · live · …") with an optional per-second counter. */
    class Hardware(val status: String, val counter: (() -> Long)? = null, val unit: String = "/s", val onDismiss: (() -> Unit)? = null,
                   val phase: (() -> Phase?)? = null, val onTap: (() -> Unit)? = null, val button: String? = null) {
        /** It needs the user: its card shows even while the strip is folded, with [button] doing what [onTap] does. */
        val needsYou get() = button != null
    }

    /** What the hardware is doing now (the SDR's scan): its graph is coloured by it; [counts] false = no messages to rate. */
    class Phase(val label: String, val color: Int, val counts: Boolean = true)

    private val dp = context.resources.displayMetrics.density
    private val prefs = context.getSharedPreferences("rf_sentinel_prefs", Context.MODE_PRIVATE)
    private var folded: Boolean
        get() = prefs.getBoolean("status_hw_folded", true)
        set(v) { prefs.edit().putBoolean("status_hw_folded", v).apply() }
    /** The hardware states when ✕ was tapped; the strip comes back when they change. */
    private var hiddenAt: String?
        get() = prefs.getString("status_hw_hidden", null)
        set(v) { prefs.edit().putString("status_hw_hidden", v).apply() }

    val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
    private val note = TextView(context).apply { textSize = 12f }
    /** The GPS dot and accuracy while scanning ([GpsDot]). */
    private val gps = TextView(context).apply { textSize = 12f; visibility = View.GONE }
    private val noteHide = iconButton("✕", "Hide this warning")
    private val noteRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE }
    /** The warning hidden with its ✕; a different one shows again. */
    private var hiddenWarning: String? = null
    private var shownWarning: String? = null
    /** Called after the warning's ✕, e.g. to forget the restarted-scan note everywhere. */
    var onWarningHidden: (() -> Unit)? = null
    private val strip = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val chipScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false; isHorizontalFadingEdgeEnabled = true; setFadingEdgeLength((28 * dp).toInt())
    }
    private val chips = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val title = TextView(context).apply {
        text = "External hardware"; textSize = 12f; setTypeface(typeface, Typeface.BOLD); alpha = 0.8f
        setPadding((4 * dp).toInt(), 0, 0, 0)
    }
    private val foldButton = iconButton("▾", "Show the hardware details")
    private val hideButton = iconButton("✕", "Hide the hardware status until something changes")
    private val cards = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    /** Per hardware name: the counter's last reading and its rate over the last minute. */
    private class Rate(var last: Long = -1, var at: Long = 0, val history: ArrayDeque<Float> = ArrayDeque(),
                       val colors: ArrayDeque<Int> = ArrayDeque(), var phase: Phase? = null)
    private val rates = HashMap<String, Rate>()
    private var cardKey = ""
    private var last: List<Hardware> = emptyList()

    init {
        chipScroll.addView(chips)
        strip.addView(chipScroll, LinearLayout.LayoutParams(0, -2, 1f))
        strip.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        strip.addView(foldButton)
        strip.addView(hideButton)
        // The whole strip folds and unfolds; the chips scroll sideways when there are many.
        val toggle = View.OnClickListener { folded = !folded; showHardware(last) }
        strip.setOnClickListener(toggle)
        chips.setOnClickListener(toggle)
        title.setOnClickListener(toggle)
        foldButton.setOnClickListener(toggle)
        hideButton.setOnClickListener { hiddenAt = signature(last); showHardware(last) }
        noteRow.addView(note, LinearLayout.LayoutParams(0, -2, 1f))
        noteRow.addView(noteHide)
        noteHide.setOnClickListener {
            hiddenWarning = shownWarning; noteRow.visibility = View.GONE; onWarningHidden?.invoke()
        }
        root.addView(gps, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (4 * dp).toInt() })
        root.addView(noteRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (4 * dp).toInt() })
        root.addView(strip, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (4 * dp).toInt() })
        root.addView(cards, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (4 * dp).toInt() })
    }

    private fun iconButton(text: String, description: String) = TextView(context).apply {
        this.text = text
        contentDescription = description
        textSize = 14f
        gravity = Gravity.CENTER
        alpha = 0.8f
        minWidth = (36 * dp).toInt()
        minHeight = (32 * dp).toInt()
        isClickable = true
        isFocusable = true
    }

    /**
     * [running]: scanning; [warning]: a fake-cell or restarted-scan note; [hardware]: the non-blank hardware status lines;
     * [onWarningTap]: what tapping the warning does (e.g. open the Location setting), null when it does nothing.
     */
    fun update(running: Boolean, warning: String?, hardware: List<Hardware>, onWarningTap: (() -> Unit)? = null, gpsLine: CharSequence? = null) {
        cardsOnly = false
        gps.visibility = if (gpsLine == null) View.GONE else View.VISIBLE
        gps.text = gpsLine
        val grey = (ChipStyle.onSurface(context) and 0x00FFFFFF) or 0x99000000.toInt()
        // Idle needs no note here: the Start button says it.
        val shown = if (!running || warning == hiddenWarning) null else warning?.let { "⚠ $it" }
        shownWarning = warning
        noteRow.visibility = if (shown != null) View.VISIBLE else View.GONE
        if (onWarningTap != null) note.setOnClickListener { onWarningTap() }
        else { note.setOnClickListener(null); note.isClickable = false }
        if (shown != null) {
            VisualMode.text(note, shown)
            VisualMode.chip(note, if (running) 0xFFE0A33A.toInt() else grey)
        }
        showHardware(hardware)
    }

    /** The text status style: only the cards of hardware that needs the user; its text lines say the rest. */
    fun updateNeeds(hardware: List<Hardware>) {
        cardsOnly = true
        gps.visibility = View.GONE
        noteRow.visibility = View.GONE
        showHardware(hardware.filter { it.needsYou })
    }

    private var cardsOnly = false

    private fun showHardware(given: List<Hardware>) {
        // What needs you comes first.
        val list = given.sortedBy { !it.needsYou }
        last = list
        val now = System.currentTimeMillis()
        val sig = signature(list)
        hiddenAt?.let { if (it != sig && list.isNotEmpty()) hiddenAt = null }
        val hidden = list.isEmpty() || (hiddenAt == sig && !cardsOnly)
        strip.visibility = if (hidden || cardsOnly) View.GONE else View.VISIBLE
        val rateText = list.associate { h -> name(h.status) to sample(h, now) }
        val unfolded = !hidden && !folded
        cards.visibility = if (unfolded || (!hidden && list.any { it.needsYou })) View.VISIBLE else View.GONE
        chipScroll.visibility = if (unfolded) View.GONE else View.VISIBLE
        title.visibility = if (unfolded) View.VISIBLE else View.GONE
        VisualMode.text(foldButton, if (unfolded) "▴" else "▾")
        foldButton.contentDescription = if (unfolded) "Fold the hardware details" else "Show the hardware details"
        if (hidden) return

        val key = list.joinToString("|") { name(it.status) }
        if (key != cardKey) {
            cardKey = key
            cards.removeAllViews()
            chips.removeAllViews()
            list.forEach { _ ->
                cards.addView(card(), LinearLayout.LayoutParams(-1, -2).apply { topMargin = (4 * dp).toInt() })
                chips.addView(TextView(context).apply { textSize = 12f; setTypeface(typeface, Typeface.BOLD); maxLines = 1
                    setOnClickListener { folded = !folded; showHardware(last) } },
                    LinearLayout.LayoutParams(-2, -2).apply { marginEnd = (6 * dp).toInt() })
            }
            rates.keys.retainAll(list.map { name(it.status) }.toSet())
        }
        // One device: its card says what it is, so the buttons go on it and the title's line is saved.
        val solo = unfolded && list.size == 1 && !cardsOnly
        if (solo) strip.visibility = View.GONE
        val host = if (solo) cards.getChildAt(0) as LinearLayout else strip
        for (b in listOf(foldButton, hideButton)) if (b.parent !== host) {
            (b.parent as? android.view.ViewGroup)?.removeView(b)
            host.addView(b)
        }
        list.forEachIndexed { i, h ->
            val color = colorOf(h.status)
            val n = name(h.status)
            val chip = chips.getChildAt(i) as TextView
            // The dot's colour in words too.
            val state = rateText[n] ?: when (stateOf(h.status)) { State.WAIT -> "waiting"; State.ERROR -> "problem"; else -> null }
            VisualMode.text(chip, "● $n" + (state?.let { " · $it" } ?: ""))
            VisualMode.chip(chip, color)
            chip.setPadding((8 * dp).toInt(), (3 * dp).toInt(), (8 * dp).toInt(), (3 * dp).toInt())
            val card = cards.getChildAt(i) as LinearLayout
            card.visibility = if (unfolded || h.needsYou) View.VISIBLE else View.GONE
            if (unfolded || h.needsYou) bind(card, h, color, rateText[n])
        }
    }

    /** The names and states, to tell when something changed after ✕. */
    private fun signature(list: List<Hardware>) = list.joinToString("|") { name(it.status) + ":" + stateOf(it.status) }

    /** Takes a reading of [h]'s counter about once a second; the latest rate as text, or null without a counter. */
    private fun sample(h: Hardware, now: Long): String? {
        val counter = h.counter ?: return null
        val r = rates.getOrPut(name(h.status)) { Rate() }
        val n = counter()
        val phase = h.phase?.invoke()
        if (r.last >= 0 && now - r.at >= 900) {
            r.history.addLast((n - r.last).coerceAtLeast(0) * 1000f / (now - r.at))
            r.colors.addLast(phase?.color ?: 0)
            while (r.history.size > 60) r.history.removeFirst()
            while (r.colors.size > 60) r.colors.removeFirst()
        }
        if (r.last < 0 || now - r.at >= 900) { r.last = n; r.at = now }
        r.phase = phase
        if (phase != null && !phase.counts) return phase.label
        val rate = r.history.lastOrNull()?.let { "%.0f%s".format(it, h.unit) } ?: "–"
        return if (phase != null) "${phase.label} · ${rate.trim()}" else rate
    }

    private fun card() = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val p = (6 * dp).toInt(); setPadding((10 * dp).toInt(), p, (10 * dp).toInt(), p)
        addView(View(context), LinearLayout.LayoutParams((10 * dp).toInt(), (10 * dp).toInt()).apply { marginEnd = (8 * dp).toInt() })
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply { textSize = 13f; setTypeface(typeface, Typeface.BOLD); maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END })
            addView(TextView(context).apply { textSize = 12f; alpha = 0.8f; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
            // Under the words, so a long label or big text never squeezes them.
            addView(TextView(context).apply {
                textSize = 14f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER_VERTICAL
                minHeight = (48 * dp).toInt(); minWidth = (48 * dp).toInt(); visibility = View.GONE
                setTextColor(ChipStyle.accent(context).first)
                accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                        super.onInitializeAccessibilityNodeInfo(host, info); info.className = "android.widget.Button"
                    }
                }
            }, LinearLayout.LayoutParams(-2, -2))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            addView(SparklineView(context), LinearLayout.LayoutParams((64 * dp).toInt(), (22 * dp).toInt()))
            addView(TextView(context).apply { textSize = 10f; alpha = 0.75f; gravity = Gravity.END })
        }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = (8 * dp).toInt() })
        // A notice that needs nothing done (an adapter without Bluetooth): its ✕ hides it for good.
        addView(iconButton("✕", "Don't show this again").apply { visibility = View.GONE })
    }

    private fun bind(card: LinearLayout, h: Hardware, color: Int, rate: String?) {
        if (card.getTag(com.rfsentinel.app.R.id.visual_chip_color) != color) {
            card.setTag(com.rfsentinel.app.R.id.visual_chip_color, color)
            card.background = VisualMode.card(context, color, 0x16, 0x66, 12f)
            card.getChildAt(0).background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
        }
        val texts = card.getChildAt(1) as LinearLayout
        VisualMode.text(texts.getChildAt(0) as TextView, name(h.status))
        (texts.getChildAt(1) as TextView).apply {
            // A problem is read to the end: it says what to do.
            maxLines = if (h.needsYou) 6 else 2
            VisualMode.text(this, detail(if (h.needsYou) HardwareHelp.words(h.status) else h.status))
        }
        (texts.getChildAt(2) as TextView).apply {
            visibility = if (h.needsYou) View.VISIBLE else View.GONE
            VisualMode.text(this, h.button.orEmpty())
            setOnClickListener(h.onTap?.let { t -> View.OnClickListener { t() } })
        }
        (card.getChildAt(3) as TextView).apply {
            visibility = if (h.onDismiss != null) View.VISIBLE else View.GONE
            setOnClickListener { h.onDismiss?.invoke(); showHardware(last.filter { it !== h }) }
        }
        card.setOnClickListener(h.onTap?.let { t -> View.OnClickListener { t() } })
        card.isClickable = h.onTap != null
        val side = card.getChildAt(2) as LinearLayout
        side.visibility = if (rate != null) View.VISIBLE else View.GONE
        if (rate == null) return
        val r = rates[name(h.status)]
        (side.getChildAt(0) as SparklineView).set(r?.history?.toFloatArray() ?: FloatArray(0), color, 5f,
            r?.colors?.takeIf { h.phase != null }?.map { if (it == 0) color else it }?.toIntArray())
        val rateView = side.getChildAt(1) as TextView
        VisualMode.text(rateView, rate)
        r?.phase?.let { rateView.setTextColor(it.color) }
    }

    private fun colorOf(s: String) = when (stateOf(s)) {
        State.ERROR -> 0xFFD0503C.toInt()
        State.WAIT -> 0xFFE0A33A.toInt()
        State.LIVE -> 0xFF2E9E5B.toInt()
        State.INFO -> 0xFF8A8F98.toInt()
    }

    /** A card for [status] alone, no rate (another Sentinel's hardware on the Sentinel Link screen). */
    fun cardFor(status: String): View = card().also { bind(it, Hardware(status), colorOf(status), null) }

    enum class State { LIVE, WAIT, ERROR, INFO }

    companion object {
        fun stateOf(s: String): State {
            val l = s.lowercase()
            return when {
                // Not working, but nothing to fix: grey, not the green of a running adapter.
                "has no bluetooth" in l -> State.INFO
                listOf("error", "couldn't", "isn't supported", "didn't lock", "failed", "isn't the", "is off", "disconnected", "unplugged",
                    "not paired with", "address unreadable", "isn't a ")
                    .any { it in l } -> State.ERROR
                listOf("starting", "allow", "found", "needs", "learning", "connecting", "reconnecting", "setting up", "looking up", "tap ",
                    "waiting", "listening on", "looking again", "trying again", "pairing", "reading", "restarting", "adding", "can't connect", "retrying").any { it in l } -> State.WAIT
                else -> State.LIVE
            }
        }

        /** "USB WiFi (MT7612U)" from "USB WiFi (MT7612U) · live · …", "OUI-SPY" from "OUI-SPY: connecting…". */
        fun name(s: String): String {
            val cut = listOf(" · ", ": ", " - ").mapNotNull { sep -> s.indexOf(sep).takeIf { it > 0 } }.minOrNull() ?: return s
            return s.substring(0, cut)
        }

        private fun detail(s: String): String {
            val n = name(s)
            return s.removePrefix(n).trimStart(' ', '·', ':', '-').replaceFirstChar { it.uppercase() }
        }
    }
}
