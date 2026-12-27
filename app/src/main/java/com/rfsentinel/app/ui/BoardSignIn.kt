package com.rfsentinel.app.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.ViewTreeObserver
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.rfsentinel.app.esp.BoardNet
import com.rfsentinel.app.esp.SentinelBoard
import com.rfsentinel.app.link.LinkStore

/**
 * The WiFi the board sends over wants someone to sign in on a web page: the board passes on the page's address, this window
 * opens it in the phone's browser, and coming back checks by itself whether the board is online.
 */
object BoardSignIn {
    private const val ANSWER_MS = 60_000L // the board joins the WiFi (15 s at most) and follows the page's redirects

    fun show(activity: Activity) {
        val board = SentinelBoard.signInWanted(activity) ?: return
        val main = Handler(Looper.getMainLooper())
        val d = MaterialAlertDialogBuilder(activity)
            .setTitle("Sign in to ${LinkStore.boardWifi(activity)}")
            .setMessage(BoardNet.ASKING)
            .setPositiveButton("Open page", null)
            .setNeutralButton("Check again", null)
            .setNegativeButton("Close", null)
            .show()
        val open = d.getButton(AlertDialog.BUTTON_POSITIVE)
        val check = d.getButton(AlertDialog.BUTTON_NEUTRAL)
        var page: String? = null
        var opened = false
        var turn = 0

        fun answer(asked: Int, word: String?, link: String?) {
            if (asked != turn || !d.isShowing) return
            turn++
            page = BoardNet.signInPage(link)
            d.setMessage(BoardNet.signInText(word, page, opened))
            open.isEnabled = page != null
            check.isEnabled = true
            if (BoardNet.online(word)) {
                check.isEnabled = false
                d.getButton(AlertDialog.BUTTON_NEGATIVE).text = "Done"
            }
        }
        fun ask() {
            val asked = ++turn
            d.setMessage(BoardNet.ASKING)
            open.isEnabled = false
            check.isEnabled = false
            board.look { word, link -> main.post { answer(asked, word, link) } }
            main.postDelayed({ answer(asked, null, null) }, ANSWER_MS)
        }
        check.setOnClickListener { ask() }
        open.setOnClickListener {
            val uri = Uri.parse(page ?: return@setOnClickListener)
            runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)) }
                .onSuccess { opened = true }
                .onFailure { Toast.makeText(activity, "No browser found on this phone", Toast.LENGTH_LONG).show() }
        }
        // Back from the browser: the answer the user wants is "did it work", so ask for it.
        var away = false
        val focus = ViewTreeObserver.OnWindowFocusChangeListener { has ->
            if (!has) away = opened
            else if (away) { away = false; ask() }
        }
        d.window?.decorView?.viewTreeObserver?.addOnWindowFocusChangeListener(focus)
        d.setOnDismissListener { turn++; main.removeCallbacksAndMessages(null) }
        ask()
    }
}
