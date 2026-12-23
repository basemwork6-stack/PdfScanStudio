package com.bsm.scanner

import kotlin.math.max
import kotlin.math.min

/** Lifts a signature (or a stamp) off the paper it was photographed on. Pure Kotlin on pixels. */
object InkCut {
    /** The ink on a transparent ground, cut close to it. */
    class Cut(val px: IntArray, val w: Int, val h: Int)

    /** [color]: colour of the result, or null for the ink's own. Returns null when there is no writing. */
    fun cut(px: IntArray, w: Int, h: Int, color: Int? = null): Cut? {
        // light of the paper around every place: the brightest nearby, evened out
        val f = max(1, max(w, h) / 160)
        val sw = (w + f - 1) / f; val sh = (h + f - 1) / f
        val ground = Array(3) { FloatArray(sw * sh) }
        for (c in 0..2) {
            val shift = 16 - 8 * c
            val a = FloatArray(sw * sh)
            for (y in 0 until sh) for (x in 0 until sw) {
                var m = 0
                for (yy in y * f until min(h, (y + 1) * f)) for (xx in x * f until min(w, (x + 1) * f)) m = max(m, (px[yy * w + xx] shr shift) and 255)
                a[y * sw + x] = m.toFloat()
            }
            val wide = FloatArray(sw * sh) { i ->
                val x = i % sw; val y = i / sw; var m = 0f
                for (yy in max(0, y - 3)..min(sh - 1, y + 3)) for (xx in max(0, x - 3)..min(sw - 1, x + 3)) m = max(m, a[yy * sw + xx])
                m
            }
            Inpaint.boxBlur(wide, sw, sh, 3).copyInto(ground[c])
        }
        val dark = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val g = min(sh - 1, y / f) * sw + min(sw - 1, x / f); val c = px[y * w + x]
            // the darkest channel: blue ink is as strong as black
            val r = ((c shr 16) and 255) / max(30f, ground[0][g]); val gr = ((c shr 8) and 255) / max(30f, ground[1][g]); val b = (c and 255) / max(30f, ground[2][g])
            dark[y * w + x] = (1f - min(r, min(gr, b))).coerceIn(0f, 1f)
        }
        // how dark the pen is on this picture, and the grain of the paper
        val hist = IntArray(256); for (v in dark) hist[(v * 255).toInt()]++
        fun part(p: Float): Float { var n = 0L; for (i in 255 downTo 0) { n += hist[i]; if (n >= p * dark.size) return i / 255f }; return 0f }
        val pen = part(0.004f)
        val grain = part(0.5f)
        if (pen < 0.18f || pen < grain * 2.2f) return null
        val lo = max(grain * 1.8f, pen * 0.28f); val hi = max(lo + 0.06f, pen * 0.62f)

        // strokes only: no dust, and nothing that comes in from the edge (a shadow, the end of the sheet)
        val seen = BooleanArray(w * h); val stack = IntArray(w * h); val list = IntArray(w * h)
        val keep = BooleanArray(w * h)
        val least = max(10, w * h / 40000)
        var x0 = w; var y0 = h; var x1 = -1; var y1 = -1
        for (s in dark.indices) {
            if (seen[s] || dark[s] < lo) continue
            var sp = 0; var n = 0; var top = 0f; var rim = 0
            var ax = w; var ay = h; var bx = 0; var by = 0
            stack[sp++] = s; seen[s] = true
            while (sp > 0) {
                val p = stack[--sp]; list[n++] = p
                val x = p % w; val y = p / w
                if (dark[p] > top) top = dark[p]
                if (x <= 1 || y <= 1 || x >= w - 2 || y >= h - 2) rim++
                if (x < ax) ax = x; if (x > bx) bx = x; if (y < ay) ay = y; if (y > by) by = y
                for (yy in max(0, y - 1)..min(h - 1, y + 1)) for (xx in max(0, x - 1)..min(w - 1, x + 1)) {
                    val q = yy * w + xx
                    if (!seen[q] && dark[q] >= lo) { seen[q] = true; stack[sp++] = q }
                }
            }
            if (n < least || top < hi || rim > 6) continue
            // the printed line to sign on
            if (by - ay < h / 60 + 3 && bx - ax > w * 0.3f) continue
            for (k in 0 until n) keep[list[k]] = true
            x0 = min(x0, ax); y0 = min(y0, ay); x1 = max(x1, bx); y1 = max(y1, by)
        }
        if (x1 < 0) return null
        val pad = max(4, max(w, h) / 150)
        x0 = max(0, x0 - pad); y0 = max(0, y0 - pad); x1 = min(w - 1, x1 + pad); y1 = min(h - 1, y1 + pad)
        val cw = x1 - x0 + 1; val ch = y1 - y0 + 1
        val out = IntArray(cw * ch)
        for (y in 0 until ch) for (x in 0 until cw) {
            val i = (y + y0) * w + x + x0
            if (!keep[i]) continue
            val a = ((dark[i] - lo) / (hi - lo)).coerceIn(0f, 1f)
            val rgb = if (color != null) color and 0xFFFFFF else {
                // the ink without the paper that shines through its edge
                val g = min(sh - 1, (y + y0) / f) * sw + min(sw - 1, (x + x0) / f); val c = px[i]
                fun ink(shift: Int, k: Int): Int {
                    val v = ((c shr shift) and 255) * 255f / max(30f, ground[k][g])
                    return ((v - 255f * (1 - a)) / max(0.25f, a)).toInt().coerceIn(0, 255)
                }
                (ink(16, 0) shl 16) or (ink(8, 1) shl 8) or ink(0, 2)
            }
            out[y * cw + x] = ((a * 255).toInt() shl 24) or rgb
        }
        return Cut(out, cw, ch)
    }
}
