package com.bsm.scanner

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Finds the four corners of a sheet of paper in a photo (paper is brighter than what is around it).
 * Pure Kotlin on a grey image, so it is tested on a computer too.
 */
object DocDetect {
    /**
     * [lum] grey pixels (0..255) of a small copy of the photo ([w] x [h], about 400 px).
     * Returns x0,y0 (top left), x1,y1 (top right), x2,y2 (bottom right), x3,y3 (bottom left) in
     * that image's pixels, or null when no clear page is seen.
     */
    fun quad(lum: IntArray, w: Int, h: Int): FloatArray? {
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
        var area = 0f
        for (i in 0 until 4) { val j = (i + 1) % 4; area += q[i * 2] * q[j * 2 + 1] - q[j * 2] * q[i * 2 + 1] }
        area = abs(area) / 2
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
