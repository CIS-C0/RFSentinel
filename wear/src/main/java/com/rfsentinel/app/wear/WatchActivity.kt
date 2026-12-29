package com.rfsentinel.app.wear

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** One screen: how many devices are flagged, which ones, and one button to quiet the alerts. */
class WatchActivity : Activity() {
    private lateinit var head: TextView
    private lateinit var sub: TextView
    private lateinit var rows: LinearLayout
    private lateinit var button: Button
    private var asked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        asked = savedInstanceState != null
        head = text(20f, Color.WHITE).apply { gravity = Gravity.CENTER; isAccessibilityHeading = true }
        sub = text(14f, GREY).apply { gravity = Gravity.CENTER }
        rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        button = Button(this)
        val m = resources.displayMetrics
        // A round screen cuts the corners: the first and last lines start further in.
        val round = resources.configuration.isScreenRound
        val side = m.widthPixels * (if (round) 12 else 5) / 100
        val end = m.heightPixels * (if (round) 20 else 6) / 100
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(side, end, side, end)
                addView(head); addView(sub); addView(rows)
                addView(button, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
            })
            isFocusableInTouchMode = true
            requestFocus() // the crown scrolls what has the focus
        })
        if (!LinkService.allowed(this) && !asked) ask()
    }

    private fun ask() {
        asked = true
        requestPermissions(listOfNotNull(Manifest.permission.BLUETOOTH_CONNECT.takeIf { Build.VERSION.SDK_INT >= 31 },
            Manifest.permission.POST_NOTIFICATIONS.takeIf { Build.VERSION.SDK_INT >= 33 }).toTypedArray(), 1)
    }

    override fun onResume() {
        super.onResume()
        LinkService.shown = true
        LinkService.onChange = ::show
        if (LinkService.allowed(this)) startForegroundService(Intent(this, LinkService::class.java))
        show()
    }

    override fun onPause() {
        LinkService.shown = false
        LinkService.onChange = null
        super.onPause()
    }

    private fun show() {
        val s = LinkService.state
        rows.removeAllViews()
        button.visibility = View.VISIBLE
        if (!LinkService.allowed(this)) {
            head.text = "Bluetooth needed"
            sub.text = "It is how this watch hears your phone."
            button.text = "Allow"
            button.setOnClickListener {
                // Refused twice, Android no longer asks: its settings are the only way left.
                if (shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_CONNECT) || !asked) ask()
                else startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            }
            return
        }
        if (s == null) {
            head.text = "No phone yet"
            sub.text = LinkService.note
            button.visibility = View.GONE
            return
        }
        head.text = if (!s.scanning) "Not scanning" else if (s.flagged == 0) "Nothing flagged" else "${s.flagged} flagged"
        sub.text = "${s.near} nearby" + if (s.quiet) " · alerts quiet" else ""
        for (r in s.rows) rows.addView(LinearLayout(this).apply {
            setPadding(0, dp(8), 0, 0)
            addView(View(context).apply { setBackgroundColor(r.color) }, LinearLayout.LayoutParams(dp(4), MATCH_PARENT).apply { marginEnd = dp(8) })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(16f, Color.WHITE).apply { text = r.title })
                addView(text(13f, GREY).apply { text = r.text })
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        })
        button.text = if (s.quiet) "Turn alerts on" else "Snooze alerts"
        button.setOnClickListener { LinkService.ask(if (s.quiet) "sound" else "snooze") }
    }

    private fun text(size: Float, color: Int) = TextView(this).apply { textSize = size; setTextColor(color) }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private companion object { const val GREY = 0xFFB8C4C8.toInt() }
}
