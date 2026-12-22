package com.bsm.scanner

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Finds the four corners of a sheet of paper in a photo (paper is brighter than what is around it).
 * First by its four straight edges, which also works under a shadow and on a light table, then as the
 * largest bright area.
 * Pure Kotlin on a grey image, so it is tested on a computer too.
 */
object DocDetect {
    /**
     * [lum] grey pixels (0..255) of a small copy of the photo ([w] x [h], 400 to 600 px).
     * Returns x0,y0 (top left), x1,y1 (top right), x2,y2 (bottom right), x3,y3 (bottom left) in
     * that image's pixels, or null when no clear page is seen.
     */
    fun quad(lum: IntArray, w: Int, h: Int): FloatArray? = byEdges(lum, w, h) ?: byBrightness(lum, w, h)

    /** A straight edge: [nx], [ny] points to its brighter side, [d] is its distance along that direction. */
    private class Edge(val nx: Float, val ny: Float, val d: Float)

    private fun byEdges(lum: IntArray, w: Int, h: Int): FloatArray? {
        if (w < 60 || h < 60) return null
        // logarithm of the brightness: an edge is as strong in the shadow as in the light
        val lg = FloatArray(w * h) { ln(lum[it] + 6f) }
        val s = Inpaint.boxBlur(lg, w, h, 1)
        val gx = FloatArray(w * h); val gy = FloatArray(w * h); val mag = FloatArray(w * h)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            gx[i] = s[i + 1] - s[i - 1]; gy[i] = s[i + w] - s[i - w]
            mag[i] = hypot(gx[i], gy[i])
        }
        // ridge of every edge
        val pts = ArrayList<Int>()
        for (y in 2 until h - 2) for (x in 2 until w - 2) {
            val i = y * w + x
            if (mag[i] < 0.035f) continue
            val k = if (abs(gx[i]) > abs(gy[i])) 1 else w
            if (mag[i] >= mag[i - k] && mag[i] > mag[i + k]) pts += i
        }
        if (pts.size < 100) return null

        // votes for lines, kept apart by the direction of their brighter side
        val turns = 180; val reach = hypot(w.toFloat(), h.toFloat()).toInt() + 2
        val cs = FloatArray(turns) { cos(it * 2 * PI / turns).toFloat() }; val sn = FloatArray(turns) { sin(it * 2 * PI / turns).toFloat() }
        val votes = FloatArray(turns * 2 * reach)
        for (p in pts) {
            val a = (atan2(gy[p], gx[p]) * turns / (2 * PI)).toInt() + turns
            val v = min(mag[p], 0.25f) + 0.1f
            for (t in a - 3..a + 3) {
                val k = t % turns
                votes[k * 2 * reach + ((p % w) * cs[k] + (p / w) * sn[k] + reach).toInt()] += v
            }
        }
        // the best lines for the left, top, right and bottom side of the page
        val sides = List(4) { ArrayList<Edge>() }
        for (side in 0 until 4) {
            val mid = side * turns / 4; val around = turns / 8
            repeat(9) {
                var best = 0f; var at = -1
                for (t in mid - around..mid + around) {
                    val k = (t + turns) % turns
                    for (d in 1 until 2 * reach - 1) {
                        val v = votes[k * 2 * reach + d] + 0.5f * (votes[k * 2 * reach + d - 1] + votes[k * 2 * reach + d + 1])
                        if (v > best) { best = v; at = k * 2 * reach + d }
                    }
                }
                if (at < 0) return@repeat
                val k = at / (2 * reach); val d = at % (2 * reach)
                sides[side] += refine(pts, gx, gy, mag, w, cs[k], sn[k], d - reach + 0.5f)
                for (t in k - 5..k + 5) for (e in max(0, d - 5)..min(2 * reach - 1, d + 5)) votes[((t + turns) % turns) * 2 * reach + e] = 0f
            }
            if (sides[side].isEmpty()) return null
        }

        // the four that fit best together
        val near = BooleanArray(w * h)
        for (p in pts) for (dy in -1..1) for (dx in -1..1) near[p + dy * w + dx] = true
        val slack = max(w, h) * 0.02f
        fun cross(a: Edge, b: Edge): FloatArray? {
            val det = a.nx * b.ny - a.ny * b.nx
            if (abs(det) < 0.5f) return null
            val x = (a.d * b.ny - b.d * a.ny) / det; val y = (a.nx * b.d - b.nx * a.d) / det
            return if (x < -slack || y < -slack || x > w - 1 + slack || y > h - 1 + slack) null
            else floatArrayOf(x.coerceIn(0f, w - 1f), y.coerceIn(0f, h - 1f))
        }
        val (ls, ts, rs, bs) = sides
        var best: FloatArray? = null; var top = 0f
        for (l in ls) for (t in ts) {
            val tl = cross(l, t) ?: continue
            for (r in rs) {
                val tr = cross(r, t) ?: continue
                if (tr[0] - tl[0] < w * 0.25f) continue
                val up = sideScore(lg, near, w, h, tl, tr); if (up == 0f) continue
                for (b in bs) {
                    val br = cross(r, b) ?: continue; val bl = cross(l, b) ?: continue
                    if (bl[1] - tl[1] < h * 0.2f || br[1] - tr[1] < h * 0.2f || br[0] - bl[0] < w * 0.25f) continue
                    val rt = sideScore(lg, near, w, h, tr, br); if (rt == 0f) continue
                    val dn = sideScore(lg, near, w, h, br, bl); if (dn == 0f) continue
                    val lf = sideScore(lg, near, w, h, bl, tl); if (lf == 0f) continue
                    val q = floatArrayOf(tl[0], tl[1], tr[0], tr[1], br[0], br[1], bl[0], bl[1])
                    val part = area(q) / (w * h)
                    if (part < 0.12f) continue
                    val v = (up + rt + dn + lf) / 4 * min(up, min(rt, min(dn, lf))) * sqrt(part)
                    if (v > top) { top = v; best = q }
                }
            }
        }
        val q = best ?: return null
        // from the middle of a pixel, and a hair inside the paper, so that no strip of the table is left
        val mx = (q[0] + q[2] + q[4] + q[6]) / 4; val my = (q[1] + q[3] + q[5] + q[7]) / 4
        return FloatArray(8) { val m = if (it % 2 == 0) mx else my; m + (q[it] - m) * 0.992f + 0.5f }
    }

    /** Fits a found line exactly to the edge points along it. */
    private fun refine(pts: List<Int>, gx: FloatArray, gy: FloatArray, mag: FloatArray, w: Int, nx0: Float, ny0: Float, d0: Float): Edge {
        var nx = nx0; var ny = ny0; var d = d0
        for (tol in floatArrayOf(4f, 2.5f)) {
            var sw = 0.0; var sx = 0.0; var sy = 0.0; var sxx = 0.0; var syy = 0.0; var sxy = 0.0
            for (p in pts) {
                val x = p % w; val y = p / w
                if (abs(x * nx + y * ny - d) > tol || gx[p] * nx + gy[p] * ny < 0.85f * mag[p]) continue
                val m = min(mag[p], 0.25f).toDouble()
                sw += m; sx += m * x; sy += m * y; sxx += m * x * x; syy += m * y * y; sxy += m * x * y
            }
            if (sw == 0.0) break
            val mx = sx / sw; val my = sy / sw
            val a = 0.5 * atan2(2 * (sxy / sw - mx * my), (sxx / sw - mx * mx) - (syy / sw - my * my))
            var ux = -sin(a).toFloat(); var uy = cos(a).toFloat()
            if (ux * nx + uy * ny < 0) { ux = -ux; uy = -uy }
            if (ux * nx + uy * ny < 0.97f) break
            nx = ux; ny = uy; d = (mx * nx + my * ny).toFloat()
        }
        return Edge(nx, ny, d)
    }

    /**
     * How well the side from [a] to [b] (clockwise) is an edge of paper, 0 when it is not: an edge
     * must be seen along it, and the inside must be brighter than the outside, also a little away from
     * it. Lines of a table and frames printed on the page have paper on both sides.
     */
    private fun sideScore(lg: FloatArray, near: BooleanArray, w: Int, h: Int, a: FloatArray, b: FloatArray): Float {
        val dx = b[0] - a[0]; val dy = b[1] - a[1]; val len = hypot(dx, dy)
        if (len < 20) return 0f
        val ox = dy / len; val oy = -dx / len   // out of the page
        val steps = 40
        var seen = 0; var edge = 0; var out = 0; var brighter = 0
        val off = max(w, h) * 0.008f
        // the brightest of a few points, so that a line of text is not taken for the outside
        fun bright(x: Float, y: Float, side: Int): Float {
            var m = -1f
            for (k in 1..3) {
                val px = (x + ox * off * k * side).toInt(); val py = (y + oy * off * k * side).toInt()
                if (px in 0 until w && py in 0 until h) m = max(m, lg[py * w + px])
            }
            return m
        }
        for (i in 1 until steps) {
            val x = a[0] + dx * i / steps; val y = a[1] + dy * i / steps
            val px = x.toInt(); val py = y.toInt()
            if (px < 3 || py < 3 || px >= w - 3 || py >= h - 3) continue
            seen++
            if (near[py * w + px]) edge++
            val o = bright(x, y, 1); if (o < 0) continue
            out++
            if (bright(x, y, -1) - o > 0.05f) brighter++
        }
        // a side that runs along the border of the photo: the page goes on outside
        if (seen < steps / 3) return 0.6f
        val e = edge.toFloat() / seen; val i = if (out == 0) 0f else brighter.toFloat() / out
        return if (e < 0.5f || i < 0.7f) 0f else e * i
    }

    private fun area(q: FloatArray): Float {
        var a = 0f
        for (i in 0 until 4) { val j = (i + 1) % 4; a += q[i * 2] * q[j * 2 + 1] - q[j * 2] * q[i * 2 + 1] }
        return abs(a) / 2
    }

    private fun byBrightness(lum: IntArray, w: Int, h: Int): FloatArray? {
        // Otsu threshold
        val hist = IntArray(256)
        for (v in lum) hist[v.coerceIn(0, 255)]++
        val total = lum.size
        var sum = 0.0; for (i in 0..255) sum += i * hist[i].toDouble()
        var sumB = 0.0; var wB = 0; var best = -1.0; var thr = 128
        for (t in 0..255) {
            wB += hist[t]; if (wB == 0) continue
            val wF = total - wB; if (wF == 0) break
            sumB += t * hist[t].toDouble()
            val mB = sumB / wB; val mF = (sum - sumB) / wF
            val v = wB.toDouble() * wF * (mB - mF) * (mB - mF)
            if (v > best) { best = v; thr = t }
        }
        val bright = BooleanArray(total) { lum[it] > thr }
        // close small holes (text on the page) with a quick dilate-erode on rows and columns
        // the largest bright region that does not cover the whole photo
        val label = IntArray(total) { -1 }
        var bestId = -1; var bestSize = 0
        val stack = IntArray(total)
        var id = 0
        for (s in 0 until total) {
            if (!bright[s] || label[s] >= 0) continue
            var sp = 0; stack[sp++] = s; label[s] = id; var size = 0
            while (sp > 0) {
                val p = stack[--sp]; size++
                val x = p % w; val y = p / w
                if (x > 0 && bright[p - 1] && label[p - 1] < 0) { label[p - 1] = id; stack[sp++] = p - 1 }
                if (x < w - 1 && bright[p + 1] && label[p + 1] < 0) { label[p + 1] = id; stack[sp++] = p + 1 }
                if (y > 0 && bright[p - w] && label[p - w] < 0) { label[p - w] = id; stack[sp++] = p - w }
                if (y < h - 1 && bright[p + w] && label[p + w] < 0) { label[p + w] = id; stack[sp++] = p + w }
            }
            if (size > bestSize) { bestSize = size; bestId = id }
            id++
        }
        if (bestId < 0 || bestSize < total * 0.15f || bestSize > total * 0.97f) return null
        // corners: the points furthest along the four diagonals
        var tl = -1; var tr = -1; var br = -1; var bl = -1
        var vtl = Int.MAX_VALUE; var vtr = Int.MIN_VALUE; var vbr = Int.MIN_VALUE; var vbl = Int.MIN_VALUE
        for (p in 0 until total) {
            if (label[p] != bestId) continue
            val x = p % w; val y = p / w
            if (x + y < vtl) { vtl = x + y; tl = p }
            if (x - y > vtr) { vtr = x - y; tr = p }
            if (x + y > vbr) { vbr = x + y; br = p }
            if (y - x > vbl) { vbl = y - x; bl = p }
        }
        val q = floatArrayOf((tl % w).toFloat(), (tl / w).toFloat(), (tr % w).toFloat(), (tr / w).toFloat(),
            (br % w).toFloat(), (br / w).toFloat(), (bl % w).toFloat(), (bl / w).toFloat())
        // a sensible four-sided page: each side long enough, area close to the region's size
        val sides = (0 until 4).map { i -> hypot(q[(i * 2 + 2) % 8] - q[i * 2], q[(i * 2 + 3) % 8] - q[i * 2 + 1]) }
        if (sides.min() < min(w, h) * 0.2f) return null
        val area = area(q)
        if (area < bestSize * 0.8f || area > bestSize * 1.25f) return null
        // already the whole photo: nothing to straighten
        val margin = min(w, h) * 0.03f
        if (q[0] < margin && q[1] < margin && q[2] > w - margin && q[5] > h - margin) return null
        if (!hasEdges(lum, w, h, q)) return null
        return q
    }

    /**
     * True when the brightness really jumps across every side of [q] that lies inside the photo.
     * Uneven light on a page that fills the photo also splits it into a bright and a dark part,
     * but there the brightness changes slowly.
     */
    private fun hasEdges(lum: IntArray, w: Int, h: Int, q: FloatArray): Boolean {
        val unit = min(w, h) * 0.012f
        val steps = 24
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            val ax = q[i * 2]; val ay = q[i * 2 + 1]
            val dx = q[j * 2] - ax; val dy = q[j * 2 + 1] - ay
            val len = hypot(dx, dy)
            // corners go clockwise, so this points out of the page
            val nx = dy / len; val ny = -dx / len
            // the brightest of two points, so that a line of text is not taken for an edge
            fun bright(x: Float, y: Float, side: Int): Int {
                var m = -1
                for (k in 1..2) {
                    val px = (x + nx * unit * k * side).toInt(); val py = (y + ny * unit * k * side).toInt()
                    if (px in 0 until w && py in 0 until h) m = max(m, lum[py * w + px])
                }
                return m
            }
            var seen = 0; var jumps = 0
            for (s in 1 until steps) {
                val x = ax + dx * s / steps; val y = ay + dy * s / steps
                val inside = bright(x, y, -1); val outside = bright(x, y, 1)
                if (inside < 0 || outside < 0) continue
                seen++
                if (inside - outside > 14) jumps++
            }
            if (seen >= steps / 3 && jumps < seen * 0.6f) return false
        }
        return true
    }

    /** Size of the straightened page for corners [q]. */
    fun outSize(q: FloatArray): Pair<Int, Int> {
        fun d(a: Int, b: Int) = hypot(q[b * 2] - q[a * 2], q[b * 2 + 1] - q[a * 2 + 1])
        return max(d(0, 1), d(3, 2)).toInt() to max(d(0, 3), d(1, 2)).toInt()
    }
}
