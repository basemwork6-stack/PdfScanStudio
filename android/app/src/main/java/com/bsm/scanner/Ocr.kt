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

    fun ready(ctx: Context) = LANGS.all { File(data(ctx), "$it.traineddata").length() > 100_000 }

    fun download(ctx: Context, progress: (Int) -> Unit) {
        LANGS.forEachIndexed { i, l ->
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
            val total = conn.contentLengthLong
            conn.inputStream.use { inp ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024); var done = 0L
                    while (true) {
                        val n = inp.read(buf); if (n < 0) break
                        out.write(buf, 0, n); done += n
                        if (total > 0) progress(((i + done.toFloat() / total) * 100 / LANGS.size).toInt())
                    }
                }
            }
            if (!tmp.renameTo(dst)) throw RuntimeException("cannot save $l")
        }
    }

    /** Makes sure the language files exist (asking to download them), then calls [then]. */
    fun ensure(act: BaseActivity, then: () -> Unit) {
        if (ready(act)) { then(); return }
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
                            download(act) { p -> act.runOnUiThread { bar.isIndeterminate = false; bar.progress = p } }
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
    fun words(ctx: Context, src: Bitmap, k: Float): List<DocLayout.Word> {
        // grey from the darkest channel: coloured text (red titles, blue links) stays dark for OCR
        val w = src.width; val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        for (i in px.indices) { val c = px[i]; val m = minOf((c shr 16) and 255, (c shr 8) and 255, c and 255); px[i] = (0xFF shl 24) or (m shl 16) or (m shl 8) or m }
        // light text on a dark band (coloured table headers): turn those blocks over so the text is dark
        val bsz = 24
        for (by in 0 until (h + bsz - 1) / bsz) for (bx in 0 until (w + bsz - 1) / bsz) {
            var sum = 0L; var n = 0
            for (y in by * bsz until minOf(h, by * bsz + bsz)) for (x in bx * bsz until minOf(w, bx * bsz + bsz)) { sum += px[y * w + x] and 255; n++ }
            if (n == 0 || sum / n > 80) continue
            for (y in by * bsz until minOf(h, by * bsz + bsz)) for (x in bx * bsz until minOf(w, bx * bsz + bsz)) {
                val v = 255 - (px[y * w + x] and 255); px[y * w + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        val g = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        val tess = TessBaseAPI()
        class Raw(val t: String, val r: android.graphics.Rect, val line: android.graphics.Rect)
        val raw = ArrayList<Raw>()
        try {
            if (!tess.init(root(ctx).absolutePath, LANGS.joinToString("+"), TessBaseAPI.OEM_LSTM_ONLY))
                throw RuntimeException("OCR init failed")
            tess.pageSegMode = TessBaseAPI.PageSegMode.PSM_AUTO
            tess.setImage(g)
            tess.utF8Text
            val it = tess.resultIterator ?: return emptyList()
            try {
                it.begin()
                do {
                    // direction marks are not text; bars and dashes alone are usually table lines
                    val t = it.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_WORD)?.replace(Regex("[\u200e\u200f\u202a-\u202e]"), "")?.trim() ?: continue
                    if (t.isEmpty() || t.all { c -> c in "|[]_—-" } || it.confidence(TessBaseAPI.PageIteratorLevel.RIL_WORD) < 25f) continue
                    raw += Raw(t, it.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_WORD), it.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE))
                } while (it.next(TessBaseAPI.PageIteratorLevel.RIL_WORD))
            } finally { it.delete() }
        } finally {
            tess.recycle(); g.recycle()
        }
        // font size from the word's height: Arabic boxes include letters above and below the line,
        // digits and capitals are about 0.72 of the size; one size and baseline for each text line
        fun est(r: Raw): Float = if (DocLayout.hasArabic(r.t)) r.r.height() / 1.2f else r.r.height() / 0.74f
        fun baseOf(r: Raw): Float = if (DocLayout.hasArabic(r.t)) r.r.bottom - est(r) * 0.22f else r.r.bottom.toFloat()
        val out = ArrayList<DocLayout.Word>()
        val groups = ArrayList<ArrayList<Raw>>()
        for (r in raw.sortedBy { baseOf(it) }) {
            val g0 = groups.lastOrNull()
            if (g0 != null && abs(baseOf(g0[0]) - baseOf(r)) < est(g0[0]) * 0.35f && r.line == g0[0].line) g0 += r else groups += arrayListOf(r)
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
