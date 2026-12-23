package com.bsm.scanner

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Counts things of the same kind that lie on an even ground: pills, coins, screws, pipes seen from the end.
 *
 * What differs from the ground (its colour is followed across the picture, so shadows of the hand and a lamp on one
 * side do no harm) is a thing; things that touch are told apart by their round middles. Pure Kotlin on pixels.
 */
object Counter {
    /** The middle of a thing and its size, in pixels of the picture. */
    class Item(val x: Float, val y: Float, val r: Float)

    /** [sense] 0..100: how little a pixel may differ from the ground and still be part of a thing. */
    fun find(px: IntArray, w: Int, h: Int, sense: Int = 50): List<Item> {
        val dist = difference(px, w, h)
        val cut = (otsu(dist) * (1.5f - sense / 100f)).toInt().coerceIn(12, 220)
        var on = BooleanArray(w * h) { dist[it] > cut }
        on = shrink(grow(on, w, h), w, h)          // close small gaps
        on = grow(shrink(on, w, h), w, h)          // drop grain
        fillHoles(on, w, h)

        val label = IntArray(w * h)
        val areas = ArrayList<Int>(); areas += 0
        val stack = IntArray(w * h)
        for (s in on.indices) {
            if (!on[s] || label[s] != 0) continue
            val id = areas.size; var sp = 0; var n = 0
            stack[sp++] = s; label[s] = id
            while (sp > 0) {
                val p = stack[--sp]; n++
                val x = p % w; val y = p / w
                if (x > 0 && on[p - 1] && label[p - 1] == 0) { label[p - 1] = id; stack[sp++] = p - 1 }
                if (x < w - 1 && on[p + 1] && label[p + 1] == 0) { label[p + 1] = id; stack[sp++] = p + 1 }
                if (y > 0 && on[p - w] && label[p - w] == 0) { label[p - w] = id; stack[sp++] = p - w }
                if (y < h - 1 && on[p + w] && label[p + w] == 0) { label[p + w] = id; stack[sp++] = p + w }
            }
            areas += n
        }
        val least = max(12, w * h / 40000)
        if (areas.none { it >= least }) return emptyList()

        // the middles: places farthest from the edge of their thing
        val deep = depth(on, w, h)
        val soft = Inpaint.boxBlur(deep, w, h, 1)
        class Peak(val i: Int, val v: Float)
        val peaks = ArrayList<Peak>()
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x; val v = soft[i]
            if (v < 1.5f || areas[label[i]] < least) continue
            if (v >= soft[i - 1] && v > soft[i + 1] && v >= soft[i - w] && v > soft[i + w] &&
                v >= soft[i - w - 1] && v > soft[i + w + 1] && v >= soft[i - w + 1] && v > soft[i + w - 1]) peaks += Peak(i, v)
        }
        if (peaks.isEmpty()) return emptyList()
        peaks.sortByDescending { it.v }
        // of the bumps of one thing only the highest stays: between two things the way gets clearly narrower
        val kept = ArrayList<Peak>()
        for (p in peaks) {
            val x = p.i % w; val y = p.i / w
            val same = kept.any { k ->
                if (label[k.i] != label[p.i]) return@any false
                val kx = k.i % w; val ky = k.i / w
                val d = sqrt(((kx - x) * (kx - x) + (ky - y) * (ky - y)).toFloat())
                if (d < 0.6f * k.v) return@any true
                var low = p.v
                val steps = max(1, d.toInt())
                for (s in 0..steps) {
                    val v = soft[(y + (ky - y) * s / steps) * w + x + (kx - x) * s / steps]
                    if (v < low) low = v
                }
                low > 0.82f * p.v
            }
            if (!same) kept += p
        }
        // much smaller than the usual thing: crumbs and glints
        val usual = kept.map { it.v }.sorted()[kept.size / 2]
        return kept.filter { it.v > 0.42f * usual }.map { Item(it.i % w + 0.5f, it.i / w + 0.5f, it.v) }
            .sortedWith(compareBy({ (it.y / (usual * 3)).toInt() }, { it.x }))
    }

    /** How much every pixel differs from the ground, 0..255. */
    private fun difference(px: IntArray, w: Int, h: Int): IntArray {
        // the ground: the commonest colour at the rim of the picture
        val bins = IntArray(4096)
        val rim = max(2, min(w, h) / 12)
        for (y in 0 until h) for (x in 0 until w) {
            val weight = if (x < rim || y < rim || x >= w - rim || y >= h - rim) 3 else 1
            val c = px[y * w + x]
            bins[(((c shr 20) and 15) shl 8) or (((c shr 12) and 15) shl 4) or ((c shr 4) and 15)] += weight
        }
        var best = 0; var most = -1
        for (b in bins.indices) {
            if (bins[b] == 0) continue
            // neighbours count too, a ground on the border of two bins is still one ground
            var s = 0
            val r = b shr 8; val g = (b shr 4) and 15; val bl = b and 15
            for (dr in -1..1) for (dg in -1..1) for (db in -1..1) {
                val rr = r + dr; val gg = g + dg; val bb = bl + db
                if (rr in 0..15 && gg in 0..15 && bb in 0..15) s += bins[(rr shl 8) or (gg shl 4) or bb]
            }
            if (s > most) { most = s; best = b }
        }
        val ground = floatArrayOf((best shr 8) * 16 + 8f, ((best shr 4) and 15) * 16 + 8f, (best and 15) * 16 + 8f)
        // a smooth sheet of colour through the ground: 1, x, y, xx, xy, yy for each channel
        val fit = Array(3) { FloatArray(6).also { f -> f[0] = ground[it] } }
        fun at(c: Int, x: Float, y: Float): Float { val f = fit[c]; return f[0] + f[1] * x + f[2] * y + f[3] * x * x + f[4] * x * y + f[5] * y * y }
        fun off(i: Int): Float {
            val x = (i % w) * 2f / w - 1; val y = (i / w) * 2f / h - 1
            val c = px[i]
            val dr = ((c shr 16) and 255) - at(0, x, y); val dg = ((c shr 8) and 255) - at(1, x, y); val db = (c and 255) - at(2, x, y)
            // light and dark count less than another colour: a soft shadow is not a thing
            val l = 0.3f * dr + 0.59f * dg + 0.11f * db
            val a = dr - l; val b = db - l; val g = dg - l
            return sqrt(l * l + 2.5f * (a * a + b * b + g * g))
        }
        val step = max(1, min(w, h) / 160)
        for (limit in floatArrayOf(60f, 40f, 28f)) {
            val ata = Array(6) { DoubleArray(6) }; val atb = Array(3) { DoubleArray(6) }
            var n = 0; val t = DoubleArray(6)
            var y = 0
            while (y < h) {
                var x = 0
                while (x < w) {
                    val i = y * w + x
                    if (off(i) < limit) {
                        val u = x * 2.0 / w - 1; val v = y * 2.0 / h - 1
                        t[0] = 1.0; t[1] = u; t[2] = v; t[3] = u * u; t[4] = u * v; t[5] = v * v
                        for (a in 0..5) for (b in 0..5) ata[a][b] += t[a] * t[b]
                        val c = px[i]
                        for (a in 0..5) { atb[0][a] += t[a] * ((c shr 16) and 255); atb[1][a] += t[a] * ((c shr 8) and 255); atb[2][a] += t[a] * (c and 255) }
                        n++
                    }
                    x += step
                }
                y += step
            }
            if (n < 60) break
            for (a in 0..5) ata[a][a] += 0.002 * n
            for (c in 0..2) solve(ata, atb[c])?.let { s -> for (k in 0..5) fit[c][k] = s[k].toFloat() }
        }
        return IntArray(w * h) { off(it).toInt().coerceIn(0, 255) }
    }

    private fun solve(m: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
        val n = b.size
        val a = Array(n) { i -> DoubleArray(n + 1) { j -> if (j < n) m[i][j] else b[i] } }
        for (c in 0 until n) {
            val p = (c until n).maxByOrNull { abs(a[it][c]) }!!
            if (abs(a[p][c]) < 1e-9) return null
            val t = a[c]; a[c] = a[p]; a[p] = t
            for (r in 0 until n) if (r != c) { val k = a[r][c] / a[c][c]; for (j in c..n) a[r][j] -= k * a[c][j] }
        }
        return DoubleArray(n) { a[it][n] / a[it][it] }
    }

    private fun otsu(d: IntArray): Int {
        val hist = IntArray(256); for (v in d) hist[v]++
        var sum = 0.0; for (i in 0..255) sum += i.toDouble() * hist[i]
        var wb = 0.0; var sb = 0.0; var best = 40; var top = -1.0
        for (i in 0..255) {
            wb += hist[i]; if (wb == 0.0) continue
            val wf = d.size - wb; if (wf <= 0) break
            sb += i.toDouble() * hist[i]
            val gap = sb / wb - (sum - sb) / wf
            val v = wb * wf * gap * gap
            if (v > top) { top = v; best = i }
        }
        return best
    }

    private fun grow(a: BooleanArray, w: Int, h: Int) = BooleanArray(w * h) { i ->
        val x = i % w; val y = i / w
        a[i] || (x > 0 && a[i - 1]) || (x < w - 1 && a[i + 1]) || (y > 0 && a[i - w]) || (y < h - 1 && a[i + w])
    }

    private fun shrink(a: BooleanArray, w: Int, h: Int) = BooleanArray(w * h) { i ->
        val x = i % w; val y = i / w
        a[i] && (x == 0 || a[i - 1]) && (x == w - 1 || a[i + 1]) && (y == 0 || a[i - w]) && (y == h - 1 || a[i + w])
    }

    /** A glint inside a thing belongs to it; the ground seen between many things does not. */
    private fun fillHoles(on: BooleanArray, w: Int, h: Int) {
        val seen = BooleanArray(w * h); val stack = IntArray(w * h); val part = IntArray(w * h)
        val big = w * h / 60
        for (s in on.indices) {
            if (on[s] || seen[s]) continue
            var sp = 0; var n = 0; var rim = false
            stack[sp++] = s; seen[s] = true
            var solid = 0L
            while (sp > 0) {
                val p = stack[--sp]; part[n++] = p
                val x = p % w; val y = p / w
                if (x == 0 || y == 0 || x == w - 1 || y == h - 1) { rim = true }
                if (x > 0) { if (on[p - 1]) solid++ else if (!seen[p - 1]) { seen[p - 1] = true; stack[sp++] = p - 1 } }
                if (x < w - 1) { if (on[p + 1]) solid++ else if (!seen[p + 1]) { seen[p + 1] = true; stack[sp++] = p + 1 } }
                if (y > 0) { if (on[p - w]) solid++ else if (!seen[p - w]) { seen[p - w] = true; stack[sp++] = p - w } }
                if (y < h - 1) { if (on[p + w]) solid++ else if (!seen[p + w]) { seen[p + w] = true; stack[sp++] = p + w } }
            }
            // the gap between three round things has a long edge for its size
            val round = n * 16f / max(1L, solid * solid)
            if (!rim && n < big && (n < 12 || round > 0.55f)) for (k in 0 until n) on[part[k]] = true
        }
    }

    /** Distance of every pixel to the nearest edge of its thing (steps of 1 and 1.41). */
    private fun depth(on: BooleanArray, w: Int, h: Int): FloatArray {
        val d = FloatArray(w * h) { if (on[it]) 1e6f else 0f }
        val s = 1.4142f
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x; if (!on[i]) continue
            var v = d[i]
            v = min(v, if (x > 0) d[i - 1] + 1 else 1e6f)
            if (y > 0) { v = min(v, d[i - w] + 1); if (x > 0) v = min(v, d[i - w - 1] + s); if (x < w - 1) v = min(v, d[i - w + 1] + s) }
            d[i] = v
        }
        for (y in h - 1 downTo 0) for (x in w - 1 downTo 0) {
            val i = y * w + x; if (!on[i]) continue
            var v = d[i]
            v = min(v, if (x < w - 1) d[i + 1] + 1 else 1e6f)
            if (y < h - 1) { v = min(v, d[i + w] + 1); if (x < w - 1) v = min(v, d[i + w + 1] + s); if (x > 0) v = min(v, d[i + w - 1] + s) }
            d[i] = v
        }
        for (i in d.indices) if (d[i] > 1e5f) d[i] = 0f
        return d
    }
}
