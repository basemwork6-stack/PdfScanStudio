package com.bsm.scanner

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Cards and the data page of a passport: where they lie on a photo, and how they look evenly lit and sharp.
 * Unlike a sheet of paper a card may be darker than the table, has coloured bands and a portrait, but its
 * shape is known. Pure Kotlin on pixels, so it is tested on a computer too.
 */
object CardScan {
    /** [quad]: corners clockwise from the top left. [sure]: all four sides are clearly seen and the shape fits. */
    class Found(val quad: FloatArray, val sure: Boolean)

    /** A straight line x * [nx] + y * [ny] = [d]. */
    private class Line(val nx: Float, val ny: Float, val d: Float)

    /**
     * Looks for a card of the shape [ratio] (width / height, lying) on a small photo [px] ([w] x [h], 400 to 600 pixels).
     * [cx], [cy], [focal]: the middle and the focal length of the whole photo in these pixels, for the shape of a card
     * seen at an angle.
     */
    fun find(px: IntArray, w: Int, h: Int, ratio: Float, cx: Float = w / 2f, cy: Float = h / 2f, focal: Float = 0.77f * max(w, h)): Found? {
        if (w < 80 || h < 80) return null
        // edges in any of the three colours: a blue card on a brown table can be as bright as the table
        val mag = FloatArray(w * h); val gx = FloatArray(w * h); val gy = FloatArray(w * h)
        for (c in 0 until 3) {
            val v = Inpaint.boxBlur(FloatArray(w * h) { ln(((px[it] shr (8 * c)) and 255) + 12f) }, w, h, 1)
            for (y in 1 until h - 1) for (x in 1 until w - 1) {
                val i = y * w + x
                val a = v[i + 1] - v[i - 1]; val b = v[i + w] - v[i - w]; val m = hypot(a, b)
                if (m > mag[i]) { mag[i] = m; gx[i] = a; gy[i] = b }
            }
        }
        // the grain of the table must not count as an edge
        val sorted = mag.copyOf().also { it.sort() }
        val least = max(0.03f, sorted[(sorted.size * 0.72f).toInt()] * 0.9f)
        val pts = ArrayList<Int>()
        for (y in 2 until h - 2) for (x in 2 until w - 2) {
            val i = y * w + x
            if (mag[i] < least) continue
            val k = if (abs(gx[i]) > abs(gy[i])) 1 else w
            if (mag[i] >= mag[i - k] && mag[i] > mag[i + k]) pts += i
        }
        if (pts.size < 100) return null

        val lying = lines(pts, gx, gy, mag, w, h, across = false); val upright = lines(pts, gx, gy, mag, w, h, across = true)
        if (lying.size < 2 || upright.size < 2) return null

        // distance of every pixel to an edge that runs the same way: 0 none, 1 lying, 2 upright, 3 both
        val near = ByteArray(w * h)
        for (p in pts) {
            val bit = (if (abs(gy[p]) > 0.8f * abs(gx[p])) 1 else 0) or (if (abs(gx[p]) > 0.8f * abs(gy[p])) 2 else 0)
            for (dy in -1..1) for (dx in -1..1) { val q = p + dy * w + dx; near[q] = (near[q].toInt() or bit).toByte() }
        }
        fun seen(x0: Float, y0: Float, x1: Float, y1: Float, bit: Int): Float {
            // the rounded corners are left out
            val n = 48; var hit = 0; var gap = 0; var worst = 0
            for (i in 0 until n) {
                val t = 0.07f + 0.86f * i / (n - 1)
                val x = (x0 + (x1 - x0) * t + 0.5f).toInt(); val y = (y0 + (y1 - y0) * t + 0.5f).toInt()
                if (x in 0 until w && y in 0 until h && near[y * w + x].toInt() and bit != 0) { hit++; gap = 0 } else { gap++; worst = max(worst, gap) }
            }
            // a finger hides one piece; many small holes are only grain
            return hit.toFloat() / n - 0.15f * worst / n
        }
        fun cross(a: Line, b: Line): FloatArray? {
            val det = a.nx * b.ny - a.ny * b.nx
            if (abs(det) < 0.5f) return null
            return floatArrayOf((a.d * b.ny - b.d * a.ny) / det, (a.nx * b.d - b.nx * a.d) / det)
        }
        val slack = 0.03f * max(w, h)
        fun inside(p: FloatArray) = p[0] > -slack && p[1] > -slack && p[0] < w + slack && p[1] < h + slack
        var best: FloatArray? = null; var top = 0f; var weakest = 0f; var off = 1f
        for (t in lying) for (b in lying) {
            if (b.d * b.ny - t.d * t.ny < h * 0.12f) continue
            for (l in upright) {
                val tl = cross(t, l) ?: continue; if (!inside(tl)) continue
                val bl = cross(b, l) ?: continue; if (!inside(bl)) continue
                val lf = seen(tl[0], tl[1], bl[0], bl[1], 2); if (lf < 0.25f) continue
                for (r in upright) {
                    if (r.d * r.nx - l.d * l.nx < w * 0.2f) continue
                    val tr = cross(t, r) ?: continue; if (!inside(tr)) continue
                    val br = cross(b, r) ?: continue; if (!inside(br)) continue
                    val q = floatArrayOf(tl[0], tl[1], tr[0], tr[1], br[0], br[1], bl[0], bl[1])
                    val part = area(q) / (w * h)
                    if (part < 0.08f) continue
                    val e = abs(ln(shape(q, cx, cy, focal) / ratio))
                    if (e > 0.2f) continue
                    val rt = seen(tr[0], tr[1], br[0], br[1], 2); if (rt < 0.25f) continue
                    val up = seen(tl[0], tl[1], tr[0], tr[1], 1); if (up < 0.25f) continue
                    val dn = seen(bl[0], bl[1], br[0], br[1], 1); if (dn < 0.25f) continue
                    val low = min(min(up, dn), min(lf, rt))
                    val v = (up + dn + lf + rt + 2 * low) * exp(-0.5f * (e / 0.07f) * (e / 0.07f)) * sqrt(part)
                    if (v > top) { top = v; best = q; weakest = low; off = e }
                }
            }
        }
        if (best == null || weakest < 0.45f) {
            // one side is not seen (the fold of a passport, a white card on a white table): it follows from the
            // other three and the shape of the card
            var second = if (best == null) 0f else top
            val between = { p: FloatArray, r: FloatArray, f: Float -> floatArrayOf(p[0] + (r[0] - p[0]) * f, p[1] + (r[1] - p[1]) * f) }
            fun three(a: FloatArray, b: FloatArray, da: FloatArray, db: FloatArray, base: Int, sides: Int, quad: (FloatArray, FloatArray) -> FloatArray) {
                // [a], [b]: the ends of the seen side; [da], [db]: points far along the sides next to it
                val one = seen(a[0], a[1], b[0], b[1], base); if (one < 0.5f) return
                var lo = 0.02f; var hi = 1f
                var q = quad(between(a, da, hi), between(b, db, hi))
                val grows = base == 2   // the longer the lying sides, the wider the shape
                repeat(18) {
                    val f = (lo + hi) / 2
                    q = quad(between(a, da, f), between(b, db, f))
                    val wide = shape(q, cx, cy, focal) > ratio
                    if (wide == grows) hi = f else lo = f
                }
                val fit = abs(ln(shape(q, cx, cy, focal) / ratio))
                val part = area(q) / (w * h)
                val pa = between(a, da, lo); val pb = between(b, db, lo)
                if (fit > 0.03f || part < 0.15f || !inside(pa) || !inside(pb)) return
                val two = seen(a[0], a[1], pa[0], pa[1], sides); val also = seen(b[0], b[1], pb[0], pb[1], sides)
                val low = min(one, min(two, also)); if (low < 0.5f) return
                val v = (one + two + also + 2 * low) * sqrt(part)
                if (v > second) { second = v; best = q; weakest = low - 0.2f; off = 0f }
            }
            fun far(p: FloatArray, l: Line, down: Float, right: Float): FloatArray {
                // along the line, as long as the photo, down or to the right (or back)
                var dx = -l.ny; var dy = l.nx
                if (dx * right + dy * down < 0) { dx = -dx; dy = -dy }
                val n = max(w, h).toFloat()
                return floatArrayOf(p[0] + dx * n, p[1] + dy * n)
            }
            for (l in upright) for (r in upright) {
                if (r.d * r.nx - l.d * l.nx < w * 0.35f) continue
                for (m in lying) {
                    val a = cross(m, l) ?: continue; val b = cross(m, r) ?: continue
                    if (!inside(a) || !inside(b)) continue
                    three(a, b, far(a, l, -1f, 0f), far(b, r, -1f, 0f), 1, 2) { p, q -> floatArrayOf(p[0], p[1], q[0], q[1], b[0], b[1], a[0], a[1]) }
                    three(a, b, far(a, l, 1f, 0f), far(b, r, 1f, 0f), 1, 2) { p, q -> floatArrayOf(a[0], a[1], b[0], b[1], q[0], q[1], p[0], p[1]) }
                }
            }
            for (t in lying) for (b in lying) {
                if (b.d * b.ny - t.d * t.ny < h * 0.25f) continue
                for (m in upright) {
                    val u = cross(m, t) ?: continue; val d = cross(m, b) ?: continue
                    if (!inside(u) || !inside(d)) continue
                    three(u, d, far(u, t, 0f, 1f), far(d, b, 0f, 1f), 2, 1) { p, q -> floatArrayOf(u[0], u[1], p[0], p[1], q[0], q[1], d[0], d[1]) }
                    three(u, d, far(u, t, 0f, -1f), far(d, b, 0f, -1f), 2, 1) { p, q -> floatArrayOf(p[0], p[1], u[0], u[1], d[0], d[1], q[0], q[1]) }
                }
            }
        }
        val q = best ?: return null
        // a hair inside the card, so that no strip of the table is left
        val mx = (q[0] + q[2] + q[4] + q[6]) / 4; val my = (q[1] + q[3] + q[5] + q[7]) / 4
        for (i in 0 until 8) { val m = if (i % 2 == 0) mx else my; q[i] = m + (q[i] - m) * 0.994f + 0.5f }
        return Found(q, weakest > 0.5f && off < 0.1f)
    }

    /** The strongest straight lines, at most 20 degrees off the level ([across] = false) or the plumb line. */
    private fun lines(pts: List<Int>, gx: FloatArray, gy: FloatArray, mag: FloatArray, w: Int, h: Int, across: Boolean): List<Line> {
        val turns = 41; val reach = hypot(w.toFloat(), h.toFloat()).toInt() + 2
        // the normal points right for upright lines and down for lying ones
        val base = if (across) 0.0 else PI / 2
        val cs = FloatArray(turns) { cos(base + (it - turns / 2) * PI / 180).toFloat() }
        val sn = FloatArray(turns) { sin(base + (it - turns / 2) * PI / 180).toFloat() }
        val votes = FloatArray(turns * 2 * reach)
        for (p in pts) {
            var a = atan2(gy[p], gx[p]) - base.toFloat()
            while (a > PI / 2) a -= PI.toFloat()
            while (a < -PI / 2) a += PI.toFloat()
            val at = Math.round(a * 180 / PI).toInt() + turns / 2
            if (at < -4 || at > turns + 3) continue
            val v = min(mag[p], 0.2f) + 0.1f
            for (t in max(0, at - 4)..min(turns - 1, at + 4)) votes[t * 2 * reach + ((p % w) * cs[t] + (p / w) * sn[t] + reach).toInt()] += v
        }
        val out = ArrayList<Line>()
        repeat(14) {
            var best = 0f; var at = -1
            for (t in 0 until turns) for (d in 1 until 2 * reach - 1) {
                val i = t * 2 * reach + d
                val v = votes[i] + 0.5f * (votes[i - 1] + votes[i + 1])
                if (v > best) { best = v; at = i }
            }
            if (at < 0) return out
            val t = at / (2 * reach); val d = at % (2 * reach)
            out += refine(pts, gx, gy, mag, w, cs[t], sn[t], d - reach + 0.5f)
            for (k in max(0, t - 4)..min(turns - 1, t + 4)) for (e in max(0, d - 4)..min(2 * reach - 1, d + 4)) votes[k * 2 * reach + e] = 0f
        }
        return out
    }

    /** Fits a found line exactly to the edge points along it. */
    private fun refine(pts: List<Int>, gx: FloatArray, gy: FloatArray, mag: FloatArray, w: Int, nx0: Float, ny0: Float, d0: Float): Line {
        var nx = nx0; var ny = ny0; var d = d0
        for (tol in floatArrayOf(3.5f, 2f)) {
            var sw = 0.0; var sx = 0.0; var sy = 0.0; var sxx = 0.0; var syy = 0.0; var sxy = 0.0
            for (p in pts) {
                val x = p % w; val y = p / w
                if (abs(x * nx + y * ny - d) > tol || abs(gx[p] * nx + gy[p] * ny) < 0.9f * mag[p]) continue
                val m = min(mag[p], 0.2f).toDouble()
                sw += m; sx += m * x; sy += m * y; sxx += m * x * x; syy += m * y * y; sxy += m * x * y
            }
            if (sw == 0.0) break
            val mx = sx / sw; val my = sy / sw
            val a = 0.5 * atan2(2 * (sxy / sw - mx * my), (sxx / sw - mx * mx) - (syy / sw - my * my))
            var ux = -sin(a).toFloat(); var uy = cos(a).toFloat()
            if (ux * nx + uy * ny < 0) { ux = -ux; uy = -uy }
            if (ux * nx + uy * ny < 0.985f) break
            nx = ux; ny = uy; d = (mx * nx + my * ny).toFloat()
        }
        return Line(nx, ny, d)
    }

    private fun area(q: FloatArray): Float {
        var s = 0f
        for (i in 0 until 4) { val j = (i + 1) % 4; s += q[2 * i] * q[2 * j + 1] - q[2 * j] * q[2 * i + 1] }
        return abs(s) / 2
    }

    /** Width / height of the real rectangle that a camera sees as [q], also when the phone is not level with it. */
    fun shape(q: FloatArray, cx: Float, cy: Float, focal: Float): Float {
        val x = DoubleArray(4) { (q[2 * it] - cx).toDouble() / focal }; val y = DoubleArray(4) { (q[2 * it + 1] - cy).toDouble() / focal }
        // the projective map of the unit square to the corners; its first two columns are the sides of the card
        val sx = x[0] - x[1] + x[2] - x[3]; val sy = y[0] - y[1] + y[2] - y[3]
        val dx1 = x[1] - x[2]; val dx2 = x[3] - x[2]; val dy1 = y[1] - y[2]; val dy2 = y[3] - y[2]
        val de = dx1 * dy2 - dx2 * dy1
        if (abs(de) < 1e-9) return 0.01f
        val g = (sx * dy2 - dx2 * sy) / de; val k = (dx1 * sy - sx * dy1) / de
        val a = x[1] - x[0] + g * x[1]; val b = x[3] - x[0] + k * x[3]; val c = y[1] - y[0] + g * y[1]; val e = y[3] - y[0] + k * y[3]
        return (sqrt(a * a + c * c + g * g) / sqrt(b * b + e * e + k * k)).toFloat()
    }

    // ---------------------------------------------------------------- light and sharpness
    /**
     * The cut out card [px] ([w] x [h]) in the look [look] of [PaperScan]: even light, a clear ground that keeps its
     * tint, dark sharp letters. Changes [px] in place.
     */
    fun clean(px: IntArray, w: Int, h: Int, look: Int) {
        if (w < 32 || h < 32) return
        if (look == PaperScan.BW) { PaperScan.clean(px, w, h, look); return }
        var strong = look != PaperScan.COLOR
        // the lighter pixels of every cell: the ground between the letters
        val gw = 32; val gh = max(8, gw * h / w)
        val cell = Array(3) { FloatArray(gw * gh) }; val lit = FloatArray(gw * gh)
        val hist = IntArray(256)
        for (j in 0 until gh) for (i in 0 until gw) {
            val x0 = i * w / gw; val x1 = max(x0 + 1, (i + 1) * w / gw); val y0 = j * h / gh; val y1 = max(y0 + 1, (j + 1) * h / gh)
            hist.fill(0)
            for (y in y0 until y1) for (x in x0 until x1) hist[lum(px[y * w + x])]++
            val want = max(1, (x1 - x0) * (y1 - y0) * 3 / 10)
            var t = 255; var n = 0
            while (t > 0) { n += hist[t]; if (n >= want) break; t-- }
            val s = FloatArray(3); var c = 0
            for (y in y0 until y1) for (x in x0 until x1) { val p = px[y * w + x]; if (lum(p) >= t) { for (k in 0 until 3) s[k] += ((p shr (16 - 8 * k)) and 255).toFloat(); c++ } }
            for (k in 0 until 3) cell[k][j * gw + i] = s[k] / c
            lit[j * gw + i] = max(4f, (cell[0][j * gw + i] * 77 + cell[1][j * gw + i] * 150 + cell[2][j * gw + i] * 29) / 256)
        }
        // light changes slowly over a card: a gently curved surface, held up by the ground and not by dark bands or the portrait
        val surface = surface(lit, gw, gh)
        val tint = FloatArray(3); var weight = 0f
        for (i in lit.indices) if (abs(lit[i] / surface[i] - 1) < 0.12f) { for (k in 0 until 3) tint[k] += cell[k][i] / surface[i]; weight++ }
        if (weight == 0f) return
        for (k in 0 until 3) tint[k] /= weight
        follow(lit, cell, tint, surface, gw, gh)
        // a nearly white ground becomes white (a lamp makes it yellow), a coloured one keeps its colour
        val hi = max(tint[0], max(tint[1], tint[2])); val lo = min(tint[0], min(tint[1], tint[2]))
        val limit = if (tint[0] >= tint[1] && tint[1] > tint[2]) 0.15f else 0.05f
        val white = 1 - ((1 - lo / hi - limit) / 0.06f).coerceIn(0f, 1f)
        val gain = FloatArray(3) { 246f * ((1 - white) / hi + white / tint[it]) }

        // evenly lit
        val r = FloatArray(w * h); val g = FloatArray(w * h); val b = FloatArray(w * h); val l = FloatArray(w * h)
        val dark = IntArray(256)
        for (y in 0 until h) {
            val fy = ((y + 0.5f) * gh / h - 0.5f).coerceIn(0f, gh - 1.001f); val iy = fy.toInt(); val ay = fy - iy
            for (x in 0 until w) {
                val fx = ((x + 0.5f) * gw / w - 0.5f).coerceIn(0f, gw - 1.001f); val ix = fx.toInt(); val ax = fx - ix
                val o = iy * gw + ix
                val s = (surface[o] * (1 - ax) + surface[o + 1] * ax) * (1 - ay) + (surface[o + gw] * (1 - ax) + surface[o + gw + 1] * ax) * ay
                val i = y * w + x; val p = px[i]
                r[i] = ((p shr 16) and 255) * gain[0] / s; g[i] = ((p shr 8) and 255) * gain[1] / s; b[i] = (p and 255) * gain[2] / s
                l[i] = (r[i] * 77 + g[i] * 150 + b[i] * 29) / 256
                dark[l[i].toInt().coerceIn(0, 255)]++
            }
        }
        // a dark card stays dark: its light print is what becomes white
        val bright = IntArray(1024)
        for (v in l) bright[v.toInt().coerceIn(0, 1023)]++
        var n = 0; var top = 1023
        while (top > 0) { n += bright[top]; if (n > w * h / 70) break; top-- }
        if (top > 290) {
            val k = 250f / top; strong = false
            dark.fill(0)
            for (i in l.indices) { r[i] *= k; g[i] *= k; b[i] *= k; l[i] *= k; dark[l[i].toInt().coerceIn(0, 255)]++ }
        }
        // the darkest print becomes black
        n = 0; var black = 0
        while (black < 90 && n < w * h / 150) n += dark[black++]
        val floor = black * if (strong) 0.9f else 0.6f
        val radius = max(1, w / 900)
        val soft = Inpaint.boxBlur(l, w, h, radius)
        val amount = if (strong) 1.1f else 0.6f; val full = if (strong) 1.15f else 1.05f
        for (i in 0 until w * h) {
            // sharper strokes; the grain of the photo stays as it is
            var e = l[i] - soft[i]
            e = if (abs(e) < 3f) 0f else if (e > 0) (e - 3f) * 0.7f else e + 3f
            var v = l[i] + e * amount
            v = (v - floor) * 246f / (246f - floor)
            if (strong && v in 0f..246f) { val t = v / 246f; v = 246f * (t - 0.32f * t * (1 - t) * (1 - t)) }
            if (look == PaperScan.GRAY) { val s = v.toInt().coerceIn(0, 255); px[i] = (255 shl 24) or (s shl 16) or (s shl 8) or s; continue }
            px[i] = (255 shl 24) or ((v + (r[i] - l[i]) * full).toInt().coerceIn(0, 255) shl 16) or
                ((v + (g[i] - l[i]) * full).toInt().coerceIn(0, 255) shl 8) or (v + (b[i] - l[i]) * full).toInt().coerceIn(0, 255)
        }
    }

    /**
     * Lets the light [s] follow a soft shadow: from the ground into neighbouring cells that have its [tint] and are
     * nearly as bright as the cell before. The portrait and coloured bands begin with a jump and are not entered.
     */
    private fun follow(lit: FloatArray, cell: Array<FloatArray>, tint: FloatArray, s: FloatArray, gw: Int, gh: Int) {
        val n = lit.size
        val sum = tint[0] + tint[1] + tint[2]
        fun like(i: Int): Boolean {
            val a = cell[0][i] + cell[1][i] + cell[2][i]
            return (0 until 3).all { abs(cell[it][i] / max(1f, a) - tint[it] / sum) < 0.022f }
        }
        val ok = BooleanArray(n); val stack = IntArray(n); var sp = 0
        for (i in 0 until n) if (abs(lit[i] / s[i] - 1) < 0.06f && like(i)) { ok[i] = true; stack[sp++] = i }
        while (sp > 0) {
            val p = stack[--sp]; val x = p % gw; val y = p / gw
            for (k in 0 until 4) {
                val nx = x + (if (k == 0) 1 else if (k == 1) -1 else 0); val ny = y + (if (k == 2) 1 else if (k == 3) -1 else 0)
                if (nx < 0 || ny < 0 || nx >= gw || ny >= gh) continue
                val q = ny * gw + nx
                if (ok[q] || !like(q) || min(lit[p], lit[q]) < 0.87f * max(lit[p], lit[q])) continue
                ok[q] = true; stack[sp++] = q
            }
        }
        // the difference from the smooth surface, carried on under the cells that are not ground
        val e = FloatArray(n) { if (ok[it]) ln(lit[it] / s[it]) else 0f }; val wt = FloatArray(n) { if (ok[it]) 1f else 0f }
        val out = FloatArray(n); val done = BooleanArray(n)
        for (radius in intArrayOf(1, 2, 4, 8)) {
            val a = Inpaint.boxBlur(e, gw, gh, radius); val k = Inpaint.boxBlur(wt, gw, gh, radius)
            for (i in 0 until n) if (!done[i] && k[i] > 0.2f) { out[i] = a[i] / k[i]; done[i] = true }
        }
        val soft = Inpaint.boxBlur(out, gw, gh, 1)
        for (i in 0 until n) s[i] *= exp(soft[i])
    }

    /** exp of a second degree polynomial through the logarithm of [v], leaning on its upper values. */
    private fun surface(v: FloatArray, gw: Int, gh: Int): FloatArray {
        val n = 6
        val at = Array(v.size) { i ->
            val x = (i % gw + 0.5) / gw * 2 - 1; val y = (i / gw + 0.5) / gh * 2 - 1
            doubleArrayOf(1.0, x, y, x * x, x * y, y * y)
        }
        val goal = DoubleArray(v.size) { ln(v[it].toDouble()) }
        val fit = DoubleArray(v.size); val weight = DoubleArray(v.size) { 1.0 }
        for (round in 0 until 12) {
            val m = Array(n) { DoubleArray(n + 1) }
            for (i in v.indices) for (a in 0 until n) {
                for (b in 0 until n) m[a][b] += weight[i] * at[i][a] * at[i][b]
                m[a][n] += weight[i] * at[i][a] * goal[i]
            }
            // curves only as far as the card shows them
            for (a in 3 until n) m[a][a] += 0.02 * v.size
            for (a in 0 until n) {
                m[a][a] += 1e-6
                val p = (a until n).maxByOrNull { abs(m[it][a]) }!!; val t = m[a]; m[a] = m[p]; m[p] = t
                for (b in 0 until n) if (b != a) { val f = m[b][a] / m[a][a]; for (c in a..n) m[b][c] -= f * m[a][c] }
            }
            for (i in v.indices) {
                var s = 0.0; for (a in 0 until n) s += at[i][a] * m[a][n] / m[a][a]
                fit[i] = s
                val e = goal[i] - s
                // dark bands, the portrait and letters lie below the surface; bright spots of a lamp above it
                weight[i] = if (e < 0) 1 / (1 + (e / 0.06) * (e / 0.06)) else 1 / (1 + (e / 0.15) * (e / 0.15))
            }
        }
        return FloatArray(v.size) { exp(fit[it]).toFloat().coerceAtLeast(8f) }
    }

    private fun lum(c: Int) = (((c shr 16) and 255) * 77 + ((c shr 8) and 255) * 150 + (c and 255) * 29) shr 8
}
