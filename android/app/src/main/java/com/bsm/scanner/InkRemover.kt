package com.bsm.scanner

import kotlin.math.max
import kotlin.math.min

/**
 * Removes handwriting from a photo or scan of a printed sheet and leaves the print.
 *
 * Without a trained model there are two things that tell a pen from print: its colour (blue, red, green ink) and how dark
 * it is (pencil and light pens are paler than the print). Black ink as dark as the print can't be told apart here;
 * the AI eraser is for that. Pure Kotlin on a pixel array, the same steps as app/core/ink.py of the Windows program.
 */
object InkRemover {
    /** Changes [px] (ARGB, [w] x [h]) in place: ink becomes paper. [pencil]: also strokes paler than the print. */
    fun remove(px: IntArray, w: Int, h: Int, pencil: Boolean) {
        val side = max(w, h)
        val bg = Paper(px, w, h)
        // the picture as if on white paper: darkness and colourfulness of every pixel
        val dark = ByteArray(w * h)
        val chroma = ByteArray(w * h)
        val gain = IntArray(3)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x; val c = px[i]
            bg.at(x, y, gain)
            val r = min(255, ((c shr 16) and 255) * 255 / gain[0])
            val g = min(255, ((c shr 8) and 255) * 255 / gain[1])
            val b = min(255, (c and 255) * 255 / gain[2])
            dark[i] = (255 - ((r * 77 + g * 150 + b * 29) shr 8)).toByte()
            chroma[i] = (max(r, max(g, b)) - min(r, min(g, b))).toByte()
        }
        val col = smooth(chroma, w, h)
        fun d(i: Int) = dark[i].toInt() and 255
        fun c(i: Int) = col[i].toInt() and 255

        // answer lines and table borders: long straight runs of printed (not coloured) pixels
        val rules = BooleanArray(w * h)
        val run = max(20, side / 40)
        fun runs(lines: Int, length: Int, at: (Int, Int) -> Int) {
            for (a in 0 until lines) {
                var from = 0
                for (b in 0..length) {
                    val i = if (b < length) at(a, b) else -1
                    if (i >= 0 && d(i) > 26 && c(i) * 100 <= d(i) * 20) continue
                    if (b - from >= run) for (k in from until b) rules[at(a, k)] = true
                    from = b + 1
                }
            }
        }
        runs(h, w) { y, x -> y * w + x }
        runs(w, h) { x, y -> y * w + x }

        // coloured ink: clearly coloured pixels, plus the weaker ones that touch them
        val mark = ByteArray(w * h)
        for (i in mark.indices) {
            val di = d(i); val ci = c(i)
            if (di > 22 && ci > 22 && ci * 100 > di * 14) mark[i] = if (ci > 42 && ci * 100 > di * 23) 2 else 1
        }
        val erase = BooleanArray(w * h)
        val stack = IntArray(w * h)
        val part = IntArray(w * h)
        val minArea = max(6, side * side / 250000)
        components(w, h, stack, part, { mark[it].toInt() != 0 }) { n ->
            var strong = 0
            for (k in 0 until n) if (mark[part[k]].toInt() == 2) strong++
            if (n >= minArea && strong * 5 >= n) for (k in 0 until n) erase[part[k]] = true
        }

        if (pencil) {
            // how dark is each remaining stroke compared with the print of this page?
            val scores = IntArray(256)
            fun score(n: Int): Int {
                var top = 0
                for (k in 0 until n) top = max(top, d(part[k]))
                var s = 0; var m = 0
                for (k in 0 until n) { val v = d(part[k]); if (v * 2 >= top) { s += v; m++ } }
                return s / max(1, m)
            }
            val ink = { i: Int -> !erase[i] && !rules[i] && d(i) > 34 }
            components(w, h, stack, part, ink) { n -> if (n >= minArea) scores[score(n)] += n }
            var total = 0; for (v in scores) total += v
            var print = 255; var acc = 0
            while (print > 0 && acc < total * 0.3f) { acc += scores[print]; print-- }
            val limit = print * 0.68f
            components(w, h, stack, part, ink) { n ->
                if (n >= minArea && score(n) < limit) for (k in 0 until n) erase[part[k]] = true
            }
        }

        // take the soft edge of the strokes too, but not the black print next to them
        repeat(max(2, side / 900)) {
            val grow = erase.copyOf()
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                if (erase[i] || rules[i]) continue
                val near = (x > 0 && erase[i - 1]) || (x < w - 1 && erase[i + 1]) || (y > 0 && erase[i - w]) || (y < h - 1 && erase[i + w])
                if (near && (d(i) < 110 || c(i) * 100 > d(i) * 20)) grow[i] = true
            }
            grow.copyInto(erase)
        }
        val blank = Paper(px, w, h) { d(it) < 26 && !erase[it] }
        for (i in px.indices) if (erase[i]) {
            blank.at(i % w, i / w, gain)
            px[i] = (0xFF shl 24) or (gain[0] shl 16) or (gain[1] shl 8) or gain[2]
        }
    }

    /** Average over 3 x 3 pixels: the coloured fringes of black print in a JPEG cancel out. */
    private fun smooth(a: ByteArray, w: Int, h: Int): ByteArray {
        val o = a.copyOf()
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            var s = 0
            for (dy in -w..w step w) s += (a[i + dy - 1].toInt() and 255) + (a[i + dy].toInt() and 255) + (a[i + dy + 1].toInt() and 255)
            o[i] = (s / 9).toByte()
        }
        return o
    }

    /** Calls [each] with the size of every 8-connected group of pixels for which [on] holds; its pixels are in [part]. */
    private inline fun components(w: Int, h: Int, stack: IntArray, part: IntArray, on: (Int) -> Boolean, each: (Int) -> Unit) {
        val seen = BooleanArray(w * h)
        for (s in seen.indices) {
            if (seen[s]) continue
            seen[s] = true
            if (!on(s)) continue
            var sp = 0; var n = 0
            stack[sp++] = s
            while (sp > 0) {
                val p = stack[--sp]; part[n++] = p
                val x = p % w; val y = p / w
                for (yy in max(0, y - 1)..min(h - 1, y + 1)) for (xx in max(0, x - 1)..min(w - 1, x + 1)) {
                    val q = yy * w + xx
                    if (!seen[q]) { seen[q] = true; if (on(q)) stack[sp++] = q }
                }
            }
            each(n)
        }
    }

    /**
     * The colour of the paper at every place (light and shadow included), without the writing on it: the brightest
     * colour around, or the average of the pixels known to be [bare] paper.
     */
    private class Paper(px: IntArray, private val w: Int, private val h: Int, bare: ((Int) -> Boolean)? = null) {
        private val f = max(1, max(w, h) / 200)
        private val sw = (w + f - 1) / f
        private val sh = (h + f - 1) / f
        private val ch: Array<FloatArray>

        init {
            ch = if (bare != null) average(px, bare) else Array(3) { k ->
                val shift = 16 - 8 * k
                val small = FloatArray(sw * sh)
                for (y in 0 until sh) for (x in 0 until sw) {
                    var m = 0
                    var yy = y * f
                    while (yy < min(h, (y + 1) * f)) {
                        var xx = x * f
                        while (xx < min(w, (x + 1) * f)) { m = max(m, (px[yy * w + xx] shr shift) and 255); xx += 2 }
                        yy += 2
                    }
                    small[y * sw + x] = m.toFloat()
                }
                blur(widen(small))
            }
        }

        private fun average(px: IntArray, bare: (Int) -> Boolean): Array<FloatArray> {
            val weight = FloatArray(sw * sh)
            val sum = Array(3) { FloatArray(sw * sh) }
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                if (!bare(i)) continue
                val s = (y / f) * sw + x / f; val c = px[i]
                weight[s] += 1f
                sum[0][s] += ((c shr 16) and 255).toFloat(); sum[1][s] += ((c shr 8) and 255).toFloat(); sum[2][s] += (c and 255).toFloat()
            }
            val n = blur(weight)
            return Array(3) { k -> blur(sum[k]).also { a -> for (i in a.indices) a[i] = if (n[i] > 0.01f) a[i] / n[i] else 255f } }
        }

        private fun widen(a: FloatArray) = FloatArray(a.size) { i ->
            val x = i % sw; val y = i / sw
            var m = 0f
            for (yy in max(0, y - 2)..min(sh - 1, y + 2)) for (xx in max(0, x - 2)..min(sw - 1, x + 2)) m = max(m, a[yy * sw + xx])
            m
        }

        private fun blur(a: FloatArray) = FloatArray(a.size) { i ->
            val x = i % sw; val y = i / sw
            var s = 0f; var n = 0
            for (yy in max(0, y - 3)..min(sh - 1, y + 3)) for (xx in max(0, x - 3)..min(sw - 1, x + 3)) { s += a[yy * sw + xx]; n++ }
            s / n
        }

        fun at(x: Int, y: Int, out: IntArray) {
            val fx = ((x + 0.5f) / f - 0.5f).coerceIn(0f, sw - 1f); val fy = ((y + 0.5f) / f - 0.5f).coerceIn(0f, sh - 1f)
            val ix = fx.toInt(); val iy = fy.toInt()
            val ax = fx - ix; val ay = fy - iy
            val jx = min(ix + 1, sw - 1); val jy = min(iy + 1, sh - 1)
            for (k in 0..2) {
                val c = ch[k]
                val v = (c[iy * sw + ix] * (1 - ax) + c[iy * sw + jx] * ax) * (1 - ay) + (c[jy * sw + ix] * (1 - ax) + c[jy * sw + jx] * ax) * ay
                out[k] = v.toInt().coerceIn(40, 255)
            }
        }
    }
}
