package com.rfsentinel.app.ui

import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.R as MaterialR
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * [fields] under an optional [message], scrolling as one. A dialog given both a message and a view doesn't scroll:
 * on a small screen, with large text or the keyboard open, it pushed the last fields and the buttons off the screen.
 */
fun MaterialAlertDialogBuilder.setForm(fields: View, message: CharSequence? = null): MaterialAlertDialogBuilder {
    val side = (24 * context.resources.displayMetrics.density).toInt()
    return setView(ScrollView(context).apply {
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
