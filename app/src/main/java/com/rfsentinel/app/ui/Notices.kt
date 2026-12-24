package com.rfsentinel.app.ui

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityManager

/**
 * The one rule for status banners: information, or a problem once shown, hides after a while and comes back only when its
 * state changes (not at every retry). Never for alerts, a scan that can't hear, or anything that needs a tap to work.
 */
object Notices {
    private class Entry(val state: String, var since: Long, var hidden: Boolean = false, var off: Boolean = false)
    private val entries = HashMap<String, Entry>()

    /** 8 s, longer for longer text, at most 20 s. */
    fun duration(chars: Int): Long = (8_000L + (chars - 60).coerceAtLeast(0) * 70L).coerceAtMost(20_000L)

    /** [duration], or longer when the phone's accessibility "time to take action" asks for it. */
    fun timeout(context: Context, text: CharSequence): Long {
        val ms = duration(text.length)
        if (Build.VERSION.SDK_INT < 29) return ms
        val am = context.getSystemService(AccessibilityManager::class.java) ?: return ms
        return am.getRecommendedTimeoutMillis(ms.toInt(),
            AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS).toLong()
    }

    /** Whether the banner [id] is on screen now; a new [state] starts its time again. */
    fun visible(id: String, state: String, ms: Long, now: Long = SystemClock.elapsedRealtime()): Boolean {
        val e = entries[id]?.takeIf { it.state == state } ?: Entry(state, now).also { entries[id] = it }
        e.off = e.hidden || now - e.since >= ms
        return !e.off
    }

    /** The last [visible] said no: offer it in a menu. */
    fun hidden(id: String) = entries[id]?.off == true

    /** Its X. */
    fun hide(id: String) { entries[id]?.let { it.hidden = true; it.off = true } }

    /** Asked for again from a menu. */
    fun show(id: String, now: Long = SystemClock.elapsedRealtime()) {
        entries[id]?.let { it.since = now; it.hidden = false; it.off = false }
    }

    /** The condition ended: the next time is news again. */
    fun clear(id: String) { entries.remove(id) }
}
