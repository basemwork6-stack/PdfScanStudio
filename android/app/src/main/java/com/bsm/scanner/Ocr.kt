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

    private fun download(ctx: Context, progress: (Int) -> Unit) {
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
        val g = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        Canvas(g).drawBitmap(src, 0f, 0f, Paint().apply { colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) }) })
        val tess = TessBaseAPI()
        val out = ArrayList<DocLayout.Word>()
        try {
            if (!tess.init(root(ctx).absolutePath, LANGS.joinToString("+"), TessBaseAPI.OEM_LSTM_ONLY))
                throw RuntimeException("OCR init failed")
            tess.pageSegMode = TessBaseAPI.PageSegMode.PSM_AUTO
            tess.setImage(g)
            tess.utF8Text
            val it = tess.resultIterator ?: return out
            try {
                it.begin()
                do {
                    val t = it.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_WORD)?.trim() ?: continue
                    if (t.isEmpty() || it.confidence(TessBaseAPI.PageIteratorLevel.RIL_WORD) < 25f) continue
                    val r = it.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_WORD)
                    val line = it.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE)
                    val lh = line.height().coerceAtLeast(r.height()).toFloat()
                    val size = (lh * 0.72f * k).coerceIn(4f, 120f)
                    val base = (line.bottom - lh * 0.22f) * k
                    out += DocLayout.Word(t, r.left * k, base - size * 0.8f, r.right * k, base + size * 0.2f, base,
                        size, false, false, inkColour(src, r), "", hidden = true)
                } while (it.next(TessBaseAPI.PageIteratorLevel.RIL_WORD))
            } finally { it.delete() }
        } finally {
            tess.recycle(); g.recycle()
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
        val ink = px.subList(0, max(1, px.size / 8))
        val rr = ink.sumOf { android.graphics.Color.red(it) } / ink.size
        val gg = ink.sumOf { android.graphics.Color.green(it) } / ink.size
        val bb = ink.sumOf { android.graphics.Color.blue(it) } / ink.size
        val spread = maxOf(rr, gg, bb) - minOf(rr, gg, bb)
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
