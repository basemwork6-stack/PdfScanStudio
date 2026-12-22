package com.bsm.scanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

/** Photo of a page (camera or gallery) to a page like the one a printer's scanner makes. */
object ScanPage {
    /** The photo as it was taken; the other looks are those of [PaperScan]. */
    const val ORIGINAL = -1

    /** Longest side of a page: A4 at 300 dots per inch, as a scanner makes it. */
    private const val PAGE = 3508
    /** Pictures sent by chat programs are small: enlarged before cleaning, letters get smooth edges. */
    private const val SMALL = 2200

    /** The photo, upright, in all the detail the phone has memory for. */
    fun load(ctx: Context, uri: Uri): Bitmap? = FileUtil.decodeImage(ctx, uri, 4400) ?: FileUtil.decodeImage(ctx, uri, 2200)

    /** Corners of the sheet of paper in [b] (clockwise from the top left), or null when none is seen. */
    fun corners(b: Bitmap): FloatArray? {
        val s = 500f / max(b.width, b.height)
        val sm = scaled(b, max(1, (b.width * s).toInt()), max(1, (b.height * s).toInt()))
        val w = sm.width; val h = sm.height
        val px = IntArray(w * h); sm.getPixels(px, 0, w, 0, 0, w, h)
        if (sm !== b) sm.recycle()
        for (i in px.indices) { val c = px[i]; px[i] = (((c shr 16) and 255) * 77 + ((c shr 8) and 255) * 150 + (c and 255) * 29) shr 8 }
        val q = DocDetect.quad(px, w, h) ?: return null
        for (i in q.indices) q[i] = q[i] / s
        return q
    }

    /** The part of [b] between the corners [q] as a straight page. [paper]: nearly A4 becomes exactly A4. */
    fun cut(b: Bitmap, q: FloatArray, paper: Boolean): Bitmap? {
        val (w, h) = DocDetect.outSize(q)
        if (w < 200 || h < 200) return null
        val (pw, ph) = if (paper) PaperScan.paperSize(w, h) else w to h
        val k = minOf(1f, PAGE / max(pw, ph).toFloat())
        val ow = (pw * k).roundToInt(); val oh = (ph * k).roundToInt()
        val m = Matrix()
        if (!m.setPolyToPoly(q, 0, floatArrayOf(0f, 0f, ow.toFloat(), 0f, ow.toFloat(), oh.toFloat(), 0f, oh.toFloat()), 0, 4)) return null
        val out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        Canvas(out).apply { drawColor(Color.WHITE); drawBitmap(b, m, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)) }
        return out
    }

    /** The page alone, straight, with the light and colours of the photo. Recycles [b] when it is not the result. */
    fun flat(b: Bitmap): Bitmap {
        val page = corners(b)?.let { cut(b, it, paper = true) }
        if (page != null) { b.recycle(); return page }
        // the paper fills the photo: only the rows of text can tell how it is turned
        val s = 1000f / max(b.width, b.height)
        val sm = scaled(b, max(1, (b.width * s).toInt()), max(1, (b.height * s).toInt()))
        val w = sm.width; val h = sm.height
        val px = IntArray(w * h); sm.getPixels(px, 0, w, 0, 0, w, h)
        if (sm !== b) sm.recycle()
        PaperScan.clean(px, w, h, PaperScan.GRAY)
        val tilt = PaperScan.tilt(px, w, h)
        if (tilt == 0f) return b
        val out = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
        Canvas(out).apply {
            drawColor(Color.WHITE)
            rotate(-tilt, b.width / 2f, b.height / 2f)
            drawBitmap(b, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        }
        b.recycle()
        return out
    }

    /** [b] as a scanner would show it. Recycles [b]. */
    fun clean(b: Bitmap, look: Int): Bitmap {
        if (look == ORIGINAL) return b
        val side = max(b.width, b.height)
        val k = if (side > PAGE) PAGE / side.toFloat() else if (side < SMALL) minOf(2.5f, SMALL / side.toFloat()) else 1f
        val w = (b.width * k).roundToInt(); val h = (b.height * k).roundToInt()
        val out = if (w == b.width && h == b.height && b.isMutable) b else {
            val o = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            Canvas(o).apply {
                drawColor(Color.WHITE)
                drawBitmap(b, null, android.graphics.Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
            }
            b.recycle()
            o
        }
        val px = IntArray(w * h)
        out.getPixels(px, 0, w, 0, 0, w, h)
        PaperScan.clean(px, w, h, look)
        out.setPixels(px, 0, w, 0, 0, w, h)
        return out
    }

    /** A small picture [b] in the look [look], as large as it is; [b] itself does not change. */
    fun sample(b: Bitmap, look: Int): Bitmap {
        if (look == ORIGINAL) return b
        val w = b.width; val h = b.height
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        PaperScan.clean(px, w, h, look)
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    /** The whole way from a photo to a scanned page, or null when it is not a picture. */
    fun scan(ctx: Context, uri: Uri, look: Int): Bitmap? = load(ctx, uri)?.let { if (look == ORIGINAL) it else clean(flat(it), look) }

    private fun scaled(b: Bitmap, w: Int, h: Int): Bitmap {
        // in steps of a half, or the grain of the photo stays in the small copy
        var c = b
        while (c.width > 2 * w && c.height > 2 * h) {
            val n = Bitmap.createScaledBitmap(c, c.width / 2, c.height / 2, true)
            if (c !== b) c.recycle()
            c = n
        }
        val n = Bitmap.createScaledBitmap(c, w, h, true)
        if (c !== b && c !== n) c.recycle()
        return n
    }
}
