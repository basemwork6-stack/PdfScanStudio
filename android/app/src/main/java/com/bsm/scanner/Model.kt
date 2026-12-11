package com.bsm.scanner

import android.graphics.Canvas
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import java.io.File

/** A movable text box placed on a page. Coordinates are in page-bitmap pixels. */
class TextItem(
    var text: String,
    var x: Float,
    var y: Float,
    var sizePx: Float,
    var color: Int,
    var font: String,
    var bold: Boolean,
    var angle: Float = 0f,
) {
    @Transient private var cachedLayout: StaticLayout? = null
    @Transient private var cacheKey: String = ""

    fun copy() = TextItem(text, x, y, sizePx, color, font, bold, angle)

    fun layout(): StaticLayout {
        val key = "$text|$sizePx|$color|$font|$bold"
        cachedLayout?.let { if (key == cacheKey) return it }
        val paint = TextPaint(TextPaint.ANTI_ALIAS_FLAG or TextPaint.SUBPIXEL_TEXT_FLAG).apply {
            textSize = sizePx
            color = this@TextItem.color
            typeface = FontUtil.typeface(font, bold)
        }
        var w = 1f
        for (line in text.split('\n')) w = maxOf(w, Layout.getDesiredWidth(line, paint))
        val l = StaticLayout.Builder.obtain(text, 0, text.length, paint, kotlin.math.ceil(w).toInt() + 2)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(true)
            .build()
        cachedLayout = l
        cacheKey = key
        return l
    }

    fun width() = layout().width.toFloat()
    fun height() = layout().height.toFloat()

    fun draw(c: Canvas) {
        c.save()
        c.translate(x, y)
        if (angle != 0f) c.rotate(angle)
        layout().draw(c)
        c.restore()
    }

    /** Hit test in page-bitmap coordinates. */
    fun contains(px: Float, py: Float, slop: Float): Boolean {
        var dx = px - x
        var dy = py - y
        if (angle != 0f) {
            val a = Math.toRadians(-angle.toDouble())
            val cx = (dx * Math.cos(a) - dy * Math.sin(a)).toFloat()
            val cy = (dx * Math.sin(a) + dy * Math.cos(a)).toFloat()
            dx = cx; dy = cy
        }
        return RectF(-slop, -slop, width() + slop, height() + slop).contains(dx, dy)
    }
}

/** Editing state of one page of the open document. */
class PageState(val origIndex: Int, var widthPt: Float = 0f, var heightPt: Float = 0f) {
    var rotation = 0                 // extra rotation (degrees, clockwise) applied on save
    var crop: RectF? = null          // normalised (0..1) crop rect in the rendered page space
    val texts = ArrayList<TextItem>()
    var overlayFile: File? = null    // saved overlay (brush / AI edits), PNG, same size as rendered bitmap
    var bmpW = 0
    var bmpH = 0

    fun hasEdits() = overlayFile != null || texts.isNotEmpty() || crop != null || rotation != 0
}
