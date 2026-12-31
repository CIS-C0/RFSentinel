package com.rfsentinel.app.ui

import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.rfsentinel.app.esp.BoardFlash
import com.rfsentinel.app.esp.BoardFlash.Step
import com.rfsentinel.app.util.applySystemBarInsets

/** Updates the firmware of the ESP32 board plugged into the phone ([BoardFlash]): find the board, install, done. */
class BoardFlashActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private lateinit var bar: LinearProgressIndicator
    private lateinit var main: MaterialButton
    private lateinit var other: MaterialButton
    private lateinit var notice: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Board firmware"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        val dp = resources.displayMetrics.density
        fun pad(v: Int) = (v * dp).toInt()
        val wide = { top: Int -> LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = pad(top) } }
        val intro = TextView(this).apply {
            textSize = 14f; setLineSpacing(0f, 1.2f)
            text = "Puts RFS-32, RF Sentinel's firmware, on an ESP32 board. Plug the board into this phone with a USB cable that carries data. " +
                "Its settings and pairings stay."
        }
        status = TextView(this).apply { textSize = 16f; setLineSpacing(0f, 1.2f); accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        bar = LinearProgressIndicator(this)
        main = MaterialButton(this)
        other = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
        notice = TextView(this).apply {
            textSize = 13f; alpha = 0.75f
            text = "The firmware comes from RF Sentinel's page on GitHub: GitHub sees your IP address, nothing about your scans."
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad(16), pad(16), pad(16), pad(16))
            addView(intro); addView(status, wide(20)); addView(bar, wide(16)); addView(main, wide(16)); addView(other, wide(4)); addView(notice, wide(16))
        }
        setContentView(ScrollView(this).apply { addView(column); applySystemBarInsets() })
    }

    override fun onStart() { super.onStart(); BoardFlash.onChanged = ::show; show() }
    override fun onStop() { BoardFlash.onChanged = null; super.onStop() }
    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    private fun show() {
        val s = BoardFlash.state
        val busy = s.step == Step.WORKING
        if (busy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val board = s.board
        val name = board?.name?.substringBefore(':')
        status.text = when {
            s.step != Step.READY -> s.text + (s.percent?.let { " $it%" } ?: "")
            board == null -> "Board found. It doesn't run RFS-32 yet, so choose its model."
            s.now == null -> "$name\nFirmware ${board.version} is ready to install."
            s.now == board.version -> "$name\nFirmware ${s.now} is the newest."
            else -> "$name\nIt runs ${s.now}. Firmware ${board.version} is ready."
        }
        status.visibility = if (status.text.isEmpty()) View.GONE else View.VISIBLE
        bar.visibility = View.GONE // it can't change its kind while it shows
        if (busy) {
            bar.isIndeterminate = s.percent == null
            s.percent?.let { bar.setProgressCompat(it, false) }
            bar.visibility = View.VISIBLE
        }
        main.visibility = if (busy) View.GONE else View.VISIBLE
        main.text = when {
            s.step == Step.FAILED -> "Try again"
            s.step == Step.DONE -> "Update another board"
            s.step == Step.START -> "Find my board"
            board == null -> "Choose the board"
            s.now == board.version -> "Install ${board.version} again"
            else -> "Install ${board.version}"
        }
        main.setOnClickListener {
            when {
                s.step != Step.READY -> BoardFlash.find(this)
                board == null -> choose()
                else -> confirm()
            }
        }
        other.visibility = if (s.step == Step.READY && board != null) View.VISIBLE else View.GONE
        other.text = "Another board model"
        other.setOnClickListener { choose() }
        notice.visibility = if (busy || s.step == Step.DONE) View.GONE else View.VISIBLE
    }

    private fun choose() {
        val boards = BoardFlash.state.boards
        MaterialAlertDialogBuilder(this)
            .setTitle("Which board is it?")
            .setItems(boards.map { it.name }.toTypedArray()) { _, i -> BoardFlash.choose(boards[i]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirm() {
        val s = BoardFlash.state
        val b = s.board ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle("Install ${b.version}?")
            .setMessage("On: ${b.name}\n\n" + (if (s.now == null) "This replaces the firmware now on the board. " else "") +
                "Keep the cable in until it's done. A board cut off halfway doesn't start until you install again, and firmware for another model doesn't work.")
            .setPositiveButton("Install") { _, _ -> BoardFlash.install(this) }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
