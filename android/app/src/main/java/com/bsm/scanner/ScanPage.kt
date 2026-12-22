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

    /**
     * A page found on a photo: its [corners] there, its outline as four [sides] (top, right, bottom, left, clockwise,
     * points x, y from one corner to the next), and when it is bent the [mesh] on a copy [scale] times as large as the photo.
     */
    class Found(val corners: FloatArray?, val sides: List<FloatArray>?, val mesh: Unwarp.Mesh?, val scale: Float) {
        internal fun times(k: Float) = Found(corners?.let { c -> FloatArray(8) { c[it] * k } }, sides?.map { s -> FloatArray(s.size) { s[it] * k } }, mesh, scale / k)
    }
    /** The four sides between the corners [q], without a bend. */
    fun straight(q: FloatArray) = List(4) { val b = (it + 1) % 4; floatArrayOf(q[2 * it], q[2 * it + 1], q[2 * b], q[2 * b + 1]) }

    /** The last page that was looked for: its photo is shown first and then worked on in full size. */
    private var last: Pair<String, Found>? = null

    /**
     * Looks for the page on [b], by the curves of its edges, rows and lines. [byHand]: the outline the user has put
     * on it, as [Found.sides]. The result is kept under the name [key], for a copy of the photo in any size.
     */
    @Synchronized fun find(b: Bitmap, byHand: List<FloatArray>? = null, key: String? = null): Found {
        val size = max(b.width, b.height).toFloat()
        last?.let { (name, f) -> if (key != null && name == key) return f.times(size) }
        var mesh: Unwarp.Mesh? = null; var sheet: Unwarp.Sheet? = null
        var sides = byHand; var q = byHand?.let { s -> FloatArray(8) { s[it / 2][it % 2] } }
        val k = minOf(1f, 1600f / size)
        val w = max(1, (b.width * k).toInt()); val h = max(1, (b.height * k).toInt())
        try {
            val sm = scaled(b, w, h)
            val px = IntArray(w * h); sm.getPixels(px, 0, w, 0, 0, w, h)
            if (sm !== b) sm.recycle()
            sheet = Unwarp.outline(px, w, h)
            if (byHand == null) {
                // what follows the edges knows the sheet better than four straight lines do
                sides = sheet?.frame?.map { s -> FloatArray(s.size) { (s[it] / k).coerceIn(0f, (if (it % 2 == 0) b.width else b.height).toFloat()) } }
                q = sides?.let { s -> FloatArray(8) { s[it / 2][it % 2] } } ?: corners(b)
                if (sides == null) sides = q?.let(::straight)
            } else if (sheet?.frame?.withIndex()?.all { (i, s) -> kotlin.math.hypot(s[0] / k - byHand[i][0], s[1] / k - byHand[i][1]) < 0.007f * size } != true) {
                // it was moved: the page is what the user has drawn
                sheet = if (byHand.all { it.size > 4 }) Unwarp.sheet(byHand.map { s -> FloatArray(s.size) { s[it] * k } }, w, h) else null
            }
            // a flat sheet is cut out by its corners alone
            mesh = Unwarp.find(px, w, h, q?.let { c -> FloatArray(8) { c[it] * k } }, sheet)?.takeIf { it.bend > (if (q != null) 0.004f else 0.006f) || sheet?.open == true }
        } catch (e: Throwable) { android.util.Log.e("BSM", "unwarp", e) }
        val f = Found(q, sides, mesh, k)
        if (key != null) last = key to f.times(1 / size)
        return f
    }

    /** The page [f] of the photo [b], flat and straight, or null when there is none. [paper]: nearly A4 becomes exactly A4. */
    fun page(b: Bitmap, f: Found, paper: Boolean = true): Bitmap? {
        val m = f.mesh ?: return f.corners?.let { cut(b, it, paper) }
        // as large as its longest row on the photo
        var long = 0f
        for (j in 0 until m.ny) {
            var l = 0f
            for (i in 0 until m.nx - 1) { val a = 2 * (j * m.nx + i); l += kotlin.math.hypot(m.at[a + 2] - m.at[a], m.at[a + 3] - m.at[a + 1]) }
            long = max(long, l / f.scale)
        }
        val (pw, ph) = (long.roundToInt() to (long * m.ratio).roundToInt()).let { (w, h) -> if (paper && m.edges) PaperScan.paperSize(w, h) else w to h }
        if (pw < 200 || ph < 200) return null
        val k = minOf(1f, PAGE / max(pw, ph).toFloat())
        val ow = (pw * k).roundToInt(); val oh = (ph * k).roundToInt()
        val out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        val rows = 32
        m.paper.fill(-1f); m.blank = 0; m.top = -1
        val done = IntArray(ow * rows); val line = IntArray(ow)
        var part = IntArray(0)
        var y = 0
        while (y < oh) {
            // only the strip of the photo that these rows come from
            val n = minOf(rows, oh - y)
            val from = ((y.toFloat() / oh) * (m.ny - 1)).toInt(); val to = minOf(m.ny - 1, (((y + n).toFloat() / oh) * (m.ny - 1)).toInt() + 1)
            var lo = Float.MAX_VALUE; var hi = -Float.MAX_VALUE
            for (i in from * m.nx until (to + 1) * m.nx) { val v = m.at[2 * i + 1] / f.scale; lo = minOf(lo, v); hi = max(hi, v) }
            val top = (lo.toInt() - 3).coerceIn(0, b.height - 1); val end = (hi.toInt() + 4).coerceIn(top + 1, b.height)
            val w = b.width
            if (part.size < w * (end - top)) part = IntArray(w * (end - top))
            b.getPixels(part, 0, w, 0, top, w, end - top)
            val strip = part
            for (r in 0 until n) {
                Unwarp.row(m, 1 / f.scale, { u, v -> strip[(v - top) * w + u] }, w, b.height, ow, oh, y + r, line)
                line.copyInto(done, r * ow)
            }
            out.setPixels(done, 0, ow, 0, y, ow, n)
            y += n
        }
        if (m.blank > 0) Canvas(out).drawRect(0f, 0f, ow.toFloat(), m.blank.toFloat(), Paint().apply { color = m.top })
        return out
    }

    /** The page alone, flat and straight, with the light and colours of the photo. Recycles [b] when it is not the result. */
    fun flat(b: Bitmap, key: String? = null): Bitmap {
        val page = page(b, find(b, key = key))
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
