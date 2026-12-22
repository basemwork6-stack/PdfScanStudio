package com.bsm.scanner

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import kotlin.math.max
import kotlin.math.min

/** Image quality enhancement: upscaling, sharpening, auto contrast, document cleanup. */
object Enhance {
    data class Options(
        var scale: Int = 2,            // 1..3
        var sharpen: Int = 1,          // 0 off, 1 light, 2 strong
        var autoContrast: Boolean = true,
        var document: Boolean = false, // whiten paper background, remove shadows
        var grayscale: Boolean = false,
        var blackWhite: Boolean = false,
        var maxSide: Int = 3600,
    )

    fun process(src: Bitmap, o: Options): Bitmap {
        var s = o.scale.toFloat()
        val longest = max(src.width, src.height)
        if (longest * s > o.maxSide) s = max(1f, o.maxSide / longest.toFloat())
        val w = max(1, (src.width * s).toInt()); val h = max(1, (src.height * s).toInt())
        // high quality upscale: step-wise bilinear (each step <= 2x) gives smoother edges
        var cur = src
        while (cur.width < w) {
            val nw = min(w, cur.width * 2); val nh = if (nw == w) h else min(h, cur.height * 2)
            val next = Bitmap.createBitmap(nw, nh, Bitmap.Config.ARGB_8888)
            Canvas(next).drawBitmap(cur, null, android.graphics.Rect(0, 0, nw, nh), Paint(Paint.FILTER_BITMAP_FLAG))
            if (cur !== src) cur.recycle()
            cur = next
        }
        val out = if (cur === src) src.copy(Bitmap.Config.ARGB_8888, true) else cur
        val px = IntArray(w * h)
        out.getPixels(px, 0, w, 0, 0, w, h)

        if (o.document || o.blackWhite) whiten(px, w, h, o.blackWhite)
        if (o.autoContrast && !o.blackWhite) autoContrast(px)
        if (o.sharpen > 0 && !o.blackWhite) sharpen(px, w, h, if (o.sharpen == 1) 0.6f else 1.2f, max(1, (s).toInt()))
        if (o.grayscale && !o.blackWhite) for (i in px.indices) {
            val c = px[i]
            val y = (0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)).toInt()
            px[i] = Color.rgb(y, y, y)
        }
        out.setPixels(px, 0, w, 0, 0, w, h)
        return out
    }

    private fun lum(c: Int) = (Color.red(c) * 77 + Color.green(c) * 150 + Color.blue(c) * 29) shr 8

    private fun autoContrast(px: IntArray) {
        val hist = IntArray(256)
        for (c in px) hist[lum(c)]++
        val n = px.size
        var lo = 0; var acc = 0
        while (lo < 255 && acc + hist[lo] < n * 0.005) { acc += hist[lo]; lo++ }
        var hi = 255; acc = 0
        while (hi > 0 && acc + hist[hi] < n * 0.005) { acc += hist[hi]; hi-- }
        if (hi - lo < 30) return
        val lut = IntArray(256) { (((it - lo) * 255f) / (hi - lo)).toInt().coerceIn(0, 255) }
        for (i in px.indices) {
            val c = px[i]
            px[i] = Color.argb(Color.alpha(c), lut[Color.red(c)], lut[Color.green(c)], lut[Color.blue(c)])
        }
    }

    /** Divide by a large-scale background estimate: removes shadows and makes paper white. */
    private fun whiten(px: IntArray, w: Int, h: Int, bw: Boolean) {
        // background estimate at low resolution (max filter then blur)
        val f = max(1, max(w, h) / 256)
        val sw = (w + f - 1) / f; val sh = (h + f - 1) / f
        val small = FloatArray(sw * sh)
        val paper = IntArray(sw * sh)
        for (y in 0 until sh) for (x in 0 until sw) {
            var m = 0; var mc = 0
            val y1 = min(h, (y + 1) * f); val x1 = min(w, (x + 1) * f)
            var yy = y * f
            while (yy < y1) {
                var xx = x * f
                while (xx < x1) { val c = px[yy * w + xx]; val l = lum(c); if (l > m) { m = l; mc = c }; xx += 2 }
                yy += 2
            }
            small[y * sw + x] = m.toFloat(); paper[y * sw + x] = mc
        }
        // dilate (max) a little to skip text strokes, then blur
        val dil = FloatArray(sw * sh)
        for (y in 0 until sh) for (x in 0 until sw) {
            var m = 0f
            for (dy in -2..2) for (dx in -2..2) {
                val xx = (x + dx).coerceIn(0, sw - 1); val yy = (y + dy).coerceIn(0, sh - 1)
                m = max(m, small[yy * sw + xx])
            }
            dil[y * sw + x] = m
        }
        val bg = Inpaint.boxBlur(dil, sw, sh, 3)
        val cast = paperCast(paper)
        for (y in 0 until h) {
            val fy = ((y + 0.5f) / f - 0.5f).coerceIn(0f, (sh - 1).toFloat())
            val iy = fy.toInt(); val ay = fy - iy; val iy1 = min(iy + 1, sh - 1)
            for (x in 0 until w) {
                val fx = ((x + 0.5f) / f - 0.5f).coerceIn(0f, (sw - 1).toFloat())
                val ix = fx.toInt(); val ax = fx - ix; val ix1 = min(ix + 1, sw - 1)
                val b = (bg[iy * sw + ix] * (1 - ax) + bg[iy * sw + ix1] * ax) * (1 - ay) +
                        (bg[iy1 * sw + ix] * (1 - ax) + bg[iy1 * sw + ix1] * ax) * ay
                val k = 255f / max(40f, b)
                val i = y * w + x
                val c = px[i]
                if (bw) {
                    val v = lum(c) * k
                    val o = if (v > 175) 255 else 0
                    px[i] = Color.rgb(o, o, o)
                } else {
                    var r = Color.red(c) * k * cast[0]; var g = Color.green(c) * k * cast[1]; var bl = Color.blue(c) * k * cast[2]
                    // push near-white paper to pure white
                    if (r > 225 && g > 225 && bl > 225) { r = 255f; g = 255f; bl = 255f }
                    px[i] = Color.rgb(r.toInt().coerceIn(0, 255), g.toInt().coerceIn(0, 255), bl.toInt().coerceIn(0, 255))
                }
            }
        }
    }

    /** Gains for red, green and blue that turn the tint of the paper (warm lamp light) into grey. */
    private fun paperCast(paper: IntArray): FloatArray {
        var r = 0L; var g = 0L; var b = 0L; var l = 0L; var n = 0
        for (c in paper) {
            val hi = max(Color.red(c), max(Color.green(c), Color.blue(c)))
            val lo = min(Color.red(c), min(Color.green(c), Color.blue(c)))
            // strongly coloured areas are print or pictures, not paper
            if (hi < 60 || hi - lo > hi * 0.4f) continue
            r += Color.red(c); g += Color.green(c); b += Color.blue(c); l += lum(c); n++
        }
        if (n < paper.size / 4) return floatArrayOf(1f, 1f, 1f)
        fun gain(v: Long) = (l.toFloat() / max(1L, v)).coerceIn(0.75f, 1.5f)
        return floatArrayOf(gain(r), gain(g), gain(b))
    }

    /** Unsharp mask on luminance (memory friendly), applied equally to R, G and B. */
    private fun sharpen(px: IntArray, w: Int, h: Int, amount: Float, radius: Int) {
        val l = FloatArray(px.size)
        for (i in px.indices) l[i] = lum(px[i]).toFloat()
        val bl = Inpaint.boxBlur(l, w, h, radius)
        for (i in px.indices) {
            val d = (amount * (l[i] - bl[i])).toInt()
            if (d == 0) continue
            val c = px[i]
            px[i] = Color.rgb((Color.red(c) + d).coerceIn(0, 255), (Color.green(c) + d).coerceIn(0, 255), (Color.blue(c) + d).coerceIn(0, 255))
        }
    }
}
