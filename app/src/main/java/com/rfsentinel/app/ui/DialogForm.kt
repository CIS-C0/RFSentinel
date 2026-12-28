package com.rfsentinel.app.ui

import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.doOnAttach
import com.google.android.material.R as MaterialR
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * [fields] under an optional [message], scrolling as one. A dialog given both a message and a view doesn't scroll:
 * on a small screen, with large text or the keyboard open, it pushed the last fields and the buttons off the screen.
 */
fun MaterialAlertDialogBuilder.setForm(fields: View, message: CharSequence? = null): MaterialAlertDialogBuilder {
    val side = (24 * context.resources.displayMetrics.density).toInt()
    return setView(ScrollView(context).apply {
        // The dialog theme lets the keyboard cover the buttons: it shrinks the dialog instead.
        doOnAttach {
            val window = rootView.layoutParams as? WindowManager.LayoutParams ?: return@doOnAttach
            @Suppress("DEPRECATION") // still what Android goes by for a dialog
            window.softInputMode = window.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST.inv() or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            post { if (isAttachedToWindow) context.getSystemService(WindowManager::class.java).updateViewLayout(rootView, window) }
        }
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            if (message != null) addView(TextView(context).apply {
                setTextAppearance(MaterialR.style.TextAppearance_Material3_BodyMedium)
                text = message
                setPadding(side, side / 3, side, side / 3)
            })
            addView(fields)
        })
    })
}
