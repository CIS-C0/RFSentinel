package com.rfsentinel.app.ui

import android.app.Activity
import android.content.res.ColorStateList
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.rfsentinel.app.link.PushToTalk

/** The hold-to-talk button of the Sentinel Link screen and the main screen: records while held, red, with the seconds. */
object TalkButton {
    /** [ended]: the recording is over and what there was to say was said. */
    @android.annotation.SuppressLint("ClickableViewAccessibility") // a click can't hold; TalkBack's double tap and hold gets here
    fun hold(activity: Activity, b: MaterialButton, ended: () -> Unit) {
        val tint = b.backgroundTintList
        val ink = b.textColors
        val show = object : Runnable {
            override fun run() {
                val since = PushToTalk.recordingSince
                if (since == 0L) return
                b.text = "Recording, ${(SystemClock.elapsedRealtime() - since) / 1000} s. Let go to send"
                b.postDelayed(this, 200)
            }
        }
        b.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent.requestDisallowInterceptTouchEvent(true) // else a finger that slips scrolls the page and ends it
                    PushToTalk.hold(activity) { said ->
                        b.removeCallbacks(show)
                        b.backgroundTintList = tint
                        b.setTextColor(ink)
                        if (activity.isDestroyed) return@hold
                        said?.let { Toast.makeText(activity, it, Toast.LENGTH_LONG).show() }
                        ended()
                    }
                    if (PushToTalk.recordingSince != 0L) {
                        v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        b.backgroundTintList = ColorStateList.valueOf(MaterialColors.getColor(b, androidx.appcompat.R.attr.colorError))
                        b.setTextColor(MaterialColors.getColor(b, com.google.android.material.R.attr.colorOnError))
                        show.run()
                    }
                }
                MotionEvent.ACTION_UP -> PushToTalk.release(send = true)
                MotionEvent.ACTION_CANCEL -> PushToTalk.release(send = false)
            }
            true
        }
    }
}
