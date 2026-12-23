package com.bsm.scanner

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * AI object removal. Uses the LaMa inpainting model (ONNX, downloaded once on first use)
 * and falls back to a fast built-in fill when the model is not available.
 */
object Inpaint {
    private const val SIZE = 512
    const val MODEL_URL = "https://huggingface.co/Carve/LaMa-ONNX/resolve/main/lama_fp32.onnx"
    private var session: OrtSession? = null

    class Patch(val bitmap: Bitmap, val left: Int, val top: Int, val usedAi: Boolean)

    fun modelFile(ctx: Context) = File(File(ctx.filesDir, "models").apply { mkdirs() }, "lama_fp32.onnx")
    /** onnxruntime runs from Android 7; older phones use the built-in (non-AI) fill. */
    val supported get() = android.os.Build.VERSION.SDK_INT >= 24
    fun modelReady(ctx: Context) = supported && modelFile(ctx).let { it.exists() && it.length() > 50_000_000 }

    fun deleteModel(ctx: Context) {
        session?.close(); session = null
        modelFile(ctx).delete()
    }

    /** Downloads the model; [progress] gets (downloaded, total) bytes. Throws on failure. */
    fun download(ctx: Context, progress: (Long, Long) -> Unit, cancelled: () -> Boolean) {
        val dst = modelFile(ctx)
        val part = File(dst.path + ".part")
        var url = URL(MODEL_URL)
        var conn: HttpURLConnection
        var redirects = 0
        while (true) {
            conn = url.openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 20000
            conn.readTimeout = 30000
            val code = conn.responseCode
            if (code in 300..399 && redirects < 6) {
                url = URL(url, conn.getHeaderField("Location"))
                conn.disconnect(); redirects++
                continue
            }
            if (code != 200) throw RuntimeException("HTTP $code")
            break
        }
        val total = (if (android.os.Build.VERSION.SDK_INT >= 24) conn.contentLengthLong else conn.contentLength.toLong())
        conn.inputStream.use { inp ->
            part.outputStream().use { out ->
                val buf = ByteArray(256 * 1024)
                var done = 0L
                while (true) {
                    if (cancelled()) throw InterruptedException()
                    val n = inp.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    progress(done, total)
                }
            }
        }
        if (part.length() < 50_000_000) { part.delete(); throw RuntimeException("incomplete download") }
        part.renameTo(dst)
    }

    private fun session(ctx: Context): OrtSession? {
        session?.let { return it }
        if (!modelReady(ctx)) return null
        return try {
            val env = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(max(1, min(4, Runtime.getRuntime().availableProcessors())))
            }
            env.createSession(modelFile(ctx).absolutePath, opts).also { session = it }
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * img: page composite (ARGB), mask: same size, any non-transparent pixel = remove.
     * Returns a patch to draw (SRC_OVER) at (left, top), or null if the mask is empty.
     */
    fun run(ctx: Context, img: Bitmap, mask: Bitmap, useAi: Boolean): Patch? {
        val w = img.width; val h = img.height
        // mask bounding box
        val mpx = IntArray(w * h)
        mask.getPixels(mpx, 0, w, 0, 0, w, h)
        var x0 = w; var y0 = h; var x1 = -1; var y1 = -1
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) if ((mpx[row + x] ushr 24) > 20) {
                if (x < x0) x0 = x; if (x > x1) x1 = x
                if (y < y0) y0 = y; if (y > y1) y1 = y
            }
        }
        if (x1 < 0) return null
        x1++; y1++
        val bw = x1 - x0; val bh = y1 - y0
        var side = (max(bw, bh) * 2.2f).toInt() + 32
        side = side.coerceIn(256, max(w, h))
        val cx = (x0 + x1) / 2; val cy = (y0 + y1) / 2
        val cw = min(side, w); val ch = min(side, h)
        val cx0 = (cx - cw / 2).coerceIn(0, w - cw)
        val cy0 = (cy - ch / 2).coerceIn(0, h - ch)
        val win = Rect(cx0, cy0, cx0 + cw, cy0 + ch)

        // crop pixels + binary mask (dilated)
        val px = IntArray(cw * ch)
        img.getPixels(px, 0, cw, cx0, cy0, cw, ch)
        var m = BooleanArray(cw * ch)
        for (y in 0 until ch) for (x in 0 until cw) m[y * cw + x] = (mpx[(y + cy0) * w + x + cx0] ushr 24) > 20
        val dil = max(2, (min(w, h) / 400f).toInt() * 2 + 3)
        m = dilate(m, cw, ch, dil)

        var filled: IntArray? = null
        var usedAi = false
        if (useAi) {
            try {
                filled = runLama(ctx, px, m, cw, ch)
                usedAi = filled != null
            } catch (t: Throwable) {
                filled = null
            }
        }
        if (filled == null) {
            // letters cut by the edge of the mark must not bleed grey into plain paper
            val ink = strayInk(px, m, cw, ch, max(6, dil * 2))
            filled = pushPullFill(px, BooleanArray(m.size) { m[it] || ink[it] }, cw, ch)
        }

        // feathered blend
        val soft = FloatArray(cw * ch) { if (m[it]) 1f else 0f }
        val blurred = boxBlur(soft, cw, ch, max(2, dil / 2))
        val out = IntArray(cw * ch)
        for (i in out.indices) {
            val a = max(blurred[i], soft[i])
            if (a <= 0.004f) { out[i] = 0; continue }
            val c = filled[i]
            out[i] = Color.argb((a * 255).toInt().coerceIn(0, 255), Color.red(c), Color.green(c), Color.blue(c))
        }
        val bmp = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888)
        bmp.setPixels(out, 0, cw, 0, 0, cw, ch)
        return Patch(bmp, win.left, win.top, usedAi)
    }

    private fun runLama(ctx: Context, px: IntArray, m: BooleanArray, cw: Int, ch: Int): IntArray? {
        val sess = session(ctx) ?: return null
        val env = OrtEnvironment.getEnvironment()
        val src = Bitmap.createBitmap(px, cw, ch, Bitmap.Config.ARGB_8888)
        val small = Bitmap.createScaledBitmap(src, SIZE, SIZE, true)
        val spx = IntArray(SIZE * SIZE)
        small.getPixels(spx, 0, SIZE, 0, 0, SIZE, SIZE)
        val plane = SIZE * SIZE
        val imgBuf = FloatBuffer.allocate(3 * plane)
        val maskBuf = FloatBuffer.allocate(plane)
        val img = FloatArray(3 * plane)
        val msk = FloatArray(plane)
        for (y in 0 until SIZE) for (x in 0 until SIZE) {
            val i = y * SIZE + x
            val c = spx[i]
            img[i] = Color.red(c) / 255f
            img[plane + i] = Color.green(c) / 255f
            img[2 * plane + i] = Color.blue(c) / 255f
            // nearest-neighbour mask resize
            val sx = min(cw - 1, x * cw / SIZE); val sy = min(ch - 1, y * ch / SIZE)
            msk[i] = if (m[sy * cw + sx]) 1f else 0f
        }
        imgBuf.put(img).rewind()
        maskBuf.put(msk).rewind()
        val shapeImg = longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong())
        val shapeMask = longArrayOf(1, 1, SIZE.toLong(), SIZE.toLong())
        val feeds = HashMap<String, OnnxTensor>()
        for (name in sess.inputNames) {
            feeds[name] = if (name.lowercase().contains("mask")) OnnxTensor.createTensor(env, maskBuf, shapeMask)
            else OnnxTensor.createTensor(env, imgBuf, shapeImg)
        }
        try {
            sess.run(feeds).use { res ->
                val t = res.get(0) as OnnxTensor
                val fb = t.floatBuffer
                val arr = FloatArray(fb.remaining()); fb.get(arr)
                var mx = 0f
                for (v in arr) if (v > mx) mx = v
                val k = if (mx <= 1.5f) 255f else 1f
                val opx = IntArray(plane)
                for (i in 0 until plane) {
                    val r = (arr[i] * k).toInt().coerceIn(0, 255)
                    val g = (arr[plane + i] * k).toInt().coerceIn(0, 255)
                    val b = (arr[2 * plane + i] * k).toInt().coerceIn(0, 255)
                    opx[i] = Color.rgb(r, g, b)
                }
                val ob = Bitmap.createBitmap(opx, SIZE, SIZE, Bitmap.Config.ARGB_8888)
                val big = Bitmap.createScaledBitmap(ob, cw, ch, true)
                val res2 = IntArray(cw * ch)
                big.getPixels(res2, 0, cw, 0, 0, cw, ch)
                return res2
            }
        } finally {
            feeds.values.forEach { it.close() }
        }
    }

    private fun dilate(m: BooleanArray, w: Int, h: Int, r: Int): BooleanArray {
        val tmp = BooleanArray(w * h)
        for (y in 0 until h) {
            var last = -100000
            // forward then backward pass per row
            for (x in 0 until w) { if (m[y * w + x]) last = x; if (x - last <= r) tmp[y * w + x] = true }
            last = 100000
            for (x in w - 1 downTo 0) { if (m[y * w + x]) last = x; if (last - x <= r) tmp[y * w + x] = true }
        }
        val out = BooleanArray(w * h)
        for (x in 0 until w) {
            var last = -100000
            for (y in 0 until h) { if (tmp[y * w + x]) last = y; if (y - last <= r) out[y * w + x] = true }
            last = 100000
            for (y in h - 1 downTo 0) { if (tmp[y * w + x]) last = y; if (last - y <= r) out[y * w + x] = true }
        }
        return out
    }

    fun boxBlur(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        var a = src
        repeat(3) {
            val t = FloatArray(w * h)
            for (y in 0 until h) {
                var s = 0f
                val row = y * w
                for (x in -r..r) s += a[row + x.coerceIn(0, w - 1)]
                for (x in 0 until w) {
                    t[row + x] = s / (2 * r + 1)
                    s += a[row + (x + r + 1).coerceIn(0, w - 1)] - a[row + (x - r).coerceIn(0, w - 1)]
                }
            }
            val o = FloatArray(w * h)
            for (x in 0 until w) {
                var s = 0f
                for (y in -r..r) s += t[y.coerceIn(0, h - 1) * w + x]
                for (y in 0 until h) {
                    o[y * w + x] = s / (2 * r + 1)
                    s += t[(y + r + 1).coerceIn(0, h - 1) * w + x] - t[(y - r).coerceIn(0, h - 1) * w + x]
                }
            }
            a = o
        }
        return a
    }

    /**
     * Thin marks (letters, lines) on plain paper outside the hole [m]: poor material to fill it with.
     * Larger patches of colour and pictures are left alone. [solid]: marks thicker than this are objects.
     */
    fun strayInk(px: IntArray, m: BooleanArray, w: Int, h: Int, solid: Int): BooleanArray {
        val tile = max(48, solid * 6)
        var odd = BooleanArray(w * h)
        val hist = Array(3) { IntArray(256) }
        for (ty in 0 until h step tile) for (tx in 0 until w step tile) {
            val xe = min(w, tx + tile); val ye = min(h, ty + tile)
            hist.forEach { it.fill(0) }
            var n = 0
            for (y in ty until ye) for (x in tx until xe) {
                val i = y * w + x
                if (m[i]) continue
                val c = px[i]; n++
                hist[0][c shr 16 and 255]++; hist[1][c shr 8 and 255]++; hist[2][c and 255]++
            }
            if (n < 30) continue
            val mid = IntArray(3) { k -> var s = 0; var v = 0; while (v < 255) { s += hist[k][v]; if (s * 2 >= n) break; v++ }; v }
            fun far(c: Int) = max(max(kotlin.math.abs((c shr 16 and 255) - mid[0]), kotlin.math.abs((c shr 8 and 255) - mid[1])), kotlin.math.abs((c and 255) - mid[2])) > 16
            var off = 0
            for (y in ty until ye) for (x in tx until xe) { val i = y * w + x; if (!m[i] && far(px[i])) off++ }
            if (off > n * 0.4f) continue // a picture, not paper
            for (y in ty until ye) for (x in tx until xe) { val i = y * w + x; if (!m[i] && far(px[i])) odd[i] = true }
        }
        // what survives shrinking by half of [solid] is an object: keep it as material
        val r = max(1, solid / 2)
        val core = dilate(BooleanArray(w * h) { !odd[it] }, w, h, r)
        val body = dilate(BooleanArray(w * h) { !core[it] }, w, h, r + 1)
        odd = BooleanArray(w * h) { odd[it] && !body[it] }
        return dilate(odd, w, h, 1).also { for (i in it.indices) if (body[i]) it[i] = false }
    }

    /** Fast fill: multi-scale push-pull interpolation followed by smoothing inside the hole. */
    fun pushPullFill(px: IntArray, m: BooleanArray, w: Int, h: Int): IntArray {
        val levels = ArrayList<Triple<Array<FloatArray>, FloatArray, IntArray>>() // (rgb, weight, size)
        val r0 = FloatArray(w * h); val g0 = FloatArray(w * h); val b0 = FloatArray(w * h); val w0 = FloatArray(w * h)
        for (i in px.indices) {
            if (!m[i]) {
                r0[i] = Color.red(px[i]).toFloat(); g0[i] = Color.green(px[i]).toFloat(); b0[i] = Color.blue(px[i]).toFloat()
                w0[i] = 1f
            }
        }
        levels.add(Triple(arrayOf(r0, g0, b0), w0, intArrayOf(w, h)))
        while (true) {
            val (c, wt, sz) = levels.last()
            val lw = sz[0]; val lh = sz[1]
            if (lw <= 1 && lh <= 1) break
            val nw = max(1, (lw + 1) / 2); val nh = max(1, (lh + 1) / 2)
            val nr = FloatArray(nw * nh); val ng = FloatArray(nw * nh); val nb = FloatArray(nw * nh); val nwt = FloatArray(nw * nh)
            for (y in 0 until nh) for (x in 0 until nw) {
                var sr = 0f; var sg = 0f; var sb = 0f; var sw = 0f
                for (dy in 0..1) for (dx in 0..1) {
                    val xx = 2 * x + dx; val yy = 2 * y + dy
                    if (xx >= lw || yy >= lh) continue
                    val i = yy * lw + xx
                    val ww = wt[i]
                    sr += c[0][i] * ww; sg += c[1][i] * ww; sb += c[2][i] * ww; sw += ww
                }
                val j = y * nw + x
                if (sw > 0) { nr[j] = sr / sw; ng[j] = sg / sw; nb[j] = sb / sw }
                nwt[j] = min(1f, sw)
            }
            levels.add(Triple(arrayOf(nr, ng, nb), nwt, intArrayOf(nw, nh)))
            if (nwt.all { it >= 1f }) break
        }
        // pull: fill from coarse to fine
        for (li in levels.size - 2 downTo 0) {
            val (c, wt, sz) = levels[li]
            val (cc, _, csz) = levels[li + 1]
            val lw = sz[0]; val lh = sz[1]; val cwid = csz[0]; val chei = csz[1]
            for (y in 0 until lh) for (x in 0 until lw) {
                val i = y * lw + x
                val ww = wt[i]
                if (ww >= 1f) continue
                // bilinear sample of coarse level
                val fx = ((x + 0.5f) / 2f - 0.5f).coerceIn(0f, (cwid - 1).toFloat())
                val fy = ((y + 0.5f) / 2f - 0.5f).coerceIn(0f, (chei - 1).toFloat())
                val ix = fx.toInt(); val iy = fy.toInt()
                val ax = fx - ix; val ay = fy - iy
                val ix1 = min(ix + 1, cwid - 1); val iy1 = min(iy + 1, chei - 1)
                for (ch in 0..2) {
                    val v = (cc[ch][iy * cwid + ix] * (1 - ax) + cc[ch][iy * cwid + ix1] * ax) * (1 - ay) +
                            (cc[ch][iy1 * cwid + ix] * (1 - ax) + cc[ch][iy1 * cwid + ix1] * ax) * ay
                    c[ch][i] = c[ch][i] * ww + v * (1 - ww)
                }
                wt[i] = 1f
            }
        }
        val (c, _, _) = levels[0]
        // a few smoothing iterations inside the hole only
        val idx = (0 until w * h).filter { m[it] }
        repeat(20) {
            for (i in idx) {
                val x = i % w; val y = i / w
                val l = if (x > 0) i - 1 else i; val r = if (x < w - 1) i + 1 else i
                val u = if (y > 0) i - w else i; val d = if (y < h - 1) i + w else i
                for (ch in 0..2) c[ch][i] = (c[ch][l] + c[ch][r] + c[ch][u] + c[ch][d]) * 0.25f
            }
        }
        val out = IntArray(w * h)
        for (i in out.indices) out[i] = if (!m[i]) px[i] else Color.rgb(
            c[0][i].toInt().coerceIn(0, 255), c[1][i].toInt().coerceIn(0, 255), c[2][i].toInt().coerceIn(0, 255)
        )
        return out
    }
}
