package com.bsm.scanner

import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.view.View
import androidx.appcompat.widget.TooltipCompat

/** Small helpers so the app also runs on Android 5 and 6. */
object Compat {
    fun staticLayout(
        text: CharSequence, paint: TextPaint, width: Int,
        align: Layout.Alignment = Layout.Alignment.ALIGN_NORMAL,
        rtl: Boolean? = null, spacingMult: Float = 1f, includePad: Boolean = true,
        justify: Boolean = false,
    ): StaticLayout {
        val w = maxOf(1, width)
        if (Build.VERSION.SDK_INT >= 23) {
            val b = StaticLayout.Builder.obtain(text, 0, text.length, paint, w)
                .setAlignment(align).setLineSpacing(0f, spacingMult).setIncludePad(includePad)
            if (rtl != null) b.setTextDirection(if (rtl) TextDirectionHeuristics.RTL else TextDirectionHeuristics.FIRSTSTRONG_LTR)
            if (justify && Build.VERSION.SDK_INT >= 26) b.setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD)
            return b.build()
        }
        @Suppress("DEPRECATION")
        return StaticLayout(text, paint, w, align, spacingMult, 0f, includePad)
    }

    fun tooltip(v: View, text: CharSequence?) = TooltipCompat.setTooltipText(v, text)
}
