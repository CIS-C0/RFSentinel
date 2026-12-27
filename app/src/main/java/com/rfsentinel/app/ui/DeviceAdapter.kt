package com.rfsentinel.app.ui

import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.rfsentinel.app.databinding.ItemDeviceBinding

/** One row of the live "all nearby devices" list, fully pre-formatted. */
data class DeviceRow(
    val mac: String,
    val title: String,
    val subtitle: String,
    val meta: String,
    /** e.g. "BODY CAM · strong 90%", or "WHITELISTED"; null for ordinary devices. */
    val tag: String?,
    val tagColor: Int,
    /** Row tint colour for flagged devices, else null. */
    val highlight: Int?,
    /** Pulse the tint (flagged, above the alert threshold, still in range). */
    val flashing: Boolean,
    val bold: Boolean,
    /** Heard by an ESP32 board (blue badge) and/or the phone's own radios (green badge). */
    val heardByEsp: Boolean = false,
    val heardByUsb: Boolean = false,
    /** Heard by a USB Bluetooth adapter. */
    val heardByUsbBt: Boolean = false,
    val heardByPhone: Boolean = false,
    /** The linked Sentinel that heard it (Sentinel Link), or null. */
    val heardByPeer: String? = null,
    /** For the visual style: the signal for the bars (null = none). [confidence]: the match's (null = not a match: a quiet row). */
    val rssi: Int? = null,
    val confidence: Int? = null,
    /** Added to [rssi] for the bars only: cell signals run about 10 dB lower than WiFi and Bluetooth. */
    val barBoost: Int = 0,
    /** A group's header ("Trackers · 3", Group by in the ⋮ menu): [title] only, not a device. */
    val header: Boolean = false,
    /** A flagged device: its row has the mute button ([com.rfsentinel.app.data.AlertMutes]). */
    val canMute: Boolean = false,
    val muted: Boolean = false,
    /** More boxes after the heard-by ones, label and colour ("NEAR 38 dB" on a talkgroup row). */
    val badges: List<Pair<String, Int>> = emptyList(),
    /** Would pulse, but you've seen it (touched the list): a steady tint, stronger than other flagged rows. */
    val settled: Boolean = false,
    /** A row standing for several alike ones ([Lookalikes]): true folded, false open. Null: an ordinary row. */
    val folded: Boolean? = null,
    /** One of the alike rows under an open fold: set in, so where the group ends shows. */
    val inFold: Boolean = false,
    /** Out of range, still listed for a moment: its signal is the last one heard, drawn grey. */
    val stale: Boolean = false,
    /** Visual style: what it is, at the start of the row ([DeviceRows.icon]); 0: none. */
    val icon: Int = 0,
    /** Seconds since it was heard; also in [meta], from where the visual style moves it under the signal. Null: not a live device. */
    val ageSec: Long? = null,
    /** Fades the picture and the bars as it goes quiet ([DeviceRows.freshness]). */
    val fresh: Float = 1f,
    /** A radar detector's signal: shown as on its own screen, in place of [title] and the confidence line. */
    val radar: com.rfsentinel.app.esp.RadarAlert? = null
) {
    companion object {
        /** Keyed by the group ([key]), not its label: the count changing must not swap the row (it flickered). */
        fun header(key: String, label: String) = DeviceRow("header:$key", label, "", "", null, 0, null, false, true, header = true)
    }
}

private const val ESP_BADGE = 0xFF1E88E5.toInt()
private const val PHONE_BADGE = 0xFF2E7D32.toInt()
private const val USB_BADGE = 0xFF6A1B9A.toInt()
internal const val PEER_BADGE = 0xFF00838F.toInt()
internal const val NEAR_BADGE = 0xFFD0503C.toInt()

/**
 * A small rounded label inside a line of text. One piece: it never breaks over two lines, as a background colour on the
 * text did, and a label wider than [maxWidth] ends in "…".
 */
internal class BadgeSpan(private val fill: Int, private val ink: Int, private val dp: Float, private val maxWidth: Float) :
    android.text.style.ReplacementSpan() {
    private val own = android.text.TextPaint()
    private val box = android.graphics.RectF()

    // A plain copy: with this span still on it, measuring it would come back here for ever.
    private fun label(text: CharSequence, start: Int, end: Int, paint: android.graphics.Paint): CharSequence {
        own.set(paint)
        own.textSize = paint.textSize * 0.88f
        own.typeface = Typeface.DEFAULT_BOLD
        return android.text.TextUtils.ellipsize(text.substring(start, end), own, maxWidth - 2 * PAD * dp, android.text.TextUtils.TruncateAt.END)
    }

    override fun getSize(paint: android.graphics.Paint, text: CharSequence, start: Int, end: Int, fm: android.graphics.Paint.FontMetricsInt?): Int {
        if (fm != null) paint.getFontMetricsInt(fm)
        val l = label(text, start, end, paint)
        return kotlin.math.ceil(own.measureText(l, 0, l.length) + 2 * PAD * dp).toInt()
    }

    override fun draw(canvas: android.graphics.Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: android.graphics.Paint) {
        val l = label(text, start, end, paint)
        box.set(x, y + paint.ascent(), x + own.measureText(l, 0, l.length) + 2 * PAD * dp, y + paint.descent())
        own.color = fill
        canvas.drawRoundRect(box, 4 * dp, 4 * dp, own)
        own.color = ink
        canvas.drawText(l, 0, l.length, x + PAD * dp, y.toFloat(), own)
    }

    private companion object { const val PAD = 5f }
}

class DeviceAdapter(
    private val onClick: (DeviceRow) -> Unit,
    private val onLongPress: (DeviceRow) -> Unit,
    /** The mute button on a flagged row; [forever] on a long press. Null: no mute buttons. */
    private val onMute: ((row: DeviceRow, forever: Boolean) -> Unit)? = null
) : ListAdapter<DeviceRow, RecyclerView.ViewHolder>(Diff) {

    /** Visual style: signal bars and a confidence bar on each row (Settings > Appearance, or the list's own choice). */
    @android.annotation.SuppressLint("NotifyDataSetChanged")
    var visual = false
        set(v) { if (field != v) { field = v; notifyDataSetChanged() } }

    /** Label what the phone itself heard "INTERNAL": says something only once other hardware or a linked phone hears too. */
    @android.annotation.SuppressLint("NotifyDataSetChanged")
    var phoneLabel = true
        set(v) { if (field != v) { field = v; notifyDataSetChanged() } }

    /** Settings › Appearance › List size, for every row. */
    @android.annotation.SuppressLint("NotifyDataSetChanged")
    var size = com.rfsentinel.app.util.Prefs.ListSize.REGULAR
        set(v) { if (field != v) { field = v; notifyDataSetChanged() } }

    object Diff : DiffUtil.ItemCallback<DeviceRow>() {
        override fun areItemsTheSame(a: DeviceRow, b: DeviceRow) = a.mac == b.mac
        override fun areContentsTheSame(a: DeviceRow, b: DeviceRow) = a == b
    }

    inner class VH(val binding: ItemDeviceBinding) : RecyclerView.ViewHolder(binding.root) {
        private var animator: ValueAnimator? = null
        private var animColor = 0
        /** Three weights, one per line: what it is, what matters now, its address. */
        val titleColor = ChipStyle.onSurface(binding.root.context)
        val factsColor = VisualMode.tint(titleColor, 0xD0)
        val sourceColors: android.content.res.ColorStateList = binding.sourceText.textColors
        private var shownIcon: Triple<Int, Int, Boolean>? = null

        /** The round picture at the start: full colour on a match, a tint on the others. */
        fun setIcon(icon: Int, color: Int, ink: Int, match: Boolean) {
            val now = Triple(icon, color, match)
            if (shownIcon == now) return // called for every row, every second
            shownIcon = now
            binding.kindIcon.setImageResource(icon)
            binding.kindIcon.imageTintList = android.content.res.ColorStateList.valueOf(if (match) ThemeManager.onSolid(binding.root.context) else ink)
            binding.kindIcon.backgroundTintList = android.content.res.ColorStateList.valueOf(if (match) ThemeManager.solid(binding.root.context, color) else VisualMode.tint(ink, 0x22))
        }

        /** The size this row's views are set up for: changing it re-lays the row out, so only when it changes. */
        var shownSize: com.rfsentinel.app.util.Prefs.ListSize? = null

        fun applySize(s: com.rfsentinel.app.util.Prefs.ListSize) {
            if (shownSize == s) return
            shownSize = s
            val small = s != com.rfsentinel.app.util.Prefs.ListSize.REGULAR
            val dense = s == com.rfsentinel.app.util.Prefs.ListSize.DENSE
            val res = binding.root.resources
            val dp = res.displayMetrics.density
            val pad = ((if (dense) 3 else if (small) 5 else 8) * dp).toInt()
            binding.rowBox.setPaddingRelative(binding.rowBox.paddingStart, pad, binding.rowBox.paddingEnd, pad)
            // A row stays a comfortable touch target at any size.
            binding.rowBox.minimumHeight = (48 * dp).toInt()
            fun TextView.size(regular: Int, smallSp: Float) {
                if (small) setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, smallSp)
                else setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, res.getDimension(regular))
                includeFontPadding = !small
            }
            binding.titleText.size(com.rfsentinel.app.R.dimen.text_subtitle, 14f)
            binding.factsText.size(com.rfsentinel.app.R.dimen.text_body, 13f)
            binding.sourceText.size(com.rfsentinel.app.R.dimen.text_caption, 12f)
            (binding.tagLine.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin = ((if (small) 3 else 4) * dp).toInt()
            binding.kindIcon.layoutParams = binding.kindIcon.layoutParams.apply { width = ((if (small) 24 else 32) * dp).toInt(); height = width }
            ((if (small) 5 else 7) * dp).toInt().let { binding.kindIcon.setPadding(it, it, it, it) }
            binding.signalBars.layoutParams = binding.signalBars.layoutParams.apply {
                width = ((if (small) 22 else 28) * dp).toInt(); height = ((if (small) 17 else 22) * dp).toInt()
            }
            binding.rowBox.requestLayout()
        }

        init {
            binding.root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) {
                    currentList.getOrNull(bindingAdapterPosition)?.let { setHighlight(it.highlight, it.flashing, it.settled) }
                }
                override fun onViewDetachedFromWindow(view: View) = stopFlash()
            })
        }

        /**
         * Pulses the row background while flashing. A running pulse of the same
         * colour is left alone on rebind (rows rebind every second as RSSI and
         * age change) so it doesn't visibly restart.
         */
        fun setHighlight(color: Int?, flashing: Boolean, settled: Boolean = false) {
            if (color == null) {
                stopFlash()
                binding.root.setBackgroundColor(Color.TRANSPARENT)
                return
            }
            val low = (color and 0x00FFFFFF) or 0x26000000
            val high = (color and 0x00FFFFFF) or 0xE6000000.toInt()
            // Android's "Remove animations" setting: a steady tint instead of a pulse.
            val steadyUrgent = settled || (flashing && !animationsOn())
            if (flashing && !steadyUrgent && binding.root.isAttachedToWindow) {
                if (animator?.isRunning == true && animColor == color) return
                stopFlash()
                animColor = color
                // The animator only ticks frames; the shade comes from the frame clock, so every row is on one beat
                // however late its first frame came (a seek before it was lost on a busy frame: aircraft rows lagged).
                animator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 2 * FLASH_MS
                    repeatCount = ValueAnimator.INFINITE
                    // 20 shades a second look the same as one per frame, and the screen is redrawn only when it changes.
                    addUpdateListener {
                        val now = android.view.animation.AnimationUtils.currentAnimationTimeMillis()
                        binding.root.setBackgroundColor(flashColor(low, high, now - now % FLASH_STEP_MS))
                    }
                    start()
                }
            } else {
                stopFlash()
                binding.root.setBackgroundColor(if (steadyUrgent) (color and 0x00FFFFFF) or 0x4D000000 else low)
            }
        }

        fun stopFlash() {
            animator?.cancel()
            animator = null
        }
    }

    /** A group's header: bold, in the accent colour, like the settings' section headers. */
    class HeaderVH(val text: TextView) : RecyclerView.ViewHolder(text)

    override fun getItemViewType(position: Int) = if (getItem(position).header) HEADER else DEVICE

    private lateinit var context: android.content.Context

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        context = parent.context
        // A label leaves room for the signal beside it, on a 320 dp screen too.
        maxBadge = (context.resources.configuration.screenWidthDp - 120).coerceIn(120, 240) * context.resources.displayMetrics.density
        return if (viewType == HEADER) HeaderVH(groupHeader(parent))
        else VH(ItemDeviceBinding.inflate(LayoutInflater.from(parent.context), parent, false))
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val row = getItem(position)
        if (holder is HeaderVH) { holder.text.text = row.title; return }
        holder as VH
        val b = holder.binding
        // Every row the same size, alerts included: they stand out by their colour and flash.
        val rowSize = size
        val small = rowSize != com.rfsentinel.app.util.Prefs.ListSize.REGULAR
        val dense = rowSize == com.rfsentinel.app.util.Prefs.ListSize.DENSE
        holder.applySize(rowSize)
        val match = row.confidence != null
        val icon = visual && row.icon != 0
        // The picture is the label: "BLUETOOTH" on every row left no room for the rest.
        val iconSaysIt = icon && (row.tag == "BLUETOOTH" || row.tag == "WIFI")
        b.kindIcon.visibility = if (icon) View.VISIBLE else View.GONE
        if (icon) {
            holder.setIcon(row.icon, row.tagColor, ink(row.tagColor), match)
            b.kindIcon.alpha = row.fresh
            b.kindIcon.contentDescription = row.tag.takeIf { iconSaysIt }
        }
        // A match's tag is loud, on its own line (smaller rows: before the title). Any other tag is a quiet label in the facts.
        if (match && row.tag != null && !small) {
            b.tagText.visibility = View.VISIBLE
            b.tagText.text = row.tag
            b.tagText.background.mutate().setTint(row.tagColor)
        } else {
            b.tagText.visibility = View.GONE
        }
        b.titleText.text = if (match && row.tag != null && small)
            android.text.SpannableStringBuilder().also { badge(it, row.tag, row.tagColor, solid = true); it.append(row.title) }
        else (when (row.folded) { true -> "▸  "; false -> "▾  "; null -> "" }) + row.title
        b.titleText.visibility = if (row.radar == null) View.VISIBLE else View.GONE
        b.radarDisplay.visibility = if (row.radar != null) View.VISIBLE else View.GONE
        if (row.radar != null) { b.radarDisplay.set(row.radar, small); b.radarDisplay.contentDescription = row.title }
        androidx.core.view.ViewCompat.setStateDescription(b.root, when (row.folded) { true -> "collapsed"; false -> "expanded"; null -> null })
        // From the default face, not the current one: a reused row that was bold stayed bold.
        b.titleText.setTypeface(null, if (row.bold) Typeface.BOLD else Typeface.NORMAL)

        // The number is under the bars: the line keeps the word ("Near"), not both.
        val numberShown = visual && row.rssi != null && !dense
        // So is the time, always in the same place.
        val ageShown = numberShown && row.ageSec != null
        b.ageText.visibility = if (ageShown) View.VISIBLE else View.GONE
        if (ageShown) {
            b.ageText.text = DeviceRows.agoShort(row.ageSec!!)
            b.ageText.contentDescription = "Heard " + DeviceRows.ago(row.ageSec)
        }
        val meta = if (numberShown) row.meta.replace(com.rfsentinel.app.util.ProximityUtil.signal(row.rssi!!), com.rfsentinel.app.util.ProximityUtil.band(row.rssi))
            .let { if (ageShown) it.replaceFirst(" · " + DeviceRows.ago(row.ageSec!!), "") else it }
            else row.meta
        // Only an address is monospaced: names and distances read as normal text.
        val address = row.subtitle.startsWith(row.mac)
        val subtitle: CharSequence = if (address) android.text.SpannableString(row.subtitle).apply {
            setSpan(android.text.style.TypefaceSpan("monospace"), 0, row.mac.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        } else row.subtitle
        // How close and how long ago comes before an address; a report's or an aircraft's own first line says where it is.
        val closenessFirst = address || row.folded != null
        val facts = android.text.SpannableStringBuilder()
        if (!match && row.tag != null && !iconSaysIt) badge(facts, row.tag, row.tagColor, solid = false)
        if (match && small && row.radar != null && row.tag != null) badge(facts, row.tag, row.tagColor, solid = true) // no title to hold it
        if (match) row.badges.forEach { (label, color) -> badge(facts, label, color, solid = true) }
        val source = android.text.SpannableStringBuilder()
        heardBy(row).forEach { (label, color) -> badge(source, label, color, solid = row.highlight != null) }
        if (!match) row.badges.forEach { (label, color) -> badge(source, label, color, solid = false) }
        val first = if (closenessFirst) meta else subtitle
        val second = if (closenessFirst) subtitle else meta
        if (dense) {
            // One line, the labels first: the end is what gets cut.
            facts.append(source).append(listOf(first, second).filter { it.isNotBlank() }.let { l -> android.text.TextUtils.concat(*l.flatMap { listOf("  ·  ", it) }.drop(1).toTypedArray()) })
            source.clear()
        } else { facts.append(first); source.append(second) }
        b.factsText.text = facts
        b.sourceText.text = source
        b.factsText.visibility = if (facts.isEmpty()) View.GONE else View.VISIBLE
        b.sourceText.visibility = if (source.isEmpty()) View.GONE else View.VISIBLE
        // Fixed line counts, so "2s ago" becoming "12s ago" can't change a quiet row's height.
        val largeText = b.root.resources.configuration.fontScale > 1.3f
        b.titleText.lines(if (small) 1 else 2)
        b.factsText.lines(if (!dense && (match || largeText)) 2 else 1)
        b.sourceText.lines(if (small) 1 else 2)
        // Everything at full strength on an alert's colour: grey is hard to read there.
        val onAlert = row.highlight != null
        b.titleText.setTextColor(if (row.stale && !onAlert) holder.factsColor else holder.titleColor)
        b.factsText.setTextColor(if (onAlert) holder.titleColor else holder.factsColor)
        for (v in listOf(b.sourceText, b.signalText, b.ageText)) if (onAlert) v.setTextColor(holder.titleColor) else v.setTextColor(holder.sourceColors)
        val inset = ((if (row.inFold) 28 else 12) * b.root.resources.displayMetrics.density).toInt()
        if (b.rowBox.paddingStart != inset) b.rowBox.setPaddingRelative(inset, b.rowBox.paddingTop, b.rowBox.paddingEnd, b.rowBox.paddingBottom)
        val conf = row.confidence
        // Dense: the tag already says the confidence, and the bars the signal without the number.
        val line = conf?.div(100f)?.takeIf { it > 0f && visual && !dense && row.radar == null }
        b.confidenceBar.visibility = if (line != null) View.VISIBLE else View.GONE
        if (line != null) b.confidenceBar.set(line, row.tagColor)
        b.signalBox.visibility = if (visual && row.rssi != null) View.VISIBLE else View.GONE
        b.signalText.visibility = if (dense) View.GONE else View.VISIBLE
        if (visual && row.rssi != null) {
            b.signalBars.set(row.rssi + row.barBoost, VisualMode.tint(holder.titleColor, 0x80).takeIf { row.stale })
            b.signalBars.alpha = row.fresh
            b.signalText.text = "${row.rssi}"
        }
        b.tagLine.visibility = if (b.tagText.visibility == View.VISIBLE || b.confidenceBar.visibility == View.VISIBLE) View.VISIBLE else View.GONE
        val mute = onMute?.takeIf { row.canMute }
        b.muteButton.visibility = if (mute != null) View.VISIBLE else View.GONE
        if (mute != null) {
            // Shows how it is now, like the speaker at the top. Muted: crossed out, in the highlight colour; tap again to unmute.
            b.muteButton.setImageResource(if (row.muted) com.rfsentinel.app.R.drawable.ic_car_volume_off else com.rfsentinel.app.R.drawable.ic_car_volume)
            b.muteButton.imageTintList = android.content.res.ColorStateList.valueOf(
                if (row.muted) ChipStyle.accent(b.root.context).first else ChipStyle.onSurface(b.root.context))
            b.muteButton.alpha = if (row.muted) 1f else 0.6f
            b.muteButton.contentDescription = if (row.muted) "Unmute ${row.title}"
                else "Mute ${row.title} for 30 minutes. Long-press to mute until turned back on."
            b.muteButton.setOnClickListener { mute(row, false) }
            b.muteButton.setOnLongClickListener { mute(row, true); true }
        }
        holder.setHighlight(row.highlight, row.flashing, row.settled)
        holder.itemView.setOnClickListener { onClick(row) }
        holder.itemView.setOnLongClickListener { onLongPress(row); true }
    }

    private var maxBadge = 0f
    /** Quiet labels' text colours by their colour: read for every row, every second. */
    private val inks = HashMap<Int, Int>()

    private fun ink(color: Int) = inks.getOrPut(color) { DeviceRows.legible(context, color) }

    /** Adds a label to a line. [solid]: white on its colour, kept for matches; else tinted, in a shade readable on this theme. */
    private fun badge(to: android.text.SpannableStringBuilder, label: String, color: Int, solid: Boolean) {
        val start = to.length
        to.append(label)
        val ink = ink(color)
        to.setSpan(BadgeSpan(if (solid) ThemeManager.solid(context, color) else VisualMode.tint(ink, 0x22),
            if (solid) ThemeManager.onSolid(context) else ink,
            context.resources.displayMetrics.density, maxBadge), start, to.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        to.append("  ")
    }

    /** setMaxLines lays the text out again even when nothing changed. */
    private fun TextView.lines(n: Int) { if (maxLines != n) maxLines = n }

    /** Which radios heard it: "ESP32", "INTERNAL", "VIA <Sentinel>". */
    private fun heardBy(row: DeviceRow): List<Pair<String, Int>> = listOfNotNull(
        ("ESP32" to ESP_BADGE).takeIf { row.heardByEsp },
        ("USB WIFI" to USB_BADGE).takeIf { row.heardByUsb },
        ("USB BT" to USB_BADGE).takeIf { row.heardByUsbBt },
        ("INTERNAL" to PHONE_BADGE).takeIf { row.heardByPhone && (phoneLabel || row.heardByEsp || row.heardByUsb || row.heardByUsbBt || row.heardByPeer != null) },
        row.heardByPeer?.let { "VIA " + it.uppercase() to PEER_BADGE })

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        (holder as? VH)?.stopFlash()
        super.onViewRecycled(holder)
    }

    companion object {
        private const val DEVICE = 0
        private const val HEADER = 1
        /** Half a flash: [low] to high, then back. */
        internal const val FLASH_MS = 450L
        private const val FLASH_STEP_MS = 50L

        private fun animationsOn() = android.os.Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled()
        private val flashCurve = android.view.animation.AccelerateDecelerateInterpolator()

        /** A flashing row's shade at [timeMs]: the same for every row at the same moment. */
        internal fun flashColor(low: Int, high: Int, timeMs: Long): Int {
            val t = (timeMs % (2 * FLASH_MS)).toFloat()
            val f = if (t < FLASH_MS) t / FLASH_MS else (2 * FLASH_MS - t) / FLASH_MS
            return android.animation.ArgbEvaluator().evaluate(flashCurve.getInterpolation(f), low, high) as Int
        }

        /** The header row of a group, shared with the snapshot list so both look the same. */
        fun groupHeader(parent: ViewGroup): TextView = TextView(parent.context).apply {
            val dp = resources.displayMetrics.density
            layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setPaddingRelative((12 * dp).toInt(), (4 * dp).toInt(), (12 * dp).toInt(), (1 * dp).toInt())
            includeFontPadding = false
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            val tv = android.util.TypedValue()
            if (context.theme.resolveAttribute(com.google.android.material.R.attr.colorSecondary, tv, true)) setTextColor(tv.data)
            isClickable = false
            androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
        }
    }
}
