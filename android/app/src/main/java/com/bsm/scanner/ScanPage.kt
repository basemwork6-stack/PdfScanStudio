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

    // ---------------------------------------------------------------- cards
    /** An A4 sheet at 300 dots per inch. */
    private const val SHEET_W = 2480; private const val SHEET_H = 3508

    /**
     * Corners of a card of the shape [ratio] on the photo [b], looked for in [room]. Without a clear outline
     * [CardScan.Found.sure] is false and the corners are the best guess.
     */
    fun card(b: Bitmap, ratio: Float, room: android.graphics.Rect, guess: android.graphics.Rect): CardScan.Found {
        try {
            val part = if (room.width() == b.width && room.height() == b.height) b else Bitmap.createBitmap(b, room.left, room.top, room.width(), room.height())
            val k = 500f / max(part.width, part.height)
            val sm = scaled(part, max(1, (part.width * k).toInt()), max(1, (part.height * k).toInt()))
            val w = sm.width; val h = sm.height
            val px = IntArray(w * h); sm.getPixels(px, 0, w, 0, 0, w, h)
            if (sm !== part) sm.recycle()
            if (part !== b) part.recycle()
            CardScan.find(px, w, h, ratio, (b.width / 2f - room.left) * k, (b.height / 2f - room.top) * k, 0.77f * max(b.width, b.height) * k)?.let { f ->
                return CardScan.Found(FloatArray(8) { f.quad[it] / k + if (it % 2 == 0) room.left else room.top }, f.sure)
            }
        } catch (e: Throwable) { android.util.Log.e("BSM", "card", e) }
        val l = guess.left.toFloat(); val t = guess.top.toFloat(); val r = guess.right.toFloat(); val u = guess.bottom.toFloat()
        return CardScan.Found(floatArrayOf(l, t, r, t, r, u, l, u), false)
    }

    /** The card between the corners [q] in its true shape, [width] pixels wide. */
    fun cutCard(b: Bitmap, q: FloatArray, ratio: Float, width: Int): Bitmap {
        val h = (width / ratio).roundToInt()
        val out = Bitmap.createBitmap(width, h, Bitmap.Config.ARGB_8888)
        val m = Matrix()
        m.setPolyToPoly(q, 0, floatArrayOf(0f, 0f, width.toFloat(), 0f, width.toFloat(), h.toFloat(), 0f, h.toFloat()), 0, 4)
        Canvas(out).apply { drawColor(Color.WHITE); drawBitmap(b, m, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)) }
        return out
    }

    /** Pixels a card takes on the sheet when it is [part] of its width. */
    fun cardWidth(part: Float) = (SHEET_W * part).roundToInt()

    /** A cut out card in the look [look]; [b] itself does not change. */
    fun cleanCard(b: Bitmap, look: Int): Bitmap {
        if (look == ORIGINAL) return b
        val w = b.width; val h = b.height
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        CardScan.clean(px, w, h, look)
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    /** One or two sides of a card on an A4 sheet, turned [turn] quarters; [part] = width of the card as a part of the sheet. */
    fun cardSheet(sides: List<Bitmap>, part: Float, turn: Int): Bitmap {
        val page = Bitmap.createBitmap(SHEET_W, SHEET_H, Bitmap.Config.ARGB_8888)
        val c = Canvas(page)
        c.drawColor(Color.WHITE)
        val w = cardWidth(part).toFloat(); val l = (SHEET_W - w) / 2
        sides.forEachIndexed { i, b ->
            val h = w * b.height / b.width; val t = SHEET_H * (if (i == 0) 0.10f else 0.52f)
            val at = android.graphics.RectF(l, t, l + w, t + h)
            // a hair inside the edges, so no dark rim of the table is left
            val e = (b.width * 0.006f).roundToInt()
            c.drawBitmap(b, android.graphics.Rect(e, e, b.width - e, b.height - e), at, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
            // plastic cards have round corners: the table behind them becomes white
            if (b.width > 1.5f * b.height) c.drawPath(android.graphics.Path().apply {
                fillType = android.graphics.Path.FillType.EVEN_ODD
                addRect(at.left - 2, at.top - 2, at.right + 2, at.bottom + 2, android.graphics.Path.Direction.CW)
                addRoundRect(at, w * 0.038f, w * 0.038f, android.graphics.Path.Direction.CW)
            }, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        }
        if (turn % 4 == 0) return page
        val out = Bitmap.createBitmap(page, 0, 0, SHEET_W, SHEET_H, Matrix().apply { postRotate(90f * turn) }, true)
        page.recycle()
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
