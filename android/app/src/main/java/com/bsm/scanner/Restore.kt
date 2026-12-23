package com.bsm.scanner

import kotlin.math.abs
import kotlin.math.cbrt
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Brings an old photograph back: scratches and specks, faded or yellowed colours, grain. Pure Kotlin on pixels.
 * Colours for a black and white photograph come from a trained model, see [Colorize].
 */
object Restore {
    /** Pixels that belong to light scratches and dust. Only clear ones: too much would take eyes and hair along, the brush does the rest. */
    fun marks(px: IntArray, w: Int, h: Int): BooleanArray {
        val l = FloatArray(w * h) { lum(px[it]) }
        val soft = Inpaint.boxBlur(l, w, h, 1)
        val r = max(3, max(w, h) / 220)
        // a thin mark is gone from the picture after opening
        val light = lowHigh(soft, w, h, r, true)
        // how lively the picture is here: among hair, leaves and cloth a mark has to stand out more. The marks themselves don't count
        val rough = Inpaint.boxBlur(FloatArray(w * h) { min(5f, abs(l[it] - soft[it])) }, w, h, r * 4)
        val out = BooleanArray(w * h)
        // a scratch goes on in one direction, texture does not: the mean along a short line, in the best of 16 directions
        val half = max(9, max(w, h) / 45)
        val need = 10f; val per = 2f
        // where the picture is scratched off, the white paper shows: only marks about as light as the lightest places count.
        // Dark folds are left to the brush, they look too much like hair, eyes and eyebrows
        val hist = IntArray(256); for (v in l) hist[v.toInt().coerceIn(0, 255)]++
        var white = 255; var sum = 0
        while (white > 0) { sum += hist[white]; if (sum > w * h / 200) break; white-- }
        val pale = white * 0.84f
        val hat = FloatArray(w * h) { i -> if (soft[i] < pale * 0.94f) 0f else (soft[i] - light[i]).coerceIn(0f, 40f) }
        val along = along(hat, w, h, half)
        for (i in out.indices) {
            val t = need + rough[i] * per
            if (along[i] > t && hat[i] > t * 0.7f) out[i] = true
        }
        // short pieces belong to the picture
        val short = half * 2.2f
        pieces(FloatArray(w * h) { if (out[it]) 1f else 0f }, w, h) { list, n, len, _ ->
            if (len < short) for (j in 0 until n) out[list[j]] = false
        }
        // specks of dust: small, round and alone
        pieces(FloatArray(w * h) { i -> if (out[i]) 0f else hat[i] - (need + 1f + rough[i] * per) }, w, h) { list, n, len, near ->
            if (n in 4..(r * r * 4) && len < r * 3.4f && !near) for (j in 0 until n) out[list[j]] = true
        }
        return out
    }

    /** The highest mean of [a] on a line of 2[half] + 1 pixels through every pixel, of 16 directions. */
    private fun along(a: FloatArray, w: Int, h: Int, half: Int): FloatArray {
        val best = FloatArray(w * h)
        for (d in 0 until 16) {
            val t = Math.PI * d / 16; val c = kotlin.math.cos(t); val s = kotlin.math.sin(t)
            val ox = IntArray(2 * half + 1) { Math.round((it - half) * c).toInt() }
            val oy = IntArray(2 * half + 1) { Math.round((it - half) * s).toInt() }
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                if (a[i] < 3f) continue
                var sum = 0f; var n = 0
                for (k in ox.indices) {
                    val xx = x + ox[k]; val yy = y + oy[k]
                    if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue
                    sum += a[yy * w + xx]; n++
                }
                if (n > half && sum / n > best[i]) best[i] = sum / n
            }
        }
        return best
    }

    /** Even colours without a cast, clear light and dark, less grain, crisp. Changes [px]. [level] 0..1. */
    fun freshen(px: IntArray, w: Int, h: Int, level: Float) {
        val n = w * h
        // faded: every channel uses only a part of its range, and an old print another part for every colour
        val ends = Array(3) { c -> range(px, 16 - 8 * c) }
        val lo = ends.map { it.first }.average().toFloat(); val hi = ends.map { it.second }.average().toFloat()
        val lut = Array(3) { c ->
            val (a, b) = ends[c]
            // mostly each colour by itself (takes the yellow away), partly all alike (keeps a warm evening warm)
            val from = a * 0.75f + lo * 0.25f; val to = max(from + 40f, b * 0.75f + hi * 0.25f)
            IntArray(256) { v -> (v + ((v - from) * 250f / (to - from) + 3f - v) * level).toInt().coerceIn(0, 255) }
        }
        for (i in 0 until n) { val c = px[i]; px[i] = rgb(lut[0][(c shr 16) and 255], lut[1][(c shr 8) and 255], lut[2][c and 255]) }

        val l = FloatArray(n) { lum(px[it]) }
        // grain: smooth where there are no edges
        val noise = grain(l, w, h)
        val eps = (noise * noise * 2.2f + 2f) * (0.4f + level)
        val calm = guided(l, w, h, max(2, max(w, h) / 700), eps)
        val local = Inpaint.boxBlur(calm, w, h, max(8, max(w, h) / 18))
        val fine = Inpaint.boxBlur(calm, w, h, max(1, max(w, h) / 1200))
        for (i in 0 until n) {
            // clearer light in every part of the picture, then the edges
            var v = calm[i] + (calm[i] - local[i]) * 0.22f * level + (calm[i] - fine[i]).coerceIn(-14f, 14f) * 0.9f * level
            v = v.coerceIn(0f, 255f)
            val d = v - l[i]; val c = px[i]
            val rr = ((c shr 16) and 255) + d; val g = ((c shr 8) and 255) + d; val b = (c and 255) + d
            px[i] = rgb(rr.toInt().coerceIn(0, 255), g.toInt().coerceIn(0, 255), b.toInt().coerceIn(0, 255))
        }
    }

    private fun lum(c: Int) = ((c shr 16) and 255) * 0.299f + ((c shr 8) and 255) * 0.587f + (c and 255) * 0.114f
    private fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    private fun range(px: IntArray, shift: Int): Pair<Int, Int> {
        val hist = IntArray(256); for (c in px) hist[(c shr shift) and 255]++
        val cut = px.size * 0.004f
        var a = 0; var s = 0f; while (a < 200) { s += hist[a]; if (s > cut) break; a++ }
        var b = 255; s = 0f; while (b > a + 40) { s += hist[b]; if (s > cut) break; b-- }
        return a to max(b, min(255, a + 40))
    }

    /** Typical grain: the middle one of the small differences between neighbours. */
    private fun grain(l: FloatArray, w: Int, h: Int): Float {
        val hist = IntArray(256); var n = 0
        for (y in 1 until h - 1 step 2) for (x in 1 until w - 1 step 2) {
            val i = y * w + x
            val v = abs(4 * l[i] - 2 * (l[i - 1] + l[i + 1] + l[i - w] + l[i + w]) + l[i - w - 1] + l[i - w + 1] + l[i + w - 1] + l[i + w + 1]) / 6f
            hist[min(255, (v * 8).toInt())]++; n++
        }
        var s = 0; for (i in 0..255) { s += hist[i]; if (s * 2 >= n) return i / 8f * 1.48f }
        return 8f
    }

    /** Edge keeping smoothing: a straight line fitted to the light around every pixel. */
    private fun guided(l: FloatArray, w: Int, h: Int, r: Int, eps: Float): FloatArray {
        val m = Inpaint.boxBlur(l, w, h, r)
        val q = Inpaint.boxBlur(FloatArray(l.size) { l[it] * l[it] }, w, h, r)
        val a = FloatArray(l.size) { val v = max(0f, q[it] - m[it] * m[it]); v / (v + eps) }
        val b = FloatArray(l.size) { m[it] * (1 - a[it]) }
        val ma = Inpaint.boxBlur(a, w, h, 1); val mb = Inpaint.boxBlur(b, w, h, 1)
        return FloatArray(l.size) { ma[it] * l[it] + mb[it] }
    }

    /** Opening ([open]) or closing with a square of 2[r] + 1. */
    private fun lowHigh(a: FloatArray, w: Int, h: Int, r: Int, open: Boolean) = slide(slide(a, w, h, r, !open), w, h, r, open)

    /** Highest ([high]) or lowest value in a square of 2[r] + 1 around every pixel. */
    private fun slide(a: FloatArray, w: Int, h: Int, r: Int, high: Boolean): FloatArray {
        val t = FloatArray(w * h); val o = FloatArray(w * h)
        val q = IntArray(max(w, h) + 1)
        fun line(from: FloatArray, to: FloatArray, start: Int, step: Int, n: Int) {
            var head = 0; var tail = 0
            for (i in 0 until n + r) {
                if (i < n) {
                    val v = from[start + i * step]
                    while (tail > head && (if (high) from[start + q[tail - 1] * step] <= v else from[start + q[tail - 1] * step] >= v)) tail--
                    q[tail++] = i
                }
                val c = i - r
                if (c < 0) continue
                while (q[head] < c - r) head++
                to[start + c * step] = from[start + q[head] * step]
            }
        }
        for (y in 0 until h) line(a, t, y * w, 1, w)
        for (x in 0 until w) line(t, o, x, w, h)
        return o
    }

    /** Groups of touching pixels above 0: their list, number, length across, and whether others lie close by. */
    private inline fun pieces(over: FloatArray, w: Int, h: Int, each: (IntArray, Int, Float, Boolean) -> Unit) {
        val seen = BooleanArray(w * h); val list = IntArray(w * h)
        for (s in over.indices) {
            if (seen[s] || over[s] <= 0f) continue
            var head = 0; var n = 0
            var x0 = w; var x1 = 0; var y0 = h; var y1 = 0
            list[n++] = s; seen[s] = true
            while (head < n) {
                val p = list[head++]; val x = p % w; val y = p / w
                if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
                for (yy in max(0, y - 1)..min(h - 1, y + 1)) for (xx in max(0, x - 1)..min(w - 1, x + 1)) {
                    val q = yy * w + xx
                    if (!seen[q] && over[q] > 0f) { seen[q] = true; list[n++] = q }
                }
            }
            val dx = x1 - x0 + 1f; val dy = y1 - y0 + 1f
            var near = false
            if (n < 200) {
                val m = 8; var others = 0
                for (yy in max(0, y0 - m)..min(h - 1, y1 + m)) for (xx in max(0, x0 - m)..min(w - 1, x1 + m)) if (over[yy * w + xx] > 0f) others++
                near = others > n + 6
            }
            each(list, n, kotlin.math.sqrt(dx * dx + dy * dy), near)
        }
    }

    // ---------------------------------------------------------------- colours of the model
    /** Lightness (0..100) of a colour. */
    fun lightness(c: Int): Float {
        val y = 0.2126729f * linear((c shr 16) and 255) + 0.7151522f * linear((c shr 8) and 255) + 0.0721750f * linear(c and 255)
        return if (y > 0.008856f) 116f * cbrt(y) - 16f else 903.3f * y
    }

    /** The colour of lightness [l] with the colour parts [a] and [b] (CIE Lab, daylight). */
    fun fromLab(l: Float, a: Float, b: Float): Int {
        val fy = (l + 16f) / 116f; val fx = fy + a / 500f; val fz = fy - b / 200f
        fun back(t: Float) = if (t > 0.206893f) t * t * t else (t - 16f / 116f) / 7.787f
        val x = 0.95047f * back(fx); val y = back(fy); val z = 1.08883f * back(max(0f, fz))
        return rgb(gamma(3.2404542f * x - 1.5371385f * y - 0.4985314f * z), gamma(-0.9692660f * x + 1.8760108f * y + 0.0415560f * z),
            gamma(0.0556434f * x - 0.2040259f * y + 1.0572252f * z))
    }

    private val lin = FloatArray(256) { val v = it / 255f; if (v > 0.04045f) ((v + 0.055f) / 1.055f).pow(2.4f) else v / 12.92f }
    private fun linear(v: Int) = lin[v]
    private val gam = IntArray(4097) { val v = it / 4096f; ((if (v > 0.0031308f) 1.055f * v.pow(1 / 2.4f) - 0.055f else 12.92f * v) * 255f + 0.5f).toInt().coerceIn(0, 255) }
    private fun gamma(v: Float) = gam[(v * 4096f).toInt().coerceIn(0, 4096)]
}
