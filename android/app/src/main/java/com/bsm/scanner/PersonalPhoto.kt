package com.bsm.scanner

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import java.io.File
import kotlin.math.max

/** Personal (passport / visa) photos at an exact print size, plus an A4 sheet of copies to print and cut. */
object PersonalPhoto {
    private const val DPI = 300f
    private fun px(mm: Int) = (mm / 25.4f * DPI).toInt()

    /** Returns the single photo and the A4 sheet (both JPEG at 300 dpi). */
    fun make(src: Bitmap, wMm: Int, hMm: Int, dir: File): List<File> {
        val w = px(wMm); val h = px(hMm)
        // fill the frame exactly (centre crop if the proportions differ a little)
        val k = max(w.toFloat() / src.width, h.toFloat() / src.height)
        val one = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(one).apply {
            drawColor(Color.WHITE)
            val dw = src.width * k; val dh = src.height * k
            drawBitmap(src, null, RectF((w - dw) / 2, (h - dh) / 2, (w + dw) / 2, (h + dh) / 2), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        // A4 sheet, 300 dpi: as many copies as fit, with thin cut lines
        val sw = px(210); val sh = px(297)
        val margin = px(8); val gap = px(3)
        val cols = max(1, (sw - 2 * margin + gap) / (w + gap)); val rows = max(1, (sh - 2 * margin + gap) / (h + gap))
        val sheet = Bitmap.createBitmap(sw, sh, Bitmap.Config.RGB_565)
        val c = Canvas(sheet)
        c.drawColor(Color.WHITE)
        val cut = Paint().apply { color = 0xFFBBBBBB.toInt(); style = Paint.Style.STROKE; strokeWidth = 2f }
        val ox = (sw - (cols * w + (cols - 1) * gap)) / 2; val oy = margin
        for (r in 0 until rows) for (cc in 0 until cols) {
            val x = ox + cc * (w + gap); val y = oy + r * (h + gap)
            c.drawBitmap(one, x.toFloat(), y.toFloat(), null)
            c.drawRect(x - 1f, y - 1f, x + w + 1f, y + h + 1f, cut)
        }
        val stamp = System.nanoTime()
        val f1 = File(dir, "photo_${wMm}x${hMm}_$stamp.jpg"); val f2 = File(dir, "photo_sheet_${wMm}x${hMm}_$stamp.jpg")
        FileUtil.saveBitmap(one, f1, quality = 95)
        FileUtil.saveBitmap(sheet, f2, quality = 92)
        one.recycle(); sheet.recycle()
        return listOf(f1, f2)
    }
}
