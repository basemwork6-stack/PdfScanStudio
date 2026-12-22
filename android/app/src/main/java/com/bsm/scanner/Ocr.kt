package com.bsm.scanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.googlecode.tesseract.android.TessBaseAPI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs
import kotlin.math.max

/**
 * Offline text recognition (Arabic + English) with Tesseract. The language files (~5 MB)
 * are downloaded once on first use, so the app itself stays small.
 */
object Ocr {
    private val LANGS = listOf("ara", "eng")
    private const val BASE = "https://github.com/tesseract-ocr/tessdata_fast/raw/main/"

    private fun root(ctx: Context) = File(ctx.filesDir, "tesseract")
    private fun data(ctx: Context) = File(root(ctx), "tessdata").apply { mkdirs() }

    fun ready(ctx: Context, langs: List<String> = LANGS) = langs.all { File(data(ctx), "$it.traineddata").length() > 100_000 }

    fun download(ctx: Context, langs: List<String> = LANGS, progress: (Int) -> Unit) {
        langs.forEachIndexed { i, l ->
            val dst = File(data(ctx), "$l.traineddata")
            if (dst.length() > 100_000) return@forEachIndexed
            val tmp = File(dst.path + ".part")
            var url = URL(BASE + "$l.traineddata")
            var conn: HttpURLConnection
            var hops = 0
            while (true) {
                conn = url.openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 20000; conn.readTimeout = 30000
                val code = conn.responseCode
                if (code in 300..399 && hops++ < 5) { url = URL(url, conn.getHeaderField("Location")); conn.disconnect(); continue }
                if (code != 200) throw RuntimeException("HTTP $code")
                break
            }
            val total = (if (android.os.Build.VERSION.SDK_INT >= 24) conn.contentLengthLong else conn.contentLength.toLong())
            conn.inputStream.use { inp ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024); var done = 0L
                    while (true) {
                        val n = inp.read(buf); if (n < 0) break
                        out.write(buf, 0, n); done += n
                        if (total > 0) progress(((i + done.toFloat() / total) * 100 / langs.size).toInt())
                    }
                }
            }
            if (!tmp.renameTo(dst)) throw RuntimeException("cannot save $l")
        }
    }

    /** Makes sure the language files exist (asking to download them), then calls [then]. */
    fun ensure(act: BaseActivity, langs: List<String> = LANGS, then: () -> Unit) {
        if (ready(act, langs)) { then(); return }
        MaterialAlertDialogBuilder(act).setTitle(R.string.ocr_download_title)
            .setMessage(R.string.ocr_download_msg)
            .setPositiveButton(R.string.download) { _, _ ->
                val bar = LinearProgressIndicator(act).apply { max = 100; isIndeterminate = true }
                val box = LinearLayout(act).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(Dialogs.dp(act, 24f), Dialogs.dp(act, 16f), Dialogs.dp(act, 24f), 0)
                    addView(TextView(act).apply { setText(R.string.downloading) }); addView(bar)
                }
                val d = MaterialAlertDialogBuilder(act).setView(box).setCancelable(false).show()
                act.lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            download(act, langs) { p -> act.runOnUiThread { bar.isIndeterminate = false; bar.progress = p } }
                        }
                        d.dismiss(); then()
                    } catch (e: Throwable) {
                        d.dismiss()
                        Dialogs.message(act, R.string.error, act.getString(R.string.download_failed) + "\n" + (e.message ?: ""))
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null).show()
    }

    /**
     * Words with their places on a page image, for converting scans. [k] turns image pixels into
     * page points. Call from a background thread.
     */
    fun words(ctx: Context, src: Bitmap, k: Float, rulesPx: List<DocLayout.Rule> = emptyList(), langs: List<String> = LANGS): List<DocLayout.Word> {
        val w = src.width; val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        // grey: plain pixels from the darkest channel (keeps faint ink dark), coloured ones from their
        // brightness (red text stays dark, a yellow highlight stays light, phone JPEG colour blur is ignored)
        for (i in px.indices) {
            val c = px[i]; val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            val mn = minOf(r, g, b); val mx = maxOf(r, g, b)
            val v = if (mx - mn > 60) (r * 77 + g * 150 + b * 29) shr 8 else mn
            px[i] = v
        }
        // light text on a dark band (coloured table headers): turn those blocks over so the text is dark
        val bsz = 24
        for (by in 0 until (h + bsz - 1) / bsz) for (bx in 0 until (w + bsz - 1) / bsz) {
            var sum = 0L; var n = 0
            for (y in by * bsz until minOf(h, by * bsz + bsz)) for (x in bx * bsz until minOf(w, bx * bsz + bsz)) { sum += px[y * w + x]; n++ }
            if (n == 0 || sum / n > 80) continue
            for (y in by * bsz until minOf(h, by * bsz + bsz)) for (x in bx * bsz until minOf(w, bx * bsz + bsz)) px[y * w + x] = 255 - px[y * w + x]
        }
        // table lines out: Tesseract reads them as letters and they break its columns
        for (r in rulesPx) {
            val x0 = (r.x0.toInt() - 2).coerceAtLeast(0); val x1 = (r.x1.toInt() + 2).coerceAtMost(w - 1)
            val y0 = (r.y0.toInt() - 2).coerceAtLeast(0); val y1 = (r.y1.toInt() + 2).coerceAtMost(h - 1)
            for (y in y0..y1) for (x in x0..x1) if (px[y * w + x] < 170) px[y * w + x] = 255
        }
        for (i in px.indices) { val v = px[i]; px[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v }
        // a little larger: small table text reads much better
        val up = 1.33f
        val g0 = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        val g = Bitmap.createScaledBitmap(g0, (w * up).toInt(), (h * up).toInt(), true)
        if (g !== g0) g0.recycle()
        val table = rulesPx.count { it.horizontal } >= 3 && rulesPx.count { !it.horizontal } >= 2
        class Raw(var t: String, val r: android.graphics.Rect, val conf: Float)
        val raw = ArrayList<Raw>()
        val doubtful = ArrayList<Raw>()   // scaled-image boxes
        fun clean(t: String) = t.replace(Regex("[\u200e\u200f\u202a-\u202e]"), "").trim().trim('“', '”', '‘', '’', '"', '`').trim()
        fun unscale(r: android.graphics.Rect) = android.graphics.Rect((r.left / up).toInt(), (r.top / up).toInt(), (r.right / up).toInt(), (r.bottom / up).toInt())
        val tess = TessBaseAPI()
        try {
            if (!tess.init(root(ctx).absolutePath, langs.joinToString("+"), TessBaseAPI.OEM_LSTM_ONLY))
                throw RuntimeException("OCR init failed")
            // a table page: every cell is its own bit of text (the page-layout mode merges columns)
            tess.pageSegMode = if (table) TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT else TessBaseAPI.PageSegMode.PSM_AUTO
            tess.setImage(g)
            tess.utF8Text
            val it = tess.resultIterator
            if (it != null) try {
                it.begin()
                do {
                    val t = clean(it.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_WORD) ?: continue)
                    if (t.isEmpty()) continue
                    val conf = it.confidence(TessBaseAPI.PageIteratorLevel.RIL_WORD)
                    val box = it.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_WORD)
                    if (conf < 70f && t.length <= 12 && !CLEAN_NUMBER.matches(t)) doubtful += Raw(t, box, conf)
                    // bars and dashes alone are usually table lines
                    if (t.all { c -> c in "|[]_—-" } || conf < 25f) continue
                    raw += Raw(t, unscale(box), conf)
                } while (it.next(TessBaseAPI.PageIteratorLevel.RIL_WORD))
            } finally { it.delete() }
        } finally {
            tess.recycle()
        }
        // a second look at doubtful words with the English model alone: a column of 0s read as
        // Arabic letters, an account number broken into signs
        if (doubtful.isNotEmpty()) {
            val eng = TessBaseAPI()
            try {
                if (eng.init(root(ctx).absolutePath, "eng", TessBaseAPI.OEM_LSTM_ONLY)) {
                    eng.pageSegMode = TessBaseAPI.PageSegMode.PSM_SINGLE_BLOCK
                    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                    for (d in doubtful) {
                        val pad = 4
                        val cx0 = (d.r.left - pad).coerceAtLeast(0); val cy0 = (d.r.top - pad).coerceAtLeast(0)
                        val cx1 = (d.r.right + pad).coerceAtMost(g.width); val cy1 = (d.r.bottom + pad).coerceAtMost(g.height)
                        if (cx1 - cx0 < 3 || cy1 - cy0 < 3) continue
                        val big = Bitmap.createBitmap((cx1 - cx0) * 2 + 40, (cy1 - cy0) * 2 + 40, Bitmap.Config.ARGB_8888)
                        Canvas(big).apply {
                            drawColor(android.graphics.Color.WHITE)
                            drawBitmap(g, android.graphics.Rect(cx0, cy0, cx1, cy1), android.graphics.Rect(20, 20, 20 + (cx1 - cx0) * 2, 20 + (cy1 - cy0) * 2), paint)
                        }
                        val res = ArrayList<Raw>()
                        try {
                            eng.setImage(big)
                            eng.utF8Text
                            val ri = eng.resultIterator
                            if (ri != null) try {
                                ri.begin()
                                do {
                                    val t = clean(ri.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_WORD) ?: continue)
                                    if (t.isEmpty()) continue
                                    val b = ri.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_WORD)
                                    val qx = cx0 + (b.left - 20) / 2; val qy = cy0 + (b.top - 20) / 2
                                    res += Raw(t, android.graphics.Rect(qx, qy, qx + b.width() / 2, qy + b.height() / 2), ri.confidence(TessBaseAPI.PageIteratorLevel.RIL_WORD))
                                } while (ri.next(TessBaseAPI.PageIteratorLevel.RIL_WORD))
                            } finally { ri.delete() }
                        } finally { big.recycle() }
                        if (res.isEmpty() || !res.all { r -> NUMBERISH.matches(r.t) }) continue
                        val avg = res.map { it.conf }.average().toFloat()
                        if (avg < d.conf || avg < 60f) continue
                        val old = unscale(d.r)
                        raw.removeAll { r -> r.r == old }
                        for (r in res) raw += Raw(r.t, unscale(r.r), r.conf)
                    }
                }
            } finally { eng.recycle() }
        }
        g.recycle()
        // specks: a single small sign far smaller than the text around it
        val medH = raw.map { it.r.height() }.sorted().let { if (it.isEmpty()) 0 else it[it.size / 2] }
        raw.removeAll { r -> r.t.length == 1 && r.r.height() < medH * 0.5f }
        // font size from the word's height: Arabic boxes include letters above and below the line,
        // digits and capitals are about 0.72 of the size; one size and baseline for each text line
        fun est(r: Raw): Float = if (DocLayout.hasArabic(r.t)) r.r.height() / 1.2f else r.r.height() / 0.74f
        fun baseOf(r: Raw): Float = if (DocLayout.hasArabic(r.t)) r.r.bottom - est(r) * 0.22f else r.r.bottom.toFloat()
        val out = ArrayList<DocLayout.Word>()
        val groups = ArrayList<ArrayList<Raw>>()
        for (r in raw.sortedBy { baseOf(it) }) {
            val g1 = groups.lastOrNull()
            if (g1 != null && abs(baseOf(g1[0]) - baseOf(r)) < est(g1[0]) * 0.35f) g1 += r else groups += arrayListOf(r)
        }
        // a line of one or two words gets no extreme size (OCR boxes can be too tall or too short)
        val pageSize = raw.map { est(it) }.sorted().let { if (it.isEmpty()) 12f else it[it.size / 2] }
        for (gr in groups) {
            var size = gr.map { est(it) }.sorted()[gr.size / 2]
            if (gr.size < 3) size = size.coerceIn(pageSize * 0.7f, pageSize * 1.6f)
            val base = gr.map { baseOf(it) }.sorted()[gr.size / 2]
            val sz = (size * k).coerceIn(4f, 120f)
            for (r in gr) out += DocLayout.Word(r.t, r.r.left * k, r.r.top * k, r.r.right * k, r.r.bottom * k, base * k,
                sz, false, false, inkColour(src, r.r), "", hidden = true)
        }
        return out
    }

    /**
     * Reads the text inside each box of a page picture (one line each): letters a PDF draws without
     * saying which letters they are. [boxes] are in picture pixels. Call from a background thread.
     */
    fun readBoxes(ctx: Context, page: Bitmap, boxes: List<android.graphics.RectF>): List<String> {
        val out = ArrayList<String>()
        fun clean(t: String) = t.replace(Regex("[\u200e\u200f\u202a-\u202e]"), "").replace('\n', ' ').trim()
        val tess = TessBaseAPI(); val eng = TessBaseAPI()
        try {
            if (!tess.init(root(ctx).absolutePath, LANGS.joinToString("+"), TessBaseAPI.OEM_LSTM_ONLY)) throw RuntimeException("OCR init failed")
            tess.pageSegMode = TessBaseAPI.PageSegMode.PSM_SINGLE_LINE
            val engOk = eng.init(root(ctx).absolutePath, "eng", TessBaseAPI.OEM_LSTM_ONLY)
            if (engOk) eng.pageSegMode = TessBaseAPI.PageSegMode.PSM_SINGLE_LINE
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            for (b in boxes) {
                val pad = b.height() * 0.2f
                val x0 = (b.left - pad).toInt().coerceAtLeast(0); val x1 = (b.right + pad).toInt().coerceAtMost(page.width)
                val y0 = (b.top - pad).toInt().coerceAtLeast(0); val y1 = (b.bottom + pad).toInt().coerceAtMost(page.height)
                if (x1 - x0 < 3 || y1 - y0 < 3) { out += ""; continue }
                // letters about 40 px high, with a white margin
                val sc = (60f / (y1 - y0)).coerceIn(0.5f, 4f)
                val cw = ((x1 - x0) * sc).toInt().coerceAtMost(6000); val ch = ((y1 - y0) * sc).toInt()
                val crop = Bitmap.createBitmap(cw + 30, ch + 30, Bitmap.Config.ARGB_8888)
                Canvas(crop).apply {
                    drawColor(android.graphics.Color.WHITE)
                    drawBitmap(page, android.graphics.Rect(x0, y0, x1, y1), android.graphics.Rect(15, 15, 15 + cw, 15 + ch), paint)
                }
                try {
                    tess.setImage(crop)
                    var t = clean(tess.utF8Text ?: "")
                    val conf = tess.meanConfidence()
                    // numbers and Latin text: the English model alone is surer of them
                    if (engOk && !DocLayout.hasArabic(t) && conf < 85) {
                        eng.setImage(crop)
                        val t2 = clean(eng.utF8Text ?: "")
                        if (t2.isNotEmpty() && eng.meanConfidence() > conf) t = t2
                    }
                    out += t
                } catch (_: Throwable) { out += "" } finally { crop.recycle() }
            }
        } finally { tess.recycle(); eng.recycle() }
        return out
    }

    private val CLEAN_NUMBER = Regex("\\d{1,3}(,\\d{3})*(\\.\\d+)?|\\d+")
    private val NUMBERISH = Regex("[(-]?[0-9][0-9.,/:()-]*")

    /** The colour of the darkest part of a word box (its letters); plain dark grey counts as black. */
    private fun inkColour(b: Bitmap, r: android.graphics.Rect): Int {
        val px = ArrayList<Int>()
        val sx = max(1, r.width() / 30); val sy = max(1, r.height() / 10)
        var y = r.top.coerceAtLeast(0)
        while (y < r.bottom.coerceAtMost(b.height)) {
            var x = r.left.coerceAtLeast(0)
            while (x < r.right.coerceAtMost(b.width)) { px += b.getPixel(x, y); x += sx }
            y += sy
        }
        if (px.isEmpty()) return 0
        px.sortBy { android.graphics.Color.red(it) + android.graphics.Color.green(it) + android.graphics.Color.blue(it) }
        // light letters on a dark or coloured band: the ink is the lightest part
        val mid = px[px.size / 2]
        val darkBox = android.graphics.Color.red(mid) + android.graphics.Color.green(mid) + android.graphics.Color.blue(mid) < 330
        val ink = if (darkBox) px.subList(px.size - max(1, px.size / 8), px.size) else px.subList(0, max(1, px.size / 8))
        val rr = ink.sumOf { android.graphics.Color.red(it) } / ink.size
        val gg = ink.sumOf { android.graphics.Color.green(it) } / ink.size
        val bb = ink.sumOf { android.graphics.Color.blue(it) } / ink.size
        val spread = maxOf(rr, gg, bb) - minOf(rr, gg, bb)
        if (darkBox && minOf(rr, gg, bb) > 200) return 0xFFFFFF
        return if (spread < 40 && maxOf(rr, gg, bb) < 110) 0 else (rr shl 16) or (gg shl 8) or bb
    }

    /** Recognises the text of [src]. Call from a background thread. */
    fun recognize(ctx: Context, src: Bitmap): String {
        // grey, and a size Tesseract likes (text height ~30 px)
        val longSide = max(src.width, src.height)
        val k = when { longSide > 3000 -> 3000f / longSide; longSide < 1200 -> 1600f / longSide; else -> 1f }
        val w = max(1, (src.width * k).toInt()); val h = max(1, (src.height * k).toInt())
        val g = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(g).drawBitmap(Bitmap.createScaledBitmap(src, w, h, true), 0f, 0f,
            Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) }) })
        val tess = TessBaseAPI()
        try {
            if (!tess.init(root(ctx).absolutePath, LANGS.joinToString("+"), TessBaseAPI.OEM_LSTM_ONLY))
                throw RuntimeException("OCR init failed")
            tess.pageSegMode = TessBaseAPI.PageSegMode.PSM_AUTO
            tess.setImage(g)
            return (tess.utF8Text ?: "").replace(Regex("\n{3,}"), "\n\n").trim()
        } finally {
            tess.recycle()
            g.recycle()
        }
    }
}
