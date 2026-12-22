package com.bsm.scanner

import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Makes the photo of a page look as if it came from the glass of a printer's scanner: even light,
 * white paper without shadows, dark crisp text, and the colours of stamps, pictures and filled
 * table cells kept. Pure Kotlin on pixels, so it is tested on a computer too.
 */
object PaperScan {
    const val COLOR = 0; const val GRAY = 1; const val BW = 2
    /** Scanner colours at full strength and darker ink: the look a page gets by itself. */
    const val MAGIC = 3

    /** Light falling on the paper, on a grid of [gw] x [gh] cells of [cell] pixels, for red, green and blue. */
    private class Light(val cell: Int, val gw: Int, val gh: Int, val rgb: Array<FloatArray>, val paper: BooleanArray)

    /** Changes [px] ([w] x [h]) in place. [look] is [MAGIC], [COLOR], [GRAY] or [BW]. */
    fun clean(px: IntArray, w: Int, h: Int, look: Int) {
        if (w < 32 || h < 32) return
        val light = light(px, w, h) ?: return
        val (black, white) = levels(px, w, h, light)
        val radius = if (max(w, h) > 2800) 2 else 1
        // the page in bands, one for every processor
        val bands = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        val edge = List(bands + 1) { h * it / bands }
        // rows next to a band as they were before their own band changed them
        val keep = List(bands + 1) { b ->
            val from = max(0, edge[b] - radius); from to px.copyOfRange(from * w, min(h, edge[b] + radius + 1) * w)
        }
        val failed = arrayOfNulls<Throwable>(bands)
        List(bands) { b ->
            thread {
                try {
                    render(px, w, h, light, black, white, radius, look, edge[b], edge[b + 1], keep[b], keep[b + 1])
                } catch (e: Throwable) { failed[b] = e }
            }
        }.forEach { it.join() }
        failed.firstNotNullOfOrNull { it }?.let { throw it }
    }

    /**
     * A card (identity, bank, licence, passport page): the same even light, but its tinted ground, pattern and
     * portrait stay as they are printed, because they are not white paper.
     */
    fun card(px: IntArray, w: Int, h: Int) {
        if (w < 32 || h < 32) return
        val t = light(px, w, h) ?: return
        // the ground of the card in good light: its lightest channel nearly white
        val mean = FloatArray(3) { c -> t.rgb[c].average().toFloat() }
        val top = max(mean[0], max(mean[1], mean[2]))
        if (top < 1f) return
        val goal = FloatArray(3) { mean[it] / top * 246f }
        val row = Array(3) { FloatArray(w) }
        for (y in 0 until h) {
            lightRow(t, y, w, row)
            for (x in 0 until w) {
                val i = y * w + x; val p = px[i]
                val r = ((p shr 16) and 255) * row[0][x] * goal[0]
                val g = ((p shr 8) and 255) * row[1][x] * goal[1]
                val b = (p and 255) * row[2][x] * goal[2]
                val l = (r * 77 + g * 150 + b * 29) / 256
                // darker letters, slightly fuller colours
                val e = l / 255f; val k = if (e < 1f) l * (1 - 0.28f * (1 - e) * (1 - e) * 1.6f) else l
                px[i] = (255 shl 24) or
                    ((k + (r - l) * 1.12f).toInt().coerceIn(0, 255) shl 16) or
                    ((k + (g - l) * 1.12f).toInt().coerceIn(0, 255) shl 8) or
                    (k + (b - l) * 1.12f).toInt().coerceIn(0, 255)
            }
        }
    }

    // ---------------------------------------------------------------- the light on the paper
    private fun light(px: IntArray, w: Int, h: Int): Light? {
        val cell = max(4, max(w, h) / 220)
        val gw = (w + cell - 1) / cell; val gh = (h + cell - 1) / cell
        val n = gw * gh
        val r = FloatArray(n); val g = FloatArray(n); val b = FloatArray(n); val l = FloatArray(n)
        val hist = IntArray(256)
        for (gy in 0 until gh) for (gx in 0 until gw) {
            // the colour of the brighter pixels of the cell: the paper between the letters
            val x0 = gx * cell; val x1 = min(w, x0 + cell); val y0 = gy * cell; val y1 = min(h, y0 + cell)
            hist.fill(0)
            for (y in y0 until y1) for (x in x0 until x1) hist[lum(px[y * w + x])]++
            val want = max(1, (x1 - x0) * (y1 - y0) * 2 / 5)
            var t = 255; var acc = 0
            while (t > 0) { acc += hist[t]; if (acc >= want) break; t-- }
            var sr = 0; var sg = 0; var sb = 0; var c = 0
            for (y in y0 until y1) for (x in x0 until x1) {
                val p = px[y * w + x]
                if (lum(p) >= t) { sr += (p shr 16) and 255; sg += (p shr 8) and 255; sb += p and 255; c++ }
            }
            val i = gy * gw + gx
            r[i] = sr.toFloat() / c; g[i] = sg.toFloat() / c; b[i] = sb.toFloat() / c
            l[i] = (r[i] * 77 + g[i] * 150 + b[i] * 29) / 256
        }
        val paper = paperCells(r, g, b, l, gw, gh) ?: return null
        val rgb = arrayOf(r, g, b).map { spread(it, paper, gw, gh) }.toTypedArray()
        return Light(cell, gw, gh, rgb, paper)
    }

    /**
     * Cells that show bare paper. The light on paper changes slowly from cell to cell, while filled
     * table cells and pictures begin with a jump, so paper is followed from its brightest place.
     */
    private fun paperCells(r: FloatArray, g: FloatArray, b: FloatArray, l: FloatArray, gw: Int, gh: Int): BooleanArray? {
        val n = l.size
        // the tint of the paper: the middle tint of the brighter half of the page
        val half = l.sortedArray()[n / 2]
        val rr = ArrayList<Float>(); val bb = ArrayList<Float>()
        for (i in 0 until n) if (l[i] >= half && l[i] > 20) { rr += r[i] / l[i]; bb += b[i] / l[i] }
        if (rr.size < n / 10) return null
        rr.sort(); bb.sort()
        val tr = rr[rr.size / 2]; val tb = bb[bb.size / 2]
        fun tint(i: Int) = max(abs(r[i] / max(1f, l[i]) - tr), abs(b[i] / max(1f, l[i]) - tb))
        fun likePaper(i: Int) = l[i] > 24 && tint(i) < 0.06f

        val comp = IntArray(n) { -1 }
        val stack = IntArray(n)
        val sizes = ArrayList<Int>(); val sums = ArrayList<Float>()
        for (s in 0 until n) {
            if (comp[s] >= 0 || !likePaper(s)) continue
            val id = sizes.size
            var sp = 0; stack[sp++] = s; comp[s] = id
            var size = 0; var sum = 0f
            while (sp > 0) {
                val p = stack[--sp]; size++; sum += l[p]
                val x = p % gw; val y = p / gw
                for (k in 0 until 4) {
                    val nx = x + DX[k]; val ny = y + DY[k]
                    if (nx < 0 || ny < 0 || nx >= gw || ny >= gh) continue
                    val q = ny * gw + nx
                    if (comp[q] >= 0 || !likePaper(q)) continue
                    if (min(l[p], l[q]) < 0.9f * max(l[p], l[q]) || abs(tint(p) - tint(q)) > 0.05f) continue
                    comp[q] = id; stack[sp++] = q
                }
            }
            sizes += size; sums += sum
        }
        if (sizes.isEmpty()) return null
        // the page itself: large and bright
        val main = sizes.indices.maxByOrNull { sizes[it] * (sums[it] / sizes[it]) }!!
        if (sizes[main] < n * 0.08f) return null
        val paper = BooleanArray(n) { comp[it] == main }
        // other pieces (cut off by a line or a dark band): paper when as bright as the page would be
        // there, or when so large that only a hard shadow explains them
        val around = spread(l, paper, gw, gh)
        val ratio = FloatArray(sizes.size); val tints = FloatArray(sizes.size)
        for (i in 0 until n) if (comp[i] >= 0) { ratio[comp[i]] += l[i] / max(1f, around[i]); tints[comp[i]] += tint(i) }
        for (i in 0 until n) {
            val c = comp[i]
            if (c < 0 || c == main || sizes[c] < 3 || tints[c] > 0.04f * sizes[c]) continue
            val k = ratio[c] / sizes[c]
            if (k > 0.94f || (sizes[c] > n * 0.05f && k > 0.4f)) paper[i] = true
        }
        return paper
    }

    /** Smooth surface through the cells of [v] marked in [ok], carried on under the other cells. */
    private fun spread(v: FloatArray, ok: BooleanArray, gw: Int, gh: Int): FloatArray {
        val out = FloatArray(v.size)
        val done = BooleanArray(v.size)
        var radius = 1
        var left = v.size
        while (left > 0 && radius < 2 * max(gw, gh)) {
            val sum = FloatArray(v.size) { if (ok[it]) v[it] else 0f }
            val wt = FloatArray(v.size) { if (ok[it]) 1f else 0f }
            val a = Inpaint.boxBlur(sum, gw, gh, radius); val k = Inpaint.boxBlur(wt, gw, gh, radius)
            for (i in v.indices) if (!done[i] && k[i] > 0.12f) { out[i] = a[i] / k[i]; done[i] = true; left-- }
            radius *= 2
        }
        if (left > 0) {
            var s = 0f; var c = 0
            for (i in v.indices) if (ok[i]) { s += v[i]; c++ }
            for (i in v.indices) if (!done[i]) out[i] = if (c > 0) s / c else 255f
        }
        // no steps where a wider search took over
        return Inpaint.boxBlur(out, gw, gh, 1)
    }

    // ---------------------------------------------------------------- black and white points
    /** Brightness (paper = 1) that becomes black, and the one from which everything is white paper. */
    private fun levels(px: IntArray, w: Int, h: Int, t: Light): Pair<Float, Float> {
        val hist = IntArray(300)
        val grain = IntArray(300); var grains = 0
        val step = max(1, max(w, h) / 1400)
        val row = Array(3) { FloatArray(w) }
        var total = 0
        for (y in 0 until h step step) {
            lightRow(t, y, w, row)
            val gy = min(t.gh - 1, y / t.cell)
            for (x in 0 until w step step) {
                val c = px[y * w + x]
                val v = (((c shr 16) and 255) * row[0][x] * 77 + ((c shr 8) and 255) * row[1][x] * 150 + (c and 255) * row[2][x] * 29) / 256
                val i = (v * 200).toInt().coerceIn(0, 299)
                hist[i]++; total++
                if (t.paper[gy * t.gw + x / t.cell] && v > 0.8f) { grain[i]++; grains++ }
            }
        }
        // ink: the middle of everything clearly darker than paper, pulled to its dark side
        var dark = 0; for (i in 0 until 120) dark += hist[i]
        var black = 0.25f
        if (dark > total / 2000) {
            var acc = 0; var i = 0
            while (i < 119) { acc += hist[i]; if (acc >= dark * 0.3f) break; i++ }
            black = (i / 200f).coerceIn(0.08f, 0.42f)
        }
        // paper: below its grain, but not so low that pale colours are lost
        var acc = 0; var i = 0
        while (i < 299 && acc < grains * 0.06f) { acc += grain[i]; i++ }
        return black to (i / 200f).coerceIn(0.88f, 0.95f)
    }

    /** 1 / light for every pixel of row [y], so that paper becomes 1. */
    private fun lightRow(t: Light, y: Int, w: Int, out: Array<FloatArray>) {
        val fy = ((y + 0.5f) / t.cell - 0.5f).coerceIn(0f, t.gh - 1f)
        val iy = fy.toInt(); val ay = fy - iy; val iy1 = min(iy + 1, t.gh - 1)
        for (c in 0 until 3) {
            val s = t.rgb[c]; val o = out[c]
            for (x in 0 until w) {
                val fx = ((x + 0.5f) / t.cell - 0.5f).coerceIn(0f, t.gw - 1f)
                val ix = fx.toInt(); val ax = fx - ix; val ix1 = min(ix + 1, t.gw - 1)
                val v = (s[iy * t.gw + ix] * (1 - ax) + s[iy * t.gw + ix1] * ax) * (1 - ay) +
                    (s[iy1 * t.gw + ix] * (1 - ax) + s[iy1 * t.gw + ix1] * ax) * ay
                o[x] = 1f / max(12f, v)
            }
        }
    }

    // ---------------------------------------------------------------- the picture
    private fun smooth(a: Float, b: Float, v: Float): Float {
        val t = ((v - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }

    /**
     * Works through the page row by row with only a few rows in memory: even light, then colour from a
     * soft copy (no colour noise) and brightness from a sharpened one.
     */
    private fun render(px: IntArray, w: Int, h: Int, t: Light, black: Float, white: Float, rad: Int, look: Int,
                       top: Int, bottom: Int, above: Pair<Int, IntArray>, below: Pair<Int, IntArray>) {
        val size = 2 * rad + 1
        // evenly lit rows: red, green, blue
        val ring = Array(size) { Array(3) { FloatArray(w) } }
        val gain = Array(3) { FloatArray(w) }
        fun load(y: Int, to: Array<FloatArray>) {
            lightRow(t, y, w, gain)
            val from = if (y < top) above else if (y >= bottom) below else 0 to px
            val src = from.second; val o = (y - from.first) * w
            for (x in 0 until w) {
                val c = src[o + x]
                to[0][x] = ((c shr 16) and 255) * gain[0][x]
                to[1][x] = ((c shr 8) and 255) * gain[1][x]
                to[2][x] = (c and 255) * gain[2][x]
            }
        }
        val col = Array(3) { FloatArray(w) }   // sums over the rows of the ring
        // a row is read before it is overwritten: the ring always holds the original pixels
        for (k in 0 until size) {
            val y = (top + k - rad).coerceIn(0, h - 1)
            load(y, ring[k])
            for (c in 0 until 3) for (x in 0 until w) col[c][x] += ring[k][c][x]
        }
        val area = 1f / (size * size)
        val soft = FloatArray(3)
        val run = FloatArray(3)
        for (y in top until bottom) {
            val mid = ring[(y - top + rad) % size]
            for (c in 0 until 3) { var s = 0f; for (x in -rad..rad) s += col[c][x.coerceIn(0, w - 1)]; run[c] = s }
            val o = y * w
            for (x in 0 until w) {
                for (c in 0 until 3) soft[c] = run[c] * area
                val xIn = min(w - 1, x + rad + 1); val xOut = max(0, x - rad)
                for (c in 0 until 3) run[c] += col[c][xIn] - col[c][xOut]
                val sl = (soft[0] * 77 + soft[1] * 150 + soft[2] * 29) / 256
                val ml = (mid[0][x] * 77 + mid[1][x] * 150 + mid[2][x] * 29) / 256
                // sharper strokes; bare paper stays soft
                val v = ml + (ml - sl) * 0.9f
                if (look == BW) {
                    val cut = black + (white - black) * 0.74f
                    val s = (smooth(cut - 0.09f, cut + 0.09f, v * 0.7f + sl * 0.3f) * 255).toInt()
                    px[o + x] = (255 shl 24) or (s shl 16) or (s shl 8) or s
                    continue
                }
                val paper = smooth(white - 0.07f, white, sl)        // grain of the paper disappears
                val hi = max(soft[0], max(soft[1], soft[2])); val lo = min(soft[0], min(soft[1], soft[2]))
                val sat = (hi - lo) / max(0.05f, hi)
                // ink becomes black; coloured print keeps its own brightness
                val ink = 1 - smooth(0.12f, 0.35f, sat)
                val floor = black * ink
                var e = ((v - floor) / (white - floor)).coerceIn(0f, 1f)
                e *= 1 - (if (look == MAGIC) 0.45f else 0.25f) * ink * (1 - e)
                // pale colours (marker, filled cells) are not paper
                val bare = paper * (1 - smooth(0.08f, 0.14f, sat))
                e += (1 - e) * bare
                if (look == GRAY) {
                    val s = (e * 255).toInt().coerceIn(0, 255)
                    px[o + x] = (255 shl 24) or (s shl 16) or (s shl 8) or s
                    continue
                }
                // grey stays pure grey, colours come out a little stronger
                val k = smooth(0.07f, 0.20f, sat) * (if (look == MAGIC) 1.4f else 1.12f) * (1 - bare)
                val r = ((e + (soft[0] - sl) * k) * 255).toInt().coerceIn(0, 255)
                val g = ((e + (soft[1] - sl) * k) * 255).toInt().coerceIn(0, 255)
                val b = ((e + (soft[2] - sl) * k) * 255).toInt().coerceIn(0, 255)
                px[o + x] = (255 shl 24) or (r shl 16) or (g shl 8) or b
            }
            // next row: the oldest one leaves the ring
            val old = ring[(y - top) % size]
            for (c in 0 until 3) for (x in 0 until w) col[c][x] -= old[c][x]
            if (y + 1 < bottom) load(min(h - 1, y + rad + 1), old)
            for (c in 0 until 3) for (x in 0 until w) col[c][x] += old[c][x]
        }
    }

    // ---------------------------------------------------------------- straightening
    /**
     * Tilt in degrees of the rows of text on a cleaned page ([px], best about 900 pixels high);
     * turning the page by the negative of it makes the rows level. 0 when it is level or not clear.
     */
    fun tilt(px: IntArray, w: Int, h: Int): Float {
        val xs = ArrayList<Int>()
        val m = max(2, w / 40)
        for (y in m until h - m) for (x in m until w - m) if (lum(px[y * w + x]) < 128 && lum(px[(y - 1) * w + x]) >= 128) xs += y * w + x
        if (xs.size < 200) return 0f
        val every = max(1, xs.size / 30000)
        fun score(deg: Float): Double {
            val a = Math.toRadians(deg.toDouble()); val s = sin(a); val c = cos(a)
            val rows = IntArray(h + w + 2)
            for (i in xs.indices step every) {
                val p = xs[i]
                val r = ((p / w) * c - (p % w) * s + w / 2.0).toInt()
                if (r in rows.indices) rows[r]++
            }
            var sum = 0.0
            for (v in rows) sum += v.toDouble() * v
            return sum
        }
        val level = score(0f)
        var best = 0f; var top = level
        var d = -8f
        while (d <= 8f) { val s = score(d); if (s > top) { top = s; best = d }; d += 0.5f }
        val mid = best
        d = mid - 0.4f
        while (d <= mid + 0.4f) { val s = score(d); if (s > top) { top = s; best = d }; d += 0.1f }
        return if (abs(best) < 0.25f || abs(best) > 7.5f || top < level * 1.15) 0f else best
    }

    /** The size of a cut out page: exactly the shape of A4 when it is nearly that (a tilted phone changes the shape). */
    fun paperSize(w: Int, h: Int): Pair<Int, Int> {
        val a4 = sqrt(2f)
        val k = max(w, h).toFloat() / min(w, h)
        if (abs(k / a4 - 1) > 0.1f) return w to h
        return if (h >= w) w to (w * a4).roundToInt() else (h * a4).roundToInt() to h
    }

    private fun lum(c: Int) = (((c shr 16) and 255) * 77 + ((c shr 8) and 255) * 150 + (c and 255) * 29) shr 8
    private val DX = intArrayOf(1, -1, 0, 0)
    private val DY = intArrayOf(0, 0, 1, -1)
}
