package com.rfsentinel.app.ouilist

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.rfsentinel.app.link.WatchlistShare
import com.rfsentinel.app.oui.OuiEntry
import com.rfsentinel.app.oui.OuiWatchlist
import com.rfsentinel.app.ui.setForm

/** Watchlist › Share by code / Import from code: no account, no setup ([WatchlistShare]). */
object WatchlistShareDialogs {

    /** Picks which of your entries to share (all ticked), then shares them. */
    fun share(a: AppCompatActivity) {
        val mine = OuiWatchlist.allEntries().filter { it.isCustom }
        if (mine.isEmpty()) { toast(a, "Add your own entries first: only those are shared"); return }
        val picked = BooleanArray(mine.size) { true }
        MaterialAlertDialogBuilder(a)
            .setTitle("Share which entries?")
            .setMultiChoiceItems(mine.map { "${it.label}\n${OuiAdapter.rule(it)}" }.toTypedArray(), picked) { _, i, on -> picked[i] = on }
            .setPositiveButton("Share") { _, _ ->
                val chosen = mine.filterIndexed { i, _ -> picked[i] }
                if (chosen.isEmpty()) toast(a, "Tick at least one entry") else send(a, chosen)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Small shares ride inside the QR code and link (no server); bigger ones are left on the brokers. */
    private fun send(a: AppCompatActivity, entries: List<OuiEntry>) {
        val n = entries.size
        val secret = WatchlistShare.newSecret()
        val sealed = WatchlistShare.seal(secret, OuiWatchlist.entriesJson(entries), System.currentTimeMillis())
        if (WatchlistShare.fitsInLink(sealed)) { showCode(a, secret, sealed, n); return }
        if (sealed.size > WatchlistShare.MAX_BYTES) { toast(a, "Too many entries to share by code: use Export as JSON"); return }
        // Too big for the link: it goes through public servers, so say so first.
        MaterialAlertDialogBuilder(a)
            .setTitle("Share online?")
            .setMessage("Too many entries to fit in the link: the encrypted list is left for up to 7 days on $SERVERS.")
            .setPositiveButton("Share") { _, _ -> upload(a, secret, sealed, n) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun upload(a: AppCompatActivity, secret: ByteArray, sealed: ByteArray, n: Int) {
        val wait = busy(a, "Encrypting and sharing $n entries…")
        Thread {
            val kept = WatchlistShare.upload(secret, sealed)
            a.runOnUiThread {
                runCatching { wait.dismiss() }
                if (a.isFinishing || a.isDestroyed) return@runOnUiThread
                if (kept == 0) message(a, "Couldn't share", "The share servers didn't answer. Check the internet connection and try again.")
                else showCode(a, secret, null, n)
            }
        }.start()
    }

    /** [inline]: the sealed share carried by the link itself; null when it's on the brokers (then the typed code works too). */
    private fun showCode(a: AppCompatActivity, secret: ByteArray, inline: ByteArray?, n: Int) {
        val code = WatchlistShare.code(secret)
        val link = WatchlistShare.link(secret, inline)
        val pad = dp(a, 20)
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, dp(a, 8), pad, 0)
        }
        // Sized from the screen so it fits small phones; white quiet zone so any camera reads it in dark mode too.
        val side = (minOf(a.resources.displayMetrics.widthPixels, a.resources.displayMetrics.heightPixels) * 0.7).toInt()
        box.addView(ImageView(a).apply { setImageBitmap(qr(link, side)); adjustViewBounds = true },
            LinearLayout.LayoutParams(side, side))
        if (inline == null) box.addView(TextView(a).apply {
            text = code
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextIsSelectable(true)
            gravity = Gravity.CENTER
            setPadding(0, dp(a, 12), 0, 0)
        })
        box.addView(TextView(a).apply {
            text = "Your friend scans this with the phone camera or taps the link you send. Anyone with it can read these $n " +
                (if (n == 1) "entry. " else "entries. ") +
                if (inline != null) "The entries are inside the code itself, encrypted: no server, no time limit."
                else "Too many for the code itself, so they wait encrypted on the share servers for 7 days."
            gravity = Gravity.CENTER
            setPadding(0, dp(a, 8), 0, 0)
        })
        MaterialAlertDialogBuilder(a)
            .setTitle("Watchlist shared")
            .setView(android.widget.ScrollView(a).apply { addView(box) }) // a dense code on a small screen keeps the buttons
            .setPositiveButton("Send link") { _, _ ->
                a.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, "RF Sentinel watchlist ($n ${if (n == 1) "entry" else "entries"}). Tap to add: $link" +
                        if (inline == null) "\nOr in RF Sentinel › Watchlist › Import from code: $code" else "")
                }, "Send the watchlist link"))
            }
            .setNeutralButton("Copy link") { _, _ ->
                (a.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("RF Sentinel watchlist", link))
                toast(a, "Copied")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    /** Asks for a code, already filled in when the clipboard holds one (a copied link or message). */
    fun askCode(a: AppCompatActivity, onCode: (String) -> Unit) {
        val clip = runCatching {
            (a.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip?.getItemAt(0)?.coerceToText(a)?.toString()
        }.getOrNull()?.takeIf { WatchlistShare.secretOf(it) != null }
        val input = EditText(a).apply {
            hint = "ABCD-EFGH-JKMN-…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            clip?.let { setText(if (WatchlistShare.inlineOf(it) != null) it.trim() else WatchlistShare.code(WatchlistShare.secretOf(it)!!)) }
        }
        val frame = LinearLayout(a).apply { setPadding(dp(a, 20), dp(a, 8), dp(a, 20), 0); addView(input) }
        MaterialAlertDialogBuilder(a)
            .setTitle("Import from code")
            .setForm(frame, "The code or link someone shared from RF Sentinel. A typed code or a short link fetches the " +
                "encrypted list from $SERVERS.")
            .setPositiveButton("Get entries") { _, _ -> onCode(input.text.toString()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** A share link opened from outside the app: one that holds the whole list opens at once, a short one asks before going online. */
    fun fetchLink(a: AppCompatActivity, link: String, done: () -> Unit) {
        if (WatchlistShare.secretOf(link) == null || WatchlistShare.inlineOf(link) != null) { fetch(a, link, done); return }
        MaterialAlertDialogBuilder(a)
            .setTitle("Get this shared watchlist?")
            .setMessage("It fetches the encrypted list from $SERVERS.")
            .setPositiveButton("Get entries") { _, _ -> fetch(a, link, done) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Said before anything goes online. */
    private val SERVERS = "public MQTT servers (${WatchlistShare.hosts}), which see your IP address"

    /** Downloads, opens and, once you agree, adds a share. [done]: after the entries were added. */
    fun fetch(a: AppCompatActivity, code: String, done: () -> Unit) {
        val secret = WatchlistShare.secretOf(code)
        if (secret == null) { message(a, "Not a share code", "A code has 26 letters and digits, like ABCD-EFGH-JKMN-…"); return }
        val wait = busy(a, "Getting the shared entries…")
        Thread {
            val inline = WatchlistShare.inlineOf(code)
            val bytes = inline ?: WatchlistShare.download(secret)
            val opened = bytes?.let { WatchlistShare.open(secret, it) }
            a.runOnUiThread {
                runCatching { wait.dismiss() }
                if (a.isFinishing || a.isDestroyed) return@runOnUiThread
                val age = opened?.let { System.currentTimeMillis() - it.sharedAt }
                when {
                    bytes == null -> message(a, "Nothing found", "No share for this code: it may be mistyped or more than a few days old, or there's no internet.")
                    opened == null -> message(a, "Can't open it", "This code doesn't open the share. Check it, or ask for the link again.")
                    inline == null && age!! > WatchlistShare.MAX_AGE_MS -> message(a, "Code expired", "This share is more than 7 days old. Ask for a new code.")
                    else -> confirm(a, opened.json, done)
                }
            }
        }.start()
    }

    /** Shows the shared rules as they'll look in the watchlist before anything is added. */
    private fun confirm(a: AppCompatActivity, json: String, done: () -> Unit) {
        val entries = runCatching { OuiWatchlist.parseCustomJson(json) }.getOrNull()
        if (entries == null) { message(a, "Can't add them", "This share isn't a valid RF Sentinel watchlist."); return }
        if (entries.isEmpty()) { message(a, "Empty share", "This share has no entries."); return }
        val n = entries.size
        val replaced = entries.count { OuiWatchlist.customEntry(it.prefix) != null }
        val rows = RecyclerView(a).apply {
            layoutManager = LinearLayoutManager(a)
            adapter = OuiAdapter(entries.toMutableList(), onRemove = {}, onAlertsOff = { _, _ -> }, preview = true)
            setPadding(dp(a, 8), dp(a, 8), dp(a, 8), 0)
        }
        // The dialog stretches its view: a long list in a box of fixed height scrolls and keeps the Add button on screen.
        val list = android.widget.FrameLayout(a).apply {
            addView(rows, android.widget.FrameLayout.LayoutParams(android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                if (n > 2) (a.resources.displayMetrics.heightPixels * 0.45).toInt() else android.widget.FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        MaterialAlertDialogBuilder(a)
            .setTitle(if (n == 1) "Add this entry?" else "Add these $n entries?")
            .setMessage("Your own entries stay." + when (replaced) {
                0 -> ""
                1 -> " 1 has the same rule as one of yours and replaces it."
                else -> " $replaced have the same rule as yours and replace them."
            })
            .setView(list)
            .setPositiveButton("Add") { _, _ ->
                runCatching { OuiWatchlist.importCustomJson(a, json) }
                    .onSuccess { toast(a, "Added $it ${if (it == 1) "entry" else "entries"}"); done() }
                    .onFailure { message(a, "Can't add them", "This share isn't a valid RF Sentinel watchlist.") }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun qr(text: String, side: Int): Bitmap {
        // QR_COMPACT: the base-32 share goes in the denser alphanumeric mode, a smaller code for the same entries.
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, side, side, mapOf(EncodeHintType.MARGIN to 2, EncodeHintType.QR_COMPACT to true))
        val px = IntArray(side * side) { if (m[it % side, it / side]) Color.BLACK else Color.WHITE }
        return Bitmap.createBitmap(px, side, side, Bitmap.Config.ARGB_8888)
    }

    private fun busy(a: AppCompatActivity, text: String): AlertDialog =
        MaterialAlertDialogBuilder(a).setMessage(text).setCancelable(false).show()

    private fun message(a: AppCompatActivity, title: String, text: String) {
        MaterialAlertDialogBuilder(a).setTitle(title).setMessage(text).setPositiveButton("OK", null).show()
    }

    private fun toast(c: Context, text: String) = Toast.makeText(c, text, Toast.LENGTH_SHORT).show()

    private fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).toInt()
}
