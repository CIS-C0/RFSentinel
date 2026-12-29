package com.rfsentinel.app.ui

import android.app.Activity
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.R as MaterialR
import com.rfsentinel.app.sdr.Uniden
import com.rfsentinel.app.settings.SettingsActivity

/** A connected Uniden scanner's screen, live, with the few keys used while listening. */
object ScannerDialog {

    fun show(activity: Activity) {
        val dp = activity.resources.displayMetrics.density
        val side = (24 * dp).toInt()
        val name = TextView(activity).apply { setTextAppearance(MaterialR.style.TextAppearance_Material3_TitleLarge) }
        val rest = TextView(activity).apply { setTextAppearance(MaterialR.style.TextAppearance_Material3_BodyMedium) }
        val buttons = Uniden.Button.entries.associateWith { b ->
            MaterialButton(activity, null, MaterialR.attr.materialButtonOutlinedStyle).apply {
                text = b.label
                setOnClickListener { if (!Uniden.press(b)) rest.text = "The scanner isn't taking keys now." }
            }
        }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(side, side / 3, side, 0)
            addView(name); addView(rest)
            // One above the other: with large text two side by side would be cut.
            for (b in buttons.values) addView(b, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val main = Handler(Looper.getMainLooper())
        val refresh = object : Runnable {
            override fun run() {
                val n = Uniden.screen
                name.text = title(n)
                rest.text = lines(n)
                buttons.getValue(Uniden.Button.HOLD).text = if (n?.hold == true) "Resume scanning" else "Hold this channel"
                buttons.forEach { (b, v) -> v.isEnabled = n != null && !n.menu && b.usable(n) }
                main.postDelayed(this, 300)
            }
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle("Uniden scanner")
            .setForm(body)
            .setPositiveButton("Close", null)
            .setNeutralButton("Settings") { _, _ -> activity.startActivity(Intent(activity, SettingsActivity::class.java)
                .putExtra(SettingsActivity.EXTRA_SECTION, SettingsActivity.SECTION_SCANNER)) }
            .setOnDismissListener { main.removeCallbacks(refresh) }
            .show()
        body.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) = main.removeCallbacks(refresh)
        })
        refresh.run()
    }

    internal fun title(n: Uniden.Now?) = when {
        n == null -> "No scanner answers"
        n.menu -> "Its menu is open"
        n.active || n.hold -> n.channel.ifEmpty { n.tg?.let { "Talkgroup $it" } ?: n.mhz?.let { "$it MHz" } ?: "Unnamed channel" }
        else -> "Scanning"
    }

    internal fun lines(n: Uniden.Now?): String = when {
        n == null -> "Plug it in while scanning, or connect it over WiFi in its settings. Older models that only tell the channel can't be controlled from here."
        n.menu -> "Close it on the scanner to use the keys here."
        else -> listOfNotNull(
            if (n.active) "Receiving" + (n.bars?.let { ", signal $it of 5" } ?: "") else if (n.hold) "On hold, quiet" else null,
            listOf(n.service, n.department, n.system).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { null }.takeIf { n.active || n.hold },
            listOfNotNull(n.tg?.let { "Talkgroup $it" }, n.mhz?.let { "$it MHz" }, n.digital).joinToString(" · ").ifEmpty { null }.takeIf { n.active || n.hold },
            n.volume?.let { "Volume $it" }
        ).joinToString("\n")
    }
}
