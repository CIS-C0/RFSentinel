package com.rfsentinel.app.ui

import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A label measured inside its own text: the span must not measure itself again (it overflowed the stack). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class BadgeSpanTest {
    @Test
    fun aLabelInItsOwnTextMeasuresOnce() {
        val paint = TextPaint().apply { textSize = 14f }
        val span = BadgeSpan(0, 0, 1f, 60f)
        val text = SpannableString("9 OF 13 VIA PHONE · INTERNET").apply { setSpan(span, 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        assertTrue(span.getSize(paint, text, 0, text.length, null) > 0)
        assertTrue(android.text.Layout.getDesiredWidth(text, paint) > 0)
    }
}
