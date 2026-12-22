package com.bsm.scanner

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Flattens the photo of a sheet that is bent, curled or creased, so that its edges, its rows of text and the
 * lines of its tables come out straight.
 *
 * The edges of the sheet, printed lines and rows of text are followed along their curves. A smooth shift of the
 * page is then looked for that makes each of them straight (least squares, wrong ones lose their weight), first
 * roughly and then, on the nearly flat page, finely. At last the sheet is laid out in space from the way its
 * width shrinks with the distance, which gives rows that lean away from the camera their true height.
 * Pure Kotlin on pixels, so it is tested on a computer too.
 */
object Unwarp {
    /**
     * Where the points of the flat page lie on the photo: [nx] x [ny] points, row by row, x and y of each.
     * [ratio] = height / width of the page. [bend] = how far from flat it was, as a part of its size.
     * [edges]: the edges of the sheet were seen, so the page ends there.
     */
    class Mesh(val nx: Int, val ny: Int, val at: FloatArray, val ratio: Float, val bend: Float, val edges: Boolean) {
        /** Colour of the empty paper on the left and on the right of the row made last (red, green, blue of each). */
        internal val paper = FloatArray(6) { -1f }
        /** Rows at the top that the photo does not show at all, and the colour for them. */
        internal var blank = 0; internal var top = -1
    }

    private const val NX = 43; private const val NY = 61

    /**
     * [px] argb of a copy of the photo, 1200 to 1800 px long. [sheet]: its curved edges. [corners]: the sheet as it was
     * found some other way (clockwise from the top left), used when there is no [sheet]. Null when there is nothing to go by.
     */
    fun find(px: IntArray, w: Int, h: Int, corners: FloatArray? = null, sheet: Sheet? = outline(px, w, h)): Mesh? {
        val framed = sheet != null || corners != null
        val wide: Boolean
        val quad: DoubleArray
        if (sheet != null) {
            quad = sheet.quad
        } else if (corners != null) {
            quad = DoubleArray(8) { corners[it].toDouble() }
        } else {
            // the paper fills the photo, or cannot be told from the table: only what is printed on it can help
            // a little more than the photo, so that nothing at its border is lost when it moves
            val x = 0.03 * w; val y = 0.03 * h
            quad = doubleArrayOf(-x, -y, w + x, -y, w + x, h + y, -x, h + y)
        }
        if (framed) {
            fun d(a: Int, b: Int) = hypot(quad[2 * a] - quad[2 * b], quad[2 * a + 1] - quad[2 * b + 1])
            wide = d(0, 1) + d(2, 3) > d(1, 2) + d(3, 0)
        } else wide = w > h
        val long = 1188
        val short = if (framed) 840 else max(300, long * min(w, h) / max(w, h))
        val s = Space(if (wide) long else short, if (wide) short else long, if (framed) 0.08f else 0f)
        val toPhoto = homography(s.corners(), quad) ?: return null
        val toPage = homography(quad, s.corners()) ?: return null

        // the first page: the sheet pulled straight by its four corners
        var mesh = DoubleArray(NX * NY * 2)
        for (j in 0 until NY) for (i in 0 until NX) map(toPhoto, s.x(i), s.y(j), mesh, 2 * (j * NX + i))
        var sides: List<Curve> = sheet?.sides?.mapIndexed { n, c ->
            val x = DoubleArray(c.size / 2); val y = DoubleArray(c.size / 2); val p = DoubleArray(2)
            for (i in x.indices) { map(toPage, c[2 * i].toDouble(), c[2 * i + 1].toDouble(), p, 0); x[i] = p[0]; y[i] = p[1] }
            // left, bottom, right, top
            Curve(x, y, 1.5, when (n) { 0 -> s.mx; 1 -> s.my + s.h; 2 -> s.mx + s.w; else -> s.my }.toDouble())
        } ?: emptyList()

        var bend = 0.0; var sure = 1.0
        for (pass in 0..1) {
            val page = s.picture(px, w, h, if (pass == 0) { x, y, o -> map(toPhoto, x, y, o, 0) } else { x, y, o -> s.look(mesh, x, y, o) })
            val (rows, cols) = curves(page, s, framed)
            val across = rows + sides.filterIndexed { i, c -> i % 2 == 1 && c.x.isNotEmpty() }
            val down = cols + sides.filterIndexed { i, c -> i % 2 == 0 && c.x.isNotEmpty() }
            if (across.size < 4 && sides.isEmpty()) return null
            // a picture without edges must hold enough rows that agree, or it is no page
            if (!framed && (pass == 0 && rows.sumOf { it.x.size } * 8 < 5 * s.w || sure < 0.75)) return null
            val stiff = if (pass == 0) 2.0 else 0.8
            val dy = solve(s, across, false, stiff, sheet == null, null)
            if (pass == 0) sure = straight(s, rows, dy)
            val dx = solve(s, down, true, stiff, sheet == null, dy)
            // where each point of the page came from
            val next = DoubleArray(mesh.size); val o = DoubleArray(2)
            for (j in 0 until NY) for (i in 0 until NX) {
                val u = s.x(i); val v = s.y(j)
                var x = u; var y = v; var e = 0.0
                for (k in 0 until 40) {
                    val ex = u - x - s.value(dx, x, y); val ey = v - y - s.value(dy, x, y)
                    x += 0.7 * ex; y += 0.7 * ey; e = max(abs(ex), abs(ey))
                    if (e < 0.02) break
                }
                if (e > 3) return null   // folded over: not to be trusted
                bend = max(bend, hypot(x - u, y - v))
                if (pass == 0) map(toPhoto, x, y, o, 0) else s.look(mesh, x, y, o)
                next[2 * (j * NX + i)] = o[0]; next[2 * (j * NX + i) + 1] = o[1]
            }
            mesh = next
            sides = sides.map { c ->
                Curve(DoubleArray(c.x.size) { c.x[it] + s.value(dx, c.x[it], c.y[it]) }, DoubleArray(c.x.size) { c.y[it] + s.value(dy, c.x[it], c.y[it]) }, c.weight, c.goal)
            }
        }
        if (!upright(mesh)) return null
        var ratio = s.h.toDouble() / s.w
        if (framed) {
            val f = 0.77 * max(w, h)
            val down = lengths(mesh, w / 2.0, h / 2.0, f, false); val across = lengths(mesh, w / 2.0, h / 2.0, f, true)
            if (down != null) { mesh = respace(mesh, down, false); ratio = down.sum() }
            if (across != null) mesh = respace(mesh, across, true)
        }
        if (sheet?.open == true) trimmed(mesh, w, h)?.let { (m, high, wide) -> mesh = m; ratio *= high / wide }
        return Mesh(NX, NY, FloatArray(mesh.size) { mesh[it].toFloat() }, ratio.toFloat(), (bend / long).toFloat(), framed)
    }

    /** [mesh] without the rows and columns that lie beyond the photo altogether, and the parts of its height and width that stay. */
    private fun trimmed(mesh: DoubleArray, w: Int, h: Int): Triple<DoubleArray, Double, Double>? {
        fun shown(i: Int, j: Int): Boolean { val p = 2 * (j * NX + i); return mesh[p] >= 0 && mesh[p + 1] >= 0 && mesh[p] < w && mesh[p + 1] < h }
        val rows = (0 until NY).filter { j -> (0 until NX).any { shown(it, j) } }
        val cols = (0 until NX).filter { i -> (0 until NY).any { shown(i, it) } }
        if (rows.size < NY / 3 || cols.size < NX / 3) return null
        val top = rows.first(); val high = rows.last() - top; val left = cols.first(); val wide = cols.last() - left
        val out = DoubleArray(mesh.size)
        for (j in 0 until NY) for (i in 0 until NX) {
            val a = left + wide * i / (NX - 1.0); val b = top + high * j / (NY - 1.0)
            val x = min(a.toInt(), NX - 2); val y = min(b.toInt(), NY - 2); val p = a - x; val q = b - y; val n = 2 * (y * NX + x)
            for (c in 0..1) out[2 * (j * NX + i) + c] = (mesh[n + c] * (1 - p) + mesh[n + 2 + c] * p) * (1 - q) + (mesh[n + 2 * NX + c] * (1 - p) + mesh[n + 2 * NX + 2 + c] * p) * q
        }
        return Triple(out, high / (NY - 1.0), wide / (NX - 1.0))
    }

    /** The flat page, [ow] x [oh] pixels, out of the photo [src] ([w] x [h]) that is [k] times as large as the one given to [find]. */
    fun row(m: Mesh, k: Float, src: (Int, Int) -> Int, w: Int, h: Int, ow: Int, oh: Int, y: Int, out: IntArray) {
        val v = (y + 0.5f) / oh * (m.ny - 1); val j = min(v.toInt(), m.ny - 2); val q = v - j
        val a = 2 * j * m.nx; val b = a + 2 * m.nx
        for (x in 0 until ow) {
            val u = (x + 0.5f) / ow * (m.nx - 1); val i = min(u.toInt(), m.nx - 2); val p = u - i
            val t = m.at; val c = 2 * i
            val sx = ((t[a + c] * (1 - p) + t[a + c + 2] * p) * (1 - q) + (t[b + c] * (1 - p) + t[b + c + 2] * p) * q) * k - 0.5f
            val sy = ((t[a + c + 1] * (1 - p) + t[a + c + 3] * p) * (1 - q) + (t[b + c + 1] * (1 - p) + t[b + c + 3] * p) * q) * k - 0.5f
            if (sx < 0 || sy < 0 || sx > w - 1 || sy > h - 1) { out[x] = 0; continue }
            val x0 = min(sx.toInt(), w - 2); val y0 = min(sy.toInt(), h - 2)
            val fx = ((sx - x0) * 256).toInt(); val fy = ((sy - y0) * 256).toInt()
            val c00 = src(x0, y0); val c10 = src(x0 + 1, y0); val c01 = src(x0, y0 + 1); val c11 = src(x0 + 1, y0 + 1)
            val w11 = fx * fy; val w10 = fx * 256 - w11; val w01 = fy * 256 - w11; val w00 = 65536 - w11 - w10 - w01
            fun ch(s: Int) = (((c00 shr s) and 255) * w00 + ((c10 shr s) and 255) * w10 + ((c01 shr s) and 255) * w01 + ((c11 shr s) and 255) * w11 + 32768) ushr 16
            out[x] = (255 shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }
        // what the photo does not show is empty paper
        var x = 0
        while (x < ow) {
            if (out[x] != 0) { x++; continue }
            val a0 = x; while (x < ow && out[x] == 0) x++
            val near = ArrayList<Int>()
            for (i in max(0, a0 - 60) until a0) near += out[i]
            for (i in x until min(ow, x + 60)) if (out[i] != 0) near += out[i]
            val side = if (a0 + x > ow) 1 else 0
            val o = 3 * side
            if (near.size >= 20) {
                val best = near.sortedByDescending { grey(it) }.subList(near.size / 10, near.size / 2)
                val n = FloatArray(3) { c -> best.sumOf { (it shr (16 - 8 * c)) and 255 } / best.size.toFloat() }
                // it changes slowly, so that a printed line that runs out of the photo leaves no trace
                val first = m.paper[o] < 0 || n[1] > 1.07f * m.paper[o + 1]
                for (c in 0..2) m.paper[o + c] = if (first) n[c] else m.paper[o + c] + (n[c] - m.paper[o + c]).coerceIn(-0.4f, 0.4f)
                if (y > 0 && m.blank == y) m.top = (255 shl 24) or (n[0].toInt() shl 16) or (n[1].toInt() shl 8) or n[2].toInt()
            }
            val c = if (m.paper[o] < 0) -1 else (255 shl 24) or (m.paper[o].toInt() shl 16) or (m.paper[o + 1].toInt() shl 8) or m.paper[o + 2].toInt()
            if (m.paper[o] < 0 && a0 == 0 && x == ow && m.blank == y) m.blank = y + 1
            for (i in a0 until x) out[i] = c
        }
    }

    // ---------------------------------------------------------------- the page the work is done on
    /** A page of [w] x [h] pixels with a margin around it, and the coarse grid its shifts are kept on. */
    private class Space(val w: Int, val h: Int, margin: Float) {
        val mx = (w * margin).toInt(); val my = (h * margin).toInt()
        val fw = w + 2 * mx; val fh = h + 2 * my
        val gw = fw / CELL + 2; val gh = fh / CELL + 2
        fun corners() = doubleArrayOf(mx.toDouble(), my.toDouble(), (mx + w).toDouble(), my.toDouble(), (mx + w).toDouble(), (my + h).toDouble(), mx.toDouble(), (my + h).toDouble())
        fun x(i: Int) = mx + w * i / (NX - 1.0)
        fun y(j: Int) = my + h * j / (NY - 1.0)

        fun value(d: DoubleArray, x: Double, y: Double): Double {
            val a = (x / CELL).coerceIn(0.0, gw - 1.001); val b = (y / CELL).coerceIn(0.0, gh - 1.001)
            val i = a.toInt(); val j = b.toInt(); val p = a - i; val q = b - j; val n = j * gw + i
            return (d[n] * (1 - p) + d[n + 1] * p) * (1 - q) + (d[n + gw] * (1 - p) + d[n + gw + 1] * p) * q
        }

        /** The place on the photo of the point [x], [y] by the [mesh]; goes on straight in the margin. */
        fun look(mesh: DoubleArray, x: Double, y: Double, o: DoubleArray) {
            val a = (x - mx) / w * (NX - 1); val b = (y - my) / h * (NY - 1)
            val i = a.toInt().coerceIn(0, NX - 2); val j = b.toInt().coerceIn(0, NY - 2); val p = a - i; val q = b - j
            val n = 2 * (j * NX + i); val m = n + 2 * NX
            for (c in 0..1) o[c] = (mesh[n + c] * (1 - p) + mesh[n + 2 + c] * p) * (1 - q) + (mesh[m + c] * (1 - p) + mesh[m + 2 + c] * p) * q
        }

        /** The page in grey, -1 where the photo does not reach. */
        inline fun picture(px: IntArray, w: Int, h: Int, where: (Double, Double, DoubleArray) -> Unit): FloatArray {
            val out = FloatArray(fw * fh); val o = DoubleArray(2)
            for (y in 0 until fh) for (x in 0 until fw) {
                where(x + 0.5, y + 0.5, o)
                val a = (o[0] - 0.5).toFloat(); val b = (o[1] - 0.5).toFloat()
                if (!(a >= 0 && b >= 0 && a < w - 1 && b < h - 1)) { out[y * fw + x] = -1f; continue }
                val i = a.toInt(); val j = b.toInt(); val p = a - i; val q = b - j; val n = j * w + i
                out[y * fw + x] = (grey(px[n]) * (1 - p) + grey(px[n + 1]) * p) * (1 - q) + (grey(px[n + w]) * (1 - p) + grey(px[n + w + 1]) * p) * q
            }
            return out
        }
    }
    private const val CELL = 40

    private fun grey(c: Int) = ((c shr 16) and 255) * 0.299f + ((c shr 8) and 255) * 0.587f + (c and 255) * 0.114f

    // ---------------------------------------------------------------- the sheet on the photo
    /**
     * [quad]: corners from the top left clockwise, also outside the photo. [sides]: what is seen of the edges on the
     * left, bottom, right and top as points x, y; empty for a side the photo cuts off. [frame]: the outline of the part
     * the photo shows: top, right, bottom and left side as points x, y, clockwise, each up to where the next one starts.
     */
    class Sheet internal constructor(internal val quad: DoubleArray, internal val sides: List<FloatArray>, val frame: List<FloatArray>) {
        /** The photo cuts off a whole side of the sheet. */
        val open get() = sides.any { it.isEmpty() }
    }

    /** The sheet of paper on the photo, or null when its edges are not seen. A smaller copy ([quick]: only clear edges) is enough. */
    fun outline(px: IntArray, w: Int, h: Int, quick: Boolean = false): Sheet? =
        // a sheet on a table as white as itself has faint edges
        sheet(px, w, h, 0.08f) ?: if (quick) null else sheet(px, w, h, 0.025f)

    /** The sheet inside the [frame] a user has put on the photo of [w] x [h] pixels. */
    fun sheet(frame: List<FloatArray>, w: Int, h: Int): Sheet {
        val quad = DoubleArray(8) { frame[it / 2][it % 2].toDouble() }
        val near = 0.006f * max(w, h)
        val sides = List(4) { side ->
            // in the direction of [Sheet.sides]
            val f = frame[3 - side]; val n = f.size / 2; val out = ArrayList<Float>()
            for (i in n - 1 downTo 0) {
                val x = f[2 * i]; val y = f[2 * i + 1]
                // the border of the photo is no edge
                if (i >= n / 40 && i < n - n / 40 && x > near && y > near && x < w - near && y < h - near) { out += x; out += y }
            }
            if (out.size > n / 2) out.toFloatArray() else FloatArray(0)
        }
        return Sheet(widen(quad, sides), sides, frame)
    }

    /** Where the photo cuts off a side, the page goes on a little, so that nothing is lost when it is straightened. */
    private fun widen(quad: DoubleArray, sides: List<FloatArray>): DoubleArray {
        val q = quad.copyOf()
        for ((side, s) in sides.withIndex()) if (s.isEmpty()) {
            // corners at the ends of the side, and those across from them
            val (a, b) = when (side) { 0 -> 0 to 3; 1 -> 3 to 2; 2 -> 2 to 1; else -> 1 to 0 }
            val (c, d) = when (side) { 0 -> 1 to 2; 1 -> 0 to 1; 2 -> 3 to 0; else -> 2 to 3 }
            for (o in 0..1) { q[2 * a + o] += 0.03 * (quad[2 * a + o] - quad[2 * c + o]); q[2 * b + o] += 0.03 * (quad[2 * b + o] - quad[2 * d + o]) }
        }
        return q
    }

    private fun sheet(px: IntArray, pw: Int, ph: Int, jump: Float): Sheet? {
        // a small copy
        val k = min(1f, 640f / max(pw, ph)); val w = (pw * k).toInt(); val h = (ph * k).toInt()
        if (w < 100 || h < 100) return null
        val r = FloatArray(w * h); val g = FloatArray(w * h); val b = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val x0 = x * pw / w; val x1 = max(x0 + 1, (x + 1) * pw / w); val y0 = y * ph / h; val y1 = max(y0 + 1, (y + 1) * ph / h)
            var sr = 0; var sg = 0; var sb = 0
            for (v in y0 until y1) for (u in x0 until x1) { val c = px[v * pw + u]; sr += (c shr 16) and 255; sg += (c shr 8) and 255; sb += c and 255 }
            val n = (x1 - x0) * (y1 - y0); val i = y * w + x
            r[i] = sr.toFloat() / n; g[i] = sg.toFloat() / n; b[i] = sb.toFloat() / n
        }
        val l = FloatArray(w * h) { r[it] * 0.299f + g[it] * 0.587f + b[it] * 0.114f }
        val lg = Inpaint.boxBlur(FloatArray(w * h) { ln(l[it] + 6f) }, w, h, 1)

        // the colour of the paper: that of the brighter part of the middle
        val mid = ArrayList<Int>()
        for (y in h / 5 until h - h / 5) for (x in w / 5 until w - w / 5) mid += y * w + x
        val t = mid.map { l[it] }.sorted().let { it[it.size * 7 / 10] }
        val light = mid.filter { l[it] >= t }
        fun median(f: (Int) -> Float) = light.map(f).sorted()[light.size / 2]
        val tr = median { r[it] / max(1f, l[it]) }; val tb = median { b[it] / max(1f, l[it]) }; val tl = median { l[it] }

        // everything like it up to the next edge
        val ok = BooleanArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x; val v = max(1f, l[i])
            val gx = if (x in 1 until w - 1) lg[i + 1] - lg[i - 1] else 0f; val gy = if (y in 1 until h - 1) lg[i + w] - lg[i - w] else 0f
            ok[i] = l[i] > 0.3f * tl && abs(r[i] / v - tr) < 0.13f && abs(b[i] / v - tb) < 0.13f && hypot(gx, gy) < jump
        }
        // the largest area may be the table around the sheet
        // faint edges have gaps: they are closed
        val gap = if (jump < 0.05f) 2 else 0
        for (a in areas(if (gap > 0) grow(ok, w, h, gap, false) else ok, w, h, w * h / 30)) shape(if (gap > 0) grow(a, w, h, gap, true) else a, lg, w, h, jump)?.let { s ->
            val kx = pw.toDouble() / w; val ky = ph.toDouble() / h
            return Sheet(DoubleArray(8) { s.quad[it] * (if (it % 2 == 0) kx else ky) }, s.sides.map { c ->
                val m = c.size / 2 / 4
                FloatArray(2 * m) { c[2 * (4 * (it / 2)) + it % 2] * (if (it % 2 == 0) kx else ky).toFloat() }
            }, s.frame.map { c -> FloatArray(c.size) { (c[it] * (if (it % 2 == 0) kx else ky)).toFloat().coerceIn(0f, (if (it % 2 == 0) pw else ph).toFloat()) } })
        }
        return null
    }

    /** The sheet whose paper is [area], when that has four sides with something darker beyond them. */
    private fun shape(area: BooleanArray, lg: FloatArray, w: Int, h: Int, jump: Float): Sheet? {
        // what is printed on it belongs to it, also when it runs out of the photo; thin strips outside do not
        var a = grow(grow(filled(area, w, h), w, h, 4, true), w, h, 4, false)
        a = filled(a, w, h)
        a = grow(grow(a, w, h, 4, false), w, h, 4, true)
        a = areas(a, w, h, 1).firstOrNull() ?: return null
        val size = a.count { it }
        if (size < w * h * 0.12f || size > w * h * 0.985f) return null

        val c = outline(a, w, h) ?: return null
        val n = c.size / 2; val far = max(6, (0.035f * max(w, h)).toInt())
        fun cx(i: Int) = c[2 * ((i % n + n) % n)]
        fun cy(i: Int) = c[2 * ((i % n + n) % n) + 1]
        if (n < 8 * far) return null
        val turn = FloatArray(n) { i ->
            val ax = cx(i) - cx(i - far); val ay = cy(i) - cy(i - far); val bx = cx(i + far) - cx(i); val by = cy(i + far) - cy(i)
            abs(atan2(ax * by - ay * bx, ax * bx + ay * by)) * 180 / PI.toFloat()
        }
        val cut = BooleanArray(n)
        for (i in 0 until n) {
            if (cx(i) < 3 || cy(i) < 3 || cx(i) > w - 3 || cy(i) > h - 3) { cut[i] = true; continue }
            if (turn[i] > 38 && (i - far..i + far).all { turn[(it + n) % n] <= turn[i] }) for (j in i - 2..i + 2) cut[(j + n) % n] = true
        }
        val start = cut.indexOfFirst { it }; if (start < 0) return null
        // the pieces between the corners go to the side they run along
        val parts = List(4) { ArrayList<IntRange>() }
        var from = start + 1
        for (i in start + 1..start + n) if (cut[i % n]) {
            if (i - from > far) {
                val dx = cx(i - 1) - cx(from); val dy = cy(i - 1) - cy(from)
                val deg = atan2(dy, dx) * 180 / PI.toFloat()
                for ((side, to) in intArrayOf(90, 0, -90, 180).withIndex()) if (abs((deg - to + 540) % 360 - 180) < 42) { parts[side] += from until i; break }
            }
            from = i + 1
        }
        val cutOff = BooleanArray(4)
        // the first and the last point of each side on the outline
        val ends = Array(4) { IntArray(2) }
        val whole = parts.mapIndexed { side, p ->
            if (p.sumOf { it.last - it.first + 1 } < 0.3f * (if (side % 2 == 0) h else w)) {
                // the photo ends before the sheet does
                p.clear()
                val rim = { i: Int -> when (side) { 0 -> cx(i) < 3; 1 -> cy(i) > h - 3; 2 -> cx(i) > w - 3; else -> cy(i) < 3 } }
                val on = (0 until n).filter(rim); if (on.isEmpty()) return null
                // the outline may start in the middle of it: it begins after the longest way elsewhere
                val s = on.indices.maxByOrNull { on[it] - (if (it == 0) on.last() - n else on[it - 1]) }!!
                p += on[s]..(if (s == 0) on.last() else on[s - 1] + n); cutOff[side] = true
                if (cutOff.count { it } > 1) return null
            }
            // in the direction of the outline: down, right, up, left
            fun key(q: IntRange): Float = when (side) { 0 -> cy(q.first); 1 -> cx(q.first); 2 -> -cy(q.first); else -> -cx(q.first) }
            val on = p.sortedBy(::key).flatten()
            val f = FloatArray(2 * on.size) { if (it % 2 == 0) cx(on[it / 2]) else cy(on[it / 2]) }
            val keep = if (cutOff[side]) on.indices else trueEnds(f)
            ends[side][0] = on[keep.first]; ends[side][1] = on[keep.last]
            f to keep
        }
        val sides = whole.map { (f, keep) -> f.copyOfRange(2 * keep.first, 2 * keep.last + 2) }
        for ((i, s) in sides.withIndex()) {
            val len = hypot(s[s.size - 2] - s[0], s[s.size - 1] - s[1])
            if (len < 0.3f * (if (i % 2 == 0) h else w)) return null
            if (!cutOff[i] && !edge(s, lg, w, h, 0.75f * jump, if (jump < 0.05f) 4f else 6f)) return null
        }
        fun corner(p: Int, q: Int): DoubleArray? {
            val near = whole[p].first.let { u -> val v = whole[q].first; hypot(u[u.size - 2] - v[0], u[u.size - 1] - v[1]) < 0.04f * max(w, h) }
            val part = if (near) 0.08f else 0.2f
            return cross(tail(sides[p], true, part), tail(sides[q], false, part))
        }
        val tl4 = corner(3, 0) ?: return null; val bl = corner(0, 1) ?: return null; val br = corner(1, 2) ?: return null; val tr4 = corner(2, 3) ?: return null
        val quad = tl4 + tr4 + br + bl
        for (i in 0 until 4) {
            if (quad[2 * i] < -0.35 * w || quad[2 * i] > 1.35 * w || quad[2 * i + 1] < -0.35 * h || quad[2 * i + 1] > 1.35 * h) return null
            // a proper four-sided shape
            val a1 = (i + 1) % 4; val a2 = (i + 2) % 4
            val z = (quad[2 * a1] - quad[2 * i]) * (quad[2 * a2 + 1] - quad[2 * a1 + 1]) - (quad[2 * a1 + 1] - quad[2 * i + 1]) * (quad[2 * a2] - quad[2 * a1])
            if (z <= 0) return null
        }
        val seen = sides.mapIndexed { i, s -> if (cutOff[i]) FloatArray(0) else s }
        return Sheet(widen(quad, seen), seen, frame(c, quad, w, h, far, ends) ?: return null)
    }

    /**
     * The points of the side [s] without steps near its ends: something white beside a corner of the sheet, or a corner
     * that is folded, leads the outline away from the line the edge runs along.
     */
    private fun trueEnds(s: FloatArray): IntRange {
        val n = s.size / 2; if (n < 40) return 0 until n
        fun cut(at: (Int) -> Int): Int {
            // counted from the middle to the end
            fun x(i: Int) = s[2 * at(i)]
            fun y(i: Int) = s[2 * at(i) + 1]
            val a = (0.6f * n).toInt(); val b = (0.8f * n).toInt()
            val dx = x(b) - x(a); val dy = y(b) - y(a); val len = hypot(dx, dy); if (len == 0f) return n - 1
            for (i in b until n - 3) {
                val ux = x(i + 3) - x(i - 3); val uy = y(i + 3) - y(i - 3)
                // more than 40 degrees off
                if (ux * dx + uy * dy < 0.766f * len * hypot(ux, uy)) return i - 3
            }
            return n - 1
        }
        return n - 1 - cut { n - 1 - it }..cut { it }
    }

    /** The outline [c] of a sheet in four pieces, from corner to corner of [quad], as [Sheet.frame]; [ends]: where its sides start and end. */
    private fun frame(c: FloatArray, quad: DoubleArray, w: Int, h: Int, far: Int, ends: Array<IntArray>): List<FloatArray>? {
        val n = c.size / 2
        // the outline is round at the corners: they are put back
        val inside = BooleanArray(4) { quad[2 * it] > 0 && quad[2 * it + 1] > 0 && quad[2 * it] < w && quad[2 * it + 1] < h }
        val at = IntArray(4) { k -> (0 until n).minByOrNull { hypot(c[2 * it] - quad[2 * k], c[2 * it + 1] - quad[2 * k + 1]) }!! }
        // it runs a little inside the edge
        val out = FloatArray(2 * n) { k ->
            val i = k / 2; val a = 2 * ((i + n - 4) % n); val b = 2 * ((i + 4) % n)
            val dx = c[b] - c[a]; val dy = c[b + 1] - c[a + 1]; val len = max(0.1f, hypot(dx, dy))
            if (k % 2 == 0) (c[k] - dy / len * 2f).coerceIn(0f, w.toFloat()) else (c[k] + dx / len * 2f).coerceIn(0f, h.toFloat())
        }
        // the outline goes the other way round: top left, bottom left, bottom right, top right
        fun way(from: Int, to: Int) = (at[to] - at[from] + n) % n
        if (way(0, 3) + way(3, 2) + way(2, 1) + way(1, 0) != n) return null
        return List(4) { k ->
            val a = k; val b = (k + 1) % 4; val len = way(b, a)
            if (len < far) return null
            val side = ArrayList<Float>()
            fun point(i: Int) { val j = 2 * (((at[a] - i) % n + n) % n); side += out[j]; side += out[j + 1] }
            fun corner(q: Int) { side += quad[2 * q].toFloat(); side += quad[2 * q + 1].toFloat() }
            if (inside[a]) corner(a) else point(0)
            // up to a corner on the photo only what belongs to the side
            fun way(i: Int) = ((at[a] - i) % n + n) % n
            val from = way(ends[3 - k][1]).let { if (!inside[a] || it > len / 2) 0 else it }
            val to = way(ends[3 - k][0]).let { if (!inside[b] || it < len / 2 || it > len) len else it }
            for (i in max(4, from)..min(len - 4, to) step 4) point(i)
            if (inside[b]) corner(b) else point(len)
            side.toFloatArray()
        }
    }

    /** True when it is darker, or at least another thing, on the outer side along most of [s]. */
    private fun edge(s: FloatArray, lg: FloatArray, w: Int, h: Int, least: Float, near: Float): Boolean {
        val n = s.size / 2; var seen = 0; var good = 0
        for (i in 6 until n - 6 step 4) {
            val dx = s[2 * i + 12] - s[2 * i - 12]; val dy = s[2 * i + 13] - s[2 * i - 11]; val len = hypot(dx, dy); if (len == 0f) continue
            val nx = -dy / len; val ny = dx / len   // out of the sheet
            fun at(d: Float): Float { val x = (s[2 * i] + nx * d).toInt(); val y = (s[2 * i + 1] + ny * d).toInt(); return if (x in 0 until w && y in 0 until h) lg[y * w + x] else -1f }
            val o1 = at(near); val o2 = at(near + 2.5f); if (o1 < 0 || o2 < 0) continue
            seen++
            if (max(at(-6f), at(-9f)) - max(o1, o2) > least) good++
        }
        return seen < 5 || good > 0.6f * seen
    }

    /** The line along the end (or the start) of [s]: a point and a direction. */
    private fun tail(s: FloatArray, end: Boolean, part: Float): DoubleArray {
        val n = s.size / 2; val m = min(n - 4, max(8, (n * part).toInt())); val o = if (end) n - 2 - m else 2
        var mx = 0.0; var my = 0.0
        for (i in o until o + m) { mx += s[2 * i]; my += s[2 * i + 1] }
        mx /= m; my /= m
        var xx = 0.0; var yy = 0.0; var xy = 0.0
        for (i in o until o + m) { val x = s[2 * i] - mx; val y = s[2 * i + 1] - my; xx += x * x; yy += y * y; xy += x * y }
        val a = 0.5 * atan2(2 * xy, xx - yy)
        return doubleArrayOf(mx, my, kotlin.math.cos(a), kotlin.math.sin(a))
    }

    private fun cross(a: DoubleArray, b: DoubleArray): DoubleArray? {
        val det = a[2] * b[3] - a[3] * b[2]
        if (abs(det) < 0.4) return null
        val t = ((b[0] - a[0]) * b[3] - (b[1] - a[1]) * b[2]) / det
        return doubleArrayOf(a[0] + a[2] * t, a[1] + a[3] * t)
    }

    /** The connected areas of [ok] of at least [least] pixels, the largest first. */
    private fun areas(ok: BooleanArray, w: Int, h: Int, least: Int): List<BooleanArray> {
        val label = IntArray(w * h); val stack = IntArray(w * h); var id = 0
        val found = ArrayList<Pair<Int, Int>>()
        for (s in ok.indices) {
            if (!ok[s] || label[s] != 0) continue
            id++; var sp = 0; var size = 0; stack[sp++] = s; label[s] = id
            while (sp > 0) {
                val p = stack[--sp]; size++; val x = p % w
                fun go(q: Int) { if (ok[q] && label[q] == 0) { label[q] = id; stack[sp++] = q } }
                if (x > 0) go(p - 1); if (x < w - 1) go(p + 1); if (p >= w) go(p - w); if (p < w * (h - 1)) go(p + w)
            }
            if (size >= least) found += size to id
        }
        return found.sortedByDescending { it.first }.take(4).map { (_, k) -> BooleanArray(w * h) { label[it] == k } }
    }

    /** [a] without holes. */
    private fun filled(a: BooleanArray, w: Int, h: Int): BooleanArray {
        val out = BooleanArray(w * h); val stack = IntArray(w * h); var sp = 0
        fun go(p: Int) { if (!a[p] && !out[p]) { out[p] = true; stack[sp++] = p } }
        for (x in 0 until w) { go(x); go(w * (h - 1) + x) }
        for (y in 0 until h) { go(y * w); go(y * w + w - 1) }
        while (sp > 0) {
            val p = stack[--sp]; val x = p % w
            if (x > 0) go(p - 1); if (x < w - 1) go(p + 1); if (p >= w) go(p - w); if (p < w * (h - 1)) go(p + w)
        }
        return BooleanArray(w * h) { !out[it] }
    }

    /** [a] made larger ([more]) or smaller by [r] pixels; the border of the photo does not count as an edge. */
    private fun grow(a: BooleanArray, w: Int, h: Int, r: Int, more: Boolean): BooleanArray {
        val t = BooleanArray(w * h); val out = BooleanArray(w * h)
        for (y in 0 until h) {
            var n = 0; for (x in 0 until min(r, w)) if (a[y * w + x] == more) n++
            for (x in 0 until w) {
                if (x + r < w && a[y * w + x + r] == more) n++
                if (x - r - 1 >= 0 && a[y * w + x - r - 1] == more) n--
                t[y * w + x] = (n > 0) == more
            }
        }
        for (x in 0 until w) {
            var n = 0; for (y in 0 until min(r, h)) if (t[y * w + x] == more) n++
            for (y in 0 until h) {
                if (y + r < h && t[(y + r) * w + x] == more) n++
                if (y - r - 1 >= 0 && t[(y - r - 1) * w + x] == more) n--
                out[y * w + x] = (n > 0) == more
            }
        }
        return out
    }

    /** The outline of [a]: down on the left, to the right along the bottom, up, and back along the top. */
    private fun outline(a: BooleanArray, w: Int, h: Int): FloatArray? {
        fun on(x: Int, y: Int) = x in 0 until w && y in 0 until h && a[y * w + x]
        val s = a.indexOfFirst { it }; if (s < 0) return null
        val sx = s % w; val sy = s / w
        var x = sx; var y = sy; var dx = 0; var dy = 1
        val raw = ArrayList<Int>()
        do {
            raw += x; raw += y
            x += dx; y += dy
            // the two pixels ahead: on the inner and on the outer side of the way
            val ix = dy; val iy = -dx
            fun ahead(inner: Boolean): Boolean {
                val vx = 2 * x + dx + (if (inner) ix else -ix); val vy = 2 * y + dy + (if (inner) iy else -iy)
                return on((vx - 1) / 2 + (if (vx < 1) -1 else 0), (vy - 1) / 2 + (if (vy < 1) -1 else 0))
            }
            if (ahead(false)) { dx = -ix; dy = -iy } else if (!ahead(true)) { dx = ix; dy = iy }
            if (raw.size > 8 * (w + h) * 4) return null
        } while (x != sx || y != sy || dx != 0 || dy != 1)
        // without the steps between pixels, a point about every pixel
        val n = raw.size / 2; if (n < 40) return null
        val out = ArrayList<Float>(); var lx = Float.NaN; var ly = 0f
        for (i in 0 until n) {
            var mx = 0f; var my = 0f
            for (k in -3..3) { val j = 2 * ((i + k + n) % n); mx += raw[j]; my += raw[j + 1] }
            mx /= 7; my /= 7
            if (lx.isNaN() || hypot(mx - lx, my - ly) >= 1f) { out += mx; out += my; lx = mx; ly = my }
        }
        return out.toFloatArray()
    }

    // ---------------------------------------------------------------- what is straight on the page
    /** Points of something that is straight on the flat page; at the place [goal] when that is known. */
    private class Curve(val x: DoubleArray, val y: DoubleArray, val weight: Double, val goal: Double? = null)

    /** Printed lines and rows of text of the [page]: those across, and those down. */
    private fun curves(page: FloatArray, s: Space, edges: Boolean): Pair<List<Curve>, List<Curve>> {
        val w = s.fw; val h = s.fh
        // ink: how much darker than the paper around it
        val soft = Inpaint.boxBlur(page, w, h, 1)
        val cw = w / 3; val ch = h / 3
        val small = FloatArray(cw * ch) { soft[(it / cw * 3 + 1) * w + it % cw * 3 + 1] }
        val even = Inpaint.boxBlur(lowest(highest(small, cw, ch, 4), cw, ch, 4), cw, ch, 4)
        val paper = FloatArray(w * h) { even[min(ch - 1, it / w / 3) * cw + min(cw - 1, it % w / 3)] }
        val v = FloatArray(w * h) { if (page[it] < 0) 0f else (1 - page[it] / max(1f, paper[it])).coerceIn(0f, 1f) }
        // nothing from beside the sheet, nor its edge
        val inside = BooleanArray(w * h) { page[it] >= 0 && paper[it] > 40 }
        val ok = grow(inside, w, h, 5, false)
        for (i in v.indices) if (!ok[i]) v[i] = 0f
        if (edges) for (y in 0 until h) for (x in 0 until w) if (x < s.mx + 8 || y < s.my + 8 || x > w - s.mx - 9 || y > h - s.my - 9) {
            // the bent sheet reaches into the margin and the table into the page: the first pass is careful
            if (x < s.mx / 2 || y < s.my / 2 || x > w - s.mx / 2 || y > h - s.my / 2) v[y * w + x] = 0f
        }
        val rows = ArrayList<Curve>(); val cols = ArrayList<Curve>()
        for (c in follow(rule(v, w, h), w, h, 0.05f, 60)) rows += c.curve(1.0, false)
        val t = turned(v, w, h)
        for (c in follow(rule(t, h, w), h, w, 0.05f, 60)) cols += c.curve(1.0, true)
        // rows of text run together into bands
        var band = v
        repeat(3) { band = blurRows(band, w, h, 14) }
        band = turned(band, w, h); repeat(3) { band = blurRows(band, h, w, 2) }; band = turned(band, h, w)
        for (c in follow(band, w, h, 0.06f, 50)) rows += c.curve(0.25, false)
        return rows to cols
    }

    private class Track(x0: Int, y0: Float) {
        val x = ArrayList<Int>().apply { add(x0) }; val y = ArrayList<Float>().apply { add(y0) }
        fun next(at: Int): Float {
            val n = y.size; val b = n - min(n, 25)
            val slope = if (n > 8) (y[n - 1] - y[b]) / max(1, x[n - 1] - x[b]) else 0f
            return y[n - 1] + slope * (at - x[n - 1])
        }
        fun curve(weight: Double, turned: Boolean): Curve {
            val n = (x.size + 7) / 8
            val a = DoubleArray(n) { x[8 * it] + 0.5 }; val b = DoubleArray(n) { y[8 * it] + 0.5 }
            return if (turned) Curve(b, a, weight) else Curve(a, b, weight)
        }
    }

    /** Follows the ridges of [r] from left to right. */
    private fun follow(r: FloatArray, w: Int, h: Int, least: Float, length: Int): List<Track> {
        var open = ArrayList<Track>(); val done = ArrayList<Track>()
        val peak = FloatArray(h); val used = BooleanArray(h)
        for (x in 0 until w) {
            for (y in 0 until h) {
                peak[y] = -1f; used[y] = false
                if (y < 2 || y > h - 3) continue
                val c = r[y * w + x]; if (c <= least) continue
                val a = r[(y - 1) * w + x]; val b = r[(y + 1) * w + x]
                if (c >= a && c > b) { val d = a - 2 * c + b; peak[y] = y + if (d < 0) (0.5f * (a - b) / d).coerceIn(-0.5f, 0.5f) else 0f }
            }
            val keep = ArrayList<Track>()
            for (t in open) {
                val to = t.next(x); var best = -1; var near = 1.6f
                for (y in max(0, to.toInt() - 2)..min(h - 1, to.toInt() + 3)) if (peak[y] >= 0 && !used[y] && abs(peak[y] - to) <= near) { near = abs(peak[y] - to); best = y }
                if (best >= 0) { used[best] = true; t.x += x; t.y += peak[best]; keep += t }
                else if (x - t.x.last() <= 6) keep += t
                else if (t.x.last() - t.x[0] >= length) done += t
            }
            for (y in 0 until h) if (peak[y] >= 0 && !used[y]) keep += Track(x, peak[y])
            open = keep
        }
        for (t in open) if (t.x.last() - t.x[0] >= length) done += t
        return done
    }

    /** Strong where a thin line runs across: dark along the row and light above and below. */
    private fun rule(v: FloatArray, w: Int, h: Int): FloatArray {
        val b = blurRows(v, w, h, 7); val o = FloatArray(w * h)
        for (y in 3 until h - 3) for (x in 0 until w) { val i = y * w + x; o[i] = b[i] - max(b[i - 3 * w], b[i + 3 * w]) }
        val out = FloatArray(w * h)
        for (y in 1 until h - 1) for (x in 0 until w) { val i = y * w + x; out[i] = 0.25f * (o[i - w] + o[i + w]) + 0.5f * o[i] }
        return out
    }

    private fun blurRows(v: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val out = FloatArray(w * h); val k = 1f / (2 * r + 1)
        for (y in 0 until h) {
            var s = 0f; val o = y * w
            for (x in 0 until min(r, w)) s += v[o + x]
            for (x in 0 until w) { if (x + r < w) s += v[o + x + r]; if (x - r - 1 >= 0) s -= v[o + x - r - 1]; out[o + x] = s * k }
        }
        return out
    }
    private fun turned(v: FloatArray, w: Int, h: Int): FloatArray { val o = FloatArray(w * h); for (y in 0 until h) for (x in 0 until w) o[x * h + y] = v[y * w + x]; return o }
    private fun highest(v: FloatArray, w: Int, h: Int, r: Int) = turned(peakRows(turned(peakRows(v, w, h, r, 1f), w, h), h, w, r, 1f), h, w)
    private fun lowest(v: FloatArray, w: Int, h: Int, r: Int) = turned(peakRows(turned(peakRows(v, w, h, r, -1f), w, h), h, w, r, -1f), h, w)
    private fun peakRows(v: FloatArray, w: Int, h: Int, r: Int, sign: Float): FloatArray {
        val out = FloatArray(w * h); val q = IntArray(w)
        for (y in 0 until h) {
            val o = y * w; var a = 0; var b = 0
            for (x in 0 until w + r) {
                if (x < w) { val c = v[o + x] * sign; while (b > a && v[o + q[b - 1]] * sign <= c) b--; q[b++] = x }
                val at = x - r; if (at < 0) continue
                while (q[a] < at - r) a++
                out[o + at] = v[o + q[a]]
            }
        }
        return out
    }

    // ---------------------------------------------------------------- the shift that makes it straight
    /** The part of the points of [rows] that the shift [dy] brings to the height of their row. */
    private fun straight(s: Space, rows: List<Curve>, dy: DoubleArray): Double {
        var good = 0; var all = 0
        for (c in rows) {
            val y = DoubleArray(c.x.size) { c.y[it] + s.value(dy, c.x[it], c.y[it]) }; val mid = y.sorted()[y.size / 2]
            all += y.size; good += y.count { abs(it - mid) < 3 }
        }
        return if (all == 0) 0.0 else good.toDouble() / all
    }

    /**
     * The shift of x ([down]) or y on the grid of [s] after which every curve has one x (or y) all along.
     * [stiff]: how much the paper resists sharp bends. [loose]: no edges hold the page in its place, so it keeps
     * its size by itself, and its right angles to the shift [other] found before.
     */
    private fun solve(s: Space, curves: List<Curve>, down: Boolean, stiff: Double, loose: Boolean, other: DoubleArray?): DoubleArray {
        val gw = s.gw; val gh = s.gh; val nodes = gw * gh
        val count = curves.sumOf { it.x.size }
        val node = IntArray(count); val part = DoubleArray(4 * count); val at = DoubleArray(count); val own = IntArray(count); val base = DoubleArray(count); val w = DoubleArray(count)
        var free = 0; var k = 0
        val place = IntArray(curves.size) { if (curves[it].goal == null) nodes + free++ else -1 }
        for ((c, q) in curves.withIndex()) for (i in q.x.indices) {
            val a = (q.x[i] / CELL).coerceIn(0.0, gw - 1.001); val b = (q.y[i] / CELL).coerceIn(0.0, gh - 1.001)
            val x = a.toInt(); val y = b.toInt(); val f = a - x; val g = b - y
            node[k] = y * gw + x; part[4 * k] = (1 - f) * (1 - g); part[4 * k + 1] = f * (1 - g); part[4 * k + 2] = (1 - f) * g; part[4 * k + 3] = f * g
            at[k] = (if (down) q.x[i] else q.y[i]) - (q.goal ?: 0.0); own[k] = place[c]; base[k] = q.weight; w[k] = q.weight; k++
        }
        val n = nodes + free
        val z = DoubleArray(n)
        // start: each curve at its own middle
        run { var o = 0; for ((c, q) in curves.withIndex()) { if (place[c] >= 0) { var m = 0.0; for (i in q.x.indices) m += at[o + i]; z[place[c]] = m / q.x.size }; o += q.x.size } }
        fun shift(v: DoubleArray, p: Int): Double {
            val i = node[p]
            return v[i] * part[4 * p] + v[i + 1] * part[4 * p + 1] + v[i + gw] * part[4 * p + 2] + v[i + gw + 1] * part[4 * p + 3] - (if (own[p] >= 0) v[own[p]] else 0.0)
        }
        fun add(to: DoubleArray, p: Int, e: Double) {
            val i = node[p]
            to[i] += e * part[4 * p]; to[i + 1] += e * part[4 * p + 1]; to[i + gw] += e * part[4 * p + 2]; to[i + gw + 1] += e * part[4 * p + 3]
            if (own[p] >= 0) to[own[p]] -= e
        }
        val size = 0.5; val square = 0.1
        val s2 = stiff * stiff; val sx = 1.96 * s2
        val sq = object {
            // bending along, across and twisting
            fun times(v: DoubleArray, to: DoubleArray) {
                for (y in 0 until gh) for (x in 0 until gw) {
                    val i = y * gw + x
                    to[i] += 1e-5 * v[i]
                    if (x in 1 until gw - 1) { val e = s2 * (v[i - 1] - 2 * v[i] + v[i + 1]); to[i - 1] += e; to[i] -= 2 * e; to[i + 1] += e }
                    if (y in 1 until gh - 1) { val e = s2 * (v[i - gw] - 2 * v[i] + v[i + gw]); to[i - gw] += e; to[i] -= 2 * e; to[i + gw] += e }
                    if (x < gw - 1 && y < gh - 1) { val e = sx * (v[i] - v[i + 1] - v[i + gw] + v[i + gw + 1]); to[i] += e; to[i + 1] -= e; to[i + gw] -= e; to[i + gw + 1] += e }
                }
                if (loose) for (i in 0 until nodes) {
                    if (if (down) i % gw < gw - 1 else i < nodes - gw) { val j = if (down) i + 1 else i + gw; val e = size * (v[j] - v[i]); to[j] += e; to[i] -= e }
                    if (down && i < nodes - gw) { val e = square * (v[i + gw] - v[i]); to[i + gw] += e; to[i] -= e }
                }
            }
        }
        fun apply(v: DoubleArray, to: DoubleArray) { to.fill(0.0); for (p in 0 until count) add(to, p, w[p] * shift(v, p)); sq.times(v, to) }
        val r = DoubleArray(n); val d = DoubleArray(n); val q = DoubleArray(n); val m = DoubleArray(n)
        for (round in 0 until 6) {
            // conjugate gradients
            apply(z, q); for (i in 0 until n) r[i] = -q[i]
            for (p in 0 until count) add(r, p, -w[p] * at[p])
            if (loose && down && other != null) for (i in 0 until nodes - gw) if (i % gw < gw - 1) { val e = -square * (other[i + 1] - other[i]); r[i + gw] += e; r[i] -= e }
            m.fill(1e-5)
            for (p in 0 until count) { for (c in 0..3) { val i = node[p] + (c and 1) + (c shr 1) * gw; m[i] += w[p] * part[4 * p + c] * part[4 * p + c] }; if (own[p] >= 0) m[own[p]] += w[p] }
            for (i in 0 until nodes) m[i] += 12 * s2 + 4 * sx + (if (loose) 2 * (size + square) else 0.0)
            var rz = 0.0; for (i in 0 until n) { d[i] = r[i] / m[i]; rz += r[i] * d[i] }
            val stop = rz * 1e-8 + 1e-9
            for (step in 0 until (if (round < 4) 200 else 700)) {
                if (rz <= stop) break
                apply(d, q)
                var dq = 0.0; for (i in 0 until n) dq += d[i] * q[i]
                if (dq <= 0) break
                val a = rz / dq; var nz = 0.0
                for (i in 0 until n) { z[i] += a * d[i]; r[i] -= a * q[i]; nz += r[i] * r[i] / m[i] }
                val b = nz / rz; rz = nz
                for (i in 0 until n) d[i] = r[i] / m[i] + b * d[i]
            }
            // what does not fit the rest is no line of the page
            val wide = doubleArrayOf(20.0, 10.0, 5.0, 3.0, 2.0, 2.0)[round]
            for (p in 0 until count) {
                val e = (at[p] + shift(z, p)) / (if (own[p] < 0) max(8.0, wide) else wide)
                w[p] = base[p] / ((1 + e * e) * (1 + e * e))
            }
        }
        return z.copyOf(nodes)
    }

    // ---------------------------------------------------------------- the sheet in space
    /**
     * True lengths of the steps of the mesh down (or [across]) the sheet, as parts of its size the other way, or
     * null when they cannot be told. The lines of the page at right angles to them are parallel in space and of
     * one length, so each shows how far it is from the camera.
     */
    private fun lengths(mesh: DoubleArray, cx: Double, cy: Double, f: Double, across: Boolean): DoubleArray? {
        val n = if (across) NX else NY; val m = if (across) NY else NX
        val a = (m * 0.12).toInt(); val b = m - 1 - a
        fun ray(i: Int, j: Int): DoubleArray { val p = 2 * (if (across) j * NX + i else i * NX + j); return doubleArrayOf((mesh[p] - cx) / f, (mesh[p + 1] - cy) / f, 1.0) }
        // the direction those lines share: at right angles to the plane through the eye and each of them
        val s = DoubleArray(9)
        val l = List(n) { ray(it, a) }; val r = List(n) { ray(it, b) }
        for (i in 0 until n) {
            val c = doubleArrayOf(l[i][1] * r[i][2] - l[i][2] * r[i][1], l[i][2] * r[i][0] - l[i][0] * r[i][2], l[i][0] * r[i][1] - l[i][1] * r[i][0])
            val k = sqrt(c[0] * c[0] + c[1] * c[1] + c[2] * c[2]); if (k == 0.0) return null
            for (u in 0..2) for (v in 0..2) s[3 * u + v] += c[u] * c[v] / (k * k)
        }
        var e = least(s) ?: return null
        if (e[0] * (r[0][0] - l[0][0]) + e[1] * (r[0][1] - l[0][1]) < 0) e = doubleArrayOf(-e[0], -e[1], -e[2])
        val span = (b - a) / (m - 1.0)
        val x = Array(3) { DoubleArray(n) }
        for (i in 0 until n) {
            // the two distances whose difference is the line
            val p = l[i]; val q = r[i]
            fun dot(g: DoubleArray, k: DoubleArray) = g[0] * k[0] + g[1] * k[1] + g[2] * k[2]
            val pp = dot(p, p); val qq = dot(q, q); val pq = dot(p, q); val pe = -dot(p, e) * span; val qe = dot(q, e) * span
            val det = pp * qq - pq * pq; if (det < 1e-9) return null
            val zp = (pe * qq + pq * qe) / det; val zq = (pp * qe + pq * pe) / det
            if (zp <= 0 || zq <= 0) return null
            for (c in 0..2) x[c][i] = (zp * p[c] + zq * q[c]) / 2
        }
        for (c in 0..2) x[c] = smoothed(x[c], 8)
        val d = DoubleArray(n - 1) { hypot(hypot(x[0][it + 1] - x[0][it], x[1][it + 1] - x[1][it]), x[2][it + 1] - x[2][it]) }
        val mean = d.sum() / d.size
        if (mean <= 0 || d.any { it < 0.45 * mean || it > 2 * mean }) return null
        return d
    }

    /** The direction in which the symmetric 3 x 3 matrix [s] is smallest. */
    private fun least(s: DoubleArray): DoubleArray? {
        val t = s[0] + s[4] + s[8]
        val m = DoubleArray(9) { (if (it % 4 == 0) t * 1e-7 else 0.0) + s[it] }
        val c0 = m[4] * m[8] - m[5] * m[7]; val c1 = m[5] * m[6] - m[3] * m[8]; val c2 = m[3] * m[7] - m[4] * m[6]
        val det = m[0] * c0 + m[1] * c1 + m[2] * c2; if (det == 0.0) return null
        val v = doubleArrayOf(c0, m[2] * m[7] - m[1] * m[8], m[1] * m[5] - m[2] * m[4], c1, m[0] * m[8] - m[2] * m[6], m[2] * m[3] - m[0] * m[5],
            c2, m[1] * m[6] - m[0] * m[7], m[0] * m[4] - m[1] * m[3])
        var e = doubleArrayOf(0.9, 0.4, 0.2)
        repeat(60) {
            val n = DoubleArray(3) { v[3 * it] * e[0] + v[3 * it + 1] * e[1] + v[3 * it + 2] * e[2] }
            val k = sqrt(n[0] * n[0] + n[1] * n[1] + n[2] * n[2]); if (k == 0.0 || k.isNaN()) return null
            e = DoubleArray(3) { n[it] / k }
        }
        return e
    }

    /** [v] as a curve of the degree [deg] (least squares on Legendre polynomials). */
    private fun smoothed(v: DoubleArray, deg: Int): DoubleArray {
        val n = v.size
        val basis = ArrayList<DoubleArray>()
        for (k in 0..deg) {
            val b = DoubleArray(n) { val t = 2.0 * it / (n - 1) - 1; if (k == 0) 1.0 else basis[k - 1][it] * t }
            for (c in basis) { var d = 0.0; for (i in 0 until n) d += b[i] * c[i]; for (i in 0 until n) b[i] -= d * c[i] }
            val l = sqrt(b.sumOf { it * it }); for (i in 0 until n) b[i] /= l
            basis += b
        }
        val out = DoubleArray(n)
        for (b in basis) { var d = 0.0; for (i in 0 until n) d += b[i] * v[i]; for (i in 0 until n) out[i] += d * b[i] }
        return out
    }

    /** The [mesh] with even steps on a sheet whose steps down (or [across]) have the true lengths [d]. */
    private fun respace(mesh: DoubleArray, d: DoubleArray, across: Boolean): DoubleArray {
        val n = d.size + 1; val total = d.sum(); val out = DoubleArray(mesh.size)
        var i = 0; var before = 0.0
        for (k in 0 until n) {
            val t = total * k / (n - 1)
            while (i < n - 2 && before + d[i] < t) { before += d[i]; i++ }
            val p = ((t - before) / d[i]).coerceIn(0.0, 1.0)
            for (j in 0 until (if (across) NY else NX)) for (c in 0..1) {
                fun at(q: Int) = 2 * (if (across) j * NX + q else q * NX + j) + c
                out[at(k)] = mesh[at(i)] * (1 - p) + mesh[at(i + 1)] * p
            }
        }
        return out
    }

    /** True when no part of the page is turned over. */
    private fun upright(m: DoubleArray): Boolean {
        for (j in 0 until NY - 1) for (i in 0 until NX - 1) {
            val a = 2 * (j * NX + i); val b = a + 2; val c = a + 2 * NX
            if ((m[b] - m[a]) * (m[c + 1] - m[a + 1]) - (m[b + 1] - m[a + 1]) * (m[c] - m[a]) <= 0) return false
        }
        return true
    }

    // ---------------------------------------------------------------- four corners
    private fun map(m: DoubleArray, x: Double, y: Double, o: DoubleArray, at: Int) {
        val z = m[6] * x + m[7] * y + 1
        o[at] = (m[0] * x + m[1] * y + m[2]) / z; o[at + 1] = (m[3] * x + m[4] * y + m[5]) / z
    }

    private fun homography(a: DoubleArray, b: DoubleArray): DoubleArray? {
        val m = Array(8) { DoubleArray(9) }
        for (i in 0 until 4) {
            val x = a[2 * i]; val y = a[2 * i + 1]; val u = b[2 * i]; val v = b[2 * i + 1]
            m[2 * i] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y, u)
            m[2 * i + 1] = doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -v * x, -v * y, v)
        }
        for (c in 0 until 8) {
            val p = (c until 8).maxByOrNull { abs(m[it][c]) }!!; val t = m[p]; m[p] = m[c]; m[c] = t
            if (abs(m[c][c]) < 1e-12) return null
            for (r in 0 until 8) if (r != c) { val k = m[r][c] / m[c][c]; if (k != 0.0) for (q in c..8) m[r][q] -= k * m[c][q] }
        }
        return DoubleArray(8) { m[it][8] / m[it][it] }
    }
}
